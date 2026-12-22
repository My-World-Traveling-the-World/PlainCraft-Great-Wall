package local.plaincraft.greatwall.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * 在 ItemStack.useOn 通过冒险模式放置权限检查后，为未点燃的长城火塘提供火把点火交互。
 * 仅合法目标返回自定义成功结果，客户端沿用服务端同步；其他交互交回原调用。
 */
@Mixin(ItemStack.class)
public abstract class TorchIgnitionMixin {
    @WrapOperation(method = "useOn", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/Item;useOn(Lnet/minecraft/world/item/context/UseOnContext;)"
                    + "Lnet/minecraft/world/InteractionResult;"), require = 1)
    private InteractionResult greatwall$torch(Item item, UseOnContext context,
            Operation<InteractionResult> original) {
        var services = WorldServices.find(context.getLevel().getServer());
        if (services != null) {
            // 客户端或玩法服务尚未装配时保留普通火把行为，查询服务使用可空入口。
            var ignition = services.ignitionIfReady();
            if (ignition != null) {
                var custom = ignition.useTorchAfterPermission(context);
                if (custom.isPresent()) return custom.get();
            }
        }
        return original.call(item, context);
    }
}
