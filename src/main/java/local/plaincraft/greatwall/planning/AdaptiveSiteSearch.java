package local.plaincraft.greatwall.planning;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import local.plaincraft.greatwall.component.ImportedGateAccess;
import local.plaincraft.greatwall.component.ImportedSiteGeometry;
import local.plaincraft.greatwall.geometry.ArcLength;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.terrain.FineSampleCache;
import local.plaincraft.greatwall.terrain.NaturalTerrainOracle;

/** 水文先排除不可用里程，粗网只作筛选；整座楼逐列合格后才确定楼址。 */
final class AdaptiveSiteSearch {
    private static final int STEP = 32, RADIUS = 192, PROBE_STEP = 12, FLAT_RELIEF = 8;
    private final WorldRecipe recipe;
    private final SiteScheduler scheduler;
    private final StructureObstacleIndex obstacles;
    private final List<SiteRecord> nominal;
    private final Map<Long, ArcInterval> channels;
    private final boolean waterPass, shore;
    private final List<Owner> owners;
    private final List<SiteRecord> selected = new ArrayList<>();
    private final Map<Point2q, ColumnSample> probes = new HashMap<>();
    private int siteIndex, attempt, probeIndex, low, high;
    private List<Long> positions;
    private SiteRecord candidate;
    private record Choice(SiteRecord site, int order, int relief, int foot, int approach, SluiceLayout.Flow flow) {
        Choice(SiteRecord site, int order, int relief, int foot, int approach) {
            this(site, order, relief, foot, approach, new SluiceLayout.Flow(0, 0));
        }
        Choice withFlow(SluiceLayout.Flow measured) {
            return new Choice(site, order, relief, foot, approach, measured);
        }
        boolean canFinish(int score) {
            return score <= FLAT_RELIEF && (flow.width() == 0 || flow.full());
        }
        int score(int actualRelief, int base) {
            if (foot == Integer.MAX_VALUE) return actualRelief;
            return actualRelief + 8 * Math.max(0, Math.max(approach, base) - foot);
        }
    }
    private final List<Choice> roughSlopes = new ArrayList<>();
    private final Map<Point2q, ColumnSample> confirmed = new HashMap<>();
    private Choice exact, best;
    private int exactX, exactZ, exactLow, exactHigh;
    private Owner owner;
    private int bestRelief = Integer.MAX_VALUE;
    private BreakReason rejection = BreakReason.SLOPE;
    private List<Point2q> points;
    private int footprintCount;
    private final boolean grounded;
    private Point2q requested;
    private NaturalTerrainOracle.ColumnCursor column;

    /** 楼址任务失败时归还正在探测的原生列。 */
    void abandon(NaturalTerrainOracle oracle) {
        if (column != null) {
            oracle.abandon(column);
            column = null;
        }
    }

    AdaptiveSiteSearch(WorldRecipe recipe, SiteScheduler scheduler, StructureObstacleIndex obstacles,
            GeometryWindow window, long from, long to) {
        this.recipe = recipe;
        this.grounded = WallRecipeRules.groundedApproaches(recipe.config());
        this.scheduler = scheduler;
        this.obstacles = obstacles;
        this.waterPass = WallRecipeRules.waterPassRouting(recipe.config());
        this.shore = scheduler.landmarks() && WallRecipeRules.shoreRouting(recipe.config());
        var proposals = scheduler.proposals(window, from, to);
        this.nominal = proposals.sites();
        this.channels = proposals.channels();
        if (scheduler.landmarks()) nominal.sort(Comparator.comparingInt(
                (SiteRecord s) -> scheduler.placementPriority(s.id().kind())).reversed());
        else if (scheduler.coordinated()) nominal.sort(Comparator.comparing(s -> s.id().kind() == SiteKind.ENEMY_TOWER));
        var byIndex = new HashMap<Long, SegmentGeometry>();
        window.segments().forEach(g -> byIndex.put(g.key().index(), g));
        var entries = new ArrayList<Owner>();
        for (var prefix : window.prefixes()) {
            var geometry = byIndex.get(prefix.beforeSegment());
            entries.add(new Owner(geometry, prefix.lengthBeforeQ8()));
        }
        this.owners = List.copyOf(entries);
        // 陆楼的整段接引留在提名段内。邻段只需共查跨缝的水关和终点楼。
        if (shore) nominal.removeIf(site -> {
            if (aquatic(site.id().kind())) return false;
            var segment = ownerAt(site.globalSQ8());
            return segment.end() <= from || segment.from >= to;
        });
    }

