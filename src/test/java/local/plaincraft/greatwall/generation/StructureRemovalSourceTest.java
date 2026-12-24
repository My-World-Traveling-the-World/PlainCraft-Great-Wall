package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;
import java.util.function.UnaryOperator;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import org.junit.jupiter.api.Test;

class StructureRemovalSourceTest {
    private static CompoundTag start() {
        var tag = new CompoundTag();
        tag.putString("id", "minecraft:village_plains");
        tag.putInt("ChunkX", -1);
        tag.putInt("ChunkZ", 2);
        var children = new ListTag();
        for (int x : new int[] {-16, 20}) {
            var child = new CompoundTag();
            child.putIntArray("BB", new int[] {x, 60, 30, x + 4, 80, 34});
            // 无须反序列化模板内容和构件类型，仍能读取完整结构范围。
            child.putString("id", "unloaded_mod:template_piece");
            children.add(child);
        }
        tag.put("Children", children);
        return tag;
    }

    @Test void unloadedOriginUsesAllPiecesAndConvertsInclusiveBoundsExactly() {
        var removal = StructureRemovalSource.fromTag(start(), UnaryOperator.identity());
        assertNotNull(removal);
        assertEquals("minecraft:village_plains@-1,2", removal.id());
        assertEquals(25, removal.bounds().maxXExclusive());
        assertEquals(81, removal.bounds().maxYExclusive());
        assertEquals(2, removal.pieces().size());
        assertNull(removal.columnRange(0, 32));
        assertTrue(removal.intersectsChunk(-1, 2));
        assertTrue(removal.intersectsChunk(1, 2));
    }

    @Test void nativeBoundingAdjustmentStillAppliesWithoutLoadingTemplates() {
        var removal = StructureRemovalSource.fromTag(start(), box -> box.inflatedBy(12));
        assertEquals(-28, removal.bounds().minX());
        assertEquals(93, removal.bounds().maxYExclusive());
        assertEquals(2, removal.pieces().size());
    }

    @Test void invalidStartsDoNotCreateCleanupAndDamagedPiecesReportAnError() {
        var empty = new CompoundTag();
        empty.putString("id", "INVALID");
        assertNull(StructureRemovalSource.fromTag(empty, UnaryOperator.identity()));
        var broken = start();
        broken.getList("Children", net.minecraft.nbt.Tag.TAG_COMPOUND).getCompound(0).remove("BB");
        assertThrows(IllegalArgumentException.class,
                () -> StructureRemovalSource.fromTag(broken, UnaryOperator.identity()));
    }
}
