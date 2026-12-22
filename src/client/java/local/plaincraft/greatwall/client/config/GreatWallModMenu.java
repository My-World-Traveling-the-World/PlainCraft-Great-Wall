package local.plaincraft.greatwall.client.config;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;

/**
 * Mod Menu 配置入口，由加载器通过 {@code modmenu} 入口按需加载。
 * 工厂显式构造配置界面，使返回类型满足 {@code ConfigScreenFactory} 契约。
 */
@Environment(EnvType.CLIENT)
public final class GreatWallModMenu implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return GreatWallConfigScreen::create;
    }
}
