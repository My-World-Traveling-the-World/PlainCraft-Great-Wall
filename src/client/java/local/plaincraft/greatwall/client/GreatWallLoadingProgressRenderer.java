package local.plaincraft.greatwall.client;

import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.lifecycle.PrewarmUiModel;
import local.plaincraft.greatwall.lifecycle.LoadingCardLayout;
import local.plaincraft.greatwall.lifecycle.WallLoadingBand;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;

/**
 * 在世界加载界面绘制长城预热进度卡片，统一展示阶段、计数和当前状态。
 * 详情始终展开，长阶段同时显示处理速率和剩余时间估计。
 */
public final class GreatWallLoadingProgressRenderer {
    private static final int PADDING = 10;
    private static final int LINE = 12;
    private static final int CARD_BACKGROUND = 0xFF10131A;
    private static final int CARD_BORDER = 0xFF404B5A;
    private static final int TEXT_PRIMARY = 0xFFFFFFFF;
    private static final int TEXT_SECONDARY = 0xFFB7C0CC;
    private static final int TEXT_MUTED = 0xFF8D97A6;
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
        LoadingCardLayout layout = LoadingCardLayout.fit(screenWidth, screenHeight, 280, detailLineCount(snapshot));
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
        String pct = "≈" + snapshot.overallPercent() + "%";
        graphics.drawString(font, pct, right - PADDING - font.width(pct), y, TEXT_MUTED, false);
        Component stageName = workName(snapshot);
        // 主阶段文案可能较长，限定在标题与百分比之间，避免小屏文字相互覆盖。
        int stageX = x + 10 + font.width(title) + 8;
        drawFitted(graphics, font, stageName, stageX, y,
                Math.max(0, right - PADDING - font.width(pct) - 6 - stageX),
                snapshot.failed() ? STEP_FAILED : TEXT_SECONDARY);

        y += LINE;
        drawBand(graphics, x, y, innerWidth, layout.bandHeight(), snapshot);

        y += layout.bandHeight() + 6;
        drawStepper(graphics, x, y, innerWidth, snapshot);

        y += LINE + 4;
        Component status = statusLine(snapshot);
        drawFitted(graphics, font, status, x, y, innerWidth, snapshot.failed() ? STEP_FAILED : TEXT_PRIMARY);

        y += LINE;
        Component eta = etaLine(snapshot);
        drawFitted(graphics, font, eta, x, y, innerWidth, TEXT_MUTED);

        y += LINE + 4;
        drawDetail(graphics, font, snapshot, x, y, innerWidth);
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
    // 状态文本。
    // ---------------------------------------------------------------------------------------------

    private static Component stageLabel(PrewarmProgress.Stage stage) {
        return Component.translatable(LANG + "stage." + stage.name().toLowerCase(java.util.Locale.ROOT));
    }

    // 保留当前子步骤到失败画面，编译与发布前的工作都没有区块分母。
    private static Component workName(PrewarmProgress.Snapshot snapshot) {
        return switch (snapshot.stage()) {
            case ROOT_SEARCH -> Component.translatable(LANG + "root." + PrewarmUiModel.rootStep(snapshot.rootPhase()));
            case COMPILE -> snapshot.compileStep() == PrewarmProgress.CompileStep.CAP_EVIDENCE && snapshot.cap().round() > 0
                    ? Component.translatable(LANG + "compile.supplement")
                    : Component.translatable(LANG + "compile." + snapshot.compileStep().name().toLowerCase(java.util.Locale.ROOT));
            case DONE -> Component.translatable(LANG + "status_done");
            default -> stageLabel(snapshot.stage());
        };
    }

