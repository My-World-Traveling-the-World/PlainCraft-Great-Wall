package local.plaincraft.greatwall.generation;

import java.util.*;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 外层事务使用独立冻结落块参照进行事件对照。 */
class WallSettlementCursorTest {
    @Test void foundationRevisionFillsMissingBlocksWithoutTouchingProtectedPositions() {
        var world = new Fake(0);
        var edited = new Point3i(0, 1, 0);
        var removed = new Point3i(1, 1, 0);
        var missing = new Point3i(2, 1, 0);
        world.blocks.put(edited, "minecraft:chest");
        world.protectedPositions = Set.of(edited, removed);
        var cursor = new WallSettlementCursor<>(plan(3), world);
        while (!cursor.advance(1)) {}
        assertTrue(cursor.result().complete());
        assertEquals(1, cursor.result().written());
        assertEquals(Map.of(edited, "minecraft:chest", missing, "minecraft:stone"), world.blocks);
        assertEquals(Set.of(missing), world.satisfied);
    }

    @Test void omittedFeatureAndReopenedFullChunkReachTheSameWallAcrossAnUnload() throws Exception {
        // 算法 21 漏建样本 (-116,-10)，946 个体素，超过单刻 512 个的上限。
        var published = plan(946, -116 * 16, -10 * 16);
        var owner = published.owner();
        var generated = new Fake(0);
        assertTrue(PublishedPlanPainter.missedFeature(published, null));
        assertTrue(PublishedPlanPainter.paint(published, generated).complete());
        assertEquals(946, generated.blocks.size());
        for (boolean complete : List.of(false, true)) {
            var marker = new TerrainMarkers.Marker(published.recipeHash(), published.metadata().coverageHash(),
                    published.hash(), 0, complete, List.of(), List.of(), List.of(), Map.of());
            assertFalse(PublishedPlanPainter.missedFeature(published, marker), "装饰尾部不能重复施工或重试半块");
        }

        var disk = CanonicalCodec.readWritePlan(CanonicalCodec.writePlan(published));
        var session = new WallWorldgenPlanCache.Session();
        var loaded = new HashSet<ChunkKey>();
        var work = new LoadedWallRepairs(loaded::contains);
        assertFalse(work.published(owner, disk.hash()), "盘点存档不会主动加载");
        loaded.add(owner);
        assertTrue(work.retry(owner));
        assertTrue(work.beginRound());
        assertTrue(session.finishRead(owner, session.beginRead(owner), session.prepare(disk)));
        work.published(owner, disk.hash());
        assertTrue(work.beginRound(), "补读到达后下一刻即可消费");

        var partial = new Fake(0);
        var first = new WallSettlementCursor<>(session.get(owner), partial);
        WallBackfillSlice.advance(first, () -> false);
        assertEquals(512, partial.blocks.size());
        assertFalse(partial.events.contains("finish:true"));
        loaded.remove(owner);
        work.unload(owner);
        partial.current = false;
        WallBackfillSlice.advance(first, () -> false);
        assertEquals(WallSettlementCursor.Stage.CANCELLED, first.stage());
        assertFalse(work.beginRound());
        assertFalse(work.completed.contains(owner));

        loaded.add(owner);
        assertTrue(work.retry(owner));
        assertTrue(work.beginRound());
        var restored = new Fake(0);
        restored.blocks.putAll(partial.blocks);
        var resumed = new WallSettlementCursor<>(session.get(owner), restored);
        for (int tick = 0; tick < 5 && !resumed.terminal(); tick++) WallBackfillSlice.advance(resumed, () -> false);
        assertTrue(resumed.result().complete());
        assertEquals(946 - 512, resumed.result().written());
        assertEquals(generated.blocks, restored.blocks);
        assertEquals(1, Collections.frequency(restored.events, "finish:true"));
        assertTrue(work.finish(owner, disk.hash(), () -> session.get(owner) == disk));
        assertTrue(work.completed.matches(owner, disk.hash()));
        assertFalse(work.beginRound());
    }

