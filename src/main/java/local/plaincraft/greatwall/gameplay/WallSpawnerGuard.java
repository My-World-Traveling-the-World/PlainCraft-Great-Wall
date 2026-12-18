package local.plaincraft.greatwall.gameplay;

import java.util.Objects;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BaseSpawner;
import net.minecraft.world.level.block.entity.SpawnerBlockEntity;

/**
 * 仅接管施工记录明确归属长城的刷怪笼，驻军仍由独立槽位调度。
 * 当前模板不生成真实刷怪笼，附近有驻军点不能证明普通笼属于长城。
 */
public final class WallSpawnerGuard {
    private final SiteRuntimeIndex sites;

    public WallSpawnerGuard(SiteRuntimeIndex sites) {
        this.sites = Objects.requireNonNull(sites, "sites");
    }

    /** 核对当前维度、精确实体身份和实际归属，玩家替换后由墓碑撤销接管。 */
    public boolean tickOwned(BaseSpawner spawner, ServerLevel level, BlockPos pos) {
        Objects.requireNonNull(spawner, "spawner");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(pos, "pos");
        if (!sites.inDimension(level.dimension().location().toString())) return false;
        var point = new Point3i(pos.getX(), pos.getY(), pos.getZ());
        var intent = sites.spawner(point).orElse(null);
        if (intent == null || intent.site().kind() != SiteKind.ENEMY_TOWER
                && intent.site().kind() != SiteKind.FORT) return false;
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || !(chunk.getBlockEntity(pos) instanceof SpawnerBlockEntity block)
                || block.getSpawner() != spawner) return false;
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        var ownership = chunk.getAttached(TerrainMarkers.OWNERSHIP);
        var tombstones = chunk.getAttached(TerrainMarkers.TOMBSTONES);
        return marker != null && marker.complete() && marker.gameplay().contains(intent)
                && ownership != null && ownership.revision() == marker.gateRevision()
                && ownership.mask().contains(point)
                && (tombstones == null || !tombstones.contains(point));
    }
}
