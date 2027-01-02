package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.diagnostics.CodecMemory;
import local.plaincraft.greatwall.model.PackedPlanList;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import net.minecraft.server.level.ServerLevel;
import net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi;

/** 按世界缓存已编译的区块计划。空块与墙体块分别按访问顺序淘汰，避免边缘空块挤掉待施工计划。 */
public final class WallWorldgenPlanCache {
    private static final int MAX_NON_EMPTY_PER_LEVEL = 4096;
    private static final int MAX_EMPTY_PER_LEVEL = 16384;
    private static final long WALL_BYTES_PER_LEVEL = 384L << 20;
    private static final long EMPTY_BYTES_PER_LEVEL = 32L << 20;
    private static final ConcurrentHashMap<ServerLevel, Session> SESSIONS = new ConcurrentHashMap<>();

    private WallWorldgenPlanCache() {
    }

    /** 只汇总各世界已发布的两张计划表。复用淘汰权重，不读盘、不获取施工锁。 */
    public static long estimatedPlanBytes() {
        long total = 0;
        for (var session : SESSIONS.values()) total += session.planBytes();
        return total;
    }

    public static ChunkWritePlan get(ServerLevel level, ChunkKey key) {
        if (level == null || key == null) return null;
        return peek(level, key);
    }

    public static void put(ServerLevel level, ChunkWritePlan plan) {
        if (level == null || plan == null) return;
        session(level).put(plan.owner(), plan);
    }

    /** 裁切前已完整建好的区块也要保留玩家改动，旧完成章只认同一份原计划。 */
    static boolean completedBeforeProtection(ServerLevel level, ChunkWritePlan plan, String markerHash) {
        var current = SESSIONS.get(level);
        return current != null && current.matchesOriginal(plan, markerHash);
    }

    /** 远景查询不能为已卸载世界创建新会话，也不能从磁盘补读。 */
    public static ChunkWritePlan peek(ServerLevel level, ChunkKey key) {
        var current=SESSIONS.get(level);
        return current==null?null:current.get(key);
    }

    public static WorldgenPreviewApi.Chunk peekPreview(ServerLevel level, ChunkKey key) {
        var current = SESSIONS.get(level);
        return current == null ? WorldgenPreviewApi.Chunk.unavailable() : current.preview(key);
    }

    /** 拒绝重载后世界仍在运行，保留关闭标记，防止迟到的读写在旧世界重新建缓存。 */
    public static void invalidate(ServerLevel level) {
        if (level != null) session(level).retire();
    }

    public static void clearAll() {
        SESSIONS.values().forEach(Session::retire);
        SESSIONS.clear();
    }

    private static Session session(ServerLevel level) {
        return SESSIONS.computeIfAbsent(level, owner -> new Session(WholeStructureRemoval.sanctuaries(owner)));
    }

    // 读票据只存于在途表；新发布使同区块票据失效，即使新计划已被 LRU 淘汰。
    static final class ReadTicket {
        private boolean superseded;
    }

    static Session readSession(ServerLevel level) {
        return session(level);
    }

    static boolean isReadSessionCurrent(ServerLevel level, Session owner) {
        return SESSIONS.get(level) == owner;
    }

    static final class Session {
        private final Object lock = new Object();
        private final SanctuaryAvoidance sanctuaries;
        private final PlanLru nonEmpty;
        private final PlanLru empty;
        private volatile long planBytes;

        long planBytes() { return planBytes; }

        Session() { this(SanctuaryAvoidance.none()); }

        Session(SanctuaryAvoidance sanctuaries) {
            this(sanctuaries, WALL_BYTES_PER_LEVEL, EMPTY_BYTES_PER_LEVEL);
        }

        Session(SanctuaryAvoidance sanctuaries, long wallBytes, long emptyBytes) {
            this.sanctuaries = sanctuaries;
            nonEmpty = new PlanLru(MAX_NON_EMPTY_PER_LEVEL, wallBytes);
            empty = new PlanLru(MAX_EMPTY_PER_LEVEL, emptyBytes);
        }

        /** 发布、远段修订和磁盘恢复共用入口。裁切、调色板和容量统计均在缓存锁外完成。 */
        record Entry(ChunkWritePlan plan, String originalHash, long bytes) {}

