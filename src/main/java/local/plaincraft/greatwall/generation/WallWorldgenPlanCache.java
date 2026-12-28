package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.ChunkWritePlan;
import net.minecraft.server.level.ServerLevel;

/** 按世界缓存已编译的区块计划。空块与墙体块分别按访问顺序淘汰，避免边缘空块挤掉待施工计划。 */
public final class WallWorldgenPlanCache {
    private static final int MAX_NON_EMPTY_PER_LEVEL = 4096;
    private static final int MAX_EMPTY_PER_LEVEL = 16384;
    private static final ConcurrentHashMap<ServerLevel, Session> SESSIONS = new ConcurrentHashMap<>();

    private WallWorldgenPlanCache() {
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

    public static net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.Chunk peekPreview(ServerLevel level,ChunkKey key) {
        var current=SESSIONS.get(level);
        return current==null?net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.Chunk.unavailable():current.preview(key);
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

        Session() { this(SanctuaryAvoidance.none()); }

        Session(SanctuaryAvoidance sanctuaries) { this.sanctuaries = sanctuaries; }

        /** 发布、远段修订和磁盘恢复走相同的裁切逻辑。大计划的摘要计算在缓存锁外。 */
        record Entry(ChunkWritePlan plan, String originalHash) {}

        Entry prepare(ChunkWritePlan plan) {
            return new Entry(ChunkPlanCompiler.outsideSanctuaries(plan, sanctuaries), plan.hash());
        }

        private boolean retired;
        private record Projection(ChunkWritePlan source,net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.Chunk value) {}
        private final LinkedHashMap<ChunkKey,Projection> previews=new LinkedHashMap<>(32,.75f,true);
        private final Map<ChunkKey, ReadTicket> reads = new HashMap<>();
        private final LinkedHashMap<ChunkKey, Entry> nonEmpty =
                new LinkedHashMap<>(256, 0.75F, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<ChunkKey, Session.Entry> eldest) {
                        return nonEmpty.size() > MAX_NON_EMPTY_PER_LEVEL;
                    }
                };
        private final LinkedHashMap<ChunkKey, Entry> empty =
                new LinkedHashMap<>(256, 0.75F, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<ChunkKey, Session.Entry> eldest) {
                        return empty.size() > MAX_EMPTY_PER_LEVEL;
                    }
                };

        void retire() {
            synchronized (lock) {
                retired = true;
                reads.clear();
                previews.clear();
                nonEmpty.clear();
                empty.clear();
            }
        }

        ChunkWritePlan get(ChunkKey key) {
            synchronized (lock) {
                var entry = nonEmpty.get(key);
                if (entry == null) entry = empty.get(key);
                return entry == null ? null : entry.plan();
            }
        }

        boolean matchesOriginal(ChunkWritePlan plan, String markerHash) {
            synchronized (lock) {
                var entry = nonEmpty.get(plan.owner());
                return entry != null && entry.plan() == plan && entry.originalHash().equals(markerHash);
            }
        }

        net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.Chunk preview(ChunkKey key) {
            ChunkWritePlan plan;
            synchronized(lock) {
                plan=get(key);
                if(plan==null)return net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.Chunk.unavailable();
                var cached=previews.get(key);
                if(cached!=null&&cached.source()==plan)return cached.value();
            }
            // 大模板的状态序列化不占用施工缓存锁；同版本只为远景投影一次。
            var value=WallPreviewProvider.convert(plan);
            synchronized(lock) {
                if(get(key)!=plan)return net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi.Chunk.unavailable();
                previews.put(key,new Projection(plan,value));
                while(previews.size()>64)previews.remove(previews.keySet().iterator().next());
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
                if (retired || reads.containsKey(key) || nonEmpty.containsKey(key) || empty.containsKey(key)) return null;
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
            boolean isEmpty = entry.plan().voxels().isEmpty();
            var own = isEmpty ? empty : nonEmpty;
            var other = isEmpty ? nonEmpty : empty;
            other.remove(key);
            previews.remove(key);
            own.put(key, entry);
        }
    }
}
