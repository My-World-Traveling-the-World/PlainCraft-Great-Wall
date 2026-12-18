# 常见问题（FAQ）

## 安装与世界创建

### Q1：可以把万里长城加入已经玩了一段时间的旧存档吗？

**不可以。** 长城模组在世界初始化授权阶段会检查原版存档是否已经初始化（`vanillaInitialized`）以及是否存在 `greatwall/manifest/creation.json`。对于已存在但从未安装过长城的旧世界，模组会触发 `EXISTING_WORLD` 并拒绝在旧存档上生成，以避免损坏既有建筑。

### Q2：为什么修改配置文件后打开原有存档报 `RECIPE_MISMATCH`？

为保证整条长城的几何、站点编号与施工凭证前后一致，`wallLengthBlocks`、`oceanBreakLengthBlocks` 与地形走线权重等参数在创建世界时会被冻结进 `creation.json` / `world.json`。修改这些参数后再打开旧档就会触发 `RECIPE_MISMATCH`。

- **解决办法**：将 `config/greatwall.json` 改回原世界创建时的参数，或创建新世界。
- **例外**：调整 `unlimitedPrewarmBlocks` 与性能调度参数（`fineSampleDriverIntervalMs`、`laneBatchOperations`、`chunkCacheLimit`）**不会**触发 `RECIPE_MISMATCH`。

### Q3：为什么安装了 C2ME 后游戏启动直接崩溃？

`ProbeMixinPlugin` 会检查 `c2me-rewrites-chunk-system` 的精确版本号。当前仅认证了 **`0.4.0-alpha.0.27+1.21.1`**。如果使用了其它版本（更旧或更新）的 C2ME，会直接抛出 `IllegalStateException("Uncertified C2ME adapter version: ...")`。请更换为认证版本或移除 C2ME。

### Q4：启用或关闭内置数据包 `great_wall_biome` 有什么影响？

- `great_wall_biome` 默认处于关闭（`NORMAL` opt-in）状态。
- 不启用时，长城本体、所有楼体、烽火台、驻军和道路避让均可正常生成，只是城墙沿线保持原有群系名称。
- 若启用（需配合 Lithostitched），主世界城墙带会写入 `plaincraft_great_wall:great_wall` 群系身份，并成为该世界永久配方指纹的一部分——创建世界后不要再切换该数据包的开关状态。

---

## 生成与游玩体验

### Q5：加载界面到 100% 后进入世界，为什么前方的墙体还在一段一段出现？

加载卡片达到 **100%** 表示开局窗口内的所有区块施工计划（`ChunkWritePlan`）和道路避让掩码已经完整编译、持久化并发布完成，而不是把所有砖块都在开服前强行写进区块。进入世界后：

- **有玩家在主世界时**，`WallBodyBackfill` 会按每刻 `4 ms` 软预算与并发 ticket 上限把已加载/待建区块的墙体逐步落块；
- 玩家进入新生成的区域时，原版区块特征阶段（`WallFeature`）也会直接把已发布的计划落块。

### Q6：无限长城（`wallLengthBlocks = 0`）目前真的能无限延伸吗？

**目前尚未完全打通。** 当前版本中：

- 开局预热窗口默认为 **4 段（8192 格）**（可通过 `unlimitedPrewarmBlocks` 调大到最多 100,000 格），这部分可以正常规划、编译、发布保护并落块；
- 超出开局预热窗口的后台远端续建（任务 **W21**）仍处于“待把远端结果编译为新区块计划并发布到生产管线”的状态。如果需要稳定完整的闭环长度，建议在创建世界前将 `wallLengthBlocks` 设为有限值（例如 `8192`～`32768` 格）。

### Q7：我在城墙上挖了洞或拆改了建筑，模组会把它“自动修补”回来吗？

**不会。** 自 `0.7.57` 起模组已移除自动补洞（self-heal），且通过区块完成章（`TerrainMarkers.PRODUCTION`）与方块变更墓碑（`OwnershipMutations`）保护玩家对已完工区块的修改。唯一会重新排队的是管理员主动执行 `/greatwall repaint`。

### Q8：为什么我点燃了烽火台篝火却没增加计数，或者找不到任务界面？

1. **确认点燃条件**：必须在 **主世界** 使用打火石、火焰弹或火把点燃归属于长城的未浸水篝火；如果你曾把原位篝火挖掉重放，该位置已被墓碑标记，不再算作站点火坑。
2. **关于任务界面**：本模组**不内置**任何原版进度（Advancements）或 GUI 任务界面；需要配合安装了 FTB Quests 的整合包及作者配置的任务章节（使用 `beacon_count` / `beacon_specific` 任务类型）才能在任务书中看到进度。管理员可通过 `/greatwall ledger beacon count` 直接查看底层永久账本计数。

### Q9：晚上来到敌楼为什么没有刷出驻军？

请依次核对以下条件：
- 当前时间是否在夜间（`13000–23000` tick）；
- 游戏难度是否不是和平（`Peaceful`），且 `/gamerule doMobSpawning` 为 `true`；
- 你与槽位的距离是否在 **`24` 至 `64` 格** 之间（太近或太远都不会触发，且旁观模式不触发）；
- 该槽位是否已被历史永久消费过（每个槽位一个存档仅生成一次）；
- 全局在场 + 预留驻军总数是否已达到 `64` 上限。

---

## 跨模组联动

### Q10：同时安装了河流、长城和道路，它们的启动顺序是什么？

合装时严格按 **河流（Streams Reflowing）→ 长城（PlainCraft Great Wall）→ 道路（RoadWeaver Remastered）** 串行执行。如果道路在加载屏幕一直等待长城，通常是长城还在进行粗采样/精采/编译，或长城预热遇到了终态失败（此时可在日志搜索 `[GreatWall` 或进入游戏后执行 `/greatwall status` 排查）。

### Q11：道路会自动在穿过长城的地方自动开出“协商门洞”吗？

**当前版本尚未对外接线。** `NegotiatedGateService` 与 `WallArchBackfill` 虽然已在长城内部与测试夹具中实现，但目前并未挂载任何外部道路调用方（任务 **L02**）。在现有合装中，道路主要在施工、地形混合与终态校验阶段通过 `WallRoadApi` 查询长城占地并在墙脚停止，粗规划避让绕行与城门协商尚未接入。
