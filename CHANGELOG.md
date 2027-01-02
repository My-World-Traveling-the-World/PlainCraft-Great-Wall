# 万里长城 · 更新记录

## 2027-01-02 · 0.7.162

- `20270102-wall-recipe.1` 修复客户端世界生成菜单版本变动引发的配方误拒。已计入菜单 `0.3.4-local` 至 `0.3.8-local` 的旧档按完整地形摘要核对，匹配后沿用原有清单及施工证据。
- 重进和数据包重载的 `RECIPE_REJECTED` 列出边界、地形、调色板及模板中实际变化的字段。生成参数和配置摘要也各自报告差异。

## 2027-01-01 · 0.7.162

- `20270101-wall-memory.3` 把区块内的归属坐标压成按高度分组的位表，按实际施工使用的精采列保存缓存。修复单线程磁盘队列关闭互等、启动中止后空转和越界命令遗留的计划请求。超平坦展台先发布占地，再由进服后的刻更新完成落块。
- `20270101-wall-memory.2` 减少旧档施工计划读取时的重复字符串、方块状态和归属对象分配。启动等待与每刻检查直接读取预热状态。
- 内存修订 `20270101-wall-memory.1` 压缩回读和新发布的施工计划。按区块共享方块属性、构件归属和施工凭据，缓存按容量及区块数淘汰。老存档可直接继续施工。
- 关城券洞下方的保护区可与上方单层踏步共存，敌楼天然转身平台保留两格通行净空，避免保护区与楼梯错层时误截整列续阶。

## 2027-01-01 · 0.7.161

- 实物楼体按实际底板、楼梯和最终方块检查施工列，关城外框内的空地缺列时仍可保留楼体。
- 地面出口优先使用证据齐全的路径，同时核对脚下支撑和两格净空。普通施工跳过仅由出口预检消费的搜索和全窗摘要计算。

## 2027-01-01 · 0.7.160

- 中心接点受阻时可沿同一端面使用九格宽马道的外侧通路。局部修复和重新排坡共用这条规则。
- 实物墙预检按施工覆盖的列核对地形。平路保留两格净空，台阶、边墙和垛口按各自的实际高度检查保护范围。
- 没有外部结构保护盒时跳过分桶建索引。重排坡度时复用已检查的保护范围，避免台阶抬高后碰到上方结构。

## 2027-01-01 · 0.7.159

- 马道允许在同一端面横向换道。单个采样点的高度差交给最终方块检查，避免提前中断可修复的墙段。
- 修正逆投影高度与弧长取整不一致导致的错阶。局部修补后仍有高差的区间会在原有墙顶范围内重新找路和排坡。
- 河流就绪后才启动长城，长城施工计划及占地保护完整发布后才通知初始道路开工。

## 2026-12-30 · 模板 v11

- 新生成的楼台采用 v11。军驿院增加四处驿递与修具陈设，澄海楼新增舆图案，烽火台新增备炬台。三处楼体合计补入 116 格。
- 彩色图鉴更新单栋、剖面和整墙。STL 继续展示 v10 的外形。[陈设导览](docs/guide/gameplay.md)

## 2026-12-29 · 模板 v10

- 军驿院两侧各增一跑带灯下墙梯，28 级到院坪。细化北堂、两厢、两棚和门楼的角檐、脊饰与梁头。
- 在整墙与单栋外观增加抬升切换。军驿院可分别查看两翼灯梯和南门补阶。

> 本系列完整构建号后缀为 `-api-standardization`。日期对应版本提交或本地构建记录，发布与下载状态以实际发布页为准。

## 2026-12-29 · 模板 v9

- 新世界增加军驿院和四处驻军、四只补给木桶，院门逐列补阶。沿用旧世界的楼体排布与建档摘要。
- 群系补充包增加 `plaincraft_great_wall:post_house`。根目录[离线图鉴](index.html)合并整墙、单栋、接地与陈设对照。

## 0.7.156 开发版 · 2026-12-28

