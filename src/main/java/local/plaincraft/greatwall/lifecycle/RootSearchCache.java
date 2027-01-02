package local.plaincraft.greatwall.lifecycle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.Axis;
import local.plaincraft.greatwall.model.WallTypes.Point3i;

/**
 * 缓存根选址选定的 {@link Axis}、搜索编号及输入身份，供同一存档重开时复用。
 *
 * <p>文件位于 {@code <world>/greatwall/root-search.json}。读取时校验版本、记录摘要和完整输入身份，
 * 身份包括种子、维度、出生点及地形、材质、模板、参数摘要；校验失败时交回调用方重新搜索。
 * 地形与分段计划由各自的缓存保存。
 */
public final class RootSearchCache {
    private static final String FILE_NAME = "root-search.json";
    private static final GsonHolder GSON = new GsonHolder();

    private RootSearchCache() {
    }

    /** 复用已选轴线时必须匹配的输入身份。 */
    public record Identity(long seed, String dimension, int spawnX, int spawnY, int spawnZ,
                           String terrainHash, String paletteHash, String templatesHash,
                           String parametersHash) {
        public Identity {
            java.util.Objects.requireNonNull(dimension, "dimension");
        }
    }

    /** 已选轴线的原点、Q30 方向及半径、角度、轴线候选编号。 */
    public record Entry(Identity identity, int axisOriginX, int axisOriginY, int axisOriginZ,
                        int exQ30, int ezQ30, int radiusIndex, int angleIndex, int axisIndex) {
        public Entry {
            java.util.Objects.requireNonNull(identity, "identity");
        }
    }

    /** 从调用方提供的存档目录定位缓存，离线测试也可直接使用。 */
    public static Path file(Path worldDirectory) {
        return worldDirectory.resolve("greatwall").resolve(FILE_NAME);
    }

    /**
     * 读取与 {@code expected} 身份相符的记录，两个参数均须非空。
     * 文件缺失、读取或解析失败、身份不符时返回空结果，供调用方重新搜索。
     */
    public static Optional<Entry> read(Path worldDirectory, Identity expected) {
        java.util.Objects.requireNonNull(worldDirectory, "worldDirectory");
        java.util.Objects.requireNonNull(expected, "expected");
        return readChecked(worldDirectory).filter(entry -> entry.identity().equals(expected));
    }

    /** 仅用于建档中断后选择待核对的发行版。复用主轴前仍由 read 核对完整身份。 */
    static Optional<String> terrainHint(Path worldDirectory, long seed, String dimension) {
        return readChecked(worldDirectory).map(Entry::identity)
                .filter(identity -> identity.seed() == seed && identity.dimension().equals(dimension))
                .map(Identity::terrainHash);
    }

