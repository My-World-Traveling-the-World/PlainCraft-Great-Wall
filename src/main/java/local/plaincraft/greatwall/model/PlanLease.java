/* 共享规划结果的独立可取消租约，关闭时释放使用权。 */
package local.plaincraft.greatwall.model;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/** 多个租约共享计算结果，各自持有可取消视图；消费者用完后负责关闭租约。 */
public final class PlanLease<T> implements AutoCloseable {

    private final UUID id;
    private final CompletableFuture<T> view;
    private final Runnable release;
    private final ConcurrentHashMap<String, Boolean> state;

    public PlanLease(UUID id, CompletionStage<T> shared, Runnable release) {
        if (id == null) throw new IllegalArgumentException("id required");
        if (shared == null) throw new IllegalArgumentException("shared required");
        if (release == null) throw new IllegalArgumentException("release required");
        this.id = id;
        this.release = release;
        this.state = new ConcurrentHashMap<>();
        // 共享结果完成时转发给独立视图，取消视图只影响当前租约。
        this.view = new CompletableFuture<>();
        shared.whenComplete((value, err) -> {
            if (err != null) {
                view.completeExceptionally(err);
            } else {
                view.complete(value);
            }
        });
    }

    public UUID id() {
        return id;
    }

    public CompletableFuture<T> future() {
        return view;
    }

    @Override
    public void close() {
        // 只关闭一次
        if (state.putIfAbsent("closed", Boolean.TRUE) == null) {
            view.cancel(false);
            release.run();
        }
    }
}
