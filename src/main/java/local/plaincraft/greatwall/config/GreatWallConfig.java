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
    /** 刀锋山脊（中心凸起）权重：正值奖励凸起、负值惩罚凸起。默认 +4 保持原行为。 */
    private int ridgeWeight = 4;
    /** 突出度（中心相对周边）权重。 */
    private int ridgeProminenceWeight = 2;
    /** 单步坡度权重（负值惩罚）。 */
    private int ridgeSlopeWeight = -5;
    /** 转向权重（负值惩罚）。 */
    private int ridgeTurnWeight = -2;
    /** 水域权重（负值惩罚）。 */
    private int ridgeWetWeight = -8;
    /** 偏离中轴权重（负值惩罚）。 */
    private int ridgeDepartureWeight = -1;
    /** 平坦山顶阈值：中心与两侧平均落差 ≤ 此格数视为「平坦山顶」（可走，奖励）。 */
    private int summitFlatThreshold = 2;
    /** 平坦山顶奖励（正值）。 */
    private int summitFlatReward = 3;
    /** 窄刀锋惩罚（负值，中心远高于两侧时）。 */
    private int knifeRidgePenalty = -6;
    /** 两侧不对称（斜坡）惩罚（负值）。 */
    private int ridgeAsymmetryWeight = -3;
    /** 累计坡度（连续爬坡）惩罚（负值）。 */
    private int ridgeAccumulatedSlopeWeight = -6;
    /** 结构避让余量（格），中心线接近结构足迹此距离内视为障碍。 */
    private int obstacleMarginBlocks = 8;

    // 运行参数只控制调度和占用。
    /** 专用精采样驱动间隔，单位为毫秒。 */
    private int fineSampleDriverIntervalMs = 1;

    /** 每个采样通道每轮允许执行的操作数。 */
    private int laneBatchOperations = 256;

    /** 每个通道缓存的已烘焙区块数。 */
    private int chunkCacheLimit = 128;

    /** 断面侧翼采样间距。中心带和两端逐格采样。 */
    private int fineStep = 4;
    /** 相邻已采列高差达到此值就把该区间整段精采（墙基正是在台阶处换层）。 */
    private int steepThreshold = 3;
    /** 任何已采列报水时是否把整条横断面升级为全分辨率（并传播到下一个路线点）。 */
    private boolean refineWater = true;
    /** 中心带半宽（格）：此范围内一律逐格精采，抽稀不进入墙主体。默认 8（真机提速档）。 */
    private int coreHalfWidth = 8;

    /** 沿路线与横向的采样网格步长。较大值可能漏掉窄水带和尖峰。 */
    private int fineSampleGridStep = 1;
    /** 采样网格步长的合法上限：4 已把采样列数压到约 1/16，再粗就会让窄地形特征大面积漏检。 */
    public static final int MAX_FINE_SAMPLE_GRID_STEP = 4;

    /** 启动时冻结的生成参数。陆地优先算法用 {@link #landFirstDigest()} 标识实际选线输入。 */
    public record Semantic(long wallLengthBlocks, int ridgeWeight, int ridgeProminenceWeight,
            int ridgeSlopeWeight, int ridgeTurnWeight, int ridgeWetWeight, int ridgeDepartureWeight,
            int summitFlatThreshold, int summitFlatReward, int knifeRidgePenalty,
            int ridgeAsymmetryWeight, int ridgeAccumulatedSlopeWeight, int obstacleMarginBlocks,
            int fineStep, int steepThreshold, boolean refineWater, int coreHalfWidth,
            int fineSampleGridStep, int oceanBreakLengthBlocks) {
        /** 海洋收口阈值参与冻结摘要，不能让同一世界后半段突然采用另一种水域规则。 */
        public static final int SCHEMA = 3;

        /** 新安装时的默认参数。 */
        public static final Semantic DEFAULTS = new GreatWallConfig().semantic();

        public boolean bounded() { return wallLengthBlocks > UNLIMITED_LENGTH; }

        /** 冻结后的有限墙段数，无限墙返回零。 */
        public long configuredSegments() {
            if (!bounded()) return 0L;
            return segmentsFor(wallLengthBlocks);
        }

        /** 全字段摘要，按固定顺序编码以便对照配置变化。 */
        public String digest() {
            var bytes = new java.io.ByteArrayOutputStream(128);
            try (var out = new java.io.DataOutputStream(bytes)) {
                out.writeInt(SCHEMA);
                out.writeLong(wallLengthBlocks);
                out.writeInt(ridgeWeight);
                out.writeInt(ridgeProminenceWeight);
                out.writeInt(ridgeSlopeWeight);
                out.writeInt(ridgeTurnWeight);
                out.writeInt(ridgeWetWeight);
                out.writeInt(ridgeDepartureWeight);
                out.writeInt(summitFlatThreshold);
                out.writeInt(summitFlatReward);
                out.writeInt(knifeRidgePenalty);
                out.writeInt(ridgeAsymmetryWeight);
                out.writeInt(ridgeAccumulatedSlopeWeight);
                out.writeInt(obstacleMarginBlocks);
                out.writeInt(fineStep);
                out.writeInt(steepThreshold);
                out.writeBoolean(refineWater);
                out.writeInt(coreHalfWidth);
                out.writeInt(fineSampleGridStep);
                out.writeInt(oceanBreakLengthBlocks);
            } catch (java.io.IOException impossible) {
                throw new IllegalStateException(impossible);
            }
            return local.plaincraft.greatwall.geometry.DeterministicHash.sha256(bytes.toByteArray());
        }

        /** 现行配方只冻结会改变成品的旋钮，旧抽稀等不再使新世界的计划失效。 */
        public String landFirstDigest() {
            // 第三版纳入连续陆地复查，避免沿用旧选线算法的分段缓存。
            var fields = java.nio.ByteBuffer.allocate(Long.BYTES + 7 * Integer.BYTES);
            fields.putInt(3).putLong(wallLengthBlocks).putInt(ridgeSlopeWeight).putInt(ridgeTurnWeight)
                    .putInt(ridgeDepartureWeight).putInt(ridgeAccumulatedSlopeWeight).putInt(obstacleMarginBlocks)
                    .putInt(oceanBreakLengthBlocks);
            return local.plaincraft.greatwall.geometry.DeterministicHash.sha256(fields.array());
        }
    }

    /** 读取界面的当前参数，生成时通过 {@link #parameters()} 取得世界快照。 */
    public Semantic semantic() {
        return new Semantic(wallLengthBlocks, ridgeWeight, ridgeProminenceWeight, ridgeSlopeWeight,
                ridgeTurnWeight, ridgeWetWeight, ridgeDepartureWeight, summitFlatThreshold,
                summitFlatReward, knifeRidgePenalty, ridgeAsymmetryWeight, ridgeAccumulatedSlopeWeight,
                obstacleMarginBlocks(), fineStep(), steepThreshold(), refineWater(), coreHalfWidth(),
                fineSampleGridStep(), oceanBreakLengthBlocks());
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

    /** 界面参数的完整摘要，用于与启动快照对照。 */
    public static String parameterDigest() { return get().semantic().digest(); }

    public long wallLengthBlocks() { return wallLengthBlocks; }

    /** 与界面共用边界，避免手改JSON制造无法计量的负长度。 */
    // 水文证据目前只含相邻段；阈值不超过一段，任一过海段都能拿到完整阈值邻域。
    public int oceanBreakLengthBlocks() { return Math.clamp(oceanBreakLengthBlocks, 64, SEGMENT_BLOCKS); }
    public void setOceanBreakLengthBlocks(int value) { oceanBreakLengthBlocks = value; }

    /** 最短间隔为一毫秒。 */
    public int fineSampleDriverIntervalMs() { return Math.max(1, fineSampleDriverIntervalMs); }

    /** 每批操作数限制在 1 到 4096。 */
    public int laneBatchOperations() { return Math.max(1, Math.min(4096, laneBatchOperations)); }

    /** 每个通道可缓存 4 到 256 个区块。 */
    public int chunkCacheLimit() { return Math.max(4, Math.min(256, chunkCacheLimit)); }

    // 文件与界面保留输入原值，统一在读取时限制范围。
    public void setFineSampleDriverIntervalMs(int value) { this.fineSampleDriverIntervalMs = value; }
    public void setLaneBatchOperations(int value) { this.laneBatchOperations = value; }
    public void setChunkCacheLimit(int value) { this.chunkCacheLimit = value; }

    public int fineStep() { return Math.max(1, Math.min(4, fineStep)); }
    public int steepThreshold() { return Math.max(1, Math.min(16, steepThreshold)); }
    public boolean refineWater() { return refineWater; }
    /** 中心带半宽受精采断面范围约束。 */
    public int coreHalfWidth() { return Math.max(0, Math.min(52, coreHalfWidth)); }

    /** 采样网格步长按格计算，取值上限为 {@value #MAX_FINE_SAMPLE_GRID_STEP}。 */
    public int fineSampleGridStep() {
        return Math.max(1, Math.min(MAX_FINE_SAMPLE_GRID_STEP, fineSampleGridStep));
    }

    public void setFineStep(int value) { this.fineStep = value; }
    public void setSteepThreshold(int value) { this.steepThreshold = value; }
    public void setRefineWater(boolean value) { this.refineWater = value; }
    public void setCoreHalfWidth(int value) { this.coreHalfWidth = value; }
    public void setFineSampleGridStep(int value) { this.fineSampleGridStep = value; }

    public int ridgeWeight() { return ridgeWeight; }
    public int ridgeProminenceWeight() { return ridgeProminenceWeight; }
    public int ridgeSlopeWeight() { return ridgeSlopeWeight; }
    public int ridgeTurnWeight() { return ridgeTurnWeight; }
    public int ridgeWetWeight() { return ridgeWetWeight; }
    public int ridgeDepartureWeight() { return ridgeDepartureWeight; }
    public int summitFlatThreshold() { return summitFlatThreshold; }
    public int summitFlatReward() { return summitFlatReward; }
    public int knifeRidgePenalty() { return knifeRidgePenalty; }
    public int ridgeAsymmetryWeight() { return ridgeAsymmetryWeight; }
    public int ridgeAccumulatedSlopeWeight() { return ridgeAccumulatedSlopeWeight; }
    // 配置文件可能绕过界面的 0..32；选址和施工必须使用同一上限，避免恶意或误填的超大扫描域。
    public int obstacleMarginBlocks() { return Math.clamp(obstacleMarginBlocks,0,32); }

    public void setRidgeWeight(int v) { this.ridgeWeight = v; }
    public void setRidgeProminenceWeight(int v) { this.ridgeProminenceWeight = v; }
    public void setRidgeSlopeWeight(int v) { this.ridgeSlopeWeight = v; }
    public void setRidgeTurnWeight(int v) { this.ridgeTurnWeight = v; }
    public void setRidgeWetWeight(int v) { this.ridgeWetWeight = v; }
    public void setRidgeDepartureWeight(int v) { this.ridgeDepartureWeight = v; }
    public void setSummitFlatThreshold(int v) { this.summitFlatThreshold = v; }
    public void setSummitFlatReward(int v) { this.summitFlatReward = v; }
    public void setKnifeRidgePenalty(int v) { this.knifeRidgePenalty = v; }
    public void setRidgeAsymmetryWeight(int v) { this.ridgeAsymmetryWeight = v; }
    public void setRidgeAccumulatedSlopeWeight(int v) { this.ridgeAccumulatedSlopeWeight = v; }
    public void setObstacleMarginBlocks(int v) { this.obstacleMarginBlocks = v; }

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
        copy.wallLengthBlocks = wallLengthBlocks;
        copy.unlimitedPrewarmBlocks = unlimitedPrewarmBlocks;
        copy.oceanBreakLengthBlocks = oceanBreakLengthBlocks;
        copy.ridgeWeight = ridgeWeight;
        copy.ridgeProminenceWeight = ridgeProminenceWeight;
        copy.ridgeSlopeWeight = ridgeSlopeWeight;
        copy.ridgeTurnWeight = ridgeTurnWeight;
        copy.ridgeWetWeight = ridgeWetWeight;
        copy.ridgeDepartureWeight = ridgeDepartureWeight;
        copy.summitFlatThreshold = summitFlatThreshold;
        copy.summitFlatReward = summitFlatReward;
        copy.knifeRidgePenalty = knifeRidgePenalty;
        copy.ridgeAsymmetryWeight = ridgeAsymmetryWeight;
        copy.ridgeAccumulatedSlopeWeight = ridgeAccumulatedSlopeWeight;
        copy.obstacleMarginBlocks = obstacleMarginBlocks;
        copy.fineSampleDriverIntervalMs = fineSampleDriverIntervalMs;
        copy.laneBatchOperations = laneBatchOperations;
        copy.chunkCacheLimit = chunkCacheLimit;
        copy.fineStep = fineStep;
        copy.steepThreshold = steepThreshold;
        copy.refineWater = refineWater;
        copy.coreHalfWidth = coreHalfWidth;
        copy.fineSampleGridStep = fineSampleGridStep;
        return copy;
    }

    /** 把编辑副本的字段应用到当前配置。 */
    public void applyFrom(GreatWallConfig other) {
        Objects.requireNonNull(other);
        setWallLengthBlocks(other.wallLengthBlocks);
        setUnlimitedPrewarmBlocks(other.unlimitedPrewarmBlocks);
        oceanBreakLengthBlocks = other.oceanBreakLengthBlocks;
        ridgeWeight = other.ridgeWeight;
        ridgeProminenceWeight = other.ridgeProminenceWeight;
        ridgeSlopeWeight = other.ridgeSlopeWeight;
        ridgeTurnWeight = other.ridgeTurnWeight;
        ridgeWetWeight = other.ridgeWetWeight;
        ridgeDepartureWeight = other.ridgeDepartureWeight;
        summitFlatThreshold = other.summitFlatThreshold;
        summitFlatReward = other.summitFlatReward;
        knifeRidgePenalty = other.knifeRidgePenalty;
        ridgeAsymmetryWeight = other.ridgeAsymmetryWeight;
        ridgeAccumulatedSlopeWeight = other.ridgeAccumulatedSlopeWeight;
        obstacleMarginBlocks = other.obstacleMarginBlocks;
        fineSampleDriverIntervalMs = other.fineSampleDriverIntervalMs;
        laneBatchOperations = other.laneBatchOperations;
        chunkCacheLimit = other.chunkCacheLimit;
        fineStep = other.fineStep;
        steepThreshold = other.steepThreshold;
        refineWater = other.refineWater;
        coreHalfWidth = other.coreHalfWidth;
        fineSampleGridStep = other.fineSampleGridStep;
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
            readInt(json, "ridgeWeight", v -> config.ridgeWeight = v);
            readInt(json, "ridgeProminenceWeight", v -> config.ridgeProminenceWeight = v);
            readInt(json, "ridgeSlopeWeight", v -> config.ridgeSlopeWeight = v);
            readInt(json, "ridgeTurnWeight", v -> config.ridgeTurnWeight = v);
            readInt(json, "ridgeWetWeight", v -> config.ridgeWetWeight = v);
            readInt(json, "ridgeDepartureWeight", v -> config.ridgeDepartureWeight = v);
            readInt(json, "summitFlatThreshold", v -> config.summitFlatThreshold = v);
            readInt(json, "summitFlatReward", v -> config.summitFlatReward = v);
            readInt(json, "knifeRidgePenalty", v -> config.knifeRidgePenalty = v);
            readInt(json, "ridgeAsymmetryWeight", v -> config.ridgeAsymmetryWeight = v);
            readInt(json, "ridgeAccumulatedSlopeWeight", v -> config.ridgeAccumulatedSlopeWeight = v);
            readInt(json, "obstacleMarginBlocks", v -> config.obstacleMarginBlocks = v);
            readInt(json, "fineSampleDriverIntervalMs", v -> config.fineSampleDriverIntervalMs = v);
            readInt(json, "laneBatchOperations", v -> config.laneBatchOperations = v);
            readInt(json, "chunkCacheLimit", v -> config.chunkCacheLimit = v);
            readInt(json, "fineStep", v -> config.fineStep = v);
            readInt(json, "fineSampleGridStep", v -> config.fineSampleGridStep = v);
            readInt(json, "steepThreshold", v -> config.steepThreshold = v);
            readBoolean(json, "refineWater", v -> config.refineWater = v);
            readInt(json, "coreHalfWidth", v -> config.coreHalfWidth = v);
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

    private static void readBoolean(JsonObject json, String key, java.util.function.Consumer<Boolean> setter) {
        if (json.has(key)) {
            try { setter.accept(json.get(key).getAsBoolean()); }
            catch (RuntimeException malformed) { /* 字段无效时沿用默认值 */ }
        }
    }

    /** 保存配置，写入失败保留日志。 */
    public static void write(GreatWallConfig config) {
        Objects.requireNonNull(config);
        var json = new JsonObject();
        json.addProperty("wallLengthBlocks", config.wallLengthBlocks);
        json.addProperty("unlimitedPrewarmBlocks", config.unlimitedPrewarmBlocks);
        json.addProperty("oceanBreakLengthBlocks", config.oceanBreakLengthBlocks);
        // 派生段数只供查看，加载时按实际长度重算。
        json.addProperty("prewarmSegmentsDerived", config.prewarmSegmentsTarget());
        json.addProperty("ridgeWeight", config.ridgeWeight);
        json.addProperty("ridgeProminenceWeight", config.ridgeProminenceWeight);
        json.addProperty("ridgeSlopeWeight", config.ridgeSlopeWeight);
        json.addProperty("ridgeTurnWeight", config.ridgeTurnWeight);
        json.addProperty("ridgeWetWeight", config.ridgeWetWeight);
        json.addProperty("ridgeDepartureWeight", config.ridgeDepartureWeight);
        json.addProperty("summitFlatThreshold", config.summitFlatThreshold);
        json.addProperty("summitFlatReward", config.summitFlatReward);
        json.addProperty("knifeRidgePenalty", config.knifeRidgePenalty);
        json.addProperty("ridgeAsymmetryWeight", config.ridgeAsymmetryWeight);
        json.addProperty("ridgeAccumulatedSlopeWeight", config.ridgeAccumulatedSlopeWeight);
        json.addProperty("obstacleMarginBlocks", config.obstacleMarginBlocks);
        json.addProperty("fineSampleDriverIntervalMs", config.fineSampleDriverIntervalMs);
        json.addProperty("laneBatchOperations", config.laneBatchOperations);
        json.addProperty("chunkCacheLimit", config.chunkCacheLimit);
        json.addProperty("fineStep", config.fineStep);
        json.addProperty("fineSampleGridStep", config.fineSampleGridStep);
        json.addProperty("steepThreshold", config.steepThreshold);
        json.addProperty("refineWater", config.refineWater);
        json.addProperty("coreHalfWidth", config.coreHalfWidth);
        Path path = file();
        try {
            Files.createDirectories(path.getParent());
            // 先写同目录临时文件，再替换配置，避免中断留下半份内容。
            Path temporary = Files.createTempFile(path.getParent(), FILE_NAME, ".tmp");
            Files.writeString(temporary, GSON.toJson(json), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall:config] could not persist {}", path, failure);
        }
    }

    /** 保存后对照启动时的陆地选线摘要，运行中的规划继续用原快照。 */
    public static void save() {
        write(get());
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
