package local.plaincraft.greatwall.lifecycle;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.PreparedPlan;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import local.plaincraft.greatwall.planning.PlanningChunkCompiler.CompileReport;
import local.plaincraft.greatwall.planning.PrefixSummaryIndex;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 执行生产发布编排，核对发布计数、失败汇总和下游门状态。 */
class StartupWindowPublisherTest {
    private static final String H=PlanningFixtures.HASH;
    @BeforeEach void start(){PrewarmProgress.clear();PrewarmProgress.begin(1,2);}
    @AfterEach void clear(){PrewarmProgress.clear();}

    @Test void publicationFinishesAfterAllFootprintsAndNeverOpensPaintGateEarly() {
        var access=new Access();var release=new int[1];
        var publisher=new StartupWindowPublisher(PlanningFixtures.recipe(0),()->{
            assertFalse(PrewarmProgress.isPublished());release[0]++;access.events.add("release");
        },(window,progress,sink)->{
            for(int x=0;x<3;x++){assertFalse(PrewarmProgress.isPublished());sink.accept(plan(x));progress.accept(x+1,3);}
            return new CompileReport(3, 3, 0);
        },access);
        publisher.publish(List.of(segment()));
        assertEquals(List.of("active","install:0","footprint:0","active","install:1","footprint:1",
                "active","install:2","footprint:2","active","enqueue","release"),access.events);
        assertEquals(3,access.queued.size());assertEquals(1,release[0]);
        assertTrue(PrewarmProgress.isPublished());
        assertFalse(PrewarmProgress.awaitWorldgenReadyStrict(0,TimeUnit.MILLISECONDS),"只有落块阶段能结束严格门");
    }

    @Test void emptyWindowReleasesWithoutCallingCompilerOrClaimingPublication() {
        var released=new int[1];
        new StartupWindowPublisher(PlanningFixtures.recipe(0),()->released[0]++,
                (window,progress,sink)->fail("无计划不得编译"),new Access()).publish(List.of());
        assertEquals(1,released[0]);assertFalse(PrewarmProgress.isPublished());
    }

    @Test void zeroSuccessfulOwnersCannotBeDeclaredPublished() {
        var access=new Access();access.rejectAll=true;var release=new int[1];
        new StartupWindowPublisher(PlanningFixtures.recipe(0),()->release[0]++,(w,p,s)->{
            s.accept(plan(0));s.accept(plan(1));return new CompileReport(2, 2, 0);
        },access).publish(List.of(segment()));
        assertFalse(PrewarmProgress.isPublished());assertEquals(1,release[0]);assertTrue(access.queued.isEmpty());
    }

    @Test void compiledResultsWaitingForTheirTurnAndFailedInstallsAreNotPublished() {
        PrewarmProgress.setStage(PrewarmProgress.Stage.COMPILE);
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
        var access = new Access();
        access.rejected = 1;
        new StartupWindowPublisher(PlanningFixtures.recipe(0), () -> {}, (window, progress, sink) -> {
            progress.accept(0, 3);
            progress.compiled(3, 3);
            assertEquals(3, PrewarmProgress.snapshot().compiled());
            assertEquals(0, PrewarmProgress.snapshot().subDone());
            sink.accept(plan(0));
            assertEquals(0, PrewarmProgress.snapshot().subDone());
            sink.accept(plan(1));
            assertEquals(1, PrewarmProgress.snapshot().subDone());
            sink.accept(plan(2));
            progress.accept(3, 3);
            return new CompileReport(3, 3, 0);
        }, access).publish(List.of(segment()));
        assertEquals(2, PrewarmProgress.snapshot().subDone());
        assertEquals(3, PrewarmProgress.snapshot().subTotal());
        assertTrue(PrewarmProgress.isFailed());
        assertFalse(PrewarmProgress.isPublished());
    }

    @Test void evenOneUnprotectedOwnerBlocksRoadsAndKeepsAcceptedJobs() {
        for(int failures:new int[]{1,8,9}) {
            PrewarmProgress.clear();PrewarmProgress.begin(1,2);
            var access=new Access();access.rejected=failures;var releases=new int[1];
            new StartupWindowPublisher(PlanningFixtures.recipe(0),()->releases[0]++,(w,p,s)->{
                for(int x=0;x<=failures;x++)s.accept(plan(x));return new CompileReport(failures+1, failures+1, 0);
            },access).publish(List.of(segment()));
            assertFalse(PrewarmProgress.isPublished(),"少一个区块也不能让道路拿到不完整的长城占地");
            assertEquals(1,access.queued.size(),"已接纳计划仍须进入补建，不因其他区块失败而丢弃");
            assertEquals(1,releases[0]);
        }
    }

