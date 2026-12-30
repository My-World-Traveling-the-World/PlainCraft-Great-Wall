package local.plaincraft.greatwall.generation;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.geometry.Projection;
import local.plaincraft.greatwall.geometry.Rasterizer;
import local.plaincraft.greatwall.component.ComponentTemplate;
import local.plaincraft.greatwall.component.S1TemplateSet;
import local.plaincraft.greatwall.component.S2TemplateSet;
import local.plaincraft.greatwall.component.ExactFootprintTemplate;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.persistence.EvidenceCodec;
import local.plaincraft.greatwall.planning.ImportedSamplingFootprint;

/** 逐归属区块计算规范覆盖包络，包含潜在模板和退让范围。 */
public final class CoveragePlanner {
    private final java.util.Map<SiteKind,ComponentTemplate> templates;
    private final int version;
    private final boolean exact;
    private final java.util.Map<Long,List<ImportedSamplingFootprint.Attachment>> supplemental;
    private static final java.util.Comparator<ChunkKey> OWNER_ORDER = java.util.Comparator.comparing(ChunkKey::dimension)
            .thenComparingInt(ChunkKey::x).thenComparingInt(ChunkKey::z);
    public CoveragePlanner() { this(1); }
    public CoveragePlanner(int version) { this(version, false); }

    public CoveragePlanner(int version, boolean exact) {
        this(version,exact,java.util.Map.of());
    }

