# 玩法机制详解

本文档介绍 **万里长城（PlainCraft Great Wall）** 在游戏中的建筑体系、选线规则、烽火台、战利品、驻军与超平坦展台机制。

## 1. 十三种实物楼体、登城马道二与沿线分布

新建普通主世界使用模板配方 v5（`LANDMARKS`）。十三种楼体位于 `data/plaincraft_great_wall/wall_templates/v2/`，登城马道二位于 `assets/plaincraft-great-wall/templates/stair2.csv`。里程沿墙中线量取，每 3,600 格重复一轮。下表为调整地形前的位置，双箱按两格计数。[整墙三维模型](../gallery/great-wall.stl) · [彩色离线图鉴](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/raw/refs/heads/main/docs/gallery/index.html)

| 模板标识 | 中文名称 | 尺寸 (`X × Y × Z`) | 非空气方块数 | 方块实体 / 战利品容器 | 分布规律（弧长距离） |
| --- | --- | --- | ---: | ---: | --- |
| `chenghai_tower.nbt` | **澄海楼** | `93 × 58 × 91` | `117,425` | `439` / `142` | 路线起点（`S = 0` 处端楼） |
| `lodge.nbt` | **小型铺房** | `43 × 28 × 19` | `10,261` | `13` / `4` | 300 格 |
| `beacon.nbt` | **烽火台** | `51 × 26 × 11` | `9,253` | `23` / `4` | 600、1,800、3,000 格，含马道总宽 23 格 |
| `stair2.csv` | **登城马道二** | `32 × 18 × 12` | `3,113` | `0` / `0` | 随烽火台布置，共用楼位，在上层平台开三格宽入口 |
| `outpost.nbt` | **小型敌台** | `45 × 34 × 17` | `10,104` | `21` / `11` | 916 格 |
| `gate.nbt` | **门楼** | `113 × 42 × 32` | `37,522` | `44` / `18` | 1,200 格 |
| `bastion.nbt` | **直通堡楼** | `71 × 41 × 31` | `28,892` | `58` / `17` | 1,484 格 |
| `signal.nbt` | **独立烽燧** | `25 × 23 × 37` | `5,972` | `15` / `6` | 2,116 格，尺寸包含旁侧直墙 |
| `pass.nbt` | **关城** | `117 × 50 × 98` | `90,400` | `114` / `44` | 2,400 格 |
| `enemy_tower.nbt` | **敌楼** | `71 × 39 × 27` | `19,812` | `73` / `21` | 2,684 格 |
| `camp.nbt` | **驻军营寨** | `89 × 28 × 52` | `27,709` | `68` / `32` | 3,300 格 |
| `corner_tower.nbt` | **角楼** | `32 × 28 × 30` | `9,119` | `52` / `25` | 3,600 格 |
| `water.nbt` | **水关** | `83 × 33 × 21` | `16,552` | `33` / `16` | 按实际水段布置 |
| `coast.nbt` | **临海收尾台** | `47 × 34 × 29` | `17,156` | `13` / `7` | 长度允许时占据有限墙最后 47 格，单端接墙 |

- **自适应选址**。先排关口、角楼、烽火台，再以 32 格步长在前后 160 格内找能接墙的楼址。地形、水域和接墙空间可能减少最终楼数。
- **登城**。烽火台内侧的登城马道二保留 8 格净宽，两道栏墙和外侧收边跟着末级延伸。门楼两翼各宽 9 格，外侧接矮墙。敌楼北口高出地面时先接 2 × 2 转身平台，左右各有 2 格宽的楼梯，西侧在凸台前折向外。每向外一格下降半格，各列分别贴地收尾。普通墙边留 2 格，楼台边留 4 格，入口和踏步边留 6 格。
- **主动预生成**。装有配套 Chunky AutoGen 时，权限等级 2 的玩家可在主世界执行 `/greatwall chunky`。命令取已发布的长城群系走廊，包含楼体外扩范围，跳过已有完整区块。进度和取消分别用 `/greatwall chunky status`、`/greatwall chunky cancel`。平时按自然区块加载施工。
- **地基与门洞**。门楼按五格宽门洞和两翼踏步定高。关城、驻军营寨和独立烽燧按实际楼脚、通道与梯口定高，院外空地单独处理。其余楼体参考 5 × 5 天然地表的中位数，允许局部高点嵌入墙基最多 5 格。底板逐列向下延续到承重面，例如马道用圆石，角楼保留石头、磨制安山岩与凝灰岩砖的分界。石砖半砖下用石砖承重，关城门洞保留通行空间，两端按实际地面续接半格台阶。

## 2. 城墙走线、缓坡与群系调色板

