package local.plaincraft.greatwall.compat.road;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import local.plaincraft.greatwall.generation.WallPlanSupport;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 按独立逐体素发布结果对拍，覆盖负坐标、四个字、重叠计划和纯空气列。 */
class WallRoadBatchTest {
    private static final String HASH = "0".repeat(64);
    @AfterEach void reset() { WallRoadGuard.clear(); }

    @Test void batchMatchesEveryExactAndPaddedAnswer() {
        var random = new Random(9128);
        var voxels = new ArrayList<VoxelIntent>();
        for (int i = 0; i < 5000; i++) {
            int x = random.nextInt(64) - 32, z = random.nextInt(64) - 32;
            voxels.add(voxel(x, i % 64, z, i % 2 == 0 ? IntentKind.OWNED_VOID : IntentKind.SOLID));
        }
        boolean[] expected = answers(voxels, true);
        WallRoadGuard.clear();
        var distinct = new HashSet<Long>();
        for (var v : voxels) distinct.add(((long) v.pos().x() << 32) ^ (v.pos().z() & 0xffffffffL));
        assertEquals(distinct.size(), WallPlanSupport.publishPlannedColumns(plan(voxels)));
        assertArrayEquals(expected, answers(voxels, false));
        assertEquals(distinct.size(), WallPlanSupport.publishPlannedColumns(plan(voxels)), "重复发布计数口径不依赖全局已有位");
        WallRoadGuard.clear();
        WallPlanSupport.markPlannedColumns(plan(voxels));
        assertArrayEquals(expected, answers(voxels, false), "clear后不能合并到脱离当前世界的旧数组");
    }

    @Test void ownerChunkMaskKeepsSparseNegativeColumnsAndDeduplicatesLayers() {
        var voxels = new ArrayList<VoxelIntent>();
        var owner = new ChunkKey("minecraft:overworld", -3, 1);
        for (int y = -60; y < -20; y++) {
            voxels.add(voxel(-48, y, 16, IntentKind.SOLID));
            voxels.add(voxel(-38, y, 21, IntentKind.OWNED_VOID));
            voxels.add(voxel(-33, y, 31, IntentKind.SOLID));
        }
        // 120 个体素只占三列，低位、跨字和最后一位都必须被标记。
        assertEquals(3, WallPlanSupport.publishPlannedColumns(plan(owner, voxels)));
        assertEquals(1, WallRoadGuard.markedChunks());
        assertEquals(3, WallRoadGuard.markedColumnsIn(-3, 1));
        assertTrue(WallRoadGuard.isMarked(-48, 16));
        assertTrue(WallRoadGuard.isMarked(-38, 21));
        assertTrue(WallRoadGuard.isMarked(-33, 31));
        assertFalse(WallRoadGuard.isMarked(-39, 21));
        assertFalse(WallRoadGuard.isMarked(16, -48));
    }

    @Test void pureAirAndEveryWordAreRetained() {
        var voxels = new ArrayList<VoxelIntent>();
        for (int z = -16; z < 0; z++) for (int x = -16; x < 0; x++)
            voxels.add(voxel(x, 2, z, IntentKind.OWNED_VOID));
        assertEquals(256, WallPlanSupport.publishPlannedColumns(plan(voxels)));
        assertEquals(256, WallRoadGuard.markedColumnsIn(-1, -1));
        assertFalse(WallRoadGuard.isMarked(0, 0));
        assertEquals(0, WallPlanSupport.publishPlannedColumns(plan(List.of())));
        WallRoadGuard.markChunk(100, 100, 0, 0, 0, 0);
        assertEquals(1, WallRoadGuard.markedChunks(), "空批次不能制造保护区块");
    }

    @Test void structureProtectionReceivesActualOwnerAndSpillColumnsInTheSamePublish() {
        var guard = new local.plaincraft.greatwall.generation.StructurePlacementGuard();
        var voxels = List.of(voxel(-48, 20, 16, IntentKind.SOLID),
                voxel(80, 40, 100, IntentKind.OWNED_VOID));
        assertEquals(2, WallPlanSupport.publishPlannedColumns(plan(voxels), guard));
        assertTrue(guard.intersects(new Bounds(-64, 0, 16, -63, 100, 17)));
        assertTrue(guard.intersects(new Bounds(96, 0, 100, 97, 100, 101)));
        assertFalse(guard.intersects(new Bounds(97, 0, 100, 98, 100, 101)));
        assertFalse(guard.intersects(new Bounds(0, 0, 0, 1, 100, 1)));
    }

