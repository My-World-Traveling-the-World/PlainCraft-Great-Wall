package local.plaincraft.greatwall.component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.model.WallTypes.Point3i;

/** 证据只冻结一次，构件重试可复用；不能把调用方只读视图误当独立存储。 */
public final class EntranceColumns extends AbstractMap<Point3i,SurfaceProbe.ColumnView> {
    private final Map<Point3i,SurfaceProbe.ColumnView> columns;
    private EntranceColumns(Map<Point3i,SurfaceProbe.ColumnView> source) {
        var copy=new HashMap<Point3i,SurfaceProbe.ColumnView>();
        source.forEach((key,value)->copy.put(Objects.requireNonNull(key),Objects.requireNonNull(value)));
        columns=Collections.unmodifiableMap(copy);
    }
    private EntranceColumns(SampledColumns<?> sampled) { columns = sampled; }

    /**
     * 冻结列的位置和不可变采样值，实际读取该坐标时才建立视图。
     * 工厂只能依赖传入样本，不能闭包引用活动世界或可变采样器。
     */
    public static <T> Map<Point3i,SurfaceProbe.ColumnView> sampled(Collection<T> samples,
            Function<T,Point3i> position, Function<T,SurfaceProbe.ColumnView> view) {
        var snapshot = new HashMap<Point3i,T>();
        for (var sample : samples) snapshot.put(Objects.requireNonNull(position.apply(sample)),
                Objects.requireNonNull(sample));
        return new EntranceColumns(new SampledColumns<>(snapshot, view));
    }

    public static Map<Point3i,SurfaceProbe.ColumnView> copyOf(Map<Point3i,SurfaceProbe.ColumnView> source) {
        return source instanceof EntranceColumns?source:new EntranceColumns(source);
    }
    /** 已建立视图数用于取证日志，位置表大小仍表示可查询的完整冻结列集。 */
    public static int resolvedSize(Map<Point3i,SurfaceProbe.ColumnView> source) {
        if (source instanceof EntranceColumns frozen && frozen.columns instanceof SampledColumns<?> sampled)
            return sampled.resolved.size();
        return source.size();
    }
    @Override public SurfaceProbe.ColumnView get(Object key){return columns.get(key);}
    // AbstractMap的默认containsKey逐项遍历；墙带完整性逐列调用时会把哈希查询退化为平方级扫描。
    @Override public boolean containsKey(Object key){return columns.containsKey(key);}
    @Override public int size(){return columns.size();}
    @Override public Set<Point3i> keySet(){return columns.keySet();}
    @Override public Set<Entry<Point3i,SurfaceProbe.ColumnView>> entrySet(){return columns.entrySet();}

    /** 元数据查询不触发取列；同一冻结表的重复读取和构件重试共用已建立的视图。 */
    private static final class SampledColumns<T> extends AbstractMap<Point3i,SurfaceProbe.ColumnView> {
        private final Map<Point3i,T> samples;
        private final Function<T,SurfaceProbe.ColumnView> view;
        private final Map<Point3i,SurfaceProbe.ColumnView> resolved = new ConcurrentHashMap<>();
        private final Set<Entry<Point3i,SurfaceProbe.ColumnView>> entries;

        private SampledColumns(Map<Point3i,T> ownedSamples, Function<T,SurfaceProbe.ColumnView> view) {
            samples = Collections.unmodifiableMap(ownedSamples);
            this.view = Objects.requireNonNull(view);
            entries = Collections.unmodifiableSet(new AbstractSet<>() {
                @Override public int size() { return samples.size(); }
                @Override public Iterator<Entry<Point3i,SurfaceProbe.ColumnView>> iterator() {
                    var keys = samples.keySet().iterator();
                    return new Iterator<>() {
                        @Override public boolean hasNext() { return keys.hasNext(); }
                        @Override public Entry<Point3i,SurfaceProbe.ColumnView> next() {
                            var key = keys.next();
                            return new SimpleImmutableEntry<>(key, get(key));
                        }
                    };
                }
            });
        }
        @Override public SurfaceProbe.ColumnView get(Object key) {
            var sample = samples.get(key);
            if (sample == null) return null;
            return resolved.computeIfAbsent((Point3i) key, ignored -> Objects.requireNonNull(view.apply(sample)));
        }
        @Override public boolean containsKey(Object key) { return samples.containsKey(key); }
        @Override public int size() { return samples.size(); }
        @Override public Set<Point3i> keySet() { return samples.keySet(); }
        @Override public Set<Entry<Point3i,SurfaceProbe.ColumnView>> entrySet() { return entries; }
    }
}
