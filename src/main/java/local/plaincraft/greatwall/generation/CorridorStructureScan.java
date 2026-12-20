package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Function;
import java.util.function.IntConsumer;
import local.plaincraft.greatwall.GreatWallMod;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

/**
 * 先用种子和放置规则筛选长城走廊中的起点，再在内存里拼装结构，避免为预热加载实体区块。
 * 拼图结构的边界依赖拼装结果，单靠定位点无法确定墙体需要避让的范围。
 */
public final class CorridorStructureScan {
    private static final boolean TRACE_OVERLAP = Boolean.getBoolean("plaincraft.structureScanOverlap");
    private static final boolean TRACE_TAIL = Boolean.getBoolean("plaincraft.structureScanTailTrace");
    /** 两级派生缓存共用修订号；候选坐标修正后，旧的漏扫结果不能参与新计划。 */
    public static final String CACHE_REVISION = "v3";

    private CorridorStructureScan() {
    }

    /** 保留起点区块：定位偏移可以跨区块，不能用定位点还原生成种子和坐标。 */
    public record Candidate(ChunkPos startChunk, Holder<StructureSet> structureSet) {
    }

    /** 单个结构部件的边界及其所属起点。 */
    public record OwnedBox(String structureId, long startChunkKey, BoundingBox box) {
    }

    /** 以区块坐标为包含端点的矩形边界，筛选对地表选线有影响的起点。 */
    public static List<Candidate> predictCandidates(ServerLevel level, int minChunkX, int minChunkZ,
            int maxChunkX, int maxChunkZ) {
        return predictCandidates(level, minChunkX, minChunkZ, maxChunkX, maxChunkZ, null);
    }

    /** 斜向走廊的外接矩形较大，按方块坐标的定位点与轴线距离进一步裁剪。 */
    public static List<Candidate> predictCandidates(ServerLevel level, int minChunkX, int minChunkZ,
            int maxChunkX, int maxChunkZ, Corridor corridor) {
        if (level == null || !Level.OVERWORLD.equals(level.dimension())) return List.of();
        return predictCandidates(level.getChunkSource().getGeneratorState(), minChunkX, minChunkZ,
                maxChunkX, maxChunkZ, corridor, null, adaptiveScanWorkers());
    }

    /** 会话内复用独立工作池，外层扫描线程不占用这里的候选解析槽位。 */
    static List<Candidate> predictCandidates(ChunkGeneratorStructureState state, int minChunkX, int minChunkZ,
            int maxChunkX, int maxChunkZ, Corridor corridor, ExecutorService sharedPool, int parallelism) {
        List<Candidate> result = new ArrayList<>();
        for (Holder<StructureSet> holder : state.possibleStructureSets()) {
            if (!isSurfaceRelevant(holder)) continue;
            StructurePlacement placement = holder.value().placement();
            if (placement instanceof ConcentricRingsStructurePlacement rings) {
                List<ChunkPos> positions = state.getRingPositionsFor(rings);
                if (positions == null) continue;
                for (ChunkPos candidate : positions) {
                    addCandidate(state, holder, placement, candidate, minChunkX, minChunkZ,
                            maxChunkX, maxChunkZ, corridor, result);
                }
                continue;
            }
            if (placement instanceof RandomSpreadStructurePlacement randomSpread) {
                int spacing = randomSpread.spacing();
                int startI = Math.floorDiv(minChunkX, spacing);
                int endI = Math.floorDiv(maxChunkX, spacing);
                int startJ = Math.floorDiv(minChunkZ, spacing);
                int endJ = Math.floorDiv(maxChunkZ, spacing);
                for (int i = startI; i <= endI; i++) {
                    for (int j = startJ; j <= endJ; j++) {
                        ChunkPos candidate = randomSpread.getPotentialStructureChunk(
                                state.getLevelSeed(), i * spacing, j * spacing);
                        addCandidate(state, holder, placement, candidate, minChunkX, minChunkZ,
                                maxChunkX, maxChunkZ, corridor, result);
                    }
                }
                continue;
            }
            predictCustom(state, holder, placement, minChunkX, minChunkZ, maxChunkX, maxChunkZ,
                    corridor, result, sharedPool, parallelism);
        }
        return List.copyOf(result);
    }

