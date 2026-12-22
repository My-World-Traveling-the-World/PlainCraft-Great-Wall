package local.plaincraft.greatwall.client;

import java.util.concurrent.atomic.AtomicBoolean;
import local.plaincraft.greatwall.GreatWallMod;
import net.fabricmc.api.ClientModInitializer;

public final class GreatWallClient implements ClientModInitializer {
    /** 配置按钮失败只记录一次，避免每次打开界面重复刷屏。 */
    private static final AtomicBoolean CONFIG_BUTTON_FAILURE_LOGGED = new AtomicBoolean();

    @Override
    public void onInitializeClient() {
        GreatWallMod.LOGGER.info("[GreatWall] 客户端入口已注册，诊断线框叠加保持关闭");
    }

    /**
     * 记录创建世界界面配置按钮的添加失败。
     * 此回调发生在原版界面构建过程中，记录后继续使用已保存的长城配置。
     */
    public static void reportConfigButtonFailure(Throwable failure) {
        if (!CONFIG_BUTTON_FAILURE_LOGGED.compareAndSet(false, true)) return;
        GreatWallMod.LOGGER.warn("[GreatWall:config] could not add the world-creation config button; "
                + "the wall still generates with its saved settings", failure);
    }
}
