# API 接入指南

## 1. 获取 `interopJar` 依赖

长城仓库的 `build.gradle` 定义了独立的 `interopJar` 任务，仅打包 `local/plaincraft/greatwall/api/**`（不含内部实现与资源，也不会参与运行时部署）：

```powershell
./gradlew interopJar
```

生成产物位于：

```text
build/interop/plaincraft-great-wall-interop.jar
```

该 JAR 仅包含 `WallBeaconApi` 与 `WallRoadApi` 两个公开静态门面类（Mojang 官方映射/通用接口层）。

## 2. 在消费方项目中声明编译依赖

### 情况 A：使用 `interopJar`（调用 `WallBeaconApi` / `WallRoadApi`）

在消费方（如道路模组或任务扩展模组）的 `build.gradle` 中以 `compileOnly` 引入，**切勿使用 `implementation` / `include` 将其打包进你的模组 JAR**：

```groovy
dependencies {
    // 仅在编译期提供类型检查；运行时由实际加载的长城主模组提供实现
    compileOnly files('../plaincraft-great-wall/build/interop/plaincraft-great-wall-interop.jar')
}
```

### 情况 B：仅通过 `roadweaver_api` SPI 通信（推荐解耦方向）

如果你的模组仅需查询长城预热是否完成，或消费 `"great_wall"` 方块预览，无需依赖 `interopJar`，直接依赖 **`roadweaver_api >= 1.2.0`** 中的：
- `net.shiroha233.roadweaver.api.outgoing.GreatWallReadinessRegistry`
- `net.shiroha233.roadweaver.api.outgoing.WorldgenPreviewApi`

## 3. 运行时软依赖隔离规范

如果长城对你而言是**可选依赖**（未在 `fabric.mod.json` 的 `depends` 中声明 `plaincraft_great_wall`）：

1. **绝不在主类或公共类签名中直接引用 `WallBeaconApi` / `WallRoadApi`**，否则在用户未安装长城时会触发 `NoClassDefFoundError`。
2. **用 `FabricLoader.getInstance().isModLoaded("plaincraft_great_wall")` 隔离到独立静态内部类或适配器类**：
   - JVM 仅在真正调用内部类方法时才加载该类，从而保证未安装长城时安全跳过。
3. **禁止使用 `@Pseudo @Mixin` 或 `Class.forName` 反射入侵长城内部类**：
   - 长城内部包（`lifecycle`、`planning`、`compat.road.WallRoadGuard` 等）不承诺签名稳定；请始终通过 `api.*` 或 `roadweaver_api` 调用。
