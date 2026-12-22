package local.plaincraft.greatwall.gametest;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import local.plaincraft.greatwall.compat.biome.GreatWallBiomeWriter;
import local.plaincraft.greatwall.compat.biome.RouteBiomeMask;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 在真实区块与生物群系注册表上直接验证 {@link GreatWallBiomeWriter#paint}。
 * 覆盖相对地表的半开高度带、无可用地表及掩码外列保持原状。
 * 夹具坐标取自测试区块，弧长与世界坐标分别构造。
 * 完整生物群系数据包与注入接线仍需组合环境验证。
 */
public final class BiomeWriterGameTests implements FabricGameTest {
    private static final String H = "a".repeat(64);

    /** 仅在相对地表的半开高度带内涂写群系，深层保留原有身份。 */
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void paintRespectsTheSurfaceRelativeBand(GameTestHelper helper) {
        var chunk = chunk(helper, 1, true);
        int surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE).getHighestTaken(8, 8);
        var identity = identity(helper);
        var mask = mask(helper, chunk, 1, 32);

        int covered = countCoveredColumns(mask, chunk);
        helper.assertTrue(covered > 0, "the fixture mask must cover part of the chunk (covered=" + covered + ")");

        int quartX = QuartPos.fromBlock(chunk.getPos().getMinBlockX() + 8);
        int quartZ = QuartPos.fromBlock(chunk.getPos().getMinBlockZ() + 8);
        Map<Integer, Holder<Biome>> before = readColumn(chunk, quartX, quartZ);

        boolean painted = GreatWallBiomeWriter.paint(chunk, sampler(helper), mask, identity);
        helper.assertTrue(painted, "a chunk with a covered column must report a change");
        // 补建可能再次确认同一计划；没有新写入就不触发客户端区块群系重发。
        helper.assertFalse(GreatWallBiomeWriter.paint(chunk, sampler(helper), mask, identity),
                "repainting the same shape must leave the existing biome data alone");

        int loQuart = QuartPos.fromBlock(surface - GreatWallBiomeWriter.BAND_BELOW);
        int hiQuartExclusive = QuartPos.fromBlock(surface + GreatWallBiomeWriter.BAND_ABOVE - 1) + 1;
        int minQuart = QuartPos.fromBlock(chunk.getMinBuildHeight());
        int maxQuartExclusive = QuartPos.fromBlock(chunk.getMaxBuildHeight() - 1) + 1;
        int inside = 0;
        int below = 0;
        for (int quartY = minQuart; quartY < maxQuartExclusive; quartY++) {
            Holder<Biome> actual = readQuart(chunk, quartX, quartZ, quartY);
            if (quartY >= loQuart && quartY < hiQuartExclusive) {
                helper.assertTrue(actual.equals(identity),
                        "inside the band the identity must be painted at quartY=" + quartY
                                + " (surface=" + surface + ", band=[" + loQuart + "," + hiQuartExclusive + "))");
                inside++;
            } else if (quartY < loQuart) {
                helper.assertTrue(actual.equals(before.get(quartY)),
                        "below the band the original biome must survive at quartY=" + quartY
                                + " (was " + before.get(quartY) + ", now " + actual + ")");
                below++;
            }
        }
        helper.assertTrue(inside > 0, "the band must cover at least one quart cell");
        helper.assertTrue(below > 0, "cells below the band must exist for the survival check to mean anything");
        helper.succeed();
    }

    /** 未设置的高度图返回最低建造高度减一，应作为无可用地表处理。 */
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void paintRefusesWhenNoSurfaceIsUsable(GameTestHelper helper) {
        // 空区块中的高度图条目均未设置。
        var chunk = chunk(helper, 2, false);
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
        helper.assertTrue(chunk.hasPrimedHeightmap(Heightmap.Types.WORLD_SURFACE),
                "the heightmap must be primed, otherwise this tests a different branch");

        var mask = mask(helper, chunk, 2, 32);
        helper.assertTrue(countCoveredColumns(mask, chunk) > 0,
                "the mask must cover the chunk, so a refusal can only come from the heightmap guard");

        boolean painted = GreatWallBiomeWriter.paint(chunk, sampler(helper), mask, identity(helper));
        helper.assertFalse(painted, "a heightmap with no usable surface must not be painted over");
        helper.succeed();
    }

    /**
     * 掩码外的列应保留采样时的群系。
     * 遍历偏移量找到真实的部分覆盖夹具，未找到时显式报告失败。
     */
    @GameTest(template = EMPTY_STRUCTURE, timeoutTicks = 200)
    public void columnsOutsideTheMaskKeepTheirOriginalBiome(GameTestHelper helper) {
        var chunk = chunk(helper, 3, true);
        var identity = identity(helper);

        RouteBiomeMask mask = null;
        List<int[]> excluded = null;
        int scannedFrom = -400;
        int scannedTo = 400;
        int inside = 0;
        for (int offset = scannedFrom; offset <= scannedTo && mask == null; offset += 8) {
            var candidate = mask(helper, chunk, 3, offset);
            var gaps = new ArrayList<int[]>();
            int covered = 0;
            for (int qx = 0; qx < 4; qx++) {
                for (int qz = 0; qz < 4; qz++) {
                    int blockX = chunk.getPos().getMinBlockX() + qx * 4;
                    int blockZ = chunk.getPos().getMinBlockZ() + qz * 4;
                    if (candidate.paintQuart(blockX, blockZ)) covered++;
                    else gaps.add(new int[]{blockX, blockZ});
                }
            }
            if (covered > 0 && covered < 16) {
                mask = candidate;
                excluded = gaps;
                inside = covered;
            }
        }
        helper.assertTrue(mask != null, "no corridor offset in [" + scannedFrom + "," + scannedTo
                + "] produced partial coverage of the chunk; the partial-coverage assertion cannot be"
                + " made meaningful, so it is not asserted");
        helper.assertTrue(!excluded.isEmpty(), "partial coverage must leave excluded columns");
        helper.assertTrue(inside > 0, "partial coverage must also include covered columns");

        // 涂写前保存掩码外列的原始群系，供前后比较。

        var wasExcluded = new HashMap<Integer, Holder<Biome>>();
        for (int[] column : excluded) {
            int quartX = QuartPos.fromBlock(column[0]);
            int quartZ = QuartPos.fromBlock(column[1]);
            for (Map.Entry<Integer, Holder<Biome>> entry : readColumn(chunk, quartX, quartZ).entrySet()) {
                wasExcluded.put(columnKey(quartX, quartZ, entry.getKey()), entry.getValue());
            }
        }

        boolean painted = GreatWallBiomeWriter.paint(chunk, sampler(helper), mask, identity);
        // 同时确认涂写实际发生，避免因整次跳过而得到空泛的保持原状断言。

        helper.assertTrue(painted, "the painter must actually have painted the covered columns; otherwise "
                + "the unchanged-column assertion below cannot distinguish correct behaviour from doing nothing");

        for (int[] column : excluded) {
            int quartX = QuartPos.fromBlock(column[0]);
            int quartZ = QuartPos.fromBlock(column[1]);
            for (int index = 0; index < chunk.getSections().length; index++) {
                LevelChunkSection section = chunk.getSections()[index];
                if (section == null) continue;
                int base = QuartPos.fromSection(chunk.getMinSection() + index);
                for (int local = 0; local < 4; local++) {
                    Holder<Biome> actual = section.getBiomes()
                            .get(QuartPos.quartLocal(quartX), local, QuartPos.quartLocal(quartZ));
                    Holder<Biome> original = wasExcluded.get(columnKey(quartX, quartZ, base + local));
                    helper.assertTrue(original != null,
                            "the pre-paint snapshot must cover quart (" + column[0] + "," + (base + local)
                                    + "," + column[1] + "), otherwise the comparison is vacuous");
                    helper.assertTrue(actual.equals(original),
                            "a column the mask excludes must keep its biome, but quart ("
                                    + column[0] + "," + (base + local) + "," + column[1] + ") changed from "
                                    + original + " to " + actual);
                }
            }
        }
        helper.succeed();
    }

    /** 将四分之一格坐标编码为前后对照表的键。 */
    private static int columnKey(int quartX, int quartZ, int quartY) {
        return (quartX * 31 + quartZ) * 31 + quartY;
    }

    // -------------------------------------------------------------------------------------------

    private static int countCoveredColumns(RouteBiomeMask mask, ProtoChunk chunk) {
        int covered = 0;
        for (int qx = 0; qx < 4; qx++) {
            for (int qz = 0; qz < 4; qz++) {
                if (mask.paintQuart(chunk.getPos().getMinBlockX() + qx * 4,
                        chunk.getPos().getMinBlockZ() + qz * 4)) covered++;
            }
        }
        return covered;
    }

    /** 在测试区块内铺设石层并初始化地表高度图，匹配生产装饰前的输入。 */
    private static ProtoChunk chunk(GameTestHelper helper, long seed, boolean withSurface) {
        ServerLevel level = helper.getLevel();
        BlockPos origin = helper.absolutePos(new BlockPos(0, 0, 0));
        var pos = new ChunkPos(origin.getX() >> 4, origin.getZ() >> 4);
        Registry<Biome> biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        var chunk = new ProtoChunk(pos, UpgradeData.EMPTY, level, biomes, null);
        chunk.setPersistedStatus(ChunkStatus.FEATURES);
        // 默认调色板可能已是 plains，显式换成沙漠才能证明测试真的改写了群系。
        var original = biomes.getHolderOrThrow(net.minecraft.world.level.biome.Biomes.DESERT);
        chunk.fillBiomesFromNoise((x, y, z, noise) -> original, sampler(helper));
        if (!withSurface) return chunk;

        int surfaceY = level.getMinBuildHeight() + 96;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                chunk.setBlockState(new BlockPos(pos.getMinBlockX() + x, surfaceY - 1, pos.getMinBlockZ() + z),
                        Blocks.STONE.defaultBlockState(), false);
            }
        }
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE));
        return chunk;
    }

    private static RouteBiomeMask mask(GameTestHelper helper, ProtoChunk chunk, long seed, int corridorEndOffset) {
        var pos = chunk.getPos();
        return RouteBiomeMask.compile(
                new RouteBiomeMask.MaskKey(UUID.nameUUIDFromBytes(new byte[]{(byte) seed}), "minecraft:overworld",
                        H, 1L, pos.x, pos.z),
                plans(pos, corridorEndOffset), 4, pos.getMinBlockX(), pos.getMinBlockZ());
    }

    /** 沿区块横轴构造走廊及归属计划，弧长从零递增，位置跟随实际区块。 */
    private static PlanWindow plans(ChunkPos pos, int corridorEndOffset) {
        int minBlockX = pos.getMinBlockX();
        int centreZ = pos.getMinBlockZ() + 8;
        int eastEnd = minBlockX + corridorEndOffset;
        int westEnd = eastEnd - 64;
        long stepQ8 = 256L;
        int count = 64;
        var stations = new ArrayList<Station>();
        for (int i = 0; i <= count; i++) {
            stations.add(new Station((long) i * stepQ8,
                    new Point2q(((long) westEnd + i) * 256L, (long) centreZ * 256L), 84, 0));
        }
        long endArc = count * stepQ8;
        var start = new Boundary(0, new Point2q((long) westEnd * 256L, (long) centreZ * 256L), 84, H);
        var end = new Boundary(1, new Point2q((long) eastEnd * 256L, (long) centreZ * 256L), 84, H);
        var geometry = new SegmentGeometry(new SegmentKey(H, "minecraft:overworld", 0),
                List.of(start.point(), end.point()),
                List.of(0L, endArc), List.of(),
                Optional.of(new Terminal(0, endArc, TerminalKind.WORLD_LIMIT)), start, end, 0, 0, H);
        return new PlanWindow(List.of(new SegmentPlan(geometry,
                new PrefixSummary(0, 0, Optional.empty(), H),
                new StationTable(stations, List.of(), H), List.of(), H)));
    }

    private static Holder<Biome> identity(GameTestHelper helper) {
        return helper.getLevel().registryAccess().registryOrThrow(Registries.BIOME)
                .getHolderOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
    }

    private static net.minecraft.world.level.biome.Climate.Sampler sampler(GameTestHelper helper) {
        return helper.getLevel().getChunkSource().randomState().sampler();
    }

    /** 按绝对四分之一格高度定位节，再用节内零至三的坐标读取群系。 */
    private static Holder<Biome> readQuart(ProtoChunk chunk, int quartX, int quartZ, int quartY) {
        for (int index = 0; index < chunk.getSections().length; index++) {
            LevelChunkSection section = chunk.getSections()[index];
            if (section == null) continue;
            int local = quartY - QuartPos.fromSection(chunk.getMinSection() + index);
            if (local < 0 || local > 3) continue;
            return section.getBiomes().get(QuartPos.quartLocal(quartX), local, QuartPos.quartLocal(quartZ));
        }
        throw new IllegalStateException("no section covers quartY=" + quartY);
    }

    /** 涂写前的群系快照，以绝对四分之一格高度为键。 */
    private static Map<Integer, Holder<Biome>> readColumn(ProtoChunk chunk, int quartX, int quartZ) {
        var out = new HashMap<Integer, Holder<Biome>>();
        for (int index = 0; index < chunk.getSections().length; index++) {
            LevelChunkSection section = chunk.getSections()[index];
            if (section == null) continue;
            int base = QuartPos.fromSection(chunk.getMinSection() + index);
            for (int local = 0; local < 4; local++) {
                out.put(base + local,
                        section.getBiomes().get(QuartPos.quartLocal(quartX), local, QuartPos.quartLocal(quartZ)));
            }
        }
        return out;
    }
}
