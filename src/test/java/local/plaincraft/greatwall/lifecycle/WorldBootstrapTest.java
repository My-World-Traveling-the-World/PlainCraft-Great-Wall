package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.config.GreatWallConfig;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.SegmentCacheStore;
import local.plaincraft.greatwall.persistence.WorldManifest;
import local.plaincraft.greatwall.terrain.AnalyticTerrainOracle;
import local.plaincraft.greatwall.terrain.ConcurrencyPlan;
import local.plaincraft.greatwall.terrain.LanePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class WorldBootstrapTest {
    @TempDir Path directory;
    private static final String HASH = "a".repeat(64);
    private static final ChunkKey EARLY = new ChunkKey("minecraft:overworld", -63, -63);
    private static final ChunkKey REMOTE = new ChunkKey("minecraft:overworld", 500, 500);
    private static final DimensionBounds BOUNDS = new DimensionBounds(-64, 320, 30000000);
    @Test void heldStructureScreenDoesNotFreezeRecipeOrWaitForFeaturesOrNormalTicks() throws Exception {
        var screen=new HeldScreen();
        var manifest=new WorldManifest(directory.resolve("held-screen"));
        try(var io=Executors.newSingleThreadExecutor()){
            var bootstrap=new WorldBootstrap(manifest,io,17,false);
            try {
                bootstrap.authorizeSpawnProbe(EARLY,11);
                bootstrap.spawnChosen(new Point3i(-1000,64,-1000));
                var inputs=frozen(new AtomicInteger());
                bootstrap.prepareFrozen(new WorldBootstrap.Frozen(inputs.bounds(),inputs.terrainHash(),inputs.paletteHash(),
                        inputs.templatesHash(),inputs.factory(),inputs.foundation(),screen));
                var candidates=screen.requested.get(30,TimeUnit.SECONDS);
                assertFalse(bootstrap.ready().isDone());
                assertTrue(manifest.read().isEmpty(),"no recipe is persisted before complete structure proof");
                assertEquals(4,bootstrap.progress().get("root").phase());
                screen.votes.complete(candidates.stream().map(c->new RootStructureScreen.Vote(c.radiusIndex(),c.angleIndex(),
                        java.util.List.of(0,1,2,3,4),java.util.Collections.nCopies(5,"CLEAR"))).toList());
                var recipe=bootstrap.ready().get(30,TimeUnit.SECONDS);
                assertEquals(17,recipe.seed());assertEquals(recipe,manifest.read().orElseThrow());
                assertTrue(bootstrap.diagnostics().containsKey("structure-screen-complete"));
            }finally{bootstrap.close();bootstrap.drain().get(10,TimeUnit.SECONDS);}
        }
    }
    private static final class HeldScreen implements RootStructureScreen {
        final CompletableFuture<java.util.List<Candidate>> requested=new CompletableFuture<>();
        final CompletableFuture<java.util.List<Vote>> votes=new CompletableFuture<>();
        final CompletableFuture<Void> drained=new CompletableFuture<>();
        public CompletableFuture<java.util.List<Vote>> inspect(java.util.List<Candidate> candidates){
            requested.complete(java.util.List.copyOf(candidates));return votes.copy();
        }
        public CompletableFuture<Void> drained(){return drained.copy();}
        public void close(){votes.completeExceptionally(new IllegalStateException("closed"));drained.complete(null);}
    }

    @Test void spawnAuthorizationOnlyAllowsItsOwnDomainBeforeRecipe() throws Exception {
        var queued = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        var bootstrap = new WorldBootstrap(new WorldManifest(directory.resolve("manifest")), queued::add, 0, false);
        try {
            bootstrap.authorizeSpawnProbe(EARLY, 11);
            assertTrue(bootstrap.mayPassBeforeRecipe(EARLY));
            assertFalse(bootstrap.mayPassBeforeRecipe(REMOTE));
            queued.remove().run();
            bootstrap.configuration().get(5, TimeUnit.SECONDS);
            assertTrue(bootstrap.mayPassBeforeRecipe(EARLY));
            assertFalse(bootstrap.mayPassBeforeRecipe(REMOTE));
            assertFalse(bootstrap.ready().isDone());
            assertFalse(bootstrap.diagnostics().containsKey("root-started"));
        } finally { bootstrap.close(); bootstrap.drain().get(5, TimeUnit.SECONDS); }
    }

    @Test void frozenRecipeIsDurableAndRootTransfersOneNativeFactoryPerLane() throws Exception {
        var manifest = new WorldManifest(directory.resolve("manifest"));
        var made = new AtomicInteger();
        try (var io = Executors.newSingleThreadExecutor()) {
            var bootstrap = new WorldBootstrap(manifest, io, 0, false);
            try {
                bootstrap.authorizeSpawnProbe(EARLY, 11);
                bootstrap.spawnChosen(new Point3i(-1000, 64, -1000));
                bootstrap.prepareFrozen(frozen(made));
                var recipe = bootstrap.ready().get(30, TimeUnit.SECONDS);
                assertEquals(recipe, manifest.read().orElseThrow());
                assertEquals(new Point3i(-1000, 64, -1000), recipe.frozenSpawn());
                // 耗时仅作记录，核对计数存在且非负。
                var rootProgress = bootstrap.progress().get("root");
                assertNotNull(rootProgress, "root progress must be reported");
                assertTrue(rootProgress.maxBatchNanos() >= 0L, "max batch time must be recorded");
                assertTrue(rootProgress.over40msBatches() >= 0L, "over-40ms counter must be recorded");
                var planner = bootstrap.transferToPlanner(new SegmentCacheStore(directory.resolve("cache"), recipe), io);
                planner.startupPump();
                try (var route = planner.requireRoute(0, Priority.PLAYER)) {
                    route.future().get(30, TimeUnit.SECONDS);
                }
                assertEquals(LanePolicy.resolve().startupLaneCount(), made.get(),
                        "bootstrap builds one native factory per startup lane; root still uses lane 0 only");
                assertThrows(IllegalStateException.class,
                        () -> bootstrap.transferToPlanner(new SegmentCacheStore(directory.resolve("cache"), recipe), io));
            } finally { bootstrap.close(); bootstrap.drain().get(10, TimeUnit.SECONDS); }
        }
    }

    @Test void reopenedRecipeWaitsForActualInputsAndIgnoresChangedWorldSpawn() throws Exception {
        var manifest = new WorldManifest(directory.resolve("manifest"));
        WorldRecipe first;
        try (var io = Executors.newSingleThreadExecutor()) {
            var bootstrap = new WorldBootstrap(manifest, io, 1, false);
            try {
                bootstrap.authorizeSpawnProbe(EARLY, 11);
                bootstrap.spawnChosen(new Point3i(-1000, 64, -1000));
                bootstrap.prepareFrozen(frozen(new AtomicInteger()));
                first = bootstrap.ready().get(30, TimeUnit.SECONDS);
            } finally { bootstrap.close(); bootstrap.drain().get(10, TimeUnit.SECONDS); }
            var made = new AtomicInteger();
            var reopen = new WorldBootstrap(manifest, io, 1, true);
            try {
                assertFalse(reopen.ready().isDone());
                reopen.spawnChosen(new Point3i(12000, 70, 34000));
                reopen.prepareFrozen(frozen(made));
                assertEquals(first, reopen.ready().get(10, TimeUnit.SECONDS));
                assertEquals(0, made.get(), "replay validation must not resample the root");
                assertTrue(reopen.earlyChunks().isEmpty(), "reopen grants no new early-domain blank exemption");
            } finally { reopen.close(); reopen.drain().get(10, TimeUnit.SECONDS); }
        }
    }

    @Test void reportsAllChangedInputsAndKeepsFrozenRecipeOnDisk() throws Exception {
        var manifest = new WorldManifest(directory);
        try (var io = Executors.newSingleThreadExecutor()) {
            var first = new WorldBootstrap(manifest, io, 1, false);
            try {
                first.authorizeSpawnProbe(EARLY, 11);
                first.spawnChosen(new Point3i(-1000, 64, -1000));
                first.prepareFrozen(frozen(new AtomicInteger()));
                first.ready().get(30, TimeUnit.SECONDS);
            } finally { first.close(); first.drain().get(10, TimeUnit.SECONDS); }
            byte[] saved = Files.readAllBytes(directory.resolve("world.json"));
            var made = new AtomicInteger();
            var inputs = frozen(made);
            var reopen = new WorldBootstrap(manifest, io, 1, true);
            try {
                reopen.prepareFrozen(new WorldBootstrap.Frozen(new DimensionBounds(-64, 640, 30000000),
                        "b".repeat(64), "c".repeat(64), "d".repeat(64), inputs.factory(), inputs.foundation()));
                var failure = assertThrows(ExecutionException.class, () -> reopen.ready().get(10, TimeUnit.SECONDS));
                var error = assertInstanceOf(WallFailure.class, failure.getCause());
                assertEquals(FailureCode.RECIPE_MISMATCH, error.code());
                assertTrue(error.getMessage().contains("bounds[saved="));
                assertTrue(error.getMessage().contains("terrainHash[saved=" + HASH + ", current=" + "b".repeat(64)));
                assertTrue(error.getMessage().contains("paletteHash[saved=" + HASH + ", current=" + "c".repeat(64)));
                assertTrue(error.getMessage().contains("templatesHash[saved=" + HASH + ", current=" + "d".repeat(64)));
                assertFalse(error.getMessage().contains("config["));
                assertEquals(0, made.get());
                assertArrayEquals(saved, Files.readAllBytes(directory.resolve("world.json")));
            } finally { reopen.close(); reopen.drain().get(10, TimeUnit.SECONDS); }
        }
    }

    @Test void initializedCreationResumesWithSpawnProtectionAndReopensAtDifferentConcurrency() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var config = GreatWallConfig.get();
        var original = config.copy();
        String concurrency = System.getProperty(ConcurrencyPlan.GEOMETRY_PROPERTY);
        var manifest = new WorldManifest(directory);
        try (var io = Executors.newSingleThreadExecutor()) {
            config.setWallLengthBlocks(0);
            config.setUnlimitedPrewarmBlocks(2048);
            System.setProperty(ConcurrencyPlan.GEOMETRY_PROPERTY, "4");
            var settings = ProductionRecipeVersions.newWorld();
            var creation = manifest.authorize(false, 17, WorldManifest.configHash(settings), settings.parametersHash());
            var token = Files.readAllBytes(directory.resolve("creation.json"));
            assertTrue(manifest.read().isEmpty());
            WorldRecipe recipe;
            var resume = new WorldBootstrap(null, manifest, io, 17, true, ProductionRecipeVersions::newWorld);
            try {
                resume.spawnChosen(new Point3i(-1000, 64, -1000));
                resume.prepareFrozen(frozen(new AtomicInteger()));
                recipe = resume.ready().get(30, TimeUnit.SECONDS);
                assertEquals(creation.instance(), recipe.instance());
                assertArrayEquals(token, Files.readAllBytes(directory.resolve("creation.json")));
                assertTrue(resume.earlyChunks().contains(EARLY));
                int edge = 10 + SpawnDomain.nativeDependencyRadius() + 2;
                assertTrue(resume.earlyChunks().contains(new ChunkKey(EARLY.dimension(), EARLY.x() - edge, EARLY.z() + edge)));
                assertTrue(SpawnDomain.disjointFuture(recipe.axis(), resume.earlyChunks()));
                assertFalse(resume.mayPassBeforeRecipe(EARLY), "恢复选址保护不授予已初始化世界提前通行权");
                config.setUnlimitedPrewarmBlocks(4096);
                var planner = resume.transferToPlanner(new SegmentCacheStore(directory.resolve("cache"), recipe), io);
                assertEquals(1, planner.startupRange().segments());
                assertEquals(4L, planner.diagnostics().get("max-geometry-inflight"));
            } finally {
                resume.close();
                resume.drain().get(10, TimeUnit.SECONDS);
            }
            byte[] saved = Files.readAllBytes(directory.resolve("world.json"));
            System.setProperty(ConcurrencyPlan.GEOMETRY_PROPERTY, "8");
            var reopen = new WorldBootstrap(null, manifest, io, 17, true, ProductionRecipeVersions::newWorld);
            try {
                reopen.prepareFrozen(frozen(new AtomicInteger()));
                assertEquals(recipe, reopen.ready().get(10, TimeUnit.SECONDS));
                assertTrue(reopen.earlyChunks().isEmpty());
                var planner = reopen.transferToPlanner(new SegmentCacheStore(directory.resolve("cache"), recipe), io);
                assertEquals(2, planner.startupRange().segments());
                assertEquals(8L, planner.diagnostics().get("max-geometry-inflight"));
                assertArrayEquals(saved, Files.readAllBytes(directory.resolve("world.json")));
            } finally {
                reopen.close();
                reopen.drain().get(10, TimeUnit.SECONDS);
            }
        } finally {
            if (concurrency == null) System.clearProperty(ConcurrencyPlan.GEOMETRY_PROPERTY);
            else System.setProperty(ConcurrencyPlan.GEOMETRY_PROPERTY, concurrency);
            config.applyFrom(original);
            GreatWallConfig.freezeParameters();
        }
    }

    @Test void changingWorldWhileAuthorizationIsQueuedUsesEachWorldsOwnParameters() throws Exception {
        var config = GreatWallConfig.get();
        var original = config.copy();
        var queue = new ConcurrentLinkedQueue<Runnable>();
        try {
            config.setWallLengthBlocks(2048);
            var first = new WorldBootstrap(null, new WorldManifest(directory.resolve("a")), queue::add,
                    17, false, ProductionRecipeVersions::newWorld);
            config.setWallLengthBlocks(6144);
            var second = new WorldBootstrap(null, new WorldManifest(directory.resolve("b")), queue::add,
                    17, false, ProductionRecipeVersions::newWorld);
            try {
                config.setWallLengthBlocks(8192);
                queue.remove().run();
                queue.remove().run();
                assertEquals(2048, first.parameters().wallLengthBlocks());
                assertEquals(6144, second.parameters().wallLengthBlocks());
                assertEquals(first.parameters().landFirstDigest(), first.configuration().join().parametersHash());
                assertEquals(second.parameters().landFirstDigest(), second.configuration().join().parametersHash());
                assertNotEquals(first.configuration().join(), second.configuration().join());
            } finally {
                first.close();
                second.close();
                CompletableFuture.allOf(first.drain(), second.drain()).get(5, TimeUnit.SECONDS);
            }
        } finally {
            config.applyFrom(original);
            GreatWallConfig.freezeParameters();
        }
    }

    @Test void initializedUnmarkedWorldFailsInsteadOfBackfill() throws Exception {
        try (var io = Executors.newSingleThreadExecutor()) {
            var bootstrap = new WorldBootstrap(new WorldManifest(directory.resolve("manifest")), io, 1, true);
            var error = assertThrows(ExecutionException.class, () -> bootstrap.ready().get(10, TimeUnit.SECONDS));
            assertInstanceOf(WallFailure.class, error.getCause());
            assertEquals(FailureCode.EXISTING_WORLD, ((WallFailure) error.getCause()).code());
            bootstrap.drain().get(10, TimeUnit.SECONDS);
        }
    }

    @Test void changingLengthCannotRewriteInterruptedCreation() throws Exception {
        var config = GreatWallConfig.get().copy();
        config.setWallLengthBlocks(2048);
        var original = ProductionRecipeVersions.newWorld(config.semantic());
        var manifest = new WorldManifest(directory);
        var started = WorldRecipeSelection.open(manifest, false, 17, original);
        byte[] token = Files.readAllBytes(directory.resolve("creation.json"));
        config.setWallLengthBlocks(4096);
        var changed = ProductionRecipeVersions.newWorld(config.semantic());
        var error = assertThrows(WallFailure.class,
                () -> WorldRecipeSelection.open(manifest, true, 17, changed));
        assertEquals(FailureCode.RECIPE_MISMATCH, error.code());
        assertTrue(manifest.read().isEmpty());
        assertArrayEquals(token, Files.readAllBytes(directory.resolve("creation.json")));
        assertEquals(started, WorldRecipeSelection.open(manifest, true, 17, original));
    }

    @Test void canceledReadyViewCannotCancelRootProducer() throws Exception {
        try (var io = Executors.newSingleThreadExecutor()) {
            var bootstrap = new WorldBootstrap(new WorldManifest(directory.resolve("manifest")), io, 1, false);
            try {
                var canceled = bootstrap.ready(); assertTrue(canceled.cancel(false));
                bootstrap.authorizeSpawnProbe(EARLY, 11);
                bootstrap.spawnChosen(new Point3i(-1000, 64, -1000));
                bootstrap.prepareFrozen(frozen(new AtomicInteger()));
                assertNotNull(bootstrap.ready().get(30, TimeUnit.SECONDS));
                assertTrue(canceled.isCancelled());
            } finally { bootstrap.close(); bootstrap.drain().get(10, TimeUnit.SECONDS); }
        }
    }

    @Test void closeDuringAuthorizationDoesNotStartLateOracleOrPublishRecipe() throws Exception {
        var queue = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        var made = new AtomicInteger();
        var bootstrap = new WorldBootstrap(new WorldManifest(directory.resolve("manifest")), queue::add, 0, false);
        bootstrap.authorizeSpawnProbe(EARLY, 11);
        bootstrap.spawnChosen(new Point3i(-1000, 64, -1000));
        bootstrap.prepareFrozen(frozen(made));
        bootstrap.close();
        assertFalse(bootstrap.drain().isDone(), "queued disk authorization is still a live producer");
        queue.remove().run();
        bootstrap.drain().get(5, TimeUnit.SECONDS);
        assertTrue(bootstrap.ready().isCompletedExceptionally());
        assertEquals(0, made.get());
    }

    private static WorldBootstrap.Frozen frozen(AtomicInteger made) {
        return new WorldBootstrap.Frozen(BOUNDS, HASH, HASH, HASH, () -> {
            made.incrementAndGet(); return new AnalyticTerrainOracle((x, z) -> AnalyticTerrainOracle.dry(64), true);
        }, (oracle, cursor) -> true);
    }
}
