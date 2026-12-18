package local.plaincraft.greatwall.api;

import java.util.Optional;
import java.util.OptionalLong;
import local.plaincraft.greatwall.gameplay.BeaconLedger;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import net.minecraft.server.MinecraftServer;

/**
 * 供任务模组在服务端查询本存档主世界的永久烽火进度。每次检查按当前服务器解析会话。
 * 空结果表示尚不可用，调用方应保留原进度，在下次检查时重试。
 */
public final class WallBeaconApi {
    private WallBeaconApi() {}

    /** 已持久化的不同烽火台总数。同一台重复点燃只计一次。 */
    public static OptionalLong creditedCount(MinecraftServer server) {
        var ledger = ledger(server);
        return ledger == null ? OptionalLong.empty() : ledger.creditedCount();
    }

    /** 台号从 1 开始。首次冷查询异步加载历史，只有查明记录后才返回真或假。 */
    public static Optional<Boolean> isCredited(MinecraftServer server, long ordinal) {
        if (ordinal < 1) throw new IllegalArgumentException("烽火台序号从 1 开始");
        var ledger = ledger(server);
        return ledger == null ? Optional.empty() : ledger.isCredited(ordinal);
    }

    private static BeaconLedger ledger(MinecraftServer server) {
        var services = WorldServices.find(server);
        return services == null ? null : services.beaconsIfReady();
    }
}
