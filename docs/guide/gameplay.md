# 玩法机制详解

本文档介绍 **万里长城（PlainCraft Great Wall）** 在游戏中的建筑体系、选线规则、烽火台、战利品、驻军与超平坦展台机制。

## 1. 五种实物楼体与沿线分布

新建普通主世界使用模板配方 v4（`AUTHORED_ACCESS`）。五座楼体位于 `data/plaincraft_great_wall/wall_templates/v2/`。里程沿墙中线量取，表中给出选址前的名义位置。

| 模板标识 | 中文名称 | 尺寸 (`X × Y × Z`) | 非空气方块数 | 方块实体 / 战利品容器 | 分布规律（弧长距离） |
| --- | --- | --- | ---: | ---: | --- |
| `chenghai_tower.nbt` | **澄海楼** | `93 × 58 × 91` | `117,425` | `439` / `142` | 路线起点（`S = 0` 处端楼） |
| `gate.nbt` | **门楼** | `113 × 42 × 32` | `37,521` | `44` / `18` | 每 3,600 格中的第 1,200 和 2,400 格 |
| `enemy_tower.nbt` | **敌楼** | `71 × 39 × 27` | `19,812` | `73` / `21` | 从 300 格起约每 600 格一座，门楼左右两翼各向关口靠近 16 格 |
| `beacon.nbt` | **烽火台** | `51 × 26 × 11` | `9,253` | `23` / `4` | 从 600 格起每 1,200 格一座，含马道后总宽 22 或 23 格 |
| `corner_tower.nbt` | **角楼** | `32 × 28 × 30` | `9,119` | `52` / `25` | 每 3,600 格一座 |

- **自适应选址**。先排关口、角楼、烽火台，再以 32 格步长在前后 160 格内找能接墙的楼址。地形、水域和接墙空间可能减少最终楼数。
- **登城**。两款实物马道 `stair.csv` 和 `stair2.csv` 按烽火台编号交替使用。末级分别宽 6 格、8 格，门楼两侧各 9 格。沿原梯宽度向外每格下降半格，各列接地后停止。普通墙边留 2 格，楼台边留 4 格，入口和踏步边留 6 格。地表从楼脚向外衔接，清理时保留模板方块和玩家修改。
- **主动预生成**。装有配套 Chunky AutoGen 时，权限等级 2 的玩家可在主世界执行 `/greatwall chunky`。命令取已发布的长城群系走廊，包含楼体外扩范围，跳过已有完整区块。进度和取消分别用 `/greatwall chunky status`、`/greatwall chunky cancel`。平时按自然区块加载施工。
- **地基与门洞**：楼体按完整旋转占地最高地表计算马道高程，最低层的非空气列向下填实深层地基，保留门洞、过道与楼梯净空。

## 2. 城墙走线、缓坡与群系调色板

- **陆地优先选线**：在出生点附近的粗采样圆域内比较候选主轴，先比较沿线水面占比，再比较地形起伏（支持平原与山地）。有限长城从出生点附近向两端延伸（`WallRecipeRules.centerFiniteAxis`）；无限长城以出生点附近为起点，按前向预热窗口评分。
- **直墙与斜墙**：直线墙使用 `wall_module.csv` 配套剖面，与楼体端面按三垛一缺相位严格衔接，跨越区块边界不破相；转弯与斜行路段按切线方向旋转投影。
- **四格一级缓坡**：精采结束后对全窗运行双向高度包络（`WindowHeightEnvelope`），沿墙每 `4` 格最多抬升/下降 `1` 格；楼梯放置在低平台之上并保留下方完整地板，消除半格凹槽。
- **跨水与海洋收口**：
  - **河流、湖泊与短海湾**：采用连续实墙方案，从真实河床向上填筑地基，仅将水面作为马道净空下界（避免深水淹没马道）；必要时布置水门（`WaterGate`），并在浅滩裁切空气意图以保留自然河床。
  - **宽阔大海**。达到海洋断口条件时沿墙身直接收口。新配方的登城口集中在门楼和烽火台。
- **群系调色板（`palette_v1.json`）**：根据站点所在生物群系标签自动替换材质家族（并按 `INTACT` 等完整度表选择方块）：
  - **默认石砖系（`STONE`）**：安山岩地基、圆石/砂土芯、石砖外皮（含少量苔石砖/裂石砖）。
  - **深板岩系（`DEEPSLATE`）**：`#plaincraft_great_wall:palette_deepslate`（含 `minecraft:dark_forest`、`minecraft:deep_dark`）使用磨制深板岩、深板岩砖与磨制黑石砖垛口。
  - **砂岩系（`SANDSTONE`）**：`#plaincraft_great_wall:palette_sandstone`（含 `minecraft:desert`、`minecraft:badlands`、`minecraft:eroded_badlands`、`minecraft:wooded_badlands`）使用平滑砂岩与切制砂岩。
  - **红砂岩系（`RED_SANDSTONE`）**：`#plaincraft_great_wall:palette_red_sandstone`（含恶地群系）使用平滑红砂岩与切制红砂岩。

## 3. 烽火台点燃与进度台账

