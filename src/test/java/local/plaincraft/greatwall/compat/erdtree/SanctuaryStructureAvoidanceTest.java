package local.plaincraft.greatwall.compat.erdtree;

import static org.junit.jupiter.api.Assertions.*;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import org.junit.jupiter.api.Test;

class SanctuaryStructureAvoidanceTest {
    @Test void buildingsWhoseCentresLieOutsideTheSanctuaryStillRemainWhole() {
        var area = new SanctuaryAvoidance(0, 0, 2600);
        assertTrue(area.intersects(new Bounds(2599, 0, -3, 2630, 80, 3)));
        assertTrue(area.intersects(new Bounds(-2630, 0, -3, -2598, 80, 3)));
        assertFalse(area.intersects(new Bounds(2601, 0, 0, 2630, 80, 3)));
        assertFalse(SanctuaryAvoidance.none().intersects(new Bounds(0, 0, 0, 4, 80, 4)));
    }

    @Test void circleDoesNotExcludeTheWholeEnclosingSquare() {
        assertFalse(new SanctuaryAvoidance(0, 0, 2600)
                .intersects(new Bounds(2500, 0, 2500, 2510, 10, 2510)));
    }
}
