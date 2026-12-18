# 命令手册

所有游戏内指令均挂载于根命令 `/greatwall`（定义于 `local.plaincraft.greatwall.command.GreatWallCommands`）。管理与调试子命令均要求 **OP 权限等级 2**；普通玩家仅可使用站点定位和自己发起的异步任务查询/取消命令。

> [!NOTE]
> 所有 `/greatwall` 异步命令均通过 `CompletableFuture` 立即返回 `jobId` 或计数并在后台完成后回传结果，绝不在主线程同步阻塞执行规划。

## 命令权限与可用性总览

### 普通可用命令（无 OP 权限限制）

| 命令 | 参数说明 | 功能与限制 |
| --- | --- | --- |
| `/greatwall locate <kind> [maxSegments]` | `<kind>`: `gate0` \| `gate` \| `fort` \| `tower` \| `beacon`<br>`[maxSegments]`: `1–64`，默认 `16` | **仅限玩家执行**。只查询玩家周边已发现/已加载规划窗口内的站点（`requireWindow(anchor, 128, PLAYER)`）或已激活门记录，按距离排序输出坐标与状态。**不会揭示全图未探索站点**。 |
| `/greatwall job <uuid> status` | `<uuid>`: 异步命令返回的 Job UUID | 查询指定异步任务的状态（`running` / `complete` / `failed`）或调度器进度。非 OP 玩家仅可查询自己发起的任务。 |
| `/greatwall job <uuid> cancel` | `<uuid>`: 异步命令返回的 Job UUID | 释放该命令调用者持有的 `PlanLease` 并取消回调。不会关闭共享规划器；非 OP 玩家仅可取消自己发起的任务。 |

### 管理员与诊断命令（要求 OP 等级 2）

| 命令 | 权限 | 当前状态 | 功能说明 |
| --- | :---: | :---: | --- |
| `/greatwall status` | OP 2 | ✅ 可用 | 输出河流前置状态快照（`RiverStartupQuery.snapshot`）、`wallId`、`session`、`dimension`、`recipeHash`、历史日志健康度/序列/烽火计数/修订号、能力清单及各阶段计数。 |
| `/greatwall stats` | OP 2 | ✅ 可用 | 打印生产诊断计数（`productionDiagnostics`）。 |
| `/greatwall stats reset-session` | OP 2 | ⚠️ 空操作提示 | 提示当前会话未接入可重置的 `WallMetrics` 存储，不执行重置。 |
| `/greatwall plan <from> <to>` | OP 2 | ✅ 可用 | 异步触发段号区间 `[from, to)` 的规划租约（`0 <= from < to`，单次跨度 `<= 64` 段），返回 `jobId`。 |
| `/greatwall verify segment <i>` | OP 2 | ✅ 可用 | 异步校验第 `i` 段的规划结果并输出各段计划哈希前缀。 |
| `/greatwall verify range <from> <to>` | OP 2 | ✅ 可用 | 异步校验段号区间 `[from, to)`（跨度 `<= 64` 段）。 |
| `/greatwall verify loaded` | OP 2 | ✅ 可用 | 输出当前已加载且登记在 `SiteRuntimeIndex` 中的站点区块数量。 |
| `/greatwall export <from> <to> <format>` | OP 2 | ✅ 可用 | 异步导出段号区间 `[from, to)`（跨度 `<= 64`）的诊断报告；`<format>` 支持 `json`、`csv`、`svg`，输出文件路径、字节数与 SHA-256。 |
| `/greatwall ledger beacon count` | OP 2 | ✅ 可用 | 查询当前主世界永久烽火台账已记账总数（`committed`）、待定未知数与目标数。 |
| `/greatwall ledger beacon query <ordinal>` | OP 2 | ✅ 可用 | 异步向 `HistoryJournal` 查询指定台号（`ordinal >= 1`）是否已记账。 |
| `/greatwall ledger gate <namespace> <ordinal>` | OP 2 | ✅ 可用 | 查询指定门（如 `negotiated` 命名空间）的状态、修订号、弧长 `globalSQ8` 与受影响区块数。 |
| `/greatwall roadguard` | OP 2 | ✅ 可用 | 站在当前坐标检查 `WallRoadGuard` 状态：已标记区块数、当前区块标记列数、当前柱是否标记、`blocks()` 是否拦截道路及 `coarseMayAffect()` 结果。 |
| `/greatwall repaint` | OP 2 | ✅ 可用 | 将玩家所在区块周围固定半径 `6` 区块内的已完成长城区块重新加入 `WallBodyBackfill` 队列。 |
| `/greatwall restamp` | OP 2 | ✅ 展台专用 | 重置超平坦展台盖章状态并重新排队施工（若当前世界无展台任务则返回失败 `GREATWALL_RESTAMP_NO_TASK`）。 |
| `/greatwall lowergate` | OP 2 | ✅ 展台专用 | 将超平坦展台中的独立门楼向下移动 3 格并重新盖章（无独立门楼时返回 `GREATWALL_LOWERGATE_NO_PIECE`）。 |

### 已禁用或受限的调试/实验命令（要求 OP 等级 2）

以下子命令在源码中已注册，但因对应下游尚未接线或功能刻意禁用而处于受限状态：

| 命令 | 当前表现与原因 |
| --- | --- |
| `/greatwall rebuild cache <from> <to>` | **直接返回失败**：`SegmentCacheStore` 未通过 `WorldServices` 暴露，命令无法触发分段缓存失效重建。 |
| `/greatwall repair gate <namespace> <ordinal> dry-run` | **已显式禁用（`GREATWALL_REPAIR_DISABLED`）**：手动门洞修复目前只有 `prepare` 预检、没有实际写入消费者，为防止账本显示完成而方块未实际写入，已禁用。 |
| `/greatwall repair gate <namespace> <ordinal> confirm <token>` | **已显式禁用（`GREATWALL_REPAIR_DISABLED`）**：同上。 |
| `/greatwall debug view <view>` | 支持视图：`route`、`stations`、`support`、`gates`、`water`、`decay`、`off`。命令本身会向服务端 `DebugService` 订阅，但**标准客户端未初始化 `GreatWallDebugClient`**，因此客户端不会收到并渲染 3D 线框。 |
| `/greatwall debug inspect` | 可读取准星 8 格内方块及该坐标对应的 `firepit`/`spawner` 站点归属，但其余地形字段（`W`、`g`、`h`、`drop`、`state`、`palette`、`T0`、`revision`、`reject`）**当前均固定输出 `NOT_CAPTURED`**。 |
| `/greatwall test fixture <name>` | 仅回传 `acknowledged (no-op)`，不触发任何实际操作。 |
| `/greatwall test teleport <siteId>` | **直接返回失败**：`SiteRuntimeIndex` 未提供 `SiteId → 坐标` 反向枚举接口，无法解析并传送。 |

## 常见指令使用示例

```text
# 查看当前长城会话、河流前置状态与 WAL 序列号
/greatwall status

# 查找附近的门楼或烽火台
/greatwall locate gate
/greatwall locate beacon 32

# 在道路似乎穿过长城或被拦截处排查占位掩码
/greatwall roadguard

# 查看烽火台永久记账总数与第 1 座烽火台状态
/greatwall ledger beacon count
/greatwall ledger beacon query 1
```
