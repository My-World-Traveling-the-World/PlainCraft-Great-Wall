package local.plaincraft.greatwall.component;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import local.plaincraft.greatwall.gameplay.TemplateLoot;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.BlockEntityIntent;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/** 冻结已核验的实心模板和装饰；净空、地基及接墙规则由构件规划单独决定。 */
public final class ImportedWallTemplate {
    public static final String DECORATION = "templateDecoration";
    public static final String DETAILS_V7 = "/data/plaincraft_great_wall/wall_templates/details_v7.json";
    public static final String DETAILS_V8 = "/data/plaincraft_great_wall/wall_templates/details_v8.json";
    public static final String DETAILS_V11 = "/data/plaincraft_great_wall/wall_templates/details_v11.json";
    private static final String DIRECTORY = "/data/plaincraft_great_wall/wall_templates/v2/";
    private final Point3i size;
    private final List<Cell> cells;
    private final List<List<BlockSpec>> palettes;

    public enum Asset {
        GATE("gate"), ENEMY_TOWER("enemy_tower"), BEACON("beacon"),
        CORNER_TOWER("corner_tower"), CHENGHAI_TOWER("chenghai_tower"),
        PASS("pass", SiteKind.PASS, 117, 50, 98, 62),
        OUTPOST("outpost", SiteKind.OUTPOST, 45, 34, 17, 8),
        WATER("water", SiteKind.SLUICE, 83, 33, 21, 10),
        BASTION("bastion", SiteKind.BASTION, 71, 41, 31, 15),
        COAST("coast", SiteKind.COAST, 47, 34, 29, 14),
        CAMP("camp", SiteKind.CAMP, 89, 28, 52, 46),
        LODGE("lodge", SiteKind.LODGE, 43, 28, 19, 13),
        SIGNAL("signal", SiteKind.SIGNAL, 25, 23, 37, 5),
        POST_HOUSE("post_house", SiteKind.POST_HOUSE, 65, 18, 54, 5);

        private final String name;
        private volatile ImportedWallTemplate loaded;

        final Point3i dimensions;
        final int axisZ;
        private final SiteKind kind;

        Asset(String name) {
            this.name = name;
            dimensions = null;
            axisZ = 0;
            kind = switch (name) {
                case "gate" -> SiteKind.GATE;
                case "enemy_tower" -> SiteKind.ENEMY_TOWER;
                case "beacon" -> SiteKind.BEACON;
                default -> SiteKind.FORT;
            };
        }

        Asset(String name, SiteKind kind, int x, int y, int z, int axisZ) {
            this.name = name;
            this.kind = kind;
            this.dimensions = new Point3i(x, y, z);
            this.axisZ = axisZ;
        }

        public SiteKind kind() { return kind; }
        public boolean landmarkOnly() { return dimensions != null; }

        public boolean available(int version) {
            if (this == POST_HOUSE) return WallRecipeRules.postHouse(version);
            return !landmarkOnly() || WallRecipeRules.hasLandmarks(version);
        }

        public String resourceName(int version) {
            return this == POST_HOUSE && WallRecipeRules.postHouseStairs(version) ? "post_house_v10" : name;
        }

        public ImportedWallTemplate template(int version) {
            if (version == WallRecipeRules.WORKSTATIONS) {
                return Workstations.CACHE.computeIfAbsent(this, asset -> asset.template(WallRecipeRules.POST_HOUSE_STAIRS)
                        .withInteriors(asset.name, Workstations.CHANGES.get(asset.name)));
            }
            if (this == POST_HOUSE && version == WallRecipeRules.POST_HOUSE_STAIRS) return PostHouseStairs.INSTANCE;
            if (WallRecipeRules.interiors(version)) {
                return Interiors.CACHE.computeIfAbsent(this, asset -> asset.template(WallRecipeRules.LANTERNS_AND_BARRELS)
                        .withInteriors(asset.name, Interiors.CHANGES.get(asset.name)));
            }
            if (version != WallRecipeRules.LANTERNS_AND_BARRELS) return template();
            return Details.CACHE.computeIfAbsent(this, asset ->
                    asset.template().withDetails(asset.name, Details.CHANGES.get(asset.name)));
        }