    boolean done() { return siteIndex >= nominal.size(); }
    List<SiteRecord> result() { return List.copyOf(selected); }

    /** 仅移交本段仍要放置的楼址；重叠窗口或已淘汰楼的样本不必一直持有。 */
    void reuseVerified(List<SiteRecord> sites, Map<Point2q, ColumnSample> output) {
        for (var site : sites) if (site.state() == SiteState.PLANNED && site.globalSQ8() != 0)
            copyFootprint(site.bounds(), confirmed, output);
    }

    /** 运行期按原有单通道预算推进，启动并行取证也使用同一个裁决游标。 */
    void advance(NaturalTerrainOracle oracle) {
        if (requested == null) advance();
        if (requested == null) return;
        if (column == null) {
            int x = FixedMath.floorBlock(requested.xQ8()), z = FixedMath.floorBlock(requested.zQ8());
            column = exact == null ? oracle.beginRoute(x, z) : oracle.begin(x, z, SampleKind.REFERENCE);
        } else if (!column.done()) {
            oracle.advance(column, 1);
        } else {
            probes.put(requested, oracle.finish(column));
            column = null;
            requested = null;
            advance();
        }
    }

    /** 每步只消费原序中的一个结果。缺列时停在原位，由调度器归还通道后再分派。 */
    void advance() {
        var site = nominal.get(siteIndex);
        // 澄海楼是起点唯一端口，移动它会在路线头部留下没有接口的墙。
        if (site.globalSQ8() == 0) { finish(site); return; }
        // 同一座楼的逐列游标无需反复查询名义里程属于哪一段。
        if (owner == null) {
            owner = ownerAt(site.globalSQ8());
            positions = positions(site);
        }
        if (exact != null) { advanceExact(); return; }
        if (candidate == null) {
            var kind = site.id().kind();
            if (attempt >= positions.size()) {
                // 通水宽度只会减少，起伏只会增大。按最乐观的结果也无法胜出的楼址跳过整面精采。
                while (!roughSlopes.isEmpty()) {
                    var next = roughSlopes.removeFirst();
                    if (improves(next, next.relief())) { startExact(next); return; }
                }
                finish(best == null ? new SiteRecord(site.id(), site.globalSQ8(), site.frame(), site.bounds(),
                        SiteState.SUPPRESSED, Optional.empty(), Optional.of(rejection)) : best.site());
                return;
            }
            long s = positions.get(attempt++);
            long reach = ImportedSiteGeometry.reach(site.id()) * 256L;
            Owner inlet = owner, outlet = owner, center = owner;
            boolean coast = kind == SiteKind.COAST && WallRecipeRules.contourRouting(recipe.config());
            boolean sluice = waterPass && kind == SiteKind.SLUICE;
            if (coast || sluice) {
                if (sluice) {
                    var run = channels.get(site.globalSQ8());
                    if (s < run.fromQ8() || s >= run.toQ8()) return;
                    center = ownerAt(s);
                }
                long end = coast ? s + 24L * 256 : s + reach;
                inlet = ownerAt(s - reach);
                outlet = ownerAt(end - 1);
                if (center == null || inlet == null || outlet == null || inlet != outlet && inlet.end() != outlet.from) return;
                if (coast && (outlet.geometry.terminal().isEmpty() || outlet.end() != end)) return;
                if (inlet.unsafeWater(s - reach, end, waterPass)
                        || inlet != outlet && outlet.unsafeWater(s - reach, end, waterPass)) {
                    rejection = BreakReason.NO_SUPPORT;
                    return;
                }
            } else if (s - reach < owner.from || kind != SiteKind.COAST && s + reach > owner.end()) return;
            if (scheduler.landmarks() && s - reach < 88L * 256) return;
            if (scheduler.landmarks() || scheduler.coordinated() && kind == SiteKind.ENEMY_TOWER) {
                for (var neighbor : selected) {
                    if (neighbor.state() == SiteState.PLANNED
                            && Math.abs(s - neighbor.globalSQ8()) < reach + ImportedSiteGeometry.reach(neighbor.id()) * 256L) {
                        rejection = BreakReason.CONFLICT;
                        return;
                    }
                }
            }
            boolean onWater = sluice;
            long local = s - owner.from;
            if (!coast && !sluice) for (var water : owner.geometry.water()) {
                if (aquatic(kind) && SiteScheduler.crossable(water)) {
                    if (water.crossing().fromQ8() <= local && local < water.crossing().toQ8()) onWater = true;
                    continue;
                }
                if (water.classification() != WaterClass.DRY && water.crossing().fromQ8() < local + reach
                        && water.crossing().toQ8() > local - reach) { rejection = BreakReason.NO_SUPPORT; return; }
            }
            if (kind == SiteKind.SLUICE && !onWater) return;
            var placed = scheduler.at(site.id(), s, center.geometry, s - center.from);
            var box = ImportedSiteGeometry.bounds(placed);
            if (shore && selected.stream().anyMatch(other -> other.state() == SiteState.PLANNED
                    && SiteScheduler.overlaps(box, other.bounds()))) { rejection = BreakReason.CONFLICT; return; }
            if (box.minX() < -recipe.bounds().horizontalLimit() || box.minZ() < -recipe.bounds().horizontalLimit()
                    || box.maxXExclusive() > recipe.bounds().horizontalLimit()
                    || box.maxZExclusive() > recipe.bounds().horizontalLimit()) { rejection = BreakReason.WORLD_LIMIT; return; }
            candidate = placed;
            points = samplePoints(placed, inlet, outlet, s, reach);
            probeIndex = 0; low = Integer.MAX_VALUE; high = Integer.MIN_VALUE;
        }
        var point = points.get(probeIndex);
        var sample = probes.get(point);
        if (sample == null) { requested = point; return; }
        if (unusable(sample)) {
            rejection = BreakReason.NO_SUPPORT; candidate = null; return;
        }
        if (probeIndex < footprintCount) {
            int height = WallGrade.surface(sample);
            low = Math.min(low, height); high = Math.max(high, height);
        }
        if (++probeIndex < points.size()) return;
        var option = rank(candidate, high - low);
        candidate = null;
        if (shore && site.id().kind() == SiteKind.SLUICE) {
            var flow = SluiceLayout.flow(option.site(), probes, false);
            if (flow.width() == 0) { rejection = BreakReason.NO_SUPPORT; return; }
            option = option.withFlow(flow);
        }
        if (option.canFinish(option.relief())) startExact(option);
        else if (improves(option, option.relief())) {
            roughSlopes.add(option);
            roughSlopes.sort(Comparator.comparing(Choice::flow).reversed()
                    .thenComparingInt(Choice::relief).thenComparingInt(Choice::order));
        }
    }

