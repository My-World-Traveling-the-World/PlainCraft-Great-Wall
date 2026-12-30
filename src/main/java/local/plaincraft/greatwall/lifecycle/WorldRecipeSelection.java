package local.plaincraft.greatwall.lifecycle;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.GenerationConfig;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.WorldManifest;

/** 在建档凭证和已保存配方都通过校验后，才向启动任务发布本次所需的输入。 */
record WorldRecipeSelection(WorldManifest.Creation creation, GenerationConfig config, Optional<WorldRecipe> saved) {
    private record Version(int algorithm, int template) {}

    // creation.json 只记录配置摘要。按已支持的旧档组合逐个核对，避免推断任意算法与模板配对。
    private static final List<Version> PREVIOUS_RECIPES = List.of(
            new Version(21, 11), new Version(20, 11), new Version(20, 10), new Version(20, 9),
            new Version(20, 8), new Version(20, 7), new Version(20, 6), new Version(19, 5),
            new Version(19, 4), new Version(18, 5), new Version(18, 4));

    static WorldRecipeSelection open(WorldManifest manifest, boolean initialized, long seed,
            GenerationConfig config) throws IOException {
        var snapshot = manifest.snapshot();
        var saved = snapshot.saved();
        // 旧墙沿用建档时的选线和接墙规则。玩家配置仍取本次输入，由建档凭证核对。
        if (WallRecipeRules.hasLandmarks(config.templateVersion()) && saved.isPresent()) {
            var prior = saved.get().config();
            if (WallRecipeRules.hasAuthoredAccess(prior.templateVersion())
                    && prior.templateVersion() <= config.templateVersion()
                    && prior.algorithmVersion() >= 18 && prior.algorithmVersion() <= config.algorithmVersion()) {
                config = ProductionRecipeVersions.config(prior.algorithmVersion(), prior.templateVersion(),
                        config.parametersHash());
            }
        } else if (saved.isEmpty() && snapshot.creation().isPresent()) {
            config = interruptedConfig(config, snapshot.creation().get());
        }
        var token = manifest.authorize(initialized, seed, WorldManifest.configHash(config), config.parametersHash());
        return new WorldRecipeSelection(token, config, saved);
    }

    private static GenerationConfig interruptedConfig(GenerationConfig current, WorldManifest.Creation token) {
        if (!WallRecipeRules.hasLandmarks(current.templateVersion())
                || WorldManifest.configHash(current).equals(token.configHash())) return current;
        var production = ProductionRecipeVersions.config(current.algorithmVersion(), current.templateVersion(),
                current.parametersHash());
        if (!current.equals(production)) return current;
        for (var version : PREVIOUS_RECIPES) {
            if (version.algorithm() > current.algorithmVersion() || version.template() > current.templateVersion()) continue;
            var prior = ProductionRecipeVersions.config(version.algorithm(), version.template(), current.parametersHash());
            if (WorldManifest.configHash(prior).equals(token.configHash())) return prior;
        }
        return current; // 未知摘要仍交给 authorize 按原有规则拒绝。
    }
}
