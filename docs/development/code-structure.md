# 源码结构说明

主源码位于 `src/main/java/local/plaincraft/greatwall/`，共 309 份 Java 文件。客户端源码位于 `src/client/java/local/plaincraft/greatwall/client/`，共 10 份 Java 文件。2026 年 12 月 22 日 W28–W31 实施后按 JDK 21 词法器统计，生产合计 39,527 有效行，最大 `PlannerScheduler` 为 980 行。

W26 清退无调用的 `WonderShowcase`、`TowerStamp` 和 `CorridorWaterScan`。正式敌台由 `S1TemplateSet` 绑定 `EnemyTower`，作者建筑由 `S2TemplateSet` 绑定 `ImportedBuildingTemplate`，现役塔展台由 `WorldServices` 装配 `ShowcaseStamp`。资源和对外 API 仍分别由资源目录和 `api` 包维护。

W29 的 `StartupBackgroundWork` 负责启动纯数据任务的生命周期与排空。W30 的 `WallPlanSupport.Prepared` 绑定单个区块计划，供补建准备、元数据及保护发布复用。W31 清退仅被旧测试引用的启动绘制、延迟开门和配方超时等待路径，现役树木授权及补建请求保留原入口。

注释统一使用中文，类说明写实际职责，方法说明交代单位、线程、输入所有权和失败行为，行内说明用于解释约束来源。历史修复过程记录在任务清单和交接文档。新增字段、重试和缓存时同步核对实现与调用方，测试说明只描述实际断言覆盖的范围。

W50 将整座建筑处理分成纯数据 `StructureRemoval`、世界取消记录 `StructureRemovalStore`、结构及 NBT 范围提取 `StructureRemovalSource`、后台天然列准备 `NaturalStructureCleanup`、可暂停落块 `StructureCleanupCursor` 和生命周期编排 `WholeStructureRemoval`。圣域圆域判断仍由 `compat.erdtree.SanctuaryAvoidance` 负责，数据模型只依赖 Java 与同包类型。

测试按源集和功能包归类。`AdjacentComponentMatrixTests` 保留共享夹具与八个注册入口，1,027 有效行作为单一测试功能的规模例外。

## 包职责索引

### 主端包（`src/main/java/local/plaincraft/greatwall/`）

