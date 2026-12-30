package local.plaincraft.greatwall.client.config;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.math.Axis;
import java.util.Locale;
import local.plaincraft.greatwall.BuildContract;
import local.plaincraft.greatwall.client.config.GreatWallConfigDraft.Option;
import local.plaincraft.greatwall.config.GreatWallConfig;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

/** 横幅与里程示意共用同一份长城画面，图标来自 16 列、每格 20 像素的图集。 */
final class GreatWallConfigArt {
    static final int ACCENT = 0xFFFFB381;
    static final int TEXT = 0xFFF2F4F2;
    static final int MUTED = 0xFFA6B9C5;
    static final int DISABLED = 0xFF70818A;
    static final int ERROR = 0xFFFF9784;
    static final int RULE = 0xFF34424B;
    static final int INPUT = 0xFF101921;
    static final int BORDER = 0xFF435561;
    static final int RESET = 18, CHECK = 19, SEARCH = 20, CLOSE = 28;
    private static final int FORT = 30, ARROW = 22;
    private static final ResourceLocation BANNER = asset("config_banner");
    private static final ResourceLocation ICONS = asset("config_icons");

    private GreatWallConfigArt() {}

    private static ResourceLocation asset(String name) {
        return ResourceLocation.fromNamespaceAndPath(BuildContract.MOD_ID, "textures/gui/" + name + ".png");
    }

    static Component text(String key, Object... args) {
        return Component.translatable("screen.plaincraft_great_wall.config." + key, args);
    }

    static void icon(GuiGraphics g, int id, int x, int y, int size, int color) {
        RenderSystem.enableBlend();
        g.setColor((color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f, 1);
        g.blit(ICONS, x, y, size, size, id % 16 * 20f, id / 16 * 20f, 20, 20, 320, 40);
        g.setColor(1, 1, 1, 1);
        RenderSystem.disableBlend();
    }

    static void horizontalGradient(GuiGraphics g, int x, int y, int w, int h, int from, int to) {
        g.pose().pushPose();
        g.pose().translate(x, y + h, 0);
        g.pose().mulPose(Axis.ZN.rotationDegrees(90));
        g.fillGradient(0, 0, h, w, from, to);
        g.pose().popPose();
    }

    private static void image(GuiGraphics g, int x, int y, int w, int h) {
        int sourceW = Math.min(560, 104 * w / h);
        int sourceH = Math.min(104, 560 * h / w);
        g.blit(BANNER, x, y, w, h, 560 - sourceW, (104 - sourceH) / 2f, sourceW, sourceH, 560, 104);
    }

    static void banner(GuiGraphics g, Font font, Component title, int x, int y, int w, int h, int padding) {
        image(g, x, y, w, h);
        horizontalGradient(g, x, y, w * 3 / 5, h, 0xF607131D, 0x00122137);
        g.fillGradient(x, y + h * 2 / 3, x + w, y + h, 0x0007121C, 0x7207121C);
        g.fill(x, y, x + w, y + 1, 0x30FFFFFF);
        g.fill(x, y + h - 1, x + w, y + h, 0xFF09141C);
        for (int corner : new int[]{x + 3, x + w - 4}) {
            int end = corner == x + 3 ? corner + 8 : corner - 7;
            g.fill(corner, y + 3, end, y + 4, 0x9AFFFFFF);
            g.fill(corner, y + 3, corner + 1, y + 11, 0x9AFFFFFF);
        }
        int left = x + padding + 4;
        int center = y + h / 2;
        boolean subtitle = h >= 47;
        float scale = subtitle ? 2f : 1.5f;
        g.pose().pushPose();
        g.pose().translate(left, center - (subtitle ? 14 : 6), 0);
        g.pose().scale(scale, scale, 1);
        g.drawString(font, title, 0, 0, 0xFFFFFEF6);
        g.pose().popPose();
        if (subtitle) {
            g.fill(left, center + 10, left + 14, center + 12, ACCENT);
            g.drawString(font, text("subtitle"), left + 19, center + 7, ACCENT);
        }
    }

    static void diagram(GuiGraphics g, Font font, GreatWallConfigDraft draft, int x, int y, int w, int h) {
        image(g, x, y, w, h);
        g.fillGradient(x, y, x + w, y + h, 0xDB261E24, 0xF0201A21);
        g.renderOutline(x, y, w, h, 0xFF664637);
        int center = x + w / 2;
        long segments = draft.prewarmSegments();
        if (segments == 0) {
            g.drawCenteredString(font, text("diagram.invalid"), center, y + h / 2 - 4, ERROR);
            return;
        }
        int total = draft.value(Option.LENGTH);
        boolean finite = draft.bounded();
        int routeY = y + h / 3;
        int size = w < 340 ? 14 : 20;
        int left = x + 8 + size;
        int right = x + w - 8 - size;
        icon(g, FORT, x + 5, routeY - size / 2, size, -1);
        icon(g, finite ? FORT : ARROW, right + 3, routeY - size / 2, size, finite ? -1 : ACCENT);
        var middle = text(finite ? "diagram.midpoint" : "diagram.boundary");
        g.drawCenteredString(font, middle, center, routeY - 4, ACCENT);
        int gap = font.width(middle) / 2 + 5;
        var first = finite ? text("diagram.distance", number(total / 2))
                : text("diagram.start", number(segments * GreatWallConfig.SEGMENT_BLOCKS));
        var second = finite ? text("diagram.distance", number(total - total / 2)) : text("diagram.continue");
        span(g, font, first, left, center - gap, routeY);
        span(g, font, second, center + gap, right, routeY);
        var note = finite ? text("diagram.finite", number(total), segments)
                : text("diagram.infinite", number(GreatWallConfig.SEGMENT_BLOCKS), segments);
        g.drawCenteredString(font, note, center, y + h - 14, 0xFFDCC1B1);
    }

    private static void span(GuiGraphics g, Font font, Component label, int x, int right, int y) {
        int center = (x + right) / 2;
        int gap = font.width(label) / 2 + 5;
        for (int tick = x; tick + 3 <= right; tick += 5) {
            if (Math.abs(tick - center) > gap) g.fill(tick, y, tick + 3, y + 1, 0xD1FFAC65);
        }
        g.drawCenteredString(font, label, center, y - 4, 0xFFFFCCA4);
    }

    private static String number(long value) {
        return String.format(Locale.ROOT, "%,d", value);
    }
}
