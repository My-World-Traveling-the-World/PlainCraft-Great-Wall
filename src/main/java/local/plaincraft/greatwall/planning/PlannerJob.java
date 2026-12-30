package local.plaincraft.greatwall.planning;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import local.plaincraft.greatwall.model.WallTypes.Priority;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 同一推进队列中的任务状态，游标创建、推进和归还均由其所属原生通道执行。 */
abstract class PlannerJob<T> {
    final UUID id = UUID.randomUUID();
    final long sequence;
    final String phase;
    final CompletableFuture<T> result;
    Priority priority;
    long operations;
    long queuedAt;

    PlannerJob(long sequence, Priority priority, String phase, CompletableFuture<T> result) {
        this.sequence = sequence;
        this.priority = Objects.requireNonNull(priority);
        this.phase = phase;
        this.result = result;
    }

    /** 短任务可少领本轮预算。未完成的游标始终留在原通道续跑。 */
    int reservation(int limit) { return limit; }

    abstract boolean advance(NaturalTerrainOracle oracle, int limit);
    abstract T value();
    abstract void abandon(NaturalTerrainOracle oracle);

    /** 调度器完成批次后，按任务自身的结果类型交付。 */
    @SuppressWarnings("unchecked")
    final void complete(Object value) { result.complete((T) value); }
}
