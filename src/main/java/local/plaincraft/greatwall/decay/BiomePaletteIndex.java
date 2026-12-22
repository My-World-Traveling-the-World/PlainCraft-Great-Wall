package local.plaincraft.greatwall.decay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import local.plaincraft.greatwall.decay.PaletteTypes.BiomeStation;
import local.plaincraft.greatwall.decay.PaletteTypes.Snapshot;
import local.plaincraft.greatwall.decay.PaletteTypes.Variant;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import local.plaincraft.greatwall.model.WallTypes.Station;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.biome.Biome;

/** 按已加载群系注册表及数据包标签冻结材质分类，未分类群系使用石质。 */
public final class BiomePaletteIndex {
    private static final ResourceLocation SANDSTONE_TAG =
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "palette_sandstone");
    private static final ResourceLocation RED_SANDSTONE_TAG =
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "palette_red_sandstone");
    private static final ResourceLocation DEEPSLATE_TAG =
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "palette_deepslate");

    private final PaletteTypes.Snapshot snapshot;

    public BiomePaletteIndex(PaletteTypes.Snapshot snapshot) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    }

    /** 展开三种自有群系标签，只遍历注册表条目及标签归属。 */
    public static PaletteTypes.Snapshot freeze(RegistryAccess access, PaletteTypes.Catalog catalog) {
        Objects.requireNonNull(access, "access");
        Objects.requireNonNull(catalog, "catalog");
        var biomes = access.registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
        Set<String> sandstone = new TreeSet<>();
        Set<String> deepslate = new TreeSet<>();
        Set<String> red = new TreeSet<>();
        var sandstoneTag = TagKey.create(net.minecraft.core.registries.Registries.BIOME, SANDSTONE_TAG);
        var redTag = TagKey.create(net.minecraft.core.registries.Registries.BIOME, RED_SANDSTONE_TAG);
        var deepslateTag = TagKey.create(net.minecraft.core.registries.Registries.BIOME, DEEPSLATE_TAG);
        for (Holder<Biome> holder : biomes.holders().toList()) {
            String key = holder.unwrapKey().map(k -> k.location().toString()).orElse(null);
            if (key == null) continue;
            if (holder.is(sandstoneTag)) sandstone.add(key);
            if (holder.is(redTag)) red.add(key);
            if (holder.is(deepslateTag)) deepslate.add(key);
        }
        for (String key : red) {
            if (!sandstone.contains(key)) {
                throw new WallFailure(FailureCode.INVALID_RESOURCE,
                        "red sandstone biome is not part of the sandstone set: " + key);
            }
        }
        return new PaletteTypes.Snapshot(Set.copyOf(sandstone), Set.copyOf(deepslate), Set.copyOf(red),
                catalog, catalog.hash());
    }

    /** 重叠时依次选红砂岩、砂岩、深板岩和石质；红砂岩必须同时属于砂岩标签。 */
    public Variant classify(String biomeKey) {
        Objects.requireNonNull(biomeKey, "biomeKey");
        if (snapshot.redSandstoneBiomes().contains(biomeKey)
                && snapshot.sandstoneBiomes().contains(biomeKey)) {
            return Variant.RED_SANDSTONE;
        }
        if (snapshot.sandstoneBiomes().contains(biomeKey)) return Variant.SANDSTONE;
        if (snapshot.deepslateBiomes().contains(biomeKey)) return Variant.DEEPSLATE;
        return Variant.STONE;
    }

    /** 由已采样列提取群系键并生成站点材料带。 */
    public List<BiomeStation> ribbon(List<Station> stations, Map<Long, ColumnSample> alreadySampled) {
        Objects.requireNonNull(alreadySampled, "alreadySampled");
        var biomeKeys = new java.util.HashMap<Long, String>();
        for (var entry : alreadySampled.entrySet()) biomeKeys.put(entry.getKey(), entry.getValue().biomeKey());
        return ribbonByKey(stations, biomeKeys);
    }

    /** 按冻结的弧长—群系键表生成材料带；缺站点证据时抛出缺列异常。 */
    public List<BiomeStation> ribbonByKey(List<Station> stations, Map<Long, String> biomeKeys) {
        Objects.requireNonNull(stations, "stations");
        Objects.requireNonNull(biomeKeys, "biomeKeys");
        if (stations.isEmpty()) throw new WallFailure(FailureCode.INVALID_RESOURCE, "ribbon needs stations");
        List<BiomeStation> ribbon = new ArrayList<>(stations.size());
        long previous = Long.MIN_VALUE;
        for (Station station : stations) {
            if (station.globalSQ8() < 0) {
                throw new WallFailure(FailureCode.INVALID_RESOURCE, "negative ribbon station");
            }
            if (station.globalSQ8() <= previous) {
                throw new WallFailure(FailureCode.INVALID_RESOURCE, "ribbon stations must strictly increase");
            }
            previous = station.globalSQ8();
            String biomeKey = biomeKeys.get(station.globalSQ8());
            if (biomeKey == null) {
                throw new WallFailure(FailureCode.T0_MISSING,
                        "ribbon station has no sampled column: " + station.globalSQ8());
            }
            ribbon.add(new BiomeStation(station.globalSQ8(), biomeKey, classify(biomeKey)));
        }
        return List.copyOf(ribbon);
    }

    public String hash() { return snapshot.hash(); }

    public PaletteTypes.Snapshot snapshot() { return snapshot; }

    /** 检查两条材料带在相同弧长处的材质变体是否一致。 */
    public static boolean seamsAgree(List<BiomeStation> left, List<BiomeStation> right) {
        Map<Long, Variant> seen = new HashMap<>();
        for (BiomeStation station : concat(left, right)) {
            Variant previous = seen.putIfAbsent(station.globalSQ8(), station.variant());
            if (previous != null && previous != station.variant()) return false;
        }
        return true;
    }

    private static List<BiomeStation> concat(List<BiomeStation> a, List<BiomeStation> b) {
        List<BiomeStation> all = new ArrayList<>(a.size() + b.size());
        all.addAll(a);
        all.addAll(b);
        all.sort(Comparator.comparingLong(BiomeStation::globalSQ8));
        return all;
    }

    static Set<ResourceLocation> tagIds() {
        Set<ResourceLocation> ids = new HashSet<>();
        ids.add(SANDSTONE_TAG);
        ids.add(RED_SANDSTONE_TAG);
        ids.add(DEEPSLATE_TAG);
        return ids;
    }
}
