# 开发者 API 概览

**PlainCraft Great Wall** 为任务模组、世界生成协作模组与远景渲染适配提供两类对外交互层：

1. **直接静态契约门面（`interopJar`）**：位于 `local.plaincraft.greatwall.api` 包，包含：
   - [`WallBeaconApi`](reference.md#wallbeaconapi)：服务端只读查询当前存档主世界的永久烽火台进度。
   - [`WallRoadApi`](reference.md#wallroadapi)：读取长城已发布的列级占地保护掩码与足迹矩形，供道路等地面生成模组避让。
2. **共享契约 SPI 注册（基于 `roadweaver_api >= 1.2.0`）**：
   - [`GreatWallReadinessProvider`](reference.md#greatwallreadinessprovider)：向 `GreatWallReadinessRegistry` 注册长城预热就绪闸门（`ownerId = "great-wall"`）。
   - [`WallPreviewProvider`](reference.md#wallpreviewprovider)：向 `WorldgenPreviewApi` 注册方块级模板预览（键名 `"great_wall"`）。
   - [`RoadWeaverLifecycleBridge`](reference.md#roadweaverlifecyclebridge)：向 `RiverReadinessApi` 订阅河流就绪信号。

> [!WARNING]
> **内部预留组件声明**：`local.plaincraft.greatwall.compat.road.NegotiatedGateService` 与 `WallArchBackfill` 存在于源码内部并通过离线/GameTest 验证，但维护者已取消门洞自动协商。当前道路通过 `WallRoadApi.biomeExcludesRoad` 查询实际群系停铺范围，实体保护继续使用三维查询接口。

## 下一步阅读

模板保护可用 biomeExcludesRoadBox 查询群系停铺范围，再用 blocksVolume 按真实列和高度复核实体占地。

- [接入指南](getting-started.md)：如何构建/引用 `interopJar` 并编写安全的软依赖隔离代码
- [接口参考](reference.md)：全部类、方法签名、返回值约定与 SPI 契约详情
- [调用示例](examples.md)：可直接参考的 Java 接入模板
