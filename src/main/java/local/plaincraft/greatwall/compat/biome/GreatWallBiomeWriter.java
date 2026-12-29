package local.plaincraft.greatwall.compat.biome;

import java.util.List;
import java.util.Objects;
import local.plaincraft.greatwall.component.BuildingLandmarks;
import local.plaincraft.greatwall.compat.biome.GreatWallBiomeRuntime.BuildingPaint;
import local.plaincraft.greatwall.compat.biome.GreatWallBiomeRuntime.BuildingZone;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;

/**
 * 写入归属区块自身的长城群系数组，使用已编译的水平掩码和现有地表高度图。
 * 每个四格群系列按中心地表 H 选择 [H - 8, H + 32) 高度带，再扩展到相交的四格高度单元。
 * 没有可用地表高度时保留原群系；只写当前区块已有截面。
 */
public final class GreatWallBiomeWriter {
    /** 群系高度带向地表下方延伸的格数。 */
    public static final int BAND_BELOW = 8;
    /** 群系高度带向地表上方延伸的格数。 */
    public static final int BAND_ABOVE = 32;

    private GreatWallBiomeWriter() {}

    /** 将走廊群系写入一个归属区块；至少一个截面实际重写时返回 true。 */
    public static boolean paint(ChunkAccess chunk, Climate.Sampler sampler, RouteBiomeMask mask,
                                Holder<Biome> identity) {
        return paint(chunk, sampler, mask, identity, BuildingPaint.UNPUBLISHED, SanctuaryAvoidance.none());
    }

    public static boolean paint(ChunkAccess chunk, Climate.Sampler sampler, RouteBiomeMask mask,
                                GreatWallBiomeRuntime runtime) {
        return paint(chunk, sampler, mask, runtime.requireIdentity(), runtime.buildingPaint(mask.key()),
                runtime.sanctuaries());
    }

