package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;

/**
 * 将规划采样列按 {@code (x, z)} 建索引，供编译阶段查询地面、水面和河床。
 *
 * <p>覆盖范围由输入的路线横截面或实物足迹决定，查询仅访问已发布列。
 */
public final class FineHeightIndex {
    /**
     * 同坐标优先保留水体证据，再依次比较较高水面、较高河床、较高地面和采样质量。
     * 质量相同时，按较小横向距离、横向偏移、群系键和截断标记裁决。
     * 所有比较项相等时保留原列，截面身份等未参与比较的字段沿用该列。
     */
    private static final Comparator<WallFinePlanner.FineColumn> CONFLICT_ORDER =
            Comparator.comparing((WallFinePlanner.FineColumn column) -> !column.sample().waterTopY().isPresent())
                    .thenComparingInt(column -> heightKey(column.sample().waterTopY()))
                    .thenComparingInt(column -> heightKey(column.sample().bedTopY()))
                    .thenComparingInt(column -> -column.sample().groundTopY())
                    .thenComparingInt(column -> qualityRank(column.sample().quality()))
                    .thenComparingInt(column -> Math.abs(column.lateral()))
                    .thenComparingInt(WallFinePlanner.FineColumn::lateral)
                    .thenComparing(column -> column.sample().biomeKey())
                    .thenComparing(column -> column.sample().upperCensored());

    // 实物足迹模式逐列实测，编译时使用对应列的证据。
    private final boolean exact;
    /** 返回是否采用实物足迹逐列采样模式，供编译与覆盖诊断选择对应路径。 */
    public boolean exact() { return exact; }
    private final Map<Long, WallFinePlanner.FineColumn> byXZ;
    /** 保留输入采样次序和重复列，供依赖截面分组的调用方使用。 */
    private final List<WallFinePlanner.FineColumn> routeColumns;

    private FineHeightIndex(Map<Long, WallFinePlanner.FineColumn> byXZ,
                            List<WallFinePlanner.FineColumn> routeColumns, boolean exact) {
        this.exact = exact;
        this.byXZ = byXZ;
        this.routeColumns = List.copyOf(routeColumns);
    }

    public static FineHeightIndex of(List<WallFinePlanner.FineColumn> columns) {
        return of(columns, false);
    }

    static FineHeightIndex of(List<WallFinePlanner.FineColumn> columns, boolean exact) {
        Objects.requireNonNull(columns, "columns");
        var map = new HashMap<Long, WallFinePlanner.FineColumn>(columns.size() * 2);
        for (var column : columns) {
            map.merge(key(column.x(), column.z()), column, FineHeightIndex::prefer);
        }
        // 保留 HashMap 的散列表布局，避免 Map.copyOf 对打包坐标键重新构表的集中探测开销。
        // map 只在此处构建，包装后以只读视图发布。
        return new FineHeightIndex(java.util.Collections.unmodifiableMap(map), columns, exact);
    }

    /** 返回同坐标两列中排序靠前者，比较相等时保留原列。 */
    private static WallFinePlanner.FineColumn prefer(WallFinePlanner.FineColumn a, WallFinePlanner.FineColumn b) {
        return CONFLICT_ORDER.compare(a, b) <= 0 ? a : b;
    }

    /**
     * 判断新列是否严格优于现有列，供采样阶段按与 {@link #of} 相同的规则预先合并重复列。
     */
    static boolean prefers(WallFinePlanner.FineColumn column, WallFinePlanner.FineColumn existing) {
        return CONFLICT_ORDER.compare(column, existing) < 0;
    }

    /**
     * 对有效世界高度取负，使较高值在升序比较中优先，缺失高度排在末尾。
     */
    private static int heightKey(OptionalInt height) {
        return height.isPresent() ? -height.getAsInt() : Integer.MAX_VALUE;
    }

    private static int qualityRank(Quality quality) {
        return switch (quality) {
            case REFERENCE -> 0;
            case COARSE -> 1;
            case CENSORED -> 2;
        };
    }

    /** 返回指定坐标的采样证据，输入未覆盖该列时返回 null。 */
    public ColumnSample at(int x, int z) {
        var column = byXZ.get(key(x, z));
        return column == null ? null : column.sample();
    }

    /** 返回输入采样是否覆盖指定坐标。 */
    public boolean contains(int x, int z) {
        return byXZ.containsKey(key(x, z));
    }

    public int size() {
        return byXZ.size();
    }

    /** 追加补充列并沿用同坐标冲突规则，保留原输入在补充列之前的次序。 */
    FineHeightIndex withSupplemental(List<WallFinePlanner.FineColumn> extra) {
        if(extra.isEmpty())return this;
        var columns=new ArrayList<WallFinePlanner.FineColumn>(routeColumns.size()+extra.size());
        columns.addAll(routeColumns);columns.addAll(extra);
        return of(columns,exact);
    }

    /** 返回按坐标合并后的只读采样集合。 */
    public java.util.Collection<WallFinePlanner.FineColumn> columns() {
        return byXZ.values();
    }

    /** 返回保留截面分组次序的原始采样列，包含未合并的重复坐标。 */
    public List<WallFinePlanner.FineColumn> orderedColumns() {
        return routeColumns;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }
}