        public ImportedWallTemplate template() {
            var current = loaded;
            if (current != null) return current;
            synchronized (this) {
                // 只首次解压；跨区块与多个站点共用不可变体素和调色板。
                if (loaded == null) loaded = read(name, ImportedWallTemplate::runtimeLanternEntity);
                return loaded;
            }
        }
    }

    public record Entity(String type, String decoration) {}
    public record Cell(Point3i local, int state, int localId, Entity entity) {}

    private record Change(Point3i from, Point3i to, BlockSpec before, BlockSpec after) {}

    private static final class Details {
        static final Map<Asset, ImportedWallTemplate> CACHE = new ConcurrentHashMap<>();
        static final Map<String, List<Change>> CHANGES = loadChanges(DETAILS_V7);
    }

    private static final class PostHouseStairs {
        static final ImportedWallTemplate INSTANCE = read(Asset.POST_HOUSE.resourceName(WallRecipeRules.POST_HOUSE_STAIRS),
                ImportedWallTemplate::runtimeLanternEntity);
    }

    private static final class Interiors {
        static final Map<Asset, ImportedWallTemplate> CACHE = new ConcurrentHashMap<>();
        static final Map<String, List<Change>> CHANGES = loadChanges(DETAILS_V8);
    }

    private static final class Workstations {
        static final Map<Asset, ImportedWallTemplate> CACHE = new ConcurrentHashMap<>();
        static final Map<String, List<Change>> CHANGES = loadChanges(DETAILS_V11);
    }

    private static Map<String, List<Change>> loadChanges(String resource) {
        try (var stream = ImportedWallTemplate.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IOException("缺少楼体修正表");
            var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
            var changes = new Gson().fromJson(reader, new TypeToken<Map<String, List<Change>>>() {});
            var names = java.util.Arrays.stream(Asset.values()).map(asset -> asset.name).toList();
            if (!names.containsAll(changes.keySet())) throw new IOException("修正表包含未知楼体");
            return Map.copyOf(changes);
        } catch (IOException failure) {
            throw new IllegalStateException("无法装载 " + resource, failure);
        }
    }

    private ImportedWallTemplate(Point3i size, List<Cell> cells, List<List<BlockSpec>> palettes) {
        this.size = size;
        this.cells = List.copyOf(cells);
        this.palettes = List.copyOf(palettes);
    }

    public Point3i size() { return size; }
    public List<Cell> cells() { return cells; }
    public BlockSpec state(Cell cell, Rotation rotation) { return palettes.get(rotation.ordinal()).get(cell.state()); }

    /** 复用原始模板的体素及方块实体。仅在首次加载 v7 时替换有修正的格子。 */
    private ImportedWallTemplate withDetails(String name, List<Change> changes) {
        if (changes == null) return this;
        var pending = changes.stream().collect(Collectors.toMap(Change::from, Function.identity()));
        var occupied = new BitSet();
        for (var cell : cells) occupied.set(cell.localId());
        var revised = new ArrayList<>(cells);
        var updatedPalettes = palettes.stream().map(ArrayList::new).toList();
        for (int i = 0; i < cells.size(); i++) {
            var cell = cells.get(i);
            var change = pending.remove(cell.local());
            if (change == null) continue;
            var before = BlockCatalog.specification(BlockCatalog.resolveState(change.before()));
            if (!state(cell, Rotation.NONE).equals(before) || cell.local().y() == 0) {
                throw new IllegalStateException("模板修正的原格与实物不符: " + name + " " + cell.local());
            }
            if (change.to() != null) {
                // 只允许同层移入原有空格。实体跟随方块，收据与战利品种子按新位置计算。
                var to = change.to();
                int localId = (to.y() * size.z() + to.z()) * size.x() + to.x();
                if (change.after() != null || to.y() != cell.local().y() || to.x() < 0 || to.x() >= size.x()
                        || to.z() < 0 || to.z() >= size.z() || occupied.get(localId)) {
                    throw new IllegalStateException("模板修正目标无效: " + name + " " + to);
                }
                occupied.set(localId);
                revised.set(i, new Cell(to, cell.state(), localId, cell.entity()));
            } else {
                if (change.after() == null || !before.id().equals(change.after().id()) || cell.entity() != null) {
                    throw new IllegalStateException("模板修正状态无效: " + name + " " + cell.local());
                }
                int index = appendState(updatedPalettes, BlockCatalog.resolveState(change.after()));
                revised.set(i, new Cell(cell.local(), index, cell.localId(), null));
            }
        }
        if (!pending.isEmpty()) throw new IllegalStateException("模板修正缺少原格: " + name + " " + pending.keySet());
        return new ImportedWallTemplate(size, revised, updatedPalettes.stream().map(List::copyOf).toList());
    }

