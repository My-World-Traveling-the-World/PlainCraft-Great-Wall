package local.plaincraft.greatwall.lifecycle;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntUnaryOperator;

/** 按画布尺寸缓存山景和墙体，将相邻同高像素列合并为矩形。 */
public final class WallLoadingBand {
    @FunctionalInterface
    public interface Painter {
        void fill(int left, int top, int right, int bottom, int color);
    }

    private record Rectangle(int left, int top, int right, int bottom, int color) {}
    private final int width, height;
    private final int[] ridge;
    private final List<Rectangle> backdrop;
    private final List<Rectangle> brightWall;

    public WallLoadingBand(int width, int height) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("画布尺寸必须为正数");
        this.width = width;
        this.height = height;
        ridge = new int[width];
        for (int i = 0; i < width; i++) {
            double t = i / (double) width;
            ridge[i] = height - 25 - (int) Math.round(
                    8 * Math.sin(t * Math.PI * 2.0) + 5 * Math.sin(t * Math.PI * 5.0));
        }
        var background = new ArrayList<Rectangle>();
        mountain(background, 42, 3, 7, 0xFF141920);
        mountain(background, 27, 4, 9, 0xFF182029);
        mountain(background, 15, 3, 7, 0xFF1C222E);
        wall(background, 0xFF7A6430, 0xFF7A6430);
        backdrop = List.copyOf(background);
        var bright = new ArrayList<Rectangle>();
        wall(bright, 0xFFE8B84C, 0xFF8A6E28);
        towerDetail(bright, width / 3);
        towerDetail(bright, width * 2 / 3);
        brightWall = List.copyOf(bright);
    }

    public boolean matches(int width, int height) { return this.width == width && this.height == height; }

    /** 火炬使用画布内横坐标及同一份墙顶数据，平移卡片不会改变相对高度。 */
    public int wallTop(int column) { return ridge[Math.clamp(column, 0, width - 1)]; }

    public void draw(int litWidth, Painter painter) {
        paint(backdrop, width, painter);
        paint(brightWall, Math.clamp(litWidth, 0, width), painter);
    }

    private static void paint(List<Rectangle> rectangles, int limit, Painter painter) {
        for (var rectangle : rectangles) {
            int right = Math.min(limit, rectangle.right());
            if (right > rectangle.left()) painter.fill(rectangle.left(), rectangle.top(),
                    right, rectangle.bottom(), rectangle.color());
        }
    }

    private void mountain(List<Rectangle> target, int lift, int f1, int f2, int color) {
        columns(target, i -> {
            double t = i / (double) width;
            return height - lift - (int) Math.round(
                    14 * Math.abs(Math.sin(t * Math.PI * f1)) + 8 * Math.abs(Math.sin(t * Math.PI * f2)));
        }, i -> height, color);
    }

    private void wall(List<Rectangle> target, int color, int shade) {
        columns(target, i -> ridge[i], i -> ridge[i] + 3, color);
        columns(target, i -> ridge[i] + 3, i -> ridge[i] + 5, shade);
        columns(target, i -> i % 3 == 0 ? ridge[i] - 2 : 0, i -> i % 3 == 0 ? ridge[i] : 0, color);
        columns(target, i -> tower(i) ? ridge[i] - 15 : 0, i -> tower(i) ? ridge[i] : 0, color);
    }

    private boolean tower(int i) {
        return Math.abs(i - width / 3) <= 4 || Math.abs(i - width * 2 / 3) <= 4;
    }

    private void towerDetail(List<Rectangle> target, int center) {
        int top = ridge[center];
        target.add(new Rectangle(center - 1, top - 4, center + 2, top, 0xFF10141C));
        target.add(new Rectangle(center, top - 5, center + 1, top - 4, 0xFF10141C));
        target.add(new Rectangle(center - 1, top - 9, center, top - 7, 0xFF10141C));
        target.add(new Rectangle(center + 1, top - 9, center + 2, top - 7, 0xFF10141C));
        target.add(new Rectangle(center, top - 20, center + 1, top - 13, 0xFFD98A3C));
        target.add(new Rectangle(center + 1, top - 20, center + 5, top - 18, 0xFFD98A3C));
    }

    /** 合并前后覆盖的像素完全相同，装饰只随尺寸变化重建。 */
    private void columns(List<Rectangle> target, IntUnaryOperator top, IntUnaryOperator bottom, int color) {
        int start = 0, y1 = top.applyAsInt(0), y2 = bottom.applyAsInt(0);
        for (int i = 1; i <= width; i++) {
            int nextTop = i == width ? 0 : top.applyAsInt(i);
            int nextBottom = i == width ? 0 : bottom.applyAsInt(i);
            if (i < width && y1 == nextTop && y2 == nextBottom) continue;
            if (y2 > y1) target.add(new Rectangle(start, y1, i, y2, color));
            start = i;
            y1 = nextTop;
            y2 = nextBottom;
        }
    }
}
