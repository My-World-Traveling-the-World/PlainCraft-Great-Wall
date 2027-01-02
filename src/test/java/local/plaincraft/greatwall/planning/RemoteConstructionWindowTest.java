package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.generation.CoveragePlanner;
import local.plaincraft.greatwall.model.PlanLease;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

/** 正式全窗定高器与逐段精采输入的后台接缝回归。 */
class RemoteConstructionWindowTest {
    @BeforeAll static void bootstrap() { ImportedProductionPlanTest.bootstrap(); }

    @ParameterizedTest @EnumSource(value = SiteKind.class, names = {"GATE", "PASS"})
    void aRemoteCliffCanWithdrawThePreviousGateAndRepublishItsSegment(SiteKind kind) {
        var base = AuthoredAccessTest.recipe(WallRecipeRules.LANDMARKS);
        var recipe = new WorldRecipe(base.instance(), base.wallId(), base.seed(), base.dimension(), base.frozenSpawn(),
                base.axis(), new DimensionBounds(-64, 123, base.bounds().horizontalLimit()), base.config(),
                base.terrainHash(), base.paletteHash(), base.templatesHash(), base.recipeHash());
        var original = plan(recipe, 0);
        var gate = new SiteScheduler(recipe).at(new SiteId(recipe.wallId(), kind, 1),
                1984L * 256, original.geometry(), 1984L * 256);
        var initial = new SegmentPlan(original.geometry(), original.prefix(), original.stations(), List.of(gate), original.hash());
        var ground = AnalyticTerrainOracle.dry(64);
        var terrain = ImportedProductionBoundaryTest.exactIndex(initial, (x, z) -> ground);
        var prior = WindowHeightEnvelope.solve(recipe, List.of(initial), terrain).getFirst();
        assertEquals(SiteState.PLANNED, prior.sites().getFirst().state());
        var current = plan(recipe, 1);
        var cliff = samples(current, 2060, 100);
        var update = RemoteConstructionWindow.prepare(recipe, current, index ->
                new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(prior), () -> {}),
                p -> CompletableFuture.completedFuture(p == current ? cliff : terrain), () -> {}, 1, Runnable::run).join();
        assertEquals(0, update.firstUpdated());
        var removed = update.plans().getFirst().sites().getFirst();
        assertEquals(gate.id(), removed.id());
        assertEquals(SiteState.SUPPRESSED, removed.state());
        assertEquals(Optional.of(BreakReason.WORLD_LIMIT), removed.reason());
        var owners = PlanningOwnerIndex.prepare(new PlanWindow(update.plans()), recipe.recipeHash(),
                recipe.dimension(), new CoveragePlanner(WallRecipeRules.LANDMARKS, true));
        var corner = new ChunkKey(recipe.dimension(), Math.floorDiv(gate.bounds().minX(), 16),
                Math.floorDiv(gate.bounds().minZ(), 16));
        assertTrue(owners.stream().anyMatch(o -> o.owner().equals(corner)), "独占楼翼也要收到撤楼计划");
    }

    @Test void cancellingTheWindowCancelsTheActualSampleAndReturnsTheNeighbourLease() {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var released = new AtomicInteger();
        var pending = new CompletableFuture<FineHeightIndex>();
        var result = RemoteConstructionWindow.prepare(recipe, plan(recipe, 1), index ->
                new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(plan(recipe, index)),
                        released::incrementAndGet), p -> p.geometry().key().index() == 0
                        ? pending : CompletableFuture.completedFuture(samples(p, -100, 64)),
                () -> {}, 1, Runnable::run);
        assertFalse(result.isDone());
        assertEquals(0, released.get());
        assertTrue(result.cancel(false));
        assertTrue(pending.isCancelled());
        assertEquals(1, released.get());
    }

    @Test void remoteMountainRaisesThePreviousTailAndPreservesEarlierContext() throws Exception {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var released = new AtomicInteger();
        var requested = new ArrayList<Long>();
        var result = RemoteConstructionWindow.prepare(recipe, plan(recipe, 2), index -> {
            requested.add(index);
            return new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(plan(recipe, index)),
                    released::incrementAndGet);
        }, p -> CompletableFuture.completedFuture(samples(p, 4224, 160)), () -> {}, 2)
                .get(30, TimeUnit.SECONDS);
        assertEquals(1, result.firstUpdated());
        assertEquals(List.of(1L, 0L), requested);
        assertEquals(2, released.get());
        assertEquals(List.of(0L, 1L, 2L), result.plans().stream().map(p -> p.geometry().key().index()).toList());
        var previous = result.plans().get(1).stations().stations();
        var current = result.plans().get(2).stations().stations();
        assertTrue(previous.getLast().walkY() >= 148);
        assertEquals(previous.getLast().walkY(), current.getFirst().walkY());
        assertEquals(84, result.plans().getFirst().stations().stations().getLast().walkY());
        for (var p : result.plans()) for (int i = 1; i < p.stations().stations().size(); i++)
            assertTrue(Math.abs(p.stations().stations().get(i).walkY() - p.stations().stations().get(i - 1).walkY()) <= 1);
    }

    @Test void partialPublicationRetryRetainsTheEarlierUpdatedSegmentEvenAfterHeightFreeze() throws Exception {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var requested = new ArrayList<Long>();
        var result = RemoteConstructionWindow.prepare(recipe, plan(recipe, 3), index -> {
            requested.add(index);
            return new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(plan(recipe, index)), () -> {});
        }, p -> CompletableFuture.completedFuture(samples(p, -100, 64)), () -> {}, 1)
                .get(30, TimeUnit.SECONDS);
        assertEquals(1, result.firstUpdated());
        assertEquals(List.of(2L, 1L, 0L), requested);
        assertEquals(4, result.plans().size());
    }

    @Test void failedPreviousSampleReleasesItsLeaseAndTheSameSegmentCanRetry() throws Exception {
        var recipe = AdaptiveSiteSearchTest.recipe();
        var released = new AtomicInteger();
        var result = RemoteConstructionWindow.prepare(recipe, plan(recipe, 1), index ->
                new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(plan(recipe, index)),
                        released::incrementAndGet), p -> p.geometry().key().index() == 0
                        ? CompletableFuture.failedFuture(new IllegalStateException("精采暂时失败"))
                        : CompletableFuture.completedFuture(samples(p, -100, 64)), () -> {}, 1);
        assertThrows(java.util.concurrent.ExecutionException.class, () -> result.get(30, TimeUnit.SECONDS));
        assertEquals(1, released.get());
        var retry = RemoteConstructionWindow.prepare(recipe, plan(recipe, 1), index ->
                new PlanLease<>(UUID.randomUUID(), CompletableFuture.completedFuture(plan(recipe, index)),
                        released::incrementAndGet), p -> CompletableFuture.completedFuture(samples(p, -100, 64)), () -> {}, 1)
                .get(30, TimeUnit.SECONDS);
        assertEquals(1, retry.firstUpdated());
        assertEquals(2, released.get());
    }

    private static SegmentPlan plan(WorldRecipe recipe, long index) {
        var base = WindowHeightEnvelopeTest.plan(recipe, Math.toIntExact(index));
        return new SegmentPlan(base.geometry(), new PrefixSummary(index, index * 2048L * 256,
                Optional.empty(), PlanningFixtures.HASH), base.stations(), base.sites(), base.hash());
    }

    private static FineHeightIndex samples(SegmentPlan plan, int peakX, int peakHeight) {
        int first = Math.toIntExact(plan.geometry().key().index() * 2048);
        var columns = new ArrayList<WallFinePlanner.FineColumn>();
        for (int x = first - 8; x <= first + 2056; x++) for (int z = -8; z <= 8; z++)
            columns.add(new WallFinePlanner.FineColumn(x, z, 0, AnalyticTerrainOracle.dry(x == peakX ? peakHeight : 64)));
        return FineHeightIndex.of(columns, true);
    }
}
