package local.plaincraft.greatwall.generation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.storage.LevelResource;

/** 全部展台构件完成后按存档保存标记，以布局版本、种子和出生点识别已完成工坊。 */
public final class ShowcaseMarker {
    private static final String FILE = "showcase-complete.properties";
    private static final String LAYOUT = "2026-10-25-showcase-v1";
    /** 本进程已恢复只读保护矩形的存档路径。 */
    private static final Set<Path> RESTORED = new HashSet<>();

    private ShowcaseMarker() {
    }

    private static Path file(ServerLevel level) {
        return level.getServer().getWorldPath(LevelResource.ROOT)
                .resolve("greatwall").resolve(FILE);
    }

    /** 标记与当前布局版本、种子和出生点全部相同时返回真。 */
    public static boolean alreadyComplete(ServerLevel level, BlockPos spawn) {
        if (level == null || spawn == null) return false;
        Path path = file(level);
        if (!Files.isRegularFile(path)) return false;
        Properties properties = new Properties();
        try (var in = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            properties.load(in);
        } catch (IOException | RuntimeException unreadable) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] SHOWCASE_MARKER_UNREADABLE file={} reason={}",
                    path, unreadable.toString());
            return false;
        }
        boolean same = LAYOUT.equals(properties.getProperty("layout"))
                && Long.toString(level.getSeed()).equals(properties.getProperty("seed"))
                && Integer.toString(spawn.getX()).equals(properties.getProperty("spawnX"))
                && Integer.toString(spawn.getZ()).equals(properties.getProperty("spawnZ"));
        if (same) {
            restoreGuardRects(path, spawn);
            GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_SKIP already complete file={} source={}",
                    path, properties.getProperty("source", "unknown"));
        }
        return same;
    }

    /** 恢复已完成工坊记录的道路保护范围。 */
    private static void restoreGuardRects(Path path, BlockPos spawn) {
        if (!RESTORED.add(path)) return;
        try {
            boolean any = false;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (!line.startsWith("rect=")) continue;
                String[] p = line.substring(5).split(",");
                if (p.length != 4) continue;
                WallRoadGuard.publishRect(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()),
                        Integer.parseInt(p[2].trim()), Integer.parseInt(p[3].trim()));
                any = true;
            }
            if (!any) {
                // 未记录矩形的标记使用默认布局恢复保护范围。
                publishGuardLayout(spawn);
            }
        } catch (IOException | RuntimeException unreadable) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] SHOWCASE_GUARD_RESTORE_FAILED file={} reason={}",
                    path, unreadable.toString());
        }
    }

    /** 默认展台精确占地，也用于接纳缺少完成标记的展台存档。 */
    public static void publishGuardLayout(BlockPos spawn) {
        if (spawn == null) return;
        int x = spawn.getX(), z = spawn.getZ();
        // 门楼原点为出生点 (-136,-19)，占地 145×32。
        WallRoadGuard.publishRect(x - 136, z - 19, x + 8, z + 12);
        // 墙模块原点为出生点 (-88,-64)，水平占地 48×11。
        WallRoadGuard.publishRect(x - 88, z - 64, x - 41, z - 54);
        // 马道原点为出生点 (-80,+123)，占地 32×11。
        WallRoadGuard.publishRect(x - 80, z + 123, x - 49, z + 133);
        WallRoadGuard.publishRect(x - 144, z + 122, x - 113, z + 133); // 第二款马道。
        WallRoadGuard.publishRect(x - 140, z + 84, x - 117, z + 107);   // 第一款敌台。
        // 以下展台与 startFlatShowcase() 的登记布局一致。
        WallRoadGuard.publishRect(x - 72, z + 184, x - 57, z + 199); // 烽火台 16×16。
        WallRoadGuard.publishRect(x - 88, z + 296, x - 41, z + 343); // 角楼 48×48。
        WallRoadGuard.publishRect(x - 71, z + 441, x - 58, z + 454); // 堡垒 14×14。
        WallRoadGuard.publishRect(x - 76, z + 84, x - 53, z + 107);  // 敌台 24×24。
        WallRoadGuard.publishRect(x - 101, z + 617, x - 28, z + 662); // 殿楼 74×46。
        WallRoadGuard.publishRect(x - 87, z + 698, x - 42, z + 710);  // 水门 46×13。
        // 构件展板位于出生点 (+508,+190)，占地 784×421，沿用盖章入口的行带保护表。
        ShowcaseGuardRects.publish("kitset.csv", x + 508, z + 190);
        // 拼接门楼和左右墙段展台位于出生点 x+256。
        WallRoadGuard.publishRect(x + 184, z - 19, x + 328, z + 12);
        WallRoadGuard.publishRect(x + 136, z - 5, x + 183, z + 5);
        WallRoadGuard.publishRect(x + 329, z - 5, x + 376, z + 5);
        // 地形展台位于出生点 (+1600,+300)，占地 160×160。
        WallRoadGuard.publishRect(x + 1520, z + 220, x + 1679, z + 379);
        // 斜接门楼展台位于出生点 (+256,+120)。
        WallRoadGuard.publishRect(x + 184, z + 101, x + 328, z + 132);
        WallRoadGuard.publishRect(x + 46, z + 101, x + 466, z + 230);
    }

    /** 加载超平坦世界时检查已加载区块中的模板特征方块，接纳缺少标记的既有展台，不请求区块。 */
    public static boolean canInspect(ServerLevel level, BlockPos spawn) {
        return level != null && spawn != null
                && level.getChunkSource().getChunkNow((spawn.getX() + 8) >> 4, (spawn.getZ() - 5) >> 4) != null
                && level.getChunkSource().getChunkNow((spawn.getX() - 64) >> 4, (spawn.getZ() + 3) >> 4) != null;
    }

    public static boolean detectExisting(ServerLevel level, BlockPos spawn) {
        if (level == null || spawn == null) return false;
        if (!(level.getChunkSource().getGenerator() instanceof FlatLevelSource)) return false;
        // 同时验证出生点附近同一门楼内的两个特征方块，减少偶然命中。
        // 门楼尾部局部坐标 (144,17,14)，原点为出生点 (-136,-19)。
        // 门楼中部局部坐标 (72,10,22)，原点为出生点 (-136,-19)。
        return hasBlockAtColumn(level, spawn.getX() + 8, spawn.getZ() - 5, Blocks.STONE_BRICKS)
                && hasBlockAtColumn(level, spawn.getX() - 64, spawn.getZ() + 3, Blocks.STONE_BRICKS);
    }

    private static boolean hasBlockAtColumn(ServerLevel level, int x, int z, net.minecraft.world.level.block.Block block) {
        if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) return false;
        for (int y = level.getMinBuildHeight(); y < level.getMaxBuildHeight(); y++) {
            if (level.getBlockState(new BlockPos(x, y, z)).is(block)) return true;
        }
        return false;
    }

    /** 标记只写一次，可在每刻调用。 */
    public static void markComplete(ServerLevel level, BlockPos spawn, String source) {
        if (level == null || spawn == null) return;
        Path path = file(level);
        try {
            if (Files.isRegularFile(path) && alreadyComplete(level, spawn)) return;
            if (WallRoadGuard.rectangles().isEmpty()) publishGuardLayout(spawn);
            Files.createDirectories(path.getParent());
            StringBuilder text = new StringBuilder()
                    .append("layout=").append(LAYOUT).append('\n')
                    .append("seed=").append(level.getSeed()).append('\n')
                    .append("spawnX=").append(spawn.getX()).append('\n')
                    .append("spawnZ=").append(spawn.getZ()).append('\n')
                    .append("source=").append(source).append('\n')
                    .append("completedAt=").append(java.time.Instant.now()).append('\n');
            for (int[] rect : WallRoadGuard.rectangles()) {
                text.append("rect=").append(rect[0]).append(',').append(rect[1]).append(',')
                        .append(rect[2]).append(',').append(rect[3]).append('\n');
            }
            Files.writeString(path, text.toString(), StandardCharsets.UTF_8);
            RESTORED.remove(path);
            GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_MARKED_COMPLETE file={} source={} rects={}",
                    path, source, WallRoadGuard.rectangles().size());
        } catch (IOException | RuntimeException writeFailure) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] SHOWCASE_MARKER_WRITE_FAILED file={} reason={}",
                    path, writeFailure.toString());
        }
    }

    /** 删除标记，使后续加载重新按模板盖章。 */
    public static boolean clear(ServerLevel level) {
        if (level == null) return false;
        try {
            return Files.deleteIfExists(file(level));
        } catch (IOException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] SHOWCASE_MARKER_CLEAR_FAILED reason={}",
                    failure.toString());
            return false;
        }
    }
}