    /** 仅在上一版空格追加普通方块，保留原楼体的底板、实体与本地编号。 */
    private ImportedWallTemplate withInteriors(String name, List<Change> additions) {
        if (additions == null) return this;
        var occupied = new BitSet();
        for (var cell : cells) occupied.set(cell.localId());
        var revised = new ArrayList<Cell>(cells.size() + additions.size());
        revised.addAll(cells);
        var updatedPalettes = palettes.stream().map(ArrayList::new).toList();
        for (var change : additions) {
            var to = change.to();
            if (change.from() != null || change.before() != null || change.after() == null || to == null
                    || to.x() < 0 || to.x() >= size.x() || to.y() <= 0 || to.y() >= size.y()
                    || to.z() < 0 || to.z() >= size.z()) {
                throw new IllegalStateException("室内陈设位置无效: " + name + " " + to);
            }
            int localId = (to.y() * size.z() + to.z()) * size.x() + to.x();
            var state = BlockCatalog.resolveState(change.after());
            if (occupied.get(localId) || state.isAir() || state.hasBlockEntity() || !state.getFluidState().isEmpty()) {
                throw new IllegalStateException("室内陈设占位冲突或状态无效: " + name + " " + to);
            }
            occupied.set(localId);
            int index = updatedPalettes.getFirst().indexOf(change.after());
            if (index < 0) index = appendState(updatedPalettes, state);
            revised.add(new Cell(to, index, localId, null));
        }
        return new ImportedWallTemplate(size, revised, updatedPalettes.stream().map(List::copyOf).toList());
    }

    private static int appendState(List<ArrayList<BlockSpec>> palettes, BlockState state) {
        int index = palettes.getFirst().size();
        for (var rotation : Rotation.values()) {
            palettes.get(rotation.ordinal()).add(BlockCatalog.specification(state.rotate(rotation)));
        }
        return index;
    }

    public BlockEntityIntent entityIntent(Cell cell, Point3i world, long worldSeed, SiteId site) {
        if (cell.entity() == null) throw new IllegalArgumentException("模板格没有方块实体: " + cell.local());
        var fields = new HashMap<>(TemplateLoot.fields(state(cell, Rotation.NONE).id(), cell.local().y(),
                worldSeed, site, cell.localId()));
        // 即使实体没有可复制的装饰也标记其来源，不能退回样板库存或程序化规则。
        fields.put(DECORATION, cell.entity().decoration());
        return new BlockEntityIntent(world, cell.entity().type(), site, cell.localId(), fields);
    }

    public static Point3i rotateOffset(Point3i p, Rotation rotation) {
        // 正交整数变换与原版方块朝向共用同一个旋转，避免角楼楼梯、门与墙端错位。
        return switch (rotation) {
            case NONE -> p;
            case CLOCKWISE_90 -> new Point3i(-p.z(), p.y(), p.x());
            case CLOCKWISE_180 -> new Point3i(-p.x(), p.y(), -p.z());
            case COUNTERCLOCKWISE_90 -> new Point3i(p.z(), p.y(), -p.x());
        };
    }

