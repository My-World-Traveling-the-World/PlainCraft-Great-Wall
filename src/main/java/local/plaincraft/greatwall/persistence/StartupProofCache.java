package local.plaincraft.greatwall.persistence;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.planning.FineHeightIndex;
import local.plaincraft.greatwall.planning.WallFinePlanner.FineColumn;

/** 仅用于结构输入为空、已完成补采的启动窗。远段修订始终走单独的编译流程。 */
public final class StartupProofCache {
    private final SegmentCacheStore index;
    private final ChunkEvidenceStore evidence;
    private final byte[] identity;
    private final Map<ChunkKey, String> expected = new HashMap<>();
    private final AtomicInteger restored = new AtomicInteger();

    public StartupProofCache(Path root, WorldRecipe recipe, List<SegmentPlan> plans, FineHeightIndex terrain,
                             Runnable active) {
        index = new SegmentCacheStore(root.resolve("cache"), recipe);
        evidence = ChunkEvidenceStore.production(root.resolve("evidence"));
        identity = fingerprint(recipe, plans, terrain, active);
        try {
            byte[] bytes = index.readStartupIndex();
            if (bytes.length < 64 || (bytes.length - 64) % 40 != 0) return;
            var input = ByteBuffer.wrap(bytes);
            byte[] storedIdentity = new byte[32];
            input.get(storedIdentity);
            if (!MessageDigest.isEqual(identity, storedIdentity)) {
                GreatWallMod.LOGGER.info("[GreatWall] WALL_STARTUP_INDEX_MISS reason=inputs exact={} columns={}",
                        terrain.exact(), terrain.size());
                return;
            }
            var checksum = sha256();
            checksum.update(bytes, 0, bytes.length - 32);
            if (!MessageDigest.isEqual(checksum.digest(), java.util.Arrays.copyOfRange(bytes, bytes.length - 32, bytes.length))) return;
            byte[] hash = new byte[32];
            while (input.remaining() > 32) {
                var key = new ChunkKey(recipe.dimension(), input.getInt(), input.getInt());
                input.get(hash);
                expected.put(key, HexFormat.of().formatHex(hash));
            }
        } catch (IOException | IllegalArgumentException failure) {
            expected.clear();
            GreatWallMod.LOGGER.warn("[GreatWall] 启动凭证索引不可用，回到常规编译", failure);
        }
    }

    public boolean available() { return !expected.isEmpty(); }
    public int restored() { return restored.get(); }

    public PreparedPlan restore(ChunkKey owner) {
        String hash = expected.get(owner);
        if (hash == null) return null;
        try {
            var proof = evidence.restorePlan(owner, index.recipeHash(), hash);
            if (proof != null) restored.incrementAndGet();
            return proof;
        } catch (IOException | IllegalArgumentException invalid) {
            // 沿用正常编译和持久化校验，损坏凭证不能直接打开道路闸门。
            return null;
        }
    }

    public void published(Map<ChunkKey, String> plans) {
        GreatWallMod.LOGGER.info("[GreatWall] WALL_STARTUP_REUSE restored={} compiled={} published={}",
                restored.get(), plans.size() - restored.get(), plans.size());
        if (plans.equals(expected) || plans.size() > (8 * 1024 * 1024 - 64) / 40) return;
        var out = ByteBuffer.allocate(64 + plans.size() * 40).put(identity);
        for (var entry : plans.entrySet()) {
            out.putInt(entry.getKey().x()).putInt(entry.getKey().z()).put(HexFormat.of().parseHex(entry.getValue()));
        }
        var checksum = sha256();
        checksum.update(out.array(), 0, out.position());
        out.put(checksum.digest());
        try {
            index.writeStartupIndex(out.array());
        } catch (IOException failure) {
            GreatWallMod.LOGGER.warn("[GreatWall] 启动凭证索引保存失败，下次将重新核对", failure);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static byte[] fingerprint(WorldRecipe recipe, List<SegmentPlan> plans, FineHeightIndex terrain,
                                      Runnable active) {
        var digest = sha256();
        try (var out = new DataOutputStream(new BufferedOutputStream(
                new DigestOutputStream(OutputStream.nullOutputStream(), digest)))) {
            out.writeUTF(terrain.exact() ? "startup-proofs-exact-v2" : "startup-proofs-v1");
            out.writeUTF(recipe.instance().toString());
            out.writeUTF(recipe.recipeHash());
            out.writeUTF(recipe.dimension());
            out.writeUTF(recipe.terrainHash());
            out.writeUTF(recipe.paletteHash());
            out.writeUTF(recipe.templatesHash());
            out.writeInt(plans.size());
            for (var plan : plans) out.writeUTF(plan.hash());
            out.writeBoolean(terrain.exact());
            List<FineColumn> columns;
            if (terrain.exact()) {
                // 实物占地按 XZ 查询胜出的采样。并行认领顺序和首个认领者的截面标识与施工无关。
                columns = new ArrayList<>(terrain.columns());
                columns.sort(Comparator.comparingInt(FineColumn::x).thenComparingInt(FineColumn::z));
            } else {
                // 横截面地基依赖输入顺序和重复列。
                columns = terrain.orderedColumns();
            }
            out.writeInt(columns.size());
            var layers = new HashMap<SupportLayer, Integer>();
            int n = 0;
            for (var column : columns) {
                if ((n++ & 4095) == 0) active.run();
                out.writeInt(column.x());
                out.writeInt(column.z());
                if (!terrain.exact()) {
                    out.writeInt(column.lateral());
                    out.writeLong(column.globalSQ8());
                    out.writeInt(column.centreX());
                    out.writeInt(column.centreZ());
                }
                var sample = column.sample();
                out.writeInt(sample.groundTopY());
                out.writeInt(sample.waterTopY().orElse(Integer.MIN_VALUE));
                out.writeInt(sample.bedTopY().orElse(Integer.MIN_VALUE));
                out.writeUTF(sample.biomeKey());
                out.writeInt(sample.quality().ordinal());
                out.writeBoolean(sample.upperCensored());
                out.writeInt(sample.foundationSupport().size());
                for (var layer : sample.foundationSupport()) {
                    var id = layers.get(layer);
                    if (id == null) {
                        layers.put(layer, layers.size());
                        out.writeInt(-1);
                        out.writeUTF(layer.state().id());
                        out.writeBoolean(layer.solidSupport());
                        out.writeInt(layer.state().properties().size());
                        for (var property : new TreeMap<>(layer.state().properties()).entrySet()) {
                            out.writeUTF(property.getKey());
                            out.writeUTF(property.getValue());
                        }
                    } else out.writeInt(id);
                }
            }
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return digest.digest();
    }
}
