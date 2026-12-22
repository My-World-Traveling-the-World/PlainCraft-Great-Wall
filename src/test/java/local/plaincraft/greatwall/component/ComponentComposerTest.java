package local.plaincraft.greatwall.component;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.Test;

/** 使用直接构造的子构件验证组合身份、空构件传播、边界并集和同位置体素的优先级。 */
class ComponentComposerTest {
    private static final Bounds BOUNDS = new Bounds(-2, -32, -2, 3, 4, 3);

    private static ComponentInput input(SiteKind kind) {
        return TemplateFixtures.input(kind, BOUNDS);
    }

    private static VoxelIntent voxel(int x, int y, int z, IntentKind kind, int priority,
            boolean required, boolean walkable) {
        return new VoxelIntent(new Point3i(x, y, z), kind, Part.CORE,
                new BlockSpec("minecraft:stone", Map.of()), input(SiteKind.ENEMY_TOWER).site().id(),
                priority, required, walkable);
    }

    /** 按给定身份、范围和体素构造子构件。 */
    private static ComponentVoxels child(SiteId id, Bounds bounds, VoxelIntent... voxels) {
        return new ComponentVoxels(id, bounds, List.of(voxels), List.of(), List.of(), List.of(),
                "0".repeat(64));
    }

    private static ComponentVoxels childOf(ComponentInput input, Bounds bounds, VoxelIntent... voxels) {
        return child(input.site().id(), bounds, voxels);
    }

