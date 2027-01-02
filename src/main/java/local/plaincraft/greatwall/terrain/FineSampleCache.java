package local.plaincraft.greatwall.terrain;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.TreeMap;

import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import local.plaincraft.greatwall.model.WallTypes.SupportLayer;

/**
 * 按方块列坐标缓存已精采的地形结果，文件绑定配方、地形及维度身份。
 * 仅保存实际探测且未截断的列，未探测槽位的保守推导结果由本轮规则重新计算。
 * 载入旧列后继续合并新列，同列采用本轮有效采样。
 */
public final class FineSampleCache {

    /** 方块列坐标及其解析后的采样结果。 */
    public record Entry(int x, int z, ColumnSample sample) {
        public Entry {
            Objects.requireNonNull(sample, "sample");
        }
    }

    private static final int MAGIC = 0x50475743; // 文件魔数对应 ASCII 标识 PGWC。
    private static final int FORMAT = 5;
    private static final int LIMITED_DEPTH_FORMAT = 4;
    private static final int EXTENDED_LENGTH = 255;
    private static final int SHALLOW_FORMAT = 3;
    private static final int MAX_ENTRIES = 8_000_000;
    private static final int MAX_BIOMES = 65_536;
    private static final int NO_Y = Integer.MIN_VALUE;
    private static final Quality[] QUALITIES = Quality.values();
    private static final Object[] FILE_LOCKS = new Object[64];
    static { Arrays.setAll(FILE_LOCKS, ignored -> new Object()); }

    /** 无文件缓存，每次查询均未命中，写入时直接返回。 */
    private static final FineSampleCache NONE = new FineSampleCache(null, null, new long[0], new int[0],
            new int[0], new int[0], new byte[0], new String[0]);

    private final Path file;
    private final String identity;
    private final long[] keys;
    private final int[] groundTopY;
    private final int[] waterTopY;
    private final int[] bedTopY;
    private final int[] biomeIndex;
    private final byte[] quality;
    private final BitSet resample;
    private final String[] biomes;
    /** 三层原始状态用字典索引保存，避免逐列重复持有相同方块属性。 */
    private final int[] supportIndex;
    private final byte[] supportMask;
    private final SupportLayer[] supportLayers;
    private final java.util.Map<Integer, int[]> extraSupport;
    private final java.util.concurrent.atomic.LongAdder hits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder misses = new java.util.concurrent.atomic.LongAdder();

    private FineSampleCache(Path file, String identity, long[] keys, int[] groundTopY, int[] waterTopY,
                            int[] bedTopY, byte[] quality, BitSet resample, int[] biomeIndex, String[] biomes,
                            int[] supportIndex, byte[] supportMask, SupportLayer[] supportLayers,
                            java.util.Map<Integer, int[]> extraSupport) {
        this.file = file;
        this.identity = identity;
        this.keys = keys;
        this.groundTopY = groundTopY;
        this.waterTopY = waterTopY;
        this.bedTopY = bedTopY;
        this.quality = quality;
        this.resample = resample;
        this.biomeIndex = biomeIndex;
        this.biomes = biomes;
        this.supportIndex = supportIndex;
        this.supportMask = supportMask;
        this.supportLayers = supportLayers;
        this.extraSupport = extraSupport;
    }

    private FineSampleCache(Path file, String identity, long[] keys, int[] groundTopY, int[] waterTopY,
                            int[] bedTopY, byte[] quality, String[] biomes) {
        this(file, identity, keys, groundTopY, waterTopY, bedTopY, quality, new BitSet(), new int[0], biomes,
                new int[0], new byte[0], new SupportLayer[0], java.util.Map.of());
    }

    /** 禁用读写的缓存，用于必须重新精采的场景。 */
    public static FineSampleCache none() {
        return NONE;
    }

    /**
     * 读取指定身份的缓存；文件缺失、不可读、截断或身份不符时返回绑定该文件的空缓存，
     * 调用方随后重新采样。
     */
    public static FineSampleCache load(Path file, String identity) {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(identity, "identity");
        synchronized (fileLock(file)) { return loadLocked(file, identity); }
    }

    private static Object fileLock(Path file) {
        return FILE_LOCKS[Math.floorMod(file.toAbsolutePath().normalize().hashCode(), FILE_LOCKS.length)];
    }

