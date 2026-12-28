# 测试体系

**PlainCraft Great Wall** 拥有四层自动化验证体系，分别覆盖纯 Java 离线逻辑、真实 Fabric 服务端世界生成、客户端/服务端烟测与独立性能微基准。

## 1. JUnit 5 单元测试（`src/test`）

覆盖宏观选线、水文分类、采样矩形并集、缓坡包络、施工凭证编解码、WAL 日志竞态/故障恢复、烽火/驻军台账及 `WallBeaconApi` / `WallRoadApi` 契约。

```powershell
./gradlew test --dependency-verification=strict
```

- 2026-12-28 全量基线为 267 份 XML、1,615 项单元测试、17 项启动检查，完整 GameTest 123 项通过。详见[交接记录](../../HANDOFF.md)。
- 历史 W34 严格离线验证强制重跑全部任务，实际运行 **232 份测试 XML、1328 项单元测试**，失败、错误和跳过均为零。日志为 `build/verification-w34-full-20261223.log`，摘要为 `build/verification-w34-summary-20261223.json`。客户端、两类烟测、GameTest 源码编译及接口包、正式包和发布校验通过，启动日志检查 `6/6` 通过。
- W34 新增现场转角四向旋转和新补列高地回归，先验证原始证据在正式墙体入口抛出 `T0_MISSING`，补采后全部区块编译成功并产出马道。仓外载入修复前预检，同四向回归均准确失败于转角列未补齐。真实四段几何的 `102221` 个唯一墙体列与独立原规则枚举一致，实际新世界整轮发布及道路放行继续由 R7 记录。
- 历史 W33 为 `1323/1323`、`231` 份 XML，日志为 `build/verification-w33-full-20261223.log`，摘要为 `build/verification-w33-summary-20261223.json`。
- W33 新增跨段宽湖实际端点与共享边界一致、同分岸线完整取样、失败批次无游戏刻结案、无法绕开湖泊的连续水文，以及 `2`、`12`、`43` 格水深填基回归。原始反例先失败，修复后仓外 `18/18` 组湖泊探针全部接通；当前客户端种子的失败段完整地形仍未离线重放，真实开局留待新建世界验证。
- 历史 W28–W31 全量为 `1306/1306`、`229` 份 XML，日志为 `build/verification-w28-w31-final-20261222.log`。后续 W32 全量为 `1311/1311`，见根任务清单对应批次。
- 新增坏质量缓存、后台任务关闭与排空、包络同输入和取消、大计划准备及游标让步回归。首轮启动窗口文本守卫仍匹配同步求解，改查实际后台提交与阶段顺序后全量重跑通过，初轮失败摘要独立保存在 `build/verification-w28-w31-initial-summary-20261222.json`。
- 历史 W26 严格离线验证为 **227 份测试 XML、1293 项单元测试**，日志为 `build/verification-w26-final-20261222.log`，机器摘要为 `build/verification-w26-delivery-summary-20261222.json`。
- 阶段计时以账本状态检查归属和幂等，扫描并发以闩锁确定产出顺序及中断回执。通道容量测试覆盖执行中的任务、取消结果视图、满额恢复及零等待拒绝。入口认证要求合法样本真正成功，清除拒因须经过真实成功入口。
- 首轮 `1286` 项完整验证及后续 `30` 项定向记录分别保留在 `build/verification-wall-maintenance-full.log` 和 `build/verification-wall-maintenance-targeted-final.log`。采样清理曾触发源码守卫失配，已按当前实际共享缓存调用修正，再执行上述最终全量。墙段模板拒绝和水文 Q8 边界的先红后绿记录见根交接文档。
- 测试报告位于 `build/reports/tests/test/index.html` 与 `build/test-results/test/`。

## 2. Fabric GameTest（`src/gametest`）

在真实 Fabric 服务端环境（含 Mojang 世界生成注册表、原版区块存储、Mixin 与方块实体）中验证施工、结构避让、群系写入、火把点火、战利品、驻军出生等集成行为。

只有长城按改动范围选测。缓存和调度先跑相关 JUnit，地基、楼址、水域和施工变更加跑对应 GameTest。涉及相邻组件接缝、弯道组合或水域收口规则时，选入相应矩阵。跨系统大改、重大版本发布或明确要求时跑全套。