    /** 补列和施工共用同一份附加足迹，不能采到了地形却仍按旧区块集合裁掉新收口。 */
    public CoveragePlanner(int version,boolean exact,java.util.Map<Long,List<ImportedSamplingFootprint.Attachment>> supplemental) {
        this.version=version;
        this.exact=exact;
        var frozen=new java.util.HashMap<Long,List<ImportedSamplingFootprint.Attachment>>();
        supplemental.forEach((segment,boxes)->frozen.put(segment,List.copyOf(boxes)));
        this.supplemental=java.util.Map.copyOf(frozen);
        templates=imported()?S2TemplateSet.create(0,(i,p,l,w,s,h)->S1TemplateSet.material(i.family(),i.redSandstone(),p), version)
                :S1TemplateSet.create(0);
    }
    /** 判断当前配方是否使用作者模板，决定跨段半单元与模板占地的处理规则。 */
    public boolean imported() { return WallRecipeRules.usesAuthoredTemplates(version); }
    public Coverage forChunk(ChunkKey chunk,PlanWindow plans,DimensionBounds bounds) {
        var stations=stations(plans);
        int min=Integer.MAX_VALUE,max=Integer.MIN_VALUE;
        long x0=(long)chunk.x()*16,z0=(long)chunk.z()*16;
        for(var s:stations) {
            long x=Math.floorDiv(s.point().xQ8(),256),z=Math.floorDiv(s.point().zQ8(),256);
            if(x>=x0-196&&x<x0+16+196&&z>=z0-196&&z<z0+16+196) {
                min=Math.min(min,s.walkY()-35);max=Math.max(max,s.walkY()+8);
            }
        }
        for(var plan:plans.plans())for(var site:plan.sites()) {
            var b=site.bounds();
            if(b.minX()<x0+16+128&&b.maxXExclusive()>x0-128&&b.minZ()<z0+16+128&&b.maxZExclusive()>z0-128) {
                min=Math.min(min,Math.min(site.frame().walkY()-35,b.minY()));
                max=Math.max(max,Math.max(site.frame().walkY()+8,b.maxYExclusive()));
            }
        }
        // 模板实际占地可能超出固定站点或楼址窗口，这类已接纳区块按整个维度高度采集。
        if(min==Integer.MAX_VALUE) {
            min=bounds.minY();max=bounds.maxYExclusive();
        } else {
            min=Math.max(min,bounds.minY());max=Math.min(max,bounds.maxYExclusive());
        }
        if(min>=max)throw new WallFailure(FailureCode.OUT_OF_BOUNDS,"empty vertical coverage");
        var bases=new ArrayList<Integer>();
        for(int base=Math.floorDiv(min,128)*128;base<max;base=Math.addExact(base,128))bases.add(base);
        if(bases.size()>64)throw new WallFailure(FailureCode.CAPACITY,"coverage exceeds 64 pages");
        var coverage=new Coverage(chunk,bases,new Bounds(Math.toIntExact(x0),min,Math.toIntExact(z0),
                Math.toIntExact(x0+16),max,Math.toIntExact(z0+16)),"0".repeat(64));
        return new Coverage(chunk,bases,coverage.readBounds(),DeterministicHash.sha256(EvidenceCodec.coverage(coverage)));
    }
    public List<CellKey> cellsForChunk(ChunkKey chunk,PlanWindow plans) {
        if(plans.plans().isEmpty())return List.of();
        var geometries=plans.plans().stream().map(SegmentPlan::geometry).toList();
        var prefixes=plans.plans().stream().map(SegmentPlan::prefix).toList();
        // 投影窗口外的区块没有长城单元，OUT_OF_BOUNDS 按空集合处理。
        final ProjectionResult projection;
        try {
            projection = Projection.nearest(chunk.x()*16+8,chunk.z()*16+8,new GeometryWindow(geometries,prefixes));
        } catch (WallFailure outOfWindow) {
            if (outOfWindow.code() == FailureCode.OUT_OF_BOUNDS) return List.of();
            throw outOfWindow;
        }
        if(Math.abs(projection.lateralQ8())>196L*256)return List.of();
        long min=Math.max(0,projection.globalSQ8()-192L*256),max=projection.globalSQ8()+192L*256;
        // 终点之后仅保留一个单元的余量覆盖端帽，避免继续枚举整条原始路线。
        long terminalLimit = Long.MAX_VALUE;
        for (var limited : plans.plans()) {
            var terminal = limited.geometry().terminal();
            if (terminal.isEmpty()) continue;
            long global = limited.prefix().lengthBeforeQ8() + terminal.get().localSQ8() + 64L * 256;
            terminalLimit = Math.min(terminalLimit, global);
        }
        if (projection.globalSQ8() > terminalLimit) return List.of();
        if (max > terminalLimit) max = terminalLimit;
        String recipe=plans.plans().getFirst().geometry().key().recipeHash();
        var result=new ArrayList<CellKey>();
        var ownerLookup = prepareOwners(plans);
        for(long cell=Math.floorDiv(min,64L*256);cell<=Math.floorDiv(max,64L*256);cell++) {
            var candidate=new CellKey(recipe,chunk.dimension(),cell);
            if(ownerLookup.forCell(candidate).contains(chunk)) result.add(candidate);
        }
        return List.copyOf(result);
    }
    public List<ChunkKey> realizationOwners(CellKey cell,PlanWindow plans) {
        return prepareOwners(plans).forCell(cell);
    }

