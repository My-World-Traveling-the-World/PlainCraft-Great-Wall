package local.plaincraft.greatwall.generation;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.GreatWallMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/** 门楼展台按占地地表中位数落位，仅向下补齐模板底层已有方块的列，保留门洞。 */
public final class GateStamp {
    private static final String RESOURCE = "/assets/plaincraft-great-wall/templates/gate.csv";
    /** 导出模板的水平占地尺寸，单位为格。 */
    public static final int WIDTH = 145;
    /** 模板局部高度范围为 y=0..41。 */
    public static final int HEIGHT = 42;
    public static final int DEPTH = 32;
    /** 模板内墙带为 z=15..25，门洞中心为 x=72。 */
    private static final int CENTRE_X = 72;
    private static final int CENTRE_Z = 19;

    private static List<int[]> coords;
    private static List<BlockState> states;
    /** 每列模板最低层，下标为 x * DEPTH + z，空列记为 -1。 */
    private static int[] columnBottom;
    /** 每列模板最低方块的状态。 */
    private static BlockState[] columnBottomState;
    /** 模板全局底层与地基材质，用于统一底层高程的填充。 */
    private static int bottomLayerY = Integer.MAX_VALUE;
    private static BlockState bottomLayerState;
    /** 最底层各材质出现次数：地基材质取“最多的那个且排除光源方块”，见 {@link FoundationMaterial}。 */
    private static final java.util.Map<BlockState, Integer> bottomLayerCounts = new java.util.HashMap<>();
    /** 模型写入前逐列采集的 WORLD_SURFACE 高度。 */
    private static int[] groundSurface;
    private static boolean loaded;
    private static boolean finished;
    private static boolean autoGround = true;
    private static boolean filling;
    private static int originX, originY, originZ;
    private static int cursor;
    private static long[] ticket;
    private static int fillX, fillZ;
    private static int filled;

    private GateStamp() {
    }

    /** 将门楼水平中心置于给定坐标，按占地地表中位数确定底层。 */
    public static void start(int centreX, int centreZ) {
        originX = centreX - CENTRE_X;
        originZ = centreZ - CENTRE_Z;
        local.plaincraft.greatwall.generation.ShowcaseGate.expect();
        ShowcaseLayout.add("gate", originX, originZ, originX + WIDTH - 1, originZ + DEPTH - 1);
        local.plaincraft.greatwall.compat.road.WallRoadGuard.publishRect(originX, originZ, originX + WIDTH - 1, originZ + DEPTH - 1);
        originY = 0;
        autoGround = true;
        filling = false;
        cursor = 0;
        fillX = 0;
        fillZ = 0;
        filled = 0;
        finished = false;
        if (ticket != null) ChunkHold.releaseEverywhere(ticket);
        ticket = null;
        load();
    }

    /** 释放原世界票据，并清除模板与状态引用。 */
    public static void reset(ServerLevel level) {
        if (ticket != null) {
            ChunkHold.release(level, ticket);
            ticket = null;
        }
        finished = true;
        filling = false;
        loaded = false;
        coords = null;
        states = null;
        columnBottom = null;
        columnBottomState = null;
        bottomLayerY = Integer.MAX_VALUE;
        bottomLayerState = null;
        bottomLayerCounts.clear();
        groundSurface = null;
    }

