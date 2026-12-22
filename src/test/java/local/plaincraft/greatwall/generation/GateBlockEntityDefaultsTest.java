package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** 验证门楼容器按楼层分配默认战利品，雕纹书架填书，并核对引用资源存在。 */
final class GateBlockEntityDefaultsTest {

    @Test
    void chestsAndBarrelsSplitByFloor() {
        assertEquals("supplies", GateBlockEntities.defaultTableFor("minecraft:chest", 16));
        assertEquals("armory", GateBlockEntities.defaultTableFor("minecraft:chest", 24));
        assertEquals("supplies", GateBlockEntities.defaultTableFor("minecraft:trapped_chest", 0));
        assertEquals("armory", GateBlockEntities.defaultTableFor("minecraft:trapped_chest", 30));
        assertEquals("ordinary", GateBlockEntities.defaultTableFor("minecraft:barrel", 16));
        assertEquals("armory", GateBlockEntities.defaultTableFor("minecraft:barrel", 24));
        // 直接固定设计高度，防止实现改了分界而测试跟着变。
        assertEquals("supplies", GateBlockEntities.defaultTableFor("minecraft:chest", 19));
        assertEquals("armory", GateBlockEntities.defaultTableFor("minecraft:chest", 20));
    }

    @Test
    void nonContainersAreLeftAlone() {
        assertNull(GateBlockEntities.defaultTableFor("minecraft:stone_bricks", 16));
        assertNull(GateBlockEntities.defaultTableFor("minecraft:chiseled_bookshelf", 16));
        assertNull(GateBlockEntities.defaultTableFor("minecraft:shulker_box", 16));
        assertNull(GateBlockEntities.defaultTableFor(null, 16));
        assertEquals(0, GateBlockEntities.defaultBooksFor("minecraft:chest", 7L));
        assertEquals(0, GateBlockEntities.defaultBooksFor("minecraft:stone_bricks", 7L));
    }

    @Test
    void bookshelvesGetTwoOrThreeBooks() {
        for (long seed = -16L; seed < 16L; seed++) {
            int books = GateBlockEntities.defaultBooksFor("minecraft:chiseled_bookshelf", seed);
            assertTrue(books >= 2 && books <= 3, "seed=" + seed + " books=" + books);
        }
    }

    @Test
    void fallbackTablesExistAsResources() {
        for (String table : List.of("supplies", "armory", "ordinary")) {
            assertNotNull(GateBlockEntityDefaultsTest.class.getClassLoader()
                            .getResourceAsStream("data/plaincraft_great_wall/loot_table/chests/" + table + ".json"),
                    "兜底引用的表不存在: " + table);
        }
    }
}
