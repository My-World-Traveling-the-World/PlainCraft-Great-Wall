# 已知问题与现存限制

本文档如实记录 **PlainCraft Great Wall `0.7.156-api-standardization`** 当前存在的功能边界、未接线模块与工程债，便于玩家、整合包作者与开发者避坑。

## 一、生成与玩法边界

1. **无限模式远段续建待实机核验（W21）**
   - `wallLengthBlocks = 0` 时，开局默认预热前 `4` 段（`8192` 格，可通过 `unlimitedPrewarmBlocks` 调整至最多 `100,000` 格）。
   - 玩家沿墙移动后，后台按需取得正式草稿与精采，继续定高、补列、落盘、编译、发布和补建，最多提前一段。跨段高点会连同旧尾段重新定高，失败保留同段重试。
   - 精采到补建的离线链路和半施工保存重开已覆盖。第二、三远段实际墙体、旧尾抬高后的重建及整刻耗时仍待 R7，隔离服保持暂停。
2. **更大水域和边界条件仍需取证（W22）**：
   - `3000` 格跨段湖已有整路水文回归，`3000` / `4000` 格湖也已通过完整 `8192` 格根选址样本；缺证近岸和两侧不同高程样本已有覆盖。固定轴起点离湖过近时，横移空间仍受每 `8` 格最多横移 `6` 格的方向约束。真实模组水域、复杂缺证组合和实际采样成本继续取证。
3. **驻军加入回调的即时移除只完成离线修复（W23）**：
   - `addFreshEntity` 返回后会再次确认实体没有被移除且仍属于当前世界。加入回调即时移除会释放预约并允许后续重试。该联动目前只有离线规则回归，尚未在运行中的服务端验证外部模组移除与保存重开。
4. **无内置玩家进度 UI、成就或 FTB 任务章节**：
   - 本模组只维护主世界永久烽火台账及提供 FTB 任务类型（`beacon_count` / `beacon_specific`），不自带任务章节、奖励配置、原版 Advancements 或玩家进度面板。
5. **仅支持新建主世界**：
   - 不支持向已初始化的旧存档首次追加生成长城（触发 `EXISTING_WORLD`），且只验收新建主世界。

## 二、未接线或已禁用的模块

1. **门洞协商已取消**：
   - 内部代码及回归夹具保留，维护者已取消道路自动开口。L02 改为发布实际群系停铺范围，供道路记录保护缺口。
   - 配套的 `/greatwall repair gate <namespace> <ordinal> dry-run|confirm` 已硬编码返回 `GREATWALL_REPAIR_DISABLED`。
2. **`GreatWallDebugClient` 未在生产入口初始化**：
   - `GreatWallClient.onInitializeClient()` 保持线框关闭，尚无生产配置开关。`/greatwall debug view <view>` 在标准客户端使用有界粒子回退；命令回执已明确说明该能力。
3. **部分调试/管理命令处于受限占位状态**：
   - `/greatwall debug inspect` 的地形/状态字段（`W`、`g`、`h`、`drop`、`state`、`palette`、`T0`、`revision`、`reject`）均固定返回 `NOT_CAPTURED`；
   - `/greatwall rebuild cache <from> <to>` 提示 `SegmentCacheStore is not exposed through WorldServices`；
   - `/greatwall test teleport <siteId>` 提示未接线 `SiteId → position` 解析器；
   - `/greatwall stats reset-session` 提示未接入可重置的 `WallMetrics` 存储。
4. **长城群系停铺仍待合装核验（W26 / L02）**
   - 已按实际群系掩码发布只读范围。四格边界、完整路幅、范围外道路及保存重开的合装施工仍待 R7。

## 三、持久化与稳定性限制

1. **WAL 进入 `DEGRADED` 后缺少在线恢复（W02）**：
   - `HistoryJournal` 在遭遇 `fsync` 等底层磁盘写入异常后会进入 `DEGRADED` 健康状态。当前仅支持日志仍可工作时的短暂提交失败重试，**没有实现 `DEGRADED` 状态的在线自动恢复协议**。
2. **结构拦截仅限标准 `StructureStart` 入口**：
   - `StructureStartMixin` 在整座标准结构实际落块前复核其水平包围盒。`WallRoadGuard.biomeExcludesStructure` 使用已发布走廊及实际四格群系涂写边界抑制范围内结构；`services.structures().intersects` 另按已编译或恢复的真实占地列外扩 `16` 格复核。任一入口命中都会取消该结构的本次落块。
   - 两项查询均按水平范围判断。不覆盖绕过 `StructureStart` 直接修改方块的非结构 `Feature`，也不会主动拆除规划前已存在的整座建筑。
3. **C2ME 调度探针**：
   - 启用 `-Dgreatwall.s0.probe=true` 后，已安装的 `c2me-rewrites-chunk-system` 须为 `0.4.0-alpha.0.27+1.21.1`。常规生成默认跳过探针，其他版本的实机兼容性待验证。

## 四、仓库元数据、脚本与工程债

1. **许可证与作者元数据缺失**：
   - 仓库根目录当前**没有 `LICENSE` 文件**；
   - `src/main/resources/fabric.mod.json` 尚未声明 `authors`、`contact` 或 `license` 字段。
2. **构建输入迁移**
   - `build.ps1` 已启用离线严格校验。换机时本地菜单路径、前置契约版本或 Loom 生成坐标可能不同，按[构建指南](../development/building.md)核对输入。
3. **本地输入清单仍需随构建环境迁移**
   - `gradle/local-inputs.json` 保存原开发环境路径。已支持 `-PlocalInputsFile=<仓外清单>`，菜单、FTB、C2ME 与烟测脚本统一读取该副本，原包摘要和严格依赖校验继续生效。准备目标机器上可用的原始输入仍由构建环境负责。
4. **中文注释复核仍在进行**
   - 本批整理公共与客户端入口、配置、命令会话检查、`CpuTerrainOracle`、`NoiseSurfaceSampler` 和调试缓存的注释，清理退役游标常量、恒零计数和失实说明。
   - 已完成 `RealizationPlanner`、`RootSearchCache`、`PlanningColumnProvider`、`HydrologyClassifier`、`CoarseBandSampler`、`FineHeightIndex`、`CoarseHeightLattice` 和 `CorridorBoxes` 八份重点文件的中文注释复核。
   - 后续优先核对 `RouteBiomeMask`、`GreatWallBiomeWriter`、`PlanningChunkCompiler`、`LanePolicy`、`FineSampleCache` 和 `OracleLane`。客户端、测试、GameTest 与烟测源码也有剩余。当前启发式口径共 **243 份文件、2303 行候选注释**，各源集数量及具体范围见[开发路线图](roadmap.md)，W26 继续保留该任务。
