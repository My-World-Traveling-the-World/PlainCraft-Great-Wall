package local.plaincraft.greatwall.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import local.plaincraft.greatwall.GreatWallMod;
import net.fabricmc.loader.api.FabricLoader;

/** 配置界面和文件共用当前值，每个世界在授权前取得独立的启动快照。 */
public final class GreatWallConfig {
    /** 长度为零时以冻结世界的水平边界为限。 */
    public static final long UNLIMITED_LENGTH = 0L;
    /** 保留旧无限墙开头四段的默认值。 */
    public static final int DEFAULT_PREWARM_SEGMENTS = 4;
    /** 界面按此长度把格数换算为段数。 */
    public static final int SEGMENT_BLOCKS = 2048;
    /** 当前启动编译仍需保留整窗证据。超长有限墙继续由后台推进，直到支持跨窗口取证。 */
    public static final long MAX_WALL_LENGTH_BLOCKS = 100_000L;
    public static final int MAX_UNLIMITED_PREWARM_BLOCKS = (int) MAX_WALL_LENGTH_BLOCKS;
    public static final int MAX_LANE_BATCH_OPERATIONS = 4096;
    private static final String FILE_NAME = "greatwall.json";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile GreatWallConfig instance;
    /** 预热长度也要固定到本次启动，避免选轴后、规划前的界面编辑改变工作窗口。 */
    public record WorldSettings(Semantic parameters, int unlimitedPrewarmBlocks) {}
    private static volatile WorldSettings frozenSettings;

    private long wallLengthBlocks = UNLIMITED_LENGTH;
    // 只影响开局工作的范围，不写进配方摘要；会话启动时取一次。
    private int unlimitedPrewarmBlocks = DEFAULT_PREWARM_SEGMENTS * SEGMENT_BLOCKS;
    /** 只把连续的大海作为收口候选；河湖不能再被旧50格阈值截断。 */
    private int oceanBreakLengthBlocks = 512;

    // 选线权重。当前生效字段见 Semantic.landFirstDigest。
    /** 单步坡度权重（负值惩罚）。 */
    private int ridgeSlopeWeight = -5;
    /** 转向权重（负值惩罚）。 */
    private int ridgeTurnWeight = -2;
    /** 偏离中轴权重（负值惩罚）。 */
    private int ridgeDepartureWeight = -1;
    /** 累计坡度（连续爬坡）惩罚（负值）。 */
    private int ridgeAccumulatedSlopeWeight = -6;

    // 运行参数只控制调度和占用。
    /** 专用精采样驱动间隔，单位为毫秒。 */
    private int fineSampleDriverIntervalMs = 1;

    /** 每个采样通道每轮允许执行的操作数。 */
    private int laneBatchOperations = 256;

    /** 新世界冻结这六项生成参数。调度和无限预热窗口独立管理。 */
    public record Semantic(long wallLengthBlocks, int ridgeSlopeWeight, int ridgeTurnWeight,
            int ridgeDepartureWeight, int ridgeAccumulatedSlopeWeight, int oceanBreakLengthBlocks) {
        public boolean bounded() { return wallLengthBlocks > UNLIMITED_LENGTH; }

        /** 冻结后的有限墙段数，无限墙返回零。 */
        public long configuredSegments() {
            if (!bounded()) return 0L;
            return segmentsFor(wallLengthBlocks);
        }

        /** 现行配方只冻结会改变成品的旋钮，旧抽稀等不再使新世界的计划失效。 */
        public String landFirstDigest() {
            // 第四版清退普通建筑避让余量，冻结身份只包含现行选线实际使用的参数。
            var fields = java.nio.ByteBuffer.allocate(Long.BYTES + 6 * Integer.BYTES);
            fields.putInt(4).putLong(wallLengthBlocks).putInt(ridgeSlopeWeight).putInt(ridgeTurnWeight)
                    .putInt(ridgeDepartureWeight).putInt(ridgeAccumulatedSlopeWeight)
                    .putInt(oceanBreakLengthBlocks);
            return local.plaincraft.greatwall.geometry.DeterministicHash.sha256(fields.array());
        }
    }

    /** 读取界面的当前参数，生成时通过 {@link #parameters()} 取得世界快照。 */
    public Semantic semantic() {
        return new Semantic(wallLengthBlocks, ridgeSlopeWeight, ridgeTurnWeight, ridgeDepartureWeight,
                ridgeAccumulatedSlopeWeight, oceanBreakLengthBlocks());
    }

    /** 同一进程切换存档时重新取界面已保存的配置。调用者持有返回的快照直至本世界关闭。 */
    public static synchronized WorldSettings freezeParameters() {
        var current = get();
        frozenSettings = new WorldSettings(current.semantic(), current.unlimitedPrewarmBlocks());
        return frozenSettings;
    }

    /** 独立规划器和离线夹具可以在没有启动会话时取一次默认快照。 */
    public static WorldSettings settings() {
        var value = frozenSettings;
        if (value != null) return value;
        synchronized (GreatWallConfig.class) {
            return frozenSettings == null ? freezeParameters() : frozenSettings;
        }
    }

