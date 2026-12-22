# 内部架构总览

**PlainCraft Great Wall** 是一套以“**开局离线式全窗口编译 + 游戏内非阻塞按刻补建 + 永久预写日志台账**”为核心的确定性世界生成系统。主代码位于 `local.plaincraft.greatwall` 下约 13 个职责清晰的子包中。

## 核心设计原则

1. **不在世界生成锁内做重计算或跨区块未来等待**：`WallFeature` 仅从 `WallWorldgenPlanCache` 只读领取已经编译好的 `ChunkWritePlan` 并落块；复杂地形采样、走线与构件编译全部在独立的后台通道完成。
2. **配方不可变与失败即封闭（Fail-Closed）**：影响几何、高度与站点坐标的所有参数、模板与资源在 `ProductionInputs` / `WorldManifest` 中冻结为 SHA-256 身份；关键边界不匹配直接拒绝并报错，避免静默生成半残长城。
3. **单一写入方与先写盘再发布**：分段缓存、施工凭证、区块完成章、烽火与驻军台账均由各自专用的单线程 IO 执行器顺序刷盘，确认落盘后再对外发布保护或成功状态。
4. **严格区隔“开局就绪”与“进世界补建”**：`100%` 预热完成代表开局窗口的施工计划与道路占地保护已完整发布；玩家进入主世界后由 `WallBodyBackfill` 与 `WallFeature` 协同完成实际方块写入，且绝不覆盖玩家对已完成区块的修改。

## 模块分层架构

```mermaid
flowchart TB
    subgraph Entry["入口与接口层"]
        Mod["GreatWallMod / GreatWallClient"]
        API["api: WallBeaconApi / WallRoadApi"]
        Compat["compat: RiverBridge / Readiness / FTB / C2ME / Biome / Erdtree"]
        Cmd["command: GreatWallCommands"]
    end

    subgraph Lifecycle["生命周期与协调层 (lifecycle)"]
        WS["WorldServices (按 MinecraftServer 隔离会话)"]
        PS["ProductionSession (单次开档资源总控)"]
        WB["WorldBootstrap & WorldRecipeSelection"]
        Gate["WallRiverStartupGate & PrewarmProgress"]
    end

    subgraph Planning["规划与地形采样层 (planning / terrain / geometry)"]
        RS["RootSearch / RootCorridorSurvey (宏观选线)"]
        LC["LandCorridor / LandSeam (陆地走线与接缝)"]
        Oracles["CpuTerrainOracle / NoiseSurfaceSampler / OracleLane"]
        Sched["PlannerScheduler / WallFinePlanner / WindowHeightEnvelope"]
    end

    subgraph Generation["施工编译与落块层 (generation / component / decay)"]
        Comp["ImportedWallLayout / Gate / Tower / Beacon / Ramp / EndCap"]
        Pal["PaletteResolver / BiomePaletteIndex (群系调色板)"]
        Compile["ChunkPlanCompiler / StartupCapEvidence"]
        Land["WallFeature / WallBodyBackfill / WallPreviewProvider / WallRoadGuard"]
    end

    subgraph Persistence["持久化与玩法层 (persistence / gameplay)"]
        WM["WorldManifest (creation.json / world.json)"]
        CES["ChunkEvidenceStore (.t0 / build-proof.bin)"]
        SCS["SegmentCacheStore (geometry / plan)"]
        HJ["HistoryJournal (WAL) / BeaconLedger / GarrisonLedger"]
    end

    Entry --> Lifecycle
    Lifecycle --> Planning
    Planning --> Generation
    Generation --> Persistence
    Lifecycle --> Persistence
```

## 线程模型概览

| 线程 / 执行器 | 负责模块 | 职责边界 |
| --- | --- | --- |
| **Server Owner（服务端主线程）** | `WorldServices`、`WallRiverStartupGate`、`WallBodyBackfill`、`GarrisonController`、`IgnitionService`、台账状态发布 | 读取/写入世界方块与方块实体、处理服务端事件与 tick、提交最终状态快照。 |
| **`pgw-production-io-<uuid>`（单线程）** | `WorldBootstrap`、`WorldManifest`、`SegmentCacheStore`、`ChunkEvidenceStore`、`FineSamplePersistence` | 顺序执行文件锁、原子写盘与校验，防止磁盘写竞争。 |
| **`pgw-wall-backfill-io`（共享 I/O 池）** | `WallBodyBackfill`、`BackfillHints` | 异步读取补建计划并批量持久化完工提示；每个提示文件同一时刻只有一个排空写入任务。 |
| **`pgw-history-io-<uuid>`（单线程）** | `HistoryJournal`、`HistoryIndex` | 串行 `fsync` 写入永久预写日志（WAL）并维护内存/磁盘索引。 |
| **`pgw-root-pump-*` / `OracleLane` / `PlannerScheduler` 工作线程** | `RootSearch`、`WallFinePlanner`、`PlanningChunkCompiler` | 在服务端主线程之外执行 CPU 噪声采样、断面精采与并发区块编译，完成后按序交付 IO 写盘。 |
| **WorldGen Worker（原版/C2ME 特征线程）** | `WallFeature`、`ChunkGeneratorBiomeMixin` | 无锁或读并发查阅已发布的 `ChunkWritePlan` 与 `RouteBiomeMask`，绝不反过来驱动规划或等未来。 |
