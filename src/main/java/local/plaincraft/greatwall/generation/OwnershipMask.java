package local.plaincraft.greatwall.generation;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import local.plaincraft.greatwall.model.ImmutablePointSet;
import local.plaincraft.greatwall.model.WallTypes.Point3i;

/** 每个有归属的 16×4 横条只存一个长整数。高度直接用有符号原值，不为稀疏楼层之间的空隙分配空间。 */
final class OwnershipMask extends AbstractSet<Point3i> {
    private final int baseX, baseZ, size;
    private final Long2LongOpenHashMap words;

    private OwnershipMask(Builder builder) {
        baseX = builder.baseX;
        baseZ = builder.baseZ;
        size = builder.size;
        words = Objects.requireNonNull(builder.words);
    }

    static Set<Point3i> copyOf(Collection<Point3i> points) {
        if (points instanceof OwnershipMask mask) return mask;
        if (points instanceof ImmutablePointSet snapshot) return snapshot;
        if (points.size() < 8) return Set.copyOf(points);
        var builder = new Builder();
        points.forEach(builder::add);
        return builder.build();
    }

    private static long row(Point3i point) {
        return ((long) point.y() << 2) | ((point.z() & 15) >> 2);
    }

    private static long flag(Point3i point) {
        return 1L << (((point.z() & 3) << 4) | (point.x() & 15));
    }

    static final class Builder {
        private int baseX, baseZ, size;
        private Long2LongOpenHashMap words;
        private Set<Point3i> mixed;

        Builder() {
            words = new Long2LongOpenHashMap(4);
        }

        Builder(Set<Point3i> previous) {
            if (previous instanceof OwnershipMask mask) {
                baseX = mask.baseX;
                baseZ = mask.baseZ;
                size = mask.size;
                words = mask.words.clone();
            } else {
                words = new Long2LongOpenHashMap(4);
                previous.forEach(this::add);
            }
        }

        void add(Point3i point) {
            if (size == 0) {
                baseX = point.x() & ~15;
                baseZ = point.z() & ~15;
            }
            // 外部传入的跨区块集合仍按完整坐标保留，不能把相同局部坐标折叠成一点。
            if (mixed != null || (point.x() & ~15) != baseX || (point.z() & ~15) != baseZ) {
                if (mixed == null) mixed = new HashSet<>(new OwnershipMask(this));
                mixed.add(Objects.requireNonNull(point));
                return;
            }
            long key = row(point);
            long before = words.get(key);
            long after = before | flag(point);
            if (before != after) {
                words.put(key, after);
                size++;
            }
        }

        Set<Point3i> build() {
            if (mixed != null) return ImmutablePointSet.copyOf(mixed);
            if (size == 0) return Set.of();
            var mask = new OwnershipMask(this);
            // 构造器交出唯一写引用，接地续写从旧快照复制位表。
            words = null;
            return size < 8 ? Set.copyOf(mask) : mask;
        }
    }

    @Override public int size() { return size; }

    @Override public boolean contains(Object value) {
        return Objects.requireNonNull(value) instanceof Point3i point
                && (point.x() & ~15) == baseX && (point.z() & ~15) == baseZ
                && (words.get(row(point)) & flag(point)) != 0;
    }

    @Override public Iterator<Point3i> iterator() {
        var entries = words.long2LongEntrySet().fastIterator();
        return new Iterator<>() {
            private long row, remaining;

            @Override public boolean hasNext() {
                return remaining != 0 || entries.hasNext();
            }

            @Override public Point3i next() {
                if (remaining == 0) {
                    var entry = entries.next();
                    row = entry.getLongKey();
                    remaining = entry.getLongValue();
                }
                int bit = Long.numberOfTrailingZeros(remaining);
                remaining &= remaining - 1;
                return new Point3i(baseX + (bit & 15), (int) (row >> 2),
                        baseZ + ((int) row & 3) * 4 + (bit >> 4));
            }
        };
    }

    @Override public boolean add(Point3i point) { throw readOnly(); }
    @Override public boolean addAll(Collection<? extends Point3i> values) { throw readOnly(); }
    @Override public boolean remove(Object point) { throw readOnly(); }
    @Override public boolean removeAll(Collection<?> values) { throw readOnly(); }
    @Override public boolean retainAll(Collection<?> values) { throw readOnly(); }
    @Override public boolean removeIf(Predicate<? super Point3i> filter) { throw readOnly(); }
    @Override public void clear() { throw readOnly(); }

    private static UnsupportedOperationException readOnly() {
        return new UnsupportedOperationException("immutable ownership mask");
    }
}