    public static Semantic parameters() { return settings().parameters(); }

    public long wallLengthBlocks() { return wallLengthBlocks; }

    /** 海洋收口阈值与界面共用 64 到 2048 格的边界。 */
    // 水文证据目前只含相邻段；阈值不超过一段，任一过海段都能拿到完整阈值邻域。
    public int oceanBreakLengthBlocks() { return Math.clamp(oceanBreakLengthBlocks, 64, SEGMENT_BLOCKS); }
    public void setOceanBreakLengthBlocks(int value) { oceanBreakLengthBlocks = value; }

    /** 最短间隔为一毫秒。 */
    public int fineSampleDriverIntervalMs() { return Math.max(1, fineSampleDriverIntervalMs); }

    /** 每批操作数限制在 1 到 4096。 */
    public int laneBatchOperations() { return Math.clamp(laneBatchOperations, 1, MAX_LANE_BATCH_OPERATIONS); }

    // 文件与界面保留输入原值，统一在读取时限制范围。
    public void setFineSampleDriverIntervalMs(int value) { this.fineSampleDriverIntervalMs = value; }
    public void setLaneBatchOperations(int value) { this.laneBatchOperations = value; }

    public int ridgeSlopeWeight() { return ridgeSlopeWeight; }
    public int ridgeTurnWeight() { return ridgeTurnWeight; }
    public int ridgeDepartureWeight() { return ridgeDepartureWeight; }
    public int ridgeAccumulatedSlopeWeight() { return ridgeAccumulatedSlopeWeight; }

    public void setRidgeSlopeWeight(int v) { this.ridgeSlopeWeight = v; }
    public void setRidgeTurnWeight(int v) { this.ridgeTurnWeight = v; }
    public void setRidgeDepartureWeight(int v) { this.ridgeDepartureWeight = v; }
    public void setRidgeAccumulatedSlopeWeight(int v) { this.ridgeAccumulatedSlopeWeight = v; }

    public void setWallLengthBlocks(long value) {
        this.wallLengthBlocks = clampWallLengthBlocks(value);
    }

    public static long clampWallLengthBlocks(long blocks) {
        // 界面与手改 JSON 的有限长度共用一个上限；0 仍是既有无限模式标记。
        return Math.clamp(blocks, UNLIMITED_LENGTH, MAX_WALL_LENGTH_BLOCKS);
    }

    public int unlimitedPrewarmBlocks() { return unlimitedPrewarmBlocks; }

    public void setUnlimitedPrewarmBlocks(int blocks) {
        // 至少请求一段；禁止配置直接制造超出单窗口工作集的无限墙启动任务。
        unlimitedPrewarmBlocks = Math.clamp(blocks, 1, MAX_UNLIMITED_PREWARM_BLOCKS);
    }

    public static long segmentsFor(long blocks) {
        // 先减后除，避免 Long.MAX_VALUE 向上取整时溢出变成一段。
        return blocks <= 0 ? 0L : 1L + (blocks - 1L) / SEGMENT_BLOCKS;
    }

    /** 按界面设置判断是否为有限墙。 */
    public boolean bounded() { return wallLengthBlocks > UNLIMITED_LENGTH; }

    /** 界面显示的有限墙段数，无限墙返回零。 */
    public long configuredSegments() {
        return segmentsFor(wallLengthBlocks);
    }

    /** 配置页展示单窗口段数；具体世界还要按冻结边界再收紧。 */
    public long prewarmSegmentsTarget() {
        return startupSegments(wallLengthBlocks, unlimitedPrewarmBlocks);
    }

    public static long startupSegments(long wallLengthBlocks, int unlimitedPrewarmBlocks) {
        if (wallLengthBlocks <= 0) return segmentsFor(unlimitedPrewarmBlocks);
        return segmentsFor(clampWallLengthBlocks(wallLengthBlocks));
    }

    public GreatWallConfig copy() {
        var copy = new GreatWallConfig();
        copy.applyFrom(this);
        return copy;
    }

    /** 把编辑副本的字段应用到当前配置。 */
    public void applyFrom(GreatWallConfig other) {
        Objects.requireNonNull(other);
        setWallLengthBlocks(other.wallLengthBlocks);
        setUnlimitedPrewarmBlocks(other.unlimitedPrewarmBlocks);
        oceanBreakLengthBlocks = other.oceanBreakLengthBlocks;
        ridgeSlopeWeight = other.ridgeSlopeWeight;
        ridgeTurnWeight = other.ridgeTurnWeight;
        ridgeDepartureWeight = other.ridgeDepartureWeight;
        ridgeAccumulatedSlopeWeight = other.ridgeAccumulatedSlopeWeight;
        fineSampleDriverIntervalMs = other.fineSampleDriverIntervalMs;
        laneBatchOperations = other.laneBatchOperations;
    }

    public static GreatWallConfig get() {
        var current = instance;
        if (current != null) return current;
        synchronized (GreatWallConfig.class) {
            if (instance == null) instance = load();
            return instance;
        }
    }

