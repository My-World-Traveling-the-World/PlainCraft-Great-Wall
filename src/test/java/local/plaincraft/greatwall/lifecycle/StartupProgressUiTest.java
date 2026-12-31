package local.plaincraft.greatwall.lifecycle;

import java.nio.file.Files;
import java.nio.file.Path;
import local.plaincraft.greatwall.planning.StartupCapEvidence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage.*;

/** 验证并行阶段发布、进度数据与界面边界。 */
class StartupProgressUiTest {
    @Test void zeroWorkWithoutConfirmationCannotReportComplete() {
        PrewarmProgress.clear(); PrewarmProgress.begin(0, 2);
        PrewarmProgress.setStage(DONE);
        assertEquals(0, PrewarmProgress.snapshot().overallPercent());
        assertFalse(PrewarmUiModel.complete(DONE, PrewarmProgress.snapshot()));
    }

    @Test void displayedWorkKeepsRouteColumnsFineColumnsAndSegmentUnitsDistinct() {
        PrewarmProgress.clear();
        PrewarmProgress.beginRootSearch(16);
        PrewarmProgress.setRootDisplay(2, 45, 800, 324, 212);
        var root = WallLoadingPanel.from(PrewarmProgress.snapshot());
        assertEquals(WallLoadingPanel.text("screened", "324"), root.primary());
        PrewarmProgress.startStructureScan(new local.plaincraft.greatwall.model.WallTypes.Point3i(12, 92, -5), 4);
        var scan = WallLoadingPanel.from(PrewarmProgress.snapshot());
        assertEquals(WallLoadingPanel.text("point", 12, 92, -5), scan.first().value());
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.beginParallelPlanning();
        PrewarmProgress.recordTerrainWork(236, 23138, 2547, 23);
        var routing = WallLoadingPanel.from(PrewarmProgress.snapshot());
        assertEquals(WallLoadingPanel.text("inspected", "23,138"), routing.secondary());
        assertEquals(WallLoadingPanel.text("reuseDetail", "2,547", "236"), routing.second().value());
        PrewarmProgress.setCompleted(2);
        PrewarmProgress.fineSliceScheduled();
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 93605, 93605);
        var parallel = WallLoadingPanel.from(PrewarmProgress.snapshot());
        assertEquals(WallLoadingPanel.text("sampled", "93,605"), parallel.secondary());
        PrewarmProgress.setCompleted(4);
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 251273, 257557);
        assertEquals(WallLoadingPanel.text("remainingColumns", "6,284"), WallLoadingPanel.from(PrewarmProgress.snapshot()).secondary());
        PrewarmProgress.clear();
        assertEquals(PrewarmProgress.PlanningDetails.EMPTY, PrewarmProgress.snapshot().details());
    }

    @Test void publishingUsesOwnCompletedCounterAndFailureKeepsTheFailedStep() {
        PrewarmProgress.clear();
        PrewarmProgress.begin(4, 16);
        PrewarmProgress.setStage(COMPILE);
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
        PrewarmProgress.setSubProgress(COMPILE, 11, 40);
        PrewarmProgress.recordCompiled(33, 40);
        assertEquals(WallLoadingPanel.text("remainingPlans", "7"), WallLoadingPanel.from(PrewarmProgress.snapshot()).secondary());
        PrewarmProgress.recordCompiled(40, 40);
        assertEquals(WallLoadingPanel.text("remainingPlans", "29"), WallLoadingPanel.from(PrewarmProgress.snapshot()).secondary());
        PrewarmProgress.finish(false);
        assertEquals(WallLoadingPanel.text("failed", WallLoadingPanel.text("publish")), WallLoadingPanel.from(PrewarmProgress.snapshot()).heading());
    }

    @AfterEach void clear() { PrewarmProgress.clear(); }

    @Test void terrainWorkRemainsSeparateFromPlannedSegmentsAndCannotFinishTheStartupGate() {
        PrewarmProgress.clear(); PrewarmProgress.begin(4, 16);
        PrewarmProgress.beginParallelPlanning();
        PrewarmProgress.recordTerrainWork(23826, 14837);
        var probing = PrewarmProgress.snapshot();
        assertEquals(0, probing.completed());
        assertEquals(23826, probing.subFor(PREWARM)[0]);
        assertEquals(14837, probing.subFor(PREWARM)[1], "选线单列不能混成完整单元或分段完成数");
        assertEquals(0, probing.subFor(FINE_SAMPLE)[0]);
        assertFalse(PrewarmUiModel.complete(PREWARM, probing));
        PrewarmProgress.setCompleted(4);
        long planningElapsed = PrewarmProgress.snapshot().workElapsedMillis(PREWARM);
        PrewarmProgress.recordTerrainCells(47504);
        assertEquals(planningElapsed, PrewarmProgress.snapshot().workElapsedMillis(PREWARM));
        PrewarmProgress.finish(false);
        PrewarmProgress.recordTerrainCells(99999);
        assertEquals(47504, PrewarmProgress.snapshot().subFor(PREWARM)[0]);
        assertTrue(PrewarmProgress.snapshot().failed());
    }

    @Test void parallelPlanningPublishesOneStableSamplingStageWithIndependentCounts() {
        PrewarmProgress.clear(); PrewarmProgress.begin(4, 2);
        PrewarmProgress.setStage(STRUCTURE_SCAN);
        PrewarmProgress.beginParallelPlanning();
        var waiting = PrewarmProgress.snapshot();
        assertEquals(PREWARM, waiting.stage());
        assertTrue(PrewarmUiModel.running(PREWARM, waiting));
        assertFalse(PrewarmUiModel.running(FINE_SAMPLE, waiting));
        assertFalse(PrewarmUiModel.complete(FINE_SAMPLE, waiting));
        assertTrue(PrewarmUiModel.stages().indexOf(PREWARM) < PrewarmUiModel.stages().indexOf(FINE_SAMPLE));
        PrewarmProgress.fineSliceScheduled();
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 1, 0);
        int priorCredit = PrewarmProgress.snapshot().overallPercent();
        var previousWork = PrewarmProgress.snapshot().workSignature();
        PrewarmProgress.fineSliceAccepted(48, 192);
        var acceptedWork = PrewarmProgress.snapshot().workSignature();
        assertNotEquals(previousWork, acceptedWork, "切片验收即使所有列去重，也是真实工作");
        PrewarmProgress.fineSliceAccepted(48, 200);
        assertEquals(acceptedWork, PrewarmProgress.snapshot().workSignature(), "只改估计分母不应让超时从头计时");
        assertTrue(PrewarmProgress.snapshot().overallPercent() > priorCredit, "其他段尚未给出列总数，已采切片也必须推动总条");
        assertArrayEquals(new int[]{1, 0}, PrewarmProgress.snapshot().subFor(FINE_SAMPLE));
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 7, 20);
        PrewarmProgress.setCompleted(1);
        var s = PrewarmProgress.snapshot();
        assertEquals(FINE_SAMPLE, s.stage());
        assertArrayEquals(new int[] {7, 20}, s.subFor(FINE_SAMPLE));
        assertEquals(1, s.completed());
        assertFalse(PrewarmUiModel.complete(PREWARM, s));
        assertTrue(PrewarmUiModel.running(PREWARM, s));
        assertFalse(PrewarmUiModel.stages().contains(BACKFILL));
        assertFalse(PrewarmUiModel.complete(BACKFILL, s));
        PrewarmProgress.setCompleted(4);
        assertTrue(PrewarmUiModel.complete(PREWARM, PrewarmProgress.snapshot()));
    }

    @Test void failureRetainsActualCompletionAndNeverChecksDoneOrBackfill() {
        PrewarmProgress.clear(); PrewarmProgress.begin(5, 2);
        PrewarmProgress.setStage(COMPILE); PrewarmProgress.setCompleted(2);
        PrewarmProgress.finish(false);
        var s = PrewarmProgress.snapshot();
        assertFalse(s.active()); assertTrue(s.failed());
        assertEquals(2, s.completed());
        assertFalse(PrewarmUiModel.complete(DONE, s));
        assertFalse(PrewarmUiModel.complete(BACKFILL, s));
    }

    @Test void cacheHitsDoNotOpenTheRoadGateOrLeakIntoTheNextSession() {
        PrewarmProgress.clear();
        PrewarmProgress.begin(5, 2);
        PrewarmProgress.setStage(COMPILE);
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
        PrewarmProgress.setSubProgress(COMPILE, 0, 120);
        PrewarmProgress.recordRestored(120);
        var snapshot = PrewarmProgress.snapshot();
        assertEquals(120, snapshot.details().restoredPlans());
        assertEquals(0, snapshot.subDone());
        assertFalse(PrewarmProgress.isPublished());
        PrewarmProgress.clear();
        assertEquals(0, PrewarmProgress.snapshot().details().restoredPlans());
    }

    @Test void capFailureMarksCompileEvenAfterEverySegmentIsPlanned() {
        PrewarmProgress.clear(); PrewarmProgress.begin(5, 2);
        PrewarmProgress.setStage(COMPILE); PrewarmProgress.setCompleted(5);
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.CAP_EVIDENCE);
        PrewarmProgress.setSubProgress(COMPILE, 3, 5);
        PrewarmProgress.finish(false);
        // 复现门楼预检失败，保留已规划的分段以及真正失败的子步骤。
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
        var s = PrewarmProgress.snapshot();
        assertFalse(s.active()); assertTrue(s.failed());
        assertEquals(5, s.completed());
        assertEquals(66, s.overallPercent());
        assertEquals(PrewarmProgress.CompileStep.CAP_EVIDENCE, s.compileStep());
        assertTrue(PrewarmUiModel.failed(COMPILE, s));
        assertFalse(PrewarmUiModel.failed(PREWARM, s));
        assertTrue(PrewarmUiModel.complete(PREWARM, s));
        assertFalse(PrewarmUiModel.complete(DONE, s));
    }

    @Test void macroColumnsDoNotCountAsCandidatesAndPublicationDoesNotMeanDone() {
        PrewarmProgress.clear();
        PrewarmProgress.begin(5, 2);
        // 网格、候选与分段的单位各异，各自过半都应当推动同一条总进度。
        PrewarmProgress.setRootDisplay(PrewarmProgress.ROOT_MACRO_SURVEY, 105, 210);
        var macro = PrewarmProgress.snapshot();
        assertEquals("macro", PrewarmUiModel.rootStep(macro.rootPhase()));
        assertEquals(105, macro.rootCandidate());
        assertEquals(50, macro.stagePercent());
        assertEquals(1, macro.overallPercent());
        PrewarmProgress.setRootDisplay(0, 27, 324);
        var candidates = PrewarmProgress.snapshot();
        assertEquals("candidates", PrewarmUiModel.rootStep(candidates.rootPhase()));
        assertEquals(8, candidates.stagePercent());
        assertTrue(candidates.overallPercent() > macro.overallPercent());
        PrewarmProgress.setRootDisplay(4, 0, 0);
        PrewarmProgress.setStructureProgress(16, 64);
        int screening = PrewarmProgress.snapshot().overallPercent();
        PrewarmProgress.setStructureProgress(48, 64);
        assertTrue(PrewarmProgress.snapshot().overallPercent() > screening);
        PrewarmProgress.setStage(STRUCTURE_SCAN);
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 50, 100);
        PrewarmProgress.beginParallelPlanning();
        var overlap = PrewarmProgress.snapshot();
        assertEquals(50, overlap.subDone());
        int fineOnly = overlap.overallPercent();
        PrewarmProgress.setCompleted(3);
        PrewarmProgress.setCompleted(2);
        assertEquals(3, PrewarmProgress.snapshot().completed(), "迟到的较小计数不能让下栏和总条倒走");
        int segmentCredit = PrewarmProgress.snapshot().overallPercent();
        assertTrue(segmentCredit > fineOnly);
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 90, 100);
        assertTrue(PrewarmProgress.snapshot().overallPercent() > segmentCredit);
        PrewarmProgress.setStage(COMPILE);
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
        PrewarmProgress.setSubProgress(COMPILE, 236, 236);
        PrewarmProgress.recordCompiled(236, 236);
        assertEquals(98, PrewarmProgress.snapshot().overallPercent());
        PrewarmProgress.setStage(DONE);
        PrewarmProgress.setSubProgress(DONE, 150, 200);
        assertEquals(99, PrewarmProgress.snapshot().overallPercent());
        assertFalse(PrewarmUiModel.complete(DONE, PrewarmProgress.snapshot()));
        PrewarmProgress.finish(true);
        assertTrue(PrewarmUiModel.complete(DONE, PrewarmProgress.snapshot()));
        assertEquals(100, PrewarmProgress.snapshot().overallPercent());
        PrewarmProgress.clear();
        assertEquals(0, PrewarmProgress.snapshot().overallPercent());
        // 新会话不应被迟到的旧快照抬高。
        assertEquals(fineOnly, overlap.overallPercent());
        PrewarmProgress.beginRootSearch(2);
        assertEquals(0, PrewarmProgress.snapshot().overallPercent());
    }

    @Test void lateReceiptsCannotMixSupplementRoundsCompilationOrPublication() {
        PrewarmProgress.clear();
        PrewarmProgress.begin(4, 8);
        PrewarmProgress.beginParallelPlanning();
        assertEquals(8, PrewarmProgress.snapshot().overallPercent());
        PrewarmProgress.setCompleted(4);
        PrewarmProgress.fineSliceScheduled();
        PrewarmProgress.setSubProgress(FINE_SAMPLE, 257557, 257557);
        assertEquals(64, PrewarmProgress.snapshot().overallPercent());
        PrewarmProgress.setStage(COMPILE);
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.CAP_EVIDENCE);
        var first = new StartupCapEvidence.Progress(1, 0, 0, 1, 5, 5, 0);
        PrewarmProgress.recordCap(first);
        var previous = PrewarmProgress.snapshot();
        var second = new StartupCapEvidence.Progress(2, 0, 0, 2, 5, 177562, 5);
        PrewarmProgress.recordCap(second);
        PrewarmProgress.recordCap(first);
        PrewarmProgress.recordCap(new StartupCapEvidence.Progress(2, 0, 0, 2, 0, 177562, 0));
        var sample = PrewarmProgress.snapshot();
        assertEquals(second, sample.cap());
        assertEquals(10, sample.details().supplementColumns());
        assertEquals(2, sample.details().rounds());
        assertEquals(WallLoadingPanel.text("refill"), WallLoadingPanel.from(sample).heading());
        assertNotEquals(previous.workSignature(), sample.workSignature());
        assertTrue(sample.overallPercent() >= previous.overallPercent());
        assertEquals(-1, sample.etaMillis());
        PrewarmProgress.setCompileStep(PrewarmProgress.CompileStep.PUBLISH_CHUNKS);
        PrewarmProgress.setSubProgress(COMPILE, 1630, 2729);
        PrewarmProgress.recordCompiled(1680, 2729);
        PrewarmProgress.recordCompiled(1610, 2729);
        PrewarmProgress.recordCap(second);
        var publishing = PrewarmProgress.snapshot();
        assertEquals(1680, publishing.compiled());
        assertEquals(1630, publishing.subDone());
        assertEquals(2729, publishing.subTotal());
        PrewarmProgress.finish(false);
        PrewarmProgress.recordCompiled(2729, 2729);
        assertEquals(1680, PrewarmProgress.snapshot().compiled());
        assertTrue(PrewarmProgress.snapshot().overallPercent() < 100);
        PrewarmProgress.clear();
        assertEquals(StartupCapEvidence.Progress.EMPTY, PrewarmProgress.snapshot().cap());
        assertEquals(0, PrewarmProgress.snapshot().compiled());
    }

    @Test void rateClockBelongsToItsStageAndResetClearsPreviousWorld() throws Exception {
        PrewarmProgress.clear(); PrewarmProgress.begin(5, 2);
        PrewarmProgress.setStage(FINE_SAMPLE);
        // 直接设置已知阶段账本，验证计时展示。
        var field = PrewarmProgress.class.getDeclaredField("STAGE_NANOS"); field.setAccessible(true);
        var nanos = (java.util.concurrent.atomic.AtomicLongArray) field.get(null);
        for (int i = 0; i < nanos.length(); i++) nanos.set(i, 0L);
        nanos.set(STRUCTURE_SCAN.ordinal(), 50_000_000_000L);
        var since = PrewarmProgress.class.getDeclaredField("stageSinceNanos"); since.setAccessible(true);
        since.setLong(null, System.nanoTime() - 100_000_000L);
        var s = PrewarmProgress.snapshot();
        assertEquals(50_000L, s.stageElapsedMillis(STRUCTURE_SCAN));
        assertTrue(s.stageElapsedMillis(FINE_SAMPLE) >= 100);
        for (var stage : PrewarmProgress.Stage.values()) {
            if (stage != STRUCTURE_SCAN && stage != FINE_SAMPLE) assertEquals(0L, s.stageElapsedMillis(stage));
        }
        PrewarmProgress.clear();
        var cleared = PrewarmProgress.snapshot();
        for (var stage : PrewarmProgress.Stage.values()) assertEquals(0L, cleared.stageElapsedMillis(stage));
        assertEquals(0L, since.getLong(null));
    }

    @Test void healthyLongStartupOutlivesItsStallWindow() {
        // 直接推进单调时钟，同一工作签名持续完整期限才算停滞。
        long minute = java.util.concurrent.TimeUnit.MINUTES.toNanos(1);
        var clock = new StartupStallClock(0, 30 * minute);
        assertFalse(clock.stalled(0, () -> "选址"));
        assertFalse(clock.stalled(29 * minute, () -> "结构扫描"));
        assertFalse(clock.stalled(58 * minute, () -> "精采"));
        assertFalse(clock.stalled(87 * minute, () -> "精采"));
        assertTrue(clock.stalled(88 * minute, () -> "精采"));
    }

    @Test void cardFitsEveryLogicalScreenWithoutDroppingRows() {
        // 遍历小窗口至 4K 逻辑尺寸，先确认内容存在，再核对四条屏幕边界。
        for (int width : new int[] {160, 240, 320, 426, 854, 1920}) {
            for (int height : new int[] {90, 180, 240, 360, 480, 1080}) {
                for (int rows : new int[] {1, 7, 8, 10, 11}) {
                    var layout = LoadingCardLayout.fit(width, height, 280, rows);
                    assertTrue(layout.width() > 0 && layout.height() > 0);
                    assertTrue(layout.scale() > 0 && layout.scale() <= 1);
                    assertTrue(layout.x() >= 0 && layout.y() >= 0);
                    assertTrue(layout.x() + layout.width() * layout.scale() <= width + 0.001);
                    assertTrue(layout.y() + layout.height() * layout.scale() <= height + 0.001);
                    assertEquals(82 + rows * 12 + layout.bandHeight(), layout.height());
                }
            }
        }
        assertEquals(1F, LoadingCardLayout.fit(854, 480, 280, 8).scale());
        assertEquals(120, LoadingCardLayout.fit(854, 480, 280, 8).bandHeight());
    }

    @Test void realSessionAndRendererUseStableStageAndStageOwnedClock() throws Exception {
        var production = Files.readString(Path.of("src/main/java/local/plaincraft/greatwall/lifecycle/ProductionSession.java"));
        int gate = production.indexOf("if (installed) {");
        int begin = production.indexOf("PrewarmProgress.beginParallelPlanning();", gate);
        int bulk = production.indexOf("startBulkPrewarm(planner, \"sample-cache-installed\");", gate);
        assertTrue(gate >= 0 && begin > gate && bulk > begin);
        assertFalse(production.substring(gate, bulk).contains("Stage.PREWARM"));
        var renderer = Files.readString(Path.of("src/client/java/local/plaincraft/greatwall/client/GreatWallLoadingProgressRenderer.java"));
        assertTrue(renderer.contains("PrewarmUiModel.stages()"));
        assertTrue(renderer.contains("WallLoadingPanel.summary(snapshot)"));
        assertTrue(renderer.contains("band.draw(litWidth"));
        var stepper = renderer.substring(renderer.indexOf("private static void drawStepper("),
                renderer.indexOf("private static void drawCheck("));
        assertTrue(stepper.contains("drawPulse("));
        assertFalse(stepper.contains("overallPercent()"), "阶段节点下方不能再画第二条总进度");
        assertTrue(renderer.contains("WallLoadingPanel.from(snapshot)"));
        assertTrue(renderer.contains("LoadingCardLayout.fit("));
        assertTrue(renderer.contains("graphics.pose().scale(layout.scale(), layout.scale(), 1F)"));
        assertTrue(renderer.contains("if (!snapshot.active() && !snapshot.failed()) return;"));
        assertFalse(renderer.contains("PrewarmProgress.subTotalFor("));
    }
}