- **陆地优先选线**：在出生点附近的粗采样圆域内比较候选主轴，先比较沿线水面占比，再比较地形起伏（支持平原与山地）。有限长城从出生点附近向两端延伸（`WallRecipeRules.centerFiniteAxis`）；无限长城以出生点附近为起点，按前向预热窗口评分。
- **直墙与斜墙**。楼台之间按四列循环砌墙，每三垛留一缺，跨区块接续。转弯与斜行路段按切线方向旋转投影。
- **缓坡**。精采结束后对全窗运行双向高度包络（`WindowHeightEnvelope`）。通常每 4 格变化 1 格，山地可按每 2 格变化 1 格接坡，楼体和预留的平直接墙段保持同高。
- **跨水和水关**。河、湖及宽海段有可靠水底时按水面定高，墙基和关墩向下填到承重层。每段内长度至少 12 格的连续水面按约每 960 格一座安排候选，水关沿三孔方向复查是否有贯通的水道。水关三孔净宽分别为 11、15、11 格，保留原有水体。更短的水段沿用实墙，缺少支撑证据的位置单独收口。
- **高崖**。山顶最多收掉 5 格额外填基。两侧坡度和完整墙身会限制崖脚的最低高度，因此仍有高墙的可能。选址会比较门前、梯口和两端接坡的高差。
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

| 模板内的位置 | 自动选表 | 保底与常见物资 | 额外抽取一次的概率和物品示例 |
| --- | --- | --- | --- |
| `localY >= 20` 的箱子、陷阱箱和木桶 | `plaincraft_great_wall:chests/armory` | 1～2 支箭，另抽 3～5 次制箭材料、铁粒、皮革等 | 10% · 弩、盾、铁制兵器、锁链甲、望远镜 |
| `localY < 20` 的箱子和陷阱箱 | `plaincraft_great_wall:chests/supplies` | 2～4 个面包，另抽 3～5 次熟食、果蔬、火把等 | 8% · 鞍、拴绳、指南针、金苹果 |
| `localY < 20` 的木桶 | `plaincraft_great_wall:chests/ordinary` | 1～4 根木棍，另抽 2～4 次纸、墨囊、蜡烛等 | 6% · 书与笔、钟、命名牌、绿宝石 |

楼层从模板底部起算。大型箱子的两个半箱分别初始化。表中概率指整个额外物品池，触发后按权重抽一次。三种容器都可能额外获得钻石、金锭或附魔书。附魔书使用原版 `#minecraft:on_random_loot` 随机附魔。

每个容器方块另有 **0.1%** 的机会获得一件模组珍品。概率由三张表最后一池的 `random_chance` 控制，和候选总数无关。服务器加载或重载物品标签时，从物品注册表读取第三方模组的默认品质 `RARE`、`EPIC`，合并 `#plaincraft_great_wall:loot/collectibles` 中的收藏品。每个物品 ID 只计一次，等概率抽取。候选为空时照常结算前三池。

收藏标签包含森罗玩偶 `#kaleidoscope_doll:all_dolls`、奇异饰品 `#artifacts:artifacts`、通用唱片 `#c:music_discs` 和陶片 `#minecraft:decorated_pot_sherds`。这四个来源均可缺省。刷怪蛋、管理员方块物品及 `#plaincraft_great_wall:loot/treasure_exclusions` 中的物品排除在外。任务道具、特殊凭证等可通过该排除标签移出候选。

整合包可在数据包的 `data/plaincraft_great_wall/tags/item/loot/collectibles.json` 追加收藏来源。`replace` 设为 `false`，例如以下写法分别加入一个可选标签和一件可选物品。

```json
{
  "replace": false,
  "values": [
    { "id": "#example:keepsakes", "required": false },
    { "id": "example:jade_tally", "required": false }
  ]
}
```

- 另保留 `plaincraft_great_wall:chests/weathered` 战利品表定义。
- 战利品物品池通过 `#plaincraft_great_wall:loot/*` 物品标签配置（如 `armory_common`、`armory_rare`、`supplies_common`、`supplies_rare`、`ordinary_common`、`ordinary_rare`、`weathered_common`），方便整合包作者通过数据包扩展。
- 区块完成章中以 `TEMPLATE_LOOT_RECEIPT` 记录已初始化的容器，玩家拿空物资后重进世界不会重复刷新。

## 5. 夜间一次性驻军

`wall_templates/sites.json` 记录 58 个驻军脚点和朝向。关城 14 处、营寨 9 处、直通堡楼 7 处、临海收尾台 3 处、小型敌台与水关及独立烽燧各 2 处、小型铺房 1 处。原门楼 4 处、敌楼 3 处、角楼 2 处、澄海楼 6 处、烽火台 2 处，登城马道上口另有 1 处。楼体旋转时脚点和朝向一起旋转。烽火台和马道共用站点，按不同槽位记账。到访任务使用[建筑群系 ID](../integration/ftb-quests.md)。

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

- `ImportedShowcase` 会在出生点西侧（`spawnX - 400`, `spawnZ + 160 * ordinal`）按每刻最多 `4000` 方块的速度铺设 13 座实物楼体与各自 `24` 格直墙接缝展示区，并向 `WallRoadGuard` 发布矩形保护范围。
- 登城马道二与烽火台共用展位、接墙开口和完工记录。从地面可以沿八格宽的踏步登上烽火台。
- 完整保存世界后，`ImportedShowcaseReceipt` 记录十三处展位的完工状态。重进世界时只续建未完工的展位。需要重画全部展位时使用 `/greatwall restamp`。

## 7. 快捷键说明

本模组**不注册任何客户端快捷键（KeyMapping）**，所有交互均通过原版方块使用、游戏内配置界面或 `/greatwall` 命令完成。