    private static Optional<Entry> readChecked(Path worldDirectory) {
        Path path = file(worldDirectory);
        if (!Files.isRegularFile(path)) return Optional.empty();
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            var json = GSON.parse(text);
            if (json == null) return Optional.empty();
            return Optional.ofNullable(fromJson(json));
        } catch (IOException | RuntimeException unreadable) {
            return Optional.empty();
        }
    }

    /** 保存选定轴线供下次启动复用，两个参数均须非空；文件写入或序列化失败时放弃本次缓存。 */
    public static void write(Path worldDirectory, Entry entry) {
        java.util.Objects.requireNonNull(worldDirectory, "worldDirectory");
        java.util.Objects.requireNonNull(entry, "entry");
        Path path = file(worldDirectory);
        try {
            Files.createDirectories(path.getParent());
            // 先写临时文件再替换目标，优先使用原子移动。
            Path temporary = Files.createTempFile(path.getParent(), FILE_NAME, ".tmp");
            Files.writeString(temporary, toJson(entry), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException unwritable) {
            // 缓存写入失败交由下次启动重新搜索，当前会话继续使用已选轴线。
        }
    }

    /** 生成已缓存轴线与候选编号的诊断文本。 */
    public static List<String> describe(Path worldDirectory) {
        Path path = file(worldDirectory);
        if (!Files.isRegularFile(path)) return List.of("(no cached root search)");
        try {
            var entry = fromJson(GSON.parse(Files.readString(path, StandardCharsets.UTF_8)));
            if (entry == null) return List.of("(cached root search is unreadable)");
            return List.of("origin=(" + entry.axisOriginX() + "," + entry.axisOriginY() + "," + entry.axisOriginZ()
                    + ") radiusIndex=" + entry.radiusIndex() + " angleIndex=" + entry.angleIndex()
                    + " axisIndex=" + entry.axisIndex());
        } catch (IOException | RuntimeException unreadable) {
            return List.of("(cached root search is unreadable)");
        }
    }

    /** 根据世界状态和冻结输入摘要构造选址身份。 */
    public static Identity identityOf(long seed, String dimension, Point3i spawn,
                                      String terrainHash, String paletteHash, String templatesHash,
                                      String parametersHash) {
        java.util.Objects.requireNonNull(spawn, "spawn");
        // 墙长与采样网格等参数影响选址，参数摘要参与身份比较，防止跨配置复用。
        return new Identity(seed, dimension, spawn.x(), spawn.y(), spawn.z(),
                terrainHash, paletteHash, templatesHash, parametersHash);
    }

    /** 根据已完成的搜索构造缓存记录。 */
    public static Entry of(Identity identity, Axis axis, int radiusIndex, int angleIndex, int axisIndex) {
        java.util.Objects.requireNonNull(axis, "axis");
        return new Entry(identity, axis.origin().x(), axis.origin().y(), axis.origin().z(),
                axis.exQ30(), axis.ezQ30(), radiusIndex, angleIndex, axisIndex);
    }

    /** 从缓存记录还原轴线。 */
    public static Axis axisOf(Entry entry) {
        return new Axis(new Point3i(entry.axisOriginX(), entry.axisOriginY(), entry.axisOriginZ()),
                entry.exQ30(), entry.ezQ30());
    }

    // 显式映射缓存 JSON 字段，字段改名或类型不符时由解析和身份校验决定是否复用。

    private static String toJson(Entry entry) {
        var identity = entry.identity();
        var json = new com.google.gson.JsonObject();
        json.addProperty("version", 2);
        var id = new com.google.gson.JsonObject();
        id.addProperty("seed", identity.seed());
        id.addProperty("dimension", identity.dimension());
        id.addProperty("spawnX", identity.spawnX());
        id.addProperty("spawnY", identity.spawnY());
        id.addProperty("spawnZ", identity.spawnZ());
        id.addProperty("terrainHash", identity.terrainHash());
        id.addProperty("paletteHash", identity.paletteHash());
        id.addProperty("templatesHash", identity.templatesHash());
        id.addProperty("parametersHash", identity.parametersHash());
        json.add("identity", id);
        json.addProperty("axisOriginX", entry.axisOriginX());
        json.addProperty("axisOriginY", entry.axisOriginY());
        json.addProperty("axisOriginZ", entry.axisOriginZ());
        json.addProperty("exQ30", entry.exQ30());
        json.addProperty("ezQ30", entry.ezQ30());
        json.addProperty("radiusIndex", entry.radiusIndex());
        json.addProperty("angleIndex", entry.angleIndex());
        json.addProperty("axisIndex", entry.axisIndex());
        // 摘要覆盖 checksumSource 列出的字段；参数摘要另由读取时的完整身份比较校验。
        json.addProperty("checksum", DeterministicHash.sha256(
                checksumSource(entry).getBytes(StandardCharsets.UTF_8)));
        return GSON.write(json);
    }

    private static Entry fromJson(com.google.gson.JsonObject json) {
        if (json == null || !json.has("version") || json.get("version").getAsInt() != 2) return null;
        if (!json.has("identity") || !json.get("identity").isJsonObject()) return null;
        var id = json.getAsJsonObject("identity");
        var identity = new Identity(
                id.get("seed").getAsLong(),
                id.get("dimension").getAsString(),
                id.get("spawnX").getAsInt(), id.get("spawnY").getAsInt(), id.get("spawnZ").getAsInt(),
                id.get("terrainHash").getAsString(), id.get("paletteHash").getAsString(),
                id.get("templatesHash").getAsString(),
                id.has("parametersHash") ? id.get("parametersHash").getAsString() : "");
        var entry = new Entry(identity,
                json.get("axisOriginX").getAsInt(), json.get("axisOriginY").getAsInt(),
                json.get("axisOriginZ").getAsInt(), json.get("exQ30").getAsInt(), json.get("ezQ30").getAsInt(),
                json.get("radiusIndex").getAsInt(), json.get("angleIndex").getAsInt(),
                json.get("axisIndex").getAsInt());
        if (!json.has("checksum")
                || !json.get("checksum").getAsString().equals(DeterministicHash.sha256(
                        checksumSource(entry).getBytes(StandardCharsets.UTF_8)))) {
            return null;
        }
        return entry;
    }

    private static String checksumSource(Entry entry) {
        var identity = entry.identity();
        return "root-search-v1\n" + identity.seed() + "\n" + identity.dimension() + "\n"
                + identity.spawnX() + "," + identity.spawnY() + "," + identity.spawnZ() + "\n"
                + identity.terrainHash() + "\n" + identity.paletteHash() + "\n" + identity.templatesHash() + "\n"
                + entry.axisOriginX() + "," + entry.axisOriginY() + "," + entry.axisOriginZ() + "\n"
                + entry.exQ30() + "," + entry.ezQ30() + "\n"
                + entry.radiusIndex() + "," + entry.angleIndex() + "," + entry.axisIndex();
    }

    /** 集中复用 Gson 实例，负责缓存 JSON 的解析与格式化。 */
    private static final class GsonHolder {
        private final com.google.gson.Gson gson = new com.google.gson.GsonBuilder().setPrettyPrinting().create();

        com.google.gson.JsonObject parse(String text) {
            return gson.fromJson(text, com.google.gson.JsonObject.class);
        }

        String write(com.google.gson.JsonObject json) {
            return gson.toJson(json);
        }
    }
}
