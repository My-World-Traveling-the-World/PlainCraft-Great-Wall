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
        // 已冻结的四版存档继续使用原模板和驻军身份，仍由建档凭证核对种子与玩家配置。
        if (config.templateVersion() == WallRecipeRules.LANDMARKS && saved.isPresent()
                && saved.get().config().templateVersion() == WallRecipeRules.AUTHORED_ACCESS) {
            config = ProductionRecipeVersions.config(config.algorithmVersion(), WallRecipeRules.AUTHORED_ACCESS,
                    config.parametersHash());
        }
        var token = manifest.authorize(initialized, seed, WorldManifest.configHash(config), config.parametersHash());
        return new WorldRecipeSelection(token, config, saved);
    }
}
