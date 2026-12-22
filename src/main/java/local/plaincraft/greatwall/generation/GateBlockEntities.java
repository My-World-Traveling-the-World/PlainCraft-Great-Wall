package local.plaincraft.greatwall.generation;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import local.plaincraft.greatwall.BuildContract;
import local.plaincraft.greatwall.GreatWallMod;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootTable;

/**
 * 门楼方块实体模板，按局部坐标回填容器战利品、书架和吊牌数据。
 * {@code gate_be.jsonl} 提供显式数据，其余容器按类型和楼层补默认战利品表。
 * 战利品种子由世界坐标派生。
 */
public final class GateBlockEntities {
    private static final String RESOURCE = "/assets/plaincraft-great-wall/templates/gate_be.jsonl";
    private static final long SEED_SALT = 0x9E3779B97F4A7C15L;
    /** 单行模板含战利品表标识 {@code loot}、书本数 {@code books} 和原始 SNBT {@code nbt}。 */
    private record Entry(int x, int y, int z, String loot, int books, String nbt) {
    }

    private static List<Entry> entries;

    private GateBlockEntities() {
    }

    public static void apply(ServerLevel level, int originX, int originY, int originZ) {
        apply(level, originX, originY, originZ, null, null);
    }

    /**
     * 先应用门楼显式坐标表，再为其余模板容器补默认战利品，缺失实体计入 missing。
     * @param coords 模板局部坐标，可为空，为空时只应用显式坐标表
     * @param states 与 coords 一一对应的方块状态
     */
    public static void apply(ServerLevel level, int originX, int originY, int originZ,
                             List<int[]> coords, List<BlockState> states) {
        // 门楼自己的坐标表 + 未列出容器的兜底。
        apply(level, originX, originY, originZ, coords, states, true, "gate.csv");
    }

    /** 非门楼模板仅按容器类型补默认战利品，不使用门楼局部坐标表。 */
    public static void applyDefaults(ServerLevel level, int originX, int originY, int originZ,
                                     List<int[]> coords, List<BlockState> states, String template) {
        apply(level, originX, originY, originZ, coords, states, false, template);
    }

    private static void apply(ServerLevel level, int originX, int originY, int originZ,
                              List<int[]> coords, List<BlockState> states,
                              boolean explicitTable, String template) {
        List<Entry> list = explicitTable ? entries() : List.of();
        Set<Long> explicit = new HashSet<>();
        int looted = 0;
        int stocked = 0;
        int restored = 0;
        int missing = 0;
        for (Entry entry : list) {
            explicit.add(localKey(entry.x(), entry.y(), entry.z()));
            BlockPos pos = new BlockPos(originX + entry.x(), originY + entry.y(), originZ + entry.z());
            BlockEntity blockEntity = level.getBlockEntity(pos);
            if (blockEntity == null) {
                missing++;
                continue;
            }
            if (entry.loot() != null) {
                if (!(blockEntity instanceof RandomizableContainerBlockEntity container)) {
                    missing++;
                    continue;
                }
                ResourceLocation id = ResourceLocation.tryParse(entry.loot());
                if (id == null) continue;
                container.setLootTable(ResourceKey.create(Registries.LOOT_TABLE, id),
                        pos.asLong() ^ SEED_SALT);
                container.setChanged();
                looted++;
            } else if (entry.books() > 0) {
                if (!(blockEntity instanceof Container container)) {
                    missing++;
                    continue;
                }
                fillBooks(container, entry.books(), pos);
                stocked++;
            } else if (entry.nbt() != null) {
                try {
                    CompoundTag tag = TagParser.parseTag(entry.nbt());
                    blockEntity.loadWithComponents(tag, level.registryAccess());
                    blockEntity.setChanged();
                    restored++;
                } catch (Exception broken) {
                    GreatWallMod.LOGGER.warn("[GreatWall:wonder] GATE_BE_NBT_FAILED pos=({},{},{}) ({})",
                            pos.getX(), pos.getY(), pos.getZ(), broken.toString());
                }
            }
        }

        // ---- 兜底：模板里没被显式指定的容器按方块类型给默认战利品 ----
        int autoLoot = 0;
        int autoBooks = 0;
        if (coords != null && states != null && coords.size() == states.size()) {
            for (int i = 0; i < coords.size(); i++) {
                int[] p = coords.get(i);
                if (p == null || p.length < 3) continue;
                if (explicit.contains(localKey(p[0], p[1], p[2]))) continue;
                BlockState state = states.get(i);
                // 只有携带方块实体的方块才查询实体注册表，减少大型模板的逐格开销。
                if (state == null || !state.hasBlockEntity()) continue;
                String blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                BlockPos pos = new BlockPos(originX + p[0], originY + p[1], originZ + p[2]);
                String table = defaultTableFor(blockId, p[1]);
                if (table != null) {
                    BlockEntity blockEntity = level.getBlockEntity(pos);
                    if (!(blockEntity instanceof RandomizableContainerBlockEntity container)) continue;
                    container.setLootTable(ResourceKey.create(Registries.LOOT_TABLE,
                            ResourceLocation.fromNamespaceAndPath(BuildContract.MOD_ID, "chests/" + table)),
                            pos.asLong() ^ SEED_SALT);
                    container.setChanged();
                    autoLoot++;
                    continue;
                }
                int books = defaultBooksFor(blockId, pos.asLong());
                if (books > 0) {
                    BlockEntity blockEntity = level.getBlockEntity(pos);
                    if (!(blockEntity instanceof Container container)) continue;
                    fillBooks(container, books, pos);
                    autoBooks++;
                }
            }
        }

        GreatWallMod.LOGGER.info(
                "[GreatWall:wonder] GATE_BE_APPLIED loot={} books={} nbt={} missing={} autoLoot={} autoBooks={} "
                        + "origin=({},{},{}) template={}",
                looted, stocked, restored, missing, autoLoot, autoBooks, originX, originY, originZ, template);
    }

