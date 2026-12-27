package local.plaincraft.greatwall.client;

import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.lifecycle.WallLoadingPanel;
import local.plaincraft.greatwall.lifecycle.PrewarmUiModel;
import local.plaincraft.greatwall.lifecycle.LoadingCardLayout;
import local.plaincraft.greatwall.lifecycle.WallLoadingBand;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/**
 * 在世界加载界面绘制长城预热进度卡片，统一展示阶段、计数和当前状态。
 * 分段规划与精采同时进行时，分别显示已定线段数与已采列数。
 */
public final class GreatWallLoadingProgressRenderer {
    private static final int PADDING = 10;
    private static final int LINE = 12;
    private static final int CARD_BACKGROUND = 0xFF10131A;
    private static final int CARD_BORDER = 0xFF404B5A;
    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_SECONDARY = 0xFFB7C0CC;
    private static final int TEXT_MUTED = 0xFFA3B0C2;
    private static final int ACCENT = 0xFFF0E6CC;
    private static final int THEME = 0xFFE8B84C;          // 金色
    private static final int STEP_DONE = 0xFF7FD07F;      // 完成状态的绿色
    private static final int STEP_PENDING = 0xFF5A6472;   // 等待状态的灰色
    private static final int STEP_FAILED = 0xFFF18B8B;
    private static final String LANG = "plaincraft.great_wall.loading_progress.";
    // 卡片下面还可能有原版区块格子和其他模组的背景，画布用不透明底色。
    private static final int BAND_BG = 0xFF101622;
    private static final int TORCH_LIT = 0xFFFFD77A;
    private static final int TORCH_HOT = 0xFFFFF3C0;
    private static final int TORCH_GLOW = 0x3CFFB450;     // 火焰光晕
    private static WallLoadingBand band;

    private GreatWallLoadingProgressRenderer() {
    }

    public static void render(GuiGraphics graphics) {
        PrewarmProgress.Snapshot snapshot = PrewarmProgress.snapshot();
        if (!snapshot.active() && !snapshot.failed()) return;
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null) return;
        Font font = minecraft.font;

        int screenWidth = minecraft.getWindow().getGuiScaledWidth();
        int screenHeight = minecraft.getWindow().getGuiScaledHeight();
        // 所有阶段详情保持可见；小屏先缩短装饰，不裁掉末行。
        LoadingCardLayout layout = LoadingCardLayout.fit(screenWidth, screenHeight, 360, 6);
        int width = layout.width();
        int innerWidth = width - PADDING * 2;
        int height = layout.height();
        // 先结算原版文字批次，再把整张卡片置于其前方，避免文字与背景按渲染类型重排。
        graphics.flush();
        graphics.pose().pushPose();
        graphics.pose().translate(layout.x(), layout.y(), 300);
        graphics.pose().scale(layout.scale(), layout.scale(), 1F);
        int left = 0;
        int top = 0;
        int right = left + width;
        int bottom = top + height;
        int x = left + PADDING;
        int y = top + PADDING;

        graphics.fill(left, top, right, bottom, CARD_BACKGROUND);
        graphics.fill(left, top, right, top + 1, CARD_BORDER);
        graphics.fill(left, bottom - 1, right, bottom, CARD_BORDER);
        graphics.fill(left, top, left + 1, bottom, CARD_BORDER);
        graphics.fill(right - 1, top, right, bottom, CARD_BORDER);

        // 失败使用同一强调色，方便把标题、阶段节点和详情对上。
        int accent = snapshot.failed() ? STEP_FAILED : THEME;
        drawDot(graphics, x + 3, y + 4, 3, accent);
        Component title = Component.translatable("plaincraft.great_wall.loading_progress.title");
        graphics.drawString(font, title, x + 10, y, TEXT_PRIMARY, false);
        Component pct = WallLoadingPanel.summary(snapshot);
        int heading = snapshot.failed() ? STEP_FAILED : ACCENT;
        graphics.drawString(font, pct, right - PADDING - font.width(pct), y, heading, false);
        String key = snapshot.stage().name().toLowerCase(java.util.Locale.ROOT);
        Component stageName = Component.translatable(LANG + "stage." + key);
        // 主阶段文案可能较长，限定在标题与百分比之间，避免小屏文字相互覆盖。
        int stageX = x + 10 + font.width(title) + 8;
        drawFitted(graphics, font, stageName, stageX, y,
                Math.max(0, right - PADDING - font.width(pct) - 6 - stageX),
                heading);

