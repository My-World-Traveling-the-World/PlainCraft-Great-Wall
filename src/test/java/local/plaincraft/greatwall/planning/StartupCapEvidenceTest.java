package local.plaincraft.greatwall.planning;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.diagnostics.CompileWindowMemory;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.terrain.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 从原始窄带输入验证补列、重新判定、最终所属区块和实际落块的完整接线。 */
class StartupCapEvidenceTest {
    @TempDir Path directory;
    @BeforeAll static void bootstrap(){ImportedProductionPlanTest.bootstrap();}

    @Test void cancellingPreflightCancelsAndAbandonsItsActualSupplementalColumns() throws Exception {
        var fixture = RealizedCapSamplingTest.fixture(8);
        var entered = new CountDownLatch(1);
        var abandoned = new CountDownLatch(1);
        try (var io = Executors.newSingleThreadExecutor();
             var scheduler = new PlannerScheduler(fixture.recipe(), () -> new NaturalTerrainOracle() {
                 public ColumnCursor begin(int x, int z, SampleKind kind) { entered.countDown(); return () -> false; }
                 public WorkState advance(ColumnCursor cursor, int limit) { return WorkState.MORE; }
                 public ColumnSample finish(ColumnCursor cursor) { throw new AssertionError("未完成列"); }
                 public void abandon(ColumnCursor cursor) { abandoned.countDown(); }
                 public String fingerprint() { return fixture.recipe().terrainHash(); }
                 public void close() {}
             }, new SegmentCacheStore(directory.resolve("cancel"), fixture.recipe()), io)) {
            var prepared = StartupCapEvidence.prepare(List.of(fixture.plan()), fixture.index(), fixture.protection(),
                    ImportedProductionPlanTest.planner(fixture.recipe()), scheduler, () -> {});
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(prepared.cancel(false));
            assertTrue(abandoned.await(5, TimeUnit.SECONDS));
            assertFalse(scheduler.closed());
        }
    }

