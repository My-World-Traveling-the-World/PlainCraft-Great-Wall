package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BaseSpawner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 只接管已认证的长城刷怪笼服务端刻，其他刷怪笼、巡逻与袭击沿用原版行为。
 * 区块可能先于台账恢复和玩法装配开始刻更新，守卫暂缺时交回原版。
 */
@Mixin(BaseSpawner.class)
public abstract class WallSpawnerMixin {
    @Inject(method = "serverTick", at = @At("HEAD"), cancellable = true, require = 1)
    private void greatwall$tick(ServerLevel level, BlockPos pos, CallbackInfo ci) {
        var services = WorldServices.find(level.getServer());
        if (services == null) return;
        var guard = services.spawnersIfReady();
        if (guard == null) return;
        if (guard.tickOwned((BaseSpawner) (Object) this, level, pos)) {
            ci.cancel();
        }
    }
}
