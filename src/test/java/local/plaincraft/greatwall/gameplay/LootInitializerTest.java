package local.plaincraft.greatwall.gameplay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import local.plaincraft.greatwall.gameplay.GameplayTypes.LootAssignment;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

/** 验证战利品表选择、宝箱出现率与身份种子的确定性。箱子和注册表接线由对应资源测试覆盖。 */
class LootInitializerTest {
    private static final Point3i POS = new Point3i(10, 64, 20);
    /** 远端距离取大于 {@code NEAR_FORT_Q8} 的值，其阈值为 600 格，即 153600 Q8。 */
    private static final long NEAR_FORT_Q8 = 600L * 256L;
    private static final long FAR_FROM_FORT = NEAR_FORT_Q8 + 1L;

    private static WorldRecipe recipe(long seed) {
        return new WorldRecipe(new UUID(0, 1), "fixture", seed, "minecraft:overworld", new Point3i(0, 64, 0),
                new Axis(new Point3i(0, 64, 0), 1 << 30, 0), new DimensionBounds(-64, 320, 29_999_000),
                new GenerationConfig(1, 1, 2048, 4, 150000, 256, 512, 64L << 20, 64L << 20, 32L << 20,
                        "a".repeat(64)),
                "a".repeat(64), "a".repeat(64), "a".repeat(64), "a".repeat(64));
    }

    private static SiteRecord site(SiteKind kind, long ordinal) {
        return new SiteRecord(new SiteId("fixture", kind, ordinal), 0L,
                new Frame(new Point2q(0L, 0L), 1 << 30, 0, 84, false),
                new Bounds(-8, 60, -8, 8, 92, 8), SiteState.PLANNED, Optional.empty(), Optional.empty());
    }

    private static Optional<LootAssignment> assign(SiteKind kind, long ordinal, DecayState decay,
            int containerId) {
        return new LootInitializer().assignment(recipe(3), site(kind, ordinal), decay, containerId, POS,
                FAR_FROM_FORT);
    }

    @Test void ruinedAndBuriedSitesCarryNoLoot() {
        // 损毁或掩埋站点应不分配宝箱。
        for (SiteKind kind : new SiteKind[] { SiteKind.FORT, SiteKind.ENEMY_TOWER }) {
            assertTrue(assign(kind, 1, DecayState.RUIN, 0).isEmpty(), kind + " ruined must be empty");
            assertTrue(assign(kind, 1, DecayState.BURIED, 0).isEmpty(), kind + " buried must be empty");
        }
    }

    @Test void aFortUsesItsThreeContainerSlotsInOrder() {
        assertEquals("plaincraft_great_wall:chests/armory", assign(SiteKind.FORT, 1, DecayState.INTACT, 0)
                .orElseThrow().table(), "container 0 of a fort is the armory");
        assertEquals("plaincraft_great_wall:chests/supplies", assign(SiteKind.FORT, 1, DecayState.INTACT, 1)
                .orElseThrow().table(), "container 1 of a fort is the supplies chest");
        assertEquals("plaincraft_great_wall:chests/ordinary", assign(SiteKind.FORT, 1, DecayState.INTACT, 2)
                .orElseThrow().table(), "any further container of a fort is ordinary");
    }

    @Test void theRecipeSeedDecidesWhetherATowerHasALootTableAtAll() {
        // 相同输入重复调用应得到相同分配。
        var a = assign(SiteKind.ENEMY_TOWER, 7, DecayState.INTACT, 0);
        var b = assign(SiteKind.ENEMY_TOWER, 7, DecayState.INTACT, 0);
        assertEquals(a, b, "identical inputs must produce an identical assignment");

        // 种子决定是否出现宝箱，表类型由损毁状态和距堡垒距离决定。
        int withLoot = 0;
        for (long seed = 0; seed < 64; seed++) {
            if (new LootInitializer().assignment(recipe(seed), site(SiteKind.ENEMY_TOWER, 7),
                    DecayState.INTACT, 0, POS, FAR_FROM_FORT).isPresent()) withLoot++;
        }
        assertTrue(withLoot > 0 && withLoot < 64,
                "the recipe seed must influence whether a chest exists, saw " + withLoot + " of 64");
    }

    @Test void mostEnemyTowersAreDeliberatelyEmpty() {
        // 使用多组站点序号核对约 35% 的宝箱出现率。
        int withLoot = 0;
        int total = 400;
        for (long ordinal = 1; ordinal <= total; ordinal++) {
            if (assign(SiteKind.ENEMY_TOWER, ordinal, DecayState.INTACT, 0).isPresent()) withLoot++;
        }
        assertTrue(withLoot > 0, "some towers must carry loot, otherwise 35% is not being applied");
        assertTrue(withLoot < total, "some towers must be empty, otherwise 35% is not being applied");
        double rate = withLoot / (double) total;
        assertTrue(rate > 0.20 && rate < 0.50,
                "the intended rate is 35%; observed " + withLoot + "/" + total + " = " + rate);
    }

