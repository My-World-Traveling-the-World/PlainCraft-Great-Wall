package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Optional;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 整座取消依据真实构件与三维保护相交，不能把分离构件之间的虚空当建筑。 */
class WholeStructureProtectionTest {
    @AfterEach void reset() { WallRoadGuard.clear(); }

    @Test void aSixChunkPieceOnlyReadsTheDecoratingChunkAndConfirmsTheWholeOnLoad() {
        var owner = new ChunkPos(-57, 81);
        var far = new ChunkPos(-63, 83);
        var box = new Bounds(far.getMinBlockX(), 55, owner.getMinBlockZ(),
                owner.getMaxBlockX() + 1, 72, far.getMaxBlockZ() + 1);
        var building = new StructureRemoval("pack:crossing@-57,81", box, List.of(box));
        WallRoadGuard.publishBiomeCorridor(new CorridorIndex("minecraft:overworld", List.of(box)));
        var reads = new java.util.HashSet<Long>();
        assertFalse(WholeStructureRemoval.intersectsBiome(building, owner, (x, z, lo, hi) -> {
            assertEquals(owner.x, x >> 4, "远端只允许读取结构起点");
            assertEquals(owner.z, z >> 4);
            reads.add(ChunkPos.asLong(x, z));
            return false;
        }));
        assertEquals(16, reads.size());
        WallRoadGuard.BiomeColumn hit = (x, z, lo, hi) -> x >> 4 == far.x && z >> 4 == far.z
                && lo < 72 && hi > 56;
        assertTrue(WholeStructureRemoval.intersectsBiome(building, far, hit));
        assertTrue(WholeStructureRemoval.intersectsBiome(building, null, hit));
    }

    @Test void confirmedSliceSurvivesALaterUnconfirmedObservationOfTheSameBuilding() {
        var first = new Bounds(-16, 40, 0, 0, 60, 16);
        var last = new Bounds(0, 60, 0, 16, 80, 16);
        var a = new WholeStructureRemoval.Observation(
                new StructureRemoval("pack:two@0,0", first, List.of(first)), true);
        var b = new WholeStructureRemoval.Observation(
                new StructureRemoval("pack:two@0,0", last, List.of(last)), false);
        assertTrue(a.merge(b).confirmed());
        assertEquals(a.merge(b), b.merge(a));
        assertEquals(List.of(first, last), b.merge(a).removal().pieces());
    }

    @Test void undergroundPieceAndDistantSurfacePieceDoNotFillTheirOverallEnvelope() {
        var geometry = PlanningFixtures.geometry(PlanningFixtures.recipe(0, "minecraft:overworld"), 0, Optional.empty());
        var stations = new StationTable(List.of(
                new Station(0, new Point2q(0, 0), 84, 0),
                new Station(1024, new Point2q(1024, 0), 84, 0)), List.of(), PlanningFixtures.HASH);
        var plans = new PlanWindow(List.of(new SegmentPlan(geometry,
                new PrefixSummary(0, 0, Optional.empty(), PlanningFixtures.HASH),
                stations, List.of(), PlanningFixtures.HASH)));
        WallRoadGuard.publishBiomeCorridor(CorridorIndex.prepareStartupWindow(plans, "minecraft:overworld"));
        var underground = new Bounds(-2, -50, -2, 2, -30, 2);
        var distant = new Bounds(500, 64, -2, 510, 80, 2);
        var removal = new StructureRemoval("pack:connected_structure@0,0",
                new Bounds(-2, -50, -2, 510, 80, 2), List.of(underground, distant));
        WallRoadGuard.BiomeColumn actualColumn = (x, z, low, high) -> low < 96 && high > 56;
        assertTrue(WallRoadGuard.biomeExcludesStructure(removal.bounds(), actualColumn),
                "总包围盒会错误填满地下构件与远处地上构件之间的范围");
        assertFalse(WholeStructureRemoval.intersectsProtectedPieces(removal,
                piece -> WallRoadGuard.biomeExcludesStructure(piece, actualColumn)));
        var realCollision = new Bounds(-2, 64, -2, 2, 80, 2);
        var blocking = new StructureRemoval(removal.id(), removal.bounds(),
                List.of(underground, distant, realCollision));
        assertTrue(WholeStructureRemoval.intersectsProtectedPieces(blocking,
                piece -> WallRoadGuard.biomeExcludesStructure(piece, actualColumn)),
                "任一真实构件挡墙时仍按整座身份取消");
    }
}
