# 已知问题与现存限制

本文档如实记录 **PlainCraft Great Wall `0.7.156-api-standardization`** 当前存在的功能边界、未接线模块与工程债，便于玩家、整合包作者与开发者避坑。

## 一、生成与玩法边界

1. **无限模式远段续建待实机核验（W21）**
   - `wallLengthBlocks = 0` 时，开局默认预热前 `4` 段（`8192` 格，可通过 `unlimitedPrewarmBlocks` 调整至最多 `100,000` 格）。
   - 玩家沿墙移动后，后台按需取得正式草稿与精采，继续定高、补列、落盘、编译、发布和补建，最多提前一段。跨段高点会连同旧尾段重新定高，失败保留同段重试。
   - 1245 项严格模式离线回归已通过。第二、三远段实际墙体、旧尾抬高后的重建、保存重开和施工耗时仍待 R7，隔离服保持暂停。
2. **更大水域和边界条件仍需取证（W22）**：
   - 约 `1392` 格宽的跨段水体已用 `696` 格干岸通过整路水文回归，中心与两翼采样不超 `704` 格证据边界。新回归将近岸设为缺证、外侧设为认证陆地，路线未经过缺证列。更宽水域、不同缺证带、双侧岸线及实际绕行成本尚未覆盖。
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
   - `GreatWallClient.onInitializeClient()` 未调用 `GreatWallDebugClient.initialize()`（日志打印 `overlay disabled`）。执行 `/greatwall debug view <view>` 不会在标准客户端渲染线框。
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
   - `StructureStartMixin` 保护已发布及恢复的长城占地（外扩 `16` 格），但不覆盖绕过 `StructureStart` 直接修改方块的非结构 `Feature`，也不会拆除规划前已存在的建筑。
3. **C2ME 调度探针**：
   - 启用 `-Dgreatwall.s0.probe=true` 后，已安装的 `c2me-rewrites-chunk-system` 须为 `0.4.0-alpha.0.27+1.21.1`。常规生成默认跳过探针，其他版本的实机兼容性待验证。

## 四、仓库元数据、脚本与工程债

1. **许可证与作者元数据缺失**：
   - 仓库根目录当前**没有 `LICENSE` 文件**；
   - `src/main/resources/fabric.mod.json` 尚未声明 `authors`、`contact` 或 `license` 字段。
2. **构建输入迁移**
   - `build.ps1` 已启用离线严格校验。换机时本地菜单路径、前置契约版本或 Loom 生成坐标可能不同，按[构建指南](../development/building.md)核对输入。
3. **`gradle/local-inputs.json` 硬编码本地路径**：
   - 当前文件内的 FTB Quests/Library/Teams 与 Architectury 本地 JAR 路径指向原开发环境路径，跨机移植或 CI 构建 FTB 集成时需要按目标环境替换路径。
4. **残留历史日志与语言文案瑕疵**：
   - `GreatWallMod.onInitialize()` 仍打印历史遗留字符串 `[GreatWall:S0-01] Common entrypoint loaded; world generation disabled`（实际生产世界生成已启用，该日志字符串尚未同步更新）；
   - `GreatWallCommands` 多处提示语仍沿用 `"requires the S1C production fixture"`；
   - `zh_cn.json` 中 `config.plaincraft_great_wall.chunk_cache_limit.tooltip` 提示语写为 `"默认 16"`，而 `GreatWallConfig` 代码中的实际默认值为 `128`。