    @Test void snapshotSkipsTheInjectedCornerButBuildsTheNextColumnInTheNeighbouringChunk() throws Exception {
        for (boolean injected : List.of(false, true)) {
            var areas = new SanctuaryAvoidance(List.of(new SanctuaryAvoidance.Circle(0, 0, 1024, injected)));
            var cache = new WallWorldgenPlanCache.Session(areas);
            for (var pos : List.of(new Point3i(-544, 1, -880), new Point3i(-545, 1, -880),
                    new Point3i(1024, 1, 0), new Point3i(1025, 1, 0))) {
                var original = plan(1, pos.x(), pos.z());
                var disk = CanonicalCodec.readWritePlan(CanonicalCodec.writePlan(original));
                var owner = disk.owner();
                cache.put(owner, original);
                var initial = new Fake(0);
                PublishedPlanPainter.paint(cache.get(owner), initial);
                boolean blocked = pos.x() == 1024 || injected && pos.x() == -544;
                assertEquals(blocked ? Set.of() : Set.of(pos), initial.blocks.keySet());
                var reopened = new WallWorldgenPlanCache.Session(areas);
                assertTrue(reopened.finishRead(owner, reopened.beginRead(owner), reopened.prepare(disk)));
                var loaded = new Fake(0);
                var cursor = new WallSettlementCursor<>(reopened.get(owner), loaded);
                while (!cursor.advance(1)) {}
                assertTrue(cursor.result().complete());
                assertEquals(initial.blocks, loaded.blocks);
            }
        }
    }

    @Test void publicationDiskBackfillAndRevisionKeepTheColumnOneBlockBeyondEitherCircle() throws Exception {
        var original = plan();
        var protectedPoint = new Point3i(0, 1, 0);
        var outsidePoint = new Point3i(1, 1, 0);
        var positions = List.of(protectedPoint, outsidePoint);
        var site = original.voxels().getFirst().component();
        var entities = positions.stream().map(p -> new BlockEntityIntent(p, "minecraft:chest", site, p.x(), Map.of())).toList();
        var slots = positions.stream().map(p -> new SpawnSlot(site, p.x(), p, "minecraft:villager")).toList();
        var metadata = new WriteMetadata(original.metadata().coverageHash(), 7, slots, Map.of(site, DecayState.INTACT));
        var raw = new ChunkWritePlan(original.owner(), original.recipeHash(), original.inputHash(),
                original.voxels(), original.proofs(), entities, positions, positions, positions, metadata, original.hash());
        var disk = CanonicalCodec.readWritePlan(CanonicalCodec.writePlan(raw));
        for (int radius : new int[]{1024, 2600}) {
            var areas = new SanctuaryAvoidance(List.of(new SanctuaryAvoidance.Circle(-radius, 0, radius),
                    new SanctuaryAvoidance.Circle(14500, -3000, radius == 1024 ? 2600 : 1024)));
            var cache = new WallWorldgenPlanCache.Session(areas);
            var owner = disk.owner();
            cache.put(owner, disk);
            var published = cache.get(owner);
            assertNotEquals(disk.hash(), published.hash());
            assertEquals(CanonicalCodec.writePlanHash(published), published.hash());
            assertEquals(List.of(outsidePoint), published.proofs().stream().map(BlockProof::pos).toList());
            assertEquals(List.of(entities.getLast()), published.blockEntities());
            assertEquals(List.of(outsidePoint), published.postprocess());
            assertEquals(List.of(outsidePoint), published.fluidTicks());
            assertEquals(List.of(outsidePoint), published.walkwayFeet());
            assertEquals(List.of(slots.getLast()), published.metadata().spawnSlots());
            assertEquals(7, published.metadata().gateRevision());
            assertEquals(Set.of(outsidePoint), WallPlanSupport.prepare(published, () -> {}).ownership().mask());
            var initial = new Fake(0);
            assertEquals(1, PublishedPlanPainter.paint(published, initial).written());
            assertEquals(Set.of(outsidePoint), initial.blocks.keySet());
            assertEquals(Set.of(outsidePoint), initial.satisfied);

            var reopened = new WallWorldgenPlanCache.Session(areas);
            assertTrue(reopened.finishRead(owner, reopened.beginRead(owner), reopened.prepare(disk)));
            assertEquals(published, reopened.get(owner));
            assertTrue(reopened.matchesOriginal(reopened.get(owner), disk.hash()));
            var loaded = new Fake(0);
            var cursor = new WallSettlementCursor<>(reopened.get(owner), loaded);
            while (!cursor.advance(1)) {}
            assertTrue(cursor.result().complete());
            assertEquals(initial.blocks, loaded.blocks);
            assertEquals(initial.satisfied, loaded.satisfied);
            reopened.put(owner, original);
            assertFalse(reopened.matchesOriginal(reopened.get(owner), disk.hash()));
            assertEquals(List.of(outsidePoint), reopened.get(owner).voxels().stream().map(VoxelIntent::pos).toList());
        }
        var unguarded = new WallWorldgenPlanCache.Session();
        unguarded.put(disk.owner(), disk);
        assertSame(disk, unguarded.get(disk.owner()));
        assertEquals(2, disk.voxels().size());
        var covered = ChunkPlanCompiler.outsideSanctuaries(disk, new SanctuaryAvoidance(0, 0, 1024));
        assertTrue(covered.voxels().isEmpty());
        assertTrue(covered.blockEntities().isEmpty());
        assertTrue(covered.metadata().realizedStates().isEmpty());
    }