- 新建世界采用算法 19。遇到高崖优先沿等高线绕行，利用已有地形取样识别窄脊，找不到合适绕行路线时接坡翻越。优化接缝选址和水关、临海台的分批取样。
- 修复有限墙末段过短时临海台缺失的问题。两段可共用进墙端，楼台按楼心高度接墙。
- 远段改高或撤楼后，清理地表带以外的旧楼体到访群系。
- 新建主世界启用楼体配方 v5。原五座楼台和登城马道二之外，新增关城、小型敌台、水关、直通堡楼、临海收尾台、驻军营寨、小型铺房和独立烽燧。
- 14 类建筑各有独立到访群系，共 58 个驻军点。箱桶按楼层与类型抽取补给、军械和日用品，额外可抽矿物、附魔书和已加载模组中的珍品。
- 关城门洞留空，入口台阶随地面逐列延伸，楼基按底层材质下填。长城通过已探明水底的水段时保留三孔水关，普通墙身填至水底。
- 增加 [GitHub 整墙模型](docs/gallery/great-wall.stl) 和 [离线三维图鉴](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall/raw/refs/heads/main/index.html)。
- 烽火台统一接八格宽的马道，门楼保留原有双侧踏步。
- 修正正式门楼外侧的孤石与内侧墙根缺口。楼台之间按原墙体的四列循环砌筑。
- 超平坦展示十三处正式楼台，马道并入烽火台展位。移除旧参考展台、独立门楼及其专用的 `/greatwall lowergate` 命令。

## 0.7.156 开发版 · 2026-12-18

- **选线与开局预热**：新世界可沿平原或山地选线；有限长城的调查范围覆盖候选中点偏移后的两端，减少把远端陆地误判为水面的情况；开局选线复用截面和采样结果；区块计划按顺序交付，写盘期间可并行编译同批后续区块；接入 `LandCorridor` / `LandSeam` 沿真实水面与两翼找岸。
- **玩法与服务**：新增 `WallBeaconApi` 只读累计与指定台查询，现有 FTB 适配使用同一份主世界永久台账；修复指定台任务异步历史查询、短暂提交失败重试及重开补记；驻军改为先预约、入世确认后再永久消费槽位，加载即补登记已加载区块；修复火把点火的主世界、已加载区块和墓碑检查。
- **工程与维护**：完成 W18–W20 建档中断恢复、参数冻结与会话失效清理；优化重复规划、无效等待与轮换回填；补全核心链路中文注释。

## 0.7.155 · 2026-11-29

- 已规划完成的墙段可以直接开始占地精采，不再为同一段重复排计划。
- 结构扫描尾段缩小任务批次，进度按实际完成数显示且不会倒退；临近完成时不再显示误导性的预估秒数。

## 0.7.154 · 2026-11-29

- 开局编译相邻区块组时，同一个不可变构件只核对一次摘要。区块写入、证明、构件冲突裁决和玩家进入后才主动加载施工区块的规则不变。
- 可用 `-Dplaincraft.structureScanOverlap=true` 记录长城与道路各自完成的原生结构起点解析，用于同种子对照。

## 0.7.153 · 2026-11-29

- 新写施工凭证时边写正文边算摘要，避免提前重复编码。已存在的凭证仍严格比对；文件内容、发布后的保护与游戏内铺设规则不变。

## 0.7.152 · 2026-11-28

- 长城只在主世界有玩家时主动加载施工区块；开局仍只发布计划及道路保护。
- 减少交错区块任务的构件重复解析，按区块索引构件状态和刷怪位置；结构统计按结构集复用预检。

## 0.7.151 · 2026-11-28

- 按完整墙基地基和马道净空预检，受保护结构造成的冲突在当地收口。
- 河湖连续墙从河床下填，避免深水淹没马道；水面只约束必要净空。
- 高墙区块可保存超过 8 MiB 的施工凭证，保留完整区块和现有存档格式。

## 0.7.150 · 2026-11-28

- 按实际端楼和水网选线；修正无限墙前向预热、楼址换位及开局总进度，发布保护后再放行道路。

## 0.7.149 · 合并初采与收口补采缓存 · 2026-11-26

