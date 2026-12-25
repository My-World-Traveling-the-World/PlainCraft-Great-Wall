package local.plaincraft.greatwall.terrain;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import local.plaincraft.greatwall.component.EndCap;
import local.plaincraft.greatwall.component.WallSection;
import local.plaincraft.greatwall.decay.BiomePaletteIndex;
import local.plaincraft.greatwall.decay.DecayField;
import local.plaincraft.greatwall.decay.PaletteResolver;
import local.plaincraft.greatwall.decay.PaletteTypes;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

/** 同窗跨段和计划换版的材料应与独立编译相同，不能由第一次解析顺序决定。 */
class RealizationMaterialCacheTest {
    private static final String H = "a".repeat(64);

    @Test void oneWindowKeepsEachSegmentsMaterialWhenItsCellsAreInterleaved() {
        var plains = input(0, "minecraft:plains");
        var desert = input(1, "minecraft:desert");
        var expectedPlains = planner().resolve(plains);
        var expectedDesert = planner().resolve(desert);
        assertSandstoneWall(expectedDesert);
        try (var window = planner().openWindow()) {
            assertEquals(signatures(expectedPlains), signatures(window.resolve(plains)));
            assertEquals(signatures(expectedDesert), signatures(window.resolve(desert)),
                    "后段普通墙必须使用自己的冻结群系材料");
            assertEquals(signatures(expectedPlains), signatures(window.resolve(plains)),
                    "回查前段不能被后段的材料替换");
        }
        try (var reversed = planner().openWindow()) {
            assertEquals(signatures(expectedDesert), signatures(reversed.resolve(desert)));
            assertEquals(signatures(expectedPlains), signatures(reversed.resolve(plains)),
                    "窗口首次处理哪段不能改变另一段的施工材料");
        }
    }

    @Test void replacementPlanAtTheSameCellUsesItsOwnFrozenBiomeKeys() {
        var original = input(0, "minecraft:plains");
        var replacement = input(0, "minecraft:desert");
        assertEquals(original.key(), replacement.key());
        var expected = planner().resolve(replacement);
        assertSandstoneWall(expected);
        try (var window = planner().openWindow()) {
            window.resolve(original);
            assertEquals(signatures(expected), signatures(window.resolve(replacement)),
                    "同单元换计划实例时材料必须随冻结站表更新");
            window.clearCompiledBuildings();
            assertEquals(0, window.windowMemoStats().total());
            assertEquals(signatures(expected), signatures(window.resolve(replacement)));
        }
    }

    @Test void directPlannerResolvesTheCurrentPlanOnEveryCall() {
        var shared = planner();
        shared.resolve(input(0, "minecraft:plains"));
        var desert = input(1, "minecraft:desert");
        assertEquals(signatures(planner().resolve(desert)), signatures(shared.resolve(desert)),
                "独立实现器也不能保留上次输入的材料");
    }

    @Test void revisitingAPlanReusesItsRibbonAndClosingReleasesIt() {
        var plan = input(0, "minecraft:desert").plans().plans().getFirst();
        var ribbon = List.of(
                new PaletteTypes.BiomeStation(0, "minecraft:desert", PaletteTypes.Variant.SANDSTONE),
                new PaletteTypes.BiomeStation(Long.MAX_VALUE / 8, "minecraft:desert", PaletteTypes.Variant.SANDSTONE));
        try (var window = planner().openWindow()) {
            assertSame(ribbon, window.materials(plan, () -> ribbon));
            assertEquals(192, window.windowMemoStats().derivedBytes());
            assertSame(ribbon, window.materials(plan, () -> fail("同计划重复查询应复用材料带")));
            assertEquals(192, window.windowMemoStats().derivedBytes(), "命中不重复计账");
            var copy = new SegmentPlan(plan.geometry(), plan.prefix(), plan.stations(), plan.sites(), plan.hash());
            assertSame(ribbon, window.materials(copy, () -> ribbon));
            assertEquals(384, window.windowMemoStats().derivedBytes(), "内容相等的独立计划仍各自持有缓存");
            window.clearCompiledBuildings();
            assertEquals(0, window.windowMemoStats().total());
            assertSame(ribbon, window.materials(plan, () -> ribbon));
            assertEquals(192, window.windowMemoStats().derivedBytes(), "清理后可以重新计算材料带");
        }
    }

