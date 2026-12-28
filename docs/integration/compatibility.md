# 兼容性说明

本文档说明 **PlainCraft Great Wall** 与常见性能优化模组、世界生成/地形模组及数据包之间的交互规则与已知边界。

## 1. C2ME 与 S0 调度探针

正式生成通过注册的 `WallFeature` 落块。默认关闭 S0 探针，`ProbeMixinPlugin` 跳过 C2ME 专用注入与版本检查。其他版本的整合包兼容性仍需实测。

显式设置 `-Dgreatwall.s0.probe=true` 且安装 `c2me-rewrites-chunk-system` 时，`C2meGateMixin` 与 `C2meFeatureSkipMixin` 依赖内部任务调度和锁接口。探针只接受 `0.4.0-alpha.0.27+1.21.1`，版本不符会抛出 `Uncertified C2ME adapter version`。缺少目标模块时跳过注入。

## 2. 黄金树圣域与圣名之城

主世界加载完成后，`SanctuaryAvoidance.of(ServerLevel)` 在服务端线程分别读取 `plaincraft_erdtree_sanctuary:bounds_v1` 和 `ac_nailong_1:bounds_v1`。两个 Fabric ObjectShare 提供方使用 `Function<ServerLevel, int[]>`。缺席或返回 `null` 的一方跳过。旧包缺少该入口时，长城反射读取已初始化的持久布局、`MAX_RADIUS` 和可用的 `snapshotInjected()` 标记。接口异常或数据格式损坏时，`UNSUPPORTED_ADAPTER` 指明出错的模组。

- `[中心 X, 中心 Z, 外半径]` 逐列保护闭圆。黄金树半径 2,600 格，圣名之城半径 1,024 格，均含过渡带外沿。两个范围分别判定。
- 快照启用时，第四项 `16` 追加保护 MCA 注入的整区块。每个区块取中心 `((x >> 4) * 16 + 8, (z >> 4) * 16 + 8)` 判定，中心落入闭圆时，该块的圆外角列也受保护。其余区块仍逐列判断。
- 选轴额外预留 384 格走廊、512 格侧移与 64 格安全距离。有限墙检查实际线段和两个端点，无限墙沿前向射线检查到启动预热窗之外。靠近快照边缘时逐排核对注入区块的实际边界。
- 冻结配方仍按原轴续建。生成、补建、远段修订和清障逐列保留保护区内的方块。群系保留接触保护区的整个 4×4 单元。跨界树木和相交的原生结构按整株或整座处理。

## 3. 地形与群系大修模组（Tectonic、Terralith、BOP 等）

- **配方指纹纳入**：`GenerationResourceFingerprint` 会捕获当前维度的 `ChunkGenerator`、`NoiseGeneratorSettings`、生效数据包中的 `worldgen` / `dimension` / `tags` / 结构 NBT 摘要、展开后的方块标签与生物群系标签，以及 Tectonic 配置（`config/tectonic.json`）与世界生成相关模组版本号。
- **红线约束**：长城**绝不枚举 `BiomeSource` 的私有群系实例集合**（避免触发部分地形模组或动态群系源的潜在异常或破坏契约），所有群系标签展开均只遍历注册表键值。
- **世界高度扩展（如 6000 高度补丁）**：采样器、地基与 `OwnershipGuard` 均从 `ServerLevel` 动态读取 `minBuildHeight` 与 `maxBuildHeight`，不写死原版 `-64..320`。高海拔山峰或屋顶过低时，在确认正常 `32` 格快扫触及实体内部后会退避至维度上沿重新扫描。
- **结构避让**：通过 `NativeRootStructureScreen` 与 `CorridorStructureScanner` 读取当前世界所有已配置结构集进行加权/实际占地筛查；同时通过 `StructureStartMixin` 检查整座建筑与已发布长城群系范围，命中时取消标准结构落块，实际施工列的 16 格守卫继续作为早期保护。定稿后的楼体施工采用长城优先。

## 4. 树木模组与植被防护

- **树冠与树干**：`ProductionInputs` 在世界加载时构建 `TreeBoundsCatalog`（扫描已注册的 `CONFIGURED_FEATURE`），在选线及结构/植被冲突检查时按实际占地避让，**不按模组名拒绝整张地图**。
- **`TreeFeatureMixin` / `VegetationGuard`**：在世界生成装饰阶段阻止树木或地表植被长入已冻结的长城马道与楼体内部净空。

## 5. 原生刷怪与亡灵/劫掠规则

- `NaturalSpawnMixin` 与 `WalkwaySpawnGuard` 防止普通自然刷怪在已记录的长城马道步行面（`walkwayFeet`）上刷出，避免探索时被意外偷袭或堵死窄通道。
- `WallSpawnerMixin` 与 `WallSpawnerGuard` 仅接管归属当前长城站点的刷怪笼；普通地牢、矿井或其它模组的刷怪笼不会受影响。