- 初采与收口补采复用同一会话待写批次，预检稳定后在已有 IO 执行器一次写入；保留磁盘旧列，写失败可在关闭时重试。
- 冷重开命中列不再计为新探测或追加待写缓存；补采同样从磁盘复用，几何和精度不变。
- 增加关闭与结案双向竞态、真实 IO 故障、完整预检冷重开及探测计数守卫。独立 8192 格冷重开已核 218546 列全命中；一轮关服区块卸载等待异常仍在定位，验证状态见 [HANDOFF](HANDOFF.md)。

## 0.7.148 · 无效收口免构造主体 · 2026-11-26

- 将原自然入口检查提前，拒绝水中等不合格出口时不再组装随后废弃的墙体；成功候选复用原检查结果。
- 保持四向几何、退让及保护规则；1093 项回归和恢复旧顺序的分配负控通过。

## 0.7.147 · 地形证据恢复哈希存在性查询 · 2026-11-25

- 修复只读证据封装未重写 `containsKey`，导致墙带完整性检查退回 `AbstractMap` 全表扫描的问题；保持独立快照与不可变约束。
- 精确足迹日志报告实际普通墙半径和模板附件，不再把旧 ±52 格横截面打印成现用采样带。
- `0.7.146` 整段预检对拍通过，但真实启动仍触发上述热点，未部署；最终验收以本版为准。

## 0.7.146 · 收口预检合并重叠扫描 · 2026-11-25

- 将补采前置预检合并为每段一次，按原单元实际取证范围合并输入；正式施工仍逐单元结案。保留逐单元判据用于回归对拍。
- 整段预检不额外保留成功楼体列表，不越过实际枚举终点扫描保留站表的未建尾段。
- `0.7.145` 虽通过功能回归，但独立普通世界烟测发现重复预检耗时过大，未部署。

## 0.7.145 · 实现期收口局部补采 · 2026-11-25

- 保护冲突等实现期新增缺口先按实际收口候选占地补缺失地形列，重建取证及施工区块，再正式编译；不扩大整条城墙精采宽度。
- 新区块输入即使已采过也会重新复核；补采沿用既有地形通道并独立推进，原生推进线程不执行整索引合并或正式编译。
- 保留现有宏观陆地优先选线、缓坡、长海收口及模板；高平台确实没有合规出口时仍保留拒绝原因。

## 0.7.144 · 构件证据复用与收口诊断 · 2026-11-25

- 新增 `EntranceColumns` 独立 `HashMap` 只读快照，`Input` 仅冻结一次，`GroundEntranceContract.Evidence` 复用自身快照；外部 `unmodifiableMap` 仍复制。完整构件只扫描一次占地，确实缺列时才计算全量诊断。`CAP_EMPTY` 日志带既有入口拒绝原因，不硬放行超过 32 格落地坡道。

## 0.7.143 · 模板体素远景预览 · 2026-11-25

- 新增只读冻结模板体素预览（`WallPreviewProvider`，键名 `great_wall`），保留方块状态属性和显式空气，按计划版本有界缓存（上限 64 份）；实际施工结案后通知远景消费者。需要世界生成 API 1.2.0。

## 0.7.142 · 启动分段完整性与防吞错 · 2026-11-25

- 启动发布前核对冻结窗口的段数、连续段号和世界配方身份；缺段或区块枚举失败明确报失败，防止残缺结果被标为成功。不改正常生成几何。

## 0.7.141 · 唯一采样列进度口径 · 2026-11-25

- 精采进度按完整窗口实际矩形并集计算唯一列数，不重复累加重叠楼体和收口附件；采样范围、精度与几何结果不变。路线尚未齐备时不显示虚假的总数与剩余时间。

## 当前系列（0.7.123–0.7.140）