    @Test
    void anIntactTowerNearAFortGetsSuppliesButAFarOneDoesNot() {
        // 完整敌台距堡垒不超过 NEAR_FORT_Q8 时使用补给表，包含 600 格边界。
        long ordinal = towerWithLoot();
        var near = new LootInitializer().assignment(recipe(3), site(SiteKind.ENEMY_TOWER, ordinal),
                DecayState.INTACT, 0, POS, NEAR_FORT_Q8);
        var justOutside = new LootInitializer().assignment(recipe(3), site(SiteKind.ENEMY_TOWER, ordinal),
                DecayState.INTACT, 0, POS, FAR_FROM_FORT);

        // 仅改变距离时，种子决定的宝箱出现结果应一致。
        assertEquals(near.isPresent(), justOutside.isPresent(),
                "distance must not decide whether a chest exists, only which table it uses");
        if (near.isEmpty()) return;

        assertEquals("plaincraft_great_wall:chests/supplies", near.orElseThrow().table(),
                "an intact tower exactly at the 600-block boundary counts as near");
        assertEquals("plaincraft_great_wall:chests/ordinary", justOutside.orElseThrow().table(),
                "one Q8 unit beyond the boundary is ordinary");
    }

    @Test void aPartialTowerUsesTheWeatheredTable() {
        long ordinal = towerWithLoot();
        var assignment = assign(SiteKind.ENEMY_TOWER, ordinal, DecayState.PARTIAL, 0);
        if (assignment.isEmpty()) return; // 宝箱出现与否由种子决定，出现率由独立用例覆盖。
        assertEquals("plaincraft_great_wall:chests/weathered", assignment.orElseThrow().table(),
                "a partially decayed tower uses the weathered table, not supplies and not ordinary");
    }

    @Test void otherSiteKindsNeverCarryLoot() {
        // 仅堡垒和敌台可分配战利品。
        for (SiteKind kind : SiteKind.values()) {
            if (kind == SiteKind.FORT || kind == SiteKind.ENEMY_TOWER) continue;
            assertTrue(assign(kind, 1, DecayState.INTACT, 0).isEmpty(),
                    kind + " must not carry loot");
        }
    }

    @Test void theSeedAndInputHashAreStableAndNeverRandom() {
        // 种子应由稳定身份决定，输入摘要应保持配方归属。
        var first = assign(SiteKind.FORT, 4, DecayState.INTACT, 0).orElseThrow();
        var second = assign(SiteKind.FORT, 4, DecayState.INTACT, 0).orElseThrow();
        assertEquals(first.seed(), second.seed(), "the loot seed must be stable across calls");
        assertEquals(recipe(3).recipeHash(), first.inputHash(),
                "the input hash must be the recipe identity, not a per-call value");

        long otherOrdinal = assign(SiteKind.FORT, 5, DecayState.INTACT, 0).orElseThrow().seed();
        assertFalse(first.seed() == otherOrdinal,
                "a different site identity must produce a different seed, otherwise two chests share loot");
        assertFalse(first.seed() == 0L, "a zero seed would mean the hash never ran");
    }

    @Test void malformedInputIsRejectedRatherThanGuessed(  ) {
        var initializer = new LootInitializer();
        var recipe = recipe(3);
        var site = site(SiteKind.FORT, 1);
        assertThrows(NullPointerException.class,
                () -> initializer.assignment(null, site, DecayState.INTACT, 0, POS, 0L));
        assertThrows(NullPointerException.class,
                () -> initializer.assignment(recipe, null, DecayState.INTACT, 0, POS, 0L));
        assertThrows(NullPointerException.class,
                () -> initializer.assignment(recipe, site, null, 0, POS, 0L));
        assertThrows(NullPointerException.class,
                () -> initializer.assignment(recipe, site, DecayState.INTACT, 0, null, 0L));
        assertThrows(IllegalArgumentException.class,
                () -> initializer.assignment(recipe, site, DecayState.INTACT, -1, POS, 0L));
    }

    /** 查找首个携带宝箱的正整数站点序号，用于进入对应分支。 */
    private static long towerWithLoot() {
        for (long ordinal = 1; ordinal <= 500; ordinal++) {
            if (assign(SiteKind.ENEMY_TOWER, ordinal, DecayState.INTACT, 0).isPresent()) return ordinal;
        }
        throw new IllegalStateException("no tower in the first 500 ordinals carries loot");
    }
}
