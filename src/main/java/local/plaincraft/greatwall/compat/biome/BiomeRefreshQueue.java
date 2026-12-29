package local.plaincraft.greatwall.compat.biome;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 世界线程分刻补刷已加载区块的群系。窗口换版遍历当前加载表，
 * 新加载区块单独入队，卸载或替换的旧实例不会被继续操作。
 */
public final class BiomeRefreshQueue<T> {
    private final ConcurrentHashMap<Long, Entry<T>> loaded = new ConcurrentHashMap<>();
    // 保持加载顺序，卸载或同坐标换块时立即释放尚未轮到的旧实例。
    private final LinkedHashSet<Entry<T>> arrivals = new LinkedHashSet<>();
    private Iterator<Entry<T>> scanning = Collections.emptyIterator();
    private long revision = Long.MIN_VALUE;
    private long completed;

    /** 成功核对次数包含无变化区块，失败不记为完成。 */
    public long completed() { return completed; }

    /** 发布线程只读坐标索引，区块对象始终由世界线程取得。 */
    public boolean isLoaded(long key) { return loaded.containsKey(key); }

    public void loaded(long key, T value) {
        var entry = new Entry<>(key, value);
        var previous = loaded.put(key, entry);
        if (previous != null) arrivals.remove(previous);
        arrivals.add(entry);
    }

    public void unloaded(long key, T value) {
        var current = loaded.get(key);
        if (current != null && current.value == value && loaded.remove(key, current)) arrivals.remove(current);
    }

    /** 每刻至多四块，并在每次处理前检查预算；回调失败的区块留待后续重试。 */
    public int advance(long currentRevision, BooleanSupplier yield, Consumer<T> refresh) {
        if (revision != currentRevision) {
            scanning = loaded.values().iterator();
            revision = currentRevision;
        }
        int checked = 0;
        while (checked < 4 && !yield.getAsBoolean()) {
            var entry = arrivals.isEmpty() ? null : arrivals.removeFirst();
            if (entry == null) {
                if (!scanning.hasNext()) break;
                entry = scanning.next();
            }
            if (loaded.get(entry.key) != entry || entry.revision == currentRevision) continue;
            try {
                refresh.accept(entry.value);
            } catch (RuntimeException failure) {
                if (loaded.get(entry.key) == entry) arrivals.add(entry);
                throw failure;
            }
            entry.revision = currentRevision;
            completed++;
            checked++;
        }
        return checked;
    }

    private static final class Entry<T> {
        private final long key;
        private final T value;
        private long revision = Long.MIN_VALUE;
        private Entry(long key, T value) { this.key = key; this.value = value; }
    }
}
