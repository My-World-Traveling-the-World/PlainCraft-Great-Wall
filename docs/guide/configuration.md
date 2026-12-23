# 配置参考

万里长城的全局配置保存在游戏或服务端根目录下的 `config/greatwall.json`。首次启动时若文件不存在，模组会使用原子临时文件替换方式自动生成默认配置。

## 配置入口

1. **Mod Menu 模组列表**：安装 **Mod Menu** 与 **Cloth Config API** 后，在模组列表中选择 **PlainCraft Great Wall** 即可打开图形配置界面（`GreatWallModMenu` → `GreatWallConfigScreen`）。
2. **创建世界界面按钮**：在 **创建新世界 → 游戏（Game）** 标签页下方，客户端通过 `CreateWorldConfigButtonMixin` 注入 **“长城配置”** 按钮。
3. **直接编辑 JSON**：未安装 Mod Menu / Cloth Config 时，可直接编辑 `config/greatwall.json`；缺失或格式错误的字段会自动回退到默认值。

## 配方冻结与 `RECIPE_MISMATCH` 规则

为了防止同一条长城在存档重开前后路线或结构尺度突然变化，模组在世界启动授权时执行严格的参数冻结机制（`GreatWallConfig.freezeParameters()` + `WorldManifest`）：

- **新建世界时**：`WorldManifest` 将影响正式成品的参数摘要（`Semantic.landFirstDigest()`，当前内部版本号 `3`）写入存档 `greatwall/manifest/creation.json` 及 `world.json`。
- **重开已有世界时**：模组重新计算当前配置的 `landFirstDigest()` 并与存档中冻结的摘要核对：
  - 若摘要不一致，会抛出 `FailureCode.RECIPE_MISMATCH`（`generation parameters changed; create a new world`）并拒绝继续加载，保护现有存档不被半截新参数破坏。
  - 若在游戏运行中通过配置界面修改并保存参数，**当前运行中的世界仍沿用启动时的冻结快照**，日志会提示下次打开该世界将与新配置不匹配（需改回原参数或新建世界）。
- **哪些参数不影响 `landFirstDigest()`**（可随时安全调整，不会触发 `RECIPE_MISMATCH`）：
  - `unlimitedPrewarmBlocks`（无限长城开局预热范围，仅决定本次会话启动窗口大小）
  - 性能调度参数 `fineSampleDriverIntervalMs`、`laneBatchOperations`
  - 未接入现行正式走线的 **历史保留 JSON 字段**

## 图形界面配置项（Cloth Config）

### 1. 长度（`length`）

| JSON 字段 | 界面名称 | 默认值 | 取值范围 / 钳制 | 是否冻结进配方 | 说明 |
| --- | --- | ---: | --- | :---: | --- |
| `wallLengthBlocks` | 长度（格） | `0` | `0` 或 `1–100000` | ✅ 是 | `0` 表示无限长模式；`1–100000` 表示有限长城总长度，从出生点附近向两侧展开（按每段 `2048` 格换算段数）。 |
| `unlimitedPrewarmBlocks` | 无限长城开局规划范围（格） | `8192` | 界面 `1–100000` | ❌ 否 | 仅当 `wallLengthBlocks = 0` 时生效，按 `2048` 格向上取整为开局预热段数（默认 `8192` 格 = `4` 段）。开局窗口外已接入按需远段续建，实际施工与重开待 R7（见 W21）。 |

> [!NOTE]
> 写入 `config/greatwall.json` 时还会附带一个只读派生字段 `prewarmSegmentsDerived`，仅供查看当前换算出的预热段数，重新加载时会根据 `wallLengthBlocks` 与 `unlimitedPrewarmBlocks` 重新计算，手动修改它无效。

### 2. 地形走线（`ridge`）

当前正式版采用陆地优先（`LAND_FIRST_PLANNING`）选线算法，以下 6 项均参与 `landFirstDigest()` 校验：

