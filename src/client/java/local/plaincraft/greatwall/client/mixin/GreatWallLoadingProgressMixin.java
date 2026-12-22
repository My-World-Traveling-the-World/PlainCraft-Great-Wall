package local.plaincraft.greatwall.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import local.plaincraft.greatwall.client.GreatWallLoadingProgressRenderer;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在加载界面渲染尾部绘制长城预热卡片，保证阶段文本可见。
 * 卡片详情始终展开，由当前渲染钩子统一绘制。
 */
@Mixin(value = LevelLoadingScreen.class, priority = 900)
public abstract class GreatWallLoadingProgressMixin {
    // 原版百分比只统计出生区块，可能在长城编译失败时显示 100%。卡片占用画面时只保留长城进度。
    @WrapOperation(method = "render", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawCenteredString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/network/chat/Component;III)V"),
            require = 0)
    private void greatwall$drawVanillaProgress(GuiGraphics graphics, Font font, Component text,
                                               int x, int y, int color, Operation<Void> original) {
        if (!PrewarmProgress.isActive() && !PrewarmProgress.isFailed()) {
            original.call(graphics, font, text, x, y, color);
        }
    }

    @Inject(method = "render", at = @At("TAIL"), require = 0)
    private void greatwall$renderPrewarmProgress(GuiGraphics graphics, int mouseX, int mouseY,
                                                 float partialTick, CallbackInfo callback) {
        GreatWallLoadingProgressRenderer.render(graphics);
    }
}
