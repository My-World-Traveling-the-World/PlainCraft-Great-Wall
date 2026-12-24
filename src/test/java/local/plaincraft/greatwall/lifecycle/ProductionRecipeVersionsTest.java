package local.plaincraft.greatwall.lifecycle;

import java.util.Map;
import java.util.Optional;
import java.nio.file.Path;
import com.google.gson.JsonPrimitive;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.GenerationConfig;
import local.plaincraft.greatwall.model.WallTypes.SegmentKey;
import local.plaincraft.greatwall.model.WallTypes.WorldRecipe;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.planning.PlanningFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 分别核对生产默认版本和历史版本读取。 */
class ProductionRecipeVersionsTest {
    @Test void newWorldUsesRealTemplatesAndLegacyDigestRemainsIdentical() throws Exception {
        // 独立钉住正式入口，否则新算法可能只在手工构造的夹具中运行。
        assertEquals(12, ProductionRecipeVersions.newWorld().algorithmVersion());
        assertEquals(3, ProductionRecipeVersions.newWorld().templateVersion());
        assertEquals(1, WorldBootstrap.defaultConfig().templateVersion());
        assertEquals(WorldRecipeGuard.fingerprint(Map.of("templateVersion", new JsonPrimitive(1))),
                ProductionRecipeVersions.templatesHash(1));
        assertNotEquals(ProductionRecipeVersions.templatesHash(1), ProductionRecipeVersions.templatesHash(2));
        assertEquals(64, ProductionRecipeVersions.templatesHash(2).length());
        assertNotEquals(ProductionRecipeVersions.templatesHash(2), ProductionRecipeVersions.templatesHash(3));
    }

    @Test void sharedSeamsCannotReuseIndependentShoreGeometry(@TempDir Path directory) throws Exception {
        var oldConfig = ProductionRecipeVersions.config(11, 3, PlanningFixtures.HASH);
        var currentConfig = ProductionRecipeVersions.config(
                ProductionRecipeVersions.newWorld().algorithmVersion(), 3, PlanningFixtures.HASH);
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

    private static WorldRecipe recipe(GenerationConfig config) {
        var base = PlanningFixtures.recipe(41);
        var raw = new WorldRecipe(base.instance(), base.wallId(), base.seed(), base.dimension(),
                base.frozenSpawn(), base.axis(), base.bounds(), config,
                base.terrainHash(), base.paletteHash(), base.templatesHash(), base.recipeHash());
        var hash = DeterministicHash.sha256(CanonicalCodec.recipe(raw));
        return new WorldRecipe(raw.instance(), hash, raw.seed(), raw.dimension(), raw.frozenSpawn(),
                raw.axis(), raw.bounds(), config, raw.terrainHash(), raw.paletteHash(), raw.templatesHash(), hash);
    }
}
