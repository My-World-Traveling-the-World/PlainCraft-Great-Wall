package local.plaincraft.greatwall.gameplay;

import java.util.HashSet;
import java.util.Set;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

/** 服务端先收到区块加载或施工完成时只保留坐标。台账恢复后按当前区块重新核对完成章。 */
public final class LoadedSiteChunks {
    private final Set<ChunkKey> early = new HashSet<>();

    public void beforeActivation(LevelChunk chunk) {
        if (chunk.getLevel().dimension() != Level.OVERWORLD) return;
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        if (marker != null && marker.complete()) early.add(key(chunk));
    }

    public static void loaded(LevelChunk chunk, SiteRuntimeIndex sites, IgnitionService ignition,
            GarrisonController garrison) {
        if (chunk.getLevel().dimension() != Level.OVERWORLD) return;
        var marker = chunk.getAttached(TerrainMarkers.PRODUCTION);
        if (marker == null || !sites.loaded(key(chunk), marker)) return;
        ignition.recoverLit(chunk, marker);
        garrison.recoverLanded(chunk, marker);
    }

    public void unloaded(LevelChunk chunk, SiteRuntimeIndex sites) {
        if (chunk.getLevel().dimension() != Level.OVERWORLD) return;
        var key = key(chunk);
        early.remove(key);
        if (sites != null) sites.unloaded(key);
    }

    public void activate(ServerLevel level, SiteRuntimeIndex sites, IgnitionService ignition,
            GarrisonController garrison) {
        for (var key : early) {
            var chunk = level.getChunkSource().getChunkNow(key.x(), key.z());
            if (chunk != null) loaded(chunk, sites, ignition, garrison);
        }
        early.clear();
    }

    private static ChunkKey key(LevelChunk chunk) {
        return new ChunkKey(chunk.getLevel().dimension().location().toString(), chunk.getPos().x, chunk.getPos().z);
    }
}