    private static List<String> signatures(RealizationCell cell) {
        return cell.components().stream().map(ComponentVoxels::hash).toList();
    }

    private static void assertSandstoneWall(RealizationCell cell) {
        var walls = cell.components().stream().filter(c -> c.id().kind() == SiteKind.WALL).toList();
        assertFalse(walls.isEmpty(), "反例必须实际编译普通墙");
        assertTrue(walls.stream().flatMap(c -> c.voxels().stream())
                .anyMatch(v -> v.state().id().contains("sandstone")),
                "独立编译的沙漠墙必须实际使用砂岩");
    }

    private static RealizationPlanner planner() {
        var catalog = PaletteResolver.defaults();
        var index = new BiomePaletteIndex(new PaletteTypes.Snapshot(
                Set.of("minecraft:desert"), Set.of(), Set.of(), catalog, catalog.hash()));
        var palette = new PaletteResolver(0, catalog);
        var decay = new DecayField(0);
        return new RealizationPlanner(null, new SurfaceProbe(), index, Map.of(
                SiteKind.WALL, new WallSection(decay, palette),
                SiteKind.END_CAP, new EndCap(decay, palette)));
    }

    private static RealizationPlanner.Input input(int segment, String biome) {
        int offset = segment * 1024;
        long from = offset * 256L;
        var start = new Boundary(segment, new Point2q(from, 0), 84, H);
        var end = new Boundary(segment + 1, new Point2q(from + 1024 * 256L, 0), 84, H);
        var geometry = new SegmentGeometry(new SegmentKey(H, "minecraft:overworld", segment),
                List.of(start.point(), end.point()), List.of(0L, 1024 * 256L),
                List.of(), Optional.empty(), start, end, 0, 0, H);
        var stations = new ArrayList<Station>();
        var biomes = new HashMap<Long, String>();
        for (int x = offset; x <= offset + 1024; x += 4) {
            long arc = x * 256L;
            stations.add(new Station(arc, new Point2q(arc, 0), 84, 0));
            biomes.put(arc, biome);
        }
        var plan = new SegmentPlan(geometry, new PrefixSummary(segment, from, Optional.empty(), H),
                new StationTable(stations, List.of(), H, biomes), List.of(), H);
        var columns = new HashMap<Point3i, SurfaceProbe.ColumnView>();
        var flat = new Flat();
        for (int z = -16; z < 16; z++) {
            for (int x = offset + 144; x < offset + 576; x++) columns.put(new Point3i(x, 0, z), flat);
        }
        var tileKey = new TerrainTile.Key("minecraft:overworld", offset / 16 + 20, 0, 0, 127);
        var tile = new TerrainTile(tileKey, H,
                List.of("minecraft:air{}:fluid=minecraft:empty:be=false"), new int[tileKey.volume()]);
        return new RealizationPlanner.Input(new CellKey(H, "minecraft:overworld", segment * 16L + 5),
                new PlanWindow(List.of(plan)), Map.of(tileKey, tile), columns, List.of(), Map.of(), 0, H);
    }

    private static final class Flat implements SurfaceProbe.ColumnView {
        public String state(int y) {
            return y < 64 ? "minecraft:stone{}:fluid=minecraft:empty:be=false"
                    : "minecraft:air{}:fluid=minecraft:empty:be=false";
        }
        public boolean solidSupport(int y) { return y < 64; }
        public boolean protectedAt(int y) { return false; }
        public boolean water(int y) { return false; }
        public boolean airOrReplaceablePlant(int y) { return y >= 64; }
        public int highestNonPlantFeet() { return 64; }
        public String hash() { return H; }
    }
}
