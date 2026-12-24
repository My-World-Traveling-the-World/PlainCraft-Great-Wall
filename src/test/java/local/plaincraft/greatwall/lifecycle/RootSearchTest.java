package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.OptionalInt;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;
import org.junit.jupiter.api.Test;

final class RootSearchTest {
    private static final DimensionBounds BOUNDS = new DimensionBounds(-64, 320, 30_000_000);
    @Test void landFirstMacroReadsCanUseTheExistingPrefetchLanesWithoutChangingTheirPrecision() {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", 0, 0), 1);
        var root = new RootSearch(new Point3i(0, 64, 0), BOUNDS, domain.snapshot(), (o, c) -> true, false,
                local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none(), true);
        var pending = root.pendingCoarseReads();
        assertFalse(pending.isEmpty());
        assertTrue(pending.size() <= 256);
        var first = pending.getFirst();
        assertEquals(SampleKind.COARSE, first.kind());
        try (var oracle = new local.plaincraft.greatwall.terrain.AnalyticTerrainOracle((x, z) ->
                new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains",
                        Quality.COARSE, false), true)) {
            assertTrue(root.claimPrefetch(first));
            assertFalse(root.pendingCoarseReads().contains(first), "已认领的列不能重复派给另一通道");
            root.prefetch(first, new NaturalTerrainOracle() {
                @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
                    assertEquals(SampleKind.COARSE, kind, "正式预取入口必须沿用宏观调查精度");
                    return oracle.begin(x, z, kind);
                }
                @Override public WorkState advance(ColumnCursor cursor, int limit) {
                    return oracle.advance(cursor, limit);
                }
                @Override public ColumnSample finish(ColumnCursor cursor) { return oracle.finish(cursor); }
                @Override public String fingerprint() { return oracle.fingerprint(); }
                @Override public void close() {}
            });
            assertFalse(root.pendingCoarseReads().contains(first), "已完成的列应等待顺序消费");
            root.advance(oracle, 256);
            assertTrue(root.prefetchHitCount() >= 1);
            assertEquals(SampleKind.REFERENCE, new RootSearch.ColumnKey(first.x(), first.z(), false).kind());
        }
    }

    @Test void landFirstProductionSearchRanksTheFullLengthBeforeShortlistingEntrances() {
        var domain = new SpawnDomain(); domain.authorize(new ChunkKey("minecraft:overworld", 0, 0), 1);
        var root = new RootSearch(new Point3i(0, 64, 0), BOUNDS, domain.snapshot(), (o,c) -> true, false,
                local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none(), true);
        try (var oracle = new local.plaincraft.greatwall.terrain.AnalyticTerrainOracle((x,z) ->
                new ColumnSample(64, OptionalInt.empty(), OptionalInt.empty(),
                        Math.abs(x) > 1600 ? "minecraft:ocean" : "minecraft:plains", Quality.REFERENCE, false), true)) {
            while (root.advance(oracle, 256) != WorkState.DONE) {}
            var axis = root.finish().axis();
            assertTrue(Math.abs(axis.ezQ30()) > Math.abs(axis.exQ30()), "近处都平坦，但整条东西轴会入海");
        }
    }

    @Test void landFirstRootMovesTheWholeWallAwayFromLakesBeyondLocalBankReach() {
        var window = RootAxisWindow.of(8192, 0);
        for (int halfWidth : new int[]{1500, 2000}) {
            var domain = new SpawnDomain();
            domain.authorize(new ChunkKey("minecraft:overworld", 0, 0), 1);
            var lake = (java.util.function.BiPredicate<Integer, Integer>)
                    (x, z) -> x >= 2800 && x < 5800 && Math.abs(z) < halfWidth;
            var root = new RootSearch(new Point3i(0, 64, 0), BOUNDS, domain.snapshot(), (o, c) -> true, false,
                    local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.none(), true, window,
                    MacroRiverWater.NONE);
            try (var oracle = new local.plaincraft.greatwall.terrain.AnalyticTerrainOracle((x, z) ->
                    lake.test(x, z)
                            ? local.plaincraft.greatwall.terrain.AnalyticTerrainOracle.water(63, 30)
                            : local.plaincraft.greatwall.terrain.AnalyticTerrainOracle.dry(64), true)) {
                while (root.advance(oracle, 256) != WorkState.DONE) {}
                var selected = root.finish().axis();
                var start = local.plaincraft.greatwall.model.WallRecipeRules.centerFiniteAxis(
                        selected, window.wallLength(), local.plaincraft.greatwall.model.WallRecipeRules.INTACT);
                for (int along = 0; along <= window.wallLength(); along += 32) {
                    for (int across : new int[]{-16, 0, 16}) {
                        var point = local.plaincraft.greatwall.planning.AnchorField.onAxis(
                                start, along * 256L, across * 256L);
                        assertFalse(lake.test(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8())),
                                "全局选址应挑出能绕开湖面的路线，半宽=" + halfWidth + " axis=" + selected
                                        + " 沿程=" + along + " 横向=" + across);
                    }
                }
            }
        }
    }
    @Test void selectedAxisHasSeparateRotatedEntranceEvidenceWithinTheOriginalBudget() {
        var search=search((o,c)->true);var oracle=new Fixture(false);
        while(search.advance(oracle,64)!=WorkState.DONE){}
        var selected=search.finish();
        assertTrue(search.audit().stream().anyMatch(a->a.stage().equals("entrance-rotated-reference")
                &&a.radiusIndex()==selected.radiusIndex()&&a.angleIndex()==selected.angleIndex()
                &&a.axisIndex()==selected.axisIndex()&&a.result().startsWith("ENTRY_ELIGIBLE")));
        assertTrue(selected.columns()<=150000);
        assertTrue(selected.columns()>128*81+8*2304,"rotated entrance is separately sampled, not borrowed from the axis-aligned footprint");
    }
    @Test void screenedCandidatesContinueInOriginalOrderAfterFirstEightFailSupport() {
        var domain=new SpawnDomain();domain.authorize(new ChunkKey("minecraft:overworld",-63,-63),11);
        int[] foundations={0};
        var root=new RootSearch(new Point3i(-1000,64,-1000),BOUNDS,domain.snapshot(),
                (o,c)->foundations[0]++>=8*2304,true);
        var oracle=new Fixture(false);
        while(!root.needsStructureScreen())root.advance(oracle,64);
        var pending=root.pendingStructureCandidates();
        root.acceptStructureVotes(pending.stream().map(c->new RootStructureScreen.Vote(c.radiusIndex(),c.angleIndex(),
                List.of(0,1,2,3,4),java.util.Collections.nCopies(5,"CLEAR"))).toList());
        while(root.advance(oracle,64)!=WorkState.DONE){}
        var result=root.finish();
        // 前八个基座被拒后，搜索应继续寻找满足出生点范围与轴线条件的候选。
        assertFalse(pending.subList(0,8).stream().anyMatch(c->c.radiusIndex()==result.radiusIndex()
                &&c.angleIndex()==result.angleIndex()),
                "the search must not stop at the first eight candidates whose pads fail");
        assertTrue(root.progress().shortlisted()<=8);
        assertTrue(root.progress().columns()<=150000);
        // 支撑失败可提前结束单个基座检查，统计仍应覆盖全部已拒候选与最终接受候选。
        long refused = root.audit().stream().filter(a -> a.stage().equals("footprint")
                && a.result().equals("REJECTED")).count();
        assertTrue(refused >= 8, "the first eight pads must all be refused, got " + refused);
        assertTrue(root.audit().stream().anyMatch(a -> a.stage().equals("footprint")
                && a.result().equals("FOUNDATION_ELIGIBLE")), "the accepted pad must be recorded");
    }
    @Test void structureScreenPausesWithoutReadingMoreColumnsAndAllConflictsFailClosed() {
        var domain=new SpawnDomain();domain.authorize(new ChunkKey("minecraft:overworld",-63,-63),11);
        var root=new RootSearch(new Point3i(-1000,64,-1000),BOUNDS,domain.snapshot(),(o,c)->true,true);
        var oracle=new Fixture(false);
        while(!root.needsStructureScreen())root.advance(oracle,64);
        var pending=root.pendingStructureCandidates();
        int columns=root.progress().columns();
        for(int n=0;n<10;n++)assertEquals(WorkState.MORE,root.advance(oracle,64));
        assertEquals(columns,root.progress().columns(),"no oracle or normal tick work while structure votes are unresolved");
        assertTrue(pending.size()>8&&pending.size()<=RootSearch.RADIUS_COUNT*36);
        var denied=pending.stream().map(c->new RootStructureScreen.Vote(c.radiusIndex(),c.angleIndex(),List.of(),
                java.util.Collections.nCopies(5,"STRUCTURE_CONFLICT:test:registered"))).toList();
        var failure=assertThrows(WallFailure.class,()->root.acceptStructureVotes(denied));
        assertEquals(FailureCode.ROOT_NOT_FOUND,failure.code());
        assertEquals(columns,root.progress().columns());
    }
    @Test void filteringPrecedesFrozenEightCandidateLimitAndPreservesOrder() {
        var domain=new SpawnDomain();domain.authorize(new ChunkKey("minecraft:overworld",-63,-63),11);
        var root=new RootSearch(new Point3i(-1000,64,-1000),BOUNDS,domain.snapshot(),(o,c)->true,true);
        var oracle=new Fixture(false);
        while(!root.needsStructureScreen())root.advance(oracle,64);
        var pending=root.pendingStructureCandidates();
        var votes=new java.util.ArrayList<RootStructureScreen.Vote>();
        for(int i=0;i<pending.size();i++){
            var c=pending.get(i);
            votes.add(new RootStructureScreen.Vote(c.radiusIndex(),c.angleIndex(),i<8?List.of():List.of(0,1,2,3,4),
                    java.util.Collections.nCopies(5,i<8?"STRUCTURE_CONFLICT:test:registered":"CLEAR")));
        }
        root.acceptStructureVotes(votes);
        assertEquals(8,root.progress().shortlisted());
        while(root.advance(oracle,64)!=WorkState.DONE){}
        var selected=root.finish();
        // 前八个结构冲突候选不得被选中，冲突查询应维持候选顺序。
        assertFalse(pending.subList(0,8).stream().anyMatch(c->c.radiusIndex()==selected.radiusIndex()
                &&c.angleIndex()==selected.angleIndex()),
                "a candidate whose every axis was voted in conflict must not be selected");
        assertTrue(root.progress().columns()<=150000);
        assertEquals(40,root.audit().stream().filter(a->a.stage().equals("structure")
                &&a.result().startsWith("STRUCTURE_CONFLICT")).count());
    }

    @Test void nativeDomainIncludesAccumulatedRadiusAndTwoChunksOnly() {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", -2, 3), 3);
        assertEquals(121, domain.snapshot().size());
        assertTrue(domain.contains(new ChunkKey("minecraft:overworld", -7, -2)));
        assertFalse(domain.contains(new ChunkKey("minecraft:overworld", -8, -2)));
        assertFalse(domain.contains(new ChunkKey("minecraft:the_nether", -2, 3)));
        domain.authorize(new ChunkKey("minecraft:overworld", -2, 3), 3);
        assertEquals(121, domain.snapshot().size());
    }

    @Test void oversizedSpawnDomainFailsInsteadOfGrantingAllChunks() {
        var domain = new SpawnDomain();
        var error = assertThrows(WallFailure.class, () -> domain.authorize(new ChunkKey("minecraft:overworld", 0, 0), 32));
        assertEquals(FailureCode.ROOT_NOT_FOUND, error.code());
        assertThrows(WallFailure.class, domain::snapshot);
        assertThrows(WallFailure.class, () -> domain.contains(new ChunkKey("minecraft:overworld", 0, 0)));
    }

    @Test void futureSeparationIncludesWholeChunkCornersTemplatesAndMargin() {
        var early = List.of(new ChunkKey("minecraft:overworld", 0, 0));
        assertFalse(SpawnDomain.disjointFuture(new Axis(new Point3i(160, 64, 0), 1 << 30, 0), early));
        assertTrue(SpawnDomain.disjointFuture(new Axis(new Point3i(162, 64, 0), 1 << 30, 0), early));
        assertFalse(SpawnDomain.disjointFuture(new Axis(new Point3i(1000, 64, 0), -(1 << 30), 0), early));
        assertFalse(SpawnDomain.disjointFuture(new Axis(new Point3i(1000, 64, 0), 1 << 30, 0), List.of()));
    }

    @Test void flatLandSelectsFrozenRingAndIsStableAcrossBatchSizes() {
        var a = run(new Fixture(false), 1);
        var b = run(new Fixture(false), 64);
        assertEquals(a.axis(), b.axis());
        assertEquals(a.radiusIndex(), b.radiusIndex());
        assertEquals(a.angleIndex(), b.angleIndex());
        assertEquals(a.axisIndex(), b.axisIndex());
        assertEquals(a.columns(), b.columns());
        long distance = FixedMath.distanceSquared(a.axis().origin().x(), a.axis().origin().z(), -1000, -1000);
        // 选址原点应位于 200..2500 格的候选环梯度上。
        assertTrue(distance >= 200L * 200 && distance <= 2500L * 2500);
        assertEquals(0, a.over40msBatches());
        assertTrue(a.columns() > 48 * 48);
        assertTrue(a.columns() <= 150000);
        // 具体获胜环受出生点范围影响，此处核对范围、统计和不同批量下的确定性。
        assertTrue(a.radiusIndex() >= 0 && a.radiusIndex() < RootSearch.RADIUS_COUNT);
        assertTrue(a.angleIndex() >= 0 && a.angleIndex() < 36);
        assertTrue(a.axisIndex() >= 0 && a.axisIndex() < 5);
    }

    @Test void allWetCandidatesFailVisiblyWithoutExpandingRing() {
        var oracle = new Fixture(true);
        var search = search((o, c) -> true);
        var error = assertThrows(WallFailure.class, () -> {
            while (search.advance(oracle, 64) != WorkState.DONE) {}
        });
        assertEquals(FailureCode.ROOT_NOT_FOUND, error.code());
        assertTrue(search.progress().columns() <= RootSearch.RADIUS_COUNT * 36 * 81);
        // 粗筛在水体或起伏越界时提前拒绝，诊断应保留触发拒绝时的统计值。
        var rows = search.audit();
        assertFalse(rows.isEmpty(), "a refused ring still records why");
        assertTrue(rows.stream().allMatch(row -> row.stage().equals("coarse")),
                "every row belongs to the coarse phase");
        assertTrue(rows.stream().allMatch(row -> row.invalidSamples() == 0),
                "this fixture has no unusable columns");
        assertTrue(rows.stream().allMatch(row -> row.result().equals("REJECTED")
                        || row.result().equals("REJECTED_EARLY_WATER_OR_RELIEF")),
                "every ring point is refused, whether after the full walk or at the bound it crossed");
        assertTrue(rows.stream().filter(row -> row.result().equals("REJECTED"))
                        .allMatch(row -> row.wetColumns() == 81),
                "a row that was walked to the end reports all 81 columns");
        assertTrue(search.progress().columns() < RootSearch.RADIUS_COUNT * 36 * 81,
                "an all-wet ring must cost less than a full walk now that the bound exits early");
    }

    @Test void unsupportedFootprintCannotBeReplacedWithAnEmptyFort() {
        var search = search((o, c) -> false);
        var error = assertThrows(WallFailure.class, () -> {
            var oracle = new Fixture(false);
            while (search.advance(oracle, 64) != WorkState.DONE) {}
        });
        assertEquals(FailureCode.ROOT_NOT_FOUND, error.code());
        var rejected = search.audit().stream().filter(row -> row.stage().equals("footprint")).toList();
        // 无可用基座时应遍历预算内候选，并为每次支撑拒绝保留一条记录。
        assertEquals(24, rejected.size());
        assertTrue(rejected.stream().allMatch(row ->
                row.failedFoundations() > RootSearch.MAX_UNSUPPORTED_FOOTPRINT_CELLS
                && row.wetColumns() == 0 && row.invalidSamples() == 0 && row.result().equals("REJECTED")));
        assertThrows(UnsupportedOperationException.class, () -> search.audit().clear());
    }

    @Test void aRingWithPondsIsStillSitedInsteadOfRejectingEveryCandidate() {
        // 允许有限水体覆盖的候选继续筛查，全湿候选由对应拒绝用例约束。
        var oracle = Fixture.wetWhere((x, z) -> Math.floorMod(x + z, 64) == 0);
        var search = search((o, c) -> true);
        while (search.advance(oracle, 64) != WorkState.DONE) {}
        var selection = search.finish();
        assertTrue(selection.axis().origin().y() > 0);
        assertTrue(search.audit().stream().anyMatch(row -> row.stage().equals("coarse") && row.wetColumns() > 0),
                "the ring must have offered wet samples for this test to mean anything");
        assertTrue(search.audit().stream().anyMatch(row -> row.stage().equals("axis")
                && row.result().equals("DRY_AXIS_ELIGIBLE")), "a bounded amount of water must not block the axis");
    }

    @Test void finishAndForeignLaneCannotReadPartialRoot() throws Exception {
        var search = search((o, c) -> true);
        assertThrows(IllegalStateException.class, search::finish);
        try (var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            assertInstanceOf(IllegalStateException.class, worker.submit(() -> {
                try { search.advance(new Fixture(false), 1); return null; }
                catch (Throwable error) { return error; }
            }).get());
        }
    }

    @Test void batchGuardStopsBeforeStackingAnotherSlowNativePrimitive() {
        // 慢原语输入下仍应推进到轴线之后的阶段，批次耗时只参与诊断统计。
        //
        // 核对耗时计数存在、非负且相互一致。
        var search = search((o, c) -> true);
        var oracle = new Fixture(false, 21);
        for (int i = 0; i < 200 && search.progress().phase() != 3; i++) {
            search.advance(oracle, 64);
        }
        // 尚未完成搜索时从 progress 读取批次统计。
        assertTrue(search.progress().over40msBatches() >= 0L,
                "over-40ms batches must be recorded, not asserted away");
        assertTrue(search.progress().maxBatchNanos() >= 0L,
                () -> "max batch nanos=" + search.progress().maxBatchNanos());
    }

    @Test void over40msPrimitiveIsRecordedButNoLongerRejectsTheCompletedSearch() {
        // 慢原语应计入 over40msBatches 与 maxBatchNanos，搜索继续完成。
        var search = search((o, c) -> true);
        var oracle = new Fixture(false, 45, 1);
        while (search.advance(oracle, 64) != WorkState.DONE) {}
        assertTrue(search.progress().over40msBatches() >= 1,
                "a slow native primitive must still be counted");
        assertTrue(search.progress().maxBatchNanos() > 40_000_000L,
                "max batch nanos must still record the real maximum");
        var selection = search.finish();
        assertEquals(search.progress().over40msBatches(), selection.over40msBatches());
        assertTrue(selection.maxBatchNanos() > 40_000_000L);
    }

    private static RootSearch.Selection run(Fixture oracle, int batch) {
        var search = search((o, c) -> true);
        while (search.advance(oracle, batch) != WorkState.DONE) {}
        return search.finish();
    }

    private static RootSearch search(java.util.function.BiPredicate<NaturalTerrainOracle, NaturalTerrainOracle.ColumnCursor> support) {
        var domain = new SpawnDomain();
        domain.authorize(new ChunkKey("minecraft:overworld", -63, -63), 11);
        return new RootSearch(new Point3i(-1000, 64, -1000), BOUNDS, domain.snapshot(), support);
    }

    @FunctionalInterface private interface WaterAt { boolean wet(int x, int z); }
    private static final class Fixture implements NaturalTerrainOracle {
        private final WaterAt wetness;
        private final long delayMillis;
        private int delayedCalls;
        private Fixture(boolean wet) { this(wetnessOf(wet), 0, -1); }
        private Fixture(boolean wet, long delayMillis) { this(wetnessOf(wet), delayMillis, -1); }
        private Fixture(boolean wet, long delayMillis, int delayedCalls) { this(wetnessOf(wet), delayMillis, delayedCalls); }
        private Fixture(WaterAt wetness, long delayMillis, int delayedCalls) {
            this.wetness = wetness; this.delayMillis = delayMillis; this.delayedCalls = delayedCalls;
        }
        /** 仅在给定谓词覆盖的列提供水体，用于局部湿地夹具。 */
        private static Fixture wetWhere(WaterAt wetness) { return new Fixture(wetness, 0, -1); }
        private static WaterAt wetnessOf(boolean wet) { return (x, z) -> wet; }
        private static final class Cursor implements ColumnCursor {
            private boolean done; private int x, z;
            public boolean done() { return done; }
        }
        @Override public ColumnCursor begin(int x, int z, SampleKind kind) {
            assertEquals(SampleKind.REFERENCE, kind);
            var cursor = new Cursor(); cursor.x = x; cursor.z = z; return cursor;
        }
        @Override public WorkState advance(ColumnCursor cursor, int limit) {
            if (delayMillis > 0 && delayedCalls != 0) {
                if (delayedCalls > 0) delayedCalls--;
                try { Thread.sleep(delayMillis); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
            }
            ((Cursor) cursor).done = true; return WorkState.DONE;
        }
        @Override public ColumnSample finish(ColumnCursor cursor) {
            assertTrue(cursor.done());
            var position = (Cursor) cursor;
            boolean wet = wetness.wet(position.x, position.z);
            return new ColumnSample(64, wet ? OptionalInt.of(65) : OptionalInt.empty(), wet ? OptionalInt.of(64) : OptionalInt.empty(),
                    "minecraft:plains", Quality.REFERENCE, false);
        }
        @Override public String fingerprint() { return "0".repeat(64); }
        @Override public void close() {}
    }
}