| 版本 | 日期 | 主要变化 |
| --- | --- | --- |
| `0.7.140` | 2026-11-24 | 四格一级缓坡、跨段高度统一抬升与持久化，修复坡面半格凹槽；河湖连续实墙下填，海洋收口阈值默认 512 格并可配置；全长两端宏观陆地选线；标准结构放置按实际墙楼占地外扩 16 格保护；补齐群系中英文名称。 |
| `0.7.139` | 2026-11-24 | 减少长城开局编译时重复计算的构件和区块计划摘要，保留完整施工证据；新增可选补建单 tick 峰值诊断（`-Dgreatwall.backfillPeakTimings=on`，默认关闭）；首次施工与补建仅保留方块实体结案坐标。 |
| `0.7.138` | 2026-11-24 | 新普通世界优先沿陆地走线，楼址可前后移动，沿墙与楼体占地精采；修复斜跨浅滩时水门桥墩覆盖马道及开孔冲突导致的计划丢失；游戏内补建按块分 tick 落块，完整施工后记完工；分离玩家介绍与开发交接入口。 |
| `0.7.137` | 2026-11-23 | 改用独立世界生成 API，历史重放保留最小夹具。 |
| `0.7.136` | 2026-11-23 | 新世界生成完整马道，有限墙向出生点两端延伸，修复逐格接坡、水域收口和长城群系。 |
| `0.7.135` | 2026-11-23 | 有限长度可配置到十万格，初选复用重叠区块请求。 |
| `0.7.134` | 2026-11-23 | 长城保护范围恢复完整后才放行初始道路。 |
| `0.7.133` | 2026-11-23 | 按区块汇总占地保护位图。 |
| `0.7.132` | 2026-11-23 | 保留真实结构起点，修正避让走廊坐标。 |
| `0.7.131` | 2026-11-22 | 支持模板中的悬挂灯笼，避免失败的长城提前放行。 |
| `0.7.130` | 2026-11-22 | 精采样切片不再重走路线前缀。 |
| `0.7.129` | 2026-11-22 | 通过共享 API 发布预热终态失败。 |
| `0.7.128` | 2026-11-21 | 遇海产生的终止空段不再取消有效精采样。 |
| `0.7.127` | 2026-11-21 | 稳定预热界面的并行阶段，区分补建与失败。 |
| `0.7.126` | 2026-11-12 | 记录两个联动接口的接线结果。 |
| `0.7.125` | 2026-11-12 | 经标准接口向道路公布长城预热状态。 |
| `0.7.124` | 2026-11-12 | 从标准接口订阅河流就绪。 |
| `0.7.123` | 2026-11-12 | 登记首个 API 标准化构建编号。 |

<details>
<summary>早期构建记录（0.1.0-s0.1 – 0.7.122）</summary>

早期构建保留 Git 记录中的改动摘要。

