package local.plaincraft.greatwall.lifecycle;

import java.util.List;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 正式选址规则允许覆盖普通建筑，端楼地基与方向的归属仍由选址器核验。 */
class OrdinaryBuildingReplacementTest {
    @Test void allOrdinaryBuildingCandidatesPassWithoutRequestingStructureChunks() {
        var origin = new Point3i(1000, 80, 1000);
        var axes = java.util.Collections.nCopies(5, new Axis(origin, 1 << 30, 0));
        var complete = new RootStructureScreen.Candidate(origin, 0, 0, axes);
        var endpoint = new RootStructureScreen.Candidate(origin, 0, 1, axes, 3,
                new Bounds(950, 60, 950, 1050, 130, 1050));
        var screen = RootStructureScreen.replacingOrdinaryBuildings();
        var votes = screen.inspect(List.of(complete, endpoint)).join();
        assertEquals(List.of(0, 1, 2, 3, 4), votes.getFirst().allowedAxes());
        assertEquals(List.of(3), votes.getLast().allowedAxes());
        screen.close();
        assertTrue(screen.drained().isDone());
        assertTrue(screen.inspect(List.of(complete)).isCompletedExceptionally());
    }
}