    /** 冻结窗口内共享站序与附件归属，读取余量和实际施工范围分别枚举。 */
    public OwnerLookup prepareOwners(PlanWindow plans) {
        var orderedStations = stations(plans);
        var footprints = new ArrayList<SiteFootprint>();
        if (!exact) for(var plan:plans.plans())for(var site:plan.sites()) {
            var template=templates.get(site.id().kind());
            if(template==null)throw new WallFailure(FailureCode.INVALID_RESOURCE,"unknown capture footprint: "+site.id());
            var provisional=new ComponentInput(site,List.of(),java.util.Map.of(),new DecaySample(DecayState.INTACT,0,20),
                    PaletteFamily.STONE,false,List.of(),List.of());
            var b=template instanceof ExactFootprintTemplate exact?exact.worldBounds(provisional)
                    :Rasterizer.worldBounds(site.frame(),template.localBounds(provisional));
            footprints.add(new SiteFootprint(site.globalSQ8(), footprintReach(site,b), b));
        }
        var attachments = new ArrayList<ImportedSamplingFootprint.Attachment>();
        if (exact) for (var plan : plans.plans()) {
            attachments.addAll(ImportedSamplingFootprint.attachments(plan, !WallRecipeRules.hasAuthoredAccess(version)));
            attachments.addAll(supplemental.getOrDefault(plan.geometry().key().index(), List.of()));
            if (!WallRecipeRules.hasLandmarks(version)) continue;
            // 终态定高可能撤掉整楼。两翼独占的区块也要收到修订计划，才能撤销旧到访区。
            // 只扩展发布归属，不为被撤楼址补采地形，失败重试仍能从已冻结的撤楼记录恢复。
            for (var site : plan.sites()) {
                if (site.state() != SiteState.SUPPRESSED || !site.id().kind().building()) continue;
                var reason = site.reason().orElse(null);
                if (reason == BreakReason.WORLD_LIMIT || reason == BreakReason.STRUCTURE_CONFLICT)
                    attachments.add(new ImportedSamplingFootprint.Attachment(site.globalSQ8(), site.globalSQ8(), site.bounds()));
            }
        }
        var ribbon = imported() && exact && orderedStations.size() >= 2
                ? new local.plaincraft.greatwall.component.ImportedRibbonFootprint(orderedStations,
                        plans.plans().stream().flatMap(plan -> plan.sites().stream()).toList()) : null;
        long activeEnd = plans.plans().stream().mapToLong(WallRecipeRules::activeEnd).max().orElse(0);
        String dimension = plans.plans().isEmpty() ? "" : plans.plans().getFirst().geometry().key().dimension();
        return new OwnerLookup(orderedStations, List.copyOf(footprints), attachments, ribbon, activeEnd, dimension);
    }

    private record SiteFootprint(long arc, long reach, Bounds bounds) { }

    public static final class OwnerLookup {
        private final List<Station> stations;
        private final List<SiteFootprint> footprints;

        private final java.util.NavigableMap<Long,List<ChunkKey>> attachmentOwners;
        private final local.plaincraft.greatwall.component.ImportedRibbonFootprint ribbon;
        private final long activeEnd;
        private final java.util.concurrent.atomic.AtomicBoolean largeCaptureReported = new java.util.concurrent.atomic.AtomicBoolean();

        private OwnerLookup(List<Station> stations, List<SiteFootprint> footprints,
                List<ImportedSamplingFootprint.Attachment> attachments,
                local.plaincraft.greatwall.component.ImportedRibbonFootprint ribbon, long activeEnd, String dimension) {
            var byArc = new TreeMap<Long,TreeSet<ChunkKey>>();
            // 同一断点的全部退让候选只展开一次；后续查询按弧长取区块并集。
            for (var attachment : attachments)
                addOwners(byArc.computeIfAbsent(attachment.arc(), ignored -> new TreeSet<>(OWNER_ORDER)),
                        dimension, attachment.bounds());
            var frozen = new TreeMap<Long,List<ChunkKey>>();
            byArc.forEach((arc, owners) -> frozen.put(arc, List.copyOf(owners)));
            attachmentOwners = java.util.Collections.unmodifiableNavigableMap(frozen);
            this.stations = stations;
            this.footprints = footprints;
            this.ribbon = ribbon;
            this.activeEnd = activeEnd;
        }

        /** 读取邻单元的地形不代表要在邻单元施工；楼体、收口及出口仍保留完整足迹。 */
        public List<ChunkKey> writeOwners(CellKey cell) {
            if (ribbon == null) return forCell(cell);
            long from = Math.max(stations.getFirst().globalSQ8(), cell.arcCell() * 64L * 256);
            long to = Math.min(activeEnd, (cell.arcCell() + 1) * 64L * 256);
            var owners = new TreeSet<ChunkKey>(OWNER_ORDER);
            if (from < to) addOwners(owners, cell.dimension(), ribbon.bounds(from, to));
            long edgeFrom = cell.arcCell() * 64L * 256;
            long edgeTo = (cell.arcCell() + 1) * 64L * 256;
            attachmentOwners.subMap(edgeFrom, true, edgeTo, edgeTo == activeEnd)
                    .values().forEach(owners::addAll);
            return List.copyOf(owners);
        }

