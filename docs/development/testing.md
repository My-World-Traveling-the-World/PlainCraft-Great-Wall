# 测试体系

**PlainCraft Great Wall** 拥有四层自动化验证体系，分别覆盖纯 Java 离线逻辑、真实 Fabric 服务端世界生成、客户端/服务端烟测与独立性能微基准。

## 1. JUnit 5 单元测试（`src/test`）

覆盖宏观选线、水文分类、采样矩形并集、缓坡包络、施工凭证编解码、WAL 日志竞态/故障恢复、烽火/驻军台账及 `WallBeaconApi` / `WallRoadApi` 契约。

```powershell
./gradlew test --dependency-verification=strict
```

- 在 `0.7.156` 双模组复核基线验证中，共运行 **219 份测试 XML、1,204 项单元测试**（0 失败、0 错误、0 跳过）。
- 测试报告位于 `build/reports/tests/test/index.html` 与 `build/test-results/test/`。

## 2. Fabric GameTest（`src/gametest`）

在真实 Fabric 服务端环境（含 Mojang 世界生成注册表、原版区块存储、Mixin 与方块实体）中验证施工、结构避让、群系写入、火把点火、战利品、驻军出生等集成行为。

- 入口定义于 `src/gametest/resources/fabric.mod.json`，共注册 **32 个 GameTest 类**（例如 `OracleGameTests`、`IgnitionGameTests`、`GarrisonBirthGameTests`、`BiomeWriterGameTests`、`StructureMixinGameTests`、`CurvedGateRegressionTests`、`AdjacentComponentMatrixTests` 等）。
- **运行全部 GameTest**：
  ```powershell
  ./gradlew runGameTest --dependency-verification=strict
  ```
- **仅编译 GameTest 源码**：
  ```powershell
  ./gradlew compileGametestJava
  ```
- **运行诊断子集**（通过 `-PgreatwallGameTestClasses` 过滤，**不能替代全量验收**）：
  ```powershell
  ./gradlew runGameTest -PgreatwallGameTestClasses=BiomeWriterGameTests,IgnitionGameTests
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