    @Test void reuseKeepsItsLeaseDuringPublicationAndCanCancelBeforeRemainingStages() {
        var actual = new Fake(1);
        actual.publicationRemaining = 5;
        var cursor = new WallSettlementCursor<>(plan(), actual);
        WallBackfillSlice.advance(cursor, () -> actual.publicationRemaining <= 3);
        assertEquals(WallSettlementCursor.Stage.REUSE, cursor.stage());
        assertEquals(3, actual.publicationRemaining);
        assertFalse(actual.events.contains("reuse"));
        assertFalse(actual.events.contains("release"));
        cursor.cancel();
        assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
        assertEquals(2, Collections.frequency(actual.events, "publication"));
        assertEquals(1, Collections.frequency(actual.events, "release"));
    }

    @Test void metadataAndPublicationResumeWithoutRepeatingCompletedItems() {
        var actual = new Fake(0);
        actual.metadataRemaining = 7;
        actual.publicationRemaining = 5;
        var cursor = new WallSettlementCursor<>(plan(), actual);
        WallBackfillSlice.advance(cursor, () -> false);
        assertEquals(WallSettlementCursor.Stage.METADATA, cursor.stage());
        WallBackfillSlice.advance(cursor, () -> actual.metadataRemaining <= 4);
        assertEquals(4, actual.metadataRemaining);
        assertEquals(WallSettlementCursor.Stage.METADATA, cursor.stage());
        assertFalse(actual.events.contains("publish"));
        assertFalse(actual.events.contains("release"));
        WallBackfillSlice.advance(cursor, () -> actual.publicationRemaining <= 3);
        assertEquals(WallSettlementCursor.Stage.PUBLISH, cursor.stage());
        assertEquals(3, actual.publicationRemaining);
        assertFalse(actual.events.contains("release"));
        WallBackfillSlice.advance(cursor, () -> false);
        assertTrue(cursor.result().complete());
        assertEquals(7, Collections.frequency(actual.events, "entity"));
        assertEquals(5, Collections.frequency(actual.events, "publication"));
        assertEquals(1, Collections.frequency(actual.events, "finish:true"));
        assertEquals(1, Collections.frequency(actual.events, "publish"));
        assertEquals(1, Collections.frequency(actual.events, "release"));
    }