    private static FineSampleCache loadLocked(Path file, String identity) {
        var empty = new FineSampleCache(file, identity, new long[0], new int[0], new int[0], new int[0],
                new byte[0], new String[0]);
        if (!Files.isRegularFile(file)) return empty;
        var checksum = new java.util.zip.CRC32C();
        try (var source = new DataInputStream(Files.newInputStream(file))) {
            // 同一长度快照同时约束正文与列数，包装流的底层资源统一由 source 关闭。
            long fileSize = Files.size(file);
            var in = new DataInputStream(new BufferedInputStream(new java.util.zip.CheckedInputStream(
                    new BodyInputStream(source, fileSize - Long.BYTES), checksum), 1 << 16));
            if (in.readInt() != MAGIC) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] fine sample cache {} has an unknown format; ignoring", file);
                return empty;
            }
            int format = in.readInt();
            if (format < SHALLOW_FORMAT || format > FORMAT) {
                GreatWallMod.LOGGER.info("[GreatWall:S1C] fine sample cache {} is format {} (expected {}); ignoring",
                        file, format, FORMAT);
                return empty;
            }
            String stored = in.readUTF();
            if (!stored.equals(identity)) {
                GreatWallMod.LOGGER.info("[GreatWall:S1C] fine sample cache {} belongs to another world recipe; ignoring",
                        file);
                return empty;
            }
            int biomeCount = in.readInt();
            if (biomeCount < 0 || biomeCount > MAX_BIOMES) throw new EOFException("biome table " + biomeCount);
            var biomes = new String[biomeCount];
            for (int i = 0; i < biomeCount; i++) {
                biomes[i] = in.readUTF();
                local.plaincraft.greatwall.model.WallTypes.requireResourceKey(biomes[i]);
            }
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES || 39L * count > fileSize)
                throw new EOFException("entry count " + count);
            var keys = new long[count];
            var ground = new int[count];
            var water = new int[count];
            var bed = new int[count];
            var quality = new byte[count];
            var resample = new BitSet();
            var extraSupport = new HashMap<Integer, int[]>();
            var biomeIndex = new int[count];
            var supportIndex = new int[Math.multiplyExact(count, 3)];
            var supportMask = new byte[count];
            for (int i = 0; i < count; i++) {
                keys[i] = in.readLong();
                ground[i] = in.readInt();
                water[i] = in.readInt();
                bed[i] = in.readInt();
                quality[i] = in.readByte();
                if (quality[i] != Quality.REFERENCE.ordinal()) throw new IOException("non-reference sample quality");
                // 短列沿用单字节，只有超长剖面额外记录真实长度。
                int extra = in.readUnsignedByte();
                if (format == FORMAT && extra == EXTENDED_LENGTH) extra = in.readInt();
                if (extra < 0 || extra > fileSize / Integer.BYTES
                        || format == LIMITED_DEPTH_FORMAT && extra > 61 || format == SHALLOW_FORMAT && extra != 0)
                    throw new IOException("invalid foundation extension");
                biomeIndex[i] = in.readInt();
                if (biomeIndex[i] < 0 || biomeIndex[i] >= biomeCount) throw new EOFException("biome index");
                for (int layer = 0; layer < 3; layer++) supportIndex[i * 3 + layer] = in.readInt();
                supportMask[i] = in.readByte();
                if (supportMask[i] < 0 || supportMask[i] > 7) throw new IOException("support flags");
                boolean thinBed = water[i] > ground[i] && supportMask[i] != 7;
                if (format < FORMAT && thinBed && extra == 0) {
                    resample.set(i);
                } else if (extra != 0) {
                    if (!thinBed || supportIndex[i * 3] == -1) throw new IOException("unexpected deep support");
                    var indices = new int[extra];
                    for (int j = 0; j < extra; j++) indices[j] = in.readInt();
                    extraSupport.put(i, indices);
                }
            }
            int stateCount = in.readInt();
            if (stateCount < 0 || stateCount > MAX_BIOMES) throw new IOException("support state table");
            var supportStates = new BlockSpec[stateCount];
            for (int i = 0; i < stateCount; i++) {
                String id = in.readUTF();
                int properties = in.readUnsignedByte();
                var values = new TreeMap<String, String>();
                for (int p = 0; p < properties; p++)
                    if (values.put(in.readUTF(), in.readUTF()) != null) throw new IOException("duplicate support property");
                supportStates[i] = new BlockSpec(id, values);
            }
            // 每个状态至多保留两种承重分类，命中时复用不可变层，不按列反复包装。
            var supportLayers = new SupportLayer[stateCount * 2];
            for (int i = 0; i < count; i++) {
                boolean missing = supportIndex[i * 3] == -1;
                for (int layer = 0; layer < 3; layer++) {
                    int index = supportIndex[i * 3 + layer];
                    if (missing ? index != -1 : index < 0 || index >= stateCount)
                        throw new IOException("support state index");
                    if (!missing) {
                        boolean solid = (supportMask[i] & (1 << layer)) != 0;
                        int decoded = index * 2 + (solid ? 1 : 0);
                        if (supportLayers[decoded] == null)
                            supportLayers[decoded] = new SupportLayer(supportStates[index], solid);
                    }
                }
                if (missing && supportMask[i] != 0) throw new IOException("missing support has flags");
            }
            for (var indices : extraSupport.values()) {
                for (int index : indices) {
                    if (index < 0 || index >= supportLayers.length) throw new IOException("deep support state index");
                    if (supportLayers[index] == null)
                        supportLayers[index] = new SupportLayer(supportStates[index >>> 1], (index & 1) != 0);
                }
            }
            for (int i = 1; i < count; i++) {
                if (keys[i - 1] >= keys[i]) throw new EOFException("keys are not strictly increasing");
            }
            if (in.read() != -1) throw new IOException("sample cache body length mismatch");
            long actual = checksum.getValue();
            if (source.readLong() != actual || source.read() != -1)
                throw new IOException("sample cache CRC/length mismatch");
            GreatWallMod.LOGGER.info("[GreatWall:S1C] FINE_SAMPLE_CACHE loaded columns={} file={}", count, file);
            return new FineSampleCache(file, identity, keys, ground, water, bed, quality, resample, biomeIndex, biomes,
                    supportIndex, supportMask, supportLayers, extraSupport);
        } catch (IOException | RuntimeException e) {
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] fine sample cache {} could not be read ({}); probing every column",
                    file, e.toString());
            return empty;
        }
    }

    /** 限定正文边界，使缓冲预读不把末尾八字节校验值计入 CRC。 */
    private static final class BodyInputStream extends InputStream {
        private final InputStream source;
        private long remaining;

        BodyInputStream(InputStream source, long length) throws EOFException {
            if (length < 0) throw new EOFException("missing sample cache checksum");
            this.source = source;
            remaining = length;
        }

        @Override public int read() throws IOException {
            if (remaining == 0) return -1;
            int value = source.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            if (length == 0) return 0;
            if (remaining == 0) return -1;
            int count = source.read(bytes, offset, (int) Math.min(remaining, length));
            if (count > 0) remaining -= count;
            return count;
        }

        @Override public void close() throws IOException {
            source.close();
        }
    }

    /** 缓存是否绑定文件并允许后续写回。 */
    public boolean persistent() {
        return file != null;
    }

    public int size() {
        return keys.length;
    }

    public long hits() {
        return hits.sum();
    }

    public long misses() {
        return misses.sum();
    }

    /** 返回指定方块列的缓存结果，未命中时返回 null。 */
    public ColumnSample get(int x, int z) {
        int index = Arrays.binarySearch(keys, pack(x, z));
        if (index < 0 || resample.get(index)) {
            misses.increment();
            return null;
        }
        hits.increment();
        return sample(index);
    }

    private ColumnSample sample(int index) {
        OptionalInt water = waterTopY[index] == NO_Y ? OptionalInt.empty() : OptionalInt.of(waterTopY[index]);
        OptionalInt bed = bedTopY[index] == NO_Y ? OptionalInt.empty() : OptionalInt.of(bedTopY[index]);
        List<SupportLayer> support = supportIndex[index * 3] == -1 ? List.of()
                : List.of(support(index, 0), support(index, 1), support(index, 2));
        int[] extra = extraSupport.get(index);
        if (extra != null) {
            var all = new ArrayList<SupportLayer>(3 + extra.length);
            all.addAll(support);
            for (int layer : extra) all.add(supportLayers[layer]);
            support = all;
        }
        return new ColumnSample(groundTopY[index], water, bed, biomes[biomeIndex[index]],
                QUALITIES[quality[index]], false, support);
    }

    private SupportLayer support(int index, int layer) {
        int state = supportIndex[index * 3 + layer];
        return state < 0 ? null : supportLayers[state * 2 + ((supportMask[index] >>> layer) & 1)];
    }

    /**
     * 合并本轮有效列和同身份的最新已提交列，排除截断结果，同列优先本轮结果。
     * 完整写入同目录临时文件后替换正式缓存。
     */
    public void store(Collection<Entry> entries) {
        tryStore(entries);
    }

    /** 区分写失败与无需写入，调用方据此决定是否保留样本供停服重试。 */
    public synchronized boolean tryStore(Collection<Entry> entries) {
        if (file == null || identity == null || entries.isEmpty()) return true;
        // Windows 上读取中的句柄可能拒绝原子改名，同文件的载入和替换使用同一把有界锁。
        synchronized (fileLock(file)) { return storeLocked(entries); }
    }

    private boolean storeLocked(Collection<Entry> entries) {
        var kept = new ArrayList<Entry>(entries.size());
        for (var entry : entries) {
            var sample = entry.sample();
            if (sample.quality() != Quality.REFERENCE || sample.upperCensored()) continue;
            kept.add(entry);
        }
        if (kept.isEmpty()) return true;
        int fresh = kept.size();
        // 锁内重读已提交快照，避免旧写者覆盖其他写者的新列；文件失效时仍可保留本实例已验证的列。
        var committed = loadLocked(file, identity);
        if (committed.keys.length == 0) committed = this;
        // 只排序本轮输入，旧列保持原有有序数组，不再逐列还原采样对象。
        kept.sort(Comparator.comparingLong(entry -> pack(entry.x(), entry.z())));
        int carried = committed.keys.length;
        Path temp = null;
        try {
            Path parent = file.toAbsolutePath().getParent();
            Files.createDirectories(parent);
            temp = Files.createTempFile(parent, file.getFileName().toString() + "-", ".tmp");
            var biomeTable = new HashMap<String, Integer>();
            var biomeNames = new ArrayList<String>();
            var supportTable = new HashMap<BlockSpec, Integer>();
            var supportNames = new ArrayList<BlockSpec>();
            // 两遍有序归并分别建立字典与写正文，只保留本轮输入和一个常数大小的游标。
            int count = 0;
            var columns = new MergedColumns(committed, kept);
            while (columns.next()) {
                if (++count > MAX_ENTRIES) throw new IOException("sample cache capacity exceeded");
                String biome = columns.biome();
                if (!biomeTable.containsKey(biome)) {
                    biomeTable.put(biome, biomeNames.size());
                    biomeNames.add(biome);
                }
                int depth = 3 + columns.extraDepth();
                for (int layer = 0; layer < depth; layer++) {
                    var state = columns.support(layer);
                    if (state != null && !supportTable.containsKey(state)) {
                        supportTable.put(state, supportNames.size());
                        supportNames.add(state);
                    }
                }
            }
            if (biomeNames.size() > MAX_BIOMES || supportNames.size() > MAX_BIOMES)
                throw new IOException("sample cache capacity exceeded");
            var checksum = new java.util.zip.CRC32C();
            try (var out = new DataOutputStream(new BufferedOutputStream(
                    new java.util.zip.CheckedOutputStream(Files.newOutputStream(temp), checksum), 1 << 16))) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT);
                out.writeUTF(identity);
                out.writeInt(biomeNames.size());
                for (String name : biomeNames) out.writeUTF(name);
                out.writeInt(count);
                columns = new MergedColumns(committed, kept);
                while (columns.next()) {
                    out.writeLong(columns.key);
                    out.writeInt(columns.ground());
                    out.writeInt(columns.water());
                    out.writeInt(columns.bed());
                    out.writeByte(Quality.REFERENCE.ordinal());
                    int extra = columns.extraDepth();
                    out.writeByte(Math.min(extra, EXTENDED_LENGTH));
                    if (extra >= EXTENDED_LENGTH) out.writeInt(extra);
                    out.writeInt(biomeTable.get(columns.biome()));
                    for (int layer = 0; layer < 3; layer++) {
                        var state = columns.support(layer);
                        out.writeInt(state == null ? -1 : supportTable.get(state));
                    }
                    out.writeByte(columns.supportMask());
                    for (int layer = 3; layer < 3 + extra; layer++) {
                        var value = columns.deepLayer(layer);
                        out.writeInt(supportTable.get(value.state()) * 2 + (value.solidSupport() ? 1 : 0));
                    }
                }
                out.writeInt(supportNames.size());
                for (var state : supportNames) {
                    out.writeUTF(state.id());
                    out.writeByte(state.properties().size());
                    for (var property : new TreeMap<>(state.properties()).entrySet()) {
                        out.writeUTF(property.getKey());
                        out.writeUTF(property.getValue());
                    }
                }
                // 正文先按缓冲块计入 CRC，再写入尾部校验值；尾部自身不参与该值。
                out.flush();
                out.writeLong(checksum.getValue());
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            GreatWallMod.LOGGER.info("[GreatWall:S1C] FINE_SAMPLE_CACHE stored columns={} fresh={} carried={} file={}",
                    count, fresh, carried, file);
            return true;
        } catch (IOException e) {
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] fine sample cache {} could not be written ({})", file, e.toString());
            return false;
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); }
            catch (IOException cleanup) {
                GreatWallMod.LOGGER.warn("[GreatWall:采样] 缓存临时文件清理失败 file={} reason={}", temp, cleanup.toString());
            }
        }
    }

    /** 按已提交数组与本轮有序输入归并，同列先用本轮第一份有效样本。 */
    private static final class MergedColumns {
        private final FineSampleCache committed;
        private final java.util.List<Entry> fresh;
        private int nextCommitted, nextFresh, currentCommitted;
        private long key;
        private ColumnSample sample;

        MergedColumns(FineSampleCache committed, java.util.List<Entry> fresh) {
            this.committed = committed;
            this.fresh = fresh;
        }

        boolean next() {
            nextCommitted = committed.resample.nextClearBit(nextCommitted);
            if (nextCommitted == committed.keys.length && nextFresh == fresh.size()) return false;
            if (nextCommitted < committed.keys.length && (nextFresh == fresh.size()
                    || committed.keys[nextCommitted] < pack(fresh.get(nextFresh).x(), fresh.get(nextFresh).z()))) {
                currentCommitted = nextCommitted++;
                key = committed.keys[currentCommitted];
                sample = null;
            } else {
                var entry = fresh.get(nextFresh++);
                key = pack(entry.x(), entry.z());
                sample = entry.sample();
                while (nextFresh < fresh.size() && pack(fresh.get(nextFresh).x(), fresh.get(nextFresh).z()) == key)
                    nextFresh++;
                if (nextCommitted < committed.keys.length && committed.keys[nextCommitted] == key) nextCommitted++;
            }
            return true;
        }

        int ground() { return sample == null ? committed.groundTopY[currentCommitted] : sample.groundTopY(); }
        int water() { return sample == null ? committed.waterTopY[currentCommitted] : sample.waterTopY().orElse(NO_Y); }
        int bed() { return sample == null ? committed.bedTopY[currentCommitted] : sample.bedTopY().orElse(NO_Y); }
        String biome() {
            return sample == null ? committed.biomes[committed.biomeIndex[currentCommitted]] : sample.biomeKey();
        }
        int extraDepth() {
            if (sample != null) return Math.max(0, sample.foundationSupport().size() - 3);
            var extra = committed.extraSupport.get(currentCommitted);
            return extra == null ? 0 : extra.length;
        }
        SupportLayer deepLayer(int layer) {
            return sample != null ? sample.foundationSupport().get(layer)
                    : committed.supportLayers[committed.extraSupport.get(currentCommitted)[layer - 3]];
        }
        BlockSpec support(int layer) {
            if (layer >= 3) return deepLayer(layer).state();
            if (sample != null)
                return sample.foundationSupport().isEmpty() ? null : sample.foundationSupport().get(layer).state();
            var support = committed.support(currentCommitted, layer);
            return support == null ? null : support.state();
        }
        int supportMask() {
            if (sample == null) return committed.supportMask[currentCommitted];
            int mask = 0;
            for (int layer = 0; layer < Math.min(3, sample.foundationSupport().size()); layer++)
                if (sample.foundationSupport().get(layer).solidSupport()) mask |= 1 << layer;
            return mask;
        }
    }

    /** 打包方块列键，排序使用该有符号 long 值的自然顺序。 */
    public static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }
}
