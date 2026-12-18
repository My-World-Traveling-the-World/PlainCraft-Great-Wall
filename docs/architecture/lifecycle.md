# 会话生命周期

每次世界加载都会创建一套独立绑定到 `MinecraftServer` 实例的 `WorldServices` 与 `ProductionSession`，保证多世界切换、重载或异常关闭时互不串用旧状态。

## 完整生命周期状态机

```mermaid
stateDiagram-v2
    [*] --> ServerStarting: SERVER_STARTING
    ServerStarting --> WorldLoading: 创建 WorldServices 与 ProductionSession
    WorldLoading --> WaitingRivers: prepareLevels 钩子触发
    WaitingRivers --> FreezingInputs: 未装河流 或 河流就绪 (WallRiverStartupGate 允许)
    WaitingRivers --> Rejected: 河流失败 / session 变更
    FreezingInputs --> AuthorizingManifest: 冻结方块/树/河网/模板资源 (ProductionInputs)
    AuthorizingManifest --> RootSearching: 校验 creation.json / world.json (未触发 RECIPE_MISMATCH)
    AuthorizingManifest --> Rejected: EXISTING_WORLD 或 RECIPE_MISMATCH
    RootSearching --> ScanningAndSampling: 主轴选定 (WorldBootstrap.ready) -> installRecipe
    ScanningAndSampling --> CompilingWindow: 结构扫描 + 分段规划 + 占地精采齐全
    CompilingWindow --> ReadyForRoads: 缓坡包络 + 收口预检 + 计划写盘 + 占地保护发布
    ReadyForRoads --> ActiveGameplay: HistoryJournal 恢复完成 -> GameplayServices 装配
    ActiveGameplay --> Stopping: SERVER_STOPPING / 资源释放
    Rejected --> Stopping: 关闭会话并标记预热终态失败
    Stopping --> [*]
```

## 关键阶段详解

### 1. 服务器启动与早到信号缓冲

- 在 `Fabric SERVER_STARTING` 时：
  1. `PrewarmProgress.clear()` 重置静态进度条并立刻 `PrewarmProgress.request()`（防止道路在首段采样开始前误判长城已就绪）。
  2. 注册 `WorldServices` 会话并向 `RetainedRiverSignal` 挂载回调——即使河流模组在 `WorldServices` 建立之前就已经广播完成，该信号也会被原子补发。

### 2. 世界加载与维度入口（`ServerWorldEvents.LOAD`）

- 仅当 `!services.recipeRejected()` 时安装 `WallBodyBackfill` 存储根目录（`<world>/greatwall`）并执行 `seedFromDisk` 盘点磁盘已有计划。
- 若主世界为超平坦生成器（`FlatLevelSource`）且未命中 `ShowcaseMarker.alreadyComplete`，则延迟等待出生点锚定区块加载后启动 `ImportedShowcase` 展台铺设。

### 3. `prepareLevels` 双钩子与河流门控（`WallRiverStartupGate`）

- `MinecraftServerProbeMixin` 在原版 `prepareLevels` 前后触发检查：
  - 若安装了 `streamsreflowing`，`WallRiverStartupGate` 核对 `RiverStartupQuery` 返回的 `session` 与阶段；只有当河流给出 `COMPLETE` 或 `DISABLED` 终态时才放行，且同一实例严格只允许冻结并启动长城一次。
  - 若未安装河流，直接进入 `ProductionInputs.freeze(level)`。

### 4. 建档授权与中断续作（W18）

`WorldManifest.authorize()` 处理三种建档场景：
1. **全新世界**：`vanillaInitialized == false` 且不存在 `creation.json`，原子创建 `creation.json`（含随机 `instance` UUID、种子、`configHash` 与 `parametersHash`），并在 `WorldBootstrap` 中先以早期出生点保护域兜底。
2. **建档中断后重新进入**：`creation.json` 已写入但 `world.json` 尚未冻结（或仅刚写出 `creation.json` 时崩溃），复用已记录的 `creation.json` 参数核对并继续生成。
3. **已初始化的旧存档首次加入本模组**：`vanillaInitialized == true` 但无 `creation.json`，直接抛出 `WallFailure(FailureCode.EXISTING_WORLD)`。

### 5. 配方安装与双轨推进（`ProductionSession.installRecipe`）

当 `WorldBootstrap.ready()` 得出最终主轴与 `WorldRecipe`：
- 若启用了 `great_wall_biome` 数据包，创建并绑定 `GreatWallBiomeRuntime`。
- 启动 `PlannerScheduler.startupPump()`，并行触发 `CorridorStructureScanner` 与前 `startupSegments` 段规划。
- 异步打开 `HistoryJournal`，恢复完成后通过 `GameplayServices.assemble()` 装配 `SiteRuntimeIndex`、`BeaconLedger`、`IgnitionService`、`GarrisonController`，并与 `LoadedSiteChunks` 对早先加载完成的区块进行补登记。

### 6. 关闭与会话失效（W20）

- 发生停服或会话拒绝时，`ProductionSession` 依次关闭：`GameplayServices`、异步等待 `HistoryJournal.closeAsync()` 完成、`CorridorStructureScanner`、`PlannerScheduler`、`WorldBootstrap`、`ProductionInputs`、`WallRoadGuard.clear()`，确保迟到的异步回调和旧区块计划无法跨会话污染下一个打开的存档。