    @Test void replacementDuringPartialMetadataOrPublicationCancelsWithoutMoreItems() {
        for (boolean metadata : List.of(false, true)) {
            var actual = new Fake(0);
            actual.metadataRemaining = metadata ? 7 : 0;
            actual.publicationRemaining = 5;
            var cursor = new WallSettlementCursor<>(plan(), actual);
            WallBackfillSlice.advance(cursor, () -> false);
            WallBackfillSlice.advance(cursor, () -> metadata
                    ? actual.metadataRemaining <= 4 : actual.publicationRemaining <= 3);
            assertEquals(metadata ? WallSettlementCursor.Stage.METADATA : WallSettlementCursor.Stage.PUBLISH,
                    cursor.stage());
            var before = List.copyOf(actual.events);
            actual.current = false;
            WallBackfillSlice.advance(cursor, () -> false);
            assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
            assertEquals(before, actual.events.subList(0, before.size()));
            assertEquals(before.size() + 1, actual.events.size());
            assertEquals("release", actual.events.getLast());
        }
    }

    @Test void directAdvanceChecksBudgetBeforeEveryWorldStageButStillCancelsLostLease() {
        var actual = new Fake(0);
        var cursor = new WallSettlementCursor<>(plan(), actual);
        assertFalse(cursor.advance(10, () -> true));
        assertEquals(WallSettlementCursor.Stage.CHECK, cursor.stage());
        assertTrue(actual.events.isEmpty());
        cursor.advance(10, () -> false);
        assertEquals(WallSettlementCursor.Stage.PREPARE, cursor.stage());
        assertFalse(cursor.advance(10, () -> true));
        assertEquals(List.of("check"), actual.events);
        actual.current = false;
        assertTrue(cursor.advance(10, () -> true));
        assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
        assertEquals(List.of("check", "release"), actual.events);
    }

    @Test void pendingBackgroundPreparationYieldsOnceAndNeverPublishesAnOldLease() {
        for (boolean reuse : List.of(false, true)) {
            var actual = new Fake(reuse ? 1 : 0);
            var ready = new java.util.concurrent.atomic.AtomicBoolean();
            var polls = new java.util.concurrent.atomic.AtomicInteger();
            var boundary = new WallSettlementCursor.Boundary<String>() {
                public boolean preserveCompleted() { return actual.preserveCompleted(); }
                public void reuseCompleted() { actual.reuseCompleted(); }
                public void prepare() { actual.prepare(); }
                public boolean prepare(java.util.function.BooleanSupplier yield) {
                    polls.incrementAndGet();
                    if (!ready.get()) return false;
                    prepare(); return true;
                }
                public boolean reuseCompleted(java.util.function.BooleanSupplier yield) {
                    polls.incrementAndGet();
                    if (!ready.get()) return false;
                    reuseCompleted(); return true;
                }
                public PublishedPlanPainter.World<String> world() { return actual.world(); }
                public void publish() { actual.publish(); }
                public void release() { actual.release(); }
                public boolean current() { return actual.current(); }
            };
            var cursor = new WallSettlementCursor<>(plan(), boundary);
            WallBackfillSlice.advance(cursor, () -> false);
            assertEquals(1, polls.get(), "后台结果未到时必须立即让出，不能空转轮询");
            assertEquals(reuse ? WallSettlementCursor.Stage.REUSE : WallSettlementCursor.Stage.PREPARE, cursor.stage());
            assertEquals(List.of("check"), actual.events);
            actual.current = false;
            ready.set(true);
            WallBackfillSlice.advance(cursor, () -> false);
            assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
            assertEquals(List.of("check", "release"), actual.events);
        }
    }
    @Test void tickSlicesCapWorkAndOnlyPublishAfterAFullPaint() {
        var plan = plan(1100);
        var expected = new Fake(0);
        var result = frozen(plan, expected);
        var actual = new Fake(0);
        var cursor = new WallSettlementCursor<>(plan, actual);
        for (int written : List.of(512, 1024, 1100)) {
            WallBackfillSlice.advance(cursor, () -> false);
            assertEquals(written, actual.blocks.size());
            assertFalse(actual.events.contains("finish:true"));
            assertFalse(actual.events.contains("publish"));
        }
        WallBackfillSlice.advance(cursor, () -> false);
        assertEquals(result, cursor.result());
        assertEquals(expected.events, actual.events);
        assertEquals(expected.blocks, actual.blocks);
    }

