# 性能设计、并发控制与调优

为解决百万级方块/数十万地形列在大世界开局时的计算瓶颈，**PlainCraft Great Wall** 在采样、编译与游戏内落块三个层面上采取了有界并发与分帧预算策略。

## 1. 并发地形采样（`OracleLane` + `CpuTerrainOracle`）

- **去阻塞的驱动器**：早期仅靠服务端 tick 驱动采样（20 次/秒）吞吐过低；现行配置使用专用定时驱动（默认 `fineSampleDriverIntervalMs = 1 ms`），配合 `laneBatchOperations = 256` 批量推进切片任务。
- `CpuTerrainOracle.SharedOracleFactory` 为每个采样通道提供独立游标，并让同一冻结会话共用 `SessionCellCache`。缓存保存已完成的噪声单元高度与支撑结果，同一单元的并发请求共用一次计算，`NoiseChunk` 与 `RandomState` 继续由各通道独占。缓存默认保留 `65536` 个单元，可通过 `-Dgreatwall.samplerCacheCells=<单元数>` 调整，最小值为 `512`。
- **精准足迹与唯一列去重**：
  - `WallFinePlanner` 按实际墙体窄带（普通墙半径 8 格）和五类模板旋转后的精确投影占地投递采样，而非全线铺设超宽横截面；
  - `SamplingArea` 在投递前基于扫描线合并重叠矩形，避免楼体与收口附件重采样同一列；
  - `EntranceColumns` 使用独立的 `HashMap` 覆盖检测，消除此前 `AbstractMap.containsKey` 全表扫描热点。

## 2. 分批编译与单遍凭证编码

启动精采缓存读取和全窗高度包络通过 `StartupBackgroundWork` 使用会话现有执行器。缓存安装后才提交依赖它的采样，纯包络求解从冻结索引读取输入。关闭时拒绝新任务，等待排队及在途工作实际退出，结果安装和计划发布继续检查会话归属。长城完成并发布保护后才通知道路。

- **流水线式编译与写盘**：`PlannerScheduler` 与编译线程在写出当前一批区块计划的同时，继续并发编译同一批次中的后续区块，并按归属顺序交付持久化；若发生取消或失败，严格等待仍在读取证据的线程退出后再归还采样窗口。
- **不可变构件摘要复用**：同一编译窗口内，相邻区块组共享同一个不可变构件（如同一座跨区块大型楼体）时，通过弱身份键只核对一次内容摘要。
- **单遍写入 `build-proof.bin`**：新写施工凭证时直接预留 52 字节头部，单遍编码正文同时流式计算长度、CRC32C 与 SHA-256 并原子替换，避免大构件（如支持最高 64 MiB 的高墙凭证）在内存中重复序列化。
- **仅追踪实体坐标**：`PublishedPlanPainter.trackOnlyEntityPositions()` 使得普通墙砖在首次施工与补建时不进入结案校验哈希集合，仅精确跟踪需写方块实体的坐标。

## 3. 游戏内非阻塞按刻补建（`WallBodyBackfill`）

补建游标先在现有后台执行器构造绑定当前计划实例的 `WallPlanSupport.Prepared`，一次整理保护列、所有权和实体目标状态。准备期间保留当前阶段并让出主线程，每 512 个体素检查取消。领取结果、继续落块和结案前复核区块租约及计划身份。元数据与发布复用准备数据，实体复核只遍历实体坐标。

`BackfillHints` 也使用 `WallBodyBackfill` 的 I/O 执行器写 `backfilled.txt`。每 64 条新增记录合并为一次追加，同一存档只有一个排空任务，完工回调不再同步写盘。撤销已落盘提示会合并成一次完整快照替换。追加失败后保留内存状态，后续重试改写全量快照，避免部分追加被重复写入。切换存档或关闭时拒绝新变更、等待在途工作退出，再同步排空最后不足 64 条的尾项。读取失败时不会覆盖原文件。启用 `-Dgreatwall.backfillTimings=on` 后，`WALL_BACKFILL_HINTS_IO` 记录操作类型、条目数、字节数、排队和写入耗时。

进入世界后，未在区块生成阶段落块的待建区域由 `WallBodyBackfill` 在主线程安全推进：

- **仅在有玩家时主动拉取区块**：开局阶段绝不强制加载 `FULL` 区块；只有主世界存在玩家时，补建器才按限额请求加载施工区块。
- **硬限制与软预算**：
  - 每轮最多选择 `64` 个最近候选区块，待办扫描按预算分片并保留迭代位置，暂不可用的区块继续轮换。
  - 同时持有的 `BACKFILL_TICKET` 上限 `8` 个（请求超时 `90 s` 自动释放票据）；
  - 票据轮询、候选筛选、查块与落块共用 **`4 ms` 软预算（`DRAIN_BUDGET_NANOS`）**。单份计划每 tick 最多处理一批 `512` 个体素，预算耗尽后保留游标并在后续 tick 续建。
  - 无工作时每 `10` tick 节流轮询一次，减少空转。

> [!NOTE]
> `4 ms` 是步骤之间主动让步的软预算。单次方块实体安装、光照计算、邻居更新和完成章发布仍可能使个别 tick 超出预算，W25 继续记录整次回调峰值。

## 4. JVM 诊断与采样参数

排查性能或联调问题时，可在客户端或服务端启动参数中选择以下属性。计时和扫描日志默认关闭，缓存容量与展台开关按表中的用途生效。

| JVM 参数 | 说明 |
| --- | --- |
| `-Dgreatwall.backfillTimings=on` | 输出游戏内补建切片耗时（`WALL_BACKFILL_SLICE`）。 |
| `-Dgreatwall.backfillPeakTimings=on` | 仅在刷新单个世界补建回调耗时峰值时输出 `WALL_BACKFILL_TICK_PEAK`。 |
| `-Dgreatwall.samplerCacheCells=65536` | 同一冻结会话的噪声单元缓存容量，最小为 `512`；需结合命中、淘汰与堆内存数据调整。 |
| `-Dplaincraft.structureScanOverlap=true` | 记录长城在走廊扫描中解析到的原生结构起点，用于与道路模组同种子对照重叠率。 |
| `-Dplaincraft.structureScanTailTrace=true` | 记录结构扫描最后约 1% 尾段的墙钟耗时。 |
| `-Dgreatwall.wonderSample=false` | 禁用超平坦新建世界时的实物展台自动生成。 |