        y += LINE;
        drawBand(graphics, x, y, innerWidth, layout.bandHeight(), snapshot);

        y += layout.bandHeight() + 6;
        drawStepper(graphics, x, y, innerWidth, snapshot);

        drawDetails(graphics, font, x, y + LINE + 4, innerWidth, snapshot);
        graphics.flush();
        graphics.pose().popPose();
    }

    // ---------------------------------------------------------------------------------------------
    // 按总体进度从左向右点亮城墙，施工前沿绘制闪动的火炬。

    // ---------------------------------------------------------------------------------------------

    private static void drawBand(GuiGraphics graphics, int x, int y, int width, int height,
                                 PrewarmProgress.Snapshot snapshot) {
        graphics.fill(x, y, x + width, y + height, BAND_BG);
        int litWidth = Math.round(width * snapshot.overallPercent() / 100.0F);
        if (band == null || !band.matches(width, height)) band = new WallLoadingBand(width, height);
        band.draw(litWidth, (left, top, right, bottom, color) ->
                graphics.fill(x + left, y + top, x + right, y + bottom, color));
        int column = Math.clamp(litWidth, 0, width - 6);
        drawTorch(graphics, x + column, y + band.wallTop(column) - 5, snapshot);
    }

    /** 在已完成区间的墙顶前沿绘制施工火炬。 */
    private static void drawTorch(GuiGraphics graphics, int cx, int wallTop,
                                  PrewarmProgress.Snapshot snapshot) {
        // 按实际时间轻微改变火焰亮度。
        long t = snapshot.elapsedMillis() / 90L;
        boolean hot = (t % 2L) == 0L;
        int flame = hot ? TORCH_HOT : TORCH_LIT;
        // 火炬底部位于施工前沿墙顶上方。
        int fx = cx;
        int fy = wallTop + (int) (t % 2L);
        // 火焰后方叠加柔和光晕。
        graphics.fill(fx - 4, fy - 4, fx + 6, fy + 6, TORCH_GLOW);
        graphics.fill(fx, fy, fx + 3, fy + 3, flame);
        if (hot) {
            graphics.fill(fx, fy - 2, fx + 2, fy, flame);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 阶段节点依次相连，完成为绿色，当前为金色呼吸环，等待为灰色空心。

    // ---------------------------------------------------------------------------------------------

    private static void drawStepper(GuiGraphics graphics, int x, int y, int width,
                                    PrewarmProgress.Snapshot snapshot) {
        var stages = PrewarmUiModel.stages();
        int count = stages.size();
        // 节点按工序等距排布，连线也按工序推进，避免加权总百分比跨过未开始的节点。
        int lineY = y + 5;
        graphics.fill(x, lineY, x + width, lineY + 1, STEP_PENDING);
        int current = stages.indexOf(snapshot.stage());
        if (current > 0) graphics.fill(x, lineY, x + width * current / (count - 1), lineY + 1, THEME);
        // 节点标工序，下面的细条与顶部百分比共用总进度，分段规划和保护确认也能推动它。
        int barY = lineY + 7;
        graphics.fill(x, barY, x + width, barY + 1, STEP_PENDING);
        int filled = Math.round(width * snapshot.overallPercent() / 100F);
        if (filled > 0) graphics.fill(x, barY, x + filled, barY + 1, snapshot.failed() ? STEP_FAILED : THEME);
        for (int i = 0; i < count; i++) {
            int cx = x + width * i / (count - 1);
            var stage = stages.get(i);
            if (PrewarmUiModel.failed(stage, snapshot)) {
                for (int offset = -3; offset <= 3; offset++) {
                    graphics.fill(cx + offset, lineY + offset, cx + offset + 1, lineY + offset + 1, STEP_FAILED);
                    graphics.fill(cx + offset, lineY - offset, cx + offset + 1, lineY - offset + 1, STEP_FAILED);
                }
            } else if (PrewarmUiModel.complete(stage, snapshot)) {
                drawCheck(graphics, cx, lineY, STEP_DONE);
            } else if (PrewarmUiModel.running(stage, snapshot)) {
                drawPulse(graphics, cx, lineY, THEME);
            } else {
                drawHollow(graphics, cx, lineY, STEP_PENDING);
            }
        }
    }

    private static void drawCheck(GuiGraphics graphics, int cx, int cy, int color) {
        // 绿色圆点配合深色缺口表示完成。
        drawDot(graphics, cx, cy, 4, color);
        graphics.fill(cx - 1, cy, cx, cy + 2, 0xFF0E2A14);
        graphics.fill(cx, cy + 1, cx + 2, cy - 1, 0xFF0E2A14);
    }

    private static void drawPulse(GuiGraphics graphics, int cx, int cy, int color) {
        // 外环在两种金色之间渐变。
        long t = System.currentTimeMillis() / 240L;
        int ring = (t % 2L) == 0L ? color : TORCH_HOT;
        drawRing(graphics, cx, cy, 4, ring);
        drawDot(graphics, cx, cy, 2, color);
    }

    private static void drawHollow(GuiGraphics graphics, int cx, int cy, int color) {
        drawRing(graphics, cx, cy, 3, color);
    }

    // ---------------------------------------------------------------------------------------------
    // 基础绘制方法。
    // ---------------------------------------------------------------------------------------------

    private static void drawDot(GuiGraphics graphics, int cx, int cy, int radius, int color) {
        graphics.fill(cx - radius, cy - radius + 1, cx + radius, cy + radius - 1, color);
        graphics.fill(cx - radius + 1, cy - radius, cx + radius - 1, cy + radius, color);
    }

    private static void drawRing(GuiGraphics graphics, int cx, int cy, int radius, int color) {
        graphics.fill(cx - radius, cy - radius + 1, cx - radius + 1, cy + radius - 1, color);
        graphics.fill(cx + radius - 1, cy - radius + 1, cx + radius, cy + radius - 1, color);
        graphics.fill(cx - radius + 1, cy - radius, cx + radius - 1, cy - radius + 1, color);
        graphics.fill(cx - radius + 1, cy + radius - 1, cx + radius - 1, cy + radius, color);
    }

    /** 固定七行。缩小过长的单行时保留数字和单位，其他行及上方动画不受影响。 */
    private static void drawDetails(GuiGraphics graphics, Font font, int x, int y, int width,
                                    PrewarmProgress.Snapshot snapshot) {
        var panel = WallLoadingPanel.from(snapshot);
        int primary = width * 31 / 100;
        int secondary = width * 71 / 100;
        int label = 58;
        int accent = snapshot.failed() ? STEP_FAILED : ACCENT;
        drawFitted(graphics, font, panel.heading(), x, y, primary - 5, accent);
        drawFitted(graphics, font, panel.primary(), x + primary, y, secondary - primary - 5, ACCENT);
        drawFitted(graphics, font, panel.secondary(), x + secondary, y, width - secondary, ACCENT);
        Component elapsed = WallLoadingPanel.text("time");
        int timeWidth = Math.min(width / 2, font.width(elapsed));
        drawFitted(graphics, font, elapsed, x, y + 14, timeWidth, TEXT_MUTED);
        graphics.drawString(font, WallLoadingPanel.clock(snapshot.elapsedMillis()), x + timeWidth + 8, y + 14, 0xFFD8C9A0, false);
        drawRow(graphics, font, x, y + 32, width, label, panel.first());
        drawRow(graphics, font, x, y + 46, width, label, panel.second());
        graphics.fill(x, y + 60, x + width, y + 61, CARD_BORDER);
        drawRow(graphics, font, x, y + 67, width, label, WallLoadingPanel.sampling(snapshot));
        drawRow(graphics, font, x, y + 80, width, label, WallLoadingPanel.workers(snapshot));
        drawFitted(graphics, font, WallLoadingPanel.text("operation"), x, y + 93, label - 4, accent);
        drawFitted(graphics, font, panel.operation(), x + label, y + 93, width - label, snapshot.failed() ? accent : TEXT_PRIMARY);
    }

    private static void drawRow(GuiGraphics graphics, Font font, int x, int y, int width, int label,
                                WallLoadingPanel.Row row) {
        drawFitted(graphics, font, row.label(), x, y, label - 4, TEXT_MUTED);
        drawFitted(graphics, font, row.value(), x + label, y, width - label, TEXT_SECONDARY);
    }

    private static void drawFitted(GuiGraphics graphics, Font font, Component text,
                                   int x, int y, int maxWidth, int color) {
        if (maxWidth <= 0) return;
        int measured = font.width(text);
        if (measured <= maxWidth) {
            graphics.drawString(font, text, x, y, color, false);
            return;
        }
        float scale = (float) maxWidth / measured;
        graphics.pose().pushPose();
        graphics.pose().translate(x, y + (1 - scale) * font.lineHeight / 2, 0);
        graphics.pose().scale(scale, scale, 1F);
        graphics.drawString(font, text, 0, 0, color, false);
        graphics.pose().popPose();
    }
}
