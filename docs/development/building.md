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
./gradlew test compileClientJava compileServerSmokeJava compileGametestJava interopJar remapJar --offline --dependency-verification=strict
```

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

`gradle/ftb-quests.gradle` 在构建期从 `gradle/local-inputs.json` 读取 `ftbquests`、`ftblibrary`、`ftbteams`、`architectury` 四个本地 JAR，并逐一比对 SHA-256（任何字节篡改会拒绝编译）。

> [!WARNING]
> **跨机器构建注意**：当前仓库内的 `gradle/local-inputs.json` 记录了原开发环境的绝对路径。在其他机器或 CI 环境进行完整构建时，**需要将该 JSON 中的本地文件 `path` 适配为你本机对应的 FTB 依赖路径**（并确保 SHA-256 与 `gradle/verification-metadata.xml` 匹配），否则 Gradle 会报 `Optional S3 quest ABI '...' is missing`。

## 4. 离线入口与派生包校验

根目录 `./build.ps1` 默认离线严格执行 `test remapJar`，按 `gradle.properties` 中的归档名和版本报告成品摘要。直接调用 Wrapper 也会加载相同的内容校验。

Gradle 对外部依赖及 POM 执行原始文件校验。Loom 重建缓存时会更改 ZIP 时间。仅对元数据中精确匹配组、模块、版本和文件名的本地派生 JAR，Gradle 将整包校验交给 `gradle/loom-content.gradle`。解析阶段要求文件位于项目或共享 Loom 缓存，并校验按条目名排序的内容。每项依次写入 UTF-8 名称、零字节和内容 SHA-256，再计算总 SHA-256，与 `reason` 中的值比对。重复文件名会使构建失败。

升级工具、映射、访问扩展或前置包后，先核对原始输入，再比较新旧归档内的条目与类文件，确认差异来源后更新对应规则和 POM。`verifyLoomContent` 覆盖重排、时间变化、改名和内容修改。`writeLocalVerification` 仅向 `build/reports/local-verification.xml` 导出候选记录。
