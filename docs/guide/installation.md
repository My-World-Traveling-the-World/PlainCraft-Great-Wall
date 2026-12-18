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
| **Golden Erdtree Sanctuary（黄金树圣域）** | 长城自动读取圣域中心并绕行其 `2600` 格半径范围（含过渡带） | 无禁区绕行，正常选线 |
| **Lithostitched** | 配合可选内置数据包 `great_wall_biome` 将 `plaincraft_great_wall:great_wall` 群系注册进世界 | 不影响长城实体建筑生成；仅无法启用专用长城群系身份 |

## ⚠️ C2ME 严格版本要求

如果你的客户端或服务端安装了 **C2ME**（具体检测 Mod ID 为 `c2me-rewrites-chunk-system`），`ProbeMixinPlugin` 会在启动加载 Mixin 阶段**严格校验版本号**：

- **唯一允许版本**：`0.4.0-alpha.0.27+1.21.1`
- 若检测到其它版本的 `c2me-rewrites-chunk-system`，模组会立即抛出 `IllegalStateException("Uncertified C2ME adapter version: ...")` 阻止启动。
- 若未安装 C2ME，则不加载 C2ME 适配 Mixin，无此版本限制。

## 可选内置数据包：`great_wall_biome`

本模组内置了一个名为 **`plaincraft_great_wall:great_wall_biome`**（显示名称取决于语言/数据包选择界面）的数据包，激活策略为 **`NORMAL`（默认关闭，需手动启用）**。

- **为什么默认关闭**：启用该数据包会向主世界引入 `plaincraft_great_wall:great_wall` 群系（借助 Lithostitched），这会改变世界生成资源指纹；若默认开启，会导致此前未开启该包的旧存档全部因 `RECIPE_MISMATCH` 无法加载。
- **如何启用**：在“创建新世界 → 数据包（Data Packs）”界面中，将内置的 `great_wall_biome` 数据包从可用列表移至已选列表即可。
- **不启用会怎样**：完全不影响长城本体、五种楼体、烽火台、驻军和道路避让的正常生成；仅城墙下方及沿线保持原版/地形模组原有的生物群系名称。

## 安装步骤

1. 下载并安装对应版本的 Fabric Loader（`>= 0.19.3`）。
2. 将以下 `.jar` 放入游戏或服务端的 `mods/` 目录：
   - `fabric-api`（`>= 0.116.14+1.21.1`）
   - `PlainCraft-Worldgen-API`（提供 `roadweaver_api >= 1.2.0`）
   - `plaincraft-great-wall-0.7.156-api-standardization.jar`
   - （可选）`modmenu`、`cloth-config-fabric`、Streams Reflowing、RoadWeaver Remastered 等。
3. 启动游戏或服务端，首次运行会自动生成默认配置文件 `config/greatwall.json`。
