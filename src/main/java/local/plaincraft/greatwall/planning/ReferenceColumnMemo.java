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
    // 相邻段重复调查接缝和楼址。备选列只在开局借用，获选后才进入正式精采和持久化。
    private LinkedHashMap<Long, ColumnSample> survey = new LinkedHashMap<>();
    private boolean closed;

    ReferenceColumnMemo(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("准确列容量必须为正");
        this.capacity = capacity;
    }

    @Override public synchronized ColumnSample get(Object key) { return columns.get(key); }
    @Override public synchronized boolean containsKey(Object key) { return columns.containsKey(key); }
    @Override public synchronized int size() { return columns.size(); }
    @Override public synchronized void clear() {
        columns.clear();
        if (survey != null) survey.clear();
    }

    synchronized ColumnSample surveyed(long key) {
        var ready = columns.get(key);
        return ready != null || survey == null ? ready : survey.get(key);
    }

    synchronized void rememberSurvey(long key, ColumnSample sample) {
        if (survey == null || columns.containsKey(key) || survey.containsKey(key)) return;
        if (sample.quality() != Quality.REFERENCE || sample.upperCensored()) return;
        if (survey.size() >= capacity) survey.pollFirstEntry();
        survey.put(key, sample);
    }

    synchronized void finishSurvey() { survey = null; }

    /** 取消切片不会提交待写列，重试仍可借用这些实测值，并由新切片接手写盘。 */
    synchronized void abandonMeasurement(long key, ColumnSample sample) {
        if (columns.get(key) != sample) return;
        columns.remove(key);
        rememberSurvey(key, sample);
    }

    @Override public synchronized ColumnSample putIfAbsent(Long key, ColumnSample sample) {
        if (closed) return null;
        var existing = columns.get(key);
        if (existing != null || sample.quality() != Quality.REFERENCE || sample.upperCensored()) return existing;
        if (columns.size() >= capacity) columns.pollFirstEntry();
        columns.put(key, sample);
        if (survey != null) survey.remove(key);
        return null;
    }

    @Override public synchronized void close() {
        closed = true;
        finishSurvey();
        columns.clear();
    }

    @Override public synchronized Set<Map.Entry<Long, ColumnSample>> entrySet() {
        return Map.copyOf(columns).entrySet();
    }
}