| JSON 字段 | 界面名称 | 默认值 | 界面范围（运行钳制） | 是否冻结进配方 | 说明 |
| --- | --- | ---: | --- | :---: | --- |
| `oceanBreakLengthBlocks` | 大海收口界限（连续海水格数） | `512` | `64–2048` | ✅ 是 | 仅在原始海洋群系中连续过水达到此格数时才允许收口；河流、湖泊及较短海湾连续建墙并下填河床。 |
| `ridgeSlopeWeight` | 单步坡度权重 | `-5` | `-20–20` | ✅ 是 | 相邻步高差权重，负值惩罚陡坡。 |
| `ridgeTurnWeight` | 转向权重 | `-2` | `-20–20` | ✅ 是 | 横向偏移转向权重，负值惩罚急转弯。 |
| `ridgeDepartureWeight` | 偏离中轴权重 | `-1` | `-20–20` | ✅ 是 | 偏离锚点中轴距离权重，负值惩罚偏离。 |
| `ridgeAccumulatedSlopeWeight` | 累计坡度惩罚 | `-6` | `-20–20` | ✅ 是 | 连续爬坡累计惩罚，负值避免路线一路持续爬高。 |
| `obstacleMarginBlocks` | 结构避让余量（格） | `8` | `0–32` | ✅ 是 | 中心线接近既有结构足迹此距离内视为障碍，越大避让越远。 |

`oceanBreakLengthBlocks` 按沿线连续过海长度判断，不限制填基水深。选线先比较陆地走法，无法避开的可信河湖仍可跨越并下填河床。粗采只提供方向排序，后续截面和逐列水文继续复核窄水带、真实河床及共享接缝，不能把一次粗采当作逐格施工取证。

### 3. 性能调度（`performance`）

以下参数控制采样调度节奏，采样结果与生成几何沿用冻结的配方。

| JSON 字段 | 界面名称 | 默认值 | 界面范围 | 运行钳制范围 | 说明 |
| --- | --- | ---: | --- | --- | --- |
| `fineSampleDriverIntervalMs` | 细采样驱动器间隔（毫秒） | `1` | `1–50` | `>= 1` | 专用精采样驱动轮询间隔。默认 `1 ms` 保证高采样吞吐；仅当需要给其它并发任务让出 CPU 时调大。 |
| `laneBatchOperations` | 每条 lane 每轮操作数 | `256` | `1–256` | `1–4096`（界面限 `256`） | 单条采样通道每轮允许执行的批量操作数。 |

会话级噪声单元缓存由 `NoiseSurfaceSampler` 管理，容量及性能诊断参数见[性能设计](../architecture/performance.md)。已移除生产侧未消费的 `chunkCacheLimit`，原 JSON 中的该字段会在下次保存时清退。

## 历史保留字段（仅存在于 `greatwall.json`）

为了保持旧配置文件解析兼容，`GreatWallConfig` 仍会读写下列字段，但它们**不显示在现行配置界面中**，也**不参与现行正式世界的 `landFirstDigest()` 配方校验**：

| JSON 字段 | 默认值 | 说明 |
| --- | ---: | --- |
| `ridgeWeight` | `4` | 刀锋山脊中心凸起权重（历史山脊算法字段） |
| `ridgeProminenceWeight` | `2` | 突出度权重 |
| `ridgeWetWeight` | `-8` | 旧水域权重（现行算法已改由宏观水面占比与实水检测主导） |
| `summitFlatThreshold` | `2` | 平坦山顶阈值 |
| `summitFlatReward` | `3` | 平坦山顶奖励 |
| `knifeRidgePenalty` | `-6` | 窄刀锋惩罚 |
| `ridgeAsymmetryWeight` | `-3` | 两侧斜坡不对称惩罚 |
| `fineStep` | `4` | 断面侧翼采样间距（钳制 `1–4`） |
| `steepThreshold` | `3` | 陡坡加密阈值（钳制 `1–16`） |
| `refineWater` | `true` | 水域断面全分辨率加密开关 |
| `coreHalfWidth` | `8` | 中心带半宽（钳制 `0–52`） |
| `fineSampleGridStep` | `1` | 采样网格步长（钳制 `1–4`） |

## 默认 `config/greatwall.json` 示例

```json
{
  "wallLengthBlocks": 0,
  "unlimitedPrewarmBlocks": 8192,
  "oceanBreakLengthBlocks": 512,
  "prewarmSegmentsDerived": 4,
  "ridgeWeight": 4,
  "ridgeProminenceWeight": 2,
  "ridgeSlopeWeight": -5,
  "ridgeTurnWeight": -2,
  "ridgeWetWeight": -8,
  "ridgeDepartureWeight": -1,
  "summitFlatThreshold": 2,
  "summitFlatReward": 3,
  "knifeRidgePenalty": -6,
  "ridgeAsymmetryWeight": -3,
  "ridgeAccumulatedSlopeWeight": -6,
  "obstacleMarginBlocks": 8,
  "fineSampleDriverIntervalMs": 1,
  "laneBatchOperations": 256,
  "fineStep": 4,
  "fineSampleGridStep": 1,
  "steepThreshold": 3,
  "refineWater": true,
  "coreHalfWidth": 8
}
```