        Entry prepare(ChunkWritePlan plan) {
            var compact = PackedPlanList.compact(ChunkPlanCompiler.outsideSanctuaries(plan, sanctuaries));
            return new Entry(compact, plan.hash(), 256 + CodecMemory.retainedBytes(compact));
        }

        private boolean retired;
        private final LinkedHashMap<ChunkKey, WorldgenPreviewApi.Chunk> previews = new LinkedHashMap<>(32, .75f, true);
        private final Map<ChunkKey, ReadTicket> reads = new HashMap<>();

        /** 仅在持有会话锁时使用。一个大楼体可能挤出多段旧墙，单次 removeEldestEntry 不够。 */
        private final class PlanLru {
            private final LinkedHashMap<ChunkKey, Entry> entries = new LinkedHashMap<>(256, .75f, true);
            private final int maxEntries;
            private final long maxBytes;
            private long bytes;

            PlanLru(int maxEntries, long maxBytes) {
                this.maxEntries = maxEntries;
                this.maxBytes = maxBytes;
            }

            void remove(ChunkKey key) {
                var previous = entries.remove(key);
                if (previous != null) {
                    bytes -= previous.bytes();
                    previews.remove(key);
                }
            }

            void add(ChunkKey key, Entry entry) {
                entries.put(key, entry);
                bytes += entry.bytes();
                // 至少保留最新的一项，超大单块也能完成跨刻施工，避免刚回读就被淘汰。
                while (entries.size() > 1 && (bytes > maxBytes || entries.size() > maxEntries)) {
                    remove(entries.firstEntry().getKey());
                }
            }

            void clear() {
                entries.clear();
                bytes = 0;
            }
        }

        void retire() {
            synchronized (lock) {
                retired = true;
                reads.clear();
                previews.clear();
                nonEmpty.clear();
                empty.clear();
                planBytes = 0;
            }
        }

        ChunkWritePlan get(ChunkKey key) {
            synchronized (lock) {
                var entry = nonEmpty.entries.get(key);
                if (entry == null) entry = empty.entries.get(key);
                return entry == null ? null : entry.plan();
            }
        }

        boolean matchesOriginal(ChunkWritePlan plan, String markerHash) {
            synchronized (lock) {
                var entry = nonEmpty.entries.get(plan.owner());
                return entry != null && entry.plan() == plan && entry.originalHash().equals(markerHash);
            }
        }

        WorldgenPreviewApi.Chunk preview(ChunkKey key) {
            ChunkWritePlan plan;
            synchronized (lock) {
                plan = get(key);
                if (plan == null) return WorldgenPreviewApi.Chunk.unavailable();
                var cached = previews.get(key);
                if (cached != null) return cached;
            }
            // 大模板的状态序列化不占用施工缓存锁；同版本只为远景投影一次。
            var value = WallPreviewProvider.convert(plan);
            synchronized (lock) {
                if (get(key) != plan) return WorldgenPreviewApi.Chunk.unavailable();
                previews.put(key, value);
                if (previews.size() > 64) previews.pollFirstEntry();
            }
            return value;
        }

        ChunkWritePlan put(ChunkKey key, ChunkWritePlan plan) {
            var entry = prepare(plan);
            synchronized (lock) {
                if (retired) return entry.plan();
                var read = reads.get(key);
                if (read != null) read.superseded = true;
                store(key, entry);
                return entry.plan();
            }
        }

        ReadTicket beginRead(ChunkKey key) {
            synchronized (lock) {
                if (retired || reads.containsKey(key) || nonEmpty.entries.containsKey(key) || empty.entries.containsKey(key)) return null;
                var ticket = new ReadTicket();
                reads.put(key, ticket);
                return ticket;
            }
        }

        boolean finishRead(ChunkKey key, ReadTicket ticket, Entry entry) {
            synchronized (lock) {
                if (!reads.remove(key, ticket) || ticket.superseded || entry == null || !key.equals(entry.plan().owner())) return false;
                store(key, entry);
                return true;
            }
        }

        private void store(ChunkKey key, Entry entry) {
            nonEmpty.remove(key);
            empty.remove(key);
            var target = entry.plan().voxels().isEmpty() ? empty : nonEmpty;
            target.add(key, entry);
            planBytes = nonEmpty.bytes + empty.bytes;
        }
    }
}
