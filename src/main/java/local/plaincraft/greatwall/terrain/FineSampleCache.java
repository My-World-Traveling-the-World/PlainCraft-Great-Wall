package local.plaincraft.greatwall.terrain;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Objects;
import java.util.OptionalInt;

import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;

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
    private static final int FORMAT = 1;
    private static final int MAX_ENTRIES = 8_000_000;
    private static final int MAX_BIOMES = 65_536;
    private static final int NO_Y = Integer.MIN_VALUE;
    private static final int UPPER_CENSORED = 1;
    private static final Quality[] QUALITIES = Quality.values();

    /** 无文件缓存，每次查询均未命中，写入时直接返回。 */
    private static final FineSampleCache NONE = new FineSampleCache(null, null, new long[0], new int[0],
            new int[0], new int[0], new byte[0], new byte[0], new String[0]);

    private final Path file;
    private final String identity;
    private final long[] keys;
    private final int[] groundTopY;
    private final int[] waterTopY;
    private final int[] bedTopY;
    private final int[] biomeIndex;
    private final byte[] quality;
    private final byte[] flags;
    private final String[] biomes;
    private final java.util.concurrent.atomic.LongAdder hits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder misses = new java.util.concurrent.atomic.LongAdder();

    private FineSampleCache(Path file, String identity, long[] keys, int[] groundTopY, int[] waterTopY,
                            int[] bedTopY, byte[] quality, byte[] flags, int[] biomeIndex, String[] biomes) {
        this.file = file;
        this.identity = identity;
        this.keys = keys;
        this.groundTopY = groundTopY;
        this.waterTopY = waterTopY;
        this.bedTopY = bedTopY;
        this.quality = quality;
        this.flags = flags;
        this.biomeIndex = biomeIndex;
        this.biomes = biomes;
    }

    private FineSampleCache(Path file, String identity, long[] keys, int[] groundTopY, int[] waterTopY,
                            int[] bedTopY, byte[] quality, byte[] flags, String[] biomes) {
        this(file, identity, keys, groundTopY, waterTopY, bedTopY, quality, flags, new int[0], biomes);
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
        var empty = new FineSampleCache(file, identity, new long[0], new int[0], new int[0], new int[0],
                new byte[0], new byte[0], new int[0], new String[0]);
        if (!Files.isRegularFile(file)) return empty;
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file), 1 << 16))) {
            if (in.readInt() != MAGIC) {
                GreatWallMod.LOGGER.warn("[GreatWall:S1C] fine sample cache {} has an unknown format; ignoring", file);
                return empty;
            }
            int format = in.readInt();
            if (format != FORMAT) {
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
            for (int i = 0; i < biomeCount; i++) biomes[i] = in.readUTF();
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) throw new EOFException("entry count " + count);
            var keys = new long[count];
            var ground = new int[count];
            var water = new int[count];
            var bed = new int[count];
            var quality = new byte[count];
            var flags = new byte[count];
            var biomeIndex = new int[count];
            for (int i = 0; i < count; i++) {
                keys[i] = in.readLong();
                ground[i] = in.readInt();
                water[i] = in.readInt();
                bed[i] = in.readInt();
                quality[i] = in.readByte();
                if (quality[i] < 0 || quality[i] >= QUALITIES.length) throw new IOException("invalid sample quality");
                flags[i] = in.readByte();
                biomeIndex[i] = in.readInt();
                if (biomeIndex[i] < 0 || biomeIndex[i] >= biomeCount) throw new EOFException("biome index");
            }
            for (int i = 1; i < count; i++) {
                if (keys[i - 1] >= keys[i]) throw new EOFException("keys are not strictly increasing");
            }
            GreatWallMod.LOGGER.info("[GreatWall:S1C] FINE_SAMPLE_CACHE loaded columns={} file={}", count, file);
            return new FineSampleCache(file, identity, keys, ground, water, bed, quality, flags, biomeIndex, biomes);
        } catch (IOException | RuntimeException e) {
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] fine sample cache {} could not be read ({}); probing every column",
                    file, e.toString());
            return empty;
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
        if (index < 0) {
            misses.increment();
            return null;
        }
        hits.increment();
        return sample(index);
    }

    private ColumnSample sample(int index) {
        OptionalInt water = waterTopY[index] == NO_Y ? OptionalInt.empty() : OptionalInt.of(waterTopY[index]);
        OptionalInt bed = bedTopY[index] == NO_Y ? OptionalInt.empty() : OptionalInt.of(bedTopY[index]);
        return new ColumnSample(groundTopY[index], water, bed, biomes[biomeIndex[index]],
                QUALITIES[quality[index]], (flags[index] & UPPER_CENSORED) != 0);
    }

    /**
     * 合并本轮有效列和已加载的旧列，排除截断结果，同列优先本轮结果。
     * 完整写入同目录临时文件后替换正式缓存。
     */
    public void store(Collection<Entry> entries) {
        tryStore(entries);
    }

    /** 区分写失败与无需写入，调用方据此决定是否保留样本供停服重试。 */
    public boolean tryStore(Collection<Entry> entries) {
        if (file == null || identity == null || entries.isEmpty()) return true;
        var kept = new ArrayList<Entry>(entries.size() + keys.length);
        for (var entry : entries) {
            var sample = entry.sample();
            if (sample.quality() == Quality.CENSORED || sample.upperCensored()) continue;
            kept.add(entry);
        }
        if (kept.isEmpty()) return true;
        int fresh = kept.size();
        for (int i = 0; i < keys.length; i++) {
            long key = keys[i];
            kept.add(new Entry((int) (key >> 32), (int) key, sample(i)));
        }
        kept.sort(Comparator.comparingLong(entry -> pack(entry.x(), entry.z())));
        int carried = keys.length;
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            var biomeTable = new HashMap<String, Integer>();
            var biomeNames = new ArrayList<String>();
            int written = 0;
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp), 1 << 16))) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT);
                out.writeUTF(identity);
                // 先缓冲列记录以收集群系编号，再写群系表；按列键排序并去重。
                var body = new java.io.ByteArrayOutputStream();
                long previous = Long.MIN_VALUE;
                try (var bodyOut = new DataOutputStream(new BufferedOutputStream(body, 1 << 16))) {
                    for (var entry : kept) {
                        long key = pack(entry.x(), entry.z());
                        if (key == previous) continue;
                        previous = key;
                        var sample = entry.sample();
                        Integer biome = biomeTable.get(sample.biomeKey());
                        if (biome == null) {
                            biome = biomeNames.size();
                            biomeTable.put(sample.biomeKey(), biome);
                            biomeNames.add(sample.biomeKey());
                        }
                        bodyOut.writeLong(key);
                        bodyOut.writeInt(sample.groundTopY());
                        bodyOut.writeInt(sample.waterTopY().orElse(NO_Y));
                        bodyOut.writeInt(sample.bedTopY().orElse(NO_Y));
                        bodyOut.writeByte(sample.quality().ordinal());
                        bodyOut.writeByte(sample.upperCensored() ? UPPER_CENSORED : 0);
                        bodyOut.writeInt(biome);
                        written++;
                    }
                }
                out.writeInt(biomeNames.size());
                for (String name : biomeNames) out.writeUTF(name);
                out.writeInt(written);
                body.writeTo(out);
            }
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            GreatWallMod.LOGGER.info("[GreatWall:S1C] FINE_SAMPLE_CACHE stored columns={} fresh={} carried={} file={}",
                    written, fresh, carried, file);
            return true;
        } catch (IOException e) {
            GreatWallMod.LOGGER.warn("[GreatWall:S1C] fine sample cache {} could not be written ({})", file, e.toString());
            return false;
        }
    }

    /** 打包方块列键，排序使用该有符号 long 值的自然顺序。 */
    public static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xffffffffL);
    }
}
