package local.plaincraft.greatwall.lifecycle;

import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import local.plaincraft.greatwall.component.PairedWallProfile;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.FailureCode;
import local.plaincraft.greatwall.model.WallTypes.GenerationConfig;
import local.plaincraft.greatwall.model.WallTypes.RouteShape;
import local.plaincraft.greatwall.model.WallTypes.SegmentKey;
import local.plaincraft.greatwall.model.WallTypes.WorkState;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.persistence.WorldManifest;
import local.plaincraft.greatwall.planning.AnchorField;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import local.plaincraft.greatwall.planning.RidgePlanner;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

/** 分别核对生产默认版本和历史版本读取。 */
class ProductionRecipeVersionsTest {
    @Test void wallMatchesEveryMaterialAndAirCellOfTheOriginalFourColumnRepeat() {
        // 从原 48 列逐格验证 12 次重复后，按相位、高度、横向依次记录材质和空格。
        assertEquals("74e15e49b62a92ab38158dd3d11078fe9263438a76432467cbf3197ec8d6435c",
                PairedWallProfile.fingerprint());
    }

    @Test void newWorldUsesRealTemplatesAndLegacyDigestRemainsIdentical() throws Exception {
        // 独立钉住正式入口，否则新算法可能只在手工构造的夹具中运行。
        var current = ProductionRecipeVersions.newWorld();
        assertEquals(22, current.algorithmVersion());
        assertEquals(11, current.templateVersion());
        assertEquals("10ffb7b5426385b9d6f00ec6581ac7d764c790bfad8bc702e6b03185bd7647a7",
                ProductionRecipeVersions.templatesHash(11), "驿递与备炬陈设应叠加在带两翼楼梯的军驿院上");
        assertEquals("56a629e5df85926b8b0770f6a6f3d4186ec6df837eec062dbf35e3832e0d375f",
                ProductionRecipeVersions.templatesHash(10), "原有双翼军驿院重开时须识别原模板");
        assertEquals("b7911aa40dced7285854d56b56b9e5ffc7a03a38df27af7f6353fceb9a70187c",
                ProductionRecipeVersions.templatesHash(9), "初版军驿院应沿用原模板和驻军表");
        assertEquals("d25b624d85a0c3eaf70bb8a469d8e81bfd1cac7f50252761eae82a2bec6e443d",
                ProductionRecipeVersions.templatesHash(5), "旧地标模板摘要应与算法 19 的建档凭据相符");
        assertEquals("bdc71cb3f7e66b4c8a652092446270d4d1d3cd58bd6735c436eff8d1aaa53df7",
                ProductionRecipeVersions.templatesHash(6), "梯脚配方重开时仍须识别原模板");
        assertEquals("d0fb53f1a1a8928ac7cb816e7ef3ab2b22a85db167031572b8532670bd4d1ccb",
                ProductionRecipeVersions.templatesHash(7), "灯托与木桶配方重开时仍须识别原模板");
        assertEquals("bac488ef7f9ee9846d98b230eeb8de24891f5173231fe342c0c43f82292a834d",
                ProductionRecipeVersions.templatesHash(8), "室内陈设配方须同时包含 v7 与 v8 修正表");
        assertNotEquals(ProductionRecipeVersions.templatesHash(4), ProductionRecipeVersions.templatesHash(5));
        assertNotEquals(ProductionRecipeVersions.templatesHash(3), ProductionRecipeVersions.templatesHash(4));
        assertEquals(1, WorldBootstrap.defaultConfig().templateVersion());
        assertEquals(WorldRecipeGuard.fingerprint(Map.of("templateVersion", new JsonPrimitive(1))),
                ProductionRecipeVersions.templatesHash(1));
        assertNotEquals(ProductionRecipeVersions.templatesHash(1), ProductionRecipeVersions.templatesHash(2));
        assertEquals(64, ProductionRecipeVersions.templatesHash(2).length());
        assertNotEquals(ProductionRecipeVersions.templatesHash(2), ProductionRecipeVersions.templatesHash(3));
    }

    @Test void interiorDetailsKeepTheSameRouteAcrossTheRidge() throws Exception {
        var current = ProductionRecipeVersions.newWorld();
        var previous = ProductionRecipeVersions.config(current.algorithmVersion(), 7, current.parametersHash());
        var before = route(recipe(previous));
        var after = route(recipe(current));
        assertNotEquals(before.key(), after.key());
        assertEquals(before.points(), after.points());
        assertEquals(before.localSQ8(), after.localSQ8());
        assertEquals(before.searchColumns(), after.searchColumns());
        assertEquals(before.boundaryColumns(), after.boundaryColumns());
    }