    private List<Long> positions(SiteRecord site) {
        var kind = site.id().kind();
        long s = site.globalSQ8();
        if (kind == SiteKind.COAST) return List.of(s);
        var options = new LinkedHashSet<Long>();
        options.add(s);
        int radius = searchRadius(kind);
        // 水关边孔仅宽 11 格，32 格一步会从一岸直接跳到另一岸。
        int step = shore && kind == SiteKind.SLUICE ? 4 : STEP;
        for (int offset = step; offset <= radius; offset += step) {
            options.add(s + offset * 256L);
            options.add(s - offset * 256L);
            if (offset == STEP) step = STEP;
        }
        if (shore) options.addAll(SiteScheduler.bankAlternatives(site, owner.geometry, owner.from, owner.end(), selected));
        return List.copyOf(options);
    }

    private Owner ownerAt(long s) {
        for (var entry : owners) if (entry.contains(s)) return entry;
        return null;
    }

    private int searchRadius(SiteKind kind) {
        if (!scheduler.coordinated()) return RADIUS;
        // 岸边的主关与营寨可能要让出水关两侧的整段接引。优先近位，最多再试到相邻楼位附近。
        if (waterPass && (kind == SiteKind.PASS || kind == SiteKind.GATE || kind == SiteKind.CAMP)
                && (!owner.geometry.water().isEmpty() || owner.geometry.terminal().isPresent())) return 320;
        return 160;
    }