    @Test void failedCompilationCannotLookReadyWhenAllTwelveOutputsInstall() {
        var access = new Access();
        // 安装成功只覆盖收到的计划，编译阶段的失败应单独统计。
        new StartupWindowPublisher(PlanningFixtures.recipe(0), () -> {}, (w, p, sink) -> {
            for (int x = 0; x < 12; x++) sink.accept(plan(x));
            return new CompileReport(291, 12, 279);
        }, access).publish(List.of(segment()));
        assertEquals(12, access.queued.size(), "保留确实接纳的补建任务");
        assertFalse(PrewarmProgress.isPublished(), "发布层成功不能掩盖上游编译失败");
    }

    @Test void lateBatchAfterClosureDoesNotInstallOrPublish() {
        var access=new Access();
        var publisher=new StartupWindowPublisher(PlanningFixtures.recipe(0),()->{},(w,p,s)->{
            s.accept(plan(0));access.closed=true;s.accept(plan(1));return new CompileReport(2, 2, 0);
        },access);
        assertThrows(CancellationException.class,()->publisher.publish(List.of(segment())));
        assertEquals(List.of("active","install:0","footprint:0","active"),access.events);
        assertFalse(PrewarmProgress.isPublished());assertTrue(access.queued.isEmpty());
    }

    @Test void remotePublishFailureKeepsAcceptedWorkAndAllowsRetryWithoutChangingStartupReadiness() {
        var access = new Access();
        access.rejected = 1;
        assertThrows(IllegalStateException.class, () -> RemoteWindowPublisher.publish(PlanningFixtures.recipe(0),
                List.of(segment()), (window, progress, sink) -> {
                    sink.accept(plan(0)); sink.accept(plan(1)); return new CompileReport(2, 2, 0);
                }, access));
        assertEquals(1, access.queued.size());
        assertFalse(PrewarmProgress.isPublished());
        access.rejected = 0;
        RemoteWindowPublisher.publish(PlanningFixtures.recipe(0), List.of(segment()), (window, progress, sink) -> {
            sink.accept(plan(0)); sink.accept(plan(1)); return new CompileReport(2, 2, 0);
        }, access);
        assertEquals(2, access.queued.size());
        assertFalse(PrewarmProgress.isPublished(), "远段发布不代替开局就绪协议");
    }

    @Test void remoteCompileFailureIsReturnedToItsOwnRetryLoop() {
        var access = new Access();
        assertThrows(IllegalStateException.class, () -> RemoteWindowPublisher.publish(PlanningFixtures.recipe(0),
                List.of(segment()), (window, progress, sink) -> new CompileReport(2, 0, 2), access));
        assertTrue(access.queued.isEmpty());
        assertFalse(PrewarmProgress.isPublished());
    }

    @Test void previousWorldsEmptyPublicationCannotFinishTheNewWorld() {
        var old = new StartupWindowPublisher(PlanningFixtures.recipe(0), () -> {},
                (w, p, sink) -> fail("空窗不能编译"), new Access());
        PrewarmProgress.clear();
        PrewarmProgress.beginRootSearch(3);
        old.publish(List.of());
        assertTrue(PrewarmProgress.isActive());
        assertFalse(PrewarmProgress.isFinished());
        assertFalse(PrewarmProgress.isPublished());
    }

    private static SegmentPlan segment() {
        var recipe=PlanningFixtures.recipe(0);var g=PlanningFixtures.geometry(recipe,0,Optional.empty());
        return new SegmentPlan(g,PrefixSummaryIndex.origin(),new StationTable(List.of(
                new Station(0,g.points().getFirst(),84,0),new Station(g.localSQ8().getLast(),g.points().getLast(),84,0)),
                List.of(),H),List.of(),H);
    }
    private static PreparedPlan plan(int x) {
        return PreparedPlan.streaming(new ChunkWritePlan(new ChunkKey("minecraft:overworld",x,0),H,H,List.of(),List.of(),List.of(),
                List.of(),List.of(),List.of(),H));
    }
    private static final class Access implements StartupWindowPublisher.Access {
        final List<String> events=new ArrayList<>();
        Map<ChunkKey,String> queued=Map.of();boolean closed,rejectAll;int rejected;
        public void active(){events.add("active");if(closed)throw new CancellationException("测试会话关闭");}
        public void install(PreparedPlan proof){var plan = proof.plan();events.add("install:"+plan.owner().x());
            if(rejectAll||plan.owner().x()<rejected)throw new IllegalStateException("测试发布拒绝");}
        public void footprint(ChunkWritePlan plan,CorridorIndex corridor){
            assertFalse(corridor.boxes().isEmpty());events.add("footprint:"+plan.owner().x());}
        public void enqueue(Map<ChunkKey,String> hashes){events.add("enqueue");queued=Map.copyOf(hashes);}
        public long leases(){return 0;}public long misses(){return 0;}public long suppressed(){return 0;}
    }
}
