# API 接口参考

本文档列出所有公开接口、SPI 注册实现以及内部保留组件的精确签名与语义约定（基于 `0.7.156-api-standardization` 源码核实）。

---

## 一、`local.plaincraft.greatwall.api`（`interopJar` 公开接口）

### `WallBeaconApi`

包路径：`local.plaincraft.greatwall.api.WallBeaconApi`  
职责：供任务模组在**服务端**只读查询当前存档主世界的永久烽火台进度。

```java
public final class WallBeaconApi {
    public static OptionalLong creditedCount(MinecraftServer server)
    public static Optional<Boolean> isCredited(MinecraftServer server, long ordinal)
}
```

#### 方法详情

1. **`creditedCount(MinecraftServer server)`**
   - **返回**：`OptionalLong`
   - **语义**：返回主世界已持久化记账的不同烽火台总数（同一座台重复点燃只计一次）。
   - **空值约定**：当 `WorldServices.find(server)` 尚未建立、会话已关闭或 `BeaconLedger` 尚未就绪时返回 `OptionalLong.empty()`。调用方**不得将其视为 0**，应保留既有进度并在后续轮询重试。

2. **`isCredited(MinecraftServer server, long ordinal)`**
   - **参数**：`ordinal` — 烽火台序号，**从 `1` 开始**。若 `ordinal < 1`，立即抛出 `IllegalArgumentException("烽火台序号从 1 开始")`。
   - **返回**：`Optional<Boolean>`
   - **语义**：查询指定台号是否已永久记账。
   - **异步冷读约定**：`BeaconLedger` 内部维护热缓存；若首次查询未命中热缓存，会异步向 `HistoryJournal` 发起历史查询并立即返回 `Optional.empty()`。只有查明磁盘结果后，后续调用才会返回 `Optional.of(true)` 或 `Optional.of(false)`。**返回空值时调用方应保留原进度并轮询重试**。

---

### `WallRoadApi`

包路径：`local.plaincraft.greatwall.api.WallRoadApi`  
职责：供道路模组查询长城已占用的空间与保护状态（底层委托 `WallRoadGuard`）。

```java
public final class WallRoadApi {
    public static boolean blocks(int x, int y, int z)
    public static boolean blocksWithin(int x, int y, int z, int radius)
    public static boolean coarseMayAffect(int x, int z)
    public static long millisSinceLastMark()
    public static boolean hasMarks()
}
```

#### 方法详情

1. **`blocks(int x, int y, int z)`**
   - **返回**：`boolean`
   - **语义**：判断 `(x, z)` 是否落在长城已标记列或前置矩形足迹的 **默认 `2` 格余量** 内；返回 `true` 表示道路不得在此落方块。（注：当前底层实现按列位图和水平矩形判定，`y` 参数用于保持三维接口签名兼容。）

2. **`blocksWithin(int x, int y, int z, int radius)`**
   - **返回**：`boolean`
   - **语义**：同上，但由调用方指定水平余量（内部取 `Math.max(2, radius)`）。例如路灯、路牌等横向伸展道具建议传 `3`。

3. **`coarseMayAffect(int x, int z)`**
   - **返回**：`boolean`
   - **语义**：高热点路径使用的保守粗筛：判断该列是否处于前置矩形（含 2 格边距）或当前/边界受影响区块内。无全局锁、无内存分配、不缓存 `false` 结果。

4. **`millisSinceLastMark()`**
   - **返回**：`long`
   - **语义**：距上一次标记任何列或发布矩形过了多少毫秒；若从未标记过返回 `Long.MAX_VALUE`。

5. **`hasMarks()`**
   - **返回**：`boolean`
   - **语义**：当前是否存在任何已标记区块列或已发布矩形足迹。

---

## 二、`roadweaver_api` SPI 实现

以下三个类在 `GreatWallMod.onInitialize()` 中自动注册到共享契约层：

