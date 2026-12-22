package local.plaincraft.greatwall.generation;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import local.plaincraft.greatwall.GreatWallMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/** 每个展台构件独立保存进度，由同一逐刻入口依次推进。 */
public final class ShowcaseStamp {
    private static final List<ShowcaseStamp> ALL = new ArrayList<>();

    private final String resource;
    private final String accountingName;
    private final int width;
    private final int depth;
    private final int heightOffset;
    /** 为真时按地表中位数直接放置模板底层。 */
    private final boolean onGround;
    private final boolean wallModule;
    /** 源模板 x 闭区间裁切，门楼单体可据此裁掉两侧旧墙翼。 */
    private final int clipMinX;
    private final int clipMaxX;
    /** 墙模块垛口相位旋转量，取三时起始剖面为缺、垛、垛、垛。 */
    private final int wallPhaseOffset;
    /** 门洞列不填地基，保持通道贯通。 */
    private final int noFillMinX;
    private final int noFillMaxX;
    private final int originX;
    private final int originZ;
    private List<int[]> coords;
    private List<BlockState> states;
    private int[] columnBottom;
    /** 每列模板最低方块的状态。 */
    private BlockState[] columnBottomState;
    /** 模板全局底层和统一地基填充材质。 */
    private int bottomLayerY = Integer.MAX_VALUE;
    private BlockState bottomLayerState;
    /** 最底层各材质出现次数：地基材质取“最多的那个且排除光源方块”，见 {@link FoundationMaterial}。 */
    private final java.util.Map<BlockState, Integer> bottomLayerCounts = new java.util.HashMap<>();
    private boolean loaded;
    private boolean settled;
    private boolean filling;
    private boolean finished;
    private int originY;
    private int cursor;
    private int[] groundSurface;
    private int fillU;
    private int fillV;
    private int filled;
    private long[] ticket;

    private ShowcaseStamp(String csvName, int w, int d, int centreX, int centreZ, int atX, int atZ,
                          int heightOffset, boolean wallModule, int clipMinX, int clipMaxX,
                          int wallPhaseOffset, int noFillMinX, int noFillMaxX, boolean onGround) {
        this.resource = "/assets/plaincraft-great-wall/templates/" + csvName;
        this.accountingName = csvName + "@" + atX + "," + atZ;
        this.width = w;
        this.depth = d;
        this.heightOffset = heightOffset;
        this.onGround = onGround;
        this.wallModule = wallModule;
        this.clipMinX = clipMinX;
        this.clipMaxX = clipMaxX;
        this.wallPhaseOffset = wallPhaseOffset;
        // 门洞列转换为裁切后的局部 x，与 fillU 使用同一坐标。
        this.noFillMinX = noFillMinX - clipMinX;
        this.noFillMaxX = noFillMaxX - clipMinX;
        this.originX = atX - centreX;
        this.originZ = atZ - centreZ;
    }

    /** 登记一个待盖章展台构件。 */
    public static void start(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ) {
        start(csvName, w, h, d, cx, cz, atX, atZ, 0, false);
    }

    /** 增加带高度偏移的构件，墙模块 phase/t/depth 映射到 x/z/y，门楼沿用 x/y/z。 */
    public static void start(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ,
                             int heightOffset, boolean wallModule) {
        start(csvName, w, h, d, cx, cz, atX, atZ, heightOffset, wallModule, 0, w - 1);
    }

    /** 增加源模板 x 闭区间裁切，用于移除门楼模板的旧墙翼。 */
    public static void start(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ,
                             int heightOffset, boolean wallModule, int clipMinX, int clipMaxX) {
        start(csvName, w, h, d, cx, cz, atX, atZ, heightOffset, wallModule, clipMinX, clipMaxX, 0);
    }

    /** 使用指定四周期垛口相位登记墙模块。 */
    public static void startWall(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ,
                                 int heightOffset, int phaseOffset) {
        start(csvName, w, h, d, cx, cz, atX, atZ, heightOffset, true, 0, w - 1, phaseOffset);
    }

