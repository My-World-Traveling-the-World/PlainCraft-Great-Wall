package local.plaincraft.greatwall.model;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import org.junit.jupiter.api.Test;

class StructureRemovalTest {
    private static StructureRemoval removal(Bounds bounds) {
        return new StructureRemoval("minecraft:village_plains@1,0", bounds, List.of(bounds));
    }

    @Test void crossChunkCoverageUsesExclusiveUpperBoundsAndNegativeCoordinates() {
        var building = removal(new Bounds(-16, 5, -1, 17, 15, 16));
        assertTrue(building.intersectsChunk(-1, -1));
        assertTrue(building.intersectsChunk(1, 0));
        assertFalse(building.intersectsChunk(-2, 0));
        assertFalse(building.intersectsChunk(0, 1));
    }

    @Test void invalidOrEmptyPieceListsCannotTurnIntoAnUnboundedCleanup() {
        var box = new Bounds(0, 0, 0, 16, 16, 16);
        assertThrows(IllegalArgumentException.class, () -> new StructureRemoval("", box, List.of(box)));
        assertThrows(IllegalArgumentException.class, () -> new StructureRemoval("test", box, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new StructureRemoval("test", box,
                List.of(new Bounds(-1, 0, 0, 16, 16, 16))));
    }
}
