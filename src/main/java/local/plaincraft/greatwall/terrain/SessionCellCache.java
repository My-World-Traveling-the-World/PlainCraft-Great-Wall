package local.plaincraft.greatwall.terrain;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/** 缓存由会话持有，结果只读共享，烘焙在调用通道执行，可变 NoiseChunk 留在所属线程。 */
final class SessionCellCache<V> implements AutoCloseable {
    record Lookup<V>(V value,boolean built,long waitNanos) {}
    private final int capacity;
    private final Long2ObjectLinkedOpenHashMap<V> values=new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectOpenHashMap<CompletableFuture<V>> flights=new Long2ObjectOpenHashMap<>();
    private boolean closed;

    SessionCellCache(int capacity) {
        if(capacity<1)throw new IllegalArgumentException("cache capacity must be positive");
        this.capacity=capacity;
    }

    Lookup<V> get(long key,Supplier<V> bake) {
        CompletableFuture<V> flight;
        boolean owner;
        synchronized(this) {
            ensureOpen();
            V value=values.get(key);
            if(value!=null)return new Lookup<>(value,false,0);
            flight=flights.get(key);
            owner=flight==null;
            if(owner) { flight=new CompletableFuture<>();flights.put(key,flight); }
        }
        if(!owner) {
            long waiting = System.nanoTime();
            try { return new Lookup<>(flight.join(),false,System.nanoTime()-waiting); }
            catch(CompletionException failure) { throw rethrow(failure.getCause()); }
        }
        try {
            V value=Objects.requireNonNull(bake.get());
            synchronized(this) {
                ensureOpen();
                if(flights.get(key)!=flight)throw new IllegalStateException("采样认领已失效");
                // 已完成结果按先进先出顺序淘汰，在途任务单独登记，以合并并发烘焙请求。
                while(values.size()>=capacity)values.removeFirst();
                values.put(key,value);
                flights.remove(key);
            }
            flight.complete(value);
            return new Lookup<>(value,true,0);
        } catch(Throwable failure) {
            synchronized(this) { flights.remove(key,flight); }
            flight.completeExceptionally(failure);
            throw rethrow(failure);
        }
    }

    synchronized int size() { return values.size(); }
    synchronized int inFlight() { return flights.size(); }

    /** 只借读已经完成的结果，不等待另一类缓存的在途采样，避免相互等待。 */
    synchronized V completed(long key) {
        ensureOpen();
        return values.get(key);
    }

    @Override public void close() {
        java.util.List<CompletableFuture<V>> waiting;
        synchronized(this) {
            if(closed)return;
            closed=true;values.clear();waiting=java.util.List.copyOf(flights.values());flights.clear();
        }
        // 锁外唤醒等待者，避免它们的完成链持有缓存锁执行；正在烘焙者发布时也会拒绝。
        for(var future:waiting)future.completeExceptionally(new IllegalStateException("会话采样缓存已关闭"));
    }

    private void ensureOpen() { if(closed)throw new IllegalStateException("会话采样缓存已关闭"); }
    private static RuntimeException rethrow(Throwable failure) {
        if(failure instanceof Error error)throw error;
        return failure instanceof RuntimeException runtime ? runtime : new IllegalStateException(failure);
    }
}
