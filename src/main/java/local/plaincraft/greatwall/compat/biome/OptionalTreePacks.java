package local.plaincraft.greatwall.compat.biome;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.resource.ResourceManagerHelper;
import net.fabricmc.fabric.api.resource.ResourcePackActivationType;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 注册同时携带长城群系身份、注入器和密度函数的内置数据包。
 * 注册失败只在此记录日志，后续群系运行时按实际解析到的资源身份处理。
 */
public final class OptionalTreePacks {
    private static final Logger LOGGER = LoggerFactory.getLogger("plaincraft_great_wall/biome-packs");
    /** Fabric 内置资源包在模组归档内的子路径。 */
    private static final String PACK_PATH = "great_wall_biome";

    private OptionalTreePacks() {}

    /** 从公共入口注册数据包，使用 NORMAL 激活类型，由创建世界时的数据包选择决定启用。 */
    public static void register() {
        var loader = FabricLoader.getInstance();
        var container = loader.getModContainer("plaincraft_great_wall").orElse(null);
        if (container == null) {
            LOGGER.warn("Own mod container is unavailable; the Great Wall biome pack was not registered.");
            return;
        }
        var id = ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", PACK_PATH);
        boolean registered = ResourceManagerHelper.registerBuiltinResourcePack(
                id, container, ResourcePackActivationType.NORMAL);
        if (registered) {
            LOGGER.info("Great Wall biome data pack registered as NORMAL (opt-in) ({}).", id);
        } else {
            // 注册入口返回未新增时保留既有注册并记录诊断。
            LOGGER.warn("Great Wall biome data pack {} was already registered; keeping the first registration.", id);
        }
    }
}