2026-12-28 改动前整套用时 63 分 36 秒。`CurvedSiteMatrixTests` 和 `AdjacentComponentMatrixTests` 的 9 个入口展开为 611 组场景，按服务端日志中互不重叠的时段合计 58 分 57 秒。多项测试会在服务器刻之间交替执行，历史耗时见 `build/q23-recheck-gametest.log`。

- **按类选测**。三条命令分别验证楼址失支与保护、原版地形对照、弯道门楼与水域边界，预期 XML 分别为 1、5、2 项。

  ```powershell
  .\gradlew.bat --offline --dependency-verification=strict runGameTest '-PgreatwallGameTestClasses=SiteProtectionRegressionTests'
  .\gradlew.bat --offline --dependency-verification=strict runGameTest '-PgreatwallGameTestClasses=OracleGameTests'
  .\gradlew.bat --offline --dependency-verification=strict runGameTest '-PgreatwallGameTestClasses=CurvedGateRegressionTests,HydroBoundaryRegressionTests'
  ```

- **楼址保护专项**。原 `unsupportedOrProtectedSitesAreRejectedWhole` 入口移到 `SiteProtectionRegressionTests`。查日志 `S1B_ADJACENCY_REJECTION attempted=8 passed=8 failed=0`，逐组核对敌楼、烽火台、门楼和堡垒。必须保留未受影响的两端、完整缺口和真实出口，受保护范围内不得出现其他构件。要覆盖原先两个矩阵类的全部 611 个场景，显式选择 `CurvedSiteMatrixTests,AdjacentComponentMatrixTests,SiteProtectionRegressionTests`。默认完整套件已登记独立入口。
- **同输入计时**。JDK 21、3 GiB、独立测试目录和相同 JFR 设置下，保护专项 8 组前后均通过，XML 单项耗时 118.168 → 92.043 秒。弯道 1 组和水域 2 组的 XML 套件耗时为 71.491 → 46.133 秒。前后各一次，其他组合和完整套件没有重计。计时与证据见[交接](../../HANDOFF.md)。
- 类名来自 `src/gametest/resources/fabric.mod.json`。`runS2RoadTests`、`runS3FtbTests` 和 `runS4Gallery` 都依赖 `runGameTest`，省略或留空 `greatwallGameTestClasses` 会运行全套。结束时核对本次 XML 的用例名、数量、失败和跳过数以及 Gradle 退出码。
- **运行全部 GameTest**
  ```powershell
  ./gradlew runGameTest --dependency-verification=strict
  ```
- **仅编译 GameTest 源码**：
  ```powershell
  ./gradlew compileGametestJava
  ```
- **调整测试堆内存**：`-PgreatwallTestHeap=2048m`
- 输出 XML 报告位于 `build/reports/gametest/results.xml`。

## 3. 烟测与专项 Gradle 配置

`build.gradle` 还引入了多份位于 `gradle/` 的专项测试脚本：

| Gradle 脚本 / 源集 | 用途 |
| --- | --- |
| `src/clientSmoke` / `runClientSmoke` | 客户端冷启动与界面渲染烟测（需图形上下文） |
| `src/serverSmoke` / `gradle/smoke-tests.gradle` | 无头服务端多种子新建世界、冷重开与卸载烟测 |
| `gradle/production-tests.gradle` | 生产管线对照与回归脚本 |
| `gradle/s0-probe.gradle` | S0 启动阶段探针验证（配合 `-Dgreatwall.s0.probe=true`） |
| `gradle/dependency-evidence.gradle` | 依赖校验与构建产物哈希证据核查 |

## 4. `tools/` 辅助与基准脚本

`tools/` 目录下保存了模板导出脚本、基准探针与自动化验收脚本：
- `tools/export-flat-template.py` / `tools/prepare-wall-templates.py`：从建筑存档导出与预处理 v2/v3 模板 NBT 与接墙轮廓。
- `tools/benchmarks/`：`WallNeighborhoodProbe.java`、`FoundationGroupProbe.java`、`BackfillIndexProbe.java` 等性能微基准。
- `tools/Test-*.ps1`：针对地形恢复、启动矩阵、压力测试与弯门回归的 PowerShell 编排脚本。
- `tools/Test-StartupVerifier.ps1` 对真实日志检查脚本执行六组离线回归，输出证据至 `build/startup-verifier-tests/`。发布校验另有错误版本、错误 ID、缺元数据和两类测试包泄漏的五组真实坏包负控，记录位于 `build/verification-w26-release-negative-*-20261222.log`，最终正向报告为 `build/release/verifyReleaseArtifacts.json`。
