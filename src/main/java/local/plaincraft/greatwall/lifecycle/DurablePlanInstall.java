package local.plaincraft.greatwall.lifecycle;

import java.util.function.Consumer;
import local.plaincraft.greatwall.generation.WallBodyBackfill;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import local.plaincraft.greatwall.persistence.PreparedPlan;

/** 正式适配器与离线守卫共用此边界，磁盘确认之前不能对缓存/补建宣称可用。 */
final class DurablePlanInstall {
    private DurablePlanInstall() { }
    static void accept(ChunkWritePlan plan, Consumer<ChunkWritePlan> cache) {
        accept(PreparedPlan.streaming(plan), cache);
    }
    static void accept(PreparedPlan proof, Consumer<ChunkWritePlan> cache) {
        WallBodyBackfill.persistPrepared(proof);
        cache.accept(proof.plan());
    }
    static void revise(ChunkWritePlan plan, Consumer<ChunkWritePlan> cache) {
        WallBodyBackfill.persistRevision(plan);
        cache.accept(plan);
    }
}
