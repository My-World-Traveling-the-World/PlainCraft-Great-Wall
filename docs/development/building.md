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
./gradlew test compileClientJava compileGametestJava interopJar remapJar --dependency-verification=strict
```

常用输出产物：
- **正式模组 JAR**：`build/libs/plaincraft-great-wall-0.7.156-api-standardization.jar`
- **跨模组接口 JAR**：`build/interop/plaincraft-great-wall-interop.jar`（仅打包 `local/plaincraft/greatwall/api/**`）

### 离线构建客户端菜单依赖覆盖

默认情况下，Mod Menu（`11.0.4`）与 Cloth Config（`15.0.140`）由 Maven 解析。当前锁文件对应本地菜单依赖。若出现 `modClientCompileOnly` 的依赖不在锁内，使用已核验的三个本地 JAR，保留严格校验。PowerShell 请将整个 `-P` 参数放在引号内，避免截断扩展名。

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

## 4. 关于根目录 `build.ps1`

仓库根目录附带了一个历史辅助脚本 `build.ps1`，当前已部分过时：
- 它通过 `GRADLE_OPTS` 强制关闭了 `--dependency-verification=off`；
- 其末行仍检查旧文件名 `plaincraft-great-wall-0.1.0.jar`。

**建议直接使用上方的 `./gradlew ... --dependency-verification=strict` 命令**，不要依赖旧 `build.ps1` 的输出校验。
