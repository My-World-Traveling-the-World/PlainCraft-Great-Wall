# API 调用示例

## 1. 任务模组安全查询 `WallBeaconApi`

下面的示例展示了如何在不强依赖长城的情况下，于服务端安全轮询主世界烽火台进度：

```java
package com.example.questbridge;

import java.util.Optional;
import java.util.OptionalLong;
import local.plaincraft.greatwall.api.WallBeaconApi;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;

public final class GreatWallQuestBridge {
    private static final boolean GREAT_WALL_LOADED =
            FabricLoader.getInstance().isModLoaded("plaincraft_great_wall");

    private GreatWallQuestBridge() {}

    public static OptionalLong tryReadBeaconCount(MinecraftServer server) {
        if (!GREAT_WALL_LOADED || server == null) {
            return OptionalLong.empty();
        }
        return ApiAccess.creditedCount(server);
    }

    public static Optional<Boolean> tryCheckSpecificBeacon(MinecraftServer server, long ordinal) {
        if (!GREAT_WALL_LOADED || server == null || ordinal < 1) {
            return Optional.empty();
        }
        return ApiAccess.isCredited(server, ordinal);
    }

    /** 隔离类：仅在 GREAT_WALL_LOADED 为 true 时由 JVM 加载，防止 NoClassDefFoundError。 */
    private static final class ApiAccess {
        static OptionalLong creditedCount(MinecraftServer server) {
            return WallBeaconApi.creditedCount(server);
        }

        static Optional<Boolean> isCredited(MinecraftServer server, long ordinal) {
            return WallBeaconApi.isCredited(server, ordinal);
        }
    }
}
```

### 轮询处理要点

```java
// 伪代码：在周期任务中更新进度（如每 20 tick）
GreatWallQuestBridge.tryReadBeaconCount(server).ifPresent(count -> {
    // 只有非 empty 时才更新；empty 时保留当前已有进度等待下一次轮询
    questData.setProgress(Math.min(count, targetCount));
});

GreatWallQuestBridge.tryCheckSpecificBeacon(server, 3L).ifPresent(credited -> {
    // 首次冷查返回 empty 并触发后台读取，后续轮询才会收到 true / false
    questData.setProgress(credited ? 1L : 0L);
});
```

## 2. 道路/建筑生成避让 `WallRoadApi`

```java
package com.example.roadbridge;

import local.plaincraft.greatwall.api.WallRoadApi;
import net.fabricmc.loader.api.FabricLoader;

public final class RoadObstacleBridge {
    private static final boolean GREAT_WALL_LOADED =
            FabricLoader.getInstance().isModLoaded("plaincraft_great_wall");

    private RoadObstacleBridge() {}

    /** 在高热点采样循环中先做无锁粗筛，再做精确避让。 */
    public static boolean isColumnBlockedForRoad(int x, int y, int z, boolean wideProp) {
        if (!GREAT_WALL_LOADED) {
            return false;
        }
        return ApiAccess.isBlocked(x, y, z, wideProp);
    }

    private static final class ApiAccess {
        static boolean isBlocked(int x, int y, int z, boolean wideProp) {
            if (!WallRoadApi.hasMarks()) {
                return false;
            }
            if (!WallRoadApi.coarseMayAffect(x, z)) {
                return false;
            }
            return wideProp
                    ? WallRoadApi.blocksWithin(x, y, z, 3)
                    : WallRoadApi.blocks(x, y, z);
        }
    }
}
```

## 3. 通过 `roadweaver_api` 等待长城就绪（不依赖 `interopJar`）

```java
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadiness;
import net.shiroha233.roadweaver.api.outgoing.GreatWallReadinessRegistry;

public final class StartupWaiter {
    public static boolean waitUntilWallReady(long timeoutMillis) {
        GreatWallReadiness wall = GreatWallReadinessRegistry.get("great-wall"); // 或遍历注册表
        if (wall == null) {
            return true; // 未安装长城
        }
        if (wall.isTerminalFailure()) {
            return false; // 长城预热终态失败，停止等待并按故障处理
        }
        return wall.awaitReady(timeoutMillis);
    }
}
```
