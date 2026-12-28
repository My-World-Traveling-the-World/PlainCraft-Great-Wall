package local.plaincraft.greatwall.compat.erdtree;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.Bounds;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerLevel;

/** 服务端在主世界 LOAD 完成后冻结各巨构的实际布局。选线、落块和重开补建共用这份只读快照。 */
public record SanctuaryAvoidance(List<Circle> circles) {
    private record Source(String modId, String legacyClass) {}
    private static final List<Source> SOURCES = List.of(
            new Source("plaincraft_erdtree_sanctuary", "local.plaincraft.erdtreesanctuary.GoldenErdtreeSanctuaryMod"),
            new Source("ac_nailong_1", "local.plaincraft.acnailong1.GoldenErdtreeSanctuaryMod"));
    private static final SanctuaryAvoidance NONE = new SanctuaryAvoidance(List.of());

    public record Circle(long centerX, long centerZ, long radiusBlocks, boolean snapshotChunks) {
        public Circle(long centerX, long centerZ, long radiusBlocks) {
            this(centerX, centerZ, radiusBlocks, false);
        }

        public Circle {
            if (radiusBlocks <= 0) throw new IllegalArgumentException("non-positive avoidance radius");
        }

        private boolean contains(long x, long z) {
            return insideRadius(x, z) || snapshotChunks && insideRadius(chunkCenter(x), chunkCenter(z));
        }

        private boolean insideRadius(long x, long z) {
            double dx = (double) x - centerX, dz = (double) z - centerZ;
            return dx * dx + dz * dz <= (double) radiusBlocks * radiusBlocks;
        }

        private static long chunkCenter(long coordinate) {
            return (coordinate >> 4) * 16 + 8;
        }
    }

    public SanctuaryAvoidance {
        circles = List.copyOf(circles);
    }

    public SanctuaryAvoidance(long centerX, long centerZ, long radiusBlocks) {
        this(radiusBlocks == 0 ? List.of() : List.of(new Circle(centerX, centerZ, radiusBlocks)));
    }

    public static SanctuaryAvoidance none() { return NONE; }
    public boolean active() { return !circles.isEmpty(); }

    public boolean contains(int x, int z) {
        for (var circle : circles) if (circle.contains(x, z)) return true;
        return false;
    }

    /** 整座建筑碰到保护圆或快照区块时保留完整，最大边界按方块半开区间处理。 */
    public boolean intersects(Bounds bounds) {
        return intersects(bounds.minX(), bounds.minZ(), bounds.maxXExclusive(), bounds.maxZExclusive());
    }

    public boolean intersects(int minX, int minZ, int maxXExclusive, int maxZExclusive) {
        for (var circle : circles) {
            // 到圆心最近的列也落在盒内能触及的最近区块中。圆心在区块边界时两侧中心等距。
            long x = Math.clamp(circle.centerX(), (long) minX, maxXExclusive - 1L);
            long z = Math.clamp(circle.centerZ(), (long) minZ, maxZExclusive - 1L);
            if (circle.contains(x, z)) return true;
        }
        return false;
    }

    public boolean intersectsCorridor(double x, double z, double vx, double vz, boolean ray, int margin) {
        var corridor = new Corridor(x, z, vx, vz, ray, margin);
        for (var circle : circles) if (corridor.touches(circle)) return true;
        return false;
    }

    private record Corridor(double x, double z, double vx, double vz, boolean ray, int margin) {
        private double distanceSquared(double px, double pz) {
            double dx = px - x, dz = pz - z;
            double squared = vx * vx + vz * vz;
            double t = squared == 0 ? 0 : Math.clamp((dx * vx + dz * vz) / squared, 0,
                    ray ? Double.POSITIVE_INFINITY : 1);
            double acrossX = dx - t * vx, acrossZ = dz - t * vz;
            return acrossX * acrossX + acrossZ * acrossZ;
        }

