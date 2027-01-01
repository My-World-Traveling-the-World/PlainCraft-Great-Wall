<div align="center">

# 🏯 云游四海 · 万里长城

### PlainCraft Great Wall

**从澄海楼出发，沿平原与低山口穿关隘、过水门、登烽火台。**

[![Version](https://img.shields.io/badge/Version-0.7.162--api--standardization-blue?style=flat-square)](CHANGELOG.md)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-brightgreen?style=flat-square)](https://fabricmc.net/)
[![Fabric Loader](https://img.shields.io/badge/Fabric%20Loader-%3E%3D0.19.3-lightgrey?style=flat-square)](https://fabricmc.net/)
[![Java](https://img.shields.io/badge/Java-21-orange?style=flat-square)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-%E6%9C%AA%E5%A3%B0%E6%98%8E-red?style=flat-square)](docs/maintenance/known-issues.md#%E8%AE%B8%E5%8F%AF%E8%AF%81%E4%B8%8E%E5%85%83%E6%95%B0%E6%8D%AE%E7%BC%BA%E5%A4%B1)
[![Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-Great-Wall?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/stargazers)
[![Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-Great-Wall?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/issues)

[文档中心](docs/README.md) · [安装指南](docs/guide/installation.md) · [快速上手](docs/guide/quick-start.md) · [联动总览](docs/integration/overview.md) · [API 参考](docs/api/README.md) · [版本更新](CHANGELOG.md) · [任务清单](TASKS.md)

</div>

## 🏯 长城营造图鉴 · v11

**[下载离线三维图鉴](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/raw/refs/heads/main/index.html)** · [在 GitHub 旋转查看整墙外形](docs/gallery/great-wall.stl) · [楼位与尺寸](docs/guide/gameplay.md) · [到访群系](docs/integration/ftb-quests.md)

用浏览器打开仓库根目录的 `index.html`，从澄海楼沿马道走到临海收尾台。整墙按模板逐格拼接，缩短了楼间直墙，材质与水面为示意。点楼名或目录缩略图可查看单栋。**14 种楼体和登城马道二**分为「关隘与通道」「楼台与城防」「烽火传讯」「驻军与补给」四组。

[![长城营造图鉴的整墙全景、分类目录和渲染精度](docs/gallery/preview.jpg)](docs/gallery/preview.jpg)

- **看细节**　拖动旋转，右键拖动平移，滚轮或双指缩放。双击聚焦，单击查方块材质和坐标。展开「剖切」可逐层查看，点「保存图片」导出当前视角的 PNG。
- **调精度**　`1:1` 按屏幕原生分辨率渲染。转动卡顿时可选 `1:2` 或 `1:3`，把画面宽高各降到一半或三分之一。三档共用同一套方块坐标和剖切高度。
- **查楼内布置**　选「内饰」查看房间，点「放回整楼」定位。在「战利品」里可点选箱桶试抽，「驻军」和「群系」分别标出 62 个驻军点的朝向和各建筑的到访范围。「陈设对照」收录了早期 13 座楼的 22 处改动。

### 🪔 六处新陈设

军驿院北堂摆着织布机，西厢医舍的药架边有水盆。换马棚里备着鞍垫，对面的修具棚里有砂轮和铁砧。登上澄海楼二层，可在北窗找到舆图案。烽火台的备炬台旁有两座可点燃的烛托。

[![军驿院、澄海楼与烽火台的陈设剖面](docs/gallery/workstations.jpg)](docs/gallery/workstations.jpg)

### 🐎 军驿院 · 沿墙换马，入院歇脚

南门后是药圃与辘轳井。西厢医舍的诊榻间隔着木屏，东厢粮房用木台垫高粮袋。北堂登记文书，南侧两间棚屋备草、修具。从墙顶走下东西两翼的灯梯，穿过侧门便是通往五座房舍的横巷。北堂的黑瓦脊两头起翘，铜色压脊与檐下挑木把主堂和两翼区分开。院内设四个驻军点和四只可搜刮的木桶。

| 军驿院全貌与西翼灯梯 | 南门接地与屋顶 |
| --- | --- |
| [![军驿院鸟瞰](docs/gallery/post-house.png)](docs/gallery/post-house.png) | [![抬升十格后的南门](docs/gallery/post-house-stairs.jpg)](docs/gallery/post-house-stairs.jpg) |
| [![沿墙下行的西翼灯梯](docs/gallery/post-house-wing.jpg)](docs/gallery/post-house-wing.jpg) | [![北堂、两厢与门楼的瓦面](docs/gallery/post-house-roof.jpg)](docs/gallery/post-house-roof.jpg) |

在「军驿院 → 接地」选择西翼或东翼，沿三格宽的灯梯走下 28 级，落差 14 格，转过侧门即可入院。选南门后切换「模拟抬升」，可比较贴地与抬高 3、6、10 格时的接阶。图鉴用平地展示落差，游戏中五列踏步各自延伸到实际地面。

---

## ✨ 功能与现状总览

墙顶马道在施工前按真实落脚点查路。中心被挡时先尝试旁侧通道，遇到高台错阶时就地校正。连续高差仍然挡路时，在同一段墙顶重新排坡，再用修好的方块验证能否走通。

| 状态 | 模块 | 说明 |
| --- | --- | --- |
| ✅ 已实现 | 陆地优先与贴地选线 | 新建主世界先用原始群系和高程比较整条轴线，再识别宽缓峰顶、陡崖和窄脊，优先沿等高线找到缓坡或低山口，确需翻越时再抬高墙基。普通缓坡按每 4 格升降 1 格，受限山地最多每 2 格升降 1 格，楼台保持水平。有限长城从出生点向两侧展开。选线和施工按实际布局避让黄金树圣域（半径 2,600 格）与圣名之城（半径 1,024 格），含地形快照注入的完整区块，支持分别安装或合装。 |
| ✅ 已实现 | 十四种楼台与登城马道二 | 沿墙约每 300 格预留一处楼位，门楼、关城和角楼每 1,200 格依次出现。烽火台内侧接八格宽的登城马道二，独立烽燧立在主墙一侧。有限墙末段较短时，临海收尾台可跨段接墙。[楼台和接墙规则](docs/guide/gameplay.md) |
| ✅ 已实现 | 烽火点燃与 WAL 台账 | 玩家使用打火石、火焰弹或火把点燃主世界未浸水的站点篝火后记入永久预写日志（`HistoryJournal`），同一台只计一次；支持断线恢复与补记。 |
| ✅ 已实现 | 模板容器战利品 | 楼体内的箱子、陷阱箱、木桶按所在楼层高度自动绑定 `armory` / `supplies` / `ordinary` 战利品表并冻结确定性种子，保留原版延迟生成。 |
| ✅ 已实现 | 夜间一次性驻军 | 夜间（`13000–23000` tick）距最近非旁观玩家 `24–64` 格、非和平难度且 `doMobSpawning=true` 时，按 20 刻轮询（2 ms 预算）在完好/微损站点槽位生成掠夺者驻军，全局在场+预留上限 64，每槽位永久仅消费一次。 |
| ✅ 已实现 | 超平坦实物展台 | 新建超平坦世界时在出生点西侧依次铺设十四座正式楼台和接墙直段。登城马道二与烽火台共用展位。 |
| ✅ 已实现 | 严格串行跨模组联动 | 通过 `roadweaver_api`（`>=1.2.0`）订阅河流就绪、发布长城就绪与 `WallRoadApi` 占地保护、注册 `WallPreviewProvider`（`"great_wall"` 方块级远景）；合装启动严格遵循 **河流 → 长城 → 道路** 串行顺序。 |
| ✅ 已实现 | 配置界面与指令树 | 支持 `config/greatwall.json`、Mod Menu 与创建世界页的原生设置入口。提供 `/greatwall` 系列只读诊断、查询与重绘命令（**无任何快捷键绑定**）。 |
| ✅ 已实现 | FTB Quests 任务类型 | 安装可选依赖 `ftbquests` 时注册 `plaincraft_great_wall:beacon_count`（累计台数）与 `plaincraft_great_wall:beacon_specific`（指定台号）两种自定义任务类型，经 `WallBeaconApi` 每 20 刻轮询及登录核对。**本模组不内置任务章节或奖励配置**。 |
| 🧪 待实机 | 无限长城远端续建（W21） | 默认开局预热 **4 段（8192 格）**。无限模式按玩家位置预取下一段，跨段定高、精采补列、编译、保护发布和补建已接通，实际远段落块和重开待验证。 |
| ✅ 已实现 | 跨水墙与水关 | 新世界优先走平原和缓坡，翻越陡山代价较高时可改走水面。默认连续海面最多跨 512 格，超出后两岸收口，对岸续建。水关按连通水面排布，384 到 512 格的水段预选两座三孔水关。墙基和关墩从水面下填至承重层。[选线与水关](docs/guide/gameplay.md) |
| 🧪 待实机 | 专用长城群系（`great_wall_biome`） | 新建世界可启用内置数据包，依赖 Lithostitched。15 类建筑各有独立群系 ID，普通墙线使用主群系。远段改高或撤楼后，旧到访区随区块刷新。[FTB 到访任务](docs/integration/ftb-quests.md) |
| 🛤️ 道路联动 | 长城群系范围停铺 | 道路按实际群系范围保留保护缺口，范围外继续铺设。门洞自动协商已按维护者要求取消。 |
| 🏯 长城优先 | 普通建筑整座取消与清理 | 标准结构整座包围盒碰到长城保护范围时停止落块，已经落地的构件分刻整座清理，未加载部分随存档续办。普通建筑不参与规划避让，墙高按天然地表确定。触及任一巨构保护区的结构整座保留。真实落块验证及部署进度见 [交接](HANDOFF.md)。 |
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
| **可选界面配置** | Mod Menu（创建世界页另有独立入口） |
| **C2ME（若安装）** | 常规生成走 `WallFeature`。S0 探针要求 `0.4.0-alpha.0.27+1.21.1` |

### 安装与使用

1. 前往 [安装指南](docs/guide/installation.md) 确认必需依赖与可选模组兼容版本。
2. 在创建新世界前，可通过 Mod Menu 或创建世界界面的 **“长城配置”** 按钮调整长度（`0` 为无限，默认预热前 4 段 = 8192 格；`1–100000` 为有限长）、海洋收口阈值与地形权重（详见 [配置说明](docs/guide/configuration.md)）。
3. 创建新世界时，长城预热卡片依次显示选址、分段和精采、收口补采、区块编译与发布的实际计数。总百分比按工序估算，**100% 表示启动窗口的区块施工计划与道路占地保护已完整发布**。普通主世界沿线的区块在自然生成时直接铺墙。已加载的漏建块按刻补齐，卸载后等下次加载复核完成章。
4. 遇到问题请先查看 [常见问题](docs/guide/faq.md) 与 [已知问题](docs/maintenance/known-issues.md)。

0.7.162 内存修订版可直接读已有施工计划。长城按区块共享重复材质、归属和凭据，减少预热后常驻内存。具体构建标记和存档回放结果见[开发交接](HANDOFF.md)。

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