    @Test void plannedHeightsKeepWallBodyAndOwnedAirButAllowSeparatedLayers() {
        var voxels = List.of(voxel(15, 70, -1, IntentKind.SOLID),
                voxel(15, 77, -1, IntentKind.OWNED_VOID));
        WallPlanSupport.publishPlannedColumns(plan(voxels));
        assertTrue(WallRoadGuard.blocks(16, 66, -1), "墙脚余量跨区块仍受保护");
        assertTrue(WallRoadGuard.blocks(16, 81, -1), "自有净空上方余量仍受保护");
        assertFalse(WallRoadGuard.blocks(16, 65, -1), "更低的隧道可继续验算自身覆土");
        assertFalse(WallRoadGuard.blocks(16, 82, -1), "高架桥可继续验算自身支撑与净空");
        assertTrue(WallRoadGuard.coarseMayAffect(4, -1));
        assertFalse(WallRoadGuard.blocks(4, 73, -1), "整块粗筛命中不等于该列占用");
        assertTrue(WallRoadGuard.blocksExact(15, 77, -1));
        assertFalse(WallRoadGuard.blocksExact(15, 78, -1));
    }

    @Test void republishingAndActualWritesPreserveBoundedHeights() {
        var input = plan(List.of(voxel(1, 100, 1, IntentKind.SOLID)));
        WallPlanSupport.publishPlannedColumns(input);
        WallPlanSupport.publishPlannedColumns(input);
        WallRoadGuard.markColumn(1, 100, 1);
        assertFalse(WallRoadGuard.blocks(1, 80, 1));
        WallRoadGuard.markColumn(1, 110, 1);
        assertTrue(WallRoadGuard.blocks(1, 114, 1));
        WallRoadGuard.clear();
        assertFalse(WallRoadGuard.blocks(1, 110, 1));
        WallPlanSupport.publishPlannedColumns(input);
        assertFalse(WallRoadGuard.blocks(1, 114, 1), "新会话不能沿用上一轮高度");
    }

    @Test void spillChunksAndOverlappingPlansRetainEveryHeight() {
        var input = plan(List.of(voxel(-17, -50, 16, IntentKind.SOLID),
                voxel(-17, -40, 16, IntentKind.OWNED_VOID)));
        WallPlanSupport.publishPlannedColumns(input);
        WallPlanSupport.publishPlannedColumns(plan(List.of(voxel(-17, -30, 16, IntentKind.SOLID))));
        assertTrue(WallRoadGuard.blocks(-17, -54, 16));
        assertTrue(WallRoadGuard.blocks(-17, -26, 16));
        assertFalse(WallRoadGuard.blocks(-17, -55, 16));
        assertFalse(WallRoadGuard.blocks(-17, -25, 16));
    }

    @Test void unknownHeightColumnsRemainProtectedAlongsideKnownPlans() {
        WallRoadGuard.markColumn(1, 1);
        WallPlanSupport.publishPlannedColumns(plan(List.of(voxel(1, 100, 1, IntentKind.SOLID))));
        assertTrue(WallRoadGuard.blocks(1, -100, 1));
        WallRoadGuard.clear();
        WallPlanSupport.publishPlannedColumns(plan(List.of(voxel(1, 100, 1, IntentKind.SOLID))));
        WallRoadGuard.markColumn(1, 1);
        assertTrue(WallRoadGuard.blocks(1, -100, 1));
    }

