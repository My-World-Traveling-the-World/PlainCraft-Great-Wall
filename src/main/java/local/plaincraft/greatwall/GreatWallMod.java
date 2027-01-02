package local.plaincraft.greatwall;

import java.util.function.LongSupplier;
import local.plaincraft.greatwall.diagnostics.RuntimeVersions;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.generation.WallWorldgenPlanCache;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GreatWallMod implements ModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger(BuildContract.MOD_ID);

    @Override
    public void onInitialize() {
        FabricLoader.getInstance().getObjectShare().put(BuildContract.MOD_ID + ":heap_bytes_v1",
                (LongSupplier) WallWorldgenPlanCache::estimatedPlanBytes);
        TerrainMarkers.register();
        local.plaincraft.greatwall.gameplay.ModTreasure.register();
        local.plaincraft.greatwall.generation.WallPreviewProvider.register();
        local.plaincraft.greatwall.generation.OwnershipMutations.register();
        // 注册可选的长城群系数据包，是否启用由新世界的数据包设置决定。
        local.plaincraft.greatwall.compat.biome.OptionalTreePacks.register();
        local.plaincraft.greatwall.generation.WholeStructureRemoval.register();
        WorldServices.register();
        // 通过标准 API 接收河流预热完成通知。

        local.plaincraft.greatwall.compat.RoadWeaverLifecycleBridge.register();
        // 向道路发布长城预热状态，供后续串行阶段等待。
        local.plaincraft.greatwall.compat.GreatWallReadinessProvider.register();
        local.plaincraft.greatwall.diagnostics.DebugPayload.registerType();
        // 世界生成入口只绘制已经编译的区块计划，避免在落块回调中等待规划。
        local.plaincraft.greatwall.generation.WallFeatureRegistry.register();
        // 长城完成保护发布后再放行道路，运行期顺序保持河流、长城、道路。
        // FTB 属于可选玩法接口，仅在前置存在时加载其类型。
        if (FabricLoader.getInstance().isModLoaded("ftbquests")) {
            local.plaincraft.greatwall.compat.ftb.FtbIntegration.initialize();
        }
        LOGGER.info("[GreatWall] 公共入口已注册，主世界长城预热等待河流阶段完成");
        // 常规日志只保留版本数量，完整清单交给 DEBUG，实际依赖摘要由配方阶段输出。
        var versions = RuntimeVersions.capture();
        if (LOGGER.isDebugEnabled()) {
            versions.forEach(version -> LOGGER.debug(
                    "[GreatWall:version] {}={}", version.id(), version.version()));
        }
        LOGGER.info("[GreatWall:version] captured {} mod versions (full list at DEBUG)", versions.size());
    }
}
