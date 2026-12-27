package local.plaincraft.greatwall.generation;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import local.plaincraft.greatwall.GreatWallMod;
import local.plaincraft.greatwall.lifecycle.WorldRecipeGuard;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.resources.RegistryOps;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomBooleanFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.treedecorators.TreeDecorator;

/** 冻结可编码树配置的冠幅，未知配置在生成期使用有界保守半径。 */
public final class TreeBoundsCatalog {
    private static final Set<String> FOLIAGE = Set.of("blob", "spruce", "pine", "acacia", "bush", "fancy",
            "jungle", "mega_pine", "dark_oak", "random_spread", "cherry");
    /** 保守回退半径上限，限制未知树配置的保护范围。 */
    private static final int MAX_FALLBACK_RADIUS = 64;
    private final HolderLookup.Provider registries;
    private final Map<String, Integer> radii;
    // 注册表中的原始配置对象在当前世界内稳定，热路径直接查实例，避免每株重编码和计算摘要。
    private final Map<TreeConfiguration, Integer> byIdentity;
    private final int maximumRadius;

    public TreeBoundsCatalog(HolderLookup.Provider registries, Collection<ConfiguredFeature<?, ?>> configured) {
        this.registries = Objects.requireNonNull(registries);
        var values = new TreeMap<String, Integer>();
        var observed = new java.util.IdentityHashMap<TreeConfiguration, Integer>();
        long[] visited = {0};
        // 按实例身份遍历配置引用图，使用显式队列避免循环引用递归溢出。
        Set<ConfiguredFeature<?, ?>> seen =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        var pending = new java.util.ArrayDeque<ConfiguredFeature<?, ?>>();
        for (var feature : configured) pending.add(feature);
        // 同类跳过首次告警，重复项和异常堆栈保留在调试级别。
        var warnedSkips = new java.util.HashSet<String>();
        while (!pending.isEmpty()) {
            var feature = pending.poll();
            if (!seen.add(feature)) continue;  // 同一实例已遍历。
            if (++visited[0] > 262144) throw unsupported("configured feature traversal exceeds finite registry allowance");
            if (feature.config() instanceof TreeConfiguration tree) {
                JsonObject encoded;
                int radius;
                try {
                    encoded = encode(tree);
                    radius = radius(encoded);
                } catch (Throwable failure) {
                    observed.put(tree, -1);
                    // 第三方树配置无法编码或测量时告警后跳过，生成期使用保守半径。
                    String skipped = feature.feature().toString();
                    if (warnedSkips.add(skipped)) {
                        // 告警保留类型与消息，完整堆栈仅写调试日志。
                        GreatWallMod.LOGGER.warn("Skipping unencodable tree feature during freeze: {} ({})",
                                skipped, failure.getClass().getSimpleName() + ": " + failure.getMessage());
                        GreatWallMod.LOGGER.debug("Skipping unencodable tree feature during freeze: {}",
                                skipped, failure);
                    } else {
                        GreatWallMod.LOGGER.debug("Skipping unencodable tree feature during freeze: {}",
                                skipped, failure);
                    }
                    continue;
                }
                if (radius > 2048) throw unsupported("tree radius exceeds 2048: " + radius);
                values.put(hash(encoded), radius);
                observed.put(tree, radius);
                continue;
            }
            for (var child : nestedFeatures(feature)) {
                if (!seen.contains(child)) pending.add(child);
            }
        }
        radii = Map.copyOf(values);
        byIdentity = java.util.Collections.unmodifiableMap(observed);
        maximumRadius = values.values().stream().mapToInt(Integer::intValue).max().orElse(0);
    }

    public Bounds vanilla(BlockPos origin, TreeConfiguration config, DimensionBounds dimension) {
        // 查询不到精确冠幅时使用有界保守半径，保持区块生成可继续。
        Integer radius = byIdentity.get(config);
        if (radius == null) {
            try {
                radius = radii.get(hash(encode(config)));
            } catch (RuntimeException unencodable) {
                GreatWallMod.LOGGER.debug("Tree configuration not encodable at place time; "
                        + "falling back to the conservative radius", unencodable);
            }
        }
        int effective = radius == null || radius < 0 ? conservativeRadius() : radius;
        return new Bounds(Math.subtractExact(origin.getX(), effective), dimension.minY(),
                Math.subtractExact(origin.getZ(), effective),
                Math.addExact(origin.getX(), effective + 1), dimension.maxYExclusive(),
                Math.addExact(origin.getZ(), effective + 1));
    }

    /** 未知配置的回退半径，取已观测最大值并限制在 1..64 格内。 */
    private int conservativeRadius() {
        return Math.max(1, Math.min(maximumRadius, MAX_FALLBACK_RADIUS));
    }

    public int maximumRadius() { return maximumRadius; }
    public String hash() {
        var json = new JsonObject();
        new TreeMap<>(radii).forEach(json::addProperty);
        return WorldRecipeGuard.fingerprint(Map.of("treeBounds-v1", json));
    }

    public static int decoratorMargin(List<TreeDecorator> decorators) {
        int result = 0;
        for (var decorator : decorators) {
            var encoded = TreeDecorator.CODEC.encodeStart(JsonOps.INSTANCE, decorator).getOrThrow().getAsJsonObject();
            result = Math.max(result, margin(encoded));
        }
        return result;
    }

    public static Bounds actualPositions(Collection<BlockPos> positions, int margin, DimensionBounds dimension) {
        if (positions.isEmpty() || margin < 0 || margin > 2048) throw new IllegalArgumentException("nonempty positions and bounded margin required");
        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (var pos : positions) {
            minX = Math.min(minX, pos.getX()); minZ = Math.min(minZ, pos.getZ());
            maxX = Math.max(maxX, pos.getX()); maxZ = Math.max(maxZ, pos.getZ());
        }
        return new Bounds(Math.subtractExact(minX, margin), dimension.minY(), Math.subtractExact(minZ, margin),
                Math.addExact(maxX, margin + 1), dimension.maxYExclusive(), Math.addExact(maxZ, margin + 1));
    }