    /** 门楼与墙段共用地表中位数落位，使模板底层直接坐在落脚层。 */
    public static void startGateOnGround(String csvName, int w, int h, int d, int cx, int cz,
                                         int atX, int atZ) {
        start(csvName, w, h, d, cx, cz, atX, atZ, 0, false, 0, w - 1, 0, -1, -1, true);
    }

    /** 登记门楼，并保持门洞列不填地基。 */
    public static void startGate(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ,
                                 int heightOffset, int noFillMinX, int noFillMaxX) {
        start(csvName, w, h, d, cx, cz, atX, atZ, heightOffset, false, 0, w - 1, 0,
                noFillMinX, noFillMaxX, false);
    }

    /** 仅显示门楼本体，通过源坐标裁切隐藏模板两侧墙翼。 */
    public static void startGateClipped(String csvName, int w, int h, int d, int cx, int cz,
                                        int atX, int atZ, int heightOffset,
                                        int clipMinX, int clipMaxX,
                                        int noFillMinX, int noFillMaxX) {
        start(csvName, w, h, d, cx, cz, atX, atZ, heightOffset, false, clipMinX, clipMaxX, 0,
                noFillMinX, noFillMaxX, false);
    }

    private static void start(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ,
                              int heightOffset, boolean wallModule, int clipMinX, int clipMaxX,
                              int wallPhaseOffset) {
        start(csvName, w, h, d, cx, cz, atX, atZ, heightOffset, wallModule, clipMinX, clipMaxX,
                wallPhaseOffset, -1, -1, false);
    }

    private static void start(String csvName, int w, int h, int d, int cx, int cz, int atX, int atZ,
                              int heightOffset, boolean wallModule, int clipMinX, int clipMaxX,
                              int wallPhaseOffset, int noFillMinX, int noFillMaxX, boolean onGround) {
        ShowcaseStamp piece = new ShowcaseStamp(csvName, w, d, cx, cz, atX, atZ, heightOffset, wallModule,
                clipMinX, clipMaxX, wallPhaseOffset, noFillMinX, noFillMaxX, onGround);
        ALL.add(piece);
        local.plaincraft.greatwall.generation.ShowcaseGate.expect(piece.accountingName);
        int layoutMinX = atX - cx + clipMinX;
        int layoutMaxX = atX - cx + clipMaxX;
        ShowcaseLayout.add(csvName, layoutMinX, atZ - cz, layoutMaxX, atZ - cz + d - 1);
        // 道路保护按占用行带发布，保留行间通道。
        // 布局登记仍保留完整占地，用于展台重叠检查。
        if (!ShowcaseGuardRects.publish(csvName, layoutMinX, atZ - cz)) {
            local.plaincraft.greatwall.compat.road.WallRoadGuard.publishRect(layoutMinX, atZ - cz, layoutMaxX, atZ - cz + d - 1);
        }
    }

    /** 依次推进全部已登记构件。 */
    public static void tick(ServerLevel level) {
        for (int i = 0; i < ALL.size(); i++) {
            ALL.get(i).tickOne(level);
        }
    }

