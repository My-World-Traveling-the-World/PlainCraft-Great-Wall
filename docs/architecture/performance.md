# 性能设计、并发控制与调优

为解决百万级方块/数十万地形列在大世界开局时的计算瓶颈，**PlainCraft Great Wall** 在采样、编译与游戏内落块三个层面上采取了有界并发与分帧预算策略。

## 1. 并发地形采样（`OracleLane` + `CpuTerrainOracle`）

- **去阻塞的驱动器**：早期仅靠服务端 tick 驱动采样（20 次/秒）吞吐过低；现行配置使用专用定时驱动（默认 `fineSampleDriverIntervalMs = 1 ms`），配合 `laneBatchOperations = 256` 批量推进切片任务。
- **独立共享工厂与区块复用缓存**：`CpuTerrainOracle.SharedOracleFactory` 为每个计算通道提供隔离采样游标，并在通道内维护 `chunkCacheLimit`（默认 `128` 格/区块条目，可调 `4–256`）的已烘焙地形缓存，避免横断面扫掠时对同一原版区块反复触发噪声烘焙。
- **精准足迹与唯一列去重**：
  - `WallFinePlanner` 按实际墙体窄带（普通墙半径 8 格）和五类模板旋转后的精确投影占地投递采样，而非全线铺设超宽横截面；
  - `SamplingArea` 在投递前基于扫描线合并重叠矩形，避免楼体与收口附件重采样同一列；
  - `EntranceColumns` 使用独立的 `HashMap` 覆盖检测，消除此前 `AbstractMap.containsKey` 全表扫描热点。

## 2. 分批编译与单遍凭证编码

- **流水线式编译与写盘**：`PlannerScheduler` 与编译线程在写出当前一批区块计划的同时，继续并发编译同一批次中的后续区块，并按归属顺序交付持久化；若发生取消或失败，严格等待仍在读取证据的线程退出后再归还采样窗口。
- **不可变构件摘要复用**：同一编译窗口内，相邻区块组共享同一个不可变构件（如同一座跨区块大型楼体）时，通过弱身份键只核对一次内容摘要。
- **单遍写入 `build-proof.bin`**：新写施工凭证时直接预留 52 字节头部，单遍编码正文同时流式计算长度、CRC32C 与 SHA-256 并原子替换，避免大构件（如支持最高 64 MiB 的高墙凭证）在内存中重复序列化。
- **仅追踪实体坐标**：`PublishedPlanPainter.trackOnlyEntityPositions()` 使得普通墙砖在首次施工与补建时不进入结案校验哈希集合，仅精确跟踪需写方块实体的坐标。

## 3. 游戏内非阻塞按刻补建（`WallBodyBackfill`）

进入世界后，未在区块生成阶段落块的待建区域由 `WallBodyBackfill` 在主线程安全推进：

- **仅在有玩家时主动拉取区块**：开局阶段绝不强制加载 `FULL` 区块；只有主世界存在玩家时，补建器才按限额请求加载施工区块。
- **硬限制与软预算**：
  - 每轮最多检查 `64` 个候选区块（前 64 块暂不可用时自动轮换后续任务，避免队首阻塞）；
  - 同时持有的 `BACKFILL_TICKET` 上限 `8` 个（请求超时 `90 s` 自动释放票据）；
  - 单份计划每 tick 最多访问 `512` 个体素，体素循环之间检查 **`4 ms` 软预算（`DRAIN_BUDGET_NANOS`）**，超出即暂停游标并在后续 tick 续建；
  - 无工作时每 `10` tick 节流轮询一次，减少空转。

> [!NOTE]
> `4 ms` 预算仅约束体素扫描与落块循环本身；单次原版方块实体安装、光照计算或大量邻居更新仍可能使个别 tick 耗时高于 4 ms（W25 持续观测项）。

## 4. 可选 JVM 性能诊断开关

排查性能或联调问题时，可在客户端/服务端启动参数中开启以下只读诊断属性（默认全部关闭，不影响几何与存档）：

| JVM 参数 | 说明 |
| --- | --- |
| `-Dgreatwall.backfillTimings=on` | 输出游戏内补建切片耗时（`WALL_BACKFILL_SLICE`）。 |
| `-Dgreatwall.backfillPeakTimings=on` | 仅在刷新单个世界补建回调耗时峰值时输出 `WALL_BACKFILL_TICK_PEAK`。 |
| `-Dplaincraft.structureScanOverlap=true` | 记录长城在走廊扫描中解析到的原生结构起点，用于与道路模组同种子对照重叠率。 |
| `-Dplaincraft.structureScanTailTrace=true` | 记录结构扫描最后约 1% 尾段的墙钟耗时。 |
| `-Dgreatwall.wonderSample=false` | 禁用超平坦新建世界时的实物展台自动生成。 |