    /** 自定义定位点可随区块变化；只按真实定位点过滤，不能拿区块坐标裁方块走廊。 */
    static void predictCustom(ChunkGeneratorStructureState state, Holder<StructureSet> holder,
                              StructurePlacement placement, int minX, int minZ, int maxX, int maxZ,
                              Corridor corridor, List<Candidate> result) {
        predictCustom(state, holder, placement, minX, minZ, maxX, maxZ, corridor, result,
                null, adaptiveScanWorkers());
    }

    private static void predictCustom(ChunkGeneratorStructureState state, Holder<StructureSet> holder,
                              StructurePlacement placement, int minX, int minZ, int maxX, int maxZ,
                              Corridor corridor, List<Candidate> result, ExecutorService sharedPool, int parallelism) {
        // 已取消的扫描不分派工作；否则快速完成的首带可能先被收进半批结果。
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("长城候选扫描已中止");
        int rows = maxX - minX + 1;
        int crews = Math.min(Math.max(1, parallelism), rows);
        if (crews <= 1) {
            predictCustomRows(state, holder, placement, minX, minZ, maxX, maxZ, corridor, result);
            return;
        }
        // 各带独立扫描，最后按原来的 X/Z 顺序合并，解析不依赖线程先后。
        int rowsPerCrew = Math.ceilDiv(rows, crews);
        var pool = sharedPool != null ? sharedPool : Executors.newFixedThreadPool(crews, task -> {
            Thread thread = new Thread(task, "pgw-corridor-predict");
            thread.setDaemon(true);
            return thread;
        });
        try {
            var bands = new ArrayList<Callable<List<Candidate>>>(crews);
            for (int x = minX; x <= maxX; x += rowsPerCrew) {
                int from = x;
                int to = Math.min(maxX, from + rowsPerCrew - 1);
                bands.add(() -> {
                    var matches = new ArrayList<Candidate>();
                    predictCustomRows(state, holder, placement, from, minZ, to, maxZ, corridor, matches);
                    return matches;
                });
            }
            for (var band : runScanTasks(pool, bands)) result.addAll(band);
        } finally {
            if (sharedPool == null) pool.shutdownNow();
        }
    }

