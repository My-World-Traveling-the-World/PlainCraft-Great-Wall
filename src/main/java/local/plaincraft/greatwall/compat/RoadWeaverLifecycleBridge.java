package local.plaincraft.greatwall.compat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.shiroha233.roadweaver.api.incoming.RiverReadinessApi;
import net.shiroha233.roadweaver.api.incoming.RiverReadinessListener;

/**
 * 订阅公共河流就绪契约，将通知转交长城会话。
 * 晚订阅由 RiverReadinessApi 补发；实际启动仍由 WorldServices 检查河流状态并维持河流、长城、道路的串行顺序。
 * 回调异常在本端记录，避免中断河流的广播调用。
 */
public final class RoadWeaverLifecycleBridge {

    private RoadWeaverLifecycleBridge() {
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("greatwall/api");

    /** 模组初始化时订阅一次河流就绪通知。 */
    public static void register() {
        register(WorldServices::riversPrewarmed);
    }

    /** 注入长城会话通知端口，让离线测试直接经过真实订阅与晚订阅补发。 */
    static RiverReadinessListener register(Runnable riversReady) {
        RiverReadinessListener listener = new RiverReadinessListener() {
            @Override
            public void onRiversReady(String providerId) {
                try {
                    LOGGER.info("river-readiness: rivers ready from provider={}.", providerId);
                    riversReady.run();
                } catch (Throwable failure) {
                    // 回调在河流启动路径中执行，本端异常由日志保留。
                    // 实际启动状态仍由 WorldServices 的启动检查决定。
                    LOGGER.warn("river-readiness: wall callback failed (provider={}); no success implied.",
                            providerId, failure);
                }
            }
        };
        RiverReadinessApi.addListener(listener);
        // 记录订阅数量与当前就绪标志，便于区分已订阅和前置已完成。
        LOGGER.info("river-readiness: subscribed (listeners={}, alreadyReady={}).",
                RiverReadinessApi.listenerCount(), RiverReadinessApi.isReady());
        return listener;
    }
}
