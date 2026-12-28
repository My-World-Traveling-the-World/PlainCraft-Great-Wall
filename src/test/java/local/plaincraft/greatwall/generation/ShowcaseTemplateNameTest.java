package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** 验证水门与门楼模板名称精确匹配，避免水门误用门楼方块实体坐标表。 */
final class ShowcaseTemplateNameTest {

    @Test
    void waterGateIsNotTheGate() {
        assertTrue(ShowcaseStamp.ownsGateBlockEntityTable(
                ShowcaseStamp.templateName("/assets/plaincraft-great-wall/templates/gate.csv")));
        assertFalse(ShowcaseStamp.ownsGateBlockEntityTable(
                ShowcaseStamp.templateName("/assets/plaincraft-great-wall/templates/watergate.csv")),
                "watergate.csv must never borrow the gate's block-entity table");
    }

    @Test
    void everyOtherShowcaseTemplateKeepsItsOwnName() {
        for (String name : List.of("beacon.csv", "fort.csv", "stair.csv", "stair2.csv", "corner.csv",
                "tower.csv", "tower2.csv", "palace2.csv", "kitset.csv", "wall_module.csv", "wall_segment.csv")) {
            String resource = "/assets/plaincraft-great-wall/templates/" + name;
            assertEquals(name, ShowcaseStamp.templateName(resource));
            assertFalse(ShowcaseStamp.ownsGateBlockEntityTable(ShowcaseStamp.templateName(resource)), name);
        }
    }

    @Test
    void missingResourceIsNotTheGate() {
        assertEquals("", ShowcaseStamp.templateName(null));
        assertFalse(ShowcaseStamp.ownsGateBlockEntityTable(ShowcaseStamp.templateName(null)));
        assertEquals("gate.csv", ShowcaseStamp.templateName("gate.csv"));
    }
}
