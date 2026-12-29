package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.BiFunction;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.HydrologyClassifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** 从分段选线一直检查到水文超覆盖，避免只测控制点漏掉两站之间的水面。 */
class LandCorridorTest {
    private static final WorldRecipe RECIPE = AdaptiveSiteSearchTest.recipe();
    private static final ColumnSample PLAINS = AnalyticTerrainOracle.dry(64);
    private static final ColumnSample WATER = AnalyticTerrainOracle.water(63, 30);

    @ParameterizedTest
    @ValueSource(ints = {1016, 1024, 1032})
    void narrowSpurUsesTheActualDistanceBetweenShiftedRows(int peak) {
        int[] survey = new int[257];
        java.util.Arrays.fill(survey, 64);
        survey[peak / 8] = 164;
        var route = new TerrainBypass(0, 0, survey, true);
        var rows = new java.util.TreeMap<Integer, java.util.Set<Integer>>();
        boolean done;
        do {
            int x = route.along(), z = route.across();
            rows.computeIfAbsent(x, unused -> new java.util.HashSet<>()).add(z * 256);
            done = route.accept(x == peak && Math.abs(z) < 116 ? 164 : 64, false, false);
        } while (!done);
        assertEquals(64, rows.size(), "移探针不增加粗测截面");
        assertTrue(rows.containsKey(peak));
        assertTrue(Math.abs(route.guideQ8(peak)) >= 140 * 256, "窄脊旁留足墙缘");
        for (var row : rows.entrySet()) {
            assertTrue(row.getValue().contains(route.guideQ8(row.getKey())), "引导线经过实际采样点");
        }
        for (int x = 8; x <= 2048; x += 8) {
            assertTrue(Math.abs(route.guideQ8(x) - route.guideQ8(x - 8)) <= 6 * 256, "短行也满足横移上限");
        }
    }

    @ParameterizedTest
    @CsvSource({"-1,true", "1,true", "-1,false", "1,false"})
    void sampleOnlyTheUncertainWallEdgeAndDistinguishOneBlockOfShore(int side, boolean river) {
        for (int boundary : new int[] {5, 6}) {
            var route = new LandCorridor(local.plaincraft.greatwall.config.GreatWallConfig.parameters(),
                    0, 0, 0, 1, true);
            int edgeReads = 0;
            while (true) {
                int u = route.along(), v = side * route.across();
                boolean near = u >= 864 && u <= 920;
                if (route.routing() && v == 5 && near) edgeReads++;
                boolean beyond = near && v >= boundary;
                if (route.accept(beyond && !river ? 184 : 64, false, beyond && river)) break;
            }
            assertEquals(8, edgeReads, "八个可疑截面每处只补一次同侧墙缘");
            for (int u = 864; u <= 920; u += 8) {
                long lateral = side * route.offsetQ8(u);
                if (boundary == 6) assertEquals(0, lateral, "完整十一格的干岸保留直线");
                else assertTrue(lateral < 0, "第五格压水或撞山时向内收线");
            }
        }
    }