| 包名 | 职责 | 核心代表类 |
| --- | --- | --- |
| `greatwall` (根包) | 模组主入口与构建常量 | `GreatWallMod`, `BuildContract` |
| `api` | **对外静态契约门面**（打包进 `interopJar`） | `WallBeaconApi`, `WallRoadApi` |
| `command` | `/greatwall` 命令树与异步诊断导出 | `GreatWallCommands`, `DiagnosticExporter` |
| `compat` | 跨模组联动 SPI 与适配器 | `GreatWallReadinessProvider`, `RoadWeaverLifecycleBridge`, `RiverStartupQuery` |
| `compat.biome` | 可选 `great_wall_biome` 数据包与群系掩码写入 | `OptionalTreePacks`, `GreatWallBiomeRuntime`, `GreatWallBiomeWriter`, `RouteBiomeMask` |
| `compat.c2me` | S0 调度探针的 C2ME 版本校验与适配器 | `ProbeMixinPlugin`, `C2meProbeAdapter`, `C2meTerrainEngine` |
| `compat.erdtree` | 黄金树圣域中心读取与 2600 格避让 | `SanctuaryAvoidance` |
| `compat.ftb` | FTB Quests 烽火台自定义任务注册与实现 | `FtbIntegration`, `BeaconCountTask`, `BeaconSpecificTask` |
| `compat.road` | 道路三维占地保护、实际群系停铺查询与内部保留回填组件 | `WallRoadGuard`, `RoadTypes`, `NegotiatedGateService`（内部）, `WallArchBackfill`（内部） |
| `component` | 五类实物模板、接墙相位、水门、斜坡与收口 | `ImportedWallLayout`, `ImportedWallTemplate`, `ImportedWallPorts`, `PairedWallProfile`, `Ramp`, `EndCap`, `WaterGate` |
| `config` | 配置文件读写与不可变世界参数冻结 | `GreatWallConfig` |
| `decay` | 群系材质家族解析与调色板绑定 | `PaletteResolver`, `BiomePaletteIndex` |
| `diagnostics` | 内存预算记账、编码 IO、指标与调试包 | `AllocationBudget`, `CodecIO`, `DebugService`, `DebugPayload`, `StageTrace` |
| `gameplay` | 烽火台账、点火验证、战利品与夜间驻军 | `BeaconLedger`, `IgnitionService`, `TemplateLoot`, `GarrisonController`, `GarrisonLedger`, `LoadedSiteChunks`, `SiteRuntimeIndex`, `WallSpawnerGuard` |
| `generation` | 世界生成落块、远景预览、分刻补建、展台与保护 | `WallFeature`, `WallPreviewProvider`, `WallBodyBackfill`, `ChunkPlanCompiler`, `OwnershipGuard`, `StructurePlacementGuard`, `ImportedShowcase`, `TerrainMarkers` |
| `geometry` | 定点数数学、弧长、投影、光栅化与规范编解码 | `FixedMath`, `ArcLength`, `Projection`, `CanonicalCodec`, `DeterministicHash` |
| `lifecycle` | 会话总控、建档授权、选线、预热进度与玩法装配 | `WorldServices`, `ProductionSession`, `WorldBootstrap`, `RootSearch`, `RootCorridorSurvey`, `WallRiverStartupGate`, `PrewarmProgress`, `GameplayServices` |
| `mixin` | 服务端/世界生成 Mixin 注入（含结构/群系/点火/刷怪） | `MinecraftServerProbeMixin`, `StructureStartMixin`, `ChunkGeneratorBiomeMixin`, `TorchIgnitionMixin`, `IgnitionUseMixin`, `WallSpawnerMixin` |
| `model` | 核心不可变值类型、配方规则与失败码 | `WallTypes`, `WallRecipeRules`, `WallFailure`, `PlanLease` |
| `persistence` | 权威清单、施工凭证、分段缓存与 WAL 日志 | `WorldManifest`, `ChunkEvidenceStore`, `SegmentCacheStore`, `HistoryJournal`, `HistoryIndex`, `GateLedger`, `WallWorldState` |
| `planning` | 调度器、陆地走廊、精采样、缓坡包络与局部补采 | `PlannerScheduler`, `LandCorridor`, `LandSeam`, `WallFinePlanner`, `SamplingArea`, `WindowHeightEnvelope`, `StartupCapEvidence`, `SupplementalColumnStage` |
| `terrain` | CPU 噪声/地形采样器、水文分类、地面出口裁决与区块缓存 | `CpuTerrainOracle`, `NoiseSurfaceSampler`, `OracleLane`, `HydrologyClassifier`, `GroundExitResolver`, `RealizationPlanner` |

### 客户端包（`src/client/java/local/plaincraft/greatwall/client/`）

| 包 / 类 | 职责 |
| --- | --- |
| `GreatWallClient` | 客户端入口与配置按钮失败单次告警 |
| `GreatWallLoadingProgressRenderer` | 世界加载界面“长城预热”多阶段进度卡片 |
| `config/GreatWallModMenu` & `GreatWallConfigScreen` | Mod Menu 入口与 Cloth Config 配置页面 |
| `mixin/CreateWorldConfigButtonMixin` & `GreatWallCreateWorldLayoutMixin` | 在创建世界界面动态布局“长城配置”按钮 |
| `mixin/GreatWallLoadingProgressMixin` | 在预热期间渲染进度卡并隐藏原版居中百分比 |
| `debug/GreatWallDebugClient` & `OverlayRenderer` | 3D 调试线框渲染客户端（**当前未在生产入口初始化**） |

## 关键资源路径（`src/main/resources` & `src/client/resources`）

- `data/plaincraft_great_wall/wall_templates/v2/*.nbt`：五类实物楼体 NBT 模板与 `provenance.json`
- `assets/plaincraft-great-wall/templates/*.csv`：墙体剖面与接墙参考模板（`wall_module.csv` 等）
- `data/plaincraft_great_wall/greatwall/palette_v1.json`：材质调色板表
- `data/plaincraft_great_wall/loot_table/` & `tags/`：容器战利品表与群系/方块/物品标签
- `resourcepacks/great_wall_biome/`：默认关闭的可选长城群系数据包
- `assets/plaincraft_great_wall/lang/`：`zh_cn.json` 与 `en_us.json`