    private void tickOne(ServerLevel level) {
        if (finished) return;
        if (!loaded) {
            loaded = true;
            load();
            if (coords == null || coords.isEmpty()) {
                finished = true;

                local.plaincraft.greatwall.generation.ShowcaseGate.done(accountingName);
                GreatWallMod.LOGGER.warn("[GreatWall:wonder] SHOWCASE_EMPTY {}", resource);
                return;
            }
        }
        if (ticket == null) {
            ticket = ChunkHold.hold(level, originX, originZ, originX + width - 1, originZ + depth - 1);
        }
        if (!settled) {
            if (onGround) {
                // 模板底层按占地地表中位数落位。
                if (groundSurface == null || groundSurface.length < width * depth) {
                    groundSurface = new int[width * depth];
                }
                int ground = GroundLevel.fill(level, originX, originZ, width, depth, groundSurface);
                if (ground == GroundLevel.MISSING) return;
                originY = ground;
                settled = true;
            } else {
                int highest = Integer.MIN_VALUE;
                for (int dx = 0; dx < width; dx += 4) {
                    for (int dz = 0; dz < depth; dz += 4) {
                        int x = originX + dx;
                        int z = originZ + dz;
                        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                        if (chunk == null) return;
                        highest = Math.max(highest,
                                chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15));
                    }
                }
                if (highest == Integer.MIN_VALUE) return;
                originY = highest + heightOffset;
                groundSurface = new int[width * depth];
                for (int dx = 0; dx < width; dx++) {
                    for (int dz = 0; dz < depth; dz++) {
                        int x = originX + dx, z = originZ + dz;
                        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                        if (chunk == null) return;
                        groundSurface[dx * depth + dz] =
                                chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
                    }
                }
                settled = true;
            }
        }
        if (!filling) {
            int budget = 6000;
            while (cursor < coords.size() && budget-- > 0) {
                int[] p = coords.get(cursor);
                level.setBlock(new BlockPos(originX + p[0], originY + p[1], originZ + p[2]),
                        states.get(cursor), StampWrite.flags(states.get(cursor)));
                local.plaincraft.greatwall.compat.road.WallRoadGuard.markColumn(originX + p[0], originZ + p[2]);
                cursor++;
            }
            if (cursor >= coords.size()) {
                GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_STAMPED {} blocks={} origin=({},{},{})",
                        resource, coords.size(), originX, originY, originZ);
                local.plaincraft.greatwall.generation.StampVerify.verify(level, resource, originX, originY, originZ, coords, states);
                // 仅完整匹配 gate.csv 时应用门楼专用实体坐标表。
                String template = templateName(resource);
                if (ownsGateBlockEntityTable(template)) {
                    // 门楼的方块实体模板（箱子战利品表 / 书架 / 吊牌）——拼接区与独立区共用同一份
                    local.plaincraft.greatwall.generation.GateBlockEntities.apply(level, originX, originY, originZ, coords, states);
                } else {
                    // 其他模板仅按容器类型补默认战利品。
                    local.plaincraft.greatwall.generation.GateBlockEntities.applyDefaults(
                            level, originX, originY, originZ, coords, states, template);
                }
                filling = true;
            }
            return;
        }
        int budget = 3000;
        while (budget-- > 0) {
            if (fillU >= width) {
                finished = true;

                local.plaincraft.greatwall.generation.ShowcaseGate.done(accountingName);
                ChunkHold.release(level, ticket);
                ticket = null;
                GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_FOOTED {} columns={}", resource, filled);
                return;
            }
            int bottom = columnBottom[fillU * depth + fillV];
            // 只给「模板最底层本来就有方块」的列往下补（全局最底层那一层）。
            // 这样既有底板的结构被整层托住，又不会把高处的装饰柱/拱券拉成竖井；
            // 玩家有意留空的口子（门洞等）本身没有最底层方块，自动保持贯通。
            boolean aperture = fillU >= noFillMinX && fillU <= noFillMaxX;
            boolean footed = bottom >= 0 && bottom == bottomLayerY;
            boolean foundationColumn = footed && !aperture && bottomLayerY != Integer.MAX_VALUE;
            if (foundationColumn) {
                BlockState fillState = bottomLayerState;
                if (fillState == null) fillState = Blocks.STONE.defaultBlockState();
                int x = originX + fillU;
                int z = originZ + fillV;
                LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
                if (chunk == null) return;
                int surface = groundSurface != null
                        ? groundSurface[fillU * depth + fillV]
                        : chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
                for (int y = originY + bottomLayerY - 1; y > surface - 1; y--) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (level.getBlockState(pos).isAir()) {
                        level.setBlock(pos, fillState, 2);
                        local.plaincraft.greatwall.compat.road.WallRoadGuard.markColumn(pos.getX(), pos.getZ());
                        filled++;
                    }
                }
            }
            if (++fillV >= depth) {
                fillV = 0;
                fillU++;
            }
        }
    }

    private void load() {
        coords = new ArrayList<>();
        states = new ArrayList<>();
        columnBottom = new int[width * depth];
        columnBottomState = new BlockState[width * depth];
        bottomLayerY = Integer.MAX_VALUE;
        bottomLayerState = null;
        bottomLayerCounts.clear();
        groundSurface = null;
        Arrays.fill(columnBottom, -1);
        try (InputStream in = ShowcaseStamp.class.getResourceAsStream(resource)) {
            if (in == null) return;
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(",", 4);
                if (parts.length != 4) continue;
                int rawX = Integer.parseInt(parts[0]);
                if (rawX < clipMinX || rawX > clipMaxX) continue;
                int rawY = Integer.parseInt(parts[1]);
                int rawZ = Integer.parseInt(parts[2]);
                int dx = wallModule
                        ? Math.floorMod(rawX - clipMinX - wallPhaseOffset, width)
                        : rawX - clipMinX;
                int dy = wallModule ? 17 - rawY : rawY;
                int dz = wallModule ? rawZ + 5 : rawZ;
                coords.add(new int[] {dx, dy, dz});
                BlockState parsed = BlockSpec.parse(parts[3]);
                states.add(parsed);
                if (dx >= 0 && dx < width && dz >= 0 && dz < depth) {
                    int i = dx * depth + dz;
                    if (columnBottom[i] < 0 || dy < columnBottom[i]) {
                        columnBottom[i] = dy;
                        columnBottomState[i] = parsed;
                    }
                    if (dy < bottomLayerY) {
                        bottomLayerY = dy;
                        bottomLayerCounts.clear();
                        bottomLayerCounts.merge(parsed, 1, Integer::sum);
                    } else if (dy == bottomLayerY) {
                        bottomLayerCounts.merge(parsed, 1, Integer::sum);
                    }
                }
            }
            bottomLayerState = FoundationMaterial.pick(bottomLayerCounts);
        } catch (Exception broken) {
            // 模板加载失败保留异常日志，便于定位缺失或损坏资源。
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] TEMPLATE_LOAD_FAILED piece=ShowcaseStamp resource={} ({})",
                    resource, broken.toString(), broken);
        }
    }

    /** 重新盖一遍（/greatwall restamp）。 */
    public static void restartAll() {
        int queued = 0;
        for (ShowcaseStamp piece : ALL) {
            piece.cursor = 0;
            piece.filled = 0;
            piece.fillU = 0;
            piece.fillV = 0;
            piece.finished = false;
            piece.filling = false;
            // 重画保留首次 originY，避免将已建屋顶重新采样为地面。
            if (piece.loaded && piece.coords != null && !piece.coords.isEmpty()) {
                piece.settled = true;
            } else {
                piece.settled = false;
                piece.loaded = false; // 模板坐标准备好后由逐刻入口载入。
            }
            // 重画重新登记一个待完成构件。
            local.plaincraft.greatwall.generation.ShowcaseGate.expect(piece.accountingName);
            queued++;
        }
        GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_RESTAMP pieces={} originKept=true", queued);
    }

    /** 世界关闭前释放全部展台票据，并清空构件列表。 */
    public static void resetAll(ServerLevel level) {
        for (ShowcaseStamp piece : ALL) {
            if (piece.ticket != null) {
                ChunkHold.release(level, piece.ticket);
                piece.ticket = null;
            }
            piece.finished = true;
        }
        int dropped = ALL.size();
        ALL.clear();
        local.plaincraft.greatwall.generation.ShowcaseGate.reset();
        if (dropped > 0) {
            GreatWallMod.LOGGER.info("[GreatWall:wonder] SHOWCASE_RESET pieces={}", dropped);
        }
    }

    /** {@return 模板资源的 CSV 文件名，例如 watergate.csv} */
    static String templateName(String resource) {
        if (resource == null) return "";
        int slash = resource.lastIndexOf('/');
        return slash < 0 ? resource : resource.substring(slash + 1);
    }

    /** {@return 是否为门楼专用实体坐标表所属模板，按完整文件名匹配} */
    static boolean ownsGateBlockEntityTable(String templateName) {
        return "gate.csv".equals(templateName);
    }

}
