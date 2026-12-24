package local.plaincraft.greatwall.planning;

import java.util.AbstractMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;

/** 每个调度会话独占有界准确列，锁内只查表和逐出，原生地形计算始终在通道执行。 */
final class ReferenceColumnMemo extends AbstractMap<Long, ColumnSample> implements AutoCloseable {
    private final int capacity;
    private final LinkedHashMap<Long, ColumnSample> columns = new LinkedHashMap<>();
    private boolean closed;

    ReferenceColumnMemo(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("准确列容量必须为正");
        this.capacity = capacity;
    }

    @Override public synchronized ColumnSample get(Object key) { return columns.get(key); }
    @Override public synchronized boolean containsKey(Object key) { return columns.containsKey(key); }
    @Override public synchronized int size() { return columns.size(); }
    @Override public synchronized void clear() { columns.clear(); }

    @Override public synchronized ColumnSample putIfAbsent(Long key, ColumnSample sample) {
        if (closed) return null;
        var existing = columns.get(key);
        if (existing != null || sample.quality() != Quality.REFERENCE || sample.upperCensored()) return existing;
        if (columns.size() >= capacity) columns.pollFirstEntry();
        columns.put(key, sample);
        return null;
    }

    @Override public synchronized void close() {
        closed = true;
        columns.clear();
    }

    @Override public synchronized Set<Map.Entry<Long, ColumnSample>> entrySet() {
        return Map.copyOf(columns).entrySet();
    }
}