    private static RouteShape route(WorldRecipe recipe) {
        var planner = new RidgePlanner(recipe, new AnchorField(recipe));
        try (var terrain = AnalyticTerrainOracle.ridge(false)) {
            var cursor = planner.begin(new SegmentKey(recipe.recipeHash(), recipe.dimension(), 0), terrain);
            while (planner.advance(cursor, 64) != WorkState.DONE) { }
            return planner.finish(cursor);
        }
    }

    @ParameterizedTest
    @CsvSource({"11,3,3", "19,5,6", "20,5,6", "20,6,7", "20,7,8", "20,10,11", "20,11,11", "21,11,11"})
    void changedRouteOrTemplateCannotReuseFrozenGeometry(int oldAlgorithm, int oldTemplate, int currentTemplate,
            @TempDir Path directory) throws Exception {
        var oldConfig = ProductionRecipeVersions.config(oldAlgorithm, oldTemplate, PlanningFixtures.HASH);
        var currentConfig = ProductionRecipeVersions.config(
                ProductionRecipeVersions.newWorld().algorithmVersion(), currentTemplate, PlanningFixtures.HASH);
        assertNotEquals(WorldManifest.configHash(oldConfig), WorldManifest.configHash(currentConfig));
        var oldRecipe = recipe(oldConfig);
        var currentRecipe = recipe(currentConfig);
        assertNotEquals(oldRecipe.recipeHash(), currentRecipe.recipeHash());
        var oldCache = new SegmentCacheStore(directory, oldRecipe);
        var geometry = PlanningFixtures.geometry(oldRecipe, 4, Optional.empty());
        oldCache.writeGeometry(geometry);
        var currentCache = new SegmentCacheStore(directory, currentRecipe);
        assertTrue(currentCache.readGeometry(new SegmentKey(
                currentRecipe.recipeHash(), currentRecipe.dimension(), 4)).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> currentCache.readGeometry(geometry.key()));
        assertEquals(geometry, oldCache.readGeometry(geometry.key()).orElseThrow(),
                "新配方不混用旧接缝，也不删除旧证据");
    }

    @ParameterizedTest
    @CsvSource({"12,13", "14,15", "15,16", "16,17", "18,19", "19,20", "21,22"})
    void axisGeometryAndFineColumnsAreIsolatedByAlgorithm(int prior, int current, @TempDir Path directory) throws Exception {
        var oldRecipe = recipe(ProductionRecipeVersions.config(prior, 3, PlanningFixtures.HASH));
        var currentRecipe = recipe(ProductionRecipeVersions.config(current, 3, PlanningFixtures.HASH));
        var window = RootAxisWindow.of(0, 8192);
        assertNotEquals(ProductionRecipeVersions.rootAxisParameters(oldRecipe.config(), window),
                ProductionRecipeVersions.rootAxisParameters(currentRecipe.config(), window));
        var oldCache = new SegmentCacheStore(directory.resolve("segments"), oldRecipe);
        var geometry = PlanningFixtures.geometry(oldRecipe, 4, Optional.empty());
        oldCache.writeGeometry(geometry);
        var currentCache = new SegmentCacheStore(directory.resolve("segments"), currentRecipe);
        assertTrue(currentCache.readGeometry(new SegmentKey(currentRecipe.recipeHash(), currentRecipe.dimension(), 4)).isEmpty());
        var file = directory.resolve("fine.bin");
        var sample = AnalyticTerrainOracle.dry(70);
        var oldIdentity = oldRecipe.recipeHash() + '|' + oldRecipe.terrainHash() + '|' + oldRecipe.dimension();
        var currentIdentity = currentRecipe.recipeHash() + '|' + currentRecipe.terrainHash() + '|' + currentRecipe.dimension();
        var fine = local.plaincraft.greatwall.terrain.FineSampleCache.load(file, oldIdentity);
        assertTrue(fine.tryStore(java.util.List.of(new local.plaincraft.greatwall.terrain.FineSampleCache.Entry(3, 5, sample))));
        assertNull(local.plaincraft.greatwall.terrain.FineSampleCache.load(file, currentIdentity).get(3, 5));
        assertEquals(sample, local.plaincraft.greatwall.terrain.FineSampleCache.load(file, oldIdentity).get(3, 5));
    }

