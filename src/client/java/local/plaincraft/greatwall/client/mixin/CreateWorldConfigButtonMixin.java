package local.plaincraft.greatwall.client.mixin;

import local.plaincraft.greatwall.client.config.GreatWallConfigScreen;
import local.plaincraft.greatwall.client.config.WorldCreationButtonHolder;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.tabs.GridLayoutTab;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 在创建世界界面的游戏页签中添加长城配置按钮。
 * 按钮加入页签布局，最终位置由 {@link GreatWallCreateWorldLayoutMixin} 调整。
 */
@Mixin(targets = "net.minecraft.client.gui.screens.worldselection.CreateWorldScreen$GameTab")
public abstract class CreateWorldConfigButtonMixin extends GridLayoutTab {
    protected CreateWorldConfigButtonMixin(Component title) {
        super(title);
    }

    @Inject(method = "<init>", at = @At("TAIL"), require = 0)
    private void greatwall$addConfigButton(CallbackInfo callback) {
        try {
            var button = Button.builder(
                            Component.translatable("text.plaincraft_great_wall.configButton"),
                            pressed -> {
                                // 通过稳定的公开入口取得客户端，避免反射访问重映射字段。

                                var minecraft = Minecraft.getInstance();
                                if (minecraft != null && minecraft.screen instanceof CreateWorldScreen screen) {
                                    minecraft.setScreen(GreatWallConfigScreen.create(screen));
                                }
                            })
                    .width(210)
                    .build();
            WorldCreationButtonHolder.set(button);
            // 初始放在河流按钮下一行，界面布局阶段再按实际按钮位置对齐。

            int streamsRow = SharedConstants.getCurrentVersion().isStable() ? 4 : 5;
            this.layout.addChild(button, streamsRow + 2, 0,
                    this.layout.newCellSettings().alignHorizontallyCenter());
        } catch (Throwable unavailable) {
            local.plaincraft.greatwall.client.GreatWallClient.reportConfigButtonFailure(unavailable);
        }
    }
}
