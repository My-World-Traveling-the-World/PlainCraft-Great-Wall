package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.compat.biome.GreatWallBiomeRuntime;
import local.plaincraft.greatwall.compat.biome.GreatWallBiomeWriter;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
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
        // 按维度键的值检查主世界，允许重载后键实例变化。
        ServerLevel owner;
        try {
            owner = level.getLevel();
        } catch (RuntimeException unsupported) {
            return;
        }
        if (owner == null) return;
        String dimension = owner.dimension().location().toString();
        // 继续复核所属服务端世界的维度键。
        if (!Level.OVERWORLD.equals(owner.dimension())) return;
        if (!Level.OVERWORLD.location().toString().equals(dimension)) return;

        var services = WorldServices.find(owner.getServer());
        if (services == null || !services.productionFixture()) return;
        var runtime = services.biomeRuntime();
        if (runtime == null || runtime.closed() || !runtime.identityBound()) return;
        // 运行时只服务一个维度，其身份也必须匹配。
        if (!runtime.dimension().equals(dimension)) return;
        var key = new ChunkKey(dimension, chunk.getPos().x, chunk.getPos().z);
        var mask = runtime.find(key).orElse(null);
        if (mask == null) return;
        GreatWallBiomeWriter.paint(chunk, owner.getChunkSource().randomState().sampler(), mask,
                runtime.requireIdentity());
    }
}
