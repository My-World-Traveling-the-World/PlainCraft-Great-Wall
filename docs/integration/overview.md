# 跨模组联动总览

**PlainCraft Great Wall（万里长城）** 既可作为独立模组在新建主世界运行，也可作为 **云游四海（PlainCraft）** 世界生成生态的核心一环，与 **Streams Reflowing（河流重流）**、**RoadWeaver Remastered（道路编织）**、**FTB Quests**、**Golden Erdtree Sanctuary（黄金树圣域）** 等模组协同工作。

## 严格串行启动顺序

当合装世界生成套件时，三座世界生成模组在服务端初始化期间采用**严格串行**协作，确保上游水系确定后再定长城路线，长城发布完整占地保护后再启动道路规划：

```mermaid
sequenceDiagram
    participant Server as "MinecraftServer (prepareLevels)"
    participant Streams as "Streams Reflowing (河流)"
    participant RiverAPI as "RiverReadinessApi / RiverPlanApi"
    participant Wall as "PlainCraft Great Wall (长城)"
    participant RoadAPI as "GreatWallReadinessRegistry / WallRoadApi"
    participant Road as "RoadWeaver Remastered (道路)"

    Streams->>RiverAPI: 完成河网板块并广播就绪
    RiverAPI-->>Wall: RoadWeaverLifecycleBridge.onRiversReady()
    Wall->>RiverAPI: WallRiverStartupGate 核对 session 与终态
    Wall->>Wall: 选线 → 扫描结构 → 精采 → 编译与写盘
    Wall->>RoadAPI: WallRoadGuard 发布区块掩码与矩形足迹
    Wall->>RoadAPI: PrewarmProgress.finish(true) 宣告就绪
    Road->>RoadAPI: GreatWallReadinessProvider.awaitReady() 通过
    Road->>RoadAPI: 施工与校验阶段查询 WallRoadApi.coarseMayAffect / blocks（于墙脚停止）
```

### 各阶段衔接契约

1. **河流 → 长城**：
   - `RoadWeaverLifecycleBridge` 在模组初始化时向 `RiverReadinessApi` 注册监听（该 API 由 `roadweaver_api` 契约模组提供，支持晚订阅补发）。
   - `WorldServices` 通过 `RetainedRiverSignal` 捕获可能早于会话创建到达的河流就绪信号。
   - `WallRiverStartupGate` 通过 `RiverStartupQuery` 查询河流契约 `dev.streamsreflowing.api.RiverPlanApi`：
     - `COMPLETE` / `DISABLED` → 放行长城预热；
     - `NOT_STARTED` / `BUILDING` → 继续等待（若钩子已返回但仍未给出终态则拒绝）；
     - `FAILED` / `STOPPED` / `UNREGISTERED` / `CONTRACT_FAILED` 或河流 `session` 发生切换 → 拒绝启动长城，防止基于残缺水系规划。
   - 若**未安装 Streams Reflowing**，长城绕过河流门控直接开始自身启动流程。
2. **长城 → 道路**：
   - `GreatWallReadinessProvider`（`ownerId = "great-wall"`）向 `GreatWallReadinessRegistry` 注册就绪接口，暴露 `isReady()`、`awaitReady(timeoutMillis)`、`isTerminalFailure()` 与 `progressSignature()`。
   - 只有在窗口内所有区块计划编译写盘成功、且 `WallRoadRecovery` 完整恢复并写入 `WallRoadGuard` 占地保护后，`StartupRoadProtection` 才调用 `PrewarmProgress.finish(true)` 开放道路门；任一区块保护恢复不完整时标记 `finish(false)`，阻止道路在未知占地上铺路。
   - 道路生成阶段通过 `WallRoadApi`（底层为 `WallRoadGuard` 256-bit 分块列位图与前置足迹矩形）进行无锁/低开销粗筛与精确碰撞判断。
   - 当安装支持远景预览的消费者（如 Voxy/SeedGen 适配）时，`WallPreviewProvider`（键 `"great_wall"`）通过 `WorldgenPreviewApi` 只读交付冻结区块体素并在施工结案时发出刷新通知。

## 已实现 vs. 未对外接线的联动边界

模板查询按一次水平包围盒检查群系停铺范围，再按三维包围盒核对已发布墙体列和高度。粗筛结果不直接用于拒建整件模板。

| 联动能力 | 状态 | 说明 |
| --- | :---: | --- |
| 河流就绪订阅与会话核对（`L01` 相关） | ✅ 已实现 | 经 `RiverReadinessApi` + `RiverPlanApi` 严格校对。 |
| 长城就绪信号与占地保护（`WallRoadApi`） | ✅ 已实现 | 完整发布墙体与楼体列掩码及 2 格外扩保护。 |
| 方块级远景体素预览（`WallPreviewProvider`） | ✅ 已实现 | 需 `roadweaver_api >= 1.2.0` 及对应消费端。 |
| FTB Quests 烽火自定义任务 | ✅ 已实现 | 注册 `beacon_count` 与 `beacon_specific`（无内置章节）。 |
| 双巨构避让 | ✅ 已实现 | 黄金树圣域与圣名之城独立生效，保护范围含外圈。详见[兼容性说明](compatibility.md)。 |
| 道路群系范围停铺（`WallRoadApi.biomeExcludesRoad` / `L02`） | ✅ 代码已接线 | 复用实际群系掩码，包含 64 格扩边及四格边界，道路保留范围外部分。门洞协商已取消，合装实机留至 R7。 |
