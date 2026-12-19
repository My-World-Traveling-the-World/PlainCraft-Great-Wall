<div align="center">

# 🏯 云游四海 · 万里长城

### PlainCraft Great Wall

**沿山脊与平原蜿蜒而行的万里长城——从澄海楼出发，穿关隘、过水门、登烽火台，在动态世界生成中与水系和道路协同共存。**

[![Version](https://img.shields.io/badge/Version-0.7.156--api--standardization-blue?style=flat-square)](CHANGELOG.md)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-brightgreen?style=flat-square)](https://fabricmc.net/)
[![Fabric Loader](https://img.shields.io/badge/Fabric%20Loader-%3E%3D0.19.3-lightgrey?style=flat-square)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-21-orange?style=flat-square)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-%E6%9C%AA%E5%A3%B0%E6%98%8E-red?style=flat-square)](docs/maintenance/known-issues.md#%E8%AE%B8%E5%8F%AF%E8%AF%81%E4%B8%8E%E5%85%83%E6%95%B0%E6%8D%AE%E7%BC%BA%E5%A4%B1)
[![Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-Great-Wall?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/stargazers)
[![Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-Great-Wall?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/issues)

[文档中心](docs/README.md) · [安装指南](docs/guide/installation.md) · [快速上手](docs/guide/quick-start.md) · [联动总览](docs/integration/overview.md) · [API 参考](docs/api/README.md) · [版本更新](CHANGELOG.md) · [任务清单](TASKS.md)

</div>

---

## ✨ 功能与现状总览

> 下表严格区分已上线生产能力、部分实现能力与未接线/实验性模块，避免将内部骨架误判为线上功能。

| 状态 | 模块 | 说明 |
| --- | --- | --- |
| ✅ 已实现 | 陆地优先宏观选线 | 新建主世界在粗采样圆域内比较候选主轴，优先选择水面占比更少、地势更平缓的路线（支持平原与山地），有限长城从出生点向两侧展开；避让黄金树圣域（半径 2600 格，启用时）。 |
| ✅ 已实现 | 5 类实物楼体与配套墙 | 沿线按真实几何端口衔接 **澄海楼**（起点）、**门楼**（约每 800 格）、**敌楼 / 烽火台**（每 300 格交替）、**角楼**（约每 4000 格），支持正交与斜行城墙、4 格 1 级缓坡、河湖连续实墙与大海收口，以及按群系切换石砖 / 深板岩 / 砂岩 / 红砂岩材质。 |
| ✅ 已实现 | 烽火点燃与 WAL 台账 | 玩家使用打火石、火焰弹或火把点燃主世界未浸水的站点篝火后记入永久预写日志（`HistoryJournal`），同一台只计一次；支持断线恢复与补记。 |
| ✅ 已实现 | 模板容器战利品 | 楼体内的箱子、陷阱箱、木桶按所在楼层高度自动绑定 `armory` / `supplies` / `ordinary` 战利品表并冻结确定性种子，保留原版延迟生成。 |
| ✅ 已实现 | 夜间一次性驻军 | 夜间（`13000–23000` tick）距最近非旁观玩家 `24–64` 格、非和平难度且 `doMobSpawning=true` 时，按 20 刻轮询（2 ms 预算）在完好/微损站点槽位生成掠夺者驻军，全局在场+预留上限 64，每槽位永久仅消费一次。 |
| ✅ 已实现 | 超平坦实物展台 | 新建超平坦世界时自动在出生点附近分刻铺设 5 类实物接墙展区（`ImportedShowcase`）及参考套件，供建筑与接缝验收；重进已完工存档不会重复覆盖玩家修改。 |
| ✅ 已实现 | 严格串行跨模组联动 | 通过 `roadweaver_api`（`>=1.2.0`）订阅河流就绪、发布长城就绪与 `WallRoadApi` 占地保护、注册 `WallPreviewProvider`（`"great_wall"` 方块级远景）；合装启动严格遵循 **河流 → 长城 → 道路** 串行顺序。 |
| ✅ 已实现 | 配置界面与指令树 | 支持 `config/greatwall.json`、Mod Menu + Cloth Config 界面及创建世界界面按钮；提供 `/greatwall` 系列只读诊断、查询与重绘命令（**无任何快捷键绑定**）。 |
| ✅ 已实现 | FTB Quests 任务类型 | 安装可选依赖 `ftbquests` 时注册 `plaincraft_great_wall:beacon_count`（累计台数）与 `plaincraft_great_wall:beacon_specific`（指定台号）两种自定义任务类型，经 `WallBeaconApi` 每 20 刻轮询及登录核对。**本模组不内置任务章节或奖励配置**。 |
| 🚧 部分实现 | 无限长城远端续建（W21） | 默认开局预热窗口为 **4 段（8192 格）**；无限模式（`wallLengthBlocks = 0`）仅保证开局窗口的编译、持久化、占地发布与世界内分块补建，按玩家位置预取前方一段草稿、精采并按段持久化，**超出开局窗口的远端自动编译与发布入口尚未接入生产管线**（参见 [W21](TASKS.md#双模组复核后的待办)）。 |
| 🚧 部分实现 | 宽水域连续绕行（W22） | 370 格级湖区试样可绕岸通过，但横宽约 700 格的超大水域仍可能出现局部涉水或按海洋阈值收口，跨段转向与宽河分类仍在演进。 |
| 🧪 实验性 | 专用长城群系（`great_wall_biome`） | 内置数据包提供 `plaincraft_great_wall:great_wall` 群系身份（依赖 Lithostitched），**默认关闭（opt-in）**，需在新建世界时手动启用；启用后将改变世界配方指纹，对既有存档触发 `RECIPE_MISMATCH`。 |
| 🛤️ 道路联动 | 长城群系范围停铺 | 道路按实际群系范围保留保护缺口，范围外继续铺设。门洞自动协商已按维护者要求取消。 |
| 🏯 长城优先 | 群系范围建筑停建 | 标准结构整座包围盒碰到长城群系时停止落块。定稿后的楼高、编译及首次施工以长城优先，选线阶段仍可绕开已知村庄和建筑。代码及离线回归已更新，客户端部署进度见 [交接](HANDOFF.md)。 |
| 📋 计划中 | 客户端 3D 调试覆盖层 | `GreatWallDebugClient` 与 `OverlayRenderer` 未在 `GreatWallClient` 生产入口中初始化；`/greatwall debug view` 当前不会在标准客户端自动渲染线框。 |
| ⚠️ 已知限制 | 版本与运行边界 | C2ME 精确版本检查仅用于手动开启的 S0 调度实验；真实 WAL 进入 `DEGRADED` 状态后尚无在线自动恢复协议；仓库尚未声明 `LICENSE` 与 `fabric.mod.json` 作者信息。 |

---

## 🔗 生态联动与启动顺序

合装 **云游四海（PlainCraft）** 世界生成套件时，三模组在世界初始化阶段的启动顺序为**严格串行**，互不抢占主线程或并发写地形：

```mermaid
flowchart LR
    A["1. Streams Reflowing (河流重流)"] -->|"RiverReadinessApi 河流板块就绪"| B["2. PlainCraft Great Wall (万里长城)"]
    B -->|"GreatWallReadinessRegistry 计划发布与保护完成"| C["3. RoadWeaver Remastered (道路编织)"]
    B -.->|"WallRoadApi 与 WorldgenPreviewApi 只读查询"| C
```

- **单装可用**：长城本身不强制依赖河流或道路模组即可独立在新建主世界生成。
- **必需共享契约**：运行与编译期均需安装或提供 `roadweaver_api >= 1.2.0`（[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API/releases)）。
- **详细说明**：请参阅 [联动系统总览](docs/integration/overview.md) 与 [依赖矩阵](docs/integration/dependencies.md)。

---

## 🚀 快速开始

### 运行环境要求

| 组件 | 要求 |
| --- | --- |
| **Minecraft** | `1.21.1`（仅支持新创建的主世界，不支持对已初始化旧存档首次追加） |
| **Fabric Loader** | `>= 0.19.3` |
| **Fabric API** | `>= 0.116.14+1.21.1` |
| **前置 API** | `roadweaver_api >= 1.2.0`（云游四海世界生成 API） |
| **Java** | `21` |
| **可选界面配置** | Mod Menu + Cloth Config API（`15.0.140`） |
| **C2ME（若安装）** | 常规生成走 `WallFeature`。S0 探针要求 `0.4.0-alpha.0.27+1.21.1` |

### 安装与使用

1. 前往 [安装指南](docs/guide/installation.md) 确认必需依赖与可选模组兼容版本。
2. 在创建新世界前，可通过 Mod Menu 或创建世界界面的 **“长城配置”** 按钮调整长度（`0` 为无限，默认预热前 4 段 = 8192 格；`1–100000` 为有限长）、海洋收口阈值与地形权重（详见 [配置说明](docs/guide/configuration.md)）。
3. 创建新世界时，加载界面会显示长城预热进度卡片（① 粗采样与选线 → ② 结构扫描 / 精采 / 分段规划 / 编译发布 / 确认保护）。**进度 100% 仅表示区块施工计划与道路占地保护已完整发布**，进入世界后由游戏内补建按刻落块。
4. 遇到问题请先查看 [常见问题](docs/guide/faq.md) 与 [已知问题](docs/maintenance/known-issues.md)。

---

## 📚 文档导航

完整中文文档位于 [`docs/`](docs/README.md)：

- **玩家与服主指南**：[安装](docs/guide/installation.md) · [快速上手](docs/guide/quick-start.md) · [玩法机制](docs/guide/gameplay.md) · [配置参考](docs/guide/configuration.md) · [命令手册](docs/guide/commands.md) · [FAQ](docs/guide/faq.md)
- **模组联动**：[联动总览](docs/integration/overview.md) · [依赖清单](docs/integration/dependencies.md) · [兼容性矩阵](docs/integration/compatibility.md) · [世界生成与群系](docs/integration/world-generation.md) · [FTB Quests 集成](docs/integration/ftb-quests.md)
- **开发者 API**：[API 概览](docs/api/README.md) · [接入指南](docs/api/getting-started.md) · [接口参考](docs/api/reference.md) · [调用示例](docs/api/examples.md)
- **内部架构**：[架构总览](docs/architecture/overview.md) · [生命周期](docs/architecture/lifecycle.md) · [数据流](docs/architecture/data-flow.md) · [持久化与 WAL](docs/architecture/persistence.md) · [性能与并发](docs/architecture/performance.md)
- **构建与维护**：[构建环境](docs/development/building.md) · [测试体系](docs/development/testing.md) · [源码结构](docs/development/code-structure.md) · [故障排查](docs/development/troubleshooting.md) · [路线图](docs/maintenance/roadmap.md) · [已知问题](docs/maintenance/known-issues.md)

---

## 🤝 参与贡献与安全

- 贡献流程与开发约束见 [CONTRIBUTING.md](CONTRIBUTING.md)
- 安全漏洞与存档完整性问题反馈见 [SECURITY.md](SECURITY.md)
- 历史交接与当前任务追踪见 [HANDOFF.md](HANDOFF.md) 与 [TASKS.md](TASKS.md)
- **许可证说明**：截至 `0.7.156-api-standardization`，本仓库尚未包含 `LICENSE` 文件，`fabric.mod.json` 亦未声明 `authors` / `license` 字段；源码与构建产物的再分发前请先与仓库维护者确认授权范围。
---

## 🧩 云游四海生态

本项目属于 **[云游四海（PlainCraft）](https://github.com/My-World-Traveling-the-World)** Minecraft 1.21.1 Fabric 开源模组生态：

- 🌏 **[云游四海组织主页](https://github.com/My-World-Traveling-the-World)** — 全生态 44 个公开模组/组件索引与世界生成架构总览
- 🔌 **[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)** — 公共世界生成与负载协同前置契约（`roadweaver_api`）
- 🌊 **[Streams-Reflowing](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)** → 🏯 **[PlainCraft-Great-Wall](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)** → 🛤️ **[Roadweaver-Remastered](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered)** — 主世界严格串行生成核心三部曲
