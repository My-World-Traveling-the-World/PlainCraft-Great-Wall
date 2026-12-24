package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

/** 与独立逐像素参考比较，防止合并绘制改变山景或越过进度前沿。 */
class WallLoadingBandTest {
    @Test void cachedRectanglesPreserveEveryPixelAtDifferentSizesAndProgress() {
        for (int width : new int[] {260, 500, 840}) {
            for (int height : new int[] {64, 96, 120}) {
                var band = new WallLoadingBand(width, height);
                for (int percent : new int[] {0, 1, 33, 66, 99, 100}) {
                    int lit = Math.round(width * percent / 100F);
                    var actual = new Canvas(width, height);
                    band.draw(lit, actual);
                    var reference = new Canvas(width, height);
                    reference(reference, width, height, lit);
                    assertArrayEquals(reference.pixels, actual.pixels, width + "x" + height + " " + percent);
                    assertTrue(actual.calls < reference.calls * 0.6, "矩形合并应显著减少提交次数");
                    if (height == 120 && percent == 100) {
                        System.out.println("WALL_CARD_FILLS width=" + width + " before=" + reference.calls + " after=" + actual.calls);
                    }
                }
                for (int i : new int[] {0, width / 3, width / 2, width - 6}) {
                    assertEquals(ridge(i, width, height), band.wallTop(i));
                }
            }
        }
    }

    private static void reference(Canvas canvas, int width, int height, int lit) {
        int[] lifts = {42, 27, 15}, first = {3, 4, 3}, second = {7, 9, 7};
        int[] colors = {0xFF141920, 0xFF182029, 0xFF1C222E};
        for (int layer = 0; layer < 3; layer++) {
            for (int i = 0; i < width; i++) {
                double t = i / (double) width;
                int top = height - lifts[layer] - (int) Math.round(
                        14 * Math.abs(Math.sin(t * Math.PI * first[layer]))
                                + 8 * Math.abs(Math.sin(t * Math.PI * second[layer])));
                canvas.fill(i, top, i + 1, height, colors[layer]);
            }
        }
        wall(canvas, width, height, width, 0xFF7A6430, 0xFF7A6430);
        wall(canvas, width, height, lit, 0xFFE8B84C, 0xFF8A6E28);
        WallLoadingBand.Painter clipped = (left, top, right, bottom, color) -> {
            if (left < lit) canvas.fill(left, top, Math.min(lit, right), bottom, color);
        };
        for (int center : new int[] {width / 3, width * 2 / 3}) {
            int top = ridge(center, width, height);
            clipped.fill(center - 1, top - 4, center + 2, top, 0xFF10141C);
            clipped.fill(center, top - 5, center + 1, top - 4, 0xFF10141C);
            clipped.fill(center - 1, top - 9, center, top - 7, 0xFF10141C);
            clipped.fill(center + 1, top - 9, center + 2, top - 7, 0xFF10141C);
            clipped.fill(center, top - 20, center + 1, top - 13, 0xFFD98A3C);
            clipped.fill(center + 1, top - 20, center + 5, top - 18, 0xFFD98A3C);
        }
    }

    private static void wall(Canvas canvas, int width, int height, int limit, int color, int shade) {
        for (int i = 0; i < limit; i++) {
            int top = ridge(i, width, height);
            canvas.fill(i, top, i + 1, top + 3, color);
            canvas.fill(i, top + 3, i + 1, top + 5, shade);
            if (i % 3 == 0) canvas.fill(i, top - 2, i + 1, top, color);
            if (Math.abs(i - width / 3) <= 4 || Math.abs(i - width * 2 / 3) <= 4) {
                canvas.fill(i, top - 15, i + 1, top, color);
            }
        }
    }

    private static int ridge(int i, int width, int height) {
        double t = i / (double) width;
        return height - 25 - (int) Math.round(
                8 * Math.sin(t * Math.PI * 2) + 5 * Math.sin(t * Math.PI * 5));
    }

    private static final class Canvas implements WallLoadingBand.Painter {
        private final int width, height;
        private final int[] pixels;
        private int calls;
        Canvas(int width, int height) {
            this.width = width;
            this.height = height;
            pixels = new int[width * height];
        }
        @Override public void fill(int left, int top, int right, int bottom, int color) {
            calls++;
            for (int y = Math.max(0, top); y < Math.min(height, bottom); y++) {
                for (int x = Math.max(0, left); x < Math.min(width, right); x++) pixels[y * width + x] = color;
            }
        }
    }
}