    @Test void heightPaddingDoesNotOverflowAtIntegerBounds() {
        WallRoadGuard.markColumn(0, Integer.MIN_VALUE, 0);
        WallRoadGuard.markColumn(16, Integer.MAX_VALUE, 0);
        assertTrue(WallRoadGuard.blocks(0, Integer.MIN_VALUE + 4, 0));
        assertFalse(WallRoadGuard.blocks(0, Integer.MAX_VALUE, 0));
        assertTrue(WallRoadGuard.blocks(16, Integer.MAX_VALUE - 4, 0));
        assertFalse(WallRoadGuard.blocks(16, Integer.MIN_VALUE, 0));
    }

    @Test void volumeQueryMatchesEveryPointQueryAndRejectsSameChunkFalseHits() {
        WallRoadGuard.markColumn(15, 70, -1);
        WallRoadGuard.markColumn(-17, -40, 16);
        WallRoadGuard.markColumn(40, 40);
        WallRoadGuard.publishRect(60, 60, 62, 62);
        assertTrue(WallRoadGuard.coarseMayAffect(4, -1));
        assertFalse(WallRoadGuard.blocksVolume(4, 68, -1, 8, 72, -1),
                "同区块另一侧没有实际保护列时，模板不得被粗筛误挡");
        assertTrue(WallRoadGuard.blocksVolume(17, 66, -1, 18, 74, -1),
                "真实列的水平与竖直保护余量应纳入相交");
        assertFalse(WallRoadGuard.blocks(17, 75, -1), "逐点查询在墙体竖直余量外应放行");
        assertFalse(WallRoadGuard.blocksVolume(17, 75, -1, 18, 76, -1),
                "超出真实高度与竖直余量后应允许模板通过");
        assertTrue(WallRoadGuard.blocksVolume(42, -100, 40, 43, 100, 40),
                "缺少高度的展示标记继续保护整列");
        assertTrue(WallRoadGuard.blocksVolume(64, -100, 62, 64, -90, 62),
                "展示矩形继续保护其水平范围及两格余量");

        var random = new Random(31857);
        for (int trial = 0; trial < 250; trial++) {
            int minX = random.nextInt(100) - 30;
            int minY = random.nextInt(180) - 90;
            int minZ = random.nextInt(100) - 30;
            int maxX = minX + random.nextInt(5);
            int maxY = minY + random.nextInt(5);
            int maxZ = minZ + random.nextInt(5);
            boolean expected = false;
            for (int x = minX; x <= maxX && !expected; x++)
                for (int y = minY; y <= maxY && !expected; y++)
                    for (int z = minZ; z <= maxZ && !expected; z++)
                        expected = WallRoadGuard.blocks(x, y, z);
            assertEquals(expected, WallRoadGuard.blocksVolume(minX, minY, minZ, maxX, maxY, maxZ),
                    "三维包围盒查询须与逐点保护完全一致");
        }
    }

    private static boolean[] answers(List<VoxelIntent> voxels, boolean publish) {
        if (publish) {
            WallRoadGuard.clear();
            for (var v : voxels) WallRoadGuard.markColumn(v.pos().x(), v.pos().y(), v.pos().z());
        }
        var result = new boolean[68 * 68 * 3]; int i = 0;
        for (int x = -34; x < 34; x++) for (int z = -34; z < 34; z++) {
            result[i++] = WallRoadGuard.isMarked(x, z);
            result[i++] = WallRoadGuard.blocks(x, 0, z);
            result[i++] = WallRoadGuard.coarseMayAffect(x, z);
        }
        return result;
    }
    private static VoxelIntent voxel(int x, int y, int z, IntentKind kind) {
        return new VoxelIntent(new Point3i(x,y,z), kind, kind == IntentKind.OWNED_VOID ? Part.AIR : Part.CORE,
                new BlockSpec(kind == IntentKind.OWNED_VOID ? "minecraft:air" : "minecraft:stone", Map.of()),
                new SiteId("wall", SiteKind.WALL, 0), 100, true, false);
    }
    private static ChunkWritePlan plan(List<VoxelIntent> voxels) {
        return plan(new ChunkKey("minecraft:overworld", 0, 0), voxels);
    }
    private static ChunkWritePlan plan(ChunkKey owner, List<VoxelIntent> voxels) {
        return new ChunkWritePlan(owner, HASH, HASH, voxels, List.of(), List.of(), List.of(), List.of(), List.of(), HASH);
    }
}