    @Test void actualProtectedGapCompletesItsCapsAndPublishesTheirNewChunks() throws Exception {
        // 让真实17格采样带跨区块，避免测试只覆盖坐标原点的对称情况。
        var f=RealizedCapSamplingTest.fixture(8);var reads=new HashSet<String>();
        var planner=ImportedProductionPlanTest.planner(f.recipe());
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(f.recipe(),
                ()->new AnalyticTerrainOracle((x,z)->{synchronized(reads){reads.add(x+","+z);}return AnalyticTerrainOracle.dry(64);},true),
                new SegmentCacheStore(directory.resolve("protected"),f.recipe()),io);
                var prepared=StartupCapEvidence.prepare(List.of(f.plan()),f.index(),f.protection(),planner,scheduler,()->{})
                        .get(60,TimeUnit.SECONDS)) {
            assertTrue(prepared.supplementalColumns()>0,"必须确实发生补采，不能用预填完整列的夹具");
            assertEquals(reads.size(),prepared.supplementalColumns());
            assertTrue(prepared.terrain().contains(242,-7));
            assertFalse(prepared.terrain().contains(0,28),"收口补采不能变成整线宽带");
            assertTrue(prepared.passes()>=2);
            assertEquals(prepared.passes(),prepared.inspectedPlans(),"每轮单段只能预检一次，不能退回重叠的逐cell扫描");
            var inputs=RealizedCapSamplingTest.inputs(f,prepared.terrain(),prepared.coverage());
            var expected=new HashMap<Point3i,BlockSpec>();
            for(long cell:List.of(3L,4L))for(var part:prepared.realization().resolve(inputs.get(cell)).components())
                if(part.id().kind()==SiteKind.END_CAP)for(var voxel:part.voxels())expected.put(voxel.pos(),voxel.state());
            assertTrue(expected.size()>100,"同一真实保护缺口必须能生成非空收口");
            var emitted=new HashMap<ChunkKey,ChunkWritePlan>();
            var report=prepared.compiler(new ChunkPlanCompiler(),f.protection(),new CompileWindowMemory()).compileIntoReport(
                    new PlanWindow(List.of(f.plan())),f.recipe().recipeHash(),f.recipe().dimension(),null,
                    p->emitted.put(p.owner(),p),()->{});
            assertEquals(0,report.failed());assertEquals(report.owners(),report.emitted());
            var actual=new HashMap<Point3i,BlockSpec>();
            for(var plan:emitted.values())for(var voxel:plan.voxels())actual.put(voxel.pos(),voxel.state());
            // 逐体素核对横向新增所属区块的落块覆盖。
            for(var e:expected.entrySet())assertEquals(e.getValue(),actual.get(e.getKey()),"最终施工漏收口体素: "+e.getKey());
            assertTrue(actual.keySet().stream().anyMatch(p->p.x()==64&&p.z()==8));
            assertTrue(actual.keySet().stream().anyMatch(p->p.x()==448&&p.z()==8));
            for(var b:f.protection())assertFalse(actual.keySet().stream().anyMatch(p->inside(p,b)),"保护占地仍必须留空");
        }
    }

    @Test void unchangedDryWallDoesNotOpenTerrainOrReplaceItsIndex() throws Exception {
        var f=RealizedCapSamplingTest.fixture();var opens=new AtomicInteger();
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(f.recipe(),()->{
            opens.incrementAndGet();return new AnalyticTerrainOracle((x,z)->AnalyticTerrainOracle.dry(64),true);
        },new SegmentCacheStore(directory.resolve("dry"),f.recipe()),io);
                var prepared=StartupCapEvidence.prepare(List.of(f.plan()),f.index(),List.of(),
                        ImportedProductionPlanTest.planner(f.recipe()),scheduler,()->{}).get(30,TimeUnit.SECONDS)) {
            assertSame(f.index(),prepared.terrain());assertEquals(0,opens.get());
            assertEquals(0,prepared.supplementalColumns());assertEquals(1,prepared.passes());
        }
    }

    @Test void capDemandSkipsBothApproachesThatWouldCutThroughAnAuthoredGate() {
        var gate = ImportedProductionPlanTest.fixture(local.plaincraft.greatwall.component.ImportedWallTemplate.Asset.GATE, 0, 3);
        try (var window = ImportedProductionPlanTest.planner(gate.recipe()).openWindow()) {
            long center = gate.site().globalSQ8();
            assertTrue(window.capCandidates(gate.plan(), center, false).isEmpty());
            assertTrue(window.capCandidates(gate.plan(), center, true).isEmpty());
            assertFalse(window.capCandidates(gate.plan(), center + 220 * 256L, false).isEmpty());
        }
    }

    @Test void mergedDemandMatchesFullCandidatePlansIncludingEmptyOwnersAndPartialCache() throws Exception {
        var f = RealizedCapSamplingTest.fixture(8);
        var planner = ImportedProductionPlanTest.planner(f.recipe());
        var inputs = RealizedCapSamplingTest.inputs(f, f.index(), new CoveragePlanner(3, true));
        var gaps = GroundExitResolver.merge(inputs.values().stream().flatMap(i -> planner.inspectBreaks(i).stream()).toList());
        var attachments = ImportedSamplingFootprint.realizedCaps(f.plan(), gaps);
        var targets = SupplementalColumns.missing(attachments.stream().map(ImportedSamplingFootprint.Attachment::bounds).toList(), f.index());
        var full = f.index().withSupplemental(targets.stream().map(t -> t.resolve(AnalyticTerrainOracle.dry(64))).toList());
        var window = new PlanWindow(List.of(f.plan()));
        var baseline = new LinkedHashMap<ChunkKey, String>();
        try (var all = new StartupCapEvidence.Prepared(full, new CoveragePlanner(3, true, Map.of(0L, attachments)),
                planner.openWindow(), 1, 1, targets.size())) {
            var report = all.compiler(new ChunkPlanCompiler(), f.protection(), new CompileWindowMemory())
                    .compileIntoReport(window, f.recipe().recipeHash(), f.recipe().dimension(), null,
                            plan -> baseline.put(plan.owner(), plan.hash()), () -> {});
            assertEquals(0, report.failed());
        }
        var file = directory.resolve("partial.bin");
        FineSampleCache.load(file, "partial").store(targets.stream().filter(t -> t.x() % 2 == 0)
                .map(t -> new FineSampleCache.Entry(t.x(), t.z(), AnalyticTerrainOracle.dry(64))).toList());
        var reads = ConcurrentHashMap.<Long>newKeySet();
        var progress = new ConcurrentLinkedQueue<StartupCapEvidence.Progress>();
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(f.recipe(),
                () -> new AnalyticTerrainOracle((x,z) -> {
                    assertNotEquals(0, x % 2, "缓存命中不可重新取证");
                    assertTrue(reads.add(FineSampleCache.pack(x,z)), "同一坐标重复探测");
                    return AnalyticTerrainOracle.dry(64);
                }, false), new SegmentCacheStore(directory.resolve("partial"), f.recipe()), io)) {
            scheduler.setFineSampleCache(FineSampleCache.load(file, "partial"));
            try (var prepared = StartupCapEvidence.prepare(List.of(f.plan()), f.index(), f.protection(), planner,
                    scheduler, () -> {}, progress::add, io, null).get(30, TimeUnit.SECONDS)) {
                var receipt = progress.stream().filter(p -> p.round() > 0 && p.completed() == p.requested()).findFirst().orElseThrow();
                assertTrue(receipt.reused() > 0 && receipt.reused() < receipt.requested());
                assertEquals(receipt.requested(), reads.size() + receipt.reused());
                assertEquals(receipt.requested(), prepared.supplementalColumns());
                assertTrue(prepared.supplementalColumns() < targets.size() / 2, "能在首个位置收口时须跳过多余退让列");
                var actual = new LinkedHashMap<ChunkKey, String>();
                var empty = new AtomicInteger();
                var caller = Thread.currentThread();
                var report = prepared.compiler(new ChunkPlanCompiler(), f.protection(), new CompileWindowMemory())
                        .compileStartup(window, f.recipe().recipeHash(), f.recipe().dimension(), null, proof -> {
                            assertSame(caller, Thread.currentThread());
                            assertTrue(proof.buffered());
                            if (proof.plan().voxels().isEmpty()) empty.incrementAndGet();
                            actual.put(proof.plan().owner(), proof.plan().hash());
                        }, () -> {});
                assertEquals(0, report.failed());
                assertTrue(empty.get() > 0);
                assertEquals(List.copyOf(baseline.entrySet()), List.copyOf(actual.entrySet()), "计划字节摘要及归属顺序必须一致");
                System.out.printf("CAP_DEMAND full=%d selected=%d reused=%d reads=%d owners=%d empty=%d%n",
                        targets.size(), prepared.supplementalColumns(), receipt.reused(), reads.size(), actual.size(), empty.get());
            }
        }
    }

    @Test void rejectedCurrentCandidateRetreatsAndOnlyNewColumnsAreRequested() throws Exception {
        var f = RealizedCapSamplingTest.fixture(8);
        var reads = ConcurrentHashMap.<Long>newKeySet();
        var progress = new ConcurrentLinkedQueue<StartupCapEvidence.Progress>();
        try (var io = Executors.newSingleThreadExecutor(); var scheduler = new PlannerScheduler(f.recipe(),
                () -> new AnalyticTerrainOracle((x,z) -> {
                    assertTrue(reads.add(FineSampleCache.pack(x,z)), "退让重叠列须复用");
                    return x >= 210 && x <= 274 ? AnalyticTerrainOracle.water(65, 58) : AnalyticTerrainOracle.dry(64);
                }, false), new SegmentCacheStore(directory.resolve("retreat"), f.recipe()), io);
             var prepared = StartupCapEvidence.prepare(List.of(f.plan()), f.index(), f.protection(),
                     ImportedProductionPlanTest.planner(f.recipe()), scheduler, () -> {}, progress::add, io, null)
                     .get(30, TimeUnit.SECONDS)) {
            var rounds = progress.stream().filter(p -> p.round() > 0 && p.completed() == p.requested()).toList();
            assertTrue(rounds.size() > 1, "首个候选的四个朝向均应因入口临水退让");
            assertEquals(reads.size(), rounds.stream().mapToInt(StartupCapEvidence.Progress::requested).sum());
            assertTrue(rounds.get(1).requested() < rounds.getFirst().requested());
            var inputs = RealizedCapSamplingTest.inputs(f, prepared.terrain(), prepared.coverage());
            assertTrue(prepared.realization().resolve(inputs.get(3L)).components().stream()
                    .anyMatch(c -> c.id().kind() == SiteKind.END_CAP && !c.voxels().isEmpty()), "后退后仍能生成实物收口");
        }
    }

    @Test void stablePreflightPersistsRealSupplementalColumnsAndColdReopenDoesNotProbeAgain() throws Exception {
        var f=RealizedCapSamplingTest.fixture(8);var file=directory.resolve("fine-columns.bin");
        FineSampleCache.load(file,"world").store(List.of(new FineSampleCache.Entry(-999,0,AnalyticTerrainOracle.dry(59))));
        var reads=new AtomicInteger();var cache=FineSampleCache.load(file,"world");
        FineHeightIndex expected;int count;
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(f.recipe(),
                ()->new AnalyticTerrainOracle((x,z)->{reads.incrementAndGet();return AnalyticTerrainOracle.dry(64);},true),
                new SegmentCacheStore(directory.resolve("first"),f.recipe()),io)) {
            scheduler.setFineSampleCache(cache);
            try(var prepared=StartupCapEvidence.prepare(List.of(f.plan()),f.index(),f.protection(),
                    ImportedProductionPlanTest.planner(f.recipe()),scheduler,()->{}).get(60,TimeUnit.SECONDS)) {
                expected=prepared.terrain();count=prepared.supplementalColumns();
                assertTrue(count>100,"必须沿正式收口路径实际补列");assertEquals(count,reads.get());
                var disk=FineSampleCache.load(file,"world");
                assertEquals(count+1,disk.size(),"prepare完成前必须已保存全部新列及旧磁盘列");
                assertEquals(64,disk.get(242,-7).groundTopY());assertEquals(59,disk.get(-999,0).groundTopY());
            }
        }
        reads.set(0);cache=FineSampleCache.load(file,"world");
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(f.recipe(),
                ()->new AnalyticTerrainOracle((x,z)->{reads.incrementAndGet();return AnalyticTerrainOracle.dry(99);},true),
                new SegmentCacheStore(directory.resolve("reopen"),f.recipe()),io)) {
            scheduler.setFineSampleCache(cache);
            try(var prepared=StartupCapEvidence.prepare(List.of(f.plan()),f.index(),f.protection(),
                    ImportedProductionPlanTest.planner(f.recipe()),scheduler,()->{}).get(60,TimeUnit.SECONDS)) {
                assertEquals(count,prepared.supplementalColumns(),"重开仍要把缓存列加入本次索引，不能空跳流程");
                assertEquals(expected.orderedColumns(),prepared.terrain().orderedColumns());
                assertEquals(0,reads.get(),"磁盘命中不得再次调用oracle.begin");
                assertEquals(count,cache.hits());
            }
        }
    }

    @Test void preparedCompilerRetainsAdditionalOwnersIncludingValidEmptyPlans() {
        var f=RealizedCapSamplingTest.fixture();
        // 直线收口仍位于原有 ±16 格范围内，另加入越界候选验证覆盖取证。
        var box=new Bounds(240,0,48,260,128,64);
        var finalCoverage=new local.plaincraft.greatwall.generation.CoveragePlanner(3,true,Map.of(0L,List.of(
                new ImportedSamplingFootprint.Attachment(256L*256,256L*256,box))));
        var owner=new ChunkKey(f.recipe().dimension(),15,3);
        var before=PlanningOwnerIndex.prepare(new PlanWindow(List.of(f.plan())),f.recipe().recipeHash(),f.recipe().dimension(),
                new local.plaincraft.greatwall.generation.CoveragePlanner(3,true));
        assertTrue(before.stream().noneMatch(w->w.owner().equals(owner)),"负对照必须确实不在原区块集合");
        try(var prepared=new StartupCapEvidence.Prepared(f.index(),finalCoverage,
                ImportedProductionPlanTest.planner(f.recipe()).openWindow(),1,0,0)) {
            var emitted=new HashMap<ChunkKey,ChunkWritePlan>();
            var report=prepared.compiler(new ChunkPlanCompiler(),List.of(),new CompileWindowMemory()).compileIntoReport(
                    new PlanWindow(List.of(f.plan())),f.recipe().recipeHash(),f.recipe().dimension(),null,
                    p->emitted.put(p.owner(),p),()->{});
            assertEquals(0,report.failed());assertNotNull(emitted.get(owner),"最终覆盖新增的owner不能被旧compiler裁掉");
            assertTrue(emitted.get(owner).voxels().isEmpty(),"仅取证且无实物的区块仍应明确发布有效空计划");
            assertTrue(report.owners()>before.size());
        }
    }

    @Test void newCaptureOwnersAreRecheckedEvenWhenTheirColumnsAlreadyExist() throws Exception {
        var f=RealizedCapSamplingTest.fixture();var planner=ImportedProductionPlanTest.planner(f.recipe());
        var inputs=RealizedCapSamplingTest.inputs(f,f.index(),new local.plaincraft.greatwall.generation.CoveragePlanner(3,true));
        var gaps=GroundExitResolver.merge(inputs.values().stream().flatMap(i->planner.inspectBreaks(i).stream()).toList());
        assertFalse(gaps.isEmpty(),"必须先从真实保护探针发现断点，不能猜断点位置");
        var targets=SupplementalColumns.missing(ImportedSamplingFootprint.realizedCaps(f.plan(),gaps).stream()
                .map(ImportedSamplingFootprint.Attachment::bounds).toList(),f.index());
        var complete=f.index().withSupplemental(targets.stream().map(t->new WallFinePlanner.FineColumn(t.x(),t.z(),0,
                AnalyticTerrainOracle.dry(64))).toList());
        try(var io=Executors.newSingleThreadExecutor();var scheduler=new PlannerScheduler(f.recipe(),()->{
            throw new AssertionError("全部候选已采，不应再次初始化原生探测");
        },new SegmentCacheStore(directory.resolve("existing"),f.recipe()),io);
                var prepared=StartupCapEvidence.prepare(List.of(f.plan()),complete,f.protection(),
                        ImportedProductionPlanTest.planner(f.recipe()),scheduler,()->{}).get(30,TimeUnit.SECONDS)) {
            assertEquals(0,prepared.supplementalColumns());
            assertTrue(prepared.passes()>=2,"无需补列仍须用新captureOwners复核，不能只看missing为空");
        }
    }

    private static boolean inside(Point3i p,Bounds b){
        return p.x()>=b.minX()&&p.x()<b.maxXExclusive()&&p.y()>=b.minY()&&p.y()<b.maxYExclusive()
                &&p.z()>=b.minZ()&&p.z()<b.maxZExclusive();
    }
}
