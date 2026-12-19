# 兼容性说明

本文档说明 **PlainCraft Great Wall** 与常见性能优化模组、世界生成/地形模组及数据包之间的交互规则与已知边界。

## 1. C2ME 与 S0 调度探针

正式生成通过注册的 `WallFeature` 落块。默认关闭 S0 探针，`ProbeMixinPlugin` 跳过 C2ME 专用注入与版本检查。其他版本的整合包兼容性仍需实测。

显式设置 `-Dgreatwall.s0.probe=true` 且安装 `c2me-rewrites-chunk-system` 时，`C2meGateMixin` 与 `C2meFeatureSkipMixin` 依赖内部任务调度和锁接口。探针只接受 `0.4.0-alpha.0.27+1.21.1`，版本不符会抛出 `Uncertified C2ME adapter version`。缺少目标模块时跳过注入。

## 2. 黄金树圣域（Golden Erdtree Sanctuary）

当检测到模组 `plaincraft_erdtree_sanctuary` 已加载时，`SanctuaryAvoidance.of(ServerLevel)` 会通过反射读取该世界持久化的圣域中心坐标 `(centerX, centerZ)`：

- **绕行半径**：固定使用 `SANCTUARY_RADIUS = 2600` 格（包含 `2000` 格核心群系圆与 `2000–2600` 格外部过渡带与外延河流）。
- **安全失败（Fail-Closed）策略**：如果该模组在场，但因为版本不兼容或数据尚未初始化导致中心坐标读取失败，长城**拒绝在无保护信息的情况下规划路线**，直接抛出 `WallFailure(FailureCode.UNSUPPORTED_ADAPTER)`，绝不静默穿透圣域。
- **代价提示**：绕行 `2600` 格禁区后，出生点附近可供长城选择的无冲突候选主轴会相应减少。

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
