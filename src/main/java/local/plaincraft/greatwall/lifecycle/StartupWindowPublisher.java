package local.plaincraft.greatwall.lifecycle;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.PreparedPlan;
import local.plaincraft.greatwall.planning.PlanningChunkCompiler;

/** 拥有整窗编译发布的结案规则；只有发布及足迹处理后才通知就绪，不能在采样完成时提前开门。 */
final class StartupWindowPublisher {
    @FunctionalInterface interface Compile {
        PlanningChunkCompiler.CompileReport compile(
                PlanWindow window, PlanningChunkCompiler.OwnerProgress progress, Consumer<PreparedPlan> sink);
    }
    interface Access {
        void active();
        void install(PreparedPlan proof);
        void footprint(ChunkWritePlan plan,CorridorIndex corridor);
        void enqueue(Map<ChunkKey,String> hashes);
        long leases();
        long misses();
        long suppressed();
    }
    private final WorldRecipe recipe;
    private final Runnable release;
    private final Compile compiler;
    private final Access access;
    private final long progressEpoch;
    StartupWindowPublisher(WorldRecipe recipe,Runnable release,Compile compiler,Access access) {
        this.recipe=recipe;this.release=release;this.compiler=compiler;this.access=access;
        this.progressEpoch = PrewarmProgress.epoch();
    }
    // 发布失败与编译失败分开计数；否则少量空计划发布成功也会让受损范围对道路宣告就绪。
    void publish(List<SegmentPlan> plans) {
        publish(plans, ignored -> {});
    }

    void publish(List<SegmentPlan> plans, Consumer<Map<ChunkKey,String>> committed) {
        if (plans.isEmpty()) {
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] PLANNING_COMPILE_EMPTY 未取得可用分段计划，本次不施工");
            release.run();
            progress(() -> PrewarmProgress.finish(false));
            return;
        }
        var window = new PlanWindow(plans);
        long corridorStarted = System.nanoTime();
        var corridor = CorridorIndex.prepareStartupWindow(window, recipe);
        GreatWallMod.LOGGER.info("[GreatWall:预热] 走廊保护索引已建立 segments={} boxes={} elapsedMs={}",
                plans.size(), corridor.boxes().size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - corridorStarted));
        var publication = new StartupPlanPublication();
        Consumer<ChunkWritePlan> footprint = plan -> access.footprint(plan,corridor);
        long started = System.nanoTime();
        progress(() -> PrewarmProgress.setSubProgress(0, 0));
        var counts = new PlanningChunkCompiler.OwnerProgress() {
            private int owners;
            @Override public void accept(int done, int total) {
                owners = total;
                published();
            }
            @Override public void compiled(int done, int total) {
                progress(() -> PrewarmProgress.recordCompiled(done, total));
            }
            @Override public void restored(int count) {
                progress(() -> PrewarmProgress.recordRestored(count));
            }
            void published() {
                progress(() -> PrewarmProgress.setSubProgress(PrewarmProgress.Stage.COMPILE, publication.published(), owners));
            }
        };
        var report = compiler.compile(window, counts,
                proof -> {
                    access.active(); // 关闭或失败后的迟到批次不能再写施工数据。
                    publication.accept(proof.plan(), ignored -> access.install(proof), footprint);
                    // 以写盘和保护都成功的区块计数。编译线程已算完的后项可能还在等待顺序提交。
                    counts.published();
                });
        access.active();
        long publishNanos = publication.publishNanos();
        long compileMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started - publishNanos);
        int published = publication.published();
        int failed = report.failed() + publication.failed();
        GreatWallMod.LOGGER.info("[GreatWall:S1C] PLANNING_COMPILE_TRIGGERED segments={} owners={} chunks={} published={} "
                        + "failed={} compileFailed={} publishFailed={} compileMs={} publishMs={} planInstallMs={} protectionPublishMs={} vegetationLeases={} guardMisses={} suppressed={} emptyPlans={} nonemptyPlans={}；整窗编译发布已结案",
                plans.size(), report.owners(), report.emitted(), published, failed, report.failed(), publication.failed(),
                compileMillis, TimeUnit.NANOSECONDS.toMillis(publishNanos),
                TimeUnit.NANOSECONDS.toMillis(publication.installNanos()),
                TimeUnit.NANOSECONDS.toMillis(publication.footprintNanos()),
                access.leases(), access.misses(), access.suppressed(), publication.empty(), published - publication.empty());
        GreatWallMod.LOGGER.info("[GreatWall:预热] 施工凭证写入累计成本 scope=session_work costs={}",
                local.plaincraft.greatwall.generation.WallBodyBackfill.planWriteCosts());
        if (published == 0) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] PLANNING_COMPILE_EMPTY owners={} failed={}；没有成功发布的区块，保持未发布状态",
                    report.owners(), failed);
            release.run();
            progress(() -> PrewarmProgress.finish(false));
            return;
        }
        access.enqueue(publication.queuedHashes());
        // 遗漏的区块不会出现在后续保护清单中；已接纳的可继续补建，但整窗不能通知道路开工。
        if (failed > 0) {
            GreatWallMod.LOGGER.error("[GreatWall:S1C] PLANNING_COMPILE_FAILED 长城保护范围未完整发布 published={} failed={} owners={}",
                    published, failed, report.owners(), publication.firstFailure());
            release.run();
            progress(() -> PrewarmProgress.finish(false));
            return;
        }
        committed.accept(publication.queuedHashes());
        release.run();
        progress(() -> {
            PrewarmProgress.setSubProgress(published, report.owners());
            PrewarmProgress.setStage(PrewarmProgress.Stage.DONE);
            PrewarmProgress.signalReady();
            PrewarmProgress.markPublished();
        });
    }

    private void progress(Runnable update) { PrewarmProgress.ifCurrent(progressEpoch, update); }
}