    @Test void flatGroundNeedsNoAdditionalShoulderReads() {
        int[] reads = new int[2];
        for (int mode = 0; mode < 2; mode++) {
            var route = new LandCorridor(local.plaincraft.greatwall.config.GreatWallConfig.parameters(),
                    0, 0, 0, 1, mode == 1);
            do { reads[mode]++; } while (!route.accept(64, false, false));
        }
        assertEquals(reads[0], reads[1]);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void oppositeFarBanksCoordinateBeforeSegmentsAreGenerated(int side) {
        int originX = RECIPE.axis().origin().x(), originZ = RECIPE.axis().origin().z();
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            int along = x - originX, across = side * (z - originZ);
            if (along >= 1400 && along < 2700 && across > -1496) return WATER;
            if (along >= 3400 && along < 4700 && across < 1496) return WATER;
            return PLAINS;
        };
        var middle = plan(1, terrain, 64, 80_000);
        var right = plan(2, terrain, 1, 80_000);
        var left = plan(0, terrain, 4096, 80_000);
        assertEquals(left.end(), middle.start());
        assertEquals(middle.end(), right.start());
        assertEquals(middle, plan(1, terrain, 1, 80_000), "乱序和分片大小不能改变共享接缝");
        for (var route : List.of(left, middle, right)) {
            assertEquals(route.start().point(), route.points().getFirst());
            assertEquals(route.end().point(), route.points().getLast());
            for (int i = 1; i < route.points().size(); i++) {
                var a = route.points().get(i - 1);
                var b = route.points().get(i);
                long forward = b.xQ8() - a.xQ8(), lateral = b.zQ8() - a.zQ8();
                assertTrue(forward > 0);
                assertTrue(Math.abs(lateral) <= forward * Math.tan(Math.toRadians(40)),
                        "极端岸线也必须遵守生产40度航向");
            }
        }
        // 两条强制反向的岸线之间只有七百格纵向陆地，不能把不可避免的涉水抹成干岸。
        assertTrue(middle.points().stream().anyMatch(point -> terrain.apply(
                FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8())).waterTopY().isPresent()));
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            var classifier = new HydrologyClassifier(512);
            var cursor = classifier.begin(new RouteNeighborhood(middle, Optional.of(left),
                    Optional.of(right)), oracle, 96_000, true);
            while (!cursor.done()) classifier.advance(cursor, 256);
            assertFalse(classifier.finish(cursor).isEmpty(), "涉水接边必须保留给正式水文与填基链");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void oppositeBanksUseFractionalReachWithoutExceedingTheProductionHeading(int side) {
        int originX = RECIPE.axis().origin().x(), originZ = RECIPE.axis().origin().z();
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            int along = x - originX, across = side * (z - originZ);
            if (along >= 1400 && along < 2700 && across > -816) return WATER;
            if (along >= 3400 && along < 4700 && across < 816) return WATER;
            return PLAINS;
        };
        // 先算中段，再反向补两邻段，接缝选择不能依赖请求顺序。
        var middle = plan(1, terrain, 64, 50_000);
        var right = plan(2, terrain, 1, 50_000);
        var left = plan(0, terrain, 64, 50_000);
        assertEquals(left.end(), middle.start());
        assertEquals(middle.end(), right.start());
        assertEquals(-side * 832L * 256, middle.start().point().zQ8() - originZ * 256L);
        assertEquals(side * 832L * 256, middle.end().point().zQ8() - originZ * 256L);
        for (var route : List.of(left, middle, right)) {
            for (int i = 1; i < route.points().size(); i++) {
                var a = route.points().get(i - 1);
                var b = route.points().get(i);
                long forward = b.xQ8() - a.xQ8(), lateral = b.zQ8() - a.zQ8();
                assertTrue(forward > 0);
                assertTrue(Math.abs(lateral) <= forward * Math.tan(Math.toRadians(40)),
                        "真实发线的逐格航向须满足原有40度包络");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"-832,832", "832,-832", "-1512,152", "1512,-152"})
    void oppositeCertifiedSeamsRemainReachable(int start, int end) {
        var corridor = new LandCorridor(local.plaincraft.greatwall.config.GreatWallConfig.parameters(), start, end);
        boolean done = false;
        int samples = 0;
        while (!done) {
            assertTrue(++samples < 30_000, "接缝路径须在有限的逐列采样内结案");
            done = corridor.accept(70, false, false);
        }
        assertEquals(start * 256L, corridor.offsetQ8(0));
        assertEquals(end * 256L, corridor.offsetQ8(2048));
        for (int i = 1; i <= 2048; i++) {
            assertTrue(Math.abs(corridor.offsetQ8(i) - corridor.offsetQ8(i - 1))
                            <= 256 * Math.tan(Math.toRadians(40)),
                    "接缝之间仍须遵守正式逐格航向");
        }
    }

    @Test void aStandaloneCorridorCannotCertifyAnImpossibleOppositeBankPair() {
        assertThrows(IllegalArgumentException.class, () -> new LandCorridor(
                local.plaincraft.greatwall.config.GreatWallConfig.parameters(), -1512, 1512));
    }

    @Test void oneDistantWetColumnDoesNotFavorAThousandBlockDetourForASmallHeightGain() {
        var seam = new LandSeam();
        int samples = 0;
        boolean done = false;
        while (!done) {
            int along = seam.along(), across = seam.across();
            boolean wet = along == 400 && across == 0;
            int ground = across == 0 ? 70 : Math.abs(across - 1512) <= 8 ? 72 : 85;
            done = seam.accept(ground, false, wet);
            assertTrue(++samples < 2000);
        }
        assertTrue(Math.abs(seam.result()) <= 32, "附近完整干岸应优于仅低十三格的千格远岸");
    }