    /** 模板来源是原版存档；联动模组给悬挂灯笼增加的实体由当前方块工厂提供。 */
    static Entity runtimeLanternEntity(BlockState state) {
        if (!state.hasBlockEntity()) return null;
        if (state.getBlock() instanceof EntityBlock factory) {
            var entity = factory.newBlockEntity(BlockPos.ZERO, state);
            if (entity != null && entity.getType().isValid(state)) {
                var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType());
                // 悬挂效果由运行时创建；不复制探测用的坐标或样板库存。
                if (type != null) return new Entity(type.toString(), "{}");
            }
        }
        throw new IllegalStateException("运行时灯笼没有兼容的方块实体工厂: " + state);
    }

    static ImportedWallTemplate read(String name, Function<BlockState, Entity> defaultLantern) {
        try (var in = ImportedWallTemplate.class.getResourceAsStream(DIRECTORY + name + ".nbt")) {
            if (in == null) throw new IOException("缺少内置模板资源");
            var root = NbtIo.readCompressed(in, NbtAccounter.create(96L * 1024 * 1024));
            var dimensions = root.getList("size", Tag.TAG_INT);
            if (root.getInt("DataVersion") != 3955 || dimensions.size() != 3
                    || !root.getList("entities", Tag.TAG_COMPOUND).isEmpty()) {
                throw new IOException("不支持的模板版本或实体格式");
            }
            var size = new Point3i(dimensions.getInt(0), dimensions.getInt(1), dimensions.getInt(2));
            long volume = (long) size.x() * size.y() * size.z();
            // 关城含两座院落，整件包围盒 573300 格。只为实际体素分配施工意图。
            if (size.x() <= 0 || size.y() <= 0 || size.z() <= 0 || volume > 600_000) {
                throw new IOException("模板尺寸超出单件预算: " + size);
            }
            var palette = root.getList("palette", Tag.TAG_COMPOUND);
            var nativeStates = new ArrayList<net.minecraft.world.level.block.state.BlockState>(palette.size());
            for (int i = 0; i < palette.size(); i++) {
                var entry = palette.getCompound(i);
                var properties = entry.getCompound("Properties");
                var spec = new HashMap<String, String>();
                for (String key : properties.getAllKeys()) spec.put(key, properties.getString(key));
                nativeStates.add(BlockCatalog.resolveState(new BlockSpec(entry.getString("Name"), spec)));
            }
            var rotations = new ArrayList<List<BlockSpec>>();
            for (Rotation rotation : Rotation.values()) {
                rotations.add(nativeStates.stream().map(state -> BlockCatalog.specification(state.rotate(rotation))).toList());
            }
            var blocks = root.getList("blocks", Tag.TAG_COMPOUND);
            if (blocks.isEmpty() || blocks.size() > volume) throw new IOException("模板未包含有效体素");
            var used = new BitSet((int) volume);
            // 同一调色板状态可能有数百格，默认实体描述只向工厂取一次，不能逐格创建临时实体。
            var lanternDefaults = new HashMap<Integer, java.util.Optional<Entity>>();
            var cells = new ArrayList<Cell>(blocks.size());
            for (int i = 0; i < blocks.size(); i++) {
                var block = blocks.getCompound(i);
                var pos = block.getList("pos", Tag.TAG_INT);
                int x = pos.getInt(0), y = pos.getInt(1), z = pos.getInt(2);
                int index = block.getInt("state");
                if (pos.size() != 3 || x < 0 || x >= size.x() || y < 0 || y >= size.y() || z < 0 || z >= size.z()
                        || !block.contains("state", Tag.TAG_INT) || index < 0 || index >= nativeStates.size()) {
                    throw new IOException("模板体素越界: " + i);
                }
                int localId = (y * size.z() + z) * size.x() + x;
                var state = nativeStates.get(index);
                if (used.get(localId) || state.isAir()) {
                    throw new IOException("模板含重复格或非稀疏空气: " + localId);
                }
                used.set(localId);
                Entity entity = null;
                if (block.contains("nbt", Tag.TAG_COMPOUND)) {
                    var payload = block.getCompound("nbt").copy();
                    String type = payload.getString("id");
                    var registryType = net.minecraft.core.registries.BuiltInRegistries.BLOCK_ENTITY_TYPE
                            .getOptional(net.minecraft.resources.ResourceLocation.parse(type));
                    if (!state.hasBlockEntity() || registryType.isEmpty() || !registryType.get().isValid(state)) {
                        throw new IOException("模板方块与实体类型不匹配: " + localId + " " + type);
                    }
                    payload.remove("id");
                    entity = new Entity(type, payload.toString());
                } else {
                    if (block.contains("nbt")) throw new IOException("模板方块实体格式错误: " + localId);
                    if (state.getBlock() instanceof LanternBlock) {
                        entity = lanternDefaults.computeIfAbsent(index,
                                ignored -> java.util.Optional.ofNullable(defaultLantern.apply(state))).orElse(null);
                    }
                    if (entity == null && state.hasBlockEntity()) {
                        throw new IOException("模板缺失方块实体: " + localId + " " + state);
                    }
                }
                cells.add(new Cell(new Point3i(x, y, z), index, localId, entity));
            }
            return new ImportedWallTemplate(size, cells, rotations);
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("无法装载正式长城模板: " + name, failure);
        }
    }
}
