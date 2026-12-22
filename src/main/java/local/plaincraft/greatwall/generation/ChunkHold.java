package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;

/** 按 {@link ServerLevel} 分别管理展台区块的临时强制加载票据。 */
public final class ChunkHold {
    /** 逐区块引用计数，允许多个展台构件同时持有同一区块。 */
    private static final Map<ServerLevel, Map<Long, Integer>> HELD = new HashMap<>();

    private ChunkHold() {
    }

    /** 强制加载给定方块包围盒覆盖的区块，返回供 {@link #release} 释放的票据。 */
    public static long[] hold(ServerLevel level, int x0, int z0, int x1, int z1) {
        if (level == null) return null;
        int cx0 = x0 >> 4;
        int cz0 = z0 >> 4;
        int cx1 = x1 >> 4;
        int cz1 = z1 >> 4;
        Map<Long, Integer> held = HELD.computeIfAbsent(level, ignored -> new HashMap<>());
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                long key = key(cx, cz);
                int count = held.getOrDefault(key, 0);
                if (count == 0) level.setChunkForced(cx, cz, true);
                held.put(key, count + 1);
            }
        }
        return new long[] {cx0, cz0, cx1, cz1};
    }

    /** 释放一份票据持有的区块。 */
    public static void release(ServerLevel level, long[] ticket) {
        if (level == null || ticket == null || ticket.length != 4) return;
        Map<Long, Integer> held = HELD.get(level);
        if (held == null) return;
        for (int cx = (int) ticket[0]; cx <= (int) ticket[2]; cx++) {
            for (int cz = (int) ticket[1]; cz <= (int) ticket[3]; cz++) {
                long key = key(cx, cz);
                int count = held.getOrDefault(key, 0);
                if (count <= 1) {
                    held.remove(key);
                    if (count == 1) level.setChunkForced(cx, cz, false);
                } else {
                    held.put(key, count - 1);
                }
            }
        }
        if (held.isEmpty()) HELD.remove(level);
    }

    /** 世界停止时释放该世界仍持有的全部区块。 */
    public static void releaseAll(ServerLevel level) {
        if (level == null) return;
        Map<Long, Integer> held = HELD.remove(level);
        if (held == null) return;
        for (long key : held.keySet()) {
            int cx = (int) (key >> 32);
            int cz = (int) key;
            level.setChunkForced(cx, cz, false);
        }
    }

    /** 展台原位重启时，释放各世界中这份票据对应的区块引用。 */
    public static void releaseEverywhere(long[] ticket) {
        if (ticket == null) return;
        for (ServerLevel level : Set.copyOf(HELD.keySet())) release(level, ticket);
    }

    private static long key(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }
}
