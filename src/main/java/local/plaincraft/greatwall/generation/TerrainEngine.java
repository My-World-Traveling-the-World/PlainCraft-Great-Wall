package local.plaincraft.greatwall.generation;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import net.minecraft.world.level.ChunkPos;

/** 在引擎授权范围内同步执行短操作，操作内部不等待。 */
public interface TerrainEngine {
    <T> CompletableFuture<T> exclusive(ChunkPos owner, Supplier<T> action);
    String name();
}
