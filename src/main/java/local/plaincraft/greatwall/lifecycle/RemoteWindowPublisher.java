package local.plaincraft.greatwall.lifecycle;

import java.util.List;
import local.plaincraft.greatwall.generation.CorridorIndex;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 远段沿用正式持久化、占地发布和补建入口；本段发布失败保留重试资格。 */
final class RemoteWindowPublisher {
    private RemoteWindowPublisher() {}

    static void publish(WorldRecipe recipe, List<SegmentPlan> plans, StartupWindowPublisher.Compile compiler,
            StartupWindowPublisher.Access access) {
        access.active();
        var corridor = CorridorIndex.prepareStartupWindow(new PlanWindow(plans), recipe.dimension());
        var publication = new StartupPlanPublication();
        var report = compiler.compile(new PlanWindow(plans), (done, total) -> {}, proof -> {
            access.active();
            publication.accept(proof.plan(), ignored -> access.install(proof), installed -> access.footprint(installed, corridor));
        });
        access.active();
        access.enqueue(publication.queuedHashes());
        if (report.failed() + publication.failed() > 0) {
            throw new IllegalStateException("远段区块编译或保护发布未完成 compileFailed=" + report.failed()
                    + " publishFailed=" + publication.failed(), publication.firstFailure());
        }
    }
}
