package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ShoreSiteSearchTest {
    private static final String HASH = PlanningFixtures.HASH;
    private static final WorldRecipe RECIPE = AuthoredAccessTest.recipe(22, WallRecipeRules.WORKSTATIONS);
    private static final WorldRecipe LEGACY = AuthoredAccessTest.recipe(21, WallRecipeRules.WORKSTATIONS);
    private static final ColumnSample LAND = AnalyticTerrainOracle.dry(63);
    private static final ColumnSample WATER = AnalyticTerrainOracle.water(63, 18);

    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interiorDryColumnsSkipTiedFootprintsButKeepALaterFlatterSite(boolean unevenEdge) {
        var window = window(new int[]{0, 2048}, new int[][]{{840, 920}});
        // 三排疏点全为水，孔内第五排交错干湿。每次平移四格，最多仍是三孔十九列。
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            if (unevenEdge && x == 839 && z == 5) return AnalyticTerrainOracle.dry(67);
            return x >= 840 && x < 920 && (z != 5 || x % 2 == 0) ? WATER : LAND;
        };
        for (boolean batched : new boolean[]{false, true}) {
            var row = new java.util.HashSet<Integer>();
            var result = survey(RECIPE, window, 0, 2048, (x, z) -> {
                if (z == 5 && x >= 800 && x < 960) row.add(x);
                return terrain.apply(x, z);
            }, StructureObstacleIndex.empty(0), batched);
            var site = sluice(result);
            assertEquals((unevenEdge ? 884L : 880L) * 256, site.globalSQ8());
            assertEquals(new SluiceLayout.Flow(3, 19), flow(site, terrain));
            assertEquals(unevenEdge ? 87 : 83, row.size(), "仅首座和能够改善高差的新增四列需要逐列取证");
        }
    }

    @Test void blockedInteriorStillReportsNoSupportWhenNoSluiceFits() {
        var window = window(new int[]{0, 2048}, new int[][]{{840, 920}});
        var search = new AdaptiveSiteSearch(RECIPE, new SiteScheduler(RECIPE), StructureObstacleIndex.empty(0),
                window, 0, 2048L * 256);
        try (var terrain = new AnalyticTerrainOracle((x, z) ->
                x >= 840 && x < 920 && z != 5 ? WATER : LAND, false)) {
            while (!search.done()) search.advance(terrain);
        }
        var site = search.result().stream().filter(s -> s.id().kind() == SiteKind.SLUICE).findFirst().orElseThrow();
        assertEquals(SiteState.SUPPRESSED, site.state());
        assertEquals(Optional.of(BreakReason.NO_SUPPORT), site.reason());
    }

    @Test void aDryStripBetweenProbeRowsMovesTheSharedSluiceToThreeFlowingArches() {
        var window = window(new int[]{0, 2048, 4096}, new int[][]{{2008, 2088}});
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 2008 && x < 2088 && (z != 5 || x >= 2040) ? WATER : LAND;
        var old = sluice(survey(LEGACY, window, 0, 2048, terrain, StructureObstacleIndex.empty(0), false));
        assertEquals(2048L * 256, old.globalSQ8());
        assertEquals(2, flow(old, terrain).arches());
        var left = survey(RECIPE, window, 0, 2048, terrain, StructureObstacleIndex.empty(0), false);
        var right = survey(RECIPE, new GeometryWindow(window.segments().reversed(), window.prefixes().reversed()),
                2048, 4096, terrain, StructureObstacleIndex.empty(0), true);
        var tower = sluice(left);
        assertEquals(tower, sluice(right));
        assertEquals(old.id(), tower.id());
        assertEquals((2048L + 16) * 256, tower.globalSQ8());
        assertEquals(new SluiceLayout.Flow(3, 37), flow(tower, terrain));
    }

    @Test void unsupportedPiersAndProtectedLandOverrideAFullWidthChannel() {
        var window = window(new int[]{0, 2048}, new int[][]{{840, 920}});
        var gap = new ColumnSample(18, WATER.waterTopY(), WATER.bedTopY(), "minecraft:river", Quality.REFERENCE, false);
        var protection = StructureObstacleIndex.of(List.of(new StructureObstacleIndex.OwnedBox("minecraft:village",
                0, new BoundingBox(880, 0, 0, 880, 100, 0))), 0);
        for (var obstacles : List.of(protection, StructureObstacleIndex.empty(0))) {
            BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
                if (obstacles != protection && z == 3 && x == 880) return gap;
                return x >= 840 && x < 920 ? WATER : LAND;
            };
            var result = survey(RECIPE, window, 0, 2048, terrain, obstacles, true);
            assertTrue(result.sites.stream().noneMatch(s -> s.id().kind() == SiteKind.SLUICE));
        }
    }

    @Test void coastalPatrolRecoversLandmarksOnDryBanksWithoutClosingEitherSeaGap() {
        // 算法 21 实测四段里程、水面边界取整后投到直线等高地，单独验证排楼容量与取证量。
        int[] edges = {0, 2281, 4690, 6974, 9406};
        int[][] water = {{536,591}, {2006,2048}, {2397,2448}, {3299,3310}, {3310,4459}, {4459,4470},
                {4535,4546}, {4557,4560}, {5817,5840}, {6060,6155}, {6371,6440}, {6734,6738},
                {6760,6795}, {6795,6827}, {6827,6929}, {6981,6985}, {6985,7690}, {7690,7752}, {8259,8327}};
        var window = window(edges, water);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            for (var interval : water) if (x >= interval[0] && x < interval[1]) return WATER;
            return LAND;
        };
        var before = patrol(LEGACY, window, edges, terrain);
        var after = patrol(RECIPE, window, edges, terrain);
        var assets = EnumSet.noneOf(Asset.class);
        SiteRecord previous = null;
        for (var site : after.sites) {
            assets.add(ImportedSiteGeometry.asset(site.id()));
            long reach = ImportedSiteGeometry.reach(site.id()) * 256L;
            if (previous != null) {
                long previousEnd = previous.globalSQ8() + ImportedSiteGeometry.reach(previous.id()) * 256L;
                assertTrue(previousEnd <= site.globalSQ8() - reach, site.id().toString());
                assertFalse(SiteScheduler.overlaps(previous.bounds(), site.bounds()));
            }
            previous = site;
            for (var interval : water) {
                if (site.id().kind() == SiteKind.SLUICE && interval[1] - interval[0] <= 512) continue;
                assertTrue(site.globalSQ8() - reach >= interval[1] * 256L
                        || site.globalSQ8() + reach <= interval[0] * 256L, site.id().toString());
            }
        }
        assertTrue(assets.containsAll(List.of(Asset.LODGE, Asset.PASS, Asset.CAMP, Asset.CORNER_TOWER)), assets::toString);
        assertTrue(after.sites.size() >= before.sites.size());
        assertTrue(after.columns <= before.columns * 2, "调查列数 " + after.columns);
    }

    private static Survey patrol(WorldRecipe recipe, GeometryWindow window, int[] edges,
                                 BiFunction<Integer, Integer, ColumnSample> terrain) {
        var planned = new ArrayList<SiteRecord>();
        int columns = 0;
        for (int i = 0; i < edges.length - 1; i++) {
            int first = Math.max(0, i - 1), end = Math.min(edges.length - 1, i + 2);
            var local = new GeometryWindow(window.segments().subList(first, end), window.prefixes().subList(first, end));
            var result = survey(recipe, local, edges[i], edges[i + 1], terrain, StructureObstacleIndex.empty(0), true);
            // 跨缝楼体会由两段各提交一次，按冻结身份核实楼址、朝向和边界一致后再算一次占地。
            for (var site : result.sites) {
                var existing = planned.stream().filter(item -> item.id().equals(site.id())).findFirst();
                if (existing.isPresent()) assertEquals(existing.get(), site);
                else planned.add(site);
            }
            columns += result.columns;
        }
        System.out.println("SHORE algorithm=" + recipe.config().algorithmVersion() + " columns=" + columns
                + " sites=" + planned.stream().map(s -> ImportedSiteGeometry.asset(s.id()) + "@" + s.globalSQ8() / 256).toList());
        return new Survey(planned, columns);
    }

    private static SiteRecord sluice(Survey result) {
        return result.sites.stream().filter(s -> s.id().kind() == SiteKind.SLUICE).findFirst().orElseThrow();
    }

    private static SluiceLayout.Flow flow(SiteRecord site, BiFunction<Integer, Integer, ColumnSample> terrain) {
        var columns = new HashMap<Point2q, ColumnSample>();
        var b = site.bounds();
        for (int x = b.minX(); x < b.maxXExclusive(); x++) for (int z = b.minZ(); z < b.maxZExclusive(); z++)
            columns.put(new Point2q(x * 256L + 128, z * 256L + 128), terrain.apply(x, z));
        return SluiceLayout.flow(site, columns, true);
    }

    private record Survey(List<SiteRecord> sites, int columns) {}

    private static Survey survey(WorldRecipe recipe, GeometryWindow window, int from, int to,
                                 BiFunction<Integer, Integer, ColumnSample> terrain,
                                 StructureObstacleIndex obstacles, boolean batched) {
        var scheduler = new SiteScheduler(recipe);
        var search = new AdaptiveSiteSearch(recipe, scheduler, obstacles, window, from * 256L, to * 256L);
        try (var oracle = new AnalyticTerrainOracle(terrain, true); var memo = new ReferenceColumnMemo(65536)) {
            if (batched) AdaptiveSiteSearchTest.surveyBatches(search, oracle, memo, 16);
            else while (!search.done()) search.advance(oracle);
            var sites = scheduler.select(search.result(), from * 256L, to * 256L).stream()
                    .filter(s -> s.state() == SiteState.PLANNED).toList();
            search.reuseVerified(sites, new HashMap<>());
            return new Survey(sites, oracle.begun());
        }
    }

    private static GeometryWindow window(int[] edges, int[][] water) {
        var segments = new ArrayList<SegmentGeometry>();
        var prefixes = new ArrayList<PrefixSummary>();
        var prefix = PrefixSummaryIndex.origin();
        for (int i = 0; i < edges.length - 1; i++) {
            long start = edges[i], end = edges[i + 1];
            var evidence = new ArrayList<WaterEvidence>();
            for (var interval : water) {
                long a = Math.max(start, interval[0]), b = Math.min(end, interval[1]);
                if (a >= b) continue;
                long width = (interval[1] - interval[0]) * 256L;
                var kind = width > 512L * 256 ? WaterClass.WIDE : WaterClass.NARROW;
                evidence.add(new WaterEvidence(new ArcInterval((a - start) * 256, (b - start) * 256), kind,
                        width, width, 63, List.of(), List.of(), HASH));
            }
            var first = new Point2q(start * 256 + 128, 128);
            var last = new Point2q(end * 256 + 128, 128);
            long length = (end - start) * 256;
            var segment = new SegmentGeometry(new SegmentKey(RECIPE.recipeHash(), RECIPE.dimension(), i),
                    List.of(first, last), List.of(0L, length), evidence, i == edges.length - 2
                    ? Optional.of(new Terminal(i, length, TerminalKind.WORLD_LIMIT)) : Optional.empty(),
                    new Boundary(i, first, 84, HASH), new Boundary(i + 1, last, 84, HASH), 0, 0, HASH);
            segments.add(segment);
            prefixes.add(prefix);
            prefix = PrefixSummaryIndex.reduce(prefix, segment);
        }
        return new GeometryWindow(segments, prefixes);
    }
}
