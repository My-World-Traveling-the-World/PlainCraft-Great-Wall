package local.plaincraft.greatwall.client.mixin;

import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 根据河流配置按钮的当前矩形，将河流和长城按钮并排放在同一行。
 * 每帧从运行时布局读取位置与宽度，跟随河流界面的间距变化。
 */
@Mixin(CreateWorldScreen.class)
public abstract class GreatWallCreateWorldLayoutMixin {
    @Inject(method = "render", at = @At("HEAD"), require = 0)
    private void greatwall$shareRiverRow(GuiGraphics graphics, int mouseX, int mouseY,
                                         float partialTick, CallbackInfo callback) {
        try {
            var screen = (Screen) (Object) this;
            var button = local.plaincraft.greatwall.client.config.WorldCreationButtonHolder.get();
            if (button == null) return;
            // 客户端与两个配置按钮均可用时，才调整布局。
            if (Minecraft.getInstance() == null) return;
            var river = greatwall$findRiverButton(screen);
            if (river == null || river == button) return;

            int gap = 4;
            int totalWidth = river.getWidth();
            int each = (totalWidth - gap) / 2;
            if (each <= 0) return;
            int left = river.getX();
            int y = river.getY();
            int height = river.getHeight();
            button.setRectangle(each, height, left, y);
            river.setRectangle(each, height, left + each + gap, y);
        } catch (Throwable unavailable) {
            local.plaincraft.greatwall.client.GreatWallClient.reportConfigButtonFailure(unavailable);
        }
    }

    /** 按中英文标签查找河流配置按钮，兼容两种界面语言。 */
    @Unique
    private static Button greatwall$findRiverButton(Screen screen) {
        for (GuiEventListener child : screen.children()) {
            if (!(child instanceof Button candidate)) continue;
            String label = candidate.getMessage().getString();
            if (label == null || label.isBlank()) continue;
            String lower = label.toLowerCase(Locale.ROOT);
            if (label.contains("河流配置") || lower.contains("streams reflowing")) {
                return candidate;
            }
        }
        return null;
    }
}
