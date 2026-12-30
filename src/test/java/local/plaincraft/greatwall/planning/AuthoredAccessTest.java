package local.plaincraft.greatwall.planning;

import java.util.List;
import java.util.Optional;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AuthoredAccessTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    private static WorldRecipe recipe() { return recipe(WallRecipeRules.AUTHORED_ACCESS); }

    static WorldRecipe recipe(int version) {
        return recipe(WallRecipeRules.LAND_FIRST_PLANNING, version);
    }

    static WorldRecipe recipe(int algorithm, int version) {
        var r = ImportedSiteScheduleTest.recipe(version);
        var c = r.config();
        var config = new GenerationConfig(algorithm, c.templateVersion(), c.segmentBlocks(),
                c.stationBlocks(), c.columnBudget(), c.carrierAmplitude(), c.corridorHalfWidth(), c.segmentBytes(),
                c.terrainBytes(), c.compiledBytes(), c.parametersHash());
        return new WorldRecipe(r.instance(), r.wallId(), r.seed(), r.dimension(), r.frozenSpawn(), r.axis(), r.bounds(),
                config, r.terrainHash(), r.paletteHash(), r.templatesHash(), r.recipeHash());
    }

    @Test void flatPassHasTwoFlankingTowersAndNoCompetingNominalSites() {
        var recipe = recipe();
        var geometry = WindowHeightEnvelopeTest.plan(recipe, 0).geometry();
        var window = new GeometryWindow(List.of(geometry), List.of(PrefixSummaryIndex.origin()));
        var scheduler = new SiteScheduler(recipe);
        var sites = scheduler.schedule(window, 0, 1801L * 256);
        assertEquals(List.of(SiteKind.FORT, SiteKind.ENEMY_TOWER, SiteKind.BEACON, SiteKind.ENEMY_TOWER,
                SiteKind.GATE, SiteKind.ENEMY_TOWER, SiteKind.BEACON), sites.stream().map(s -> s.id().kind()).toList());
        assertTrue(sites.stream().allMatch(s -> s.state() == SiteState.PLANNED));
        assertEquals(3600L * 256, scheduler.fortPositionQ8(1));
        assertEquals(4800L * 256, scheduler.gatePositionQ8(3));
        assertEquals(284L * 256, sites.get(4).globalSQ8() - sites.get(3).globalSQ8());
        assertEquals(284L * 256, sites.get(5).globalSQ8() - sites.get(4).globalSQ8());
    }

    @Test void evenAndOddBeaconsUseTheSameEightLaneStairInFourRotations() {
        var recipe = recipe();
        for (int rotation = 0; rotation < 4; rotation++) for (int ordinal = 1; ordinal <= 2; ordinal++) {
            var source = ImportedProductionPlanTest.fixture(Asset.BEACON, rotation, 4);
            var id = new SiteId(recipe.wallId(), SiteKind.BEACON, ordinal);
            var original = source.site();
            var site = new SiteRecord(id, original.globalSQ8(), original.frame(), original.bounds(),
                    SiteState.PLANNED, Optional.empty(), Optional.empty());
            site = new SiteScheduler(recipe).bindHeights(List.of(site), source.plan().stations()).getFirst();
            var plan = new SegmentPlan(source.plan().geometry(), source.plan().prefix(), source.plan().stations(),
                    List.of(site), source.plan().hash());
            var fixture = new ImportedProductionPlanTest.Fixture(recipe, plan, site, source.columns());
            var cell = ImportedProductionPlanTest.planner(recipe).resolve(ImportedProductionPlanTest.input(fixture, 8, List.of()));
            var body = cell.components().stream().filter(c -> c.id().equals(id)).findFirst().orElseThrow();
            var layout = ImportedSiteGeometry.layout(site);
            for (int z = -1; z <= 0; z++) {
                var door = layout.place(new Point3i(41, 15, z));
                assertTrue(body.voxels().stream().anyMatch(v -> v.pos().equals(door) && v.kind() == IntentKind.OWNED_VOID));
            }
            var bounds = site.bounds();
            assertEquals(23, Math.min(bounds.maxXExclusive() - bounds.minX(), bounds.maxZExclusive() - bounds.minZ()));
            for (int lane = 0; lane < 8; lane++) {
                var tread = layout.place(new Point3i(11, 0, -3 - lane));
                var first = body.voxels().stream().filter(v -> v.pos().equals(tread)).findFirst().orElseThrow();
                assertTrue(first.walkable());
                assertEquals("minecraft:stone_brick_slab", first.state().id());
            }
            assertEquals(body.voxels().size(), body.voxels().stream().map(VoxelIntent::pos).distinct().count());
            assertTrue(cell.components().stream().noneMatch(c -> c.id().kind() == SiteKind.END_CAP));
        }
    }
}