    private static Component statusLine(PrewarmProgress.Snapshot snapshot) {
        if (snapshot.failed()) return Component.translatable(LANG + "failed_at", workName(snapshot));
        return switch (snapshot.stage()) {
            case ROOT_SEARCH -> {
                if (snapshot.rootPhase() == PrewarmProgress.ROOT_MACRO_SURVEY) {
                    yield Component.translatable(LANG + "status_macro", snapshot.rootCandidate(), snapshot.rootTotal());
                }
                if (snapshot.rootPhase() == PrewarmProgress.ROOT_ENDPOINT_GROUND)
                    yield Component.translatable(LANG + "status_endpoint_ground", snapshot.rootCandidate(), snapshot.rootTotal());
                if (snapshot.rootPhase() == 4 && snapshot.structureTotal() > 0) {
                    yield Component.translatable("plaincraft.great_wall.loading_progress.status_structure",
                            snapshot.structureCandidate(), snapshot.structureTotal());
                }
                if (snapshot.rootPhase() == 0 && snapshot.rootTotal() > 0) {
                    yield Component.translatable("plaincraft.great_wall.loading_progress.status_root",
                            snapshot.rootCandidate(), snapshot.rootTotal());
                }
                yield workName(snapshot);
            }
            case STRUCTURE_SCAN -> snapshot.subTotal() > 0
                    ? Component.translatable("plaincraft.great_wall.loading_progress.status_scan",
                            snapshot.subDone(), snapshot.subTotal())
                    : Component.translatable("plaincraft.great_wall.loading_progress.status_scan_unknown");
            case FINE_SAMPLE -> Component.translatable(LANG + "status_segments_sample",
                    snapshot.completed(), snapshot.total(), snapshot.subDone());
            case PREWARM -> snapshot.total() > 0
                    ? Component.translatable("plaincraft.great_wall.loading_progress.status_prewarm",
                            snapshot.completed(), snapshot.total())
                    : Component.translatable("plaincraft.great_wall.loading_progress.status_prewarm_unknown");
            case COMPILE -> compileLine(snapshot);
            case DONE -> snapshot.subTotal() > 0 ? Component.translatable(LANG + "status_guard",
                    snapshot.subDone(), snapshot.subTotal()) : workName(snapshot);
            case BACKFILL -> workName(snapshot);
        };
    }

    private static Component compileLine(PrewarmProgress.Snapshot snapshot) {
        if (snapshot.subTotal() <= 0) return workName(snapshot);
        var cap = snapshot.cap();
        return switch (snapshot.compileStep()) {
            case CAP_EVIDENCE -> cap.round() > 0
                    ? Component.translatable(LANG + "status_supplement", cap.round(), cap.completed(), cap.requested(), cap.reused())
                    : Component.translatable(LANG + "status_cap", cap.pass(), snapshot.subDone(), snapshot.subTotal());
            case PUBLISH_CHUNKS -> Component.translatable(LANG + "status_compile", snapshot.compiled(), snapshot.subTotal(),
                    snapshot.subDone(), snapshot.subTotal());
            default -> workName(snapshot);
        };
    }

    private static Component etaLine(PrewarmProgress.Snapshot snapshot) {
        if (snapshot.stage() == PrewarmProgress.Stage.COMPILE)
            return Component.translatable(LANG + "elapsed_step", formatDuration(snapshot.compileStepElapsedMillis()),
                    formatDuration(snapshot.elapsedMillis()));
        // 只显示已用时间：早期阶段没有可靠的剩余估算，显示 "--" 或跳动的时间反而让人以为卡了。
        // 走 formatDuration 而不是裸秒数：elapsedSeconds() 带小数，直接打印会得到「已用 4.1」这种缺单位读数。
        return Component.translatable("plaincraft.great_wall.loading_progress.elapsed_only",
                formatDuration(snapshot.elapsedMillis()));
    }

    private static int detailLineCount(PrewarmProgress.Snapshot snapshot) {
        // 每阶段占一行，另加通道与汇总信息。
        return PrewarmUiModel.stages().size() + 2;
    }

    private static int drawDetail(GuiGraphics graphics, Font font, PrewarmProgress.Snapshot snapshot,
                                  int x, int y, int width) {
        var stages = PrewarmUiModel.stages();
        for (var stage : stages) {
            Component line = detailLine(stage, snapshot);
            int color = PrewarmUiModel.failed(stage, snapshot) ? STEP_FAILED
                    : PrewarmUiModel.complete(stage, snapshot) ? STEP_DONE
                    : PrewarmUiModel.running(stage, snapshot) ? TEXT_SECONDARY : TEXT_MUTED;
            drawFitted(graphics, font, line, x, y, width, color);
            y += LINE;
        }
        Component terrain = Component.translatable(LANG + "detail_terrain",
                snapshot.subFor(PrewarmProgress.Stage.PREWARM)[0],
                snapshot.subFor(PrewarmProgress.Stage.PREWARM)[1]);
        drawFitted(graphics, font, terrain, x, y, width, TEXT_MUTED);
        y += LINE;
        Component lanes = Component.translatable("plaincraft.great_wall.loading_progress.detail_lanes",
                snapshot.activeLanes() < 0 ? "?" : snapshot.activeLanes(), snapshot.lanes());
        drawFitted(graphics, font, lanes, x, y, width, TEXT_MUTED);
        return y + LINE;
    }

