package local.plaincraft.greatwall.generation;

import java.io.IOException;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance;
import local.plaincraft.greatwall.component.AuthoredStair;
import local.plaincraft.greatwall.component.ImportedWallLayout;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.LevelResource;

/** 超平坦按正式楼体接墙，登城马道二随烽火台一起放置。 */
public final class ImportedShowcase {
    record Plot(String name, int minX, int minZ, int maxX, int maxZ) {}

    private static final int BLOCKS_PER_TICK = 4_000;
    private static final int WALL_RUN = 24;
    private static final String RECEIPT = "flat-imported-wall-v2";
    // 用临时区块票，展台退出不能撤销玩家的 /forceload，也不把票写进存档。
    private static final TicketType<ChunkPos> TICKET = TicketType.create("greatwall_imported_showcase",
            java.util.Comparator.comparingLong(ChunkPos::toLong));
    private static final Map<ServerLevel, ImportedShowcase> SESSIONS = new HashMap<>();

    private final Path root;
    private ImportedShowcaseReceipt receipt;
    private final Map<Asset, Work> workByAsset = new EnumMap<>(Asset.class);

    private ImportedShowcase(Path root, ImportedShowcaseReceipt receipt) {
        this.root = root;
        this.receipt = receipt;
    }

    /** 全部展位占地发布成功后，初始道路即可使用这些保护范围。 */
    public static boolean start(ServerLevel level, BlockPos spawn, boolean newWorld) {
        if (!(level.getChunkSource().getGenerator() instanceof FlatLevelSource flat)) return false;
        if (SESSIONS.containsKey(level)) return true;
        Path root = level.getServer().getWorldPath(LevelResource.ROOT);
        try {
            var saved = ImportedShowcaseReceipt.open(root, newWorld, level.getSeed(), spawn.getX(), spawn.getZ());
            if (saved.isEmpty()) return true;
            var receipt = saved.orElseThrow();
            var session = new ImportedShowcase(root, receipt);
            // 超平坦跳过普通选线和采样冻结，按实际展位范围逐座核对。
            var sanctuaries = SanctuaryAvoidance.of(level);
            for (var asset : Asset.values()) {
                if (!asset.available(receipt.templateVersion())) continue;
                var rect = plot(asset, receipt.x(), receipt.z());
                if (sanctuaries.intersects(rect.minX(), rect.minZ(), rect.maxX() + 1, rect.maxZ() + 1)) continue;
                int x = receipt.x() - 400, z = receipt.z() + 160 * asset.ordinal();
                // 用生成器的地表，不把重开时已有的楼顶当作地基。
                int base = flat.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, level,
                        level.getChunkSource().randomState());
                var work = new Work(level, asset, new Point3i(x, base + 15, z), rect, receipt.templateVersion());
                work.completed = receipt.contains(asset.ordinal());
                work.finished = work.completed;
                session.workByAsset.put(asset, work);
            }
            session.workByAsset.values().stream().filter(work -> !work.completed)
                    .forEach(work -> ShowcaseGate.expect(work.rect.name()));
            session.workByAsset.values().forEach(work -> ShowcaseGate.publish(work.rect));
            SESSIONS.put(level, session);
            return true;
        } catch (IOException | RuntimeException failure) {
            GreatWallMod.LOGGER.error("[GreatWall:展台] 实物展区占地准备失败，本次初始道路关闭 world={}", root, failure);
            return false;
        }
    }

    static Plot plot(Asset asset, int spawnX, int spawnZ) {
        // 占地和编译用同一锚点；这里只发布水平投影，实际高度等平地生成器决定。
        var layout = new ImportedWallLayout(asset, new Point3i(spawnX - 400, 0, spawnZ + 160 * asset.ordinal()), Rotation.NONE);
        var box = asset == Asset.BEACON ? AuthoredStair.bounds(layout, WALL_RUN) : layout.boundsWithStraightWalls(WALL_RUN);
        return new Plot("实物接墙:" + asset.name(), box.minX(), box.minZ(),
                box.maxXExclusive() - 1, box.maxZExclusive() - 1);
    }

    static ComponentVoxels compile(Asset asset, Point3i feet, long seed, int templateVersion) {
        var site = new SiteId(RECEIPT, asset.kind(), asset.ordinal());
        return new ImportedWallLayout(asset, feet, Rotation.NONE).compileStraight(site, seed, WALL_RUN, templateVersion);
    }

    static int writeSlice(ComponentVoxels component, int cursor, Consumer<VoxelIntent> write) {
        // 只覆写模板实物；稀疏模板的空气不应刨掉地形或已存在的方块。
        int end = Math.min(cursor + BLOCKS_PER_TICK, component.voxels().size());
        while (cursor < end) {
            var voxel = component.voxels().get(cursor++);
            if (voxel.kind() == IntentKind.SOLID) write.accept(voxel);
        }
        return cursor;
    }

    public static void tick(ServerLevel level) {
        var session = SESSIONS.get(level);
        if (session == null) return;
        // 五个展位共用一个落块额度，避免大型模板同一刻争抢服务端时间。
        for (var work : session.workByAsset.values()) if (!work.finished) {
            work.advance();
            break;
        }
    }

    public static void afterSave(ServerLevel level, boolean flush, boolean force) {
        var session = SESSIONS.get(level);
        // 区块落盘后才记完成；普通自动保存可能只写部分区块，不能据此跳过施工。
        if (session == null || !flush || (level.noSave && !force)) return;
        int completed = 0;
        for (var work : session.workByAsset.values()) if (work.completed) completed |= 1 << work.asset.ordinal();
        try {
            session.receipt = session.receipt.save(session.root, completed);
        } catch (IOException | RuntimeException failure) {
            GreatWallMod.LOGGER.error("[GreatWall:展台] 无法保存实物展区完工凭证: {}", session.root, failure);
        }
    }

    public static void reset(ServerLevel level) {
        var session = SESSIONS.get(level);
        if (session != null) session.workByAsset.values().forEach(Work::finish);
    }

    public static void forget(ServerLevel level) { SESSIONS.remove(level); }

    public static int restart(ServerLevel level) {
        var session = SESSIONS.get(level);
        if (session == null) return 0;
        ShowcaseGate.reset();
        for (var work : session.workByAsset.values()) {
            // 沿用首次冻结的位置与高度，不在旧楼顶上再垒一栋。
            work.finish();
            work.cursor = 0;
            work.entityCursor = 0;
            work.completed = false;
            work.finished = false;
            ShowcaseGate.expect(work.rect.name());
            ShowcaseGate.publish(work.rect);
        }
        return session.workByAsset.size();
    }

    private static final class Work {
        final ServerLevel level;
        final Asset asset;
        final Point3i feet;
        final Plot rect;
        final int templateVersion;
        final Map<BlockSpec, BlockState> palette = new HashMap<>();
        ComponentVoxels component;
        CompletableFuture<ComponentVoxels> compiling;
        boolean held;
        int cursor;
        int entityCursor;
        boolean finished;
        boolean completed;

        Work(ServerLevel level, Asset asset, Point3i feet, Plot rect, int templateVersion) {
            this.level = level; this.asset = asset; this.feet = feet; this.rect = rect;
            this.templateVersion = templateVersion;
        }

        void advance() {
            try {
                if (!held) {
                    held = true;
                    changeTickets(true);
                }
                if (component == null) {
                    for (int cx = rect.minX() >> 4; cx <= rect.maxX() >> 4; cx++) {
                        for (int cz = rect.minZ() >> 4; cz <= rect.maxZ() >> 4; cz++) {
                            if (level.getChunkSource().getChunkNow(cx, cz) == null) return;
                        }
                    }
                    if (compiling == null) {
                        long seed = level.getSeed();
                        // 大模板的摘要和体素编译不接触世界，放到后台；主线程只写限额内方块。
                        compiling = CompletableFuture.supplyAsync(() -> compile(asset, feet, seed, templateVersion),
                                net.minecraft.Util.backgroundExecutor());
                    }
                    if (!compiling.isDone()) return;
                    component = compiling.join();
                    compiling = null;
                    var bounds = component.bounds();
                    if (level.isOutsideBuildHeight(bounds.minY()) || level.isOutsideBuildHeight(bounds.maxYExclusive() - 1)) {
                        throw new IllegalStateException("实物展位超出建造高度: " + bounds);
                    }
                }
                if (cursor < component.voxels().size()) {
                    cursor = writeSlice(component, cursor, this::writeBlock);
                    return;
                }
                // 实体要在方块之后初始化；分批加载 NBT，避免整座大楼的容器集中在一刻。
                int end = Math.min(entityCursor + 64, component.blockEntities().size());
                while (entityCursor < end) writeEntity(component.blockEntities().get(entityCursor++));
                if (entityCursor < component.blockEntities().size()) return;
                completed = true;
                GreatWallMod.LOGGER.info("[GreatWall:展台] 实物模板接墙完成，素材={}，方块意图={}", asset, cursor);
                finish();
                ShowcaseGate.done(rect.name());
            } catch (RuntimeException failure) {
                // 保留未完成的记账，不能让保存标记误报五件展位全部完成。
                finish();
                GreatWallMod.LOGGER.error("[GreatWall:展台] 实物模板施工失败，素材={}，位点={}", asset, feet, failure);
            }
        }

        private void writeBlock(VoxelIntent voxel) {
            var pos = pos(voxel.pos());
            var state = palette.computeIfAbsent(voxel.state(), BlockCatalog::resolveState);
            if (level.getBlockState(pos) != state) {
                // 批量施工时邻格尚未齐全；素材已经给出围墙和栏杆的连接状态，不能让原版用半成品重算。
                int flags = state.is(Blocks.LIGHT) ? Block.UPDATE_ALL : Block.UPDATE_CLIENTS;
                level.setBlock(pos, state, flags | Block.UPDATE_KNOWN_SHAPE);
                var actual = level.getBlockState(pos);
                if (actual != state) {
                    throw new IllegalStateException("实物展位落块被拒绝: " + pos + "，目标=" + state + "，实际=" + actual);
                }
            }
        }

        private void writeEntity(BlockEntityIntent entity) {
            var pos = pos(entity.pos());
            var receipt = PlannedBlockEntityNbt.lootReceipt(RECEIPT, entity);
            var old = level.getBlockEntity(pos);
            if (old != null && receipt != null && receipt.equals(old.getAttached(TerrainMarkers.TEMPLATE_LOOT_RECEIPT))) return;
            var replacement = BlockEntity.loadStatic(pos, level.getBlockState(pos),
                    PlannedBlockEntityNbt.encode(entity, receipt), level.registryAccess());
            if (replacement == null) throw new IllegalStateException("实物展位无法加载方块实体: " + pos);
            level.setBlockEntity(replacement);
            replacement.setChanged();
        }

        private void finish() {
            if (held) changeTickets(false);
            held = false;
            component = null;
            if (compiling != null) compiling.cancel(false);
            compiling = null;
            palette.clear();
            finished = true;
        }

        private void changeTickets(boolean add) {
            // 一次只持有一座展位的区块票，完成后再切换到下一座。
            for (int cx = rect.minX() >> 4; cx <= rect.maxX() >> 4; cx++) {
                for (int cz = rect.minZ() >> 4; cz <= rect.maxZ() >> 4; cz++) {
                    var chunk = new ChunkPos(cx, cz);
                    if (add) level.getChunkSource().addRegionTicket(TICKET, chunk, 1, chunk);
                    else level.getChunkSource().removeRegionTicket(TICKET, chunk, 1, chunk);
                }
            }
        }

        private static BlockPos pos(Point3i p) { return new BlockPos(p.x(), p.y(), p.z()); }
    }
}
