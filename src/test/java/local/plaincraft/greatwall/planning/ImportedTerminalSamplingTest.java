package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 驱动正式调度器，验证首段遇海后空段仍能完成精采样聚合。 */
class ImportedTerminalSamplingTest {
    @TempDir Path directory;
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @Test void terminalFollowedByEmptyPlansStillPublishesTheActualFirstWall() throws Exception {
        var recipe = recipe();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x, z) -> x >= 1600 ? AnalyticTerrainOracle.water(64, 40)
                             : AnalyticTerrainOracle.dry(64), true),
                     new SegmentCacheStore(directory.resolve("cache"), recipe), io);
             var first = scheduler.requirePlan(0, Priority.PLAYER);
             var dead = scheduler.requirePlan(1, Priority.PLAYER)) {
            scheduler.startupPump();
            var live = first.future().get(30, TimeUnit.SECONDS);
            var after = dead.future().get(30, TimeUnit.SECONDS);
            assertEquals(0, live.geometry().terminal().orElseThrow().segment());
            assertTrue(live.stations().stations().size() > 2, "先证明首段确有施工墙线");
            assertEquals(0, after.prefix().terminal().orElseThrow().segment());
            assertTrue(after.stations().stations().isEmpty(), "必须走到客户端真实的终止空段");
            var sampling = scheduler.requireFineSamples(Priority.PLAYER);
            var index = assertDoesNotThrow(() -> sampling.get(30, TimeUnit.SECONDS),
                    "终止空段不能取消有效取证，也不能漏减计数使启动永远等待");
            assertTrue(index.size() > 100, "不能以空索引冒充采样成功");
            assertTrue(index.orderedColumns().stream().anyMatch(c -> c.x() < 1600),
                    "合法首段的实际地形证据必须交给正式编译");
        }
    }

    @Test void anEmptyActivePlanStillFailsInsteadOfBeingSilentlySkipped() {
        var recipe = recipe();
        var geometry = PlanningFixtures.geometry(recipe, 0, Optional.empty());
        var plan = new SegmentPlan(geometry, PrefixSummaryIndex.origin(),
                new StationTable(List.of(), List.of(), PlanningFixtures.HASH), List.of(), PlanningFixtures.HASH);
        assertThrows(IllegalArgumentException.class, () -> ImportedSamplePath.forSampling(plan));
    }

    @Test void landFirstProgressCountsTheFullWindowExactly() throws Exception {
        var old = AdaptiveSiteSearchTest.recipe();
        var hash = DeterministicHash.sha256(CanonicalCodec.recipe(old));
        var recipe = new WorldRecipe(old.instance(), hash, old.seed(), old.dimension(), old.frozenSpawn(),
                old.axis(), old.bounds(), old.config(), old.terrainHash(), old.paletteHash(), old.templatesHash(), hash);
        var settings = local.plaincraft.greatwall.config.GreatWallConfig.get();
        long length = settings.wallLengthBlocks();
        settings.setWallLengthBlocks(2100);
        local.plaincraft.greatwall.config.GreatWallConfig.freezeParameters();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x,z) -> AnalyticTerrainOracle.dry(64), true),
                     new SegmentCacheStore(directory.resolve("exact"), recipe), io)) {
            scheduler.startupPump();
            var index = scheduler.requireFineSamples(Priority.PLAYER).get(60, TimeUnit.SECONDS);
            assertTrue(index.size()>30_000, "两段实际墙和楼体必须有足够的非空取证");
            var stage = local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.FINE_SAMPLE;
            assertEquals(index.size(), local.plaincraft.greatwall.lifecycle.PrewarmProgress.subTotalFor(stage),
                    "不能用首段面积乘总段数，也不能重复计入收口附件");
            assertEquals(index.size(), local.plaincraft.greatwall.lifecycle.PrewarmProgress.subDoneFor(stage));
        } finally {
            settings.setWallLengthBlocks(length);
            local.plaincraft.greatwall.config.GreatWallConfig.freezeParameters();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2, 3})
    void aFiniteWallEndingInsideTheLastSegmentCompletesPreflight(int rotation) throws Exception {
        var base = ImportedSiteScheduleTest.recipe(3);
        var c = base.config();
        var config = new GenerationConfig(local.plaincraft.greatwall.model.WallRecipeRules.LAND_FIRST_PLANNING,
                3, c.segmentBlocks(), c.stationBlocks(), c.columnBudget(), c.carrierAmplitude(),
                c.corridorHalfWidth(), c.segmentBytes(), c.terrainBytes(), c.compiledBytes(), c.parametersHash());
        int[][] directions = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
        var axis = new Axis(base.axis().origin(), directions[rotation][0] * (1 << 30),
                directions[rotation][1] * (1 << 30));
        var draft = new WorldRecipe(base.instance(), base.wallId(), base.seed(), base.dimension(), base.frozenSpawn(),
                axis, base.bounds(), config, base.terrainHash(), base.paletteHash(), base.templatesHash(), base.recipeHash());
        var hash = DeterministicHash.sha256(CanonicalCodec.recipe(draft));
        var recipe = new WorldRecipe(draft.instance(), hash, draft.seed(), draft.dimension(), draft.frozenSpawn(),
                draft.axis(), draft.bounds(), config, draft.terrainHash(), draft.paletteHash(), draft.templatesHash(), hash);
        var settings = local.plaincraft.greatwall.config.GreatWallConfig.get();
        long length = settings.wallLengthBlocks();
        settings.setWallLengthBlocks(3000);
        local.plaincraft.greatwall.config.GreatWallConfig.freezeParameters();
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(recipe, () -> new AnalyticTerrainOracle(
                     (x, z) -> AnalyticTerrainOracle.dry(64), true),
                     new SegmentCacheStore(directory.resolve("finite"), recipe), io);
             var first = scheduler.requirePlan(0, Priority.PLAYER);
             var last = scheduler.requirePlan(1, Priority.PLAYER)) {
            scheduler.startupPump();
            var plans = List.of(first.future().get(60, TimeUnit.SECONDS), last.future().get(60, TimeUnit.SECONDS));
            var terminal = plans.getLast().geometry().terminal().orElseThrow();
            assertEquals(TerminalKind.WORLD_LIMIT, terminal.kind());
            assertTrue(terminal.localSQ8() < plans.getLast().geometry().localSQ8().getLast());
            var terrain = scheduler.requireFineSamples(Priority.PLAYER).get(60, TimeUnit.SECONDS);
            try (var prepared = StartupCapEvidence.prepare(plans, terrain, List.of(),
                    ImportedProductionPlanTest.planner(recipe), scheduler, () -> {}).get(60, TimeUnit.SECONDS)) {
                assertTrue(prepared.terrain().exact());
                var end = local.plaincraft.greatwall.geometry.ArcLength.pointAt(
                        plans.getLast().geometry(), terminal.localSQ8());
                for (var column : prepared.terrain().columns()) {
                    if (terrain.contains(column.x(), column.z())) continue;
                    long dx = column.x() * 256L + 128 - end.xQ8();
                    long dz = column.z() * 256L + 128 - end.zQ8();
                    long pastEnd = local.plaincraft.greatwall.geometry.FixedMath.roundDiv(
                            dx * recipe.axis().exQ30() + dz * recipe.axis().ezQ30(), 1L << 30);
                    assertTrue(pastEnd <= 64L * 256,
                            "只允许真实收口附件补列，不得采样终点后的废弃墙带: " + column);
                }
                var lastPlan = plans.getLast();
                var window = new PlanWindow(List.of(lastPlan));
                long endArc = local.plaincraft.greatwall.model.WallRecipeRules.activeEnd(lastPlan);
                long lastCell = Math.floorDiv(endArc, 64L * 256);
                var context = new PlanningCompileContext(prepared.terrain(), List.of());
                var provider = new PlanningColumnProvider(prepared.terrain());
                var projection = new local.plaincraft.greatwall.component.ImportedRibbonProjection(
                        lastPlan.stations().stations(), lastPlan.sites());
                int wallVoxels = 0;
                for (long arc = lastCell - 1; arc <= lastCell; arc++) {
                    var key = new CellKey(recipe.recipeHash(), recipe.dimension(), arc);
                    var reads = prepared.coverage().prepareOwners(window).forCell(key);
                    var work = new PlanningOwnerIndex.CellWork(key, reads, lastPlan, window, true);
                    var actual = prepared.realization().resolve(context.input(work, provider.columnsFor(reads)));
                    wallVoxels += actual.components().stream().mapToInt(component -> component.voxels().size()).sum();
                    for (var component : actual.components())
                        if (component.id().kind() == SiteKind.WALL)
                            for (var voxel : component.voxels())
                                assertTrue(projection.contract(voxel.pos().x(), voxel.pos().z()).globalSQ8() < endArc);
                }
                assertTrue(wallVoxels > 0, "正式实现仍须保留终点前的墙和收口");
            }
        } finally {
            settings.setWallLengthBlocks(length);
            local.plaincraft.greatwall.config.GreatWallConfig.freezeParameters();
        }
    }

    /** 构造模板配方并重算语义哈希，使夹具能够进入正式采样链。 */
    private static WorldRecipe recipe() {
        var old = PlanningFixtures.recipe(0, 1 << 30, 0, 7000);
        var c = old.config();
        var config = new GenerationConfig(c.algorithmVersion(), 2, c.segmentBlocks(), c.stationBlocks(),
                c.columnBudget(), c.carrierAmplitude(), c.corridorHalfWidth(),
                c.segmentBytes(), c.terrainBytes(), c.compiledBytes(), c.parametersHash());
        var draft = new WorldRecipe(old.instance(), old.wallId(), old.seed(), old.dimension(),
                old.frozenSpawn(), old.axis(), old.bounds(), config, old.terrainHash(),
                old.paletteHash(), old.templatesHash(), old.recipeHash());
        var hash = DeterministicHash.sha256(CanonicalCodec.recipe(draft));
        return new WorldRecipe(draft.instance(), draft.wallId(), draft.seed(), draft.dimension(),
                draft.frozenSpawn(), draft.axis(), draft.bounds(), config, draft.terrainHash(),
                draft.paletteHash(), draft.templatesHash(), hash);
    }
}
