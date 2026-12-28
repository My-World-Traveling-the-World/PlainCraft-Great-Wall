# 依赖清单

下表列出编译、测试与运行 **PlainCraft Great Wall `0.7.156-api-standardization`** 涉及的全部强依赖、契约依赖与可选软依赖。

## 运行时强依赖（`fabric.mod.json`）

| Mod ID / 组件 | 声明要求 | 来源 | 说明 |
| --- | --- | --- | --- |
| `minecraft` | `=1.21.1` | Mojang | 仅适配 1.21.1 |
| `java` | `>=21` | JDK 21 | 语言与运行时目标为 Java 21 |
| `fabricloader` | `>=0.19.3` | FabricMC | 加载器最低版本 |
| `fabric-api` | `>=0.116.14+1.21.1` | FabricMC | 使用 `AttachmentRegistry`、资源包注册、事件与指令等 |
| `roadweaver_api` | `>=1.2.0` | PlainCraft-Worldgen-API | 提供 `RiverReadinessApi`、`GreatWallReadinessRegistry`、`WorldgenPreviewApi` 等共享契约 |

## 运行时可选软依赖

| Mod ID | 参考验证版本 | 耦合方式 | 未安装时影响 |
| --- | --- | --- | --- |
| `modmenu` | `11.0.4` | `fabric.mod.json` `modmenu` 入口惰性加载 | 无模组列表配置入口（仍保留创建世界按钮或 JSON 配置） |
| `cloth-config` | `15.0.140` | 客户端 `GreatWallConfigScreen` 调用 | 无法打开图形配置界面，请改用 `config/greatwall.json` |
| `streamsreflowing` | `planContractJar` 契约 | 可选检查 + `dev.streamsreflowing.api.RiverPlanApi` | 跳过河流前置门控与河网宏观查询 |
| `roadweaver` | `2.3.1-...`（生态同系列） | 仅通过 `roadweaver_api` 间接触发 | 跳过道路就绪消费者，长城照常维护 `WallRoadGuard` |
| `ftbquests` / `ftblibrary` / `ftbteams` / `architectury` | FTB `2101.1.24` / `2101.1.31` / `2101.1.10` | `FabricLoader.isModLoaded("ftbquests")` 条件入口 | 不注册 FTB 自定义任务类型 |
| `plaincraft_erdtree_sanctuary` | `bounds_v1` | ObjectShare 读取本世界黄金树布局与快照状态，兼容旧版持久布局 | 跳过黄金树保护区 |
| `ac_nailong_1` | `bounds_v1` | ObjectShare 读取本世界圣名之城布局与快照状态，兼容旧版持久布局 | 跳过圣名之城保护区 |
| `lithostitched` | `1.8.0+beta6` | 数据包内 `lithostitched:force_placement` 注入器 | 无法启用可选的 `great_wall_biome` 专用群系身份 |
| `c2me-rewrites-chunk-system` | S0 实验限定 `0.4.0-alpha.0.27+1.21.1` | 显式开启调度探针后检查版本并注入两个 Mixin | 缺少模块时跳过探针 |

## 编译期与测试期契约依赖（`build.gradle`）

这些 JAR 仅用于编译、测试或提供跨模组签名，**不会打入最终发布的长城 JAR**：

1. **`roadweaver-api-contract-named.jar`**（来自 `plaincraft-worldgen-api`: `:api:contractJar`）— `compileOnly` & `testImplementation`
2. **`roadweaver-api-fabric-devmod.jar`**（来自 `plaincraft-worldgen-api`: `:api-fabric:devModJar`）— `modLocalRuntime`（满足开发环境与 GameTest 的 `fabric.mod.json` 依赖检查）
3. **`streams-plan-api.jar`**（来自 `streams-reflowing-src`: `planContractJar`）— `compileOnly` & `testImplementation`
4. **Mod Menu / Cloth Config**：默认从 Maven 解析（`compileOnly` 客户端源码），也支持 `-PmodMenuJar`、`-PclothConfigJar`、`-PclothMathJar` 离线传入。
5. **FTB Quests / Library / Teams / Architectury**：通过 `gradle/ftb-quests.gradle` 从 `gradle/local-inputs.json` 校验 SHA-256 并以 `modCompileOnly` / `testRuntimeOnly` 加载（详见 [构建指南](../development/building.md)）。
6. **产物输出**：本仓库提供 `interopJar` 任务生成极小的 `build/interop/plaincraft-great-wall-interop.jar`（仅含 `local/plaincraft/greatwall/api/**`），供下游模组（如 RoadWeaver、任务插件）编译期依赖。
