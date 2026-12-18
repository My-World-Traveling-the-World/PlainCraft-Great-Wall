# 持久化与 WAL 台账设计

**PlainCraft Great Wall** 对持久化文件执行严格的分级隔离：**权威身份/施工凭证/永久日志** 与 **可丢弃的加速缓存** 严格分开，绝不混用。

## 存档目录结构（`<world>/greatwall/`）

| 路径 | 权威性 | 管理类 | 用途与内容 |
| --- | :---: | --- | --- |
| `manifest/creation.json` | **权威** | `WorldManifest` | 记录世界实例 UUID（`instance`）、种子、`configHash` 与 `parametersHash`，作为建档授权与参数冻结根凭证。 |
| `manifest/world.json` | **权威** | `WorldManifest` | 冻结后的完整 `WorldRecipe`（含 `wallId`、`frozenSpawn`、主轴 `axis`、各类哈希摘要）。 |
| `evidence/` | **权威** | `ChunkEvidenceStore` | 分区存放地形证据切片（`.t0`，2 MiB 上限）与编译后的区块施工计划/凭证（`build-proof.bin`），高墙区块上限支持至 64 MiB。 |
| `samples/` | 可再生 | `FineSamplePersistence` | 保存本会话实测的精采样列（初采 + 收口补采合并原子写入），冷重开可跳过重复采样探测。 |
| `cache/<recipeHash>/<dimHash>/` | 可丢弃 | `SegmentCacheStore` | 保存分段几何（`geometry`）与分段计划（`plan`）快照；若校验失败或版本不匹配安全丢弃重算。 |
| `history/HEAD`、`checkpoint_*`、WAL | **权威** | `HistoryJournal` | 永久预写日志（Write-Ahead Log），记录不可逆玩法状态（烽火台点亮 `BEACON_CREDIT`、驻军槽位消费 `SLOT_CONSUMED`、门洞记录等）。 |
| `backfill-done` 等完成线索 | 提示/索引 | `WallBodyBackfill` | 主世界已完工区块坐标提示，最终权威仍以区块自身附件 `TerrainMarkers.PRODUCTION` 为准。 |

## `HistoryJournal` 预写日志与恢复机制

`HistoryJournal` 在独立的单线程 `pgw-history-io-<uuid>` 上串行工作：

1. **排他文件锁**：打开时获取 `history/.writer.lock` 文件锁，禁止双写者同时写入同一存档历史。
2. **检查点与尾日志校验**：
   - 打开时同时校验 `history/HEAD` 与对应代的 `checkpoint_<gen>` 及留存链，任何不匹配拒绝伪造恢复；
   - 顺序扫描 WAL 尾日志（`readWal`）重放检查点之后的事件（例如刚点燃烽火但尚未做新检查点时的记录）。
   - 不兼容旧版遗留目录 `journal/history.log` / `journal/head.json`（显式拒绝迁移，避免把残缺旧格式当成空历史）。
3. **单向同步头（`WallWorldState`）**：
   - 通过原版 `SavedData`（键 `plaincraft_great_wall`）在 `level.dat` 旁保存一份派生摘要头（含 `sequence`、`count`、`revision`、`health`、`checkpointSHA`），严格校验不允许回退，但恢复权威始终是 `HistoryJournal`。
4. **健康状态与 `DEGRADED` 边界**：
   - 正常运行时健康状态为 `READY`；
   - 若底层存储发生 `fsync` 等不可恢复 I/O 错误，日志状态会转为 `DEGRADED` 或 `CORRUPT`；
   - **已知限制**：`BeaconLedger` 与 `GarrisonLedger` 为短暂提交失败保留了内存重试队列（且重启后 `IgnitionService.recoverLit` 与 `GarrisonController.recoverLanded` 可从区块现状补记），但一旦 `HistoryJournal` 在运行期因硬件/磁盘故障进入 `DEGRADED`，**当前版本尚未实现在线热恢复协议**，需要排查磁盘状况后冷重启或冷重开世界。

## 区块级持久化附件（`TerrainMarkers`）

写入每个已完成施工的主世界区块内部（`AttachmentRegistry.createPersistent`）：

- **`plaincraft_great_wall:production_v1`（`Marker`）**：记录 `recipe`、`coverageHash`、`planHash`、`gateRevision`、`complete` 标志、马道步行坐标 `walkwayFeet`、方块实体意图 `gameplay`、驻军槽位 `spawnSlots` 及站点 realized 状态。
  - 若区块已有完整标记且 `planHash` 一致，`WallFeature` 与 `WallBodyBackfill` 均会保留玩家后续建造/破坏改动，绝不重复覆盖。
- **`plaincraft_great_wall:ownership`（`Ownership`）**：记录本区块归属长城的坐标掩码与火坑位置，供点火归属与 `OwnershipMutations` 玩家替换墓碑校验。
- **`plaincraft_great_wall:template_loot_receipt`**：标记已初始化战利品表的容器，防止已搜刮的箱子在重开后刷新物资。
