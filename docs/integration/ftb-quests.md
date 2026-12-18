# FTB Quests 集成指南

当服务端或客户端同时安装了 **FTB Quests**（`ftbquests`，及其前置 `ftblibrary`、`ftbteams`、`architectury`）时，**PlainCraft Great Wall** 会在模组初始化阶段自动注册两个自定义任务类型，用于追踪当前存档主世界的永久烽火台进度。

> [!IMPORTANT]
> 本模组**仅提供任务类型注册与底层查询接入，不内置任何 FTB Quests 任务章节、任务书界面或奖励配置**。整合包作者需自行在 FTB Quests 编辑器或 SNBT 文件中添加任务与奖励。

## 注册的任务类型

由 `local.plaincraft.greatwall.compat.ftb.FtbIntegration` 在 `FabricLoader.getInstance().isModLoaded("ftbquests")` 为真时初始化：

| 任务类型 ID | 实现类 | 默认图标 | 用途 |
| --- | --- | --- | --- |
| `plaincraft_great_wall:beacon_count` | `BeaconCountTask` | `minecraft:block/campfire` | 统计当前存档主世界已永久记账的不同烽火台总数 |
| `plaincraft_great_wall:beacon_specific` | `BeaconSpecificTask` | `minecraft:item/flint_and_steel` | 检查主世界指定序号（从 `1` 开始）的烽火台是否已永久记账 |

## 任务配置与 NBT 字段参考

### 1. 累计烽火台数量（`plaincraft_great_wall:beacon_count`）

- **NBT / 配置字段**：
  - `target_count`（`long`）：目标已点燃烽火台数量。
    - 默认值：`10`
    - 允许范围：`1` 至 `1,000,000`（越界会在反序列化或编辑校验时抛出 `IllegalArgumentException`）
- **SNBT 示例**：

```snbt
{
  type: "plaincraft_great_wall:beacon_count"
  target_count: 5L
}
```

### 2. 指定台号烽火台（`plaincraft_great_wall:beacon_specific`）

- **NBT / 配置字段**：
  - `target_beacon_ordinal`（`long`）：目标烽火台序号（沿长城从 `1` 开始递增编号）。
    - 默认值：`1`
    - 允许范围：`1` 至 `1,000,000`
  - `wall_selector`（`String`）：选择器模式。
    - 默认值及**唯一允许值**：`"current_overworld"`（若配置为其它字符串将校验失败）。
- **SNBT 示例**：

```snbt
{
  type: "plaincraft_great_wall:beacon_specific"
  target_beacon_ordinal: 1L
  wall_selector: "current_overworld"
}
```

## 运行时检查与团队语义

两个任务类均在服务端（`ServerQuestFile`）配置了相同的行为约束：

- **禁用手动提交按钮**：`setEnableButton(false)`，防止玩家点击空按钮完成任务。
- **登录立即检查**：`checkOnLogin() = true`。
- **周期轮询**：`setCheckTimer(20)`（每 `20` 刻，即约每秒检查一次）。
- **只读台账数据源**：
  - `BeaconCountTask` 调用 `WallBeaconApi.creditedCount(player.getServer())`，拿到结果后将团队任务进度设为 `Math.min(count, target)`。
  - `BeaconSpecificTask` 调用 `WallBeaconApi.isCredited(player.getServer(), targetOrdinal)`，仅当异步历史查询明确返回 `Optional.of(true)` 或 `Optional.of(false)` 时才更新进度为 `1` 或 `0`。
  - 当台账尚未就绪或首次冷查询尚未完成（API 返回空 `Optional` / `OptionalLong.empty()`）时，**保留任务当前已有进度，等待下一次 20 刻轮询重试**。
- **主世界共享与换队**：
  - 烽火台账记录的是**当前存档主世界**的全局永久点燃事实（而非某个玩家的私人数据）。
  - 因此在多人联机、更换 FTB 团队或前置任务解锁后重新检查时，新团队或新解锁的任务会自动同步到主世界已永久记账的真实状态。

## 常见排查

1. **客户端看不到图标或任务类型**：确认服务端与客户端均安装了同一版本的 `ftbquests`、`ftblibrary`、`ftbteams`、`architectury` 与 `plaincraft_great_wall`。
2. **重开世界后指定台任务瞬间未亮**：首次冷查询会向 `HistoryJournal` 异步读取历史记录，通常会在下一个 20 刻轮询周期完成补记；若持续无进度，请用 `/greatwall ledger beacon query <ordinal>` 核对底层账本记录。