    /** 按提交顺序收取完整结果，失败或取消只终止本次扫描的子任务。 */
    static <T> List<T> runScanTasks(ExecutorService executor, List<? extends Callable<T>> tasks) {
        List<Future<T>> futures = new ArrayList<>(tasks.size());
        try {
            for (Callable<T> task : tasks) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("结构扫描已取消");
                futures.add(executor.submit(task));
            }
            List<T> results = new ArrayList<>(futures.size());
            for (Future<T> future : futures) results.add(future.get());
            return results;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("结构扫描已取消");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof CancellationException cancelled) throw cancelled;
            throw new CompletionException(failure.getCause());
        } finally {
            for (Future<T> future : futures) future.cancel(true);
        }
    }

    private static void predictCustomRows(ChunkGeneratorStructureState state, Holder<StructureSet> holder,
                                          StructurePlacement placement, int fromX, int minZ, int toX, int maxZ,
                                          Corridor corridor, List<Candidate> result) {
        for (int x = fromX; x <= toX; x++) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("长城候选扫描已中止");
            for (int z = minZ; z <= maxZ; z++) {
                addCandidate(state, holder, placement, new ChunkPos(x, z), fromX, minZ, toX, maxZ, corridor, result);
            }
        }
    }

    /** 走廊的起止点与半宽均以方块为单位。 */
    public record Corridor(int originX, int originZ, int endX, int endZ, int halfWidth) {
        /** 保留原来向零取整的投影，再判断点是否落入走廊。 */
        boolean within(int x, int z) {
            long dx = (long) endX - originX, dz = (long) endZ - originZ;
            long lenSq = dx * dx + dz * dz;
            if (lenSq == 0) {
                long ddx = x - originX, ddz = z - originZ;
                return ddx * ddx + ddz * ddz <= (long) halfWidth * halfWidth;
            }
            long t = ((long) (x - originX) * dx + (long) (z - originZ) * dz);
            long cx, cz;
            if (t <= 0) { cx = originX; cz = originZ; }
            else if (t >= lenSq) { cx = endX; cz = endZ; }
            else { cx = originX + projectionOffset(dx, t, lenSq); cz = originZ + projectionOffset(dz, t, lenSq); }
            long ddx = x - cx, ddz = z - cz;
            return ddx * ddx + ddz * ddz <= (long) halfWidth * halfWidth;
        }

        private static long projectionOffset(long delta, long dot, long lengthSquared) {
            // 超长斜线的三次量级乘积会溢出；绝对值相除再还原符号，保持原取整方向。
            long magnitude = local.plaincraft.greatwall.geometry.FixedMath.mulDiv(Math.abs(delta), dot, lengthSquared);
            return delta < 0 ? -magnitude : magnitude;
        }
    }

    /** 对通过放置规则的候选调用原版拼装，取得每个部件的真实边界。 */
    public static List<OwnedBox> resolveBoxes(ServerLevel level, List<Candidate> candidates) {
        return resolveBoxes(level, candidates, null);
    }

    /** 进度按处理完的候选累计计数，包含无结构的起点。 */
    public static List<OwnedBox> resolveBoxes(ServerLevel level, List<Candidate> candidates,
                                              IntConsumer progress) {
        if (level == null || candidates == null || candidates.isEmpty()) return List.of();
        return resolveCandidates(candidates, progress, null, adaptiveScanWorkers(),
                generator(level, level.getChunkSource().getGeneratorState(), candidates));
    }

    /** 先保留每个起点的完整结果，再去重。相邻窗口可能只包含两个重叠起点中的一个。 */
    static List<OwnedBox> resolveCandidates(List<Candidate> candidates, IntConsumer progress,
            ExecutorService sharedPool, int parallelism, Function<Candidate, List<OwnedBox>> resolve) {
        if (candidates.isEmpty()) return List.of();
        boolean parallel = parallelism > 1 && candidates.size() >= 64;
        // 线程只填自己领取的下标，全部结束后按原候选顺序合并，重复盒的归属与完成先后无关。
        var results = new AtomicReferenceArray<List<OwnedBox>>(candidates.size());
        if (parallel) {
            resolveParallel(candidates, progress, sharedPool, parallelism, resolve, results);
        } else {
            for (int index = 0; index < candidates.size(); index++) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("结构扫描已取消");
                results.set(index, resolve.apply(candidates.get(index)));
                int done = index + 1;
                if (progress != null && (done % 8 == 0 || done == candidates.size())) progress.accept(done);
            }
        }
        record Piece(String id, BoundingBox box) {}
        Set<Piece> seen = new HashSet<>();
        List<OwnedBox> merged = new ArrayList<>();
        for (int i = 0; i < results.length(); i++) {
            for (var owned : results.get(i)) {
                if (seen.add(new Piece(owned.structureId(), owned.box()))) {
                    // BoundingBox 可被下游原地移动，窗口只取得副本。
                    merged.add(new OwnedBox(owned.structureId(), owned.startChunkKey(), owned.box().moved(0, 0, 0)));
                }
            }
        }
        if (parallel) {
            merged.sort(java.util.Comparator.comparing(OwnedBox::structureId)
                    .thenComparingInt(box -> box.box().minX())
                    .thenComparingInt(box -> box.box().minY())
                    .thenComparingInt(box -> box.box().minZ())
                    .thenComparingInt(box -> box.box().maxX())
                    .thenComparingInt(box -> box.box().maxY())
                    .thenComparingInt(box -> box.box().maxZ()));
        }
        return List.copyOf(merged);
    }

    private static void resolveParallel(List<Candidate> candidates, IntConsumer progress, ExecutorService sharedPool,
            int parallelism, Function<Candidate, List<OwnedBox>> resolve,
            AtomicReferenceArray<List<OwnedBox>> results) {
        var done = new java.util.concurrent.atomic.AtomicInteger();
        var parts = new ArrayList<Callable<Void>>(parallelism);
        var executor = sharedPool != null ? sharedPool : Executors.newFixedThreadPool(parallelism, task -> {
            Thread thread = new Thread(task, "pgw-corridor-resolve");
            thread.setDaemon(true);
            return thread;
        });
        try {
            // 原版结构集按注册顺序聚在一起，村庄等重候选用小批次动态领取，减少尾段空等。
            int batch = Math.max(1, Math.min(32, candidates.size() / (parallelism * 8) + 1));
            var cursor = new java.util.concurrent.atomic.AtomicInteger();
            var tailStart = TRACE_TAIL ? new java.util.concurrent.atomic.AtomicLong() : null;
            int tailThreshold = candidates.size() - Math.max(1, candidates.size() / 100);
            for (int p = 0; p < parallelism; p++) {
                parts.add(() -> {
                    while (true) {
                        int from = cursor.get();
                        if (from >= candidates.size()) break;
                        int to = from + scanBatchSize(candidates.size() - from, parallelism, batch);
                        if (!cursor.compareAndSet(from, to)) continue;
                        int reported = from;
                        for (int index = from; index < to; index++) {
                            if (Thread.currentThread().isInterrupted()) throw new CancellationException("结构扫描已取消");
                            results.set(index, resolve.apply(candidates.get(index)));
                            int count = index + 1 - reported;
                            if (count < 8 && index + 1 != to) continue;
                            reported = index + 1;
                            int total = done.addAndGet(count);
                            if (tailStart != null && total >= tailThreshold && total - count < tailThreshold) {
                                tailStart.compareAndSet(0L, System.nanoTime());
                            }
                            if (progress != null) progress.accept(total);
                        }
                    }
                    return null;
                });
            }
            runScanTasks(executor, parts);
            if (tailStart != null && tailStart.get() != 0) {
                GreatWallMod.LOGGER.info("[GreatWall:结构尾段] 已完成={} 尾段候选={} 等待毫秒={}",
                        done.get(), candidates.size() - tailThreshold, (System.nanoTime() - tailStart.get()) / 1_000_000L);
            }
        } finally {
            if (sharedPool == null) executor.shutdownNow();
        }
    }

    static int scanBatchSize(int remaining, int workers, int batch) {
        // 搜到末尾时少预领任务，让先完成的线程仍能接到尚未开始的候选。
        if (remaining <= workers * 4) return 1;
        return Math.min(batch, remaining <= workers * batch ? 4 : remaining);
    }

    /** 并发上限同时受核心数和堆容量约束。 */
    static int adaptiveScanWorkers() {
        int processors = Math.max(1, Runtime.getRuntime().availableProcessors());
        long heapGiB = Math.max(1L, Math.max(512L, Runtime.getRuntime().maxMemory() / (1024L * 1024L)) / 1024L);
        int cpuBudget = processors >= 12 ? Math.max(2, processors - 2) : Math.max(2, processors / 3);
        int memoryBudget = heapGiB <= 4L ? 2
                : heapGiB <= 8L ? 4
                : heapGiB <= 16L ? 12
                : heapGiB <= 24L ? 14
                : 16;
        return Math.max(2, Math.min(16, Math.min(cpuBudget, memoryBudget)));
    }

    /** 累计原版拼装得到的有效结构、空候选和部件数。复用完整候选时不重复记账。 */
    private static final java.util.concurrent.atomic.LongAdder STARTS = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder EMPTY_CANDIDATES = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder PIECES = new java.util.concurrent.atomic.LongAdder();
    /** 维度群系过滤只记录潜在跳过量，不影响原版加权选择。 */
    private static final java.util.concurrent.atomic.LongAdder FILTER_TESTED = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder FILTER_WOULD_SKIP = new java.util.concurrent.atomic.LongAdder();

    /** 进程启动以来的有效结构、空候选和部件数。 */
    public static long[] scanYield() {
        return new long[] {STARTS.sum(), EMPTY_CANDIDATES.sum(), PIECES.sum()};
    }

    /** 群系过滤试算中已检查的候选数和可跳过的候选数。 */
    public static long[] filterYield() {
        return new long[] {FILTER_TESTED.sum(), FILTER_WOULD_SKIP.sum()};
    }
    private static Set<Holder<StructureSet>> impossibleSets(ServerLevel level, List<Candidate> candidates) {
        var biomes = level.getChunkSource().getGenerator().getBiomeSource().possibleBiomes();
        Set<Holder<StructureSet>> checked = new HashSet<>();
        Set<Holder<StructureSet>> impossible = new HashSet<>();
        for (var candidate : candidates) {
            var set = candidate.structureSet();
            if (!checked.add(set) || set.value().structures().isEmpty()) continue;
            if (set.value().structures().stream()
                    .noneMatch(entry -> entry.structure().value().biomes().stream().anyMatch(biomes::contains))) {
                impossible.add(set);
            }
        }
        return Set.copyOf(impossible);
    }

    /** 生成器和群系交集在窗口内固定。缓存键按单个起点划分，先收全其部件再交给走廊做去重。 */
    static Function<Candidate, List<OwnedBox>> generator(ServerLevel level, ChunkGeneratorStructureState generatorState,
                                                       List<Candidate> candidates) {
        var impossibleInDimension = impossibleSets(level, candidates);
        var generator = level.getChunkSource().getGenerator();
        var structureManager = level.getStructureManager();
        long seed = generatorState.getLevelSeed();
        return candidate -> {
            Holder<StructureSet> setHolder = candidate.structureSet();
            StructureSet structureSet = setHolder.value();
            // 候选已用原始区块通过放置规则，这里沿用同一区块；再查一次只会重复排斥区计算。
            ChunkPos pos = candidate.startChunk();
            List<StructureSet.StructureSelectionEntry> entries = structureSet.structures();
            if (entries.isEmpty()) return List.of();
            // 整合包实测命中为零，暂只记账，不改变原生加权选择或跳过任何结构。
            FILTER_TESTED.increment();
            if (impossibleInDimension.contains(setHolder)) FILTER_WOULD_SKIP.increment();
            long scanStarted = TRACE_OVERLAP ? System.nanoTime() : 0;
            ArrayList<StructureSet.StructureSelectionEntry> remaining =
                    entries.size() == 1 ? null : new ArrayList<>(entries);
            var random = STRUCTURE_SELECTION_RANDOM.get();
            random.setLargeFeatureSeed(seed, pos.x, pos.z);
            while (remaining == null || !remaining.isEmpty()) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("结构扫描已取消");
                List<StructureSet.StructureSelectionEntry> candidates1 =
                        remaining == null ? entries : remaining;
                int totalWeight = 0;
                for (StructureSet.StructureSelectionEntry entry : candidates1) {
                    totalWeight += entry.weight();
                }
                int selected = random.nextInt(totalWeight);
                int selectedIndex = 0;
                for (int i = 0; i < candidates1.size(); i++) {
                    selected -= candidates1.get(i).weight();
                    if (selected < 0) {
                        selectedIndex = i;
                        break;
                    }
                }
                StructureSet.StructureSelectionEntry entry = candidates1.get(selectedIndex);
                Structure structure = entry.structure().value();
                StructureStart start = structure.generate(
                        level.registryAccess(),
                        generator,
                        generator.getBiomeSource(),
                        generatorState.randomState(),
                        structureManager,
                        seed,
                        pos,
                        0,
                        level,
                        structure.biomes()::contains);
                if (start != null && start.isValid()) {
                    traceOverlap(level, setHolder, pos, scanStarted, "present");
                    String id = structureId(level, structure);
                    STARTS.increment();
                    var result = new ArrayList<OwnedBox>(start.getPieces().size());
                    for (var piece : start.getPieces()) {
                        result.add(new OwnedBox(id, pos.toLong(), piece.getBoundingBox()));
                    }
                    PIECES.add(result.size());
                    return result;
                }
                if (remaining == null) break;
                remaining.remove(selectedIndex);
            }
            traceOverlap(level, setHolder, pos, scanStarted, "empty");
            EMPTY_CANDIDATES.increment();
            return List.of();
        };
    }

    /** 与道路使用同一维度和结构起点键，只计完成的原生解析，不共享结果或过滤候选。 */
    private static void traceOverlap(ServerLevel level, Holder<StructureSet> holder, ChunkPos pos,
                                     long started, String outcome) {
        if (!TRACE_OVERLAP) return;
        holder.unwrapKey().ifPresent(key -> GreatWallMod.LOGGER.info(
                "【结构扫描重叠采样】 [STRUCTURE-SCAN-OVERLAP] source=wall level={} dimension={} set={} x={} z={} outcome={} nanos={}",
                System.identityHashCode(level), level.dimension().location(), key.location(), pos.x, pos.z, outcome,
                System.nanoTime() - started));
    }

    private static void addCandidate(ChunkGeneratorStructureState state, Holder<StructureSet> setHolder,
            StructurePlacement placement, ChunkPos candidate, int minChunkX, int minChunkZ,
            int maxChunkX, int maxChunkZ, Corridor corridor, List<Candidate> result) {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException("结构扫描已取消");
        if (candidate.x < minChunkX || candidate.x > maxChunkX
                || candidate.z < minChunkZ || candidate.z > maxChunkZ) return;
        // 走廊外无需调用原版放置与排斥区判定；模组自定义偏移仍由它自己的定位规则解释。
        if (corridor != null) {
            var locatePos = placement.getLocatePos(candidate);
            if (!corridor.within(locatePos.getX(), locatePos.getZ())) return;
        }
        if (!placement.isStructureChunk(state, candidate.x, candidate.z)) return;
        result.add(new Candidate(candidate, setHolder));
    }

    private static boolean isSurfaceRelevant(Holder<StructureSet> structureSet) {
        if (structureSet == null) return false;
        String id = structureSet.unwrapKey().map(key -> key.location().toString()).orElse("")
                .toLowerCase(Locale.ROOT);
        // 地下和水下结构沿用原有排除表，避免墙体为地表以外的结构偏移。
        return !id.contains("monster_room") && !id.contains("nether_fossil")
                && !id.contains("mineshaft") && !id.contains("ancient_city")
                && !id.contains("stronghold") && !id.contains("trial_chambers")
                && !id.contains("buried_treasure") && !id.contains("ocean_ruin")
                && !id.contains("shipwreck") && !id.contains("monument");
    }

    private static String structureId(ServerLevel level, Structure structure) {
        var registry = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);
        var key = registry.getKey(structure);
        return key == null ? "unknown" : key.toString();
    }

    private static final ThreadLocal<net.minecraft.world.level.levelgen.WorldgenRandom> STRUCTURE_SELECTION_RANDOM =
            ThreadLocal.withInitial(() -> new net.minecraft.world.level.levelgen.WorldgenRandom(
                    new net.minecraft.world.level.levelgen.LegacyRandomSource(0L)));
}
