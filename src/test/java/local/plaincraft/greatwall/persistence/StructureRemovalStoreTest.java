package local.plaincraft.greatwall.persistence;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import local.plaincraft.greatwall.model.StructureRemoval;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

class StructureRemovalStoreTest {
    private static StructureRemoval removal(String id) {
        return new StructureRemoval(id, new Bounds(-20, 2, -5, 41, 80, 17),
                List.of(new Bounds(-20, 2, -5, -1, 20, 4), new Bounds(16, 30, 0, 41, 80, 17)));
    }

    @Test void wholeBuildingAndAllItsPiecesSurviveRestart() {
        var store = new StructureRemovalStore();
        var building = removal("minecraft:village_plains@0,-1");
        assertTrue(store.add(building));
        assertTrue(store.isDirty());
        var recovered = StructureRemovalStore.load(store.save(new CompoundTag(), null), null);
        assertEquals(List.of(building), recovered.snapshot());
        assertTrue(recovered.contains(building.id()));
        assertFalse(recovered.add(building));
        assertFalse(recovered.isDirty());
    }

    @Test void persistedOrderIsStableAcrossDiscoveryAndChunkLoadOrder() {
        var first = new StructureRemovalStore();
        var second = new StructureRemovalStore();
        first.add(removal("b@1,0"));
        first.add(removal("a@0,0"));
        second.add(removal("a@0,0"));
        second.add(removal("b@1,0"));
        assertEquals(first.save(new CompoundTag(), null), second.save(new CompoundTag(), null));
    }

    @Test void incompleteRecordsCannotSilentlyDiscardHalfOfAnExistingCleanup() {
        var store = new StructureRemovalStore();
        store.add(removal("test@0,0"));
        var tag = store.save(new CompoundTag(), null);
        tag.getList("structures", net.minecraft.nbt.Tag.TAG_COMPOUND).getCompound(0).remove("pieces");
        assertThrows(IllegalArgumentException.class, () -> StructureRemovalStore.load(tag, null));
    }

    @Test void latePieceHeightCorrectionsExtendCleanupAndInvalidateOnlyTheOldReceipt() {
        var store = new StructureRemovalStore();
        var before = removal("test@0,0");
        var shifted = new StructureRemoval(before.id(), new Bounds(-20, 40, -5, 41, 95, 17),
                List.of(new Bounds(-20, 40, -5, -1, 95, 4)));
        store.add(before);
        assertTrue(store.add(shifted));
        var merged = store.get(before.id());
        assertEquals(95, merged.bounds().maxYExclusive());
        assertEquals(3, merged.pieces().size());
        assertNotEquals(before.receipt(), merged.receipt());
        assertFalse(store.add(before), "较旧的磁盘记录不能缩回已发现的范围");
        assertEquals(merged.receipt(), store.get(before.id()).receipt());
        assertEquals(merged, StructureRemovalStore.load(store.save(new CompoundTag(), null), null).get(before.id()));
    }

    @Test void chunkIndexRestoresUnloadedHalvesWithoutScanningUnrelatedStructures() {
        var building = removal("test@0,0");
        var store = new StructureRemovalStore();
        store.add(building);
        assertEquals(List.of(building), store.inChunk(-2, -1));
        assertEquals(List.of(building), store.inChunk(2, 1));
        assertTrue(store.inChunk(100, 100).isEmpty());
        assertTrue(store.inChunk(0, 0).isEmpty(), "构件之间的空地不需清理");
        var recovered = StructureRemovalStore.load(store.save(new CompoundTag(), null), null);
        assertEquals(store.inChunk(2, 1), recovered.inChunk(2, 1));
    }
}
