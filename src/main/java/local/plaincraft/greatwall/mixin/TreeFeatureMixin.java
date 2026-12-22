package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import local.plaincraft.greatwall.model.WallTypes.DimensionBounds;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TreeFeature.class)
public abstract class TreeFeatureMixin {
    @Inject(method = "place(Lnet/minecraft/world/level/levelgen/feature/FeaturePlaceContext;)Z",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void greatwall$guard(FeaturePlaceContext<TreeConfiguration> context,
            CallbackInfoReturnable<Boolean> callback) {
        // 玩家骨粉使用 ServerLevel，此处仅处理原生 FEATURES 生成区域。
        if (!(context.level() instanceof WorldGenRegion region)) return;
        var services = WorldServices.find(region.getLevel().getServer());
        if (services == null || !services.productionFixture()) return;
        var center = region.getCenter();
        var owner = new ChunkKey(region.getLevel().dimension().location().toString(), center.x, center.z);
        if (!owner.dimension().equals("minecraft:overworld") || services.bootstrap().mayPassBeforeRecipe(owner)) return;
        // 先检查完整树木足迹是否可能进入已发布走廊；范围外直接放行，避免查询不存在的区块快照。
        if (!services.vegetation().mayAffect(owner, services.trees().maximumRadius() + 1)) return;
        var bounds = new DimensionBounds(region.getMinBuildHeight(), region.getMaxBuildHeight(), 29_999_000);
        if (services.vegetation().intersects(owner, services.trees().vanilla(context.origin(), context.config(), bounds))) {
            services.trace("VEGETATION_SUPPRESSED", owner.dimension(), owner.x(), owner.z(), "tree:complete-bounds", "readonly");
            callback.setReturnValue(false);
        }
    }
}
