package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.PackedPlanList;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi;
import org.junit.jupiter.api.Test;

/** 离线核对缓存计划的结构，以及各公开入口对空参数的处理。 */
class WallWorldgenPlanCacheTest {
    private static final String HASH = "a".repeat(64);

    private static ChunkWritePlan plan(ChunkKey key, boolean empty) {
        var voxels = empty ? List.<VoxelIntent>of() : List.of(
                new VoxelIntent(new Point3i(key.x() * 16, 64, key.z() * 16), IntentKind.SOLID, Part.CORE,
                        new local.plaincraft.greatwall.model.WallTypes.BlockSpec("minecraft:stone", java.util.Map.of()), new SiteId("w", SiteKind.WALL, 0),
                        0, false, true));
        return new ChunkWritePlan(key, HASH, HASH, voxels, List.of(), List.of(), List.of(), List.of(),
                List.of(), WriteMetadata.EMPTY, HASH);
    }

    @Test void diskReadStaysDeduplicatedUntilServerReceivesIt() {
        var key = new ChunkKey("minecraft:overworld", 1, 2);
        var session = new WallWorldgenPlanCache.Session();
        var ticket = session.beginRead(key);
        assertNotNull(ticket);
        assertNull(session.beginRead(key));
        var diskPlan = plan(key, false);
        assertTrue(session.finishRead(key, ticket, session.prepare(diskPlan)));
        assertSame(diskPlan, session.get(key));
        assertNull(session.beginRead(key));
    }

    @Test void bothPublicationAndDiskRestoreKeepOneCompactPlanAndTheSameWriteBytes() {
        var plan = WallSettlementCursorTest.plan(4096);
        var session = new WallWorldgenPlanCache.Session();
        var key = plan.owner();
        var published = session.put(key, plan);
        assertInstanceOf(PackedPlanList.class, published.voxels());
        assertInstanceOf(PackedPlanList.class, published.proofs());
        assertTrue(CanonicalCodec.retainedBytes(published) < CanonicalCodec.retainedBytes(plan) / 10);
        assertArrayEquals(CanonicalCodec.writePlan(plan), CanonicalCodec.writePlan(published));
        assertSame(published, session.get(key));
        assertSame(published, PackedPlanList.compact(published));
        assertThrows(UnsupportedOperationException.class, () -> published.proofs().removeFirst());
        assertThrows(UnsupportedOperationException.class, () -> published.voxels().set(0, plan.voxels().getLast()));

        var restored = new WallWorldgenPlanCache.Session();
        var ticket = restored.beginRead(key);
        var entry = restored.prepare(plan);
        assertTrue(restored.finishRead(key, ticket, entry));
        assertSame(entry.plan(), restored.get(key));
        assertEquals(published, restored.get(key));
        assertEquals(plan.hash(), CanonicalCodec.hashWritePlan(restored.get(key)));
    }

    @Test void clippingPrecedesPackingAndOriginalCompletionIsStillRecognized() {
        var plan = WallSettlementCursorTest.plan(512);
        var protection = new SanctuaryAvoidance(0, 0, 6);
        var session = new WallWorldgenPlanCache.Session(protection);
        var clipped = session.put(plan.owner(), plan);
        assertTrue(clipped.voxels().size() < plan.voxels().size());
        assertInstanceOf(PackedPlanList.class, clipped.voxels());
        assertEquals(ChunkPlanCompiler.outsideSanctuaries(plan, protection), clipped);
        assertTrue(session.matchesOriginal(clipped, plan.hash()));
        assertFalse(session.matchesOriginal(clipped, clipped.hash()));
        assertFalse(session.matchesOriginal(plan, plan.hash()));
    }

    @Test void negativeChunksIndependentProofOrderAndWideHeightsStayLossless() {
        var key = new ChunkKey("minecraft:overworld", -2, -3);
        var base = plan(key, false).voxels().getFirst();
        var voxels = new java.util.ArrayList<VoxelIntent>();
        var proofs = new java.util.ArrayList<BlockProof>();
        for (int y : new int[] {0, -2048, 2047, 20, -10, 17, 82, 77}) {
            var pos = new Point3i(-32 + (y & 15), y, -48 + ((y >> 4) & 15));
            voxels.add(new VoxelIntent(pos, base.kind(), base.part(), base.state(), base.component(), y, y < 0, y > 0));
            proofs.addFirst(new BlockProof(pos, "before", "after" + y, y == 17, base.component()));
        }
        var original = new ChunkWritePlan(key, HASH, HASH, voxels, proofs, List.of(), List.of(), List.of(), List.of(), HASH);
        var packed = PackedPlanList.compact(original);
        assertInstanceOf(PackedPlanList.class, packed.proofs());
        assertInstanceOf(PackedPlanList.class, packed.voxels());
        assertArrayEquals(CanonicalCodec.writePlan(original), CanonicalCodec.writePlan(packed));

        proofs.add(new BlockProof(new Point3i(-32, Integer.MAX_VALUE, -48), "before", "after", false, base.component()));
        var tall = new ChunkWritePlan(key, HASH, HASH, voxels, proofs, List.of(), List.of(), List.of(), List.of(), HASH);
        proofs.clear();
        assertEquals(Integer.MAX_VALUE, PackedPlanList.compact(tall).proofs().getLast().pos().y());
        assertEquals(8, packed.proofs().size());
    }

