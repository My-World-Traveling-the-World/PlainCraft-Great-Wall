package local.plaincraft.greatwall.component;

import java.util.*;
import local.plaincraft.greatwall.diagnostics.WalkwayCollisionCheck;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.phys.shapes.Shapes;
import static org.junit.jupiter.api.Assertions.*;

/** 核对实际落块的台阶层与坡面高度。 */
class ImportedRibbonSlopeTest {
    @BeforeAll static void bootstrap() { SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); }

    @Test void ascendingAndDescendingStairsSitAboveTheLowPlatformRatherThanInsideItsFloor() {
        for (int sign : new int[] {-1, 1}) {
            var stations = new ArrayList<Station>();
            for (int x = 0; x <= 64; x += 4)
                stations.add(new Station(x * 256L, new Point2q(x * 256L + 128, 128), 84 + sign * x / 4, 0));
            var blocks = compile(stations).voxels();
            var stairs = blocks.stream().filter(v -> v.part() == Part.FLOOR
                    && v.state().id().equals("minecraft:stone_brick_stairs")).toList();
            assertTrue(stairs.size() > 20, "必须真的生成上下坡楼梯，不能空集合通过");
            var index = new HashMap<Point3i, VoxelIntent>();
            for (var v : blocks) assertNull(index.put(v.pos(), v), "同一格不能既声明空气又声明楼梯");
            for (var stair : stairs) {
                var contract = new ImportedRibbonProjection(stations, List.of()).contract(stair.pos().x(), stair.pos().z());
                assertEquals(contract.walkY(), stair.pos().y(), "楼梯底面应齐低平台顶面");
                assertEquals(stair.pos().y() + 3, ImportedRibbonSection.topExclusive(stations, List.of(), contract));
                var below = index.get(new Point3i(stair.pos().x(), stair.pos().y() - 1, stair.pos().z()));
                assertNotNull(below);
                assertFalse(below.state().id().endsWith("_stairs"), "低平台不能被挖成另一级半格凹槽");
                assertEquals(sign > 0 ? "east" : "west", stair.state().properties().get("facing"));
            }
            assertEquals(1, compile(stations).requiredRoutes().size());
        }
    }

    @Test void aBendOnARisingWallKeepsSolidSupportBelowEveryStair() {
        var points = List.of(new Point2q(128, 128), new Point2q(32L * 256 + 128, 128),
                new Point2q(64L * 256 + 128, 24L * 256 + 128));
        var stations = List.of(new Station(0, points.get(0), 84, 0),
                new Station(32L * 256, points.get(1), 92, 0), new Station(72L * 256, points.get(2), 102, 0));
        var body = compile(stations);
        var blocks = new HashMap<Point3i, VoxelIntent>();
        body.voxels().forEach(v -> assertNull(blocks.put(v.pos(), v)));
        var stairs = body.voxels().stream().filter(v -> v.part() == Part.FLOOR
                && v.state().id().endsWith("_stairs")).toList();
        assertTrue(stairs.size() > 20);
        assertTrue(stairs.stream().anyMatch(v -> v.pos().z() > 3), "须实际走到弯后");
        var projection = new ImportedRibbonProjection(stations, List.of());
        for (var v : stairs) {
            assertEquals(projection.contract(v.pos().x(), v.pos().z()).walkY(), v.pos().y());
            assertNotNull(blocks.get(new Point3i(v.pos().x(), v.pos().y() - 1, v.pos().z())));
        }
        assertEquals(1, body.requiredRoutes().size());
    }

    @Test void projectedRoundingDoesNotPutStairsOnTheHighLandingOfCell331() {
        long start = 331L * 64 * 256;
        // 站里程比 X 投影多 1/256 格。逆投影 Y 已到高台，再按截断里程取 Y 会在高台上多放一级。
        var stations = List.of(
                new Station(start, new Point2q(42, 128), 84, 0),
                new Station(start + 4096, new Point2q(4096 + 42, 128), 84, 0),
                new Station(start + 5121, new Point2q(5120 + 42, 128), 87, 0),
                new Station(start + 16384, new Point2q(16384 + 42, 128), 87, 0));
        var body = compile(stations);
        assertContinuous(body);
        assertEquals(body.hash(), compile(stations).hash());
        assertTrue(body.voxels().stream().noneMatch(v -> v.walkable() && v.pos().y() >= 87));
    }

    @Test void compressedSlopeReplansSeveralRealColumnsInEitherDirection() {
        for (int sign : new int[] {1, -1}) {
            var stations = List.of(
                    new Station(0, new Point2q(128, 128), 84, 0),
                    new Station(16 * 256, new Point2q(16 * 256 + 128, 128), 84, 0),
                    new Station(22 * 256, new Point2q(19 * 256 + 128, 128), 84 + 6 * sign, 0),
                    new Station(64 * 256, new Point2q(61 * 256 + 128, 128), 84 + 6 * sign, 0));
            var body = compile(stations);
            assertContinuous(body);
            assertEquals(body.hash(), compile(stations).hash());
            for (int level = 1; level < 6; level++) {
                int expected = 84 + sign * level;
                assertTrue(body.requiredRoutes().getFirst().stream().anyMatch(p -> p.y() == expected));
            }
        }
    }

    @Test void isolatedCenterAnchorDoesNotRejectAnOpenSideLane() {
        var start = new Station(0, new Point2q(128, 128), 84, 0);
        var end = new Station(2560, new Point2q(2688, 128), 84, 0);
        var projection = new ImportedRibbonProjection(List.of(start, end), List.of());
        for (int z : new int[]{2, -3, 4, -4}) {
            var feet = new HashSet<Point3i>();
            feet.add(new Point3i(0, 84, 0));
            for (int x = 0; x <= 10; x++) feet.add(new Point3i(x, 84, z));
            assertTrue(ImportedWallRoutes.path(feet, start, end, null).isEmpty());
            var route = ImportedWallRoutes.path(feet, start, end, projection);
            assertEquals(11, route.size(), "侧道 z=" + z);
            assertTrue(route.stream().allMatch(p -> p.z() == z));
        }
        assertFalse(ImportedWallRoutes.atAnchor(new Point3i(0, 84, 5), start, projection));
        assertFalse(ImportedWallRoutes.atAnchor(new Point3i(3, 84, 0), start, projection));
        assertFalse(ImportedWallRoutes.atAnchor(new Point3i(0, 86, 4), start, projection));
    }

    @Test void cannotMakeUpAWalkwayOverAnUnownedGap() {
        var stations = List.of(new Station(0, new Point2q(128, 128), 84, 0),
                new Station(64 * 256, new Point2q(64 * 256 + 128, 128), 84, 0));
        var failure = assertThrows(local.plaincraft.greatwall.model.WallFailure.class, () -> compile(stations,
                List.of(new ArcInterval(0, 28 * 256), new ArcInterval(36 * 256, 64 * 256))));
        assertTrue(failure.getMessage().contains("马道无安全通路"));
    }

    private static void assertContinuous(ComponentVoxels body) {
        assertEquals(1, body.requiredRoutes().size());
        var route = body.requiredRoutes().getFirst();
        assertTrue(route.getFirst().x() <= 3 && route.getLast().x() >= 60);
        var blocks = new HashMap<Point3i, VoxelIntent>();
        for (var v : body.voxels()) assertNull(blocks.put(v.pos(), v));
        for (int i = 0; i < route.size(); i++) {
            var p = route.get(i);
            var below = blocks.get(new Point3i(p.x(), p.y() - 1, p.z()));
            assertTrue(below.walkable());
            var shape = BlockCatalog.resolveState(below.state()).getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            assertTrue(WalkwayCollisionCheck.inspect(Shapes.empty(), Shapes.empty(), shape).valid());
            for (int y = p.y(); y <= p.y() + 1; y++) {
                var above = blocks.get(new Point3i(p.x(), y, p.z()));
                assertTrue(above == null || above.kind() == IntentKind.OWNED_VOID);
            }
            if (i == 0) continue;
            var prev = route.get(i - 1);
            assertEquals(1, Math.abs(p.x() - prev.x()) + Math.abs(p.z() - prev.z()));
            assertTrue(Math.abs(p.y() - prev.y()) <= 1);
        }
    }

    private static ComponentVoxels compile(List<Station> stations) {
        long start = stations.getFirst().globalSQ8();
        return compile(stations, List.of(new ArcInterval(start, start + 64L * 256)));
    }

    private static ComponentVoxels compile(List<Station> stations, List<ArcInterval> buildable) {
        long start = stations.getFirst().globalSQ8();
        long center = start + 32L * 256;
        var id = new SiteId("slope", SiteKind.WALL, 0);
        var site = new SiteRecord(id, center, new Frame(ImportedRibbonSection.at(stations, center).point(), 1 << 30, 0, 84, false),
                new Bounds(0, 0, -8, 65, 120, 9), SiteState.PLANNED, Optional.empty(), Optional.empty());
        var supports = new HashMap<Point3i, ProbeResult>();
        for (int x = -9; x <= 73; x++) for (int z = -25; z <= 40; z++)
            supports.put(new Point3i(x, 84, z), new ProbeResult(ProbeKind.SUPPORTED, 32, OptionalInt.empty(),
                    OptionalInt.empty(), 0, "0".repeat(64)));
        var input = new ComponentInput(site, stations, supports, new DecaySample(DecayState.INTACT, 0, 20),
                PaletteFamily.STONE, false, List.of(), List.of());
        var span = List.of(new ArcInterval(start, start + 64L * 256));
        return new ImportedRibbonSection(1).compileIntervals(input, buildable, span, ignored -> input.decay(), List.of(), List.of());
    }
}