        private boolean touches(Circle circle) {
            double distance = distanceSquared(circle.centerX(), circle.centerZ());
            long radius = circle.radiusBlocks();
            double minimum = radius + margin;
            if (distance <= minimum * minimum) return true;
            // 只有贴近圆周的候选需要查注入边缘。区块中心到最远列的距离仅用于快速排除。
            double limit = minimum + Math.sqrt(8 * 8 + 8 * 8);
            if (!circle.snapshotChunks() || distance > limit * limit) return false;
            // 同一排被注入的区块连续，按中心落在圆内的最左、最右区块还原实际列范围。
            long last = circle.centerZ() + radius;
            for (long cz = Circle.chunkCenter(circle.centerZ() - radius); cz <= last; cz += 16) {
                long dz = cz - circle.centerZ();
                long widthSquared = radius * radius - dz * dz;
                if (widthSquared < 0) continue;
                long halfWidth = (long) Math.sqrt(widthSquared);
                long left = Math.ceilDiv(circle.centerX() - halfWidth - 8, 16) * 16;
                long right = Math.floorDiv(circle.centerX() + halfWidth - 8, 16) * 16 + 15;
                if (left <= right && touchesRow(left, cz - 8, right, cz + 7)) return true;
            }
            return false;
        }

        private boolean touchesRow(long left, long top, long right, long bottom) {
            // 主轴已在圆外 960 格以上，和区块排分离。最近点对必含矩形角点或轴端点。
            double bound = (double) margin * margin;
            return distanceSquared(left, top) <= bound || distanceSquared(left, bottom) <= bound
                    || distanceSquared(right, top) <= bound || distanceSquared(right, bottom) <= bound
                    || nearBox(x, z, left, top, right, bottom, bound)
                    || !ray && nearBox(x + vx, z + vz, left, top, right, bottom, bound);
        }

        private static boolean nearBox(double px, double pz, long left, long top, long right, long bottom,
                                       double bound) {
            double dx = px - Math.clamp(px, left, right), dz = pz - Math.clamp(pz, top, bottom);
            return dx * dx + dz * dz <= bound;
        }
    }

    public static SanctuaryAvoidance of(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        if (level.getServer() == null) return none();
        var loader = FabricLoader.getInstance();
        return freeze(level, loader::isModLoaded, loader.getObjectShare()::get);
    }

    static SanctuaryAvoidance freeze(ServerLevel level, Predicate<String> loaded, Function<String, Object> shared) {
        var circles = new ArrayList<Circle>(SOURCES.size());
        for (var source : SOURCES) {
            if (!loaded.test(source.modId())) continue;
            try {
                var provider = shared.apply(source.modId() + ":bounds_v1");
                // 已注册的提供方返回 null 表示本世界未启用，不能再拿默认 (0, 0) 作为圆心。
                var bounds = provider == null ? legacyBounds(level, source.legacyClass()) : bounds(level, provider);
                if (bounds == null) continue;
                if (bounds.length != 3 && bounds.length != 4)
                    throw new IllegalArgumentException("expected centerX, centerZ, radius[, snapshotChunkSize]");
                circles.add(new Circle(bounds[0], bounds[1], bounds[2], bounds.length == 4 && bounds[3] == 16));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                throw new WallFailure(FailureCode.UNSUPPORTED_ADAPTER,
                        "无法读取巨构的保护范围 " + source.modId(), failure);
            }
        }
        return circles.isEmpty() ? none() : new SanctuaryAvoidance(circles);
    }

    @SuppressWarnings("unchecked")
    private static int[] bounds(ServerLevel level, Object provider) {
        return ((Function<ServerLevel, int[]>) provider).apply(level);
    }

    /** 兼容尚未发布 bounds_v1 的旧包。只读其已初始化的布局和本版本的过渡带外半径。 */
    private static int[] legacyBounds(ServerLevel level, String className) throws ReflectiveOperationException {
        var mod = Class.forName(className);
        var data = mod.getMethod("data", ServerLevel.class).invoke(null, level);
        if (!Boolean.TRUE.equals(data.getClass().getMethod("initialized").invoke(data))) return null;
        var layout = data.getClass().getMethod("layout").invoke(data);
        var type = layout.getClass();
        int x = (int) type.getMethod("centerX").invoke(layout);
        int z = (int) type.getMethod("centerZ").invoke(layout);
        int radius = type.getField("MAX_RADIUS").getInt(null);
        try {
            if (Boolean.TRUE.equals(data.getClass().getMethod("snapshotInjected").invoke(data)))
                return new int[] { x, z, radius, 16 };
        } catch (NoSuchMethodException olderVersion) {
            // 更早的包没有整区块注入标记，只按程序地形处理。
        }
        return new int[] { x, z, radius };
    }
}