### `GreatWallReadinessProvider`

类路径：`local.plaincraft.greatwall.compat.GreatWallReadinessProvider`  
实现接口：`net.shiroha233.roadweaver.api.outgoing.GreatWallReadiness`  
注册方式：`GreatWallReadinessRegistry.register(new GreatWallReadinessProvider())`

| 方法 | 行为说明 |
| --- | --- |
| `ownerId()` | 固定返回 `"great-wall"`（道路诊断日志据此识别长城）。 |
| `isReady()` | 非阻塞查询 `WorldServices.awaitPrewarm(0, NANOSECONDS)`；任何内部异常安全返回 `false`。 |
| `awaitReady(long timeoutMillis)` | 阻塞等待长城预热与占地保护恢复完成，最多等待 `timeoutMillis` 毫秒（`<= 0` 等价 `isReady()`）；异常返回 `false`。 |
| `isTerminalFailure()` | 返回 `PrewarmProgress.isFailed()`，仅当进入终态失败时返回 `true`（不把“尚在进行中”误报为失败）。 |
| `progressSignature()` | 返回 `PrewarmProgress.Snapshot.workSignature()`（反映当前阶段、计数与编译子步骤，不含墙钟时间）；出错或快照为空返回 `null`。 |

### `WallPreviewProvider`

类路径：`local.plaincraft.greatwall.generation.WallPreviewProvider`  
注册方式：`WorldgenPreviewApi.register("great_wall", WallPreviewProvider::peek)`

- **入参约束**：`world` 必须为 `ServerLevel` 实例，否则返回 `WorldgenPreviewApi.Chunk.unavailable()`。
- **查询方式**：只读查询 `WallWorldgenPlanCache.peekPreview(level, ChunkKey)`，**绝不在远景线程触发区块加载、规划或磁盘读取**。
- **体素内容**：过滤 `IntentKind.KEEP`，输出带完整属性字符串（如 `minecraft:stone_brick_stairs[facing=north,half=bottom]`）的 `WorldgenPreviewApi.Run` 列表，`Fidelity` 为 `BLOCKS`，状态为 `READY` 或 `EMPTY`，并附带 `plan.hash()`。内部按版本有界缓存最多 64 份投影，实际施工结案后会通知远景消费方刷新。

### `RoadWeaverLifecycleBridge`

类路径：`local.plaincraft.greatwall.compat.RoadWeaverLifecycleBridge`  
注册方式：`RiverReadinessApi.addListener(listener)`

- 订阅河流模组通过 `RiverReadinessApi` 发出的就绪广播（支持晚订阅立即补发）。
- 收到 `onRiversReady(String providerId)` 时在 `try/catch` 保护内调用 `WorldServices::riversPrewarmed`，确保长城侧异常绝不会拖垮上游河流启动路径。

---

## 三、内部保留组件（未对外接线）

> [!CAUTION]
> 以下类存在于 `local.plaincraft.greatwall.compat.road` 包中，**仅限内部与单元测试/GameTest 使用，目前未接入任何外部道路调用方（任务 L02）**。请勿在生产扩展中假设它们已被触发或启用。

| 类名 | 内部定位与现状 |
| --- | --- |
| `NegotiatedGateService` | 内部门洞自动协商状态机（设计用于在交点 `±192S` 复用或 `±48` 格内按 `4×5` 孔径协商冻结门）。当前 `GreatWallMod` 明确不注册外部协商入口。 |
| `WallArchBackfill` | 用持久化 `ChunkWritePlan` 为协商门洞在已加载区块增量落块的预检与写盘器（单次预算上限 `512` 格）。目前没有外部消费者驱动其 `applyLoaded`，且 `/greatwall repair gate` 已显式禁用。 |
| `RoadTypes` | 内部定义的 `Approach`、`GateState`、`GateContract`、`GateRecord`、`BackfillResult` 等不可变记录类型。 |