    @Test void metadataExhaustingTheSliceDefersPublicationUntilTheNextTick() {
        var actual = new Fake(0);
        var cursor = new WallSettlementCursor<>(plan(), actual);
        WallBackfillSlice.advance(cursor, () -> false);
        assertEquals(WallSettlementCursor.Stage.METADATA, cursor.stage());
        WallBackfillSlice.advance(cursor, () -> actual.events.contains("finish:true"));
        assertEquals(WallSettlementCursor.Stage.PUBLISH, cursor.stage(),
                "元数据用尽本刻预算后，群系涂写和更新通知必须留到下刻");
        assertFalse(actual.events.contains("publish"));
        assertFalse(actual.events.contains("release"), "暂停时仍持有原区块与计划租约");

        WallBackfillSlice.advance(cursor, () -> false);
        assertTrue(cursor.result().complete());
        assertEquals(1, Collections.frequency(actual.events, "finish:true"));
        assertEquals(1, Collections.frequency(actual.events, "publish"));
        assertEquals(1, Collections.frequency(actual.events, "release"));
    }

    @Test void aPlanReplacedWhilePublicationIsPausedNeverPublishesItsOldFootprint() {
        var actual = new Fake(0);
        var cursor = new WallSettlementCursor<>(plan(), actual);
        WallBackfillSlice.advance(cursor, () -> false);
        WallBackfillSlice.advance(cursor, () -> actual.events.contains("finish:true"));
        actual.current = false;
        WallBackfillSlice.advance(cursor, () -> false);
        assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
        assertFalse(actual.events.contains("publish"));
        assertEquals(1, Collections.frequency(actual.events, "release"));
    }

    @Test void timeBudgetStopsMidBatchAndLeaseLossPreventsFinishingOldPlan() {
        var actual = new Fake(0);
        var cursor = new WallSettlementCursor<>(plan(600), actual);
        // 用已访问体素模拟时钟，不依赖测试机速度，确保惰性暂停发生在批内。
        WallBackfillSlice.advance(cursor, () -> actual.blocks.size() >= 21);
        assertEquals(21, actual.blocks.size());
        WallBackfillSlice.advance(cursor, () -> actual.blocks.size() >= 32);
        assertEquals(32, actual.blocks.size());
        actual.current = false;
        WallBackfillSlice.advance(cursor, () -> false);
        assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
        assertEquals(32, actual.blocks.size());
        assertFalse(actual.events.contains("finish:true"));
        assertFalse(actual.events.contains("publish"));
        assertEquals(1, Collections.frequency(actual.events, "release"));
    }

    @Test void everyPauseMatchesFrozenOuterOrderAndRealPlan() {
        var plan = plan();
        int compared = 0;
        for (int flags = 0; flags < 32; flags++) {
            var old = new Fake(flags);
            var expected = frozen(plan, old);
            long tail = old.random.nextLong();
            for (int cut = 0; cut < 9; cut++) {
                var actual = new Fake(flags);
                var cursor = new WallSettlementCursor<>(plan, actual);
                for (int step = 0; step < cut && !cursor.terminal(); step++) cursor.advance(1);
                assertEquals(expected, cursor.runAll());
                assertEquals(old.events, actual.events, "flags=" + flags + " cut=" + cut);
                assertEquals(old.blocks, actual.blocks);
                assertEquals(old.satisfied, actual.satisfied);
                assertEquals(tail, actual.random.nextLong());
                assertEquals(1, Collections.frequency(actual.events, "release"));
                var before = List.copyOf(actual.events);
                assertEquals(expected, cursor.runAll()); assertEquals(before, actual.events);
                compared++;
            }
        }
        assertEquals(288, compared);
    }

