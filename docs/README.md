# 云游四海 · 万里长城文档中心

欢迎阅读 **PlainCraft Great Wall（万里长城）** 完整中文文档。文档内容均基于当前版本 `0.7.156-api-standardization` 源码核实编写，明确区分已上线的生产能力与仍在演进/未接线的实验模块。

## 文档目录

[v8 室内陈设总览](gallery/furnishings.jpg) · [下载 v7 与 v8 室内对照图鉴](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/raw/refs/heads/main/docs/gallery/furnishings.html)

对照图鉴按实际方块位置绘制 22 处剖面。下载后用浏览器打开，可以拖动分隔线查看同一间屋子的改动。玻璃、植物和木纹用示意色表示，坐标为模板内的局部坐标。

[v5 整墙 3D 模型](gallery/great-wall.stl) · [下载 v5 离线彩色图鉴](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/raw/refs/heads/main/docs/gallery/index.html) · [14 类建筑到访条件](integration/ftb-quests.md)

### 1. 玩家与服主指南（`guide/`）

- [安装指南](guide/installation.md)：运行环境、必需依赖、可选联动模组、C2ME 实验探针的版本要求与内置数据包启用方法
- [快速上手](guide/quick-start.md)：新建世界、加载进度卡片解读与进世界后的施工补建
- [玩法机制](guide/gameplay.md) 介绍 v8 的十三种实物楼体与室内陈设、登城马道二、直墙与斜墙、群系调色板、烽火台点燃、战利品、夜间驻军和超平坦展台。
- [配置参考](guide/configuration.md)：`config/greatwall.json`、Mod Menu / 创建世界按钮、全部配置字段与配方冻结机制
- [命令手册](guide/commands.md)：`/greatwall` 全量命令树、OP 权限等级与已禁用/受限调试子命令
- [常见问题](guide/faq.md)：常见疑问、性能预期、存档兼容与故障自查

### 2. 模组联动（`integration/`）

- [联动总览](integration/overview.md)：Streams Reflowing → PlainCraft Great Wall → RoadWeaver Remastered 严格串行架构
- [依赖清单](integration/dependencies.md)：强依赖与软依赖版本矩阵
- [兼容性说明](integration/compatibility.md) 涵盖 C2ME、黄金树圣域、圣名之城、Lithostitched、Tectonic 与通用世界生成模组行为边界
- [世界生成与群系](integration/world-generation.md)：`great_wall_biome` 数据包、结构保护与世界配方指纹
- [FTB Quests 集成](integration/ftb-quests.md)：`beacon_count` 与 `beacon_specific` 自定义任务类型、NBT 字段与使用限制

### 3. 开发者 API（`api/`）

- [API 概览](api/README.md)：跨模组契约边界与包结构
- [接入指南](api/getting-started.md)：`interopJar` 编译依赖配置与运行时软依赖防护
- [接口参考](api/reference.md)：`WallBeaconApi`、`WallRoadApi` 与 SPI 注册（`GreatWallReadinessProvider`、`WallPreviewProvider`、`RoadWeaverLifecycleBridge`），以及未对外接线的 `NegotiatedGateService` / `WallArchBackfill` 说明
- [调用示例](api/examples.md)：Java 调用范例与边界处理

### 4. 内部架构（`architecture/`）

- [架构总览](architecture/overview.md)：核心子系统分层与线程模型
- [生命周期](architecture/lifecycle.md)：从服务器启动、建档授权、预热门控到关闭销毁的完整状态流
- [数据流](architecture/data-flow.md)：宏观选线 → 结构扫描 → 占地精采 → 缓坡包络 → 编译发布 → 游戏内补建
- [持久化与 WAL](architecture/persistence.md)：`manifest`、`evidence`、`cache`、`HistoryJournal` 预写日志与区块完成章
- [性能与并发](architecture/performance.md)：`OracleLane` 调度、4 ms 补建软预算、共享摘要与缓存边界

### 5. 开发、构建与维护（`development/` & `maintenance/`）

- [构建指南](development/building.md)：前置合同 JAR、离线构建、`interopJar` 与 `gradle/local-inputs.json` 移植说明
- [测试体系](development/testing.md)：JUnit 单元测试、Fabric GameTest 与独立探针工具
- [源码结构](development/code-structure.md)：主要包职责与核心类索引
- [故障排查](development/troubleshooting.md)：构建失败、依赖校验、启动卡顿与 `RECIPE_MISMATCH` 排查
- [开发路线图](maintenance/roadmap.md)：W21–W26 与联动任务 L01–L03
- [已知问题](maintenance/known-issues.md)：当前限制、未完成接线与元数据缺失汇总
- [2026-12-23 预热审查复核](maintenance/2026-12-23-prewarm-audit-review.md)收录 27 项裁决、新增生产入口反例和性能实验更正，当前 W35–W44 进度见仓库任务清单。

---

- 返回仓库首页：[README.md](../README.md)
- 历史迭代与交接：[CHANGELOG.md](../CHANGELOG.md) · [HANDOFF.md](../HANDOFF.md) · [TASKS.md](../TASKS.md)
