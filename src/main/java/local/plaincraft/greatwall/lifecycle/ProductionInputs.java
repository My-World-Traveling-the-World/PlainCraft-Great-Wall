package local.plaincraft.greatwall.lifecycle;

import com.google.gson.JsonPrimitive;
import java.io.IOException;
import local.plaincraft.greatwall.generation.TreeBoundsCatalog;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import local.plaincraft.greatwall.terrain.CpuTerrainOracle;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;

/** 世界载入后在服务端线程冻结数据包、地形和河网。 */
public record ProductionInputs(WorldBootstrap.Frozen bootstrap, BlockCatalog blocks, TreeBoundsCatalog trees) implements AutoCloseable {
    @Override public void close() {
        // 重载对比也会临时创建结构筛选器和共享采样工厂。
        if (bootstrap.structures() != null) bootstrap.structures().close();
        if (bootstrap.factory() instanceof CpuTerrainOracle.SharedOracleFactory factory) factory.close();
    }

    public static ProductionInputs freeze(ServerLevel level) throws IOException {
        return freeze(level, 1);
    }

    public static ProductionInputs freeze(ServerLevel level, int templateVersion) throws IOException {
        return freeze(level, templateVersion, null);
    }

    static ProductionInputs freeze(ServerLevel level, int templateVersion, String expectedTerrain) throws IOException {
        return freeze(level, templateVersion, expectedTerrain, true);
    }

    static ProductionInputs freeze(ServerLevel level, int templateVersion, String expectedTerrain,
                                   boolean deepFoundation) throws IOException {
        var blocks = new BlockCatalog(level.registryAccess());
        var trees = new TreeBoundsCatalog(level.registryAccess(),
                level.registryAccess().registryOrThrow(Registries.CONFIGURED_FEATURE).stream().toList());
        var inputs = GenerationResourceFingerprint.productionInputs(level, level.getServer().getResourceManager());
        inputs.put("block-classification-sha256", new JsonPrimitive(blocks.hash()));
        inputs.put("tree-bounds-sha256", new JsonPrimitive(trees.hash()));
        // 在服务端属主线程取得本世界的河流会话；真正查询仅发生在选轴线程的有限宏观格上。
        var riverWater = MacroRiverWater.freeze(level, net.fabricmc.loader.api.FabricLoader.getInstance()
                .isModLoaded("streamsreflowing"));
        // 预热半径只约束主轴查询域。永久配方识别实际水文规则，重载时也要核对。
        inputs.put("river-water-rules", new JsonPrimitive(riverWater.identity()));
        String terrainHash = GenerationResourceFingerprint.terrainHash(inputs, expectedTerrain);
        var frozen = CpuTerrainOracle.freeze(level, terrainHash, blocks);
        var catalog = local.plaincraft.greatwall.decay.PaletteResolver.load(level.getServer().getResourceManager());
        new local.plaincraft.greatwall.decay.PaletteResolver(0, catalog);
        var biomeSnapshot = local.plaincraft.greatwall.decay.BiomePaletteIndex.freeze(level.registryAccess(), catalog);
        String paletteHash = local.plaincraft.greatwall.geometry.DeterministicHash.sha256(
                (catalog.hash() + ":" + biomeSnapshot.hash()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String templatesHash = ProductionRecipeVersions.templatesHash(templateVersion);
        var factory = deepFoundation ? frozen.sharedFactory() : frozen.shallowFactory();
        var root = new WorldBootstrap.Frozen(frozen.bounds(), terrainHash, paletteHash, templatesHash, factory,
                (oracle, cursor) -> {
                    if (!(oracle instanceof CpuTerrainOracle cpu)) throw new IllegalStateException("production foundation requires its private CPU oracle");
                    return cpu.hasContinuousFoundation(cursor);
                },RootStructureScreen.replacingOrdinaryBuildings(),
                local.plaincraft.greatwall.compat.erdtree.SanctuaryAvoidance.of(level), riverWater);
        return new ProductionInputs(root, blocks, trees);
    }
}
