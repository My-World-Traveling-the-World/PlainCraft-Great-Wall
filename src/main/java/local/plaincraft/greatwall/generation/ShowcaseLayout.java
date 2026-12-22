package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.GreatWallMod;

/** 超平坦展台启动期占地表，在盖章前对重叠构件输出具名警告。 */
public final class ShowcaseLayout {
    public record Rect(String name, int minX, int minZ, int maxX, int maxZ) {
        public boolean intersects(Rect other) {
            return minX <= other.maxX && other.minX <= maxX
                    && minZ <= other.maxZ && other.minZ <= maxZ;
        }
        public long area() {
            return (long) (maxX - minX + 1) * (maxZ - minZ + 1);
        }
    }

    private static final List<Rect> RECTS = new ArrayList<>();

    private ShowcaseLayout() {
    }

    public static void reset() {
        RECTS.clear();
    }

    public static void add(String name, int minX, int minZ, int maxX, int maxZ) {
        Rect candidate = new Rect(name, minX, minZ, maxX, maxZ);
        for (Rect existing : RECTS) {
            if (candidate.intersects(existing)) {
                GreatWallMod.LOGGER.warn(
                        "[GreatWall:wonder] SHOWCASE_OVERLAP {} {} and {} {}",
                        name, candidate, existing.name(), existing);
            }
        }
        RECTS.add(candidate);
    }

    public static List<Rect> rectangles() {
        return List.copyOf(RECTS);
    }
}
