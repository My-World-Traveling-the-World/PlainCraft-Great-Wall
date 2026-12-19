# 世界生成、结构保护与群系

本文档说明 **PlainCraft Great Wall** 如何接入 Minecraft 1.21.1 原版世界生成管线，以及结构避让与可选群系数据包的工作原理。

## 1. `WallFeature` 落块机制

- **注册位置**：`WallFeatureRegistry` 注册 `WallFeature`（配置位于 `data/plaincraft_great_wall/worldgen/configured_feature/wall_feature.json` 与 `placed_feature/wall_feature_placed.json`）。
- **只读预编译计划**：与传统在 `Feature.place()` 内现算地形的做法不同，`WallFeature.place()` **只在主世界执行**，且直接按区块坐标 `(cx, cz)` 从 `WallWorldgenPlanCache` 读取开局已编译发布的 `ChunkWritePlan`：
  - 不读取邻近区块、不创建阻塞 Future。
  - 若该区块已带有完整完成章（`TerrainMarkers.PRODUCTION.complete() == true` 且 `planHash` 一致），则**跳过写方块**（保护玩家修改），仅重新向 `WallRoadGuard` 补标记列并通知 `WorldServices.onWallChunkReady`。
  - 若因维度边界或材料解析等原因未能完整落块，会将该区块加入 `WallBodyBackfill.enqueueUnfinished()` 队列，待后续在世界内按刻安全补建。
- **实体与光照**：落块时更新高度图（`WORLD_SURFACE_WG`、`OCEAN_FLOOR_WG`、`MOTION_BLOCKING_NO_LEAVES`），标记后处理方块（如悬挂灯笼、楼梯连接等），安装方块实体（箱子延迟战利品、篝火等）并写入永久 `TerrainMarkers.PRODUCTION` 与 `TerrainMarkers.OWNERSHIP` 附件。

## 2. 既有结构保护与互不侵占

长城与其它世界生成结构之间存在**双向保护**：

1. **选线与规划避让（长城避让既有结构）**：
   - **选线初筛（`NativeRootStructureScreen`）**：在候选主轴和澄海楼起点阶段就查询原生结构位置，排除直接撞上大型建筑的路线。
   - **走廊全量扫描（`CorridorStructureScanner`）**：沿选定走廊扫描相关结构边界，并在规划阶段外扩 `obstacleMarginBlocks`（默认 `8` 格，可调 `0–32` 格）。
   - **实现期收口（`StartupCapEvidence`）**：若在楼体与普通墙拼合时撞上受保护结构的包盒，会在冲突点两侧进行局部收口与补采，而不是硬穿过去。
2. **结构放置拦截（防止后生成结构覆盖长城）**：
   - `StructureStartMixin` 注入标准 `StructureStart` 放置入口，向 `StructurePlacementGuard` 核对目标结构边界。
   - 标准结构的整座包围盒命中已发布长城群系范围时停止落块，范围共用四格涂写边界和 64 格扩边。已编译施工列的 16 格守卫继续覆盖早期发布阶段。
   - 已存在建筑由长城首次施工覆盖实际计划体积。定稿后的楼体定高、附件预检和编译采用长城优先，选线阶段保留已知结构避让。独立 `Feature` 建筑生成器及群系带边缘残留列入 W27/R7 核对。

## 3. 可选群系身份：`great_wall_biome`

模组内置了一个名为 `great_wall_biome` 的数据包（`src/main/resources/resourcepacks/great_wall_biome/`），由 `OptionalTreePacks` 以 `ResourcePackActivationType.NORMAL`（默认关闭）注册。

### 工作原理

- **群系定义**：`data/plaincraft_great_wall/worldgen/biome/great_wall.json`（中文译名 `"万里长城"`），气候与特征沿用温和地表风格，不移除常规地下矿物。
- **零侵入注册**：通过 Lithostitched 的 `biome_injector`（`great_wall_registration.json`）配合自定义恒零条件密度函数 `registration_zero.json`，仅向世界注册表登记 `plaincraft_great_wall:great_wall` 群系身份，**不会通过气候噪声随机在地图其它位置生成长城群系**。
- **精准涂写（`ChunkGeneratorBiomeMixin` + `GreatWallBiomeWriter`）**：
  - 在 `ProductionSession.installBiomeRuntime()` 阶段检查当前世界注册表是否存在 `plaincraft_great_wall:great_wall`；若存在，则激活 `GreatWallBiomeRuntime`。
  - 根据最终冻结路由计算 `RouteBiomeMask`，仅在**主世界**的城墙路线覆盖带写入 `plaincraft_great_wall:great_wall` 群系（在装饰生成之前完成，使后续植被/表面规则能正确识别）。
  - 始终保持只读安全：不向未发布掩码的区块猜测结果，也不在非主世界维度生效。

### 启用与迁移注意事项

- **创建世界时启用**：在“创建新世界 → 数据包”中手动勾选 `great_wall_biome`（需同时安装 Lithostitched）。
- **不可中途开关**：`GenerationResourceFingerprint` 会捕获 `lithostitched` 与 `worldgen` 资源。创建世界后启用或关闭该数据包，都会改变世界配方指纹并在下次打开存档时触发 `RECIPE_MISMATCH`。