    @Test void bytePressureEvictsByAccessOrderAccountsForReplacementAndAllowsReadback() {
        var a = new ChunkKey("minecraft:overworld", 0, 0);
        var b = new ChunkKey(a.dimension(), 1, 0);
        var c = new ChunkKey(a.dimension(), 2, 0);
        var weight = new WallWorldgenPlanCache.Session().prepare(plan(a, false)).bytes();
        var session = new WallWorldgenPlanCache.Session(SanctuaryAvoidance.none(), 2 * weight, weight);
        session.put(a, plan(a, false));
        session.put(b, plan(b, false));
        session.preview(b);
        session.put(a, plan(a, false));
        assertEquals(2 * weight, session.planBytes());
        assertNotNull(session.get(b));
        var hot = session.get(a);
        session.put(c, plan(c, false));
        assertEquals(2 * weight, session.planBytes());
        assertSame(hot, session.get(a));
        assertNull(session.get(b));
        assertEquals(WorldgenPreviewApi.State.UNAVAILABLE, session.preview(b).state());
        session.put(a, plan(a, true));
        var ticket = session.beginRead(b);
        assertNotNull(ticket);
        assertTrue(session.finishRead(b, ticket, session.prepare(plan(b, false))));
        assertEquals(2 * weight + session.prepare(plan(a, true)).bytes(), session.planBytes());
        assertNotNull(session.get(c));
        assertNotNull(session.get(b));
        assertTrue(session.get(a).voxels().isEmpty());

        var large = WallSettlementCursorTest.plan(4096);
        var installed = session.put(a, large);
        assertNull(session.get(b));
        assertNull(session.get(c));
        assertSame(installed, session.get(a));
        session.retire();
        assertEquals(0, session.planBytes());
        assertNull(session.get(a));
    }

    @Test void publicationWinsEvenAfterCacheEvictsNewPlan() {
        var key = new ChunkKey("minecraft:overworld", 0, 0);
        var session = new WallWorldgenPlanCache.Session();
        var oldRead = session.beginRead(key);
        assertNotNull(oldRead);
        var published = plan(key, false);
        session.put(key, published);
        assertSame(published, session.get(key));
        // 填满非空缓存，证明拒绝旧 IO 不依赖当下还能命中刚发布的计划。
        for (int x = 1; x <= 4096; x++) {
            var other = new ChunkKey(key.dimension(), x, 0);
            session.put(other, plan(other, false));
        }
        assertNull(session.get(key));
        assertFalse(session.finishRead(key, oldRead, session.prepare(plan(key, true))));
        assertNull(session.get(key));
        assertNotNull(session.beginRead(key));
    }

    @Test void oldTicketCannotBeReusedInAnotherSessionOrForAnotherOwner() {
        var key = new ChunkKey("minecraft:overworld", 1, 2);
        var other = new ChunkKey("minecraft:overworld", 2, 2);
        var oldSession = new WallWorldgenPlanCache.Session();
        var newSession = new WallWorldgenPlanCache.Session();
        var old = oldSession.beginRead(key);
        var current = newSession.beginRead(key);
        assertFalse(newSession.finishRead(key, old, oldSession.prepare(plan(key, false))));
        assertFalse(newSession.finishRead(key, current, newSession.prepare(plan(other, false))));
        assertNull(newSession.get(key));
        var fresh = newSession.beginRead(key);
        assertNotNull(fresh);
        assertTrue(newSession.finishRead(key, fresh, newSession.prepare(plan(key, false))));
    }

    @Test void retiredSessionDropsCachedPlansAndRefusesLateDiskAndCompilerResults() {
        var cached = new ChunkKey("minecraft:overworld", 0, 1);
        var reading = new ChunkKey("minecraft:overworld", 0, 2);
        var session = new WallWorldgenPlanCache.Session();
        session.put(cached, plan(cached, false));
        var ticket = session.beginRead(reading);
        assertNotNull(ticket);
        session.retire();
        session.retire();
        assertNull(session.get(cached));
        assertFalse(session.finishRead(reading, ticket, session.prepare(plan(reading, false))));
        session.put(reading, plan(reading, false));
        assertNull(session.get(reading));
        assertNull(session.beginRead(reading));
        var next = new WallWorldgenPlanCache.Session();
        assertNotNull(next.beginRead(reading));
    }

    @Test void nullInputsAreNoOps() {
        WallWorldgenPlanCache.put(null, null);
        WallWorldgenPlanCache.invalidate(null);
        WallWorldgenPlanCache.clearAll();
        assertNull(WallWorldgenPlanCache.get(null, null));
    }

    @Test void emptyPlanCarriesOwnerAndNoVoxels() {
        var key = new ChunkKey("minecraft:overworld", 1, 2);
        var p = plan(key, true);
        assertEquals(key, p.owner());
        assertTrue(p.voxels().isEmpty());
    }

    @Test void nonEmptyPlanCarriesOwnerRecipeAndVoxels() {
        var key = new ChunkKey("minecraft:overworld", 3, 4);
        var p = plan(key, false);
        assertEquals(key, p.owner());
        assertEquals(HASH, p.recipeHash());
        assertEquals(1, p.voxels().size());
        var v = p.voxels().get(0);
        assertEquals(IntentKind.SOLID, v.kind());
        assertEquals(Part.CORE, v.part());
    }
}