- **如何点燃**：在 **主世界（Overworld）** 中，非旁观者玩家使用 **打火石（Flint and Steel）**、**火焰弹（Fire Charge）** 或 **火把（Torch）** 点燃归属长城的、尚未点燃且未含水的站点篝火（`minecraft:campfire`）。
  - 对冒险模式或已放置火把交互，`TorchIgnitionMixin` / `IgnitionService` 会先经原版放置权限检查，点燃合法火坑且不吞掉无效操作。
  - 若玩家手动挖掘并替换过该位置的方块（被 `OwnershipMutations` 标记墓碑），该位置将不再被视为合法站点火坑。
- **台账记账**：
  - 点燃成功后，经 `BeaconLedger` 写入主世界持久化预写日志（`HistoryJournal`，`BEACON_CREDIT` 事件）。
  - 同一座烽火台即使包含多个篝火或被反复点燃，也**只计入一次**。
  - 重新加载已完成区块时，`IgnitionService.recoverLit` 会核对归属未变更且处于点燃状态的篝火并补记历史台账；`BeaconLedger` 也会为短暂 I/O 失败保留重试队列（每秒最多补记 1 台，去重执行）。
- **任务联动**：
  - 本模组目前**没有内置玩家进展界面、原版进度（Advancements）或自动邻台连烽机制**。
  - 若整合包安装了 FTB Quests，可通过自定义任务类型接入（见 [FTB Quests 集成](../integration/ftb-quests.md)），外部模组也可调用服务端 `WallBeaconApi`。

## 4. 模板容器战利品

楼体内的箱子、陷阱箱与木桶在施工落块或区块补建时，由 `TemplateLoot` 根据容器所属站点、容器序号与本地高度 `localY` 绑定原版延迟战利品表与确定性种子（不依赖区块写入顺序）：

- **高层（`localY >= 20`）**：箱子/陷阱箱/木桶均使用 `plaincraft_great_wall:chests/armory`（军械主题）。
- **低层（`localY < 20`）**：
  - 箱子 / 陷阱箱使用 `plaincraft_great_wall:chests/supplies`（补给主题）；
  - 木桶使用 `plaincraft_great_wall:chests/ordinary`（常规物品）。
- 另保留 `plaincraft_great_wall:chests/weathered` 战利品表定义。
- 战利品物品池通过 `#plaincraft_great_wall:loot/*` 物品标签配置（如 `armory_common`、`armory_rare`、`supplies_common`、`supplies_rare`、`ordinary_common`、`ordinary_rare`、`weathered_common`），方便整合包作者通过数据包扩展。
- 区块完成章中以 `TEMPLATE_LOOT_RECEIPT` 记录已初始化的容器，玩家拿空物资后重进世界不会重复刷新。

## 5. 夜间一次性驻军

`GarrisonController` 与 `GarrisonLedger` 控制敌楼等站点预留槽位上的守卫生成：

- **触发条件**（全部满足）：
  1. 处于主世界且世界时间在夜间区间（`13000 <= dayTime % 24000 < 23000`）；
  2. 难度不为和平（`Peaceful`），且游戏规则 `doMobSpawning` 为 `true`；
  3. 站点 realized 状态为 `INTACT` 或 `PARTIAL`；
  4. 存在非旁观者玩家距离该槽位脚底在 **`24` 至 `64` 格**之间；
  5. 当前全局在场驻军 + 预约中总数 `< 64`（`MAX_LIVE_AND_RESERVED`）；
  6. 槽位所在区块已加载，且脚底实际位置满足净空与可站立检查。
- **轮询与一次性语义**：
  - 每 `20` 刻轮询一次，主线程软预算 `2 ms`，单次最多检查 `8` 个槽位并最多发起 `2` 个预约。
  - 先向 `HistoryJournal` 查询该槽位是否已存在 `SLOT_CONSUMED` 记录；未消费时先预约并尝试生成实体，实体真正加入世界成功后才永久提交槽位消费记录。
  - 击杀已生成的驻军只会释放全局 `64` 的在场配额，**不会**重置该槽位——每个槽位在一个存档内永久仅消费一次。
  - 若区块加载早于玩法服务就绪，`LoadedSiteChunks` 会暂存区块并在服务激活后补登记；实体刷怪笼亦有 `WallSpawnerGuard` 校验精确三维归属。

## 6. 超平坦实物展台

当在 **超平坦（`FlatLevelSource`）** 新建主世界且未设置 `-Dgreatwall.wonderSample=false` 时：

- `ImportedShowcase` 会在出生点西侧（`spawnX - 400`, `spawnZ + 160 * ordinal`）按每刻最多 `4000` 方块的速度铺设 5 座实物楼体与各自 `24` 格直墙接缝展示区，并向 `WallRoadGuard` 发布矩形保护范围。
- 新建超平坦展台把两代敌台并排放在出生点偏移 `(-128, 96)`、`(-64, 96)`，两款马道在 `(-64, 128)`、`(-128, 128)`。另有小烽火台、转角台、小堡、殿阁、水门和长门楼可供选型。`kitset.csv` 是组合展板。
- 展台完成后写入持久化标记（`ShowcaseMarker` / `ImportedShowcaseReceipt`），再次进入该超平坦存档时不会覆盖玩家对展台所做的手动修改（如需重置可对未标记世界或配合命令使用）。

## 7. 快捷键说明

本模组**不注册任何客户端快捷键（KeyMapping）**，所有交互均通过原版方块使用、游戏内配置界面或 `/greatwall` 命令完成。
