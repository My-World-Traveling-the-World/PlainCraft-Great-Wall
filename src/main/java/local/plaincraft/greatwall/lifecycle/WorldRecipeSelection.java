package local.plaincraft.greatwall.lifecycle;

import java.io.IOException;
import java.util.Optional;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.GenerationConfig;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.WorldManifest;

/** 在建档凭证和已保存配方都通过校验后，才向启动任务发布本次所需的输入。 */
record WorldRecipeSelection(WorldManifest.Creation creation, GenerationConfig config, Optional<WorldRecipe> saved) {
    static WorldRecipeSelection open(WorldManifest manifest, boolean initialized, long seed,
            GenerationConfig config) throws IOException {
        var saved = manifest.read();
        // 旧墙沿用建档时的选线和接墙规则。玩家配置仍取本次输入，由建档凭证核对。
        if (WallRecipeRules.hasLandmarks(config.templateVersion()) && saved.isPresent()) {
            var prior = saved.get().config();
            if (WallRecipeRules.hasAuthoredAccess(prior.templateVersion())
                    && prior.templateVersion() <= config.templateVersion()
                    && prior.algorithmVersion() >= 18 && prior.algorithmVersion() <= config.algorithmVersion()) {
                config = ProductionRecipeVersions.config(prior.algorithmVersion(), prior.templateVersion(),
                        config.parametersHash());
            }
        }
        var token = manifest.authorize(initialized, seed, WorldManifest.configHash(config), config.parametersHash());
        return new WorldRecipeSelection(token, config, saved);
    }
}
