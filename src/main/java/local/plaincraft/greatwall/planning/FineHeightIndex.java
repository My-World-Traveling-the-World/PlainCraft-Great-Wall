package local.plaincraft.greatwall.planning;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Comparator;
import java.util.List;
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
                    // 同高时真实补证可以替换高度预测，断续天然支撑不能被同列的乐观证据盖掉。
                    .thenComparing(column -> column.sample().foundationSupport().isEmpty())
                    .thenComparing(column -> column.sample().hasContinuousFoundation())
                    .thenComparing((a, b) -> a.sample().foundationSupport().equals(b.sample().foundationSupport())
                            ? 0 : supportKey(a.sample()).compareTo(supportKey(b.sample())))
                    .thenComparingInt(column -> Math.abs(column.lateral()))
                    .thenComparingInt(WallFinePlanner.FineColumn::lateral)
                    .thenComparing(column -> column.sample().biomeKey())
                    .thenComparing(column -> column.sample().upperCensored());

    private static String supportKey(ColumnSample sample) {
        return sample.foundationSupport().stream().map(layer -> layer.state().id()
                + new java.util.TreeMap<>(layer.state().properties()) + ":" + layer.solidSupport()).toList().toString();
    }

    // 实物足迹模式逐列实测，编译时使用对应列的证据。
    private final boolean exact;
    /** 返回是否采用实物足迹逐列采样模式，供编译与覆盖诊断选择对应路径。 */
    public boolean exact() { return exact; }
    private final Long2ObjectMap<WallFinePlanner.FineColumn> byXZ;
    /** 保留输入采样次序和重复列，供依赖截面分组的调用方使用。 */
    private final List<WallFinePlanner.FineColumn> routeColumns;

    private FineHeightIndex(Long2ObjectMap<WallFinePlanner.FineColumn> byXZ,
                            List<WallFinePlanner.FineColumn> routeColumns, boolean exact) {
        this.exact = exact;
        this.byXZ = Long2ObjectMaps.unmodifiable(byXZ);
        this.routeColumns = routeColumns;
    }

    public static FineHeightIndex of(List<WallFinePlanner.FineColumn> columns) {
        return of(columns, false);
    }

    static FineHeightIndex of(List<WallFinePlanner.FineColumn> columns, boolean exact) {
        Objects.requireNonNull(columns, "columns");
        var map = new Long2ObjectLinkedOpenHashMap<WallFinePlanner.FineColumn>(columns.size());
        for (var column : columns) {
            map.merge(key(column.x(), column.z()), column, FineHeightIndex::prefer);
        }
        // 原生 long 容器独立混合完整坐标，避免 Long.hashCode 的 x^z 沿斜线集中碰撞。
        return new FineHeightIndex(map, List.copyOf(columns), exact);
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
        var column = resolvedColumn(x, z);
        return column == null ? null : column.sample();
    }

    WallFinePlanner.FineColumn resolvedColumn(int x, int z) {
        return byXZ.get(key(x, z));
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
        var map=new Long2ObjectLinkedOpenHashMap<>(byXZ);
        var added=List.copyOf(extra);
        for(var column:added)map.merge(key(column.x(),column.z()),column,FineHeightIndex::prefer);
        return new FineHeightIndex(map,new JoinedColumns(routeColumns,added),exact);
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

    /** 不复制旧输入的追加视图；两侧均已冻结，重复列和原始截面次序完整保留。 */
    private static final class JoinedColumns extends java.util.AbstractList<WallFinePlanner.FineColumn>
            implements java.util.RandomAccess {
        private final List<WallFinePlanner.FineColumn> before, after;
        JoinedColumns(List<WallFinePlanner.FineColumn> before,List<WallFinePlanner.FineColumn> after) {
            this.before=before;this.after=after;
        }
        @Override public int size(){return before.size()+after.size();}
        @Override public WallFinePlanner.FineColumn get(int index){
            java.util.Objects.checkIndex(index,size());
            return index<before.size()?before.get(index):after.get(index-before.size());
        }
    }
}
