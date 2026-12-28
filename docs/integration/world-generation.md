# 世界生成、结构保护与群系

本文档说明 **PlainCraft Great Wall** 如何接入 Minecraft 1.21.1 原版世界生成管线，以及结构避让与可选群系数据包的工作原理。

## 1. `WallFeature` 落块机制

- **注册位置**：`WallFeatureRegistry` 注册 `WallFeature`（配置位于 `data/plaincraft_great_wall/worldgen/configured_feature/wall_feature.json` 与 `placed_feature/wall_feature_placed.json`）。
- **只读预编译计划**：与传统在 `Feature.place()` 内现算地形的做法不同，`WallFeature.place()` **只在主世界执行**，且直接按区块坐标 `(cx, cz)` 从 `WallWorldgenPlanCache` 读取开局已编译发布的 `ChunkWritePlan`：
  - 不读取邻近区块、不创建阻塞 Future。
  - 若该区块已带有完整完成章（`TerrainMarkers.PRODUCTION.complete() == true` 且 `planHash` 一致），则**跳过写方块**（保护玩家修改），仅重新向 `WallRoadGuard` 补标记列并通知 `WorldServices.onWallChunkReady`。
  - 若材料解析等原因造成漏建，`enqueueUnfinished()` 登记区块归属，区块实际加载后按刻补建。普通主世界只在已加载区块中选取补建候选，卸载即退出候选，重入时按计划哈希和区块完成章复核。
- **实体与光照**：落块时更新高度图（`WORLD_SURFACE_WG`、`OCEAN_FLOOR_WG`、`MOTION_BLOCKING_NO_LEAVES`），标记后处理方块（如悬挂灯笼、楼梯连接等），安装方块实体（箱子延迟战利品、篝火等）并写入永久 `TerrainMarkers.PRODUCTION` 与 `TerrainMarkers.OWNERSHIP` 附件。

## 2. 长城优先覆盖与后生成结构拦截

根选址采用 `RootStructureScreen.replacingOrdinaryBuildings()`，走廊规划安装空的普通结构障碍索引。原生建筑的包围盒、地下结构引用和普通模组建筑不会否决主轴、分段或楼址。历史原生结构扫描器仅保留在测试源集，不再随正式包发布。黄金树圣域和圣名之城按实际布局分别检查主轴及备选方向。

定高使用原始噪声地形和完整足迹的自然支撑。采样器采用零结构地形适配，不能读取已有屋顶作为地面。落块按已冻结 `ChunkWritePlan` 的坐标覆盖实际施工体积，即使原建筑高于马道也不会临时抬墙。自然山包、坡地和河床继续参与定高与地基计算。

`StructureStartMixin` 在标准结构放置入口调用 `StructurePlacementGuard`。后生成建筑整座包围盒命中已发布长城群系带时停止落块，范围沿用四格涂写边界和 64 格扩边。已编译施工列的 16 格守卫覆盖早期发布阶段。独立 `Feature` 建筑与群系带边缘的真实覆盖继续由 R7 验证。

W50 补齐已经落地建筑的整座清理。`WholeStructureRemoval` 按注册身份与起点坐标追踪完整结构，保护发布后核对已加载区块的结构和引用，未加载起点从磁盘异步读取构件盒。清理记录保存在世界的 `greatwall_removed_structures` SavedData，尚未加载的建筑部分以后加载时续办。

清理按实际构件列恢复天然噪声地形和水体，并向下清掉构件基础。构件间的空地和已经施工的长城归属体素予以保留。天然列在后台准备，服务端以 2 毫秒软预算推进实际清理，不强制加载远处区块。取消、清理完成及重试分别记录 `WALL_STRUCTURE_CANCELLED`、`WALL_STRUCTURE_REMOVED` 和 `WALL_STRUCTURE_CLEANUP_RETRY`。构件占地原有的园艺与表层装饰也可能一并移除。

拆除和选线共用冻结的双巨构布局，结构整盒碰到任一保护圆或快照注入区块时保留完整。天然墙高证据不读取屋顶或清理后的世界高度图。标准结构生成链以外直接写方块的建筑，需要对应模组提供整座范围才能执行同样的清理。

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
