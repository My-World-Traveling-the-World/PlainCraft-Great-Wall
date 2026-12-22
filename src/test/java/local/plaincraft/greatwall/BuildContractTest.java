package local.plaincraft.greatwall;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class BuildContractTest {
    @Test
    void javaAndMinecraftTargetAreFrozen() {
        assertEquals(21, Runtime.version().feature());
        assertEquals(21, BuildContract.JAVA_VERSION);
        assertEquals("1.21.1", BuildContract.MINECRAFT_VERSION);
    }

    @Test
    void commonMetadataSeparatesClientEntrypoint() throws IOException {
        JsonObject metadata = resource("fabric.mod.json");
        assertEquals(BuildContract.MOD_ID, metadata.get("id").getAsString());
        JsonObject entrypoints = metadata.getAsJsonObject("entrypoints");
        assertEquals("local.plaincraft.greatwall.GreatWallMod",
                entrypoints.getAsJsonArray("main").get(0).getAsString());
        assertEquals("local.plaincraft.greatwall.client.GreatWallClient",
                entrypoints.getAsJsonArray("client").get(0).getAsString());
        assertFalse(entrypoints.has("fabric-gametest"));
        JsonObject dependencies = metadata.getAsJsonObject("depends");
        // 前置版本使用最低要求，允许兼容的补丁版本。
        assertEquals(">=0.19.3", dependencies.get("fabricloader").getAsString());
        assertEquals(">=0.116.14+1.21.1", dependencies.get("fabric-api").getAsString());
        assertFalse(dependencies.has("ftbquests"));
        assertFalse(dependencies.has("roadweaver"));
        assertFalse(dependencies.has("c2me"));
    }

    @Test
    void combinedModPackSupportsBothMinecraftPackFormats() throws IOException {
        JsonObject pack = resource("pack.mcmeta").getAsJsonObject("pack");
        assertEquals(BuildContract.RESOURCE_PACK_VERSION, pack.get("pack_format").getAsInt());
        JsonObject formats = pack.getAsJsonObject("supported_formats");
        assertTrue(formats.get("min_inclusive").getAsInt() <= BuildContract.RESOURCE_PACK_VERSION);
        assertTrue(formats.get("max_inclusive").getAsInt() >= BuildContract.DATA_PACK_VERSION);
    }

    /** 核对配置声明、条件插件和实际 Mixin 类的双向覆盖。 */
    @Test
    void everyMixinClassIsNamedByAConfiguration() throws IOException {
        JsonObject config = resource("plaincraft_great_wall.mixins.json");
        assertEquals("local.plaincraft.greatwall.mixin", config.get("package").getAsString(),
                "the mixin package must match the source tree the names are relative to");
        var declared = new java.util.HashSet<String>();
        for (var element : config.getAsJsonArray("mixins")) declared.add(element.getAsString());

        // C2ME 专用 Mixin 由插件按依赖是否存在决定加载。
        var pluginLoaded = java.util.Set.of("C2meGateMixin", "C2meFeatureSkipMixin");
        for (String name : pluginLoaded) {
            assertFalse(declared.contains(name),
                    name + " must be plugin-loaded, not listed: listing it would apply it unconditionally");
            declared.add(name);
        }

        // 配置必须登记条件插件，保证这些 Mixin 可达。
        assertEquals("local.plaincraft.greatwall.compat.c2me.ProbeMixinPlugin",
                config.get("plugin").getAsString(),
                "the conditional mixins are unreachable without their plugin");
        assertEquals(1, config.getAsJsonObject("injectors").get("defaultRequire").getAsInt(),
                "injectors must default to required, so a missing target fails loudly");

        var onDisk = new java.util.HashSet<String>();
        var directory = java.nio.file.Path.of("src/main/java/local/plaincraft/greatwall/mixin");
        assertTrue(java.nio.file.Files.isDirectory(directory),
                "the mixin source directory must exist; run this from the project root");
        try (var files = java.nio.file.Files.list(directory)) {
            files.filter(path -> path.toString().endsWith(".java"))
                    .forEach(path -> onDisk.add(path.getFileName().toString().replace(".java", "")));
        }

        var unregistered = new java.util.TreeSet<>(onDisk);
        unregistered.removeAll(declared);
        assertTrue(unregistered.isEmpty(),
                "these mixin classes would never be applied: " + unregistered);

        var dangling = new java.util.TreeSet<>(declared);
        dangling.removeAll(onDisk);
        assertTrue(dangling.isEmpty(),
                "these names are configured but have no class behind them: " + dangling);
    }

    /** 约束 Mixin 中静态辅助方法的可见性，避免应用到目标类时触发转换异常。 */
    @Test
    void mixinsDeclareNoNonPrivateStaticMethods() throws IOException {
        var violations = new java.util.TreeSet<String>();
        var staticMethod = java.util.regex.Pattern.compile(
                "(?m)^\\s*(?!private\\b)(?:public\\s+|protected\\s+)?static\\s+[\\w<>\\[\\].,?\\s]+\\s+(\\w+)\\s*\\(");
        for (var root : java.util.List.of(
                java.nio.file.Path.of("src/main/java/local/plaincraft/greatwall/mixin"),
                java.nio.file.Path.of("src/client/java/local/plaincraft/greatwall/client/mixin"))) {
            if (!java.nio.file.Files.isDirectory(root)) continue;
            try (var files = java.nio.file.Files.list(root)) {
                for (var file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    var text = java.nio.file.Files.readString(file, StandardCharsets.UTF_8);
                    // 去除块注释，避免把文档示例识别为方法声明。
                    var code = text.replaceAll("(?s)/\\*.*?\\*/", "");
                    var matcher = staticMethod.matcher(code);
                    while (matcher.find()) {
                        violations.add(file.getFileName() + "#" + matcher.group(1));
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "these mixin methods are static but not private; Mixin applies them to the target "
                        + "class and throws InvalidMixinException at load time, which crashes the "
                        + "server: " + violations);
    }

    /** 核对客户端和服务端 Mixin 包只包含已登记的 Mixin，避免普通类被隔离。 */
    @Test
    void mixinPackagesContainOnlyNamedMixins() throws IOException {
        assertMixinPackageIsClosed("plaincraft_great_wall.mixins.json", "src/main/java");
        assertMixinPackageIsClosed("plaincraft_great_wall.client.mixins.json", "src/client/java");
    }

    private void assertMixinPackageIsClosed(String configName, String sourceRoot) throws IOException {
        JsonObject config = resource(configName);
        String packageName = config.get("package").getAsString();
        var declared = new java.util.HashSet<String>();
        for (String key : java.util.List.of("mixins", "client", "server")) {
            if (!config.has(key)) continue;
            for (var element : config.getAsJsonArray(key)) declared.add(element.getAsString());
        }
        // 服务端包中的 C2ME 专用 Mixin 通过 ProbeMixinPlugin.getMixins() 登记。
        if ("local.plaincraft.greatwall.mixin".equals(packageName)) {
            declared.add("C2meGateMixin");
            declared.add("C2meFeatureSkipMixin");
        }

        var directory = java.nio.file.Path.of(sourceRoot,
                packageName.replace('.', java.io.File.separatorChar));
        assertTrue(java.nio.file.Files.isDirectory(directory),
                configName + " declares " + packageName + " but " + directory + " does not exist");

        var foreign = new java.util.TreeSet<String>();
        try (var files = java.nio.file.Files.list(directory)) {
            files.filter(path -> path.toString().endsWith(".java")).forEach(path -> {
                String simple = path.getFileName().toString().replace(".java", "");
                if (!declared.contains(simple)) foreign.add(simple);
            });
        }
        assertTrue(foreign.isEmpty(),
                "these classes sit in the mixin package " + packageName + " but are not mixins; Mixin will "
                        + "refuse to let ordinary code reference them, which crashes the moment they load. "
                        + "Move them to a non-mixin package: " + foreign);
    }

    /** 核对本模组引用的翻译键，并比较动态拼接键族在各语言中的成员集合。 */
    @Test
    void everyOwnedTranslationKeyExistsInEveryLanguage() throws IOException {
        var sourceRoots = java.util.List.of(
                java.nio.file.Path.of("src/main/java"),
                java.nio.file.Path.of("src/client/java"));
        var referenced = new java.util.TreeSet<String>();
        var stems = new java.util.TreeSet<String>();
        var pattern = java.util.regex.Pattern.compile("translatable\\(\\\"([^\\\"]+)\\\"\\)");
        for (var root : sourceRoots) {
            if (!java.nio.file.Files.isDirectory(root)) continue;
            try (var files = java.nio.file.Files.walk(root)) {
                for (var file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    var matcher = pattern.matcher(java.nio.file.Files.readString(file, StandardCharsets.UTF_8));
                    while (matcher.find()) {
                        String key = matcher.group(1);
                        if (!owned(key)) continue;
                        if (key.endsWith(".")) {
                            stems.add(key);
                        } else {
                            referenced.add(key);
                        }
                    }
                }
            }
        }
        assertFalse(referenced.isEmpty() && stems.isEmpty(),
                "no owned translation keys were found; the source layout moved");

        var languageDirectory = java.nio.file.Path.of(
                "src/client/resources/assets/plaincraft_great_wall/lang");
        assertTrue(java.nio.file.Files.isDirectory(languageDirectory),
                "the language directory must exist; run this from the project root");

        var shipped = new java.util.TreeMap<String, java.util.Set<String>>();
        try (var files = java.nio.file.Files.list(languageDirectory)) {
            for (var path : files.filter(path -> path.toString().endsWith(".json")).toList()) {
                var json = JsonParser.parseString(java.nio.file.Files.readString(path, StandardCharsets.UTF_8))
                        .getAsJsonObject();
                shipped.put(path.getFileName().toString(), json.keySet());
            }
        }
        assertFalse(shipped.isEmpty(), "no language files were found");

        for (var language : shipped.entrySet()) {
            var missing = new java.util.TreeSet<String>();
            for (String key : referenced) {
                if (!language.getValue().contains(key)) missing.add(key);
            }
            assertTrue(missing.isEmpty(),
                    language.getKey() + " is missing keys the code asks for, which would render as the raw key on "
                            + "screen with nothing logged: " + missing);
        }

        for (String stem : stems) {
            var expected = family(shipped.values().iterator().next(), stem);
            assertFalse(expected.isEmpty(),
                    "no shipped key belongs to " + stem + ", the family the code builds its keys from");
            for (var language : shipped.entrySet()) {
                assertEquals(expected, family(language.getValue(), stem),
                        language.getKey() + " carries a different set of keys for the family " + stem);
            }
        }
    }

    /** 返回指定前缀下实际发布的翻译键，例如 {@code …loading_progress.stage.}。 */
    private static java.util.TreeSet<String> family(java.util.Set<String> keys, String stem) {
        var members = new java.util.TreeSet<String>();
        for (String key : keys) {
            if (key.startsWith(stem)) members.add(key);
        }
        return members;
    }

    /** 按本模组使用的五类命名空间判断翻译键归属。 */
    private static boolean owned(String key) {
        return key.startsWith("plaincraft.great_wall.")
                || key.startsWith("config.plaincraft_great_wall")
                || key.startsWith("screen.plaincraft_great_wall")
                || key.startsWith("option.plaincraft_great_wall")
                || key.startsWith("text.plaincraft_great_wall");
    }

    /** 启动补建通过异步区块请求取结果，禁止调用会阻塞主线程的 {@code ServerChunkCache.getChunkFuture}。 */
    @Test
    void startupBackfillNeverUsesTheBlockingChunkRequest() throws IOException {
        var file = java.nio.file.Path.of(
                "src/main/java/local/plaincraft/greatwall/generation/WallBodyBackfill.java");
        assertTrue(java.nio.file.Files.isRegularFile(file),
                file + " is missing; this guard would pass while checking nothing");
        var code = java.nio.file.Files.readString(file, StandardCharsets.UTF_8)
                .replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("(?m)//.*$", "");
        assertFalse(code.contains(".getChunkFuture("),
                "ServerChunkCache.getChunkFuture blocks the server thread inside its own startup pump and "
                        + "deadlocks the world; use the ticket + getChunkFutureMainThread pair in requestChunk()");
        assertTrue(code.contains("greatwall$request("),
                "the non-blocking chunk request disappeared; the backfill cannot force a chunk without it");
        assertTrue(code.contains("deferGateToDrain("),
                "the gate handover disappeared; without it the startup pass holds the world for a corridor "
                        + "it cannot generate");
    }

    /** 启动阶段只发布道路保护，落块交给游戏内补建，并验证先恢复保护再放行道路的入口接线。 */
    @Test
    void startupPaintsNothingAndSeedsTheGuardBeforeOpeningTheGate() throws IOException {
        var backfill = java.nio.file.Path.of(
                "src/main/java/local/plaincraft/greatwall/generation/WallBodyBackfill.java");
        var text = java.nio.file.Files.readString(backfill, StandardCharsets.UTF_8);
        int start = text.indexOf("public static int paintPendingAtStartup(ServerLevel level) {");
        assertTrue(start >= 0, "paintPendingAtStartup moved; this guard would check nothing");
        int end = text.indexOf("\n    }", start);
        var pass = text.substring(start, end)
                .replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("(?m)//.*$", "");
        assertFalse(pass.contains("managedBlock("),
                "the startup pass must not wait: prepareLevels never ticks the chunk source, so the wait "
                        + "can never be satisfied. Paint loaded chunks only and defer the rest.");
        assertFalse(pass.contains("requestChunk("),
                "the startup pass must not request chunks; those requests cannot complete before the "
                        + "world ticks");

        var services = java.nio.file.Path.of(
                "src/main/java/local/plaincraft/greatwall/lifecycle/WorldServices.java");
        var pump = java.nio.file.Files.readString(services, StandardCharsets.UTF_8);
        assertFalse(pump.contains("paintPendingAtStartup("),
                "0.7.53 起启动期一律不画方块：墙交给进世界的 drain，启动期只标列不放方块。"
                        + "启动期画墙会让 prepareLevels 停在半画的走廊上（实测 8 分钟只推进 25%）。");
        // 只确认正式入口没有旁路，成功、缺失和读失败走独立行为回归。
        assertTrue(pump.contains(
                "StartupRoadProtection.finishAfterRestore(() -> WallBodyBackfill.seedRoadGuardFromPlans(server.overworld()))"));
    }

    /** 游戏内补建受每轮预算约束，区块请求通过后续轮次收取结果。 */
    @Test
    void drainNeverBlocksTheTickThread() throws IOException {
        var file = java.nio.file.Path.of(
                "src/main/java/local/plaincraft/greatwall/generation/WallBodyBackfill.java");
        var text = java.nio.file.Files.readString(file, StandardCharsets.UTF_8);
        int start = text.indexOf("public static void drain(ServerLevel level) {");
        assertTrue(start >= 0, "drain(ServerLevel) moved; this guard would check nothing");
        int end = text.indexOf("\n    }", start);
        assertTrue(end > start, "could not find the end of drain(ServerLevel)");
        int resume = text.indexOf("private static void advanceActive(", end);
        assertTrue(resume > end, "续建入口移走后应更新守卫");
        int resumeEnd = text.indexOf("\n    }", resume);
        assertTrue(resumeEnd > resume, "找不到续建入口结束位置");
        var code = (text.substring(start, end) + text.substring(resume, resumeEnd))
                .replaceAll("(?s)/\\*.*?\\*/", "")
                .replaceAll("(?m)//.*$", "");
        assertFalse(code.contains("managedBlock("),
                "drain() must never wait: it runs on the tick thread, and one slow chunk used to cost the "
                        + "player a frozen frame per attempt. Keep the request in flight and write it on a "
                        + "later drain instead.");
        assertFalse(code.contains("getChunkFuture("),
                "drain() must not use the blocking chunk request; see requestChunk");
        assertTrue(code.contains("MAX_DRAIN_CHECKS") && code.contains("DRAIN_BUDGET_NANOS"),
                "drain() lost its per-call bounds; a long queue would walk every key in one tick");
        assertTrue(code.contains("WallBackfillSlice.advance(cursor,"), "游戏内补建必须经过分批事务");
    }

    @Test
    void forcedWallChunkTicketsRequireAPlayerInTheOverworld() throws IOException {
        // 服务端尚无主世界玩家时，只处理自然加载的区块。
        var file = java.nio.file.Path.of("src/main/java/local/plaincraft/greatwall/generation/WallBodyBackfill.java");
        var code = java.nio.file.Files.readString(file, StandardCharsets.UTF_8)
                .replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        var calls = java.util.regex.Pattern.compile("\\brequestChunk\\s*\\(").matcher(code).results().count();
        assertEquals(2, calls, "只有定义和唯一游戏内申请点，不能绕过玩家判据");
        assertTrue(code.matches("(?s).*boolean mayLoadChunks = FORCE_LOAD\\.get\\(\\) && !level\\.players\\(\\)\\.isEmpty\\(\\);"
                + ".*if \\(mayLoadChunks && state\\.requests\\.size\\(\\) < MAX_DRAIN_REQUESTS"
                + ".*StartupRequest request = requestChunk\\(level, key, \"drain\"\\);.*"),
                "启动结束但还没有玩家时，长城不能主动申请 FULL 区块");
    }

    /** 行为由端口测试覆盖，此处核对实际生产入口和结案接线。 */
    @Test void firstPaintingUsesPublishedPlanAndOnlyCompleteSweepSettles() throws IOException {
        String root="src/main/java/local/plaincraft/greatwall/generation/";
        String backfill=java.nio.file.Files.readString(java.nio.file.Path.of(root+"WallBodyBackfill.java"));
        String feature=java.nio.file.Files.readString(java.nio.file.Path.of(root+"WallFeature.java"));
        // 分别核对特征入口与补建事务入口的正式接线。
        assertTrue(feature.contains("PublishedPlanPainter.paint(plan,"));
        assertTrue(backfill.contains("new WallSettlementCursor<>(plan,"));
        assertTrue(backfill.contains("return createSettlementWorld(level,chunk,key,plan);"));
        for(String code:java.util.List.of(backfill,feature)) {
            assertFalse(code.contains("beforeStates"));
            assertFalse(code.contains("canReplace(current)"));
            assertFalse(code.contains("replaceable(current)"));
            assertTrue(code.contains("existingMarker.complete()")||code.contains("marker.complete()"));
            assertTrue(code.contains("PublishedPlanPainter.preserveCompleted("));
            assertTrue(code.contains("planHash(),plan.hash())"));
            assertTrue(code.contains("WallPlanSupport.writeMarkers(chunk,plan,complete)"));
        }
        assertTrue(backfill.contains("result.complete() ? Status.SETTLED : Status.PENDING"));
        assertTrue(backfill.contains("return level.setBlock(new BlockPos(p.x(),p.y(),p.z()),target,flags)"));
        assertTrue(backfill.contains("updateFlags(authored,target.getLightEmission())"));
        assertTrue(feature.contains("WallBodyBackfill.enqueueUnfinished(server, plan.owner())"));
    }

    /** 核对生产工厂共享跨通道缓存，并在退出路径释放缓存。 */
    @Test void productionSamplingSharesSessionCacheAndReleasesItOnClose() throws IOException {
        var root=java.nio.file.Path.of("src/main/java/local/plaincraft/greatwall");
        String inputs=java.nio.file.Files.readString(root.resolve("lifecycle/ProductionInputs.java"));
        String session=java.nio.file.Files.readString(root.resolve("lifecycle/ProductionSession.java"));
        String oracle=java.nio.file.Files.readString(root.resolve("terrain/CpuTerrainOracle.java"));
        String sampler=java.nio.file.Files.readString(root.resolve("terrain/NoiseSurfaceSampler.java"));
        assertTrue(inputs.contains("frozen.sharedFactory()"));
        assertTrue(inputs.contains("factory.close()"));
        assertTrue(session.contains("frozenInputs.close()"));
        assertTrue(oracle.contains("new CpuTerrainOracle(frozen,cache)"));
        String compactOracle = oracle.replaceAll("\\s+", "");
        assertTrue(compactOracle.contains(
                "newNoiseSurfaceSampler(randomState,noise,settings,frozen.fluidPicker(),shared)"));
        assertTrue(sampler.contains("cache=ownsCache ? new SessionCellCache<>(CACHE_CELLS) : shared"));
        assertFalse(sampler.contains("identityHashCode"));
        assertFalse(sampler.contains("SHARED"));
    }

    private static JsonObject resource(String name) throws IOException {
        var stream = BuildContractTest.class.getClassLoader().getResourceAsStream(name);
        assertNotNull(stream, name);
        try (var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }
}