    @ParameterizedTest
    @CsvSource({"2300,640", "2400,1000", "2500,1000", "2600,1280", "3400,640", "3400,1000", "3400,1280"})
    void wideLakeRoutesKeepTheirSharedBoundaryEvenWhenThePreferredBankChanges(int last, int halfWidth) {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 1400 && x < last && Math.abs(z) < halfWidth ? WATER : PLAINS;
        var first = plan(0, terrain, 64, 40_000);
        var second = plan(1, terrain, 1, 40_000);
        assertEquals(first.end(), second.start());
        for (var route : List.of(first, second)) {
            assertEquals(route.start().point(), route.points().getFirst());
            assertEquals(route.end().point(), route.points().getLast(), "实际端点必须与相邻段共用接缝");
            for (int i = 1; i < route.points().size(); i++) {
                var a = route.points().get(i - 1);
                var b = route.points().get(i);
                assertTrue(FixedMath.hypotQ8(b.xQ8() - a.xQ8(), b.zQ8() - a.zQ8()) <= 2 * 256,
                        "接边不能靠瞬移或一站急折恢复");
            }
        }
        assertEquals(first.points().getLast(), second.points().getFirst());
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            var classifier = new HydrologyClassifier(512);
            assertDoesNotThrow(() -> classifier.begin(new RouteNeighborhood(first, Optional.empty(),
                    Optional.of(second)), oracle, 96_000, true));
        }
    }

    @Test
    void anUnavoidableLakeKeepsSharedSeamsAndContinuousWaterEvidence() {
        var lake = new ColumnSample(61, OptionalInt.of(63), OptionalInt.of(61),
                "example:lake", Quality.REFERENCE, false);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 1400 && x < 4400 ? lake : PLAINS;
        var first = plan(0, terrain, 64, 30_000);
        var second = plan(1, terrain, 1, 30_000);
        assertEquals(first.end(), second.start());
        assertEquals(first.points().getLast(), second.points().getFirst());
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            var classifier = new HydrologyClassifier(512);
            var cursor = classifier.begin(new RouteNeighborhood(first, Optional.empty(), Optional.of(second)),
                    oracle, 96_000, true);
            while (!cursor.done()) classifier.advance(cursor, 256);
            var water = classifier.finish(cursor);
            assertFalse(water.isEmpty());
            assertTrue(water.stream().allMatch(span -> span.classification() == WaterClass.NARROW),
                    "无法绕开的可信湖水应连续填基，不能套用海洋收口或旧水门阈值");
        }
    }

    @Test void adjacentShoulderColumnsKeepTheirOwnTerrainEvidence() {
        var corridor = new LandCorridor(local.plaincraft.greatwall.config.GreatWallConfig.parameters(), 0, 0);
        var shoulders = new java.util.HashSet<Integer>();
        boolean surveyed = false;
        boolean done = false;
        while (!done) {
            int along = corridor.along(), across = corridor.across();
            if (surveyed && along == 0) shoulders.add(across);
            if (along == 2048) surveyed = true;
            done = corridor.accept(64, false, false);
        }
        // 四格间隔的两翼与中线都必须独立取证，转向限额不能改变缓存横坐标分辨率。
        assertEquals(java.util.Set.of(0, -8, 8, -4, 4), shoulders);
    }

    @Test void selectsTheDryLaneFourBlocksFromAWetCenter() {
        var corridor = new LandCorridor(local.plaincraft.greatwall.config.GreatWallConfig.parameters(), 0, 0);
        boolean done = false;
        while (!done) {
            int along = corridor.along(), across = corridor.across();
            boolean wet = along >= 800 && along <= 1000 && (across < -7 || across >= -1);
            done = corridor.accept(64, false, wet);
        }
        // 唯一近岸干地在负四格处，不能借用零格处的水域记录而把可行岸线丢掉。
        assertEquals(-4L * 256, corridor.offsetQ8(960));
    }

    @ParameterizedTest
    @ValueSource(ints = {1800, 1801, 1806, 1812})
    void avoidsTenWetBlocksEvenBetweenTwoOldControlPoints(int first) {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= first && x < first + 10 && Math.abs(z) < 4 ? WATER : PLAINS;
        var route = plan(0, terrain, 1);
        assertEquals(route, plan(0, terrain, 4096));
        assertDry(route, terrain);
        assertTrue(route.localSQ8().getLast() < 2060L * 256, "窄水坑应在近岸绕行");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 1})
    void beginsTurningBeforeAWideLakeAndTakesTheOnlyDryBank(int side) {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 1650 && x < 2020 && side * z < 160 ? WATER : PLAINS;
        var route = plan(0, terrain, 64);
        assertDry(route, terrain);
        assertTrue(side * route.points().get(650).zQ8() >= 160L * 256);
        assertTrue(route.localSQ8().getLast() < 2250L * 256, () -> "路长=" + route.localSQ8().getLast() / 256.0);
    }

    @Test void aWetSeamUsesTheSameDryOffsetWhenSegmentsArePlannedInReverseOrder() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            if (x >= 3037 && x < 3057 && Math.abs(z) < 4) return WATER;
            return z == 0 ? PLAINS : AnalyticTerrainOracle.dry(84);
        };
        var right = plan(1, terrain, 64);
        var left = plan(0, terrain, 1);
        assertEquals(left.end(), right.start());
        assertEquals(104, left.end().walkY(), "接缝高度必须来自实际岸边的地表");
        assertEquals(left.end().point(), left.points().getLast());
        assertEquals(right.start().point(), right.points().getFirst());
        for (int i = 0; i <= 16; i++) {
            assertEquals(left.end().point().zQ8(), left.points().get(2048 - i).zQ8());
            assertEquals(left.end().point().zQ8(), right.points().get(i).zQ8());
        }
        assertDry(left, terrain);
        assertDry(right, terrain);
    }

    @Test void shiftsTheSharedSeamToCarryTheWallAroundASevenHundredBlockLake() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 2650 && x < 3350 && Math.abs(z) < 350 ? WATER : PLAINS;
        var first = plan(0, terrain, 64);
        var second = plan(1, terrain, 1);
        assertEquals(first.end(), second.start());
        assertNotEquals(0, first.end().point().zQ8(), "宽湖应允许把同一偏移传到下一段，而非硬压回中轴 " + first.end());
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void carriesTheSharedSeamToASixHundredFortyBlockBank() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 2800 && x < 5000 && Math.abs(z) < 640 ? WATER : PLAINS;
        var first = plan(0, terrain, 64, 16_000);
        var second = plan(1, terrain, 1, 16_000);
        assertEquals(first.end(), second.start());
        assertTrue(Math.abs(first.end().point().zQ8()) >= 640L * 256,
                "跨段接缝应延续已认证的640格干岸，而非落回水体中 " + first.end());
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void carriesTheSharedSeamPastTheLastPreviouslyCertifiedBank() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 2800 && x < 5000 && Math.abs(z) < 696 ? WATER : PLAINS;
        var first = plan(0, terrain, 64, 18_000);
        var second = plan(1, terrain, 1, 18_000);
        assertEquals(first.end(), second.start());
        assertEquals(704L * 256, Math.abs(first.end().point().zQ8()),
                "接缝中心和两翼都要离开696格水面，且必须落在已取证的扩展窗口内 " + first.end());
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void carriesTheSharedSeamBeyondThePreviousEvidenceWindow() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 2800 && x < 5000 && Math.abs(z) < 880 ? WATER : PLAINS;
        var first = plan(0, terrain, 64, 22_000);
        var second = plan(1, terrain, 1, 22_000);
        assertEquals(first.end(), second.start());
        assertTrue(Math.abs(first.end().point().zQ8()) >= 880L * 256,
                () -> "超过旧采样边界的水面需要携带新认证岸线 " + first.end()
                        + " 最大横移=" + first.points().stream().mapToLong(p -> Math.abs(p.zQ8())).max().orElse(0) / 256
                        + " 采样=" + first.searchColumns());
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void carriesTheSharedSeamAroundATwoThousandBlockLake() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 2800 && x < 5000 && Math.abs(z) < 1000 ? WATER : PLAINS;
        var first = plan(0, terrain, 64, 30_000);
        var second = plan(1, terrain, 1, 30_000);
        assertEquals(first.end(), second.start());
        assertTrue(Math.abs(first.end().point().zQ8()) >= 1000L * 256,
                () -> "2000格湖的接缝必须到达已认证岸地 " + first.end()
                        + " 最大横移=" + first.points().stream().mapToLong(p -> Math.abs(p.zQ8())).max().orElse(0) / 256
                        + " 采样=" + first.searchColumns());
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void carriesTheSharedSeamAroundAThreeThousandBlockLake() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 3200 && x < 6200 && Math.abs(z) < 1500 ? WATER : PLAINS;
        var first = plan(0, terrain, 64, 40_000);
        var second = plan(1, terrain, 1, 40_000);
        assertEquals(first.end(), second.start());
        assertTrue(Math.abs(first.end().point().zQ8()) >= 1500L * 256,
                () -> "3000格湖的接缝必须到达已认证岸地 " + first.end()
                        + " 最大横移=" + first.points().stream().mapToLong(p -> Math.abs(p.zQ8())).max().orElse(0) / 256
                        + " 采样=" + first.searchColumns());
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void unknownWaterEdgeDoesNotReplaceTheCertifiedWideLakeBank() {
        var unknown = new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.CENSORED, true);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            if (x < 2800 || x >= 5000) return PLAINS;
            int across = Math.abs(z);
            if (across < 840) return WATER;
            if (across < 872) return unknown;
            return PLAINS;
        };
        var first = plan(0, terrain, 64, 22_000);
        var second = plan(1, terrain, 1, 22_000);
        assertEquals(first.end(), second.start());
        assertTrue(Math.abs(first.end().point().zQ8()) >= 880L * 256,
                "未知岸带不能作为可施工岸线 " + first.end());
        assertDry(first, terrain);
        assertDry(second, terrain);
        for (var route : List.of(first, second)) {
            for (var point : route.points()) {
                var sample = terrain.apply(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8()));
                assertEquals(Quality.REFERENCE, sample.quality(), () -> "路线经过缺证地形 " + point);
                assertFalse(sample.upperCensored(), () -> "路线经过截顶地形 " + point);
            }
        }
    }

    @Test void choosesTheLowerCertifiedBankWhenShoreHeightsDiffer() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            if (x >= 2800 && x < 5000 && Math.abs(z) < 640) return WATER;
            if (x >= 2800 && x < 5000 && z < -640) return AnalyticTerrainOracle.dry(88);
            return PLAINS;
        };
        var first = plan(0, terrain, 64, 18_000);
        var second = plan(1, terrain, 1, 18_000);
        assertEquals(first.end(), second.start());
        int seamX = FixedMath.floorBlock(first.end().point().xQ8());
        int seamZ = FixedMath.floorBlock(first.end().point().zQ8());
        assertEquals(64, terrain.apply(seamX, seamZ).groundTopY(),
                "同样干燥的岸线应优先选择低高差一侧 " + first.end());
        assertEquals(84, first.end().walkY(), "低岸接缝保留二十格墙体净空");
        assertDry(first, terrain);
        assertDry(second, terrain);
    }

    @Test void unknownShoreColumnsDoNotReplaceTheCertifiedBank() {
        var unknown = new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.CENSORED, true);
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) -> {
            if (x < 2800 || x >= 5000) return PLAINS;
            int across = Math.abs(z);
            if (across < 640) return WATER;
            if (across < 672) return unknown;
            return PLAINS;
        };
        var first = plan(0, terrain, 64, 18_000);
        var second = plan(1, terrain, 1, 18_000);
        assertEquals(first.end(), second.start());
        assertEquals(696L * 256, Math.abs(first.end().point().zQ8()),
                "缺证岸带不能作为干岸，接缝应延续到下一处已认证岸线 " + first.end());
        assertDry(first, terrain);
        assertDry(second, terrain);
        for (var route : List.of(first, second)) {
            for (var point : route.points()) {
                int x = FixedMath.floorBlock(point.xQ8());
                int z = FixedMath.floorBlock(point.zQ8());
                var sample = terrain.apply(x, z);
                assertEquals(Quality.REFERENCE, sample.quality(), () -> "路线经过缺证地形 " + point);
                assertFalse(sample.upperCensored(), () -> "路线经过截顶地形 " + point);
            }
        }
    }

    @Test void takesTheDryBankAroundTheRecordedWideLakeSample() {
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= 1650 && x < 2020 && Math.abs(z) < 350 ? WATER : PLAINS;
        var route = plan(0, terrain, 64);
        assertDry(route, terrain);
    }

    @Test void surveysTheDryBankBeyondTheFormerFiveHundredTwelveBlockSearchLimit() {
        var corridor = new LandCorridor(local.plaincraft.greatwall.config.GreatWallConfig.parameters(), 0, 0);
        int maximumAcross = 0;
        boolean done = false;
        while (!done) {
            int along = corridor.along();
            int across = corridor.across();
            maximumAcross = Math.max(maximumAcross, Math.abs(across));
            boolean wet = along >= 640 && Math.abs(across) < 640;
            done = corridor.accept(64, false, wet);
        }
        assertTrue(maximumAcross >= 640, "宽水取证没有越过原512格搜索边界");
    }

    @ParameterizedTest
    @CsvSource({"-35,4", "20,4", "-139,64", "137,64"})
    void aDrySeamStillAllowsRoomToTurnPastNearbyWater(int offset, int halfWidth) {
        int first = 3048 + offset;
        BiFunction<Integer, Integer, ColumnSample> terrain = (x, z) ->
                x >= first && x < first + 10 && Math.abs(z) < halfWidth ? WATER : PLAINS;
        var left = plan(0, terrain, 64);
        var right = plan(1, terrain, 1);
        assertEquals(left.end(), right.start());
        assertDry(left, terrain);
        assertDry(right, terrain);
    }

    @Test void flatPlainsAndAnUnavoidableSeaBothStayStraightWithinBudget() {
        var sea = new ColumnSample(30, OptionalInt.of(63), OptionalInt.of(30),
                "pack:deep_sea", Quality.REFERENCE, false);
        for (var column : List.of(PLAINS, sea)) {
            var route = plan(0, (x, z) -> column, 64, 16_000);
            assertEquals(2048L * 256, route.localSQ8().getLast());
            // 扩到1536格岸地候选后，全湿海域仍受固定搜索上限约束。
            assertTrue(route.searchColumns() < 18_000, () -> "search columns=" + route.searchColumns());
        }
    }

    @Test void aTruncatedProbeCannotBeatTheCertifiedDryBank() {
        var unknown = new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                "minecraft:plains", Quality.CENSORED, true);
        var route = plan(0, (x, z) -> x >= 1800 && x < 1850 && z < 20 ? unknown : PLAINS, 64);
        assertTrue(route.points().get(820).zQ8() >= 20L * 256);
    }

    private static RouteShape plan(int segment, BiFunction<Integer, Integer, ColumnSample> terrain, int slice) {
        return plan(segment, terrain, slice, 12_000);
    }

    private static RouteShape plan(int segment, BiFunction<Integer, Integer, ColumnSample> terrain, int slice,
                                   int maximumSamples) {
        var planner = new RidgePlanner(RECIPE, new AnchorField(RECIPE));
        var key = new SegmentKey(RECIPE.recipeHash(), RECIPE.dimension(), segment);
        try (var oracle = new AnalyticTerrainOracle(terrain, slice > 1)) {
            var cursor = planner.begin(key, oracle);
            while (planner.advance(cursor, slice) != WorkState.DONE) {}
            var route = planner.finish(cursor);
            assertEquals(0, route.degradation());
            assertEquals(2049, route.points().size());
            assertTrue(oracle.begun() < maximumSamples, () -> "terrain samples=" + oracle.begun());
            return route;
        }
    }

    private static void assertDry(RouteShape route, BiFunction<Integer, Integer, ColumnSample> terrain) {
        for (var point : route.points()) {
            int x = FixedMath.floorBlock(point.xQ8()), z = FixedMath.floorBlock(point.zQ8());
            assertTrue(terrain.apply(x, z).waterTopY().isEmpty(), () -> "中线入水 " + point + " 控制点="
                    + route.points().stream().filter(sample -> {
                        int along = FixedMath.floorBlock(sample.xQ8());
                        return along >= 1600 && along <= 1712 && along % 8 == 0;
                    }).toList());
        }
        var hydro = new HydrologyClassifier(512);
        try (var oracle = new AnalyticTerrainOracle(terrain, true)) {
            var cursor = hydro.begin(new RouteNeighborhood(route, Optional.empty(), Optional.empty()),
                    oracle, 96_000, true);
            while (!cursor.done()) hydro.advance(cursor, 64);
            assertEquals(List.of(), hydro.finish(cursor));
        }
    }
}
