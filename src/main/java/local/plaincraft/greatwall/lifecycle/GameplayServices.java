package local.plaincraft.greatwall.lifecycle;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.command.DiagnosticExporter;
import local.plaincraft.greatwall.compat.road.NegotiatedGateService;
import local.plaincraft.greatwall.compat.road.WallArchBackfill;
import local.plaincraft.greatwall.diagnostics.DebugService;
import local.plaincraft.greatwall.gameplay.BeaconLedger;
import local.plaincraft.greatwall.gameplay.GameplayTypes;
import local.plaincraft.greatwall.gameplay.GarrisonController;
import local.plaincraft.greatwall.gameplay.IgnitionService;
import local.plaincraft.greatwall.gameplay.SiteRuntimeIndex;
import local.plaincraft.greatwall.gameplay.WallSpawnerGuard;
import local.plaincraft.greatwall.model.WallTypes.SpawnSlot;
import local.plaincraft.greatwall.persistence.ChunkEvidenceStore;
import local.plaincraft.greatwall.persistence.GateLedger;
import local.plaincraft.greatwall.persistence.HistoryJournal;
import local.plaincraft.greatwall.persistence.WallWorldState;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

/** 历史日志恢复后在服务端一次装配。会话只发布完整的一组服务，关闭时一起撤回。 */
record GameplayServices(HistoryJournal history, BeaconLedger beacons, SiteRuntimeIndex sites,
        IgnitionService ignition, GarrisonController garrison, WallSpawnerGuard spawners,
        GateLedger gates, WallArchBackfill backfill, NegotiatedGateService negotiated,
        DebugService debug, DiagnosticExporter diagnosticExporter, WallWorldState worldState) implements AutoCloseable {

    static GameplayServices assemble(WorldServices services, ServerLevel level, HistoryJournal journal,
            long replayedBeaconCount, ChunkEvidenceStore store, Executor io, Map<SpawnSlot, Float> guardDirections) {
        var server = level.getServer();
        var runtime = services.runtimeSession();
        var recipe = services.recipe();
        var planner = services.planning();
        var sites = new SiteRuntimeIndex(recipe);
        // 计数包含检查点之后的日志尾部，避免重开时漏掉已点燃的烽火台。
        var beacons = new BeaconLedger(runtime, recipe.wallId(), journal, server,
                new GameplayTypes.BeaconProgress(replayedBeaconCount, 0L, 10L, false, true));
        var ignition = new IgnitionService(runtime, sites, beacons);
        var garrison = new GarrisonController(runtime, level, recipe, journal, sites, guardDirections);
        var spawners = new WallSpawnerGuard(sites);
        var gates = new GateLedger(journal, server);
        var backfill = new WallArchBackfill(level, gates, io, store::readPlan);
        var negotiated = new NegotiatedGateService(services, planner, gates, backfill);
        var debug = new DebugService(services);
        var exporter = new DiagnosticExporter(server.getWorldPath(LevelResource.ROOT).resolve("greatwall-exports"),
                planner, server);
        var state = new WallWorldState(journal.state());
        return new GameplayServices(journal, beacons, sites, ignition, garrison, spawners, gates,
                backfill, negotiated, debug, exporter, state);
    }

    /** 日志线程只发布不可变快照，SavedData 的变更在服务端刻回写。 */
    void refreshState() {
        var committed = history.state();
        if (!committed.equals(worldState.snapshot())) worldState.apply(committed);
    }

    @Override public void close() {
        // 日志的最终刷盘由生产会话等待。先停止可能继续写入或修改世界的服务。
        for (var service : List.<AutoCloseable>of(garrison, beacons, sites, negotiated, backfill, debug)) {
            try {
                service.close();
            } catch (Exception failure) {
                GreatWallMod.LOGGER.warn("[GreatWall] 关闭玩法服务失败 {}", service.getClass().getSimpleName(), failure);
            }
        }
    }
}
