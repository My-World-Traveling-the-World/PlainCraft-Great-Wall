# 构建指南

本项目基于 **JDK 21**、**Fabric Loom `1.16.3`** 与 **Gradle Wrapper**（验证环境为 Gradle `9.4.1`，使用 Mojang 官方映射）。为保证多模组契约一致性，主构建依赖两个同级前置仓库生成的契约 JAR。

## 1. 环境与前置准备

### 必需工具

- **JDK 21**（需启用并匹配 `JAVA_HOME`，`build.gradle` 关闭了工具链自动下载）
- **Git**

### 前置契约仓库（同级目录或自定义参数）

在构建 `plaincraft-great-wall` 之前，需先在以下两个仓库构建契约产物：

1. **云游四海世界生成 API（`plaincraft-worldgen-api`）**：
   ```powershell
   # 在 plaincraft-worldgen-api 根目录执行
   ./gradlew :api:contractJar :api-fabric:devModJar :api-fabric:contractIntermediaryJar
   ```
   将分别生成 `roadweaver-api-contract-named.jar`（供长城 `compileOnly` / `testImplementation`）与 `roadweaver-api-fabric-devmod.jar`（供 dev / GameTest 运行时满足 `fabric.mod.json` 依赖）。

2. **河流状态契约（`streams-reflowing-src`）**：
   ```powershell
   # 在 streams-reflowing-src 根目录执行
   ./gradlew planContractJar
   ```
   将生成 `streams-plan-api.jar`（供长城 `compileOnly` / `testImplementation` 订阅河流就绪接口）。

如果上述仓库不在同级目录，可通过 Gradle 属性指定路径：
- `-PworldgenApiProjectDir=<路径>`（默认 `../plaincraft-worldgen-api`）
- `-PstreamsPlanApiJar=<路径>`（默认 `../streams-reflowing-src/build/contract/streams-plan-api.jar`）

## 2. 标准构建命令

### 完整严格校验构建（推荐）

```powershell
./gradlew test compileClientJava compileClientSmokeJava compileServerSmokeJava compileGametestJava interopJar remapJar verifyReleaseArtifacts --offline --dependency-verification=strict
```

`verifyReleaseArtifacts` 从正式 JAR 读取 `fabric.mod.json`，核对模组 ID 与项目声明的版本，并检查正式包、源码包中的测试代码泄漏、依赖版本及资源包格式。版本随 `mod_version` 管理。2026 年 12 月 22 日已执行错误版本、错误 ID、缺少元数据、混入 GameTest 类和烟测类五类真实 JAR 负控，全部被拒绝。最终正向结果写入 `build/release/verifyReleaseArtifacts.json`。

启动日志检查可独立执行离线回归。

```powershell
pwsh -NoProfile -File tools/Test-StartupVerifier.ps1
```

六组合成日志覆盖全部现役检查点通过、缺编译结果、采样失控、道路门失败、道路先于长城放行及采样未完成。脚本证据保存在 `build/startup-verifier-tests/`。

常用输出产物：
- **正式模组 JAR**：`build/libs/plaincraft-great-wall-0.7.156-api-standardization.jar`
- **跨模组接口 JAR**：`build/interop/plaincraft-great-wall-interop.jar`（仅打包 `local/plaincraft/greatwall/api/**`）

### 离线构建客户端菜单依赖覆盖

构建从 `gradle/local-inputs.json` 的 `sourceInstance/mods` 查找 Mod Menu 11.0.4 和 Cloth Config 15.0.140，核对原包摘要并从 Cloth 内读取 basic-math 0.6.1。缺少本地包时会尝试 Maven，当前离线锁对应本地输入。更换存放目录时可显式传入文件，第三个参数可省略。

```powershell
./gradlew test compileClientJava compileGametestJava remapJar interopJar --offline --dependency-verification=strict `
  '-PmodMenuJar=<path-to-modmenu.jar>' `
  '-PclothConfigJar=<path-to-cloth-config.jar>' `
  '-PclothMathJar=<path-to-basic-math.jar>'
```

## 3. FTB Quests 编译依赖与便携性说明

`gradle/ftb-quests.gradle` 在构建期从本地输入清单读取 `ftbquests`、`ftblibrary`、`ftbteams`、`architectury` 四个 JAR，并逐一比对 SHA-256。清单默认使用 `gradle/local-inputs.json`，其中的绝对路径记录原开发环境。

换机或在 CI 构建时，复制清单到仓库外，将副本中的 `sourceInstance` 和各输入 `path` 改为当地路径，再传入 `-PlocalInputsFile=<清单副本绝对路径>`。菜单依赖、FTB 集成、C2ME 编译接口和烟测运行库共用该清单。原始 JAR 摘要及严格依赖校验继续生效。

```powershell
./gradlew test compileClientJava compileGametestJava interopJar remapJar --offline --dependency-verification=strict `
  '-PlocalInputsFile=C:/build-inputs/greatwall.json'
```

## 4. 离线入口与派生包校验

根目录 `./build.ps1` 默认离线严格执行 `test remapJar`，按 `gradle.properties` 中的归档名和版本报告成品摘要。直接调用 Wrapper 也会加载相同的内容校验。

`gradle/s0-probe.gradle` 提取已锁定 C2ME 包中的 Rx 编译接口，供诊断适配器使用。`gradle/smoke-tests.gradle` 定义运行库准备与显式烟测任务，执行标准编译命令只会编译烟测源码。`runServerSmokeProduction`、`runClientSmokeProduction` 和 GameTest 运行任务应按实机复测清单单独调度。

Gradle 对外部依赖及 POM 执行原始文件校验。Loom 重建缓存时会更改 ZIP 时间。仅对元数据中精确匹配组、模块、版本和文件名的本地派生 JAR，Gradle 将整包校验交给 `gradle/loom-content.gradle`。解析阶段要求文件位于项目或共享 Loom 缓存，并校验按条目名排序的内容。每项依次写入 UTF-8 名称、零字节和内容 SHA-256，再计算总 SHA-256，与 `reason` 中的值比对。重复文件名会使构建失败。

升级工具、映射、访问扩展或前置包后，先核对原始输入，再比较新旧归档内的条目与类文件，确认差异来源后更新对应规则和 POM。`verifyLoomContent` 覆盖重排、时间变化、改名和内容修改。`writeLocalVerification` 仅向 `build/reports/local-verification.xml` 导出候选记录。
