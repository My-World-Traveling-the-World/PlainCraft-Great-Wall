package local.plaincraft.greatwall.lifecycle;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.util.Locale;
import java.util.TreeMap;
import local.plaincraft.greatwall.component.BuildingLandmarks;
import local.plaincraft.greatwall.component.ImportedWallTemplate;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.component.PairedWallProfile;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.GenerationConfig;

/** 新世界选用现行配方。已冻结的世界重开时按建档版本校验模板摘要。 */
final class ProductionRecipeVersions {
    private ProductionRecipeVersions() {}

    static GenerationConfig newWorld() {
        return newWorld(GreatWallConfig.get().semantic());
    }

    static GenerationConfig newWorld(GreatWallConfig.Semantic parameters) {
        return config(WallRecipeRules.LAND_FIRST_PLANNING, WallRecipeRules.WORKSTATIONS, parameters.landFirstDigest());
    }

    static GenerationConfig config(int algorithm, int version, String parametersHash) {
        // 地形与成品各保留一整段的工作空间，几何并发由本次运行的调度器决定。
        return new GenerationConfig(algorithm, version, 2048, 4, 150000, 384, 512,
                64L << 20, 256L << 20, 256L << 20, parametersHash);
    }

    /** 主轴查询范围随墙长和无限预热窗口变化。 */
    static String rootAxisParameters(GenerationConfig config, RootAxisWindow window) {
        String key = "root-axis-endpoint-v6:" + config.algorithmVersion() + ":" + config.parametersHash()
                + ":length=" + window.wallLength() + ":forward=" + window.forwardBlocks();
        return DeterministicHash.sha256(key.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String templatesHash(int version) throws IOException {
        if (version != 1 && !WallRecipeRules.usesAuthoredTemplates(version)) {
            throw new IOException("不支持的长城构件配方版本: " + version);
        }
        var fields = new TreeMap<String, JsonElement>();
        fields.put("templateVersion", new JsonPrimitive(version));
        // 楼体、墙身和附属马道分别参与配方，任一内容变化都会使旧的编译缓存失效。
        if (WallRecipeRules.usesAuthoredTemplates(version)) {
            for (var asset : Asset.values()) {
                if (!asset.available(version)) continue;
                String name = asset.name().toLowerCase(Locale.ROOT);
                fields.put(name, new JsonPrimitive(resourceHash("/data/plaincraft_great_wall/wall_templates/v2/" + asset.resourceName(version) + ".nbt")));
            }
            fields.put("paired-wall", new JsonPrimitive(PairedWallProfile.fingerprint()));
            if (WallRecipeRules.hasAuthoredAccess(version)) {
                fields.put("stair2", new JsonPrimitive(resourceHash("/assets/plaincraft-great-wall/templates/stair2.csv")));
            }
            if (WallRecipeRules.hasLandmarks(version)) {
                fields.put("landmarks", new JsonPrimitive(resourceHash("/data/plaincraft_great_wall/wall_templates/sites.json")));
            }
            if (WallRecipeRules.lanternsAndBarrels(version)) {
                fields.put("details-v7", new JsonPrimitive(resourceHash(ImportedWallTemplate.DETAILS_V7)));
            }
            if (WallRecipeRules.postHouse(version)) {
                fields.put("sites-v9", new JsonPrimitive(resourceHash(BuildingLandmarks.SITES_V9)));
            }
            if (WallRecipeRules.interiors(version)) {
                fields.put("details-v8", new JsonPrimitive(resourceHash(ImportedWallTemplate.DETAILS_V8)));
            }
            if (version == WallRecipeRules.WORKSTATIONS) {
                fields.put("details-v11", new JsonPrimitive(resourceHash(ImportedWallTemplate.DETAILS_V11)));
            }
        }
        return WorldRecipeGuard.fingerprint(fields);
    }

    private static String resourceHash(String name) throws IOException {
        try (var in = ProductionRecipeVersions.class.getResourceAsStream(name)) {
            if (in == null) throw new IOException("正式构件缺少资源: " + name);
            return DeterministicHash.sha256(in.readAllBytes());
        }
    }
}