    /** 两端梯脚较低的一侧决定需要续多少级。先比较梯口与接墙高差，再为入围楼址做整面复查。 */
    private Choice rank(SiteRecord site, int relief) {
        if (scheduler.landmarks() && site.id().kind() != SiteKind.GATE) {
            int base = low;
            // 楼内虽平，接墙端外紧贴陡坎也会把整栋楼顶起来。先比较入口及缓坡所需的最低高度。
            for (int i = footprintCount; i < points.size() - 2; i += 3) {
                base = Math.max(base, height(i));
                base = Math.max(base, height(i + 1) - 6);
                base = Math.max(base, height(i + 2) - 10);
            }
            return new Choice(site, attempt, relief + 8 * (base - low), low, base);
        }
        if (!grounded || site.id().kind() != SiteKind.GATE)
            return new Choice(site, attempt, relief, Integer.MAX_VALUE, Integer.MIN_VALUE);
        int west = height(footprintCount), east = height(footprintCount + 1);
        int foot = Math.min(west, east);
        int base = Math.max(west, east);
        int firstPort = footprintCount + 2;
        if (WallRecipeRules.hasLandmarks(recipe.config().templateVersion())) {
            // 两个洞口和券洞中央都要接地。仅梯脚等高时也不能放过门前深沟。
            for (int i = 0; i < 3; i++) {
                int door = height(firstPort++);
                foot = Math.min(foot, door);
                base = Math.max(base, door);
            }
        }
        for (int i = firstPort; i < points.size() - 2; i += 3) {
            base = Math.max(base, height(i));
            base = Math.max(base, height(i + 1) - 3);
            base = Math.max(base, height(i + 2) - 5);
        }
        return new Choice(site, attempt, relief + 8 * (base - foot), foot, base);
    }

    private int height(int index) { return WallGrade.surface(probes.get(points.get(index))); }

    private boolean improves(Choice option, int relief) {
        if (best == null) return true;
        int flow = option.flow().compareTo(best.flow());
        if (flow != 0) return flow > 0;
        return relief < bestRelief || relief == bestRelief && option.order() < best.order();
    }

    private void startExact(Choice option) {
        // 三排粗探仍按原顺序排队，轮到本楼时才借用同一水道先前楼位的逐列证据。
        // 任何一排的干地都能封住一条通路。整面复核只会减少通水量、增加接坡代价。
        if (option.flow().width() > 0 && attempt > 1) {
            var upper = SluiceLayout.upperBound(option.site(), probes);
            if (upper.width() == 0) { rejection = BreakReason.NO_SUPPORT; return; }
            option = option.withFlow(upper);
            if (!option.canFinish(option.relief()) && !improves(option, option.relief())) return;
        }
        exact = option;
        exactX = option.site().bounds().minX(); exactZ = option.site().bounds().minZ();
        exactLow = Integer.MAX_VALUE; exactHigh = Integer.MIN_VALUE;
    }

    boolean needsColumns() { return requested != null; }

    /** 相邻段已测过的接缝楼址逐列消耗当前裁决预算，跳过空批次的派发和回收。 */
    boolean reuseRequested(ReferenceColumnMemo memo) {
        long key = FineSampleCache.pack(FixedMath.floorBlock(requested.xQ8()), FixedMath.floorBlock(requested.zQ8()));
        var known = memo.surveyed(key);
        if (known == null) return false;
        probes.put(requested, known);
        requested = null;
        return true;
    }

