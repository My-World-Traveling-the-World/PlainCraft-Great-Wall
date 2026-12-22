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
import net.minecraft.world.level.block.state.BlockState;

/** 单独展示一个完整墙模块周期的盖章器。 */
public final class WallStamp {
    private static final String RESOURCE = "/assets/plaincraft-great-wall/templates/wall_module.csv";

    private static List<int[]> coords;      // 数组字段为 {phase, t, depth}。
    private static List<BlockState> states;
    private static boolean loaded;
    private static boolean finished;
    private static boolean autoGround = true;
    private static int originX, originY, originZ;
    private static int cursor;
    private static long[] ticket;

    private WallStamp() {
    }

    /** 以给定水平坐标为中心，铺设 {@link WallProfile#PERIOD} 格墙模块。 */
    public static void start(int centreX, int centreZ) {
        originX = centreX - WallProfile.PERIOD / 2;
        originZ = centreZ;
        originY = 0;
        autoGround = true;
        cursor = 0;
        finished = false;
        if (ticket != null) ChunkHold.releaseEverywhere(ticket);
        ticket = null;
        load();
        local.plaincraft.greatwall.generation.ShowcaseGate.expect();
        ShowcaseLayout.add("wall", originX, originZ - WallProfile.HALF, originX + WallProfile.PERIOD - 1, originZ + WallProfile.HALF);
        local.plaincraft.greatwall.compat.road.WallRoadGuard.publishRect(originX, originZ - WallProfile.HALF,
                originX + WallProfile.PERIOD - 1, originZ + WallProfile.HALF);
    }

    /** 释放原世界票据，并清除模板与状态引用。 */
    public static void reset(ServerLevel level) {
        if (ticket != null) {
            ChunkHold.release(level, ticket);
            ticket = null;
        }
        finished = true;
        loaded = false;
        coords = null;
        states = null;
    }

    public static void tick(ServerLevel level) {
        if (finished || !loaded || coords == null || coords.isEmpty()) return;
        if (ticket == null) ticket = ChunkHold.hold(level, originX, originZ - WallProfile.HALF, originX + (WallProfile.PERIOD) - 1, originZ + WallProfile.HALF);
        if (autoGround) {
            // 墙底 depth=17 按占地地表中位数落位。
            int ground = GroundLevel.median(level, originX, originZ - WallProfile.HALF,
                    WallProfile.PERIOD, WallProfile.HALF * 2 + 1);
            if (ground == GroundLevel.MISSING) return;
            originY = ground;
            autoGround = false;
        }
        int budget = 4000;
        while (cursor < coords.size() && budget-- > 0) {
            int[] p = coords.get(cursor);
            // depth=0 为剖面顶端，对应最高 y。
            int y = originY + (WallProfile.DEPTH - 1) - p[2];
            level.setBlock(new BlockPos(originX + p[0], y, originZ + p[1]), states.get(cursor),
                    StampWrite.flags(states.get(cursor)));
            local.plaincraft.greatwall.compat.road.WallRoadGuard.markColumn(originX + p[0], originZ + p[1]);
            cursor++;
        }
        if (cursor >= coords.size()) {
            finished = true;

            local.plaincraft.greatwall.generation.ShowcaseGate.done();
                ChunkHold.release(level, ticket);
                ticket = null;
            GreatWallMod.LOGGER.info("[GreatWall:wonder] WALL_STAMPED blocks={} origin=({},{},{})",
                    coords.size(), originX, originY, originZ);
        }
    }

    public static boolean finished() {
        return finished;
    }

    private static void load() {
        if (loaded) return;
        loaded = true;
        coords = new ArrayList<>();
        states = new ArrayList<>();
        try (InputStream in = WallStamp.class.getResourceAsStream(RESOURCE)) {
            if (in == null) return;
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(",", 4);
                if (parts.length != 4) continue;
                coords.add(new int[] {Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2])});
                states.add(BlockSpec.parse(parts[3]));
            }
        } catch (Exception broken) {
            // 模板加载失败保留异常日志，便于定位缺失或损坏资源。
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] TEMPLATE_LOAD_FAILED piece=WallStamp resource={} ({})",
                    RESOURCE, broken.toString(), broken);
        }
    }

    /** 重新盖一遍（/greatwall restamp）。 */
    public static void restart() {
        // 重画保留已载入模板，后续刻直接重新铺设。
        if (coords == null) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] WALL_RESTAMP_SKIPPED (this piece was never started in this world)");
            return;
        }
        cursor = 0;
        finished = false;
        local.plaincraft.greatwall.generation.ShowcaseGate.expect();
        GreatWallMod.LOGGER.info("[GreatWall:wonder] WALL_RESTAMP blocks={}", coords.size());
    }

}