    @Test void metadataIsASeparateStageAndCancellationNeverPublishes() {
        var actual = new Fake(0);
        var cursor = new WallSettlementCursor<>(plan(), actual);
        while (cursor.stage() != WallSettlementCursor.Stage.METADATA) {
            cursor.advance(1);
            assertFalse(actual.events.contains("finish:true"));
            assertFalse(actual.events.contains("publish"));
        }
        assertEquals(2, actual.blocks.size());
        cursor.cancel();
        assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
        assertFalse(actual.events.contains("finish:true"));
        assertFalse(actual.events.contains("publish"));
        assertThrows(IllegalStateException.class, cursor::result);
        assertEquals(1, Collections.frequency(actual.events, "release"));
    }

    @Test void worldChunkLeaseOrHashLossAtEveryBoundaryCancelsWithoutMoreWork() {
        int reached = 0;
        for (var target : List.of(WallSettlementCursor.Stage.CHECK, WallSettlementCursor.Stage.REUSE,
                WallSettlementCursor.Stage.PREPARE, WallSettlementCursor.Stage.PAINT,
                WallSettlementCursor.Stage.METADATA, WallSettlementCursor.Stage.PUBLISH)) {
            var actual = new Fake(target == WallSettlementCursor.Stage.REUSE ? 1 : 0);
            var cursor = new WallSettlementCursor<>(plan(), actual);
            for (int limit = 0; cursor.stage() != target && limit < 15; limit++) cursor.advance(1);
            assertEquals(target, cursor.stage());
            var before = new ArrayList<>(actual.events); actual.current = false;
            cursor.advance(1); before.add("release");
            assertEquals(before, actual.events);
            assertEquals(WallSettlementCursor.Stage.CANCELLED, cursor.stage());
            cursor.cancel(); assertEquals(before, actual.events); reached++;
        }
        assertEquals(6, reached);
    }

    @Test void outerPortExceptionsReleaseOnceAndCannotReplay() {
        for (String point : List.of("check", "reuse", "prepare", "world", "publish", "release")) {
            var old = new Fake(point.equals("reuse") ? 1 : 0); old.failure = point;
            var expected = assertThrows(IllegalStateException.class, () -> frozen(plan(), old));
            var actual = new Fake(point.equals("reuse") ? 1 : 0); actual.failure = point;
            var cursor = new WallSettlementCursor<>(plan(), actual);
            var failure = assertThrows(IllegalStateException.class, cursor::runAll);
            assertEquals(expected.getMessage(), failure.getMessage());
            assertEquals(old.events, actual.events);
            assertEquals(WallSettlementCursor.Stage.FAILED, cursor.stage());
            var before = List.copyOf(actual.events);
            assertThrows(IllegalStateException.class, cursor::runAll); assertEquals(before, actual.events);
        }
    }

    /** 保留迁移前的结案次序与 finally 外层，内部落块使用独立冻结实现。 */
    private static PublishedPlanPainter.Result frozen(ChunkWritePlan plan, Fake world) {
        try {
            if (world.preserveCompleted()) {
                world.reuseCompleted();
                return new PublishedPlanPainter.Result(true, 0, 0);
            }
            world.prepare(); world.world();
            var result = FrozenPublishedPlanPainter.paint(plan, world);
            if (result.complete()) world.publish();
            return new PublishedPlanPainter.Result(result.complete(), result.written(), result.failed());
        } finally { world.release(); }
    }

    private static ChunkWritePlan plan() {
        return plan(2);
    }

    static ChunkWritePlan plan(int count) {
        return plan(count, 0, 0);
    }