    public static void tick(ServerLevel level) {
        if (finished || !loaded || coords == null || coords.isEmpty()) return;
        if (ticket == null) ticket = ChunkHold.hold(level, originX, originZ, originX + (WIDTH) - 1, originZ + (DEPTH) - 1);
        if (autoGround && !settleOnGround(level)) return;
        if (!filling) {
            int budget = 4000;
            while (cursor < coords.size() && budget-- > 0) {
                int[] p = coords.get(cursor);
                level.setBlock(new BlockPos(originX + p[0], originY + p[1], originZ + p[2]),
                        states.get(cursor), StampWrite.flags(states.get(cursor)));
                local.plaincraft.greatwall.compat.road.WallRoadGuard.markColumn(originX + p[0], originZ + p[2]);
                cursor++;
            }
            if (cursor >= coords.size()) {
                GreatWallMod.LOGGER.info("[GreatWall:wonder] GATE_STAMPED blocks={} origin=({},{},{})",
                        coords.size(), originX, originY, originZ);
                local.plaincraft.greatwall.generation.StampVerify.verify(level, "gate.csv", originX, originY, originZ, coords, states);
                // 方块实体（箱子战利品表 / 书架塞书 / 吊牌文字）必须在方块全部放完之后回填；
                // 将模板坐标和状态交给容器兜底规则，补齐显式表未列出的容器。
                local.plaincraft.greatwall.generation.GateBlockEntities.apply(level, originX, originY, originZ, coords, states);
                filling = true;
            }
            return;
        }
        // 将模板底层已有方块的列向下接到采样地表。
        int budget = 2000;
        while (budget-- > 0) {
            if (fillX >= WIDTH) {
                finished = true;

                local.plaincraft.greatwall.generation.ShowcaseGate.done();
                ChunkHold.release(level, ticket);
                ticket = null;
                GreatWallMod.LOGGER.info("[GreatWall:wonder] GATE_FOOTED columns={} originY={}", filled, originY);
                return;
            }
            int bottom = columnBottom[fillX * DEPTH + fillZ];
            // 仅填模板全局底层有方块的列，保留门洞等空列。
            boolean footed = bottom >= 0 && bottom == bottomLayerY;
            if (footed && bottomLayerY != Integer.MAX_VALUE) {
                BlockState fillState = bottomLayerState;
                if (fillState == null) fillState = Blocks.STONE.defaultBlockState();
                int x = originX + fillX;
                int z = originZ + fillZ;
                LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) return;                       // 区块未就绪时等待后续刻。
                int surface = groundSurface != null
                        ? groundSurface[fillX * DEPTH + fillZ]
                        : chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
                for (int y = originY + bottomLayerY - 1; y > surface - 1; y--) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (level.getBlockState(pos).isAir()) {
                        level.setBlock(pos, fillState, 2);
                        local.plaincraft.greatwall.compat.road.WallRoadGuard.markColumn(pos.getX(), pos.getZ());
                        filled++;
                    }
                }
            }
            if (++fillZ >= DEPTH) {
                fillZ = 0;
                fillX++;
            }
        }
    }

    /** 以占地地表中位数设置模板底层，并保存同批逐列高度供地基填充。 */
    private static boolean settleOnGround(ServerLevel level) {
        if (groundSurface == null || groundSurface.length != WIDTH * DEPTH) {
            groundSurface = new int[WIDTH * DEPTH];
        }
        int ground = GroundLevel.fill(level, originX, originZ, WIDTH, DEPTH, groundSurface);
        if (ground == GroundLevel.MISSING) return false;
        originY = ground;
        autoGround = false;
        GreatWallMod.LOGGER.info("[GreatWall:wonder] GATE_GROUND median={} (模板最底层 y=0 坐在该层)", ground);
        return true;
    }

    /** 删除已盖门楼，将 originY 下移给定格数，再重新铺设模型与地基。 */
    public static int lowerBy(ServerLevel level, int blocks) {
        if (level == null || coords == null || coords.isEmpty()) return 0;
        if (blocks <= 0) return 0;
        for (int i = 0; i < coords.size(); i++) {
            int[] p = coords.get(i);
            level.setBlock(new BlockPos(originX + p[0], originY + p[1], originZ + p[2]),
                    Blocks.AIR.defaultBlockState(), 2);
        }
        originY -= blocks;
        cursor = 0;
        finished = false;
        filling = false;
        fillX = 0;
        fillZ = 0;
        filled = 0;
        autoGround = false;
        local.plaincraft.greatwall.generation.ShowcaseGate.expect();
        GreatWallMod.LOGGER.info("[GreatWall:wonder] GATE_LOWERED blocks={} newOriginY={}", blocks, originY);
        return blocks;
    }

    public static boolean finished() {
        return finished;
    }

    private static void load() {
        if (loaded) return;
        loaded = true;
        coords = new ArrayList<>();
        states = new ArrayList<>();
        columnBottom = new int[WIDTH * DEPTH];
        columnBottomState = new BlockState[WIDTH * DEPTH];
        bottomLayerY = Integer.MAX_VALUE;
        bottomLayerState = null;
        bottomLayerCounts.clear();
        groundSurface = null;
        java.util.Arrays.fill(columnBottom, -1);
        try (InputStream in = GateStamp.class.getResourceAsStream(RESOURCE)) {
            if (in == null) return;
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                // 方块描述本身含逗号，只拆出前三个数值坐标字段。
                String[] parts = line.split(",", 4);
                if (parts.length != 4) continue;
                int dx = Integer.parseInt(parts[0]);
                int dy = Integer.parseInt(parts[1]);
                int dz = Integer.parseInt(parts[2]);
                coords.add(new int[] {dx, dy, dz});
                BlockState parsed = BlockSpec.parse(parts[3]);
                states.add(parsed);
                if (dx >= 0 && dx < WIDTH && dz >= 0 && dz < DEPTH) {
                    int i = dx * DEPTH + dz;
                    int current = columnBottom[i];
                    if (current < 0 || dy < current) {
                        columnBottom[i] = dy;
                        columnBottomState[i] = parsed;
                    }
                    if (dy < bottomLayerY) {
                        bottomLayerY = dy;
                        bottomLayerCounts.clear();
                        bottomLayerCounts.merge(parsed, 1, Integer::sum);
                    } else if (dy == bottomLayerY) {
                        bottomLayerCounts.merge(parsed, 1, Integer::sum);
                    }
                }
            }
            bottomLayerState = FoundationMaterial.pick(bottomLayerCounts);
        } catch (Exception broken) {
            // 模板加载失败保留异常日志，便于定位缺失或损坏资源。
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] TEMPLATE_LOAD_FAILED piece=GateStamp resource={} ({})",
                    RESOURCE, broken.toString(), broken);
        }
    }
    /** 重置进度，在后续刻从头重画门楼，供 /greatwall restamp 使用。 */
    public static void restart() {
        // 重画保留已载入的模板，后续刻直接重新铺设。
        // 模板资源在运行期不会变化，已加载的数据继续有效。
        if (coords == null) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] GATE_RESTAMP_SKIPPED (this piece was never started in this world)");
            return;
        }
        cursor = 0;
        finished = false;
        filling = false;
        fillX = 0;
        fillZ = 0;
        filled = 0;
        // 重画重新登记一个待完成构件。
        local.plaincraft.greatwall.generation.ShowcaseGate.expect();
        GreatWallMod.LOGGER.info("[GreatWall:wonder] GATE_RESTAMP blocks={}", coords.size());
    }

}
