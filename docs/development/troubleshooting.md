# 故障排查指南

## 一、构建期问题

### 1. `缺云游四海世界生成 API` 或 `缺河流状态契约`

- **原因**：`build.gradle` 要求先在同级仓库生成契约 JAR。
- **解决**：按照 [构建指南](building.md) 先在 `plaincraft-worldgen-api` 执行 `:api:contractJar :api-fabric:devModJar`，并在 `streams-reflowing-src` 执行 `planContractJar`，或传入 `-PworldgenApiProjectDir` / `-PstreamsPlanApiJar`。

### 2. `Optional S3 quest ABI '...' is missing`

- **原因**：`gradle/ftb-quests.gradle` 读取 `gradle/local-inputs.json` 中记录的本机文件路径，但当前机器该路径下无对应 FTB JAR。
- **解决**：更新 `gradle/local-inputs.json` 中 `ftbquests`、`ftblibrary`、`ftbteams`、`architectury` 的本地文件路径为本机实际路径（且 SHA-256 须与 `verification-metadata.xml` 一致）。

### 3. Loom 派生包内容校验失败

先查看报错中的坐标、文件名和摘要。映射错误在配置阶段出现，其他派生包在对应类路径解析时检查。单纯重封装已由内容校验处理。若内容摘要变化，核对原包、映射、访问扩展和前置契约版本，比较归档内变动的文件后再决定是否更新基线。详见[构建指南](building.md)。

---

## 二、启动与加载期问题

### `配套墙缺少终态列证据` 与道路 `WALL_FAILED`

2026 年 12 月 23 日现场确认，转角正式投影会读取窄采样带之外的列。第 `1` 段、第 `61` 单元漏采六列，`113` 个归属区块共享该单元，因此出现大量相同坐标的错误。W34 在正式编译前按共用的实际墙体足迹补采，再重新判定地基与净空。

查看 `WALL_RIBBON_EVIDENCE_MISSING`、`PLANNING_COMPILE_CELL_FAILED`、`COMPILE_FAILURES failedCells=...` 和最终 `PLANNING_COMPILE_TRIGGERED`。单元失败数和区块失败数应分别记录。完整保护发布成功后道路才能预热，详细复核见[W34 分析](../maintenance/2026-12-23-ribbon-evidence.md)。

### 1. `IllegalStateException: Uncertified C2ME adapter version: ...`

- **原因**：启用了 S0 探针，检测到的 `c2me-rewrites-chunk-system` 版本与探针的注入点不匹配。
- **解决**：常规游戏移除启动参数 `-Dgreatwall.s0.probe=true`。复现实验时使用 `0.4.0-alpha.0.27+1.21.1`。

### 2. `EXISTING_WORLD: initialized world has no Great Wall creation token`

- **原因**：试图将长城模组加入一个已经生成过的旧原版存档。
- **解决**：长城仅支持新建世界（或在已有 `creation.json` 的长城世界续玩）。

### 3. `RECIPE_REJECTED` 或 `RECIPE_MISMATCH`

根据日志中的字段核对存档值 `saved` 与本次值 `current`，恢复建档时的配置和资源后重进。

| 字段 | 检查内容 |
| --- | --- |
| `parametersHash` | `config/greatwall.json` 的墙长、海洋收口阈值、走线权重 |
| `configHash`、`config` | 存档的规划算法、模板版本和生成配置 |
| `bounds` | 世界高度与水平边界 |
| `terrainHash` | 生效的地形、结构模板、河流规则、方块分类、群系标签、树界和地形模组 |
| `paletteHash`、`templatesHash` | 长城材质表、构件模板及配套资源 |

`20270102-wall-recipe.1` 起，客户端世界生成菜单升级时按实际生成输入核对。旧档若包含 `plaincraft-worldgen-config-menu` 的 `0.3.4-local` 至 `0.3.8-local`，完整摘要匹配时会记录 `WALL_TERRAIN_VERSION_MATCH`，并继续使用存档原有身份。旧档仅保存地形总摘要，单凭 `terrainHash` 差异无法确定具体资源。

启动按河流、长城、道路依次进行。长城拒绝配方时会记录 `ROAD_GATE_HELD`。长城校验通过、施工计划和保护发布完成后才会出现 `ROAD_GATE_OPENED success=true`。

### 4. `UNSUPPORTED_ADAPTER` 提示无法读取巨构的保护范围

日志中的 `plaincraft_erdtree_sanctuary` 或 `ac_nailong_1` 指明了发生问题的提供方。检查该模组的 `bounds_v1` 是否返回 `[中心 X, 中心 Z, 正外半径]`，注入 MCA 快照时另附第四项 `16`。提供方返回 `null` 表示本世界未启用。旧版需提供 `data(ServerLevel)`、`initialized()`、`layout()` 和布局类的 `MAX_RADIUS`，快照状态取自可选的 `snapshotInjected()`。

### 5. 预热失败（进度卡标红）或道路一直不启动

- 查看 `logs/latest.log` 中的 `[GreatWall`、`[GreatWall:S1C]` 与 `greatwall/api` 日志：
  - 若是河流前置拒绝（`phase=FAILED` / `STOPPED` / `UNREGISTERED`），进入世界后也可执行 `/greatwall status` 查看 `河流前置=...` 诊断详情；
  - 若见 `ROAD_GUARD_SEED_INCOMPLETE`，说明存档 `evidence/` 中的部分区块计划缺失或损坏，长城保护未完整发布，因而拒绝放行初始道路。

### 6. 分段规划低 CPU 空等并出现 `unexpectedly long supercover edge`

2026 年 12 月 23 日客户端曾在水文失败后持续等待。旧宽湖选线允许实际段尾偏离共享接缝，下一段仍从声明边界起步。W33 已将段尾固定回同一边界，并修正同分岸线的完整高差比较。新的水文异常日志包含两端点、弧长及遍历列数，不能仅凭界面仍显示分段规划便认为后台还在计算。

批次失败现在直接结案，结束世界加载等待，并保留道路未就绪状态。`PRODUCTION_STARTUP_COMPILE ran=false` 不再循环刷屏。新建世界使用规划算法 `13`，天然顶部从维度上沿认证，会话内共享完整准确列，配方身份同步隔离旧证据。首次认证会增加扫描工作量，结合 `surface-scanned-states`、`surface-scanned-cells` 与缓存命中分析实际成本。已冻结旧配方的测试存档继续保留证据，新生成验证使用新建世界。

---

## 三、游戏内运行问题

### 1. `/greatwall debug view` 没有显示任何 3D 线框

- `GreatWallDebugClient` 未在 `GreatWallClient` 生产入口初始化，这是当前版本的设计/待办现状，并非配置遗漏。

### 2. `/greatwall repair gate` 提示 `GREATWALL_REPAIR_DISABLED`

- 手动门洞修复命令目前已刻意禁用，因为它仅具备预检能力而无写入消费者。请使用 `/greatwall repaint` 对周边已完成区块重排，或在新世界中重新生成。

### 3. 找不到某个刚在运行中调整完的设置是否生效

- 若在世界运行中通过配置界面修改了参数：
  - 本次世界**继续使用开局冻结快照**，不会在运行途中切换半条长城的规则；
  - 若修改了冻结参数，**下次打开该存档会触发 `RECIPE_MISMATCH`**，建议在创建新世界前调整并保持稳定。
