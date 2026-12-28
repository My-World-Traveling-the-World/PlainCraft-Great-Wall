package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import local.plaincraft.greatwall.gameplay.TemplateLoot;
import org.junit.jupiter.api.Test;

/** 验证正式门楼容器按楼层分配战利品，并核对引用资源存在。 */
final class GateBlockEntityDefaultsTest {

    @Test
    void chestsAndBarrelsSplitByFloor() {
        assertEquals("supplies", TemplateLoot.tableFor("minecraft:chest", 16));
        assertEquals("armory", TemplateLoot.tableFor("minecraft:chest", 24));
        assertEquals("supplies", TemplateLoot.tableFor("minecraft:trapped_chest", 0));
        assertEquals("armory", TemplateLoot.tableFor("minecraft:trapped_chest", 30));
        assertEquals("ordinary", TemplateLoot.tableFor("minecraft:barrel", 16));
        assertEquals("armory", TemplateLoot.tableFor("minecraft:barrel", 24));
        // 直接固定设计高度，防止实现改了分界而测试跟着变。
        assertEquals("supplies", TemplateLoot.tableFor("minecraft:chest", 19));
        assertEquals("armory", TemplateLoot.tableFor("minecraft:chest", 20));
    }

    @Test
    void nonContainersAreLeftAlone() {
        assertNull(TemplateLoot.tableFor("minecraft:stone_bricks", 16));
        assertNull(TemplateLoot.tableFor("minecraft:chiseled_bookshelf", 16));
        assertNull(TemplateLoot.tableFor("minecraft:shulker_box", 16));
        assertNull(TemplateLoot.tableFor(null, 16));
    }

    @Test
    void fallbackTablesExistAsResources() {
        for (String table : List.of("supplies", "armory", "ordinary")) {
            assertNotNull(GateBlockEntityDefaultsTest.class.getClassLoader()
                            .getResource("data/plaincraft_great_wall/loot_table/chests/" + table + ".json"),
                    "兜底引用的表不存在: " + table);
        }
    }
}
