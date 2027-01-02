package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 分批并行编译，调用线程按归属顺序交付已完成的计划。整批退出后才接收下一批证据。 */
final class OwnerCompileBatch<T> implements AutoCloseable {
    private final ArrayList<Supplier<T>> jobs = new ArrayList<>();
    private final int limit;
    private final int workers;
    private final CompileCancellation cancellation;
    private final Consumer<T> output;
    private ExecutorService pool;
    private int peak;
    private int emitted;
    private long outputNanos;

    OwnerCompileBatch(int limit, int workers, CompileCancellation cancellation, Consumer<T> output) {
        if (limit < 1) throw new IllegalArgumentException("区块编译批次必须大于零");
        this.limit = limit;
        this.workers = workers;
        this.cancellation = cancellation;
        this.output = output;
    }

    void add(Supplier<T> job) {
        cancellation.check();
        jobs.add(job);
        peak = Math.max(peak, jobs.size());
        // Limit the number of completed plans retained behind one slow owner.
        int window = switch (Integer.getInteger("plaincraft.autotune.heapPressure", 0)) {
            case 3 -> 1;
            case 2 -> Math.max(1, workers / 2);
            case 1 -> Math.max(1, workers);
            default -> limit;
        };
        if (jobs.size() >= Math.min(limit, window)) drain();
    }

    int peak() { return peak; }
    int emitted() { return emitted; }
    long outputNanos() { return outputNanos; }

    void drain() {
        cancellation.check();
        if (jobs.isEmpty()) return;
        try {
            if (workers <= 1 || jobs.size() == 1) {
                for (var job : jobs) {
                    cancellation.check();
                    publish(job.get());
                }
            } else {
                compileParallel();
            }
            cancellation.check();
        } finally {
            jobs.clear();
        }
    }

    private void publish(T plan) {
        // 编译失败的区块已经单独计数，其余区块仍按顺序交付。
        if (plan == null) return;
        cancellation.check();
        long started = System.nanoTime();
        output.accept(plan);
        outputNanos += System.nanoTime() - started;
        emitted++;
    }

    private void compileParallel() {
        if (pool == null) pool = Executors.newFixedThreadPool(workers, task -> {
            var thread = new Thread(task, "pgw-compile");
            thread.setDaemon(true);
            return thread;
        });
        var pending = new ArrayList<CompletableFuture<T>>(jobs.size());
        try {
            for (var job : jobs) {
                pending.add(CompletableFuture.supplyAsync(() -> {
                    cancellation.check();
                    try {
                        return job.get();
                    } catch (Throwable failure) {
                        cancellation.stop(failure);
                        throw failure;
                    }
                }, pool));
            }
            // 首项编译完成即可在本线程持久化，此时工作线程仍可继续编译后面的区块。
            for (var future : pending) publish(future.get());
        } catch (InterruptedException interrupted) {
            cancellation.stop(new CancellationException("长城编译等待已中断"));
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            cancellation.stop(failure.getCause());
        } catch (RuntimeException | Error failure) {
            cancellation.stop(failure);
        } finally {
            // 取消、写盘失败时也必须等正在读取取证列的工作线程退出，才能归还窗口。
            for (var future : pending) {
                if (!future.isDone()) future.handle((value, failure) -> null).join();
            }
        }
        cancellation.check();
    }

    @Override public void close() {
        if (pool != null) pool.shutdownNow();
    }
}
