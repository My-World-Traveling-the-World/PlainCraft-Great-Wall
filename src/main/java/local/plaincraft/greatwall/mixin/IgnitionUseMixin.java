package local.plaincraft.greatwall.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import local.plaincraft.greatwall.gameplay.GameplayTypes;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;

/**
 * 在服务器线程观察 useItemOn 前后的点火变化，为长城火塘提交永久烽火计数。
 * 保持原交互结果，受保护而未真正点燃的动作不会产生计数。
 */
@Mixin(ServerPlayerGameMode.class)
public abstract class IgnitionUseMixin {
    @WrapMethod(method = "useItemOn")
    private InteractionResult greatwall$observe(ServerPlayer player, Level level, ItemStack stack,
            InteractionHand hand, BlockHitResult hit, Operation<InteractionResult> original) {
        var services = WorldServices.find(level.getServer());
        // 玩家可能先于台账恢复和玩法装配开始交互，服务尚未就绪时跳过烽火记账。
        var ignition = services == null ? null : services.ignitionIfReady();
        GameplayTypes.BeforeUse token = null;
        if (ignition != null) {
            token = ignition.beforeUse(player, level, stack, hand, hit).orElse(null);
        }
        InteractionResult result = original.call(player, level, stack, hand, hit);
        if (token != null) {
            ignition.afterUse(token, player, result);
        }
        return result;
    }
}
