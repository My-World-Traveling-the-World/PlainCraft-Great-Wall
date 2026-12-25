package local.plaincraft.greatwall.compat;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadiness;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadinessRegistry;

/**
 * 通过标准 API 向道路发布长城预热状态，内部进度快照由本适配器转换。
 * 进度签名反映阶段、工作计数与编译子步骤，不含经过时间，供等待方判断实际进展。
 */
public final class GreatWallReadinessProvider implements GreatWallReadiness {

    /** 注册表与诊断日志使用的稳定提供方标识。 */
    public static final String OWNER_ID = "great-wall";

    private static final Logger LOGGER = LoggerFactory.getLogger("greatwall/api");
    private final Awaiter awaiter;
    private final Supplier<PrewarmProgress.Snapshot> snapshot;

    private GreatWallReadinessProvider() {
        this(WorldServices::awaitPrewarm, WorldServices::prewarmSnapshot);
    }

    /** 注入等待和快照读取端口，供离线验证状态转换。 */
    GreatWallReadinessProvider(Awaiter awaiter, Supplier<PrewarmProgress.Snapshot> snapshot) {
        this.awaiter = awaiter;
        this.snapshot = snapshot;
    }

    @FunctionalInterface
    interface Awaiter {
        boolean await(long timeout, TimeUnit unit);
    }

    /** 模组初始化时注册一次预热状态提供方。 */
    public static void register() {
        GreatWallReadinessRegistry.register(new GreatWallReadinessProvider());
        // 记录提供方注册完成，便于核对启动门的接线。

        LOGGER.info("greatwall-readiness: provider registered (owner={}).", OWNER_ID);
    }

    @Override
    public String ownerId() {
        return OWNER_ID;
    }

    @Override
    public boolean isReady() {
        try {
            return awaiter.await(0L, TimeUnit.NANOSECONDS);
        } catch (Throwable failure) {
            // 内部查询异常时保持未就绪。
            return false;
        }
    }

    @Override
    public boolean isStartupCommitted() {
        // PUBLISHED 只在整窗编译、计划提交完成后置位，严格就绪门还要求当前会话的保护恢复完成。
        return PrewarmProgress.isPublished() && !PrewarmProgress.isFailed() && isReady();
    }

    @Override
    public boolean awaitReady(long timeoutMillis) {
        if (timeoutMillis <= 0L) return isReady();
        try {
            return awaiter.await(timeoutMillis, TimeUnit.MILLISECONDS);
        } catch (Throwable failure) {
            return false;
        }
    }

    @Override
    public boolean isTerminalFailure() {
        // 轮询只读现有终态标志，不分配进度快照，也不把「尚未就绪」误报成失败。
        return PrewarmProgress.isFailed();
    }

    @Override
    public String progressSignature() {
        try {
            PrewarmProgress.Snapshot s = snapshot.get();
            if (s == null) return null;
            // 签名仅反映实际工作变化。
            return s.workSignature();
        } catch (Throwable failure) {
            // 读取异常表示没有进度信号。
            return null;
        }
    }
}