    /** 按容器标识与局部高度选择战利品表，y ≥ 20 使用上层表，无匹配容器时返回空。 */
    static String defaultTableFor(String blockId, int localY) {
        // 展台和正式模板必须使用同一楼层分界，调表时不需要同步两处。
        return local.plaincraft.greatwall.gameplay.TemplateLoot.tableFor(blockId, localY);
    }

    /** 兜底规则：雕纹书架按坐标派生 2~3 本书，其余方块返回 0。 */
    static int defaultBooksFor(String blockId, long posSeed) {
        if ("minecraft:chiseled_bookshelf".equals(blockId)) {
            return 2 + (int) Math.floorMod(posSeed, 2L);
        }
        return 0;
    }

    private static void fillBooks(Container container, int books, BlockPos pos) {
        Random random = new Random(pos.asLong());
        int size = container.getContainerSize();
        for (int placed = 0; placed < books && placed < size; placed++) {
            int slot;
            int guard = 0;
            do {
                slot = random.nextInt(size);
            } while (!container.getItem(slot).isEmpty() && ++guard < 16);
            if (container.getItem(slot).isEmpty()) {
                container.setItem(slot, new ItemStack(Items.BOOK));
            }
        }
        container.setChanged();
    }

    private static long localKey(int x, int y, int z) {
        return (((long) x) << 42) ^ (((long) y) << 21) ^ (z & 0x1FFFFFL);
    }

    private static List<Entry> entries() {
        List<Entry> cached = entries;
        if (cached != null) return cached;
        List<Entry> loaded = new ArrayList<>();
        try (InputStream in = GateBlockEntities.class.getResourceAsStream(RESOURCE)) {
            if (in != null) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith("//")) continue;
                    try {
                        JsonObject json = JsonParser.parseString(trimmed).getAsJsonObject();
                        loaded.add(new Entry(
                                json.get("x").getAsInt(),
                                json.get("y").getAsInt(),
                                json.get("z").getAsInt(),
                                json.has("loot") ? json.get("loot").getAsString() : null,
                                json.has("books") ? json.get("books").getAsInt() : 0,
                                json.has("nbt") ? json.get("nbt").getAsString() : null));
                    } catch (Exception broken) {
                        GreatWallMod.LOGGER.warn("[GreatWall:wonder] GATE_BE_PARSE_FAILED line={} ({})",
                                trimmed, broken.toString());
                    }
                }
            }
        } catch (Exception broken) {
            GreatWallMod.LOGGER.warn("[GreatWall:wonder] GATE_BE_LOAD_FAILED resource={} ({})",
                    RESOURCE, broken.toString());
        }
        entries = loaded;
        return loaded;
    }
}
