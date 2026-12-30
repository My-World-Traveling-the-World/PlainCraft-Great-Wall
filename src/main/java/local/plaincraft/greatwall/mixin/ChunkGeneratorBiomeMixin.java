package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.compat.biome.GreatWallBiomeWriter;
import local.plaincraft.greatwall.generation.WallFeature;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在原版分发本区块装饰特征前写入长城群系，使本次装饰读取更新后的群系数组。
 * 分别复核生成区域、所属服务端世界和运行时的主世界维度身份。
 */
@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorBiomeMixin {
    @Inject(method = "applyBiomeDecoration", at = @At("HEAD"))
    private void greatwall$paintRouteBiome(WorldGenLevel level, ChunkAccess chunk,
                                           StructureManager structures, CallbackInfo callback) {
        ServerLevel owner = greatwall$overworld(level);
        if (owner == null) return;
        String dimension = owner.dimension().location().toString();
        var services = WorldServices.find(owner.getServer());
        if (services == null || !services.productionFixture()) return;
        var runtime = services.biomeRuntime();
        if (runtime == null || runtime.closed() || !runtime.identityBound()) return;
        // 运行时只服务一个维度，其身份也必须匹配。
        if (!runtime.dimension().equals(dimension)) return;
        var key = new ChunkKey(dimension, chunk.getPos().x, chunk.getPos().z);
        var mask = runtime.find(key).orElse(null);
        if (mask == null) return;
        GreatWallBiomeWriter.paint(chunk, owner.getChunkSource().randomState().sampler(), mask, runtime);
    }

    /** 原版只分发周围 3×3 群系选中的特征。仍在本块装饰任务内补齐未被分发的施工。 */
    @Inject(method = "applyBiomeDecoration", at = @At("TAIL"))
    private void greatwall$finishWall(WorldGenLevel level, ChunkAccess chunk,
                                      StructureManager structures, CallbackInfo callback) {
        if (!(chunk instanceof ProtoChunk) || chunk instanceof ImposterProtoChunk) return;
        ServerLevel owner = greatwall$overworld(level);
        if (owner != null) WallFeature.finishDecoration(owner, level, chunk, (ChunkGenerator) (Object) this);
    }

    @Unique
    private static ServerLevel greatwall$overworld(WorldGenLevel level) {
        ServerLevel owner;
        try {
            owner = level.getLevel();
        } catch (RuntimeException unsupported) {
            return null;
        }
        if (owner == null || !Level.OVERWORLD.equals(owner.dimension())) return null;
        return Level.OVERWORLD.location().equals(owner.dimension().location()) ? owner : null;
    }
}
