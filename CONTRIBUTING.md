# 参与贡献 · PlainCraft Great Wall

感谢你关注并希望为 **云游四海 · 万里长城（PlainCraft Great Wall）** 贡献代码、测试或文档！为保证世界生成、持久化台账与跨模组联动的确定性，请遵循以下规范。

## 开发环境要求

- **JDK**: 21（`build.gradle` 配置 `options.release = 21`）
- **Minecraft / Fabric**: `1.21.1` · Fabric Loader `>= 0.19.3` · Fabric API `>= 0.116.14+1.21.1`
- **构建工具**: Gradle（项目验证使用 Gradle 9.4.1 / Wrapper，启用了 `dependencyLocking` 与 `gradle/verification-metadata.xml`）
- **前置工作区**:
  - `plaincraft-worldgen-api`（提供 `roadweaver-api-contract-named.jar` 与 `roadweaver-api-fabric-devmod.jar`）
  - `streams-reflowing-src`（提供 `streams-plan-api.jar`）
  - 详见 [构建指南](docs/development/building.md)

## 代码与设计红线

1. **禁止遍历群系源内部集合**：在世界生成与选线阶段，不得枚举 `BiomeSource` 的全部生物群系集合或修改其注册表身份；只允许通过注册表键与标签查询。
2. **禁止在命令或世界生成锁内同步阻塞规划**：`/greatwall` 命令与区块特征（`WallFeature`）只能读取已编译或异步调度的结果，不得同步执行长耗时规划。
3. **配方冻结与世界一致性**：修改任何影响走线、地形采样或模板结构的参数前，需确认 `GreatWallConfig.Semantic.landFirstDigest()`、`ProductionRecipeVersions` 与 `WorldManifest` 的兼容影响，避免静默破坏已有存档。
4. **持久写入先确认后发布**：`HistoryJournal`、`ChunkEvidenceStore` 与 `WallBodyBackfill` 必须遵循先刷盘/校验摘要再对外宣告就绪的原则。
5. **跨模组严格串行**：与 Streams Reflowing、RoadWeaver Remastered 的联动只能通过共享契约（`roadweaver_api`、`streams-plan-api`、`interopJar`）进行，不得回退为反射直连或 `@Pseudo @Mixin` 硬耦合。
6. **避免把本地路径提交进仓库**：不要将本机启动器路径、调试存档或本地测试日志写入源码或文档。

## 提交与验证清单

在提交 Pull Request 前，请确认已完成：

```powershell
./gradlew test compileClientJava compileGametestJava interopJar remapJar --dependency-verification=strict
```

- [ ] 新增或修改的逻辑配有对应的 JUnit 单元测试（`src/test`）或 GameTest（`src/gametest`）。
- [ ] `local/plaincraft/greatwall/api/**` 签名如有变更，已同步评估跨模组调用方影响并更新 [API 文档](docs/api/reference.md)。
- [ ] 不存在未说明的新增外部依赖或绕过校验锁的临时改动。
- [ ] 若改动用户可见行为、配置或命令，已同步更新 `README.md` 与 `docs/`。

## 分支与 PR 流程

1. 从 `main` 拉取最新代码并创建特性或修复分支。
2. 保持提交粒度小而清晰，注释优先解释“为什么”与约束来源。
3. 提交 PR 时按 [PR 模板](.github/PULL_REQUEST_TEMPLATE.md) 填写变更范围、验证日志与兼容说明。