    /** 每批只取当前候选。楼脚首排先验证水况，随后按空闲通道并行推进相邻单元排。 */
    SiteProbeBatch batch(int width, int lanes) {
        var missing = new LinkedHashSet<Point2q>();
        if (exact == null) {
            // 深水候选往往在第一排就失格，先取四个疏点，合格后再扩到空闲通道数。
            int limit = probeIndex == 0 ? 4 : Math.max(4, lanes);
            for (int i = probeIndex; i < points.size() && missing.size() < limit; i++) {
                var point = points.get(i);
                var known = probes.get(point);
                if (known == null) missing.add(point);
                else if (unusable(known)) break;
            }
        } else {
            var box = exact.site().bounds();
            int across = Math.floorDiv(box.maxXExclusive() - 1, width) - Math.floorDiv(box.minX(), width) + 1;
            // 同一噪声单元只交给一个通道。首排通过后再扩到四排，限制遇到陡坡或窄水时的无效取证。
            int rows = exactZ == box.minZ() ? 1 : Math.min(4, Math.ceilDiv(lanes, across));
            int endZ = Math.min(box.maxZExclusive(), exactZ + rows * width - Math.floorMod(exactZ, width));
            for (int z = exactZ; z < endZ; z++) {
                for (int x = z == exactZ ? exactX : box.minX(); x < box.maxXExclusive(); x++) {
                    var point = center(x, z);
                    if (!probes.containsKey(point)) missing.add(point);
                }
            }
        }
        return new SiteProbeBatch(missing, exact != null, width, lanes, nominal.get(siteIndex).id().kind());
    }

    void provide(SiteProbeBatch batch) {
        batch.copyInto(probes);
        if (!probes.containsKey(requested)) throw new IllegalStateException("楼址批次缺少当前列");
        requested = null;
    }

    private static Point2q center(int x, int z) { return new Point2q(x * 256L + 128, z * 256L + 128); }

    private static boolean aquatic(SiteKind kind) {
        return kind == SiteKind.SLUICE || kind == SiteKind.COAST;
    }

    private boolean unusable(ColumnSample sample) {
        return !ImportedSiteHeightPolicy.usableColumn(sample, nominal.get(siteIndex).id().kind());
    }

    private void advanceExact() {
        var box = exact.site().bounds();
        var point = center(exactX, exactZ);
        var sample = probes.get(point);
        if (sample == null) { requested = point; return; }
        if (unusable(sample)) { rejection = BreakReason.NO_SUPPORT; exact = null; return; }
        int height = WallGrade.surface(sample);
        exactLow = Math.min(exactLow, height);
        exactHigh = Math.max(exactHigh, height);
        int relief = exactHigh - exactLow;
        // 门楼马道至少要比楼脚最高点高一格。已知高差和接坡代价只会上升，平地仍按原序优先。
        int lowerBound = exact.score(relief, exactHigh + 1 - WallGrade.BODY_HEIGHT);
        if (lowerBound > FLAT_RELIEF && !improves(exact, lowerBound)) { exact = null; return; }
        if (++exactX < box.maxXExclusive()) return;
        exactX = box.minX();
        if (++exactZ < box.maxZExclusive()) return;

        // 与预排和全窗定稿共用门洞、梯脚及楼体约束；接坡终态仍由真实墙幅复核。
        var option = exact; exact = null;
        var site = option.site();
        if (site.id().kind() == SiteKind.SLUICE) {
            var flow = SluiceLayout.flow(site, probes, true);
            if (flow.width() == 0) { rejection = BreakReason.NO_SUPPORT; return; }
            if (shore) option = option.withFlow(flow);
        }
        int walk = ImportedSiteHeightPolicy.platform(site, exactHigh, recipe.config(), probes);
        int shift = walk - site.frame().walkY();
        if (box.minY() + shift < recipe.bounds().minY() || box.maxYExclusive() + shift > recipe.bounds().maxYExclusive()) {
            rejection = BreakReason.WORLD_LIMIT; return;
        }
        if (obstacles.intersects(box, box.minY() + shift, box.maxYExclusive() + shift)) {
            rejection = BreakReason.STRUCTURE_CONFLICT; return;
        }
        int score = option.score(relief, walk - WallGrade.BODY_HEIGHT);
        if (option.canFinish(score)) { finish(site); return; }
        if (improves(option, score)) { best = option; bestRelief = score; }
    }

