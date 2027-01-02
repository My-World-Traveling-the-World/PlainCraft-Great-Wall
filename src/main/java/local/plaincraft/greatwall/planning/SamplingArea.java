package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongMaps;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.*;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.Point2q;

/** 按矩形并集统计唯一地形列，不探测地形，也不为每个方块建立第二份集合。 */
final class SamplingArea {
    private record Event(int x, int from, int to, int delta) {}
    private final List<Bounds> rectangles = new ArrayList<>();

    void add(ImportedSamplePath path) {
        visit(path.points(), path.footprint(), rectangles::add);
    }

    private static void visit(List<Point2q> points, ImportedSamplingFootprint footprint,
                              java.util.function.Consumer<Bounds> accept) {
        for (var p : points) {
            int x = FixedMath.floorBlock(p.xQ8()), z = FixedMath.floorBlock(p.zQ8());
            int r = ImportedSamplingFootprint.RADIUS;
            accept.accept(new Bounds(x-r, 0, z-r, x+r+1, 1, z+r+1));
        }
        for (var boxes : footprint.byStation().values()) boxes.forEach(accept);
    }

    static long cellKey(int cellX, int cellZ) {
        return ((long) cellX << 32) | (cellZ & 0xffffffffL);
    }

    /** 每段只建一次，全部切片借读。每个 8×8 方格只存一个 long，覆盖四个相邻噪声单元。 */
    static Long2LongMap cellMasks(List<Point2q> points, ImportedSamplingFootprint footprint) {
        if (footprint == null) return Long2LongMaps.EMPTY_MAP;
        var masks = new Long2LongOpenHashMap();
        visit(points, footprint, box -> {
            int lastX = (box.maxXExclusive() - 1) >> 3;
            int lastZ = (box.maxZExclusive() - 1) >> 3;
            for (int cz = box.minZ() >> 3; cz <= lastZ; cz++) {
                int fromZ = Math.max(0, box.minZ() - (cz << 3));
                int toZ = Math.min(8, box.maxZExclusive() - (cz << 3));
                for (int cx = box.minX() >> 3; cx <= lastX; cx++) {
                    int fromX = Math.max(0, box.minX() - (cx << 3));
                    int toX = Math.min(8, box.maxXExclusive() - (cx << 3));
                    long row = (1L << toX) - (1L << fromX);
                    long mask = 0;
                    for (int z = fromZ; z < toZ; z++) mask |= row << (8 * z);
                    long key = cellKey(cx, cz);
                    masks.put(key, masks.get(key) | mask);
                }
            }
        });
        return Long2LongMaps.unmodifiable(masks);
    }

    int finish() {
        int result = Math.toIntExact(count(rectangles));
        rectangles.clear();
        return result;
    }

    /** 扫描线配合区间覆盖树：计数成本只随占地矩形数量增长，不随采样列面积增长。 */
    static long count(List<Bounds> boxes) {
        if (boxes.isEmpty()) return 0;
        var events = new ArrayList<Event>(boxes.size()*2);
        int[] coordinates = new int[boxes.size()*2];
        int n = 0;
        for (var b : boxes) {
            events.add(new Event(b.minX(), b.minZ(), b.maxZExclusive(), 1));
            events.add(new Event(b.maxXExclusive(), b.minZ(), b.maxZExclusive(), -1));
            coordinates[n++] = b.minZ(); coordinates[n++] = b.maxZExclusive();
        }
        coordinates = Arrays.stream(coordinates).distinct().sorted().toArray();
        events.sort(Comparator.comparingInt(Event::x));
        var tree = new Coverage(coordinates);
        long area = 0;
        int previous = events.getFirst().x();
        for (var e : events) {
            area += ((long)e.x()-previous)*tree.length[1];
            tree.update(1, 0, coordinates.length-1, Arrays.binarySearch(coordinates,e.from()),
                    Arrays.binarySearch(coordinates,e.to()), e.delta());
            previous = e.x();
        }
        return area;
    }

    private static final class Coverage {
        final int[] coordinates, covers;
        final long[] length;
        Coverage(int[] coordinates) {
            this.coordinates = coordinates;
            covers = new int[coordinates.length*4]; length = new long[covers.length];
        }
        void update(int node, int left, int right, int from, int to, int delta) {
            if (from <= left && right <= to) covers[node] += delta;
            else {
                int mid = (left+right) >>> 1;
                if (from < mid) update(node*2,left,mid,from,to,delta);
                if (to > mid) update(node*2+1,mid,right,from,to,delta);
            }
            length[node] = covers[node] > 0 ? (long)coordinates[right]-coordinates[left]
                    : right-left == 1 ? 0 : length[node*2]+length[node*2+1];
        }
    }
}