    @Test void anEmptyCompositionIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ComponentComposer.merge(input(SiteKind.ENEMY_TOWER), List.of()),
                "composing nothing must fail loudly rather than yield an empty component");
    }

    @Test void aForeignChildIdentityIsRejected() {
        var input = input(SiteKind.ENEMY_TOWER);
        var foreign = child(new SiteId("some-other-wall", SiteKind.ENEMY_TOWER, 0), BOUNDS,
                voxel(0, 0, 0, IntentKind.SOLID, 0, true, false));
        assertThrows(IllegalArgumentException.class,
                () -> ComponentComposer.merge(input, List.of(foreign)),
                "a child from another site must not be absorbed silently: " + foreign.id());
    }

    @Test void theBoundsAreTheUnionOfEveryChild() {
        var input = input(SiteKind.ENEMY_TOWER);
        // 夹具在 walkY=84 处提供 groundTopY=64 的支撑，体素取 Y=64 以保留地面根节点。
        var world = input.site().bounds();
        int y = 64;
        var left = childOf(input,
                new Bounds(world.minX(), y, world.minZ(), world.minX() + 1, y + 1, world.minZ() + 1),
                voxel(world.minX(), y, world.minZ(), IntentKind.SOLID, 0, false, false));
        var right = childOf(input,
                new Bounds(world.maxXExclusive() - 1, y, world.maxZExclusive() - 1,
                        world.maxXExclusive(), y + 1, world.maxZExclusive()),
                voxel(world.maxXExclusive() - 1, y, world.maxZExclusive() - 1, IntentKind.SOLID, 0, false, false));

        var merged = ComponentComposer.merge(input, List.of(left, right));

        assertFalse(merged.voxels().isEmpty(),
                "the fixture must survive validation for the bounds assertion to mean anything; world=" + world);
        assertEquals(world.minX(), merged.bounds().minX(), "the union must reach the leftmost child");
        assertEquals(world.maxXExclusive(), merged.bounds().maxXExclusive(),
                "the union must reach the rightmost child");
    }

    @Test void voxelsAtTheSamePositionAreDeduplicatedRatherThanDuplicated() {
        var input = input(SiteKind.ENEMY_TOWER);
        var a = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.SOLID, 0, true, false));
        var b = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.SOLID, 1, true, false));

        var merged = ComponentComposer.merge(input, List.of(a, b));

        assertEquals(1L, merged.voxels().stream()
                        .filter(v -> v.pos().equals(new Point3i(0, 0, 0))).count(),
                "two children claiming the same position must resolve to one voxel, not two");
    }

    @Test void mergingIsNotOrderDependentForTheSameChildren() {
        // 相同子构件集合按不同次序输入时，组合结果应一致。
        var input = input(SiteKind.ENEMY_TOWER);
        var a = childOf(input, new Bounds(-4, -1, -1, 0, 1, 1),
                voxel(-2, 0, 0, IntentKind.SOLID, 0, true, false));
        var b = childOf(input, new Bounds(0, -1, -1, 4, 1, 1),
                voxel(2, 0, 0, IntentKind.SOLID, 0, true, false));

        assertEquals(ComponentComposer.merge(input, List.of(a, b)),
                ComponentComposer.merge(input, List.of(b, a)),
                "the merged component must be identical regardless of child order");
    }

    @Test void aChildWithNoVoxelsYieldsAnEmptyComponentRatherThanAPartialOne() {
        // 任一子构件为空时，整个组合应为空。
        var input = input(SiteKind.ENEMY_TOWER);
        var full = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.SOLID, 0, true, false));
        var empty = childOf(input, BOUNDS);

        var merged = ComponentComposer.merge(input, List.of(full, empty));

        assertTrue(merged.voxels().isEmpty(),
                "one empty child must collapse the composition instead of publishing the other child");
    }

    @Test void anOwnedRequiredVoidWinsOverAnyOtherClaimAtTheSamePosition() {
        // 必需空域应优先于实体占位，保证门口保持开通。
        var input = input(SiteKind.ENEMY_TOWER);
        var solid = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.SOLID, 9, true, false));
        var voidRequired = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.OWNED_VOID, 0, true, false));

        var merged = ComponentComposer.merge(input, List.of(solid, voidRequired));

        var atOrigin = merged.voxels().stream()
                .filter(v -> v.pos().equals(new Point3i(0, 0, 0))).findFirst().orElseThrow();
        assertEquals(IntentKind.OWNED_VOID, atOrigin.kind(),
                "a required owned void must survive a higher-priority solid claim");
    }

    @Test void aWalkableVoxelWinsOverANonWalkableOneAtTheSamePosition() {
        // 同位置冲突应保留可通行体素。
        var input = input(SiteKind.ENEMY_TOWER);
        var blocked = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.SOLID, 0, false, false));
        var passable = childOf(input, BOUNDS, voxel(0, 0, 0, IntentKind.SOLID, 0, false, true));

        var merged = ComponentComposer.merge(input, List.of(blocked, passable));

        var atOrigin = merged.voxels().stream()
                .filter(v -> v.pos().equals(new Point3i(0, 0, 0))).findFirst().orElseThrow();
        assertTrue(atOrigin.walkable(), "the walkable claim must win regardless of child order");
    }

    @Test void reframingReplacesTheFrameAndKeepsEverythingElse() {
        var input = input(SiteKind.ENEMY_TOWER);
        var newFrame = new Frame(new Point2q(4096L, 8192L), 1 << 30, 0, 96, false);

        var reframed = ComponentComposer.frame(input, newFrame, 42L);

        assertEquals(newFrame, reframed.site().frame(), "the frame must be replaced");
        assertEquals(42L, reframed.site().globalSQ8(), "the arc offset must be the one supplied");
        assertEquals(input.site().id(), reframed.site().id(), "the identity must not change");
        assertEquals(input.site().bounds(), reframed.site().bounds(), "the bounds must not change");
        assertEquals(input.site().state(), reframed.site().state(), "the state must not change");
        assertEquals(input.stations(), reframed.stations(), "stations must be carried over untouched");
        assertEquals(input.supports(), reframed.supports(), "supports must be carried over untouched");
    }

    @Test void reframingLeavesTheOriginalInputUnchanged() {
        // 重定坐标系时创建新记录，保留调用方输入。
        var input = input(SiteKind.ENEMY_TOWER);
        var originalFrame = input.site().frame();
        var replacement = new Frame(new Point2q(1L, 2L), 1 << 30, 0, 100, false);

        ComponentComposer.frame(input, replacement, 7L);

        assertEquals(originalFrame, input.site().frame(),
                "the caller's input must keep its own frame after a reframe");
        assertFalse(originalFrame.equals(replacement),
                "the replacement frame must actually differ, otherwise this test proves nothing");
    }
}
