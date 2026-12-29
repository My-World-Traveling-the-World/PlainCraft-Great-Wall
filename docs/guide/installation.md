# 安装指南

本文档说明 **PlainCraft Great Wall（万里长城）`0.7.156-api-standardization`** 在客户端与专用服务器上的安装要求。

## 必需环境与强依赖

根据 `gradle.properties` 与 `src/main/resources/fabric.mod.json`，运行本模组必须满足以下条件：

| 组件 | 版本要求 | 说明 |
| --- | --- | --- |
| **Minecraft** | `= 1.21.1` | 仅支持 1.21.1 |
| **Java** | `>= 21` | 推荐 JDK 21 |
| **Fabric Loader** | `>= 0.19.3` | 客户端与服务端均需满足 |
| **Fabric API** | `>= 0.116.14+1.21.1` | 提供资源包、生命周期事件、区块附件等能力 |
| **云游四海世界生成 API** | `roadweaver_api >= 1.2.0` | 由 [PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API/releases) 提供，缺失时 Fabric Loader 将在启动阶段直接报错 |

> [!IMPORTANT]
> 本模组**仅支持新创建的世界**。如果将本模组加入一个已经初始化过原版存档的世界（`vanillaInitialized == true` 且缺少 `greatwall/manifest/creation.json`），会触发 `EXISTING_WORLD` 拒绝，不会在旧档上强制生成或破坏已有地形。

## 可选模组（软依赖）

以下模组按需安装；未安装时对应联动自动关闭或退回默认路径：

| 模组 | 用途 | 未安装时的表现 |
| --- | --- | --- |
| **Mod Menu** + **Cloth Config API**（`15.0.140`） | 提供游戏内模组列表配置入口与“创建新世界”界面配置界面 | 仍可通过直接编辑 `config/greatwall.json` 配置 |
| **Streams Reflowing（河流重流）** | 在合装时优先完成河网板块并经 `RiverReadinessApi` 通知长城启动 | 长城直接按自身启动路径开始预热 |
| **RoadWeaver Remastered（道路编织）** | 在长城预热并发布占地保护后生成道路，避免穿过墙体；也可通过 `WorldgenPreviewApi` 消费远景体素 | 长城照常独立生成并维护 `WallRoadGuard` 状态 |
| **FTB Quests**（及 FTB Library / FTB Teams / Architectury） | 注册 `beacon_count` 与 `beacon_specific` 两种自定义任务类型 | 长城自身烽火点燃与 WAL 台账正常运行，仅不注册 FTB 任务类型 |
| **Golden Erdtree Sanctuary（黄金树圣域）** | 长城避让半径 2,600 格的完整圣域及其快照注入区块 | 跳过黄金树保护区 |
| **圣名之城** | 长城避让半径 1,024 格的城区、过渡带及其快照注入区块 | 跳过圣名之城保护区 |
| **Lithostitched** | 配合可选内置数据包 `great_wall_biome` 将 `plaincraft_great_wall:great_wall` 群系注册进世界 | 不影响长城实体建筑生成；仅无法启用专用长城群系身份 |

## C2ME 与实验参数

日常安装保留默认设置即可。只有手动开启 `-Dgreatwall.s0.probe=true` 且安装 `c2me-rewrites-chunk-system` 时，调度探针才要求 `0.4.0-alpha.0.27+1.21.1`。详见[兼容性说明](../integration/compatibility.md)。

## 可选内置数据包：`great_wall_biome`

本模组内置了一个名为 **`plaincraft_great_wall:great_wall_biome`**（显示名称取决于语言/数据包选择界面）的数据包，激活策略为 **`NORMAL`（默认关闭，需手动启用）**。

- **为什么默认关闭**：启用该数据包会向主世界引入 `plaincraft_great_wall:great_wall` 群系（借助 Lithostitched），这会改变世界生成资源指纹；若默认开启，会导致此前未开启该包的旧存档全部因 `RECIPE_MISMATCH` 无法加载。
- **如何启用**：在“创建新世界 → 数据包（Data Packs）”界面中，将内置的 `great_wall_biome` 数据包从可用列表移至已选列表即可。
- **建筑到访**。内置完整包包含主群系和 15 类建筑群系。已经用 Paxi 加载主群系的整合包可叠加 `great_wall_landmarks.zip`。关闭群系功能时，墙线与建筑仍按模板生成，原地形群系继续生效。[建筑群系及补充包](../integration/ftb-quests.md)

## 安装步骤

1. 下载并安装对应版本的 Fabric Loader（`>= 0.19.3`）。
2. 将以下 `.jar` 放入游戏或服务端的 `mods/` 目录：
   - `fabric-api`（`>= 0.116.14+1.21.1`）
   - `PlainCraft-Worldgen-API`（提供 `roadweaver_api >= 1.2.0`）
   - `plaincraft-great-wall-0.7.156-api-standardization.jar`
   - （可选）`modmenu`、`cloth-config-fabric`、Streams Reflowing、RoadWeaver Remastered 等。
3. 启动游戏或服务端，首次运行会自动生成默认配置文件 `config/greatwall.json`。