    private static boolean paint(ChunkAccess chunk, Climate.Sampler sampler, RouteBiomeMask mask,
                                 Holder<Biome> identity, BuildingPaint buildings, SanctuaryAvoidance sanctuaries) {
        Objects.requireNonNull(chunk, "chunk");
        Objects.requireNonNull(sampler, "sampler");
        Objects.requireNonNull(mask, "mask");
        Objects.requireNonNull(identity, "identity");

        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        int minY = chunk.getMinBuildHeight();
        int maxY = chunk.getMaxBuildHeight();

        // 为区块内 4×4 个群系列分别记录四格高度带。
        var columns = new Column[16];
        boolean checkSanctuaries = sanctuaries.intersects(minX, minZ, minX + 16, minZ + 16);
        int protectedColumns = 0;
        boolean any = false;
        for (int localQuartZ = 0; localQuartZ < 4; localQuartZ++) {
            for (int localQuartX = 0; localQuartX < 4; localQuartX++) {
                int blockX = minX + localQuartX * 4;
                int blockZ = minZ + localQuartZ * 4;
                int index = localQuartX + localQuartZ * 4;
                // 群系以四格为最小写入单元。接触圆边的整列也要保留原值，包括楼体覆盖与撤楼恢复。
                if (checkSanctuaries && sanctuaries.intersects(blockX, blockZ, blockX + 4, blockZ + 4)) {
                    protectedColumns |= 1 << index;
                    continue;
                }
                if (!mask.paintQuart(blockX, blockZ)) { columns[index] = null; continue; }
                columns[index] = band(surfaceHeight(chunk, blockX, blockZ), minY, maxY);
                any |= columns[index] != null;
            }
        }
        if (protectedColumns == 0xffff || !any && buildings.natural() == null) return false;

        int quartX = QuartPos.fromBlock(minX);
        int quartZ = QuartPos.fromBlock(minZ);
        var sections = chunk.getSections();
        boolean changed = false;
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            var section = sections[sectionIndex];
            // 空气层也保存群系，玩家站在墙顶时通常正好在这样的截面里。
            if (section == null) continue;
            int quartY = QuartPos.fromSection(chunk.getMinSection() + sectionIndex);
            changed |= paintSection(section, sampler, columns, identity, quartX, quartY, quartZ, buildings,
                    protectedColumns);
        }
        if (changed) chunk.setUnsaved(true);
        return changed;
    }

    static boolean paintSection(LevelChunkSection section, Climate.Sampler sampler, Column[] columns,
            Holder<Biome> identity, int quartX, int quartY, int quartZ) {
        return paintSection(section, sampler, columns, identity, quartX, quartY, quartZ, BuildingPaint.UNPUBLISHED, 0);
    }

    static boolean paintSection(LevelChunkSection section, Climate.Sampler sampler, Column[] columns,
            Holder<Biome> identity, int quartX, int quartY, int quartZ, BuildingPaint buildings, int protectedColumns) {
        PalettedContainerRO<Holder<Biome>> original = section.getBiomes();
        var overlay = overlay(buildings.zones(), quartX, quartY, quartZ);
        // 存档中旧楼顶可能已离开新楼体和地表带。先查调色板，普通截面仍只走高度带。
        boolean revisit = original.maybeHas(GreatWallBiomeWriter::isBuilding);
        boolean pending = revisit && buildings.natural() == null;
        boolean differs = false;
        for (int index = 0; index < columns.length && !differs; index++) {
            if ((protectedColumns & (1 << index)) != 0) continue;
            var column = columns[index];
            if (!revisit && overlay == null && (column == null || column.maxQuartYExclusive() <= quartY
                    || column.minQuartY() >= quartY + 4)) continue;
            for (int dy = 0; dy < 4; dy++) {
                var target = target(columns, identity, overlay, index, quartY + dy);
                var existing = original.get(index % 4, dy, index / 4);
                if (pending && isBuilding(existing)) continue;
                if (target != null ? !target.equals(existing) : revisit && isBuilding(existing)) {
                    differs = true;
                    break;
                }
            }
        }
        // 补建重读完成章时会再走这里；没有变化就不重建调色板，也不发给客户端。
        if (!differs) return false;
        section.fillBiomesFromNoise((x, y, z, ignored) -> {
            int localX = QuartPos.quartLocal(x), localZ = QuartPos.quartLocal(z);
            int index = localX + localZ * 4;
            if ((protectedColumns & (1 << index)) != 0)
                return original.get(localX, QuartPos.quartLocal(y), localZ);
            var target = target(columns, identity, overlay, index, y);
            if (target != null && !pending) return target;
            var existing = original.get(localX, QuartPos.quartLocal(y), localZ);
            if (pending && isBuilding(existing)) return existing;
            if (target != null) return target;
            if (revisit && isBuilding(existing)) return buildings.natural().getNoiseBiome(x, y, z, sampler);
            return existing;
        }, sampler, quartX, quartY, quartZ);
        return true;
    }

    private static Holder<Biome> target(Column[] columns, Holder<Biome> identity, Holder<Biome>[] overlay,
            int index, int y) {
        if (overlay != null) {
            var building = overlay[index + 16 * QuartPos.quartLocal(y)];
            if (building != null) return building;
        }
        var column = columns[index];
        return column != null && y >= column.minQuartY() && y < column.maxQuartYExclusive() ? identity : null;
    }

    /** 只在实际楼层所在截面分配覆盖表。四格单元中心落在楼内才算到访，屋顶可高于墙线高度带。 */
    @SuppressWarnings("unchecked")
    private static Holder<Biome>[] overlay(List<BuildingZone> zones, int qx, int qy, int qz) {
        Holder<Biome>[] result = null;
        for (var zone : zones) {
            var b = zone.bounds();
            int y0 = Math.max(qy, QuartPos.fromBlock(b.minY() + 1));
            int y1 = Math.min(qy + 4, QuartPos.fromBlock(b.maxYExclusive() + 1));
            if (y1 <= y0) continue;
            int x0 = Math.max(qx, QuartPos.fromBlock(b.minX() + 1));
            int x1 = Math.min(qx + 4, QuartPos.fromBlock(b.maxXExclusive() + 1));
            int z0 = Math.max(qz, QuartPos.fromBlock(b.minZ() + 1));
            int z1 = Math.min(qz + 4, QuartPos.fromBlock(b.maxZExclusive() + 1));
            if (x1 <= x0 || z1 <= z0) continue;
            if (result == null) result = (Holder<Biome>[]) new Holder<?>[64];
            for (int y = y0; y < y1; y++) for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++)
                result[x - qx + (z - qz) * 4 + (y - qy) * 16] = zone.biome();
        }
        return result;
    }

    /**
     * 读取已存在高度图中四格列中心的最高占用方块 Y。
     * 高度图未初始化或该列为空时返回 NO_SURFACE，避免在此额外初始化高度图。
     */
    static int surfaceHeight(ChunkAccess chunk, int blockX, int blockZ) {
        if (!chunk.hasPrimedHeightmap(SURFACE_HEIGHTMAP)) return NO_SURFACE;
        var heightmap = chunk.getOrCreateHeightmapUnprimed(SURFACE_HEIGHTMAP);
        // 所有消费者都取所在四格列的中心，负坐标也不能改取建筑自身脚下。
        int localX = ((blockX & 15) >> 2) * 4 + 2;
        int localZ = ((blockZ & 15) >> 2) * 4 + 2;
        int highest = heightmap.getHighestTaken(localX, localZ);
        // 未设置的条目返回维度下界减一，按缺少地表处理。
        return highest < chunk.getMinBuildHeight() ? NO_SURFACE : highest;
    }

    /** 计算实际四格涂写高度带，缺少地表时保持原群系。 */
    private static Column band(int surface, int minY, int maxY) {
        if (surface == NO_SURFACE) return null;
        long lo = Math.max((long) minY, (long) surface - BAND_BELOW);
        long hi = Math.min((long) maxY, (long) surface + BAND_ABOVE);
        if (hi <= lo) return null;
        return new Column(QuartPos.fromBlock((int) lo), QuartPos.fromBlock((int) (hi - 1)) + 1);
    }

    /** 只读实际群系数组，结构保护不能因墙顶或建筑改变高度图而重新猜测旧涂写范围。 */
    public static boolean intersectsPaintedBiome(ChunkAccess chunk, int blockX, int blockZ,
            int minY, int maxYExclusive, Holder<Biome> identity) {
        int low = Math.max(minY, chunk.getMinBuildHeight());
        int high = Math.min(maxYExclusive, chunk.getMaxBuildHeight());
        if (low >= high) return false;
        int quartX = QuartPos.fromBlock(blockX), quartZ = QuartPos.fromBlock(blockZ);
        int last = QuartPos.fromBlock(high - 1);
        for (int quartY = QuartPos.fromBlock(low); quartY <= last; quartY++) {
            var actual = chunk.getNoiseBiome(quartX, quartY, quartZ);
            if (identity.equals(actual) || isBuilding(actual)) return true;
        }
        return false;
    }

    private static boolean isBuilding(Holder<Biome> biome) {
        return biome.unwrapKey().filter(key ->
                key.location().getNamespace().equals(GreatWallBiomeRuntime.BIOME_ID.getNamespace())
                && BuildingLandmarks.names().contains(key.location().getPath())).isPresent();
    }

    /** 无可用地表高度的哨兵值。 */
    private static final int NO_SURFACE = Integer.MIN_VALUE;
    /** 使用装饰入口前已准备的 WORLD_SURFACE，读取洞穴雕刻后的现有地形。 */
    private static final net.minecraft.world.level.levelgen.Heightmap.Types SURFACE_HEIGHTMAP =
            net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE;

    /** 归属区块内一个群系列的四格高度半开区间。 */
    record Column(int minQuartY, int maxQuartYExclusive) {
        Column {
            if (maxQuartYExclusive <= minQuartY) {
                throw new WallFailure(FailureCode.INVALID_RESOURCE, "empty biome paint band");
            }
        }

    }
}