    /** 优先使用 Fabric 配置目录，独立测试可使用工作目录下的 config。 */
    public static Path file() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
        } catch (RuntimeException | LinkageError noLoader) {
            return Path.of("config", FILE_NAME).toAbsolutePath();
        }
    }

    private static GreatWallConfig load() {
        var config = new GreatWallConfig();
        Path path = file();
        if (!Files.isRegularFile(path)) {
            write(config);
            return config;
        }
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            var json = GSON.fromJson(text, JsonObject.class);
            if (json == null) return config;
            if (json.has("wallLengthBlocks")) {
                try { config.setWallLengthBlocks(json.get("wallLengthBlocks").getAsLong()); }
                catch (RuntimeException malformed) { /* 字段无效时沿用默认值 */ }
            }
            readInt(json, "unlimitedPrewarmBlocks", config::setUnlimitedPrewarmBlocks);
            readInt(json, "oceanBreakLengthBlocks", config::setOceanBreakLengthBlocks);
            // 各字段独立解析，缺失或格式错误的字段保留默认值。
            readInt(json, "ridgeSlopeWeight", v -> config.ridgeSlopeWeight = v);
            readInt(json, "ridgeTurnWeight", v -> config.ridgeTurnWeight = v);
            readInt(json, "ridgeDepartureWeight", v -> config.ridgeDepartureWeight = v);
            readInt(json, "ridgeAccumulatedSlopeWeight", v -> config.ridgeAccumulatedSlopeWeight = v);
            readInt(json, "fineSampleDriverIntervalMs", v -> config.fineSampleDriverIntervalMs = v);
            readInt(json, "laneBatchOperations", v -> config.laneBatchOperations = v);
        } catch (IOException | RuntimeException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:config] {} is unreadable; defaults in use", path, failure);
        }
        return config;
    }

    private static void readInt(JsonObject json, String key, java.util.function.IntConsumer setter) {
        if (json.has(key)) {
            try { setter.accept(json.get(key).getAsInt()); }
            catch (RuntimeException malformed) { /* 字段无效时沿用默认值 */ }
        }
    }

    /** 保存配置，写入失败保留日志。 */
    public static void write(GreatWallConfig config) {
        persist(config);
    }

    private static boolean persist(GreatWallConfig config) {
        Objects.requireNonNull(config);
        var json = new JsonObject();
        json.addProperty("wallLengthBlocks", config.wallLengthBlocks);
        json.addProperty("unlimitedPrewarmBlocks", config.unlimitedPrewarmBlocks);
        json.addProperty("oceanBreakLengthBlocks", config.oceanBreakLengthBlocks);
        // 派生段数只供查看，加载时按实际长度重算。
        json.addProperty("prewarmSegmentsDerived", config.prewarmSegmentsTarget());
        json.addProperty("ridgeSlopeWeight", config.ridgeSlopeWeight);
        json.addProperty("ridgeTurnWeight", config.ridgeTurnWeight);
        json.addProperty("ridgeDepartureWeight", config.ridgeDepartureWeight);
        json.addProperty("ridgeAccumulatedSlopeWeight", config.ridgeAccumulatedSlopeWeight);
        json.addProperty("fineSampleDriverIntervalMs", config.fineSampleDriverIntervalMs);
        json.addProperty("laneBatchOperations", config.laneBatchOperations);
        Path path = file();
        try {
            Files.createDirectories(path.getParent());
            if (Files.isDirectory(path)) throw new IOException("Expected a config file, found a directory");
            // 先写同目录临时文件，再替换配置，避免中断留下半份内容。
            Path temporary = Files.createTempFile(path.getParent(), FILE_NAME, ".tmp");
            try {
                Files.writeString(temporary, GSON.toJson(json), StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            return true;
        } catch (IOException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:config] could not persist {}", path, failure);
            return false;
        }
    }

    /** 写入成功后一次性发布编辑副本，采样线程不会读到只更新了一半的设置。 */
    public static synchronized boolean saveEdited(GreatWallConfig edited) {
        var next = edited.copy();
        if (!persist(next)) return false;
        instance = next;
        warnIfParametersChanged();
        return true;
    }

    /** 保存后对照启动时的陆地选线摘要，运行中的规划继续用原快照。 */
    public static synchronized void save() {
        if (persist(get())) warnIfParametersChanged();
    }

    private static void warnIfParametersChanged() {
        var frozen = frozenSettings;
        if (frozen == null) return;
        // 配置界面只服务现行正式配方，保存提示和新世界重开采用同一份身份。
        String live = get().semantic().landFirstDigest();
        String original = frozen.parameters().landFirstDigest();
        if (!original.equals(live)) {
            GreatWallMod.LOGGER.warn("[GreatWall:config] generation parameters changed ({} -> {}); this world "
                    + "keeps using the frozen set, and the next time it is opened it will require a new world",
                    original, live);
        }
    }

    /** 清空配置和快照，下次访问时重新加载。 */
    public static void reload() {
        synchronized (GreatWallConfig.class) {
            instance = null;
            frozenSettings = null;
        }
    }
}
