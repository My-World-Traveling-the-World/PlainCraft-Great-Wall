# 数据流与生成管线

本文档按执行顺序梳理 **PlainCraft Great Wall** 从零计算一条长城并落地到方块世界的完整数据流。

```mermaid
flowchart TD
    A["1. 宏观粗采样 (MacroLandSurvey / RootCorridorSurvey)"] --> B["2. 端点与主轴选线 (RootSearch)"]
    B --> D["4. 分段规划与水文选址 (LandCorridor / SiteScheduler)"]
    D --> E["5. 占地精采 (WallFinePlanner + OracleLane)"]
    E --> F["6. 全窗缓坡包络 (WindowHeightEnvelope)"]
    F --> G["7. 端面/收口预检与局部补采 (StartupCapEvidence / SupplementalColumnStage)"]
    G --> H["8. 分块编译与写盘 (PlanningChunkCompiler / ChunkPlanCompiler)"]
    H --> I["9. 完整性校验与保护发布 (StartupPlanWindow / WallRoadGuard)"]
    I --> J1["10a. 世界生成落块 (WallFeature)"]
    I --> J2["10b. 进世界按刻补建 (WallBodyBackfill)"]
```

## 阶段拆解

### 阶段 1–2：宏观选线与端点验证（`ROOT_SEARCH`）

1. **计算调查窗口（`RootAxisWindow`）**：
   - 有限长城：围绕出生点向两端各展开半墙长（受限于世界边界），调查圆涵盖候选中点偏移后的两端。
   - 无限长城：从实际起点仅评估前向开局预热窗口（向上取整到 `2048` 格整段，默认 `4` 段 = `8192` 格）。
2. **粗采样与主轴评分**：
   - 在 `49 × 49` 粗采样网格上利用原始生物群系与 `MacroRiverWater` 评估各方向候选轴；
   - 优先比较沿线水面占比，再比较坡度、转向、累计坡度与偏离中轴权重；
   - 同时检查出生点保护区、黄金树圣域（2,600 格）、圣名之城（1,024 格）及**澄海楼实际旋转后占地的自然地形支撑**。
   - 结果按 `root-axis-endpoint-v6` 缓存键记录。

### 阶段 3–4：普通建筑覆盖规则与分段规划（`PREWARM`）

1. **普通建筑规则**：根选址不加载普通结构候选，安装空的 `StructureObstacleIndex` 后开放规划。原生建筑允许被覆盖，已有屋顶不参与自然地形定高。
2. **分段规划（每段 `2048` 格）**：
   - `LandCorridor` 沿真实水面与两翼寻找干地岸线，`LandSeam` 协调相邻段界；
   - `HydrologyClassifier` 区分普通河湖（连续实墙 + 河床填筑）与达到 `oceanBreakLengthBlocks` 的连续海洋（触发收口）；
   - `SiteScheduler` 安排澄海楼、门楼、敌楼、烽火台与角楼的位置，支持前后 `±192` 格寻址避水避障；
   - 第 `0` 段等几何就绪后即刻通知精采样阶段消费，无需等全部段规划完毕才开始采样。

### 阶段 5：墙线与楼体占地精采（`FINE_SAMPLE`）

- `SamplingArea` 使用扫描线与区间覆盖树计算完整窗口的**唯一采样列矩形并集**（普通墙带 + 五类模板旋转足迹 + 收口附件），去重后给出准确总列数。
- `WallFinePlanner` 将切片投递至 `OracleLane`（底层为 `CpuTerrainOracle` 与 `NoiseSurfaceSampler`），逐列采样原始噪声自然地表（最高承重块上方第一格 `groundTopY`）与水面状态，并由 `FineSamplePersistence` 暂存实测结果。

### 阶段 6–7：全窗缓坡与收口补采（`COMPILE` 前半程）

1. **全窗校验（`StartupPlanWindow`）**：在进入缓坡前校验窗口段数、连续段号与世界配方身份，防止缺失分段被误判通过。
2. **缓坡高程求解（`WindowHeightEnvelope`）**：双向线性传播高度包络，确保沿墙满足 **4 格最多升/降 1 格** 且跨段楼台高程一致平滑。
3. **收口与门楼预检（`StartupCapEvidence`）**：
   - 提前校验自然地面出口（拒绝水中或超过 32 格能力的无效出口，避免先构造再废弃主体）；
   - 若因自然地形或收口实现约束新增断点，由 `SupplementalColumnStage` 仅针对收口候选占地局部补采缺失列，稳定后合并写入 `FineSamplePersistence`。

### 阶段 8–9：并发分块编译、写盘与保护发布（`COMPILE` 后半程 & `DONE`）

- `PlanningChunkCompiler` 与 `ChunkPlanCompiler` 将线段、模板体素（`ImportedGateBody` / `ImportedTowerBody` / `PairedWallProfile`）、群系调色板（`PaletteResolver`）、楼梯斜坡（`Ramp`）与战利品/刷怪槽位编译为按区块分组的 `ChunkWritePlan`。
- 同一批次后续区块可并发编译，同时由写入线程按归属顺序将区块计划与证明（`ChunkWritePlan` / `build-proof.bin`）全字段流式压缩并计算 CRC32C 与 SHA-256 后原子写入 `ChunkEvidenceStore`。
- 取证区块与潜在写入区块分别枚举，收口、楼体、地基、实体和流体任务仍完整保留。远段更新凭已读版本摘要修订权威计划，原子提交后才发布。
- 全部区块落盘后，`StartupRoadProtection` 通过 `WallRoadRecovery` 核对并填充 `WallRoadGuard` 列掩码，将编译墙列已有的最小和最大 Y 一并登记到 `StructurePlacementGuard`，保留水平 16 格余量，最后标记 `PrewarmProgress.finish(true)` 放行道路。

群系查询合并仍有施工租约的有效窗口。外扩 64 格涉及的区块即使没有墙体计划，也能取得查询掩码。本块空计划不会遮住相邻窗口，替换和最后释放会撤回派生缓存。道路继续在整个水平群系范围内停铺。

普通建筑是否整座取消，按真实构件与墙列三维范围或实际群系数组相交判断。构件之间的空地不由总包围盒填满，地下独立结构也不会仅凭水平投影被取消。群系涂写与查询都使用原生四格单元，结构查询直接读取已保存群系，避免墙体改变高度图后重算出不同范围。

### 阶段 10：落块与补建

- **新生成区块**：`WallFeature.place()` 直接从缓存取 `ChunkWritePlan` 写入方块、更新高度图与标记后处理。
- **先于计划生成的区块（如出生点附近）**：`WallBodyBackfill` 在主世界有玩家在线时，按 `4 ms` 软预算与并发 ticket 上限增量落块并写入完成章 `TerrainMarkers.PRODUCTION`。
- 已加载的外圈区块通过 `BiomeRefreshQueue` 分刻补刷群系，窗口换版后重新核对，卸载实例停止处理。真正发生涂写时同步客户端群系并通知整座结构清理服务复核。