        public List<ChunkKey> forCell(CellKey cell) {
            long from=Math.max(0,cell.arcCell()*64L*256-192L*256),to=(cell.arcCell()+1)*64L*256+192L*256;
            var owners=new TreeSet<ChunkKey>(OWNER_ORDER);
            // 从第一个达到下界的站开始，端点仍是闭区间，防止接缝恰好在边界时漏取证。
            int lo = 0, hi = stations.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (stations.get(mid).globalSQ8() < from) lo = mid + 1; else hi = mid;
            }
            for (int i = lo; i < stations.size(); i++) {
                var s = stations.get(i);
                if (s.globalSQ8() > to) break;
                int x=FixedMath.floorBlock(s.point().xQ8()),z=FixedMath.floorBlock(s.point().zQ8());
                for(int cx=Math.floorDiv(x-16,16);cx<=Math.floorDiv(x+16,16);cx++)
                    for(int cz=Math.floorDiv(z-16,16);cz<=Math.floorDiv(z+16,16);cz++)
                        owners.add(new ChunkKey(cell.dimension(),cx,cz));
            }
            // 读取范围由实际模板和弧长交集决定，不能按先后顺序挤掉后续模板证据。
            for (var footprint : footprints) {
                long arc = footprint.arc(), reach = footprint.reach();
                if(arc+reach<from-64L*256||arc-reach>to+64L*256)continue;
                var b = footprint.bounds();
                addOwners(owners,cell.dimension(),b);
            }
            int baseOwners = owners.size();
            // 收口按断点选候选，落点和读列可退到断点较远的区块。
            attachmentOwners.subMap(from, true, to, true).values().forEach(owners::addAll);
            if (owners.size() > 256) {
                // 实物足迹已按有限弧长和冻结附件界定；旧矩形数量不是内存或编码容量。
                // 保留完整证据，编译阶段仍按真实列、产物字节和窗口预算分批处理。
                if (largeCaptureReported.compareAndSet(false, true))
                    local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                            "[GreatWall:取证] WALL_CAPTURE_EXTENDED cell={} arcFromQ8={} arcToQ8={} baseOwners={} attachmentAdded={} captureOwners={} writeOwners={}",
                            cell.arcCell(), from, to, baseOwners, owners.size() - baseOwners, owners.size(),
                            ribbon == null ? owners.size() : writeOwners(cell).size());
            }
            return List.copyOf(owners);
        }
    }
    private static void addOwners(TreeSet<ChunkKey> owners,String dimension,Bounds b){
        for(int cx=Math.floorDiv(b.minX()-1,16);cx<=Math.floorDiv(b.maxXExclusive(),16);cx++)
            for(int cz=Math.floorDiv(b.minZ()-1,16);cz<=Math.floorDiv(b.maxZExclusive(),16);cz++)
                owners.add(new ChunkKey(dimension,cx,cz));
    }

    /** 按站点中心至包围盒各边的最大轴向偏移，估算 Q8 弧长扩展量。 */
    private static long footprintReach(SiteRecord site,Bounds b){
        long cx=FixedMath.floorBlock(site.frame().center().xQ8()),cz=FixedMath.floorBlock(site.frame().center().zQ8());
        long dx=Math.max(Math.abs(b.minX()-cx),Math.abs((long)b.maxXExclusive()-cx));
        long dz=Math.max(Math.abs(b.minZ()-cz),Math.abs((long)b.maxZExclusive()-cz));
        return Math.max(dx,dz)*256L;
    }
    private static List<Station> stations(PlanWindow plans) {
        // 单段站表已校验弧长严格递增，归属查询和逐块覆盖哈希都可直接复用。
        if (plans.plans().size() == 1) return plans.plans().getFirst().stations().stations();
        var result=new TreeMap<Long,Station>();
        for(var plan:plans.plans())for(var station:plan.stations().stations()) {
            var previous=result.putIfAbsent(station.globalSQ8(),station);
            if(previous!=null&&(previous.walkY()!=station.walkY()||!previous.point().equals(station.point())))
                throw new WallFailure(FailureCode.RECIPE_MISMATCH,"inconsistent seam station");
        }
        return List.copyOf(result.values());
    }
}
