package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.stream.IntStream;
import local.plaincraft.greatwall.component.S1TemplateSet;
import local.plaincraft.greatwall.generation.ChunkPlanCompiler;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.terrain.RealizationPlanner;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.persistence.ChunkEvidenceStore;
import local.plaincraft.greatwall.persistence.StartupProofCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PlanningChunkCompilerRealizationTest {
    private static final String DIM = "minecraft:overworld";
    private static final String HASH = "a".repeat(64);
    private static final int SEAM = 8;
    private static final int WALK_Y = 84;

    @Test void legacyFoundationRevisionSurvivesAnInterruptedPublishAndReopensOnce(@TempDir java.nio.file.Path root)
            throws java.io.IOException {
        var old = fixtureRecipe();
        var recipe = new WorldRecipe(old.instance(), old.wallId(), old.seed(), DIM, old.frozenSpawn(), old.axis(),
                old.bounds(), new GenerationConfig(22, 11, 2048, 4, 150000, 256, 512, 64L << 20, 64L << 20,
                32L << 20, HASH), HASH, HASH, HASH, HASH);
        var plans = List.of(segment(0), segment(1));
        var terrain = FineHeightIndex.of(List.of(new WallFinePlanner.FineColumn(0, 0, 0, AnalyticTerrainOracle.dry(61))), true);
        var owner = new ChunkKey(DIM, 0, 0);
        var empty = new ChunkPlanCompiler().compile(owner, HASH, List.of(), Map.of());
        var repaired = compile(new PlanWindow(plans), samples(), 64, 2).get(owner);
        assertFalse(repaired.voxels().isEmpty());
        var store = ChunkEvidenceStore.production(root.resolve("evidence"));
        store.persistPlan(empty);
        // 旧格式索引与新版共享世界和施工凭据，缺口从空计划变成真实墙体。
        new StartupProofCache(root, old, plans, terrain, () -> {}).published(Map.of(owner, empty.hash()));
        var upgrading = new StartupProofCache(root, recipe, plans, terrain, () -> {});
        assertNull(upgrading.restore(owner));
        assertTrue(upgrading.reviseFoundation(repaired));
        var retry = new StartupProofCache(root, recipe, plans, terrain, () -> {});
        assertTrue(retry.reviseFoundation(repaired));
        retry.published(Map.of(owner, repaired.hash()));
        var reopened = new StartupProofCache(root, recipe, plans, terrain, () -> {});
        assertEquals(repaired.hash(), reopened.restore(owner).plan().hash());
        assertTrue(reopened.additionsOnly(owner));
        assertFalse(reopened.reviseFoundation(repaired));
    }

    @Test void reloadRestoresBothSidesOfASeamAndRejectsDifferentInputs(@TempDir java.nio.file.Path root)
            throws java.io.IOException {
        var window = new PlanWindow(List.of(segment(0), segment(1)));
        var heights = samples();
        var store = ChunkEvidenceStore.production(root.resolve("evidence"));
        var first = compile(window, heights, 64, 2);
        var hashes = new HashMap<ChunkKey, String>();
        for (var plan : first.values()) {
            store.persistPlan(plan);
            hashes.put(plan.owner(), plan.hash());
        }
        var cache = new StartupProofCache(root, fixtureRecipe(), window.plans(), heights, () -> {});
        var seam = new ChunkKey(DIM, 0, 0);
        assertNull(cache.restore(seam));
        cache.published(hashes);
        var reopened = new StartupProofCache(root, fixtureRecipe(), window.plans(), heights, () -> {});
        var restored = new HashMap<ChunkKey, ChunkWritePlan>();
        var compiler = new PlanningChunkCompiler(input -> fail("命中凭证后不应重新解析构件"),
                new ChunkPlanCompiler(), heights, List.of());
        var report = compiler.compileStartup(window, HASH, DIM, null,
                proof -> {
                    assertFalse(proof.buffered(), "命中凭证后不应重新编码");
                    assertDoesNotThrow(() -> store.persistPrepared(proof));
                    restored.put(proof.plan().owner(), proof.plan());
                }, () -> {}, reopened);
        assertEquals(0, report.failed());
        assertEquivalent(first, restored);
        assertNull(new StartupProofCache(root, fixtureRecipe(), window.plans(), overlappingHeights(), () -> {}).restore(seam));
        assertNull(new StartupProofCache(root, fixtureRecipe(), List.of(segment(0)), heights, () -> {}).restore(seam));
        hashes.put(seam, "b".repeat(64));
        cache.published(hashes);
        var partial = new StartupProofCache(root, fixtureRecipe(), window.plans(), heights, () -> {});
        assertNull(partial.restore(seam));
        restored.clear();
        var mixed = new PlanningChunkCompiler(realization(), new ChunkPlanCompiler(), heights, List.of());
        var repaired = mixed.compileStartup(window, HASH, DIM, null,
                proof -> restored.put(proof.plan().owner(), proof.plan()), () -> {}, partial);
        assertEquals(0, repaired.failed());
        assertEquivalent(first, restored);
    }

    @Test void exactStartupKeyFollowsResolvedColumnsAcrossWorkerAndCacheOrder(@TempDir java.nio.file.Path root) {
        var recipe = fixtureRecipe();
        var plans = List.of(segment(0));
        var key = new ChunkKey(DIM, 0, 0);
        var a = new WallFinePlanner.FineColumn(3, -2, 2, AnalyticTerrainOracle.dry(65), 512L, 1, -2);
        var b = new WallFinePlanner.FineColumn(-8, 1, -1, AnalyticTerrainOracle.dry(67));
        var otherOwner = new WallFinePlanner.FineColumn(3, -2, -4, a.sample(), 1024L, 7, -2);
        var changed = new WallFinePlanner.FineColumn(3, -2, 2, AnalyticTerrainOracle.dry(66));
        var initial = FineHeightIndex.of(List.of(a, b), true);
        var first = new StartupProofCache(root, recipe, plans, initial, () -> {});
        first.published(Map.of(key, HASH));
        var hit = FineHeightIndex.of(List.of(b, otherOwner), true);
        assertTrue(new StartupProofCache(root, recipe, plans, hit, () -> {}).available());
        var miss = FineHeightIndex.of(List.of(b, changed), true);
        assertFalse(new StartupProofCache(root, recipe, plans, miss, () -> {}).available());
        var sections = FineHeightIndex.of(List.of(a, b), false);
        var ordered = new StartupProofCache(root, recipe, plans, sections, () -> {});
        assertFalse(ordered.available());
        ordered.published(Map.of(key, HASH));
        var reversed = FineHeightIndex.of(List.of(b, a), false);
        assertFalse(new StartupProofCache(root, recipe, plans, reversed, () -> {}).available());
    }

    @Test void reopenUsesTheFinalSurveyWinnerForDuplicateExactColumns(@TempDir java.nio.file.Path root) {
        var recipe = fixtureRecipe();
        var plans = List.of(segment(0));
        var key = new ChunkKey(DIM, 0, 0);
        var file = root.resolve("columns.bin");
        var early = new WallFinePlanner.FineColumn(-9, -1, 0, AnalyticTerrainOracle.dry(62));
        var selected = new WallFinePlanner.FineColumn(-9, -1, 0, AnalyticTerrainOracle.dry(64));
        var outside = new WallFinePlanner.FineColumn(42, 19, 0, AnalyticTerrainOracle.dry(70));
        var ground = FineHeightIndex.of(List.of(selected), true);
        var index = new StartupProofCache(root, recipe, plans, ground, () -> {});
        index.published(Map.of(key, HASH));
        try (var persistence = new FineSamplePersistence(FineSampleCache.load(file, "world"), Runnable::run)) {
            assertTrue(persistence.accept(List.of(early, outside)));
            assertTrue(persistence.accept(List.of(selected)));
            assertTrue(persistence.finish(ground).join());
        }
        var saved = FineSampleCache.load(file, "world");
        assertEquals(2, saved.size());
        assertEquals(outside.sample(), saved.get(42, 19));
        var reloaded = new WallFinePlanner.FineColumn(-9, -1, 0, saved.get(-9, -1));
        var reopened = FineHeightIndex.of(List.of(reloaded), true);
        assertTrue(new StartupProofCache(root, recipe, plans, reopened, () -> {}).available());
        var changed = FineHeightIndex.of(List.of(early), true);
        assertFalse(new StartupProofCache(root, recipe, plans, changed, () -> {}).available());
    }

    @Test void completeOwnerKeepsBothRealWallHalvesAcrossCompileBatches() {
        // 段界落在区块中间：若编译只保留一个段，区块仍存在，但另一半墙会消失。
        var window = new PlanWindow(List.of(segment(0), segment(1)));
        var samples = samples();
        var whole = compile(window, samples, Integer.MAX_VALUE, 1);
        var batched = compile(window, samples, 3, 2);
        var seam = new ChunkKey(DIM, 0, 0);
        var witness = whole.get(seam);
        assertNotNull(witness, "接缝区块必须确实产出施工计划");
        assertTrue(witness.voxels().stream().anyMatch(v -> v.pos().x() == SEAM - 1 && v.component().kind() == SiteKind.WALL));
        assertTrue(witness.voxels().stream().anyMatch(v -> v.pos().x() == SEAM && v.component().kind() == SiteKind.WALL));
        assertTrue(witness.voxels().stream().map(VoxelIntent::component).distinct().count() >= 2, "两侧必须来自不同墙体单元");
        assertTrue(witness.voxels().stream().anyMatch(v -> v.pos().equals(new Point3i(SEAM, 54, 5))
                && v.part() == Part.FOUNDATION), "接缝下一单元必须保留弧长边界上的深填土");
        // 用旧整窗截面输入生成的完整计划锁住地基、墙体、覆盖和施工前证明。
        assertEquals("136663182adf32f52642d84127d1cbc0523de11aab237a3c819fdb4affd0193f", witness.hash());
        assertEquals(witness.voxels().size(), witness.proofs().size());
        assertTrue(whole.values().stream().filter(plan -> !plan.voxels().isEmpty()).count() > 3, "确实跨越多个批次");
        assertEquals(whole.keySet(), batched.keySet());
        whole.forEach((key, expected) -> assertArrayEquals(CanonicalCodec.writePlan(expected),
                CanonicalCodec.writePlan(batched.get(key)), key.toString()));
    }

    @Test void remoteChunkRefreshKeepsBothHalvesOfTheRealWallAtTheSeam() {
        var plans = new PlanWindow(List.of(segment(0), segment(1)));
        var heights = overlappingHeights();
        var whole = compiler(heights, false).compileWindow(plans, HASH, DIM);
        var refreshed = new HashMap<ChunkKey, ChunkWritePlan>();
        var report = compiler(heights, false).compileRemote(plans, HASH, DIM, 1,
                plan -> refreshed.put(plan.owner(), plan), () -> {});
        assertEquals(0, report.failed());
        var expectedOwners = PlanningOwnerIndex.prepare(plans, HASH, DIM, new CoveragePlanner()).stream()
                .filter(owner -> owner.cells().stream().anyMatch(cell -> cell.plan().geometry().key().index() == 1))
                .map(PlanningOwnerIndex.OwnerWork::owner).collect(java.util.stream.Collectors.toSet());
        assertEquals(expectedOwners, refreshed.keySet());
        var seam = refreshed.get(new ChunkKey(DIM, 0, 0));
        assertNotNull(seam);
        assertTrue(seam.voxels().stream().anyMatch(v -> v.pos().x() == SEAM - 1));
        assertTrue(seam.voxels().stream().anyMatch(v -> v.pos().x() == SEAM));
        refreshed.forEach((key, actual) -> assertArrayEquals(CanonicalCodec.writePlan(whole.get(key)),
                CanonicalCodec.writePlan(actual), key.toString()));
    }

    @Test void realRemoteSeamRevisionSurvivesPersistenceAndReopening(@TempDir java.nio.file.Path root)
            throws Exception {
        var window = new PlanWindow(List.of(segment(0), segment(1)));
        var initial = compiler(samples(), false).compileWindow(window, HASH, DIM);
        var store = ChunkEvidenceStore.production(root);
        for (var plan : initial.values()) store.persistPlan(plan);
        var revised = new HashMap<ChunkKey, ChunkWritePlan>();
        var report = compiler(overlappingHeights(), false).compileRemote(window, HASH, DIM, 1,
                plan -> revised.put(plan.owner(), plan), () -> {});
        assertEquals(0, report.failed());
        var seam = new ChunkKey(DIM, 0, 0);
        assertNotEquals(initial.get(seam).hash(), revised.get(seam).hash(),
                "补采后的真实地基必须改变接缝计划，不能用等价重放掩盖修订失败");
        for (var entry : revised.entrySet()) {
            var previous = initial.get(entry.getKey());
            assertNotNull(previous);
            store.revisePlan(entry.getValue(), previous.hash());
        }
        var reopened = ChunkEvidenceStore.production(root);
        for (var entry : initial.entrySet()) {
            var expected = revised.getOrDefault(entry.getKey(), entry.getValue());
            assertArrayEquals(CanonicalCodec.writePlan(expected),
                    CanonicalCodec.writePlan(reopened.readPlan(entry.getKey()).orElseThrow()));
        }
        var changed = reopened.readPlan(seam).orElseThrow();
        assertTrue(changed.voxels().stream().anyMatch(v -> v.pos().x() == SEAM - 1));
        assertTrue(changed.voxels().stream().anyMatch(v -> v.pos().x() == SEAM));
        assertEquals(changed.metadata(), revised.get(seam).metadata());
        assertThrows(java.io.IOException.class, () -> store.persistPlan(initial.get(seam)));
    }

    @Test void independentOwnerWindowsPreserveTheRealSeamAndIsolateFailedOwners() {
        var plans = new PlanWindow(List.of(segment(0), segment(1)));
        // 给沿线重复经过的列加入冲突样本；只从本窗所属段取样会漏掉前一截面的获胜值。
        var heights = overlappingHeights();
        var healthy = compile(plans, heights, 64, 2);
        var seam = new ChunkKey(DIM, 0, 0);
        var work = PlanningOwnerIndex.prepare(plans, HASH, DIM, new CoveragePlanner());
        var seamWork = work.stream().filter(owner -> owner.owner().equals(seam)).findFirst().orElseThrow();
        assertEquals(List.of(0L, 1L), seamWork.cells().stream().map(cell -> cell.plan().geometry().key().index())
                .distinct().toList(), "区块工作项必须含接缝两侧的段");
        assertEquals(healthy.keySet(), new HashSet<>(work.stream().map(PlanningOwnerIndex.OwnerWork::owner).toList()));

        var split = compilePartitions(work, heights, false);
        assertEquivalent(healthy, split);
        var witness = split.get(seam);
        assertNotNull(witness);
        assertTrue(witness.voxels().stream().anyMatch(v -> v.pos().x() == SEAM - 1 && v.component().kind() == SiteKind.WALL));
        assertTrue(witness.voxels().stream().anyMatch(v -> v.pos().x() == SEAM && v.component().kind() == SiteKind.WALL));

        var wholeWithFailure = compiler(heights, true).compileWindow(plans, HASH, DIM, null, 64, 2);
        var splitWithFailure = compilePartitions(work, heights, true);
        var expectedFailures = new HashSet<>(healthy.keySet());
        expectedFailures.removeAll(wholeWithFailure.keySet());
        // 取证跨度超过一个单元，左端缺证据可让接缝拒绝，但不能影响远端的完整墙体。
        assertTrue(expectedFailures.contains(seam));
        var surviving = wholeWithFailure.get(new ChunkKey(DIM, 6, 0));
        assertNotNull(surviving);
        assertTrue(surviving.voxels().stream().anyMatch(v -> v.component().kind() == SiteKind.WALL));
        var failed = new HashSet<>(healthy.keySet());
        failed.removeAll(splitWithFailure.keySet());
        assertEquals(expectedFailures, failed);
        assertEquivalent(wholeWithFailure, splitWithFailure);
    }

    @Test void legacySectionsKeepDifferentEvidenceAndCannotInventSupportFromHeights() {
        var plans = new PlanWindow(List.of(segment(0), segment(1)));
        var shared = sampleSeam(plans, true);
        var reset = sampleSeam(plans, false);
        assertTrue(shared.size() > 0);
        assertEquals(shared.size(), reset.size());
        assertEquals(new HashSet<>(shared.columns().stream().map(c -> new Point3i(c.x(), 0, c.z())).toList()),
                new HashSet<>(reset.columns().stream().map(c -> new Point3i(c.x(), 0, c.z())).toList()));
        assertEquals(64, shared.at(SEAM - 1, 5).groundTopY(), "先认领的窄截面只能用邻列回填");
        assertEquals(68, reset.at(SEAM - 1, 5).groundTopY(), "重复认领的宽截面遇水后会实测该列");

        // 独立认领留下两份 XZ 相同的截面证据，尽管覆盖列集合不变。
        var leftOwned = shared.orderedColumns().stream().filter(c -> c.x() == SEAM - 1 && c.z() == 5).toList();
        var bothOwned = reset.orderedColumns().stream().filter(c -> c.x() == SEAM - 1 && c.z() == 5).toList();
        assertEquals(1, leftOwned.size());
        assertEquals(2, bothOwned.size());
        assertEquals(127L * 256L, leftOwned.getFirst().globalSQ8());
        assertEquals(leftOwned.getFirst(), bothOwned.getFirst());

        // 旧路线的插值只有高度，不能把它带入正式施工时继续伪造三层石质支撑。
        var foundationShared = WallFoundationPlanner.plan(shared.orderedColumns());
        var foundationReset = WallFoundationPlanner.plan(reset.orderedColumns());
        assertNotEquals(foundationShared, foundationReset);
        assertTrue(shared.at(SEAM - 1, 5).foundationSupport().isEmpty());
        assertEquals(ProbeKind.NO_SUPPORT, new SurfaceProbe().probe(
                new PlanningColumnView(SEAM - 1, 5, shared.at(SEAM - 1, 5)), WALK_Y,
                new DimensionBounds(0, 128, 29_999_000)).kind());
        var seam = new ChunkKey(DIM, 0, 0);
        var gaps = new ArrayList<BreakInterval>();
        var real = realization();
        var whole = new PlanningChunkCompiler(input -> {
            var result = real.resolve(input);
            gaps.addAll(result.breaks());
            return result;
        }, new ChunkPlanCompiler(), shared, List.of()).compileWindow(plans, HASH, DIM, null, 64, 1).get(seam);
        var splitGaps = new ArrayList<BreakInterval>();
        var splitReal = realization();
        var split = new PlanningChunkCompiler(input -> {
            var result = splitReal.resolve(input);
            splitGaps.addAll(result.breaks());
            return result;
        }, new ChunkPlanCompiler(), reset, List.of()).compileWindow(plans, HASH, DIM, null, 64, 1).get(seam);
        assertNotNull(whole);
        assertNotNull(split);
        assertTrue(gaps.stream().anyMatch(gap -> gap.reason() == BreakReason.NO_SUPPORT
                && gap.scope() == BreakScope.REALIZED));
        assertTrue(whole.voxels().stream().noneMatch(v -> v.component().kind() == SiteKind.WALL));
        assertTrue(splitGaps.stream().anyMatch(gap -> gap.reason() == BreakReason.NO_SUPPORT
                && gap.scope() == BreakScope.REALIZED));
        assertTrue(split.voxels().stream().noneMatch(v -> v.component().kind() == SiteKind.WALL));
        // 高度和归属仍不同；两种旧路线均缺原始承重，正式精确足迹的可施工性由跨段实墙回归另验。
    }

    /** 走两段生产游标，离线只替换地形；跨段正反向的调度不在此夹具中模拟。 */
    private static FineHeightIndex sampleSeam(PlanWindow plans, boolean shareClaims) {
        var claims = new HashSet<Long>();
        var evidence = new FineSampleEvidence(new FineSamplePersistence(FineSampleCache.none(), Runnable::run));
        try (var oracle = new AnalyticTerrainOracle((x, z) -> {
            if (x == SEAM - 1 && Math.abs(z) == WallFinePlanner.LATERAL) return AnalyticTerrainOracle.water(65, 62);
            return AnalyticTerrainOracle.dry(x == SEAM - 1 && z == 5 ? 68 : 64);
        }, true)) {
            for (var plan : plans.plans()) {
                var key = plan.geometry().key();
                var points = IntStream.rangeClosed(0, 128).mapToObj(x -> new Point2q(
                        plan.geometry().points().getFirst().xQ8() + 256L * x, 0)).toList();
                var route = new RouteShape(key, points, IntStream.rangeClosed(0, 128).mapToObj(x -> 256L * x).toList(),
                        plan.geometry().start(), plan.geometry().end(), 0, 0, 0, HASH);
                if (!shareClaims) claims.clear();
                var cursor = new WallFinePlanner.Cursor(route, oracle, 0, points.size(), FineSampleCache.none(),
                        ignored -> false, new HashMap<>(), claims, false, plan.prefix().lengthBeforeQ8(),
                        1, new FineSamplePlan.Rules(FineSamplePlan.Mode.AUTO, 4, 3, true, 0));
                while (WallFinePlanner.advance(cursor, 64) != WorkState.DONE) { }
                var columns = WallFinePlanner.finish(cursor);
                assertFalse(columns.isEmpty(), "两个墙段都应贡献证据");
                assertTrue(evidence.accept(WallFinePlanner.sampleOrder(route, 0, points.size()), columns, List.of()));
            }
        }
        return evidence.finish();
    }

    private static Map<ChunkKey, ChunkWritePlan> compilePartitions(List<PlanningOwnerIndex.OwnerWork> work,
            FineHeightIndex heights, boolean failLeft) {
        var split = new HashMap<ChunkKey, ChunkWritePlan>();
        var context = new PlanningCompileContext(heights, List.of());
        var columns = new PlanningColumnProvider(heights);
        int windowSize = 7;
        assertTrue(work.size() > windowSize * 2 && work.size() % windowSize != 0, "须跨窗且经过不满尾窗");
        for (int start = 0; start < work.size(); start += windowSize) {
            var window = work.subList(start, Math.min(start + windowSize, work.size()));
            var allowed = new HashSet<>(window.stream().map(PlanningOwnerIndex.OwnerWork::owner).toList());
            // 用单元完整取证区块裁切桶，每窗新建构件实现器，防止上一个分窗的缓存掩盖丢证据。
            var captureOwners = window.stream().flatMap(owner -> owner.cells().stream())
                    .flatMap(cell -> cell.captureOwners().stream()).distinct().toList();
            var compiler = new PlanningChunkCompiler(resolver(failLeft), new ChunkPlanCompiler(),
                    columns.restrict(captureOwners), context);
            compiler.compileOwners(window, HASH, null, 3, 2, plan -> {
                assertTrue(allowed.remove(plan.owner()), "只能交付当前窗的区块一次");
                assertNull(split.put(plan.owner(), plan), "每个区块跨窗只能发布一次");
            });
        }
        return split;
    }

    private static void assertEquivalent(Map<ChunkKey, ChunkWritePlan> whole, Map<ChunkKey, ChunkWritePlan> split) {
        assertEquals(whole.keySet(), split.keySet());
        whole.forEach((owner, expected) -> {
            var actual = split.get(owner);
            assertEquals(expected.metadata().coverageHash(), actual.metadata().coverageHash(), owner.toString());
            assertArrayEquals(CanonicalCodec.writePlan(expected), CanonicalCodec.writePlan(actual), owner.toString());
        });
    }

    @Test void overlappingSamplesKeepDifferentRulesForEvidenceAndFoundation() {
        var work = new PlanWindow(List.of(segment(0), segment(1)));
        var heights = overlappingHeights();
        assertEquals(54, heights.at(SEAM, 5).groundTopY());
        var resolver = realization();
        int[] visited = {0};
        var compiler = new PlanningChunkCompiler(input -> {
            // 编译器会捕获断言异常并结案为失败区块，因此外部还要比对发布数量和实墙。
            assertEquals(53, input.foundationFloor().get(((long) SEAM << 32) | 5));
            if (input.key().arcCell() == 2 && input.plans().plans().getFirst().geometry().key().index() == 1) {
                assertTrue(input.foundations().stream().flatMap(section -> section.fills().stream())
                        .anyMatch(fill -> fill.x() == SEAM && fill.z() == 5 && fill.surfaceY() == 54));
                visited[0]++;
            }
            return resolver.resolve(input);
        }, new ChunkPlanCompiler(), heights, List.of());
        var result = compiler.compileWindow(work, HASH, DIM, null, 7, 1);
        assertEquals(compile(work, heights, 64, 1).keySet(), result.keySet());
        assertTrue(visited[0] > 0);
        assertTrue(result.get(new ChunkKey(DIM, 0, 0)).voxels().stream().anyMatch(v -> v.part() == Part.FOUNDATION));
    }

    @Test void scopedEvidenceKeepsGlobalCoverageBoundsAndProtectionIdentity() {
        var samples = new ArrayList<>(overlappingHeights().orderedColumns());
        // 远处样本不应被带入本窗列图，但它仍决定整窗覆盖的低、高边界。
        samples.add(new WallFinePlanner.FineColumn(2048, 0, 0, new ColumnSample(-28,
                OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains", Quality.REFERENCE, false)));
        samples.add(new WallFinePlanner.FineColumn(2049, 0, 0, new ColumnSample(140,
                OptionalInt.empty(), OptionalInt.empty(), "minecraft:plains", Quality.REFERENCE, false)));
        var index = FineHeightIndex.of(samples);
        var distant = new Bounds(2048, 40, 0, 2052, 70, 4);
        var nearby = new Bounds(SEAM, 60, 6, SEAM + 3, 90, 9);
        var context = new PlanningCompileContext(index, List.of(distant, nearby));
        var plans = new PlanWindow(List.of(segment(0), segment(1)));
        var work = PlanningOwnerIndex.prepare(plans, HASH, DIM, new CoveragePlanner()).stream()
                .filter(owner -> owner.owner().equals(new ChunkKey(DIM, 0, 0))).findFirst().orElseThrow()
                .cells().stream().filter(cell -> cell.cell().arcCell() == 2).findFirst().orElseThrow();
        var columns = new PlanningColumnProvider(index).restrict(work.captureOwners()).columnsFor(work.captureOwners());
        var input = context.input(work, columns);
        assertFalse(input.columns().containsKey(new Point3i(2048, 0, 0)));
        assertEquals(54, input.columns().get(new Point3i(SEAM, 0, 5)).highestNonPlantFeet());
        assertEquals(53, input.foundationFloor().get(((long) SEAM << 32) | 5));

        // 覆盖缺少邻近站时走垂直包络兜底；直接验证其读范围及覆盖版本都用整窗口径。
        var coverage = new CoveragePlanner();
        var fallbackOwner = new ChunkKey(DIM, 64, 0);
        var reference = coverage.forChunk(fallbackOwner, plans, new DimensionBounds(-92, 204, 29_999_000));
        var actual = coverage.forChunk(fallbackOwner, plans, context.bounds());
        assertEquals(List.of(-128, 0, 128), actual.tileBases());
        assertEquals(reference, actual);
        assertEquals(List.of(distant, nearby), input.protectedBounds());
        var canonical = List.of(distant.toString(), nearby.toString()).stream().sorted().toList().toString();
        assertEquals(DeterministicHash.sha256(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                input.protectionHash());
    }

    private static FineHeightIndex overlappingHeights() {
        var original = samples().orderedColumns();
        var columns = new ArrayList<>(original);
        // 后一截面折回同一 XZ；坐标择高保留 54，地基仍按后一个弧长采用 53。
        var flat = original.getFirst().sample();
        var low = AnalyticTerrainOracle.dry(53);
        long arc = 192L * 256;
        columns.add(new WallFinePlanner.FineColumn(SEAM, 0, 0, flat, arc, SEAM, 0));
        columns.add(new WallFinePlanner.FineColumn(SEAM, 5, 5, low, arc, SEAM, 0));
        return FineHeightIndex.of(columns);
    }

    private static PlanningChunkCompiler compiler(FineHeightIndex heights, boolean failLeft) {
        return new PlanningChunkCompiler(resolver(failLeft), new ChunkPlanCompiler(), heights, List.of());
    }

    private static PlanningChunkCompiler.CellResolver resolver(boolean failLeft) {
        var real = realization();
        return input -> {
            if (failLeft && input.key().arcCell() == 0) throw new WallFailure(FailureCode.T0_MISSING, "左端缺证据");
            return real.resolve(input);
        };
    }

    private static Map<ChunkKey, ChunkWritePlan> compile(PlanWindow window, FineHeightIndex samples,
            int batchSize, int workers) {
        return new PlanningChunkCompiler(realization(), new ChunkPlanCompiler(), samples, List.of())
                .compileWindow(window, HASH, DIM, null, batchSize, workers);
    }

    private static WorldRecipe fixtureRecipe() {
        var spawn = new Point3i(SEAM - 128, 64, 0);
        return new WorldRecipe(new UUID(0, 1), "fixture", 3, DIM, spawn, new Axis(spawn, 1 << 30, 0),
                new DimensionBounds(0, 128, 29_999_000),
                new GenerationConfig(1, 1, 2048, 4, 150000, 256, 512, 64L << 20, 64L << 20, 32L << 20, HASH),
                HASH, HASH, HASH, HASH);
    }

    private static RealizationPlanner realization() {
        var recipe = fixtureRecipe();
        // 使用真实墙体模板、取证、构件冲突解析和编码，只有世界地形是离线夹具。
        return new RealizationPlanner(recipe, new SurfaceProbe(), S1TemplateSet.create(recipe.seed()));
    }

    private static SegmentPlan segment(int index) {
        int start = SEAM + (index - 1) * 128;
        long prefix = index * 128L * 256;
        var stations = new ArrayList<Station>();
        for (int x = 0; x <= 128; x += 4) {
            stations.add(new Station(prefix + x * 256L, new Point2q((start + x) * 256L, 0), WALK_Y, 0));
        }
        var a = new Boundary(index, stations.getFirst().point(), WALK_Y, HASH);
        var b = new Boundary(index + 1, stations.getLast().point(), WALK_Y, HASH);
        var geometry = new SegmentGeometry(new SegmentKey(HASH, DIM, index), List.of(a.point(), b.point()),
                List.of(0L, 128L * 256), List.of(), Optional.empty(), a, b, 0, 0, HASH);
        return new SegmentPlan(geometry, new PrefixSummary(index, prefix, Optional.empty(), HASH),
                new StationTable(stations, List.of(), HASH), List.of(), HASH);
    }

    private static FineHeightIndex samples() {
        var columns = new ArrayList<WallFinePlanner.FineColumn>();
        var flat = AnalyticTerrainOracle.dry(64);
        // 比自然承重基准低 10 格，仍在真实探针的寻底范围内，不能把无承重导致的拒绝混入测试。
        var low = AnalyticTerrainOracle.dry(54);
        // 给墙体足迹两侧都留采样余量，避免把缺证据造成的空计划误当成接缝结果。
        for (int x = SEAM - 144; x <= SEAM + 144; x++) {
            for (int z = -12; z <= 12; z++) {
                // 只降低一列，让地基来自有弧长标识的真实截面，整段地形保持可走。
                var height = x == SEAM && z == 5 ? low : flat;
                columns.add(new WallFinePlanner.FineColumn(x, z, z, height, (x - SEAM + 128) * 256L, x, 0));
            }
        }
        return FineHeightIndex.of(columns);
    }
}