    @ParameterizedTest
    @CsvSource({"18,4", "18,5", "19,4", "19,5", "20,6", "20,7", "20,8", "20,9", "20,10", "20,11", "21,11"})
    void reopeningAnAuthoredWorldKeepsItsFrozenTemplateAndSlotKeys(int algorithm, int version,
            @TempDir Path directory) throws Exception {
        var manifest = new WorldManifest(directory);
        var current = ProductionRecipeVersions.newWorld();
        var old = ProductionRecipeVersions.config(algorithm, version, current.parametersHash());
        var created = WorldRecipeSelection.open(manifest, false, 41, old);
        var token = Files.readAllBytes(directory.resolve("creation.json"));
        var resumed = WorldRecipeSelection.open(new WorldManifest(directory), true, 41, current);
        assertEquals(created, resumed);
        assertTrue(resumed.saved().isEmpty());
        assertArrayEquals(token, Files.readAllBytes(directory.resolve("creation.json")));
        var frozen = recipe(resumed.config(), resumed.creation().instance());
        manifest.freeze(frozen);
        var opened = WorldRecipeSelection.open(manifest, true, 41, current);
        assertEquals(old, opened.config());
        assertEquals(frozen, opened.saved().orElseThrow());
        assertEquals(frozen.templatesHash(), ProductionRecipeVersions.templatesHash(opened.config().templateVersion()));
    }

    @ParameterizedTest
    @CsvSource({"17,3", "21,10", "23,11"})
    void interruptedCreationRequiresKnownVersionPair(int algorithm, int template, @TempDir Path directory) throws Exception {
        var manifest = new WorldManifest(directory);
        var current = ProductionRecipeVersions.newWorld();
        var unknown = ProductionRecipeVersions.config(algorithm, template, current.parametersHash());
        WorldRecipeSelection.open(manifest, false, 41, unknown);
        var token = Files.readAllBytes(directory.resolve("creation.json"));
        var error = assertThrows(WallFailure.class, () -> WorldRecipeSelection.open(manifest, true, 41, current));
        assertEquals(FailureCode.RECIPE_MISMATCH, error.code());
        assertArrayEquals(token, Files.readAllBytes(directory.resolve("creation.json")));
        assertTrue(manifest.read().isEmpty());
    }

    @Test
    void interruptedCreationStillChecksSeedAndParameters(@TempDir Path directory) throws Exception {
        var manifest = new WorldManifest(directory);
        var current = ProductionRecipeVersions.newWorld();
        var previous = ProductionRecipeVersions.config(21, 11, current.parametersHash());
        var created = WorldRecipeSelection.open(manifest, false, 41, previous);
        var token = Files.readAllBytes(directory.resolve("creation.json"));
        var changed = ProductionRecipeVersions.config(current.algorithmVersion(), current.templateVersion(), "c".repeat(64));
        var error = assertThrows(WallFailure.class, () -> WorldRecipeSelection.open(manifest, true, 41, changed));
        assertEquals(FailureCode.RECIPE_MISMATCH, error.code());
        assertTrue(error.getMessage().contains("generation parameters changed"));
        assertEquals(FailureCode.RECIPE_MISMATCH, assertThrows(WallFailure.class,
                () -> WorldRecipeSelection.open(manifest, true, 42, current)).code());
        assertArrayEquals(token, Files.readAllBytes(directory.resolve("creation.json")));
        assertEquals(created, WorldRecipeSelection.open(manifest, true, 41, current));
    }

    private static WorldRecipe recipe(GenerationConfig config) throws IOException {
        return recipe(config, PlanningFixtures.recipe(41).instance());
    }

    private static WorldRecipe recipe(GenerationConfig config, java.util.UUID instance) throws IOException {
        var base = PlanningFixtures.recipe(41);
        var raw = new WorldRecipe(instance, base.wallId(), base.seed(), base.dimension(),
                base.frozenSpawn(), base.axis(), base.bounds(), config,
                base.terrainHash(), base.paletteHash(), ProductionRecipeVersions.templatesHash(config.templateVersion()),
                base.recipeHash());
        var hash = DeterministicHash.sha256(CanonicalCodec.recipe(raw));
        return new WorldRecipe(raw.instance(), hash, raw.seed(), raw.dimension(), raw.frozenSpawn(),
                raw.axis(), raw.bounds(), config, raw.terrainHash(), raw.paletteHash(), raw.templatesHash(), hash);
    }
}