| 版本 | 日期 | 主要变化 |
| --- | --- | --- |
| `0.7.122` | 2026-11-07 | 细采样改吃 geometry 折线，第二次进存档不再重算 4 段路线 |
| `0.7.121` | 2026-11-05 | PGW-COMPILE-RETRY 日志按状态变化降噪 + cell 缓存预算回退 65,536 |
| `0.7.120` | 2026-11-05 | cell 缓存预算 65,536 → 131,072 + 淘汰计数（查 fine 那 400 秒） |
| `0.7.119` | 2026-11-05 | 启动阶段默认并行。 |
| `0.7.118` | 2026-11-05 | backfill 计数可分 + 三处死代码/文档清理 |
| `0.7.117` | 2026-11-05 | 配置屏 chunk_cache_limit 上限 64 -> 256，与运行时钳制对齐 |
| `0.7.116` | 2026-11-05 | 加 PGW-COMPILE-RETRY 探针，定位编译前那 22 秒 |
| `0.7.115` | 2026-11-05 | 根搜索在一次提交中连续执行八批任务。 |
| `0.7.114` | 2026-11-04 | 续段异常不再静默 + surfaceNanosTotal 可见性 |
| `0.7.113` | 2026-11-04 | 修发布阻断级回归（batchNanosTotal 的 claimOwner） |
| `0.7.112` | 2026-11-04 | StageBudget 与 lane 同源 + 细采样埋点接活路径 + publishMs |
| `0.7.111` | 2026-11-04 | 调整根搜索批预算与默认预取窗口，修正 JVM 参数。 |
| `0.7.110` | 2026-11-04 | 根搜索预取扩窗 + 消掉细采样后的排队等待 |
| `0.7.109` | 2026-11-04 | 修正预热进度卡片的分母。 |
| `0.7.108` | 2026-11-03 | 终态失败立刻释放启动阶段，不再无限重试 |
| `0.7.107` | 2026-11-02 | 加载进度对应实际执行阶段。 |
| `0.7.106` | 2026-11-01 | 加入启动链和地形采样诊断。 |
| `0.7.105` | 2026-11-01 | 恢复山脊参考采样，补持久化告警并回收扫描余量。 |
| `0.7.104` | 2026-11-01 | 按方块判水，统一地面与证据锚点。 |
| `0.7.103` | 2026-11-01 | 版本 0.7.103 —— 地形口径修正（groundTopY 取第一层空气）随包发布 |
| `0.7.102` | 2026-11-01 | 修复深河谷越界、水门表与地形指纹。 |
| `0.7.101` | 2026-10-31 | 登记模板成品构建编号。 |
| `0.7.100` | 2026-10-28 | 容器兜底规则——模板里未显式指定的箱子/桶按楼层自动挂表、书架自动塞书 |
| `0.7.99` | 2026-10-28 | 门楼箱子战利品——三层主题表 + 标签化 mod 物品池 + 方块实体模板 |
| `0.7.98` | 2026-10-28 | 从纯净客户端存档重采门楼模板（+499 细节/109 光源）并修地基材质选择 |
| `0.7.97` | 2026-10-28 | 模板支持光源方块（light 用 UPDATE_ALL 写入，光立刻亮）(0.7.97) |
| `0.7.96` | 2026-10-27 | 墙起始相位 3->0，垛口缺口与门楼同相位，拼缝不再连出两个缺 |
| `0.7.95` | 2026-10-27 | 门楼模板改为存档原样（42,198 格，取消悬空薄板裁剪）(0.7.95) |
| `0.7.94` | 2026-10-27 | 同步玩家精修（云杉檐口/半砖排/材质替换/过道竖鳍删除）到门楼模板 |
| `0.7.93` | 2026-10-27 | 删掉门楼模板底部 168 格悬空散水（0.7.93） |
| `0.7.92` | 2026-10-27 | 落地层改用第一层空气(+1)、直线墙按模板直铺、门楼补齐两端缺口 |
| `0.7.91` | 2026-10-27 | 精修版门楼/城墙模板 + 直接落地 + 底板驱动地基 |
| `0.7.90` | 2026-10-27 | 独立门楼抬高3格、城墙抬高1格并入库全局底层地基 |
| `0.7.89` | 2026-10-27 | sweep diagonal wall and lower standalone gate |
| `0.7.86` | 2026-10-27 | lower standalone gate showcase by three blocks |
| `0.7.85` | 2026-10-26 | keep gate template whole and fill every footprint column with bottom material |
| `0.7.84` | 2026-10-26 | use real terrain ground and clipped guard rects |
| `0.7.83` | 2026-10-26 | connect doorway no-fill guard in clipped and standalone gates |
| `0.7.82` | 2026-10-26 | name showcase gate accounting for timeout diagnostics |
| `0.7.81` | 2026-10-25 | bottom-layer foundation and shared straight wall path |
| `0.7.80` | 2026-10-25 | root terrain demo voxels |
| `0.7.79` | 2026-10-25 | preserve gate doorway and align showcase walls |
| `0.7.78` | 2026-10-25 | add axis-aligned gate with diagonal wall approach showcase |
| `0.7.77` | 2026-10-25 | connect full gate to phase-matched wall modules |
| `0.7.76` | 2026-10-25 | contain terrain demo failures in superflat |
| `0.7.75` | 2026-10-25 | keep terrain demo columns buildable across synthetic drop |
| `0.7.74` | 2026-10-25 | include terrain demo footprint in showcase guard |
| `0.7.73` | 2026-10-25 | production-equivalent terrain demo in superflat workshop |
| `0.7.72` | 2026-10-25 | align showcase guard rectangles with current layout |
| `0.7.71` | 2026-10-25 | prevent showcase footprint overlap and add joined area |
| `0.7.70` | 2026-10-25 | add separate joined gate-wall showcase area |
| `0.7.69` | 2026-10-25 | consume per-section baseY and deep foundation columns |
| `0.7.68` | 2026-10-25 | true route order and complete cross-section grouping |
| `0.7.67` | 2026-10-25 | preserve route order for foundation planner |
| `0.7.66` | 2026-10-25 | consume per-column foundation plan in wall voxels |
| `0.7.65` | 2026-10-25 | wire foundation fill and full-footprint gate height |
| `0.7.64` | 2026-10-25 | P2 quality - natural footing, held refs, marker honesty, ignition identity |
| `0.7.63` | 2026-10-25 | P1 audit repair - guard footprint, save marker authority, player edits |
| `0.7.62` | 2026-10-25 | seal completed backfill chunks, never refill player edits |
| `0.7.61` | 2026-10-25 | persist showcase completion so re-entering a template save never restamps |
| `0.7.60` | 2026-10-24 | B-scope lifecycle, guard coverage and production metadata |
| `0.7.59` | 2026-10-24 | chunk-granular coarse guard, live restamp, seed coverage and drain self-check |
| `0.7.58` | 2026-10-24 | typed interop API (static facade + interopJar) so the road mod compiles against it |
| `0.7.57` | 2026-10-24 | remove the self-heal feature entirely - the mod never re-fills gutted voxels |
| `0.7.56` | 2026-10-24 | read-only stamp verification, self-heal off by default |
| `0.7.55` | 2026-10-24 | /greatwall restamp - reset every showcase stamp and repaint |
| `0.7.54` | 2026-10-24 | self-heal gutted voxels + /greatwall repaint to requeue finished chunks |
| `0.7.53` | 2026-10-24 | never paint at startup; seed road guard from plans and open the road gate immediately |
| `0.7.52` | 2026-10-24 | lay the 8 kit pieces one per row so they stop overlapping |
| `0.7.51` | 2026-10-24 | voxelize the split kit by conservative rasterization (no sampling holes) - 443k blocks |
| `0.7.50` | 2026-10-24 | re-voxel the split kit (subdivide big triangles, fill <=2 gaps) - 319k blocks |
| `0.7.49` | 2026-10-24 | count pieces for the showcase gate, widen rect radius for wide props |
| `0.7.48` | 2026-10-24 | publish template footprints up-front so roads avoid pieces before they are stamped |
| `0.7.47` | 2026-10-24 | hold roads until showcase stamping settles, add radius guard |
| `0.7.46` | 2026-10-24 | mark columns from the showcase stamps too, so superflat worlds exercise the road guard |
| `0.7.45` | 2026-10-24 | add /greatwall roadguard self-check for road avoidance |
| `0.7.44` | 2026-10-24 | mark wall columns in the worldgen feature path so roads avoid them everywhere |
| `0.7.43` | 2026-10-24 | track showcase stamps, drop unused 4.7MB palace.csv |
| `0.7.42` | 2026-10-24 | expose read-only road guard, mark every wall column |
| `0.7.17` | 2026-10-23 | showcase-only mode, tower template integrated |
| `0.7.14` | 2026-10-22 | gate template 145 wide, cycle-aligned seams, levelled footing |
| `0.7.1` | 2026-10-22 | match the reference walkway height; drop the extra ramps |
| `0.7.0` | 2026-10-22 | reference merlon rhythm 3+1; retire the hand-made showcase |
| `0.6.9` | 2026-10-22 | extrude the reference wall cross-section instead of approximating it |
| `0.6.8` | 2026-10-22 | wall matches the reference (11x15+3); fix floating gate stamp |
| `0.6.7` | 2026-10-22 | stamp the whole reference gate into the test route |
| `0.6.6` | 2026-10-22 | keep only the two straight test routes |
| `0.6.5` | 2026-10-22 | drop the standalone gate blob, keep only the gatehouse template on the gate |
| `0.6.4` | 2026-10-22 | stamp the reference gatehouse on the gate |
| `0.6.2` | 2026-10-22 | stamp the reference gate template into the flat showcase |
| `0.6.1` | 2026-10-22 | 14-high gate opening, 8-wide stair with parapets |
| `0.6.0` | 2026-10-22 | seven-band wall section from the reference gate |
| `0.5.3` | 2026-10-22 | showcase chunk range in absolute coordinates |
| `0.5.2` | 2026-10-22 | dougong brackets and lattice windows |
| `0.5.1` | 2026-10-22 | red columns, tile eaves and ridge |
| `0.5.0` | 2026-10-22 | isolated showcase models behind spawn |
| `0.4.4` | 2026-10-22 | fort outposts and walkway ramps |
| `0.4.3` | 2026-10-22 | drop the outer ledge; parapet stays three blocks |
| `0.4.2` | 2026-10-22 | L3 gate surround and sills, L4 props, taller gatehouse roof |
| `0.4.1` | 2026-10-22 | L2 overhang plinth and coping |
| `0.4.0` | 2026-10-22 | L1 trim - plinth, belt course every six, three-wide parapets |
| `0.3.9` | 2026-10-22 | 3/3 crenels, compact 600-block showcase |
| `0.3.8` | 2026-10-22 | gate tunnel at ground level keeps the walkway continuous |
| `0.3.7` | 2026-10-22 | parapet thickness three blocks |
| `0.3.6` | 2026-10-22 | 3x3 unlit campfire clusters for the beacon quest |
| `0.3.5` | 2026-10-22 | tower stairs, interior props, pavilion columns |
| `0.3.4` | 2026-10-22 | tower upper floor and wall niches |
| `0.3.3` | 2026-10-22 | tower interior vault and stone slab floor |
| `0.3.2` | 2026-10-22 | tiled roof house and campfire beacon |
| `0.3.1` | 2026-10-22 | tower crenels, beacon fire, sea pavilion |
| `0.3.0` | 2026-10-22 | tower doorways, gate bars, beacon crenellation |
| `0.2.9` | 2026-10-22 | gatehouse, roof house, spouts, end platform and beacon tower |
| `0.2.7` | 2026-10-22 | arched gate, gatehouse, belt course; three-wide merlons |
| `0.2.6` | 2026-10-22 | three-wide merlons, closed ends, solid base course |
| `0.2.4` | 2026-10-22 | three 2000-block routes (east, north, diagonal) |
| `0.2.3` | 2026-10-22 | halve every dimension, wall included |
| `0.2.2` | 2026-10-22 | light every block and close the wall ends and gate floor |
| `0.2.1` | 2026-10-21 | keep chunk tickets until the section is painted and stop skipping unloaded chunks |
| `0.2.0` | 2026-10-21 | one continuous 320-block route again |
| `0.1.9` | 2026-10-21 | keep the gallery out of real saves |
| `0.1.8` | 2026-10-21 | flat-world gallery with five separate exhibits |
| `0.1.7` | 2026-10-21 | skip wall warm-up in a flat test world instead of crashing |
| `0.1.6` | 2026-10-21 | add tower, gate, bastion and sea platform to the sample |
| `0.1.5` | 2026-10-21 | skip the wall pipeline in a flat test world |
| `0.1.4` | 2026-10-21 | procedural Great Wall sample with real-world proportions |
| `0.1.3` | 2026-10-21 | paint only loaded chunks at startup and hand the road gate to the in-game drain |
| `0.1.2` | 2026-10-21 | bound the in-game drain, never drop a chunk, and re-prove the done ledger |
| `0.1.1` | 2026-10-21 | ticketed non-blocking chunk requests so the startup pass cannot park for ever |
| `0.1.0` | 2026-10-08 | set mod_version to 0.1.0, clearing the release gate |
| `0.1.0-s1c-preview.2` | 2026-10-06 | dedicated Great Wall biome identity, startup split, N-lane |
| `0.1.0-s1c-preview.1` | 2026-10-01 | package isolated offline wall preview without smoke shutdown |
| `0.1.0-s0.3` | 2026-09-29 | certify terrain snapshot barrier and crash recovery |
| `0.1.0-s0.2` | 2026-09-29 | certify startup pump and outside-lock planning gates |
| `0.1.0-s0.1` | 2026-09-29 | preserve S0-01 skeleton and verified offline build baseline |

</details>

构建、模板接线和验证见 [开发指南](HANDOFF.md)。