    static int radius(JsonObject config) {
        var trunk = config.getAsJsonObject("trunk_placer");
        int height = Math.addExact(integer(trunk, "base_height"),
                Math.addExact(integer(trunk, "height_rand_a"), integer(trunk, "height_rand_b")));
        int trunkRadius = switch (type(trunk, "_trunk_placer")) {
            case "straight" -> 0;
            case "giant" -> 1;
            case "forking", "fancy", "dark_oak", "mega_jungle" -> Math.addExact(height, 4);
            case "bending" -> Math.addExact(height, maximum(trunk.get("bend_length")));
            case "upwards_branching" -> Math.addExact(height,
                    Math.addExact(maximum(trunk.get("extra_branch_steps")), maximum(trunk.get("extra_branch_length"))));
            case "cherry" -> Math.addExact(maximum(trunk.get("branch_horizontal_length")), 2);
            default -> throw unsupported("unknown trunk placer " + trunk);
        };
        var foliage = config.getAsJsonObject("foliage_placer");
        if (!FOLIAGE.contains(type(foliage, "_foliage_placer"))) throw unsupported("unknown foliage placer " + foliage);
        int foliageRadius = Math.addExact(maximum(foliage.get("radius")), 4);
        int rootRadius = 0;
        if (config.has("root_placer")) {
            var root = config.getAsJsonObject("root_placer");
            if (!type(root, "_root_placer").equals("mangrove")) throw unsupported("unknown root placer " + root);
            var placement = root.getAsJsonObject("mangrove_root_placement");
            rootRadius = Math.addExact(Math.addExact(integer(placement, "max_root_width"),
                    integer(placement, "max_root_length")), 1);
        }
        int decorator = 0;
        for (var value : config.getAsJsonArray("decorators")) decorator = Math.max(decorator, margin(value.getAsJsonObject()));
        return Math.addExact(Math.max(Math.addExact(trunkRadius, foliageRadius), rootRadius), decorator);
    }

    private JsonObject encode(TreeConfiguration tree) {
        return TreeConfiguration.CODEC.encodeStart(RegistryOps.create(JsonOps.INSTANCE, registries), tree).getOrThrow().getAsJsonObject();
    }

    /** 读取一层直接子特征，由调用方用实例身份集合控制遍历和循环。 */
    private static List<ConfiguredFeature<?, ?>> nestedFeatures(ConfiguredFeature<?, ?> feature) {
        // 按三种原版随机配置读取直接子项。
        // RandomFeatureConfiguration 读取 features 和 defaultFeature。
        // RandomBooleanFeatureConfiguration 读取 featureTrue 和 featureFalse。
        // SimpleRandomFeatureConfiguration 读取 features。
        var result = new java.util.ArrayList<ConfiguredFeature<?, ?>>();
        var config = feature.config();
        if (config instanceof RandomFeatureConfiguration random) {
            for (var weighted : random.features) {
                if (weighted == null) continue;
                addPlaced(result, weighted.feature);
            }
            addPlaced(result, random.defaultFeature);
        } else if (config instanceof RandomBooleanFeatureConfiguration both) {
            addPlaced(result, both.featureTrue);
            addPlaced(result, both.featureFalse);
        } else if (config instanceof SimpleRandomFeatureConfiguration simple) {
            for (var placed : simple.features) addPlaced(result, placed);
        }
        return result;
    }

    /** 将放置特征持有者解析为配置特征，缺失条目返回空。 */
    private static void addPlaced(List<ConfiguredFeature<?, ?>> into,
            net.minecraft.core.Holder<net.minecraft.world.level.levelgen.placement.PlacedFeature> holder) {
        if (holder == null) return;
        var placed = holder.value();
        if (placed == null || placed.feature() == null) return;
        var nested = placed.feature().value();
        if (nested != null) into.add(nested);
    }
    private static String hash(JsonObject tree) { return WorldRecipeGuard.fingerprint(Map.of("tree", tree)); }
    private static int integer(JsonObject value, String name) {
        int result = value.get(name).getAsBigDecimal().intValueExact();
        if (result < 0 || result > 2048) throw unsupported("invalid tree integer " + name + "=" + result);
        return result;
    }
    private static int maximum(JsonElement value) {
        var provider = IntProvider.CODEC.parse(JsonOps.INSTANCE, Objects.requireNonNull(value, "missing tree provider")).getOrThrow();
        if (provider.getMinValue() < 0 || provider.getMaxValue() > 2048) throw unsupported("invalid tree provider range");
        return provider.getMaxValue();
    }
    private static String type(JsonObject value, String suffix) {
        String type = value.get("type").getAsString();
        if (!type.startsWith("minecraft:") || !type.endsWith(suffix)) throw unsupported("unknown tree type " + type);
        return type.substring("minecraft:".length(), type.length() - suffix.length());
    }
    private static int margin(JsonObject decorator) {
        String type = decorator.get("type").getAsString();
        return switch (type) {
            case "minecraft:trunk_vine", "minecraft:leave_vine", "minecraft:cocoa", "minecraft:beehive",
                    "minecraft:attached_to_leaves" -> 1;
            case "minecraft:alter_ground" -> 5;
            default -> throw unsupported("unknown tree decorator " + type);
        };
    }
    private static WallFailure unsupported(String message) { return new WallFailure(FailureCode.UNSUPPORTED_ADAPTER, message); }
}