    /** 绘制当前阶段进度，精采样附带处理速率与剩余时间估计。 */
    private static Component progressLine(PrewarmProgress.Stage stage, String key,
                                          PrewarmProgress.Snapshot snapshot, int done, int total) {
        // 先显示实际完成列数。其他段仍在选楼址时，总占地尚未确定，不能算剩余时间。
        if (stage == PrewarmProgress.Stage.FINE_SAMPLE && done > total)
            return Component.translatable(key + "_indeterminate", done);
        if (total <= 0) return Component.translatable(key + "_unknown");
        long elapsedMs = snapshot.workElapsedMillis(stage);
        // 两个长阶段附带速率和剩余时间，其他阶段显示计数。

        boolean rateWorthy = stage == PrewarmProgress.Stage.FINE_SAMPLE
                || stage == PrewarmProgress.Stage.STRUCTURE_SCAN;
        // 尾段易转为少数慢候选，全程均速已不代表剩余工作；只显示真实的完成数。
        if (stage == PrewarmProgress.Stage.STRUCTURE_SCAN && done * 50L >= total * 49L) {
            return Component.translatable(key, done, total);
        }
        if (!rateWorthy || done <= 0 || total <= done || elapsedMs < 1000L) {
            return Component.translatable(key, done, total);
        }
        // 每秒不足一列也是有效速度，不能强行抬成一列/秒并缩短ETA。
        double rate = done * 1000.0 / elapsedMs;
        long etaMs = (long) Math.ceil((total - done) * 1000.0 / rate);
        String rateKey = stage == PrewarmProgress.Stage.FINE_SAMPLE
                ? "plaincraft.great_wall.loading_progress.detail.fine_sample_rate"
                : "plaincraft.great_wall.loading_progress.detail.structure_scan_rate";
        return Component.translatable(rateKey, done, total, String.format(java.util.Locale.ROOT, "%.1f", rate), formatDuration(etaMs));
    }

    private static Component detailLine(PrewarmProgress.Stage stage, PrewarmProgress.Snapshot snapshot) {
        // 保留已完成工序的计数，进行中与等待中则各自显示真实的工序名。
        if (PrewarmUiModel.failed(stage, snapshot)) return stage == PrewarmProgress.Stage.COMPILE
                ? compileLine(snapshot) : statusLine(snapshot);
        if (!PrewarmUiModel.complete(stage, snapshot) && !PrewarmUiModel.running(stage, snapshot)) {
            return Component.translatable(LANG + "waiting_stage", stageLabel(stage));
        }
        String key = LANG + "detail." + stage.name().toLowerCase(java.util.Locale.ROOT);
        return switch (stage) {
            case ROOT_SEARCH -> PrewarmUiModel.complete(stage, snapshot)
                    ? Component.translatable(LANG + "root.selected") : statusLine(snapshot);
            case STRUCTURE_SCAN, FINE_SAMPLE, COMPILE -> {
                int[] own = snapshot.subFor(stage);
                if (stage == PrewarmProgress.Stage.COMPILE && PrewarmUiModel.running(stage, snapshot)) yield statusLine(snapshot);
                if (own[0] > 0 || own[1] > 0) yield progressLine(stage, key, snapshot, own[0], own[1]);
                if (PrewarmUiModel.complete(stage, snapshot)) yield Component.translatable(LANG + "stage_finished", stageLabel(stage));
                yield PrewarmUiModel.running(stage, snapshot) && stage == PrewarmProgress.Stage.COMPILE
                        ? workName(snapshot) : Component.translatable(key + "_unknown");
            }
            case PREWARM -> snapshot.total() > 0
                    ? Component.translatable(key, snapshot.completed(), snapshot.total())
                    : Component.translatable(key + "_unknown");
            case BACKFILL -> stageLabel(stage);
            case DONE -> PrewarmUiModel.complete(stage, snapshot) ? Component.translatable(key) : statusLine(snapshot);
        };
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

    private static void drawFitted(GuiGraphics graphics, Font font, Component text,
                                   int x, int y, int maxWidth, int color) {
        String raw = text.getString();
        if (font.width(raw) <= maxWidth) {
            graphics.drawString(font, raw, x, y, color, false);
            return;
        }
        String clipped = font.plainSubstrByWidth(raw, Math.max(0, maxWidth - font.width("...")));
        graphics.drawString(font, clipped + "...", x, y, color, false);
    }

    private static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        if (seconds >= 60L) {
            return String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60L, seconds % 60L);
        }
        return seconds + "s";
    }
}
