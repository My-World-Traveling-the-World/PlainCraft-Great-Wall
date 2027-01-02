package local.plaincraft.greatwall.terrain;

import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.SampleKind;
import local.plaincraft.greatwall.model.WallTypes.WorkState;

/** 由所属线程独占的自然地形采样端口，调用方通过游标取得列结果。 */
public interface NaturalTerrainOracle extends AutoCloseable {
    /** 返回该列群系键，不能回答时返回 null，由调用方使用已有水文证据继续判断。 */
    default String biomeKeyAt(int x, int z) { return null; }
    interface ColumnCursor { boolean done(); }
    /** 同一横向噪声单元内的精采列共用扫描结果。独立逐列实现按一格分组。 */
    default int cellWidth() { return 1; }
    /** 仅供水域粗网提名走廊，不能用于河床认证或落块。 */
    default int estimatedWaterSurface(ColumnSample sample) {
        return sample.waterTopY().orElse(sample.groundTopY());
    }
    ColumnCursor begin(int x, int z, SampleKind kind);
    /** 精采时提供所在 8×8 方格同段所需的列，位号为局部 X + 8 * 局部 Z，零表示未知。 */
    default ColumnCursor beginFine(int x, int z, long mask8x8) { return begin(x, z, SampleKind.REFERENCE); }
    /** 选线按单列索取完整天然证据；不区分稀疏请求的实现沿用正式采样。 */
    default ColumnCursor beginRoute(int x, int z) { return begin(x, z, SampleKind.REFERENCE); }
    WorkState advance(ColumnCursor cursor, int primitiveLimit);
    ColumnSample finish(ColumnCursor cursor);
    /**
     * 释放调用方放弃完成的游标，使有活动列状态的实现能接受后续请求。
     * 无活动状态的实现可沿用默认空操作。
     */
    default void abandon(ColumnCursor cursor) {}
    String fingerprint();
    /** 解析地形夹具可显式支持同步诊断，正式原生采样经异步通道执行。 */
    default boolean supportsSynchronousDiagnostics() { return false; }
    @Override void close();
}