    private static void copyFootprint(Bounds b, Map<Point2q, ColumnSample> source, Map<Point2q, ColumnSample> output) {
        for (int z = b.minZ(); z < b.maxZExclusive(); z++) for (int x = b.minX(); x < b.maxXExclusive(); x++) {
            var p = center(x, z);
            output.put(p, java.util.Objects.requireNonNull(source.get(p), "获选楼址缺少逐列证据"));
        }
    }

    private void finish(SiteRecord site) {
        if (site.state() == SiteState.PLANNED && site.globalSQ8() != 0) copyFootprint(site.bounds(), probes, confirmed);
        selected.add(site); siteIndex++; attempt = 0; best = null; candidate = null;
        bestRelief = Integer.MAX_VALUE; rejection = BreakReason.SLOPE;
        owner = null; probes.clear(); roughSlopes.clear();
    }

    private List<Point2q> samplePoints(SiteRecord site, Owner inlet, Owner outlet, long s, long reach) {
        var box = site.bounds();
        var result = new ArrayList<Point2q>();
        // 实际正交包围盒按 12 格网格抽样，两侧接引仍检查水体和缺证。
        for (int z = box.minZ(); ; z = Math.min(z + PROBE_STEP, box.maxZExclusive() - 1)) {
            for (int x = box.minX(); ; x = Math.min(x + PROBE_STEP, box.maxXExclusive() - 1)) {
                result.add(new Point2q(x * 256L + 128, z * 256L + 128));
                if (x == box.maxXExclusive() - 1) break;
            }
            if (z == box.maxZExclusive() - 1) break;
        }
        if (shore && site.id().kind() == SiteKind.SLUICE) SluiceLayout.addProbes(site, result);
        footprintCount = result.size();
        if (grounded && site.id().kind() == SiteKind.GATE) {
            var layout = ImportedSiteGeometry.layout(site);
            for (boolean east : new boolean[]{false, true}) {
                var foot = ImportedGateAccess.entrance(layout, east);
                result.add(center(foot.x(), foot.z()));
            }
            if (WallRecipeRules.hasLandmarks(recipe.config().templateVersion())) {
                for (int z : new int[]{0, 16, 31}) {
                    var door = layout.place(new Point3i(56, 0, z));
                    result.add(center(door.x(), door.z()));
                }
            }
        }
        if (scheduler.landmarks() || grounded && site.id().kind() == SiteKind.GATE) {
            for (var port : ImportedSiteGeometry.layout(site).ports()) for (int step : new int[]{4, 16, 24}) {
                var p = port.cell(step, 0, 0);
                result.add(center(p.x(), p.z()));
            }
        }
        result.add(inlet.sample(s - reach));
        result.add(outlet.sample(Math.min(s + reach, outlet.end())));
        return result;
    }

    private record Owner(SegmentGeometry geometry, long from) {
        long fullEnd() { return from + geometry.localSQ8().getLast(); }
        long end() { return geometry.terminal().map(t -> from + t.localSQ8()).orElseGet(this::fullEnd); }
        boolean contains(long s) { return s >= from && s < end(); }
        Point2q sample(long s) {
            var point = ArcLength.pointAt(geometry, s - from);
            return center(FixedMath.floorBlock(point.xQ8()), FixedMath.floorBlock(point.zQ8()));
        }
        boolean unsafeWater(long start, long end, boolean waterPass) {
            return geometry.water().stream().anyMatch(w -> w.classification() != WaterClass.DRY
                    && (!SiteScheduler.crossable(w) || waterPass && w.classification() == WaterClass.WIDE)
                    && w.crossing().fromQ8() < end - from
                    && w.crossing().toQ8() > start - from);
        }
    }
}