    private static ChunkWritePlan plan(int count, int x, int z) {
        String hash = "a".repeat(64);
        var id = new SiteId("wall", SiteKind.WALL, 1);
        // 测试计划完整位于同一所属区块，分批处理应覆盖所有体素。
        var voxels = java.util.stream.IntStream.range(0, count).mapToObj(i -> new VoxelIntent(
                new Point3i(x + (i & 15), 1 + (i >> 8), z + ((i >> 4) & 15)),
                IntentKind.SOLID, Part.CORE, new BlockSpec("minecraft:stone", Map.of()), id, 400, true, true)).toList();
        var body = new ComponentVoxels(id, new Bounds(x, 0, z, x + 16, 3 + (count >> 8), z + 16),
                voxels, List.of(), List.of(), List.of(), hash);
        var component = new ComponentVoxels(body.id(), body.bounds(), body.voxels(), body.blockEntities(),
                body.spawnSlots(), body.requiredRoutes(), CanonicalCodec.componentHash(body));
        var cell = new RealizationCell(new CellKey(hash, "minecraft:overworld", 0), List.of(), List.of(component),
                hash, 0, hash, hash);
        var before = new HashMap<Point3i, String>();
        for (var voxel : voxels) before.put(voxel.pos(), "minecraft:air{}");
        var plan = new ChunkPlanCompiler().compile(new ChunkKey("minecraft:overworld", x >> 4, z >> 4), hash, List.of(cell), before);
        assertEquals(count, plan.voxels().size());
        return plan;
    }

    private static final class Fake implements WallSettlementCursor.Boundary<String>,
            PublishedPlanPainter.World<String>, FrozenPublishedPlanPainter.World<String> {
        final List<String> events = new ArrayList<>();
        final Map<Point3i, String> blocks = new HashMap<>();
        final Random random = new Random(17);
        Set<Point3i> satisfied = Set.of();
        Set<Point3i> protectedPositions = Set.of();
        final int flags;
        String failure;
        boolean current = true;
        int metadataRemaining, publicationRemaining;
        Fake(int flags) {
            this.flags = flags;
            if ((flags & 8) != 0) blocks.put(new Point3i(0, 1, 0), "minecraft:stone");
        }
        void event(String text) { events.add(text); if (text.equals(failure)) throw new IllegalStateException(text); }
        public boolean preserveCompleted() { event("check"); return (flags & 1) != 0; }
        public void reuseCompleted() { event("reuse"); }
        public boolean reuseCompleted(java.util.function.BooleanSupplier shouldYield) {
            if (publicationRemaining > 0 && !publish(shouldYield)) return false;
            reuseCompleted();
            return true;
        }
        public void prepare() { event("prepare"); }
        public PublishedPlanPainter.World<String> world() { event("world"); return this; }
        public void publish() { event("publish"); }
        public boolean publish(java.util.function.BooleanSupplier shouldYield) {
            while (publicationRemaining > 0) {
                if (shouldYield.getAsBoolean()) return false;
                event("publication");
                publicationRemaining--;
            }
            publish();
            return true;
        }
        public void release() { event("release"); }
        public boolean current() { return current; }
        public boolean validHeight(int y) { return true; }
        public String resolve(BlockSpec spec) {
            if ((flags & 16) != 0) throw new IllegalStateException("材料故障");
            return spec.id();
        }
        public String read(Point3i p) { return blocks.getOrDefault(p, "minecraft:air"); }
        public boolean preserve(Point3i p, String state) { return protectedPositions.contains(p); }
        public boolean write(Point3i p, String target) {
            event("write:" + p.x()); event("random:" + random.nextLong());
            if ((flags & 2) != 0 && p.x() == 0) return false;
            blocks.put(p, target); return true;
        }
        public void finish(Set<Point3i> points, boolean complete) {
            satisfied = points;
            if ((flags & 4) != 0) throw new IllegalStateException("元数据故障");
            event("finish:" + complete);
        }
        public boolean finish(Set<Point3i> points, boolean complete,
                java.util.function.BooleanSupplier shouldYield) {
            while (metadataRemaining > 0) {
                if (shouldYield.getAsBoolean()) return false;
                event("entity");
                metadataRemaining--;
            }
            finish(points, complete);
            return true;
        }
        public void failure(Point3i p, RuntimeException failure) { event("failure:" + failure.getMessage()); }
        public void written(Point3i p, String target, int count) {}
    }
}
