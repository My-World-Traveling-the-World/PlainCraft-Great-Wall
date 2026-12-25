package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 发布每一项必须实际完成后才可结案，暂停不重发已有通知。 */
class WallChunkPublicationTest {
    @Test void budgetBetweenStagesKeepsExactOrderAndNeverDuplicatesWork() {
        var events = new ArrayList<String>();
        var cursor = new WallChunkPublication(() -> events.add("footprint"), () -> events.add("biomes"),
                () -> events.add("sites"));
        assertFalse(cursor.advance(() -> true));
        assertTrue(events.isEmpty());
        assertFalse(cursor.advance(() -> events.size() == 1));
        assertEquals(List.of("footprint"), events);
        assertFalse(cursor.advance(() -> events.size() == 2));
        assertEquals(List.of("footprint", "biomes"), events);
        assertTrue(cursor.advance(() -> false));
        assertEquals(List.of("footprint", "biomes", "sites"), events);
        assertTrue(cursor.advance(() -> false));
        assertEquals(3, events.size());
    }

    @Test void aFailedRequiredStageCannotReachSitesOrReportCompletion() {
        var events = new ArrayList<String>();
        var cursor = new WallChunkPublication(() -> events.add("footprint"), () -> {
            events.add("biomes");
            throw new IllegalStateException("群系发布失败");
        }, () -> events.add("sites"));
        assertThrows(IllegalStateException.class, () -> cursor.advance(() -> false));
        assertEquals(List.of("footprint", "biomes"), events);
    }
}
