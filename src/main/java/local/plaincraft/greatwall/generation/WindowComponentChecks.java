package local.plaincraft.greatwall.generation;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import local.plaincraft.greatwall.model.WallTypes.ComponentVoxels;

/** 窗口只复用同一不可变构件的内容验证，不能信任另一个实例宣称的摘要。 */
final class WindowComponentChecks {
    private final ReferenceQueue<ComponentVoxels> released = new ReferenceQueue<>();
    private final Map<Key, CompletableFuture<Void>> checks = new HashMap<>();
    private final Consumer<ComponentVoxels> verify;
    private long verifications;

    WindowComponentChecks(Consumer<ComponentVoxels> verify) {
        this.verify = verify;
    }

    synchronized long verifications() { return verifications; }

    void check(ComponentVoxels component) {
        CompletableFuture<Void> future;
        boolean first;
        synchronized (this) {
            // 已离开构件窗口的体素不应被验证表继续强引用。
            for (var stale = released.poll(); stale != null; stale = released.poll()) checks.remove(stale);
            var key = new Key(component, released);
            future = checks.get(key);
            first = future == null;
            if (first) {
                future = new CompletableFuture<>();
                checks.put(key, future);
                verifications++;
            }
        }
        if (first) {
            // 不同构件可并行算摘要；同一构件的其他裁切任务等待其验证结果。
            try {
                verify.accept(component);
                future.complete(null);
            } catch (RuntimeException | Error failure) {
                future.completeExceptionally(failure);
            }
        }
        try {
            future.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw failure;
        }
    }

    private static final class Key extends WeakReference<ComponentVoxels> {
        private final int hash;

        Key(ComponentVoxels value, ReferenceQueue<ComponentVoxels> queue) {
            super(value, queue);
            hash = System.identityHashCode(value);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            var value = get();
            return this == other || (value != null && other instanceof Key key && value == key.get());
        }
    }
}
