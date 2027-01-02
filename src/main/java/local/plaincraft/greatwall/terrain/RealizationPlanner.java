package local.plaincraft.greatwall.terrain;

import java.nio.charset.StandardCharsets;
import java.util.*;
import local.plaincraft.greatwall.component.*;
import local.plaincraft.greatwall.decay.DecayField;
import local.plaincraft.greatwall.generation.SurfaceProbe;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.geometry.Rasterizer;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;

/** 根据冻结计划、地形证据和构件契约裁决整个单元，供各归属区块共用。 */
public final class RealizationPlanner {
    /** 无可用收口候选的端点数，此时保留平直墙端。 */
    private long capsDegraded;
    /** 预留范围相交而同时撤销的收口对数，见 {@link #addCap}。 */
    private long capsMutual;
    /** 已接受收口的预留范围、实际端点和体素构件。 */
    private record CapPlacement(long fromQ8,long toQ8,long edgeQ8,ComponentVoxels voxels){}
    public record Input(CellKey key,PlanWindow plans,Map<TerrainTile.Key,TerrainTile> tiles,
            Map<Point3i,SurfaceProbe.ColumnView> columns,List<Bounds> protectedBounds,Map<GateId,Integer> frozenGateY,
            long gateRevision,String protectionHash,Map<Long,Integer> foundationFloor,
            List<local.plaincraft.greatwall.planning.WallFoundationPlanner.ColumnFoundation> foundations) {
        /** 供尚无地基裁决的解析夹具和测试使用。 */
        public Input(CellKey key,PlanWindow plans,Map<TerrainTile.Key,TerrainTile> tiles,
                Map<Point3i,SurfaceProbe.ColumnView> columns,List<Bounds> protectedBounds,Map<GateId,Integer> frozenGateY,
                long gateRevision,String protectionHash) {
            this(key,plans,tiles,columns,protectedBounds,frozenGateY,gateRevision,protectionHash,Map.of(),List.of());
        }
        public Input {
            Objects.requireNonNull(key);Objects.requireNonNull(plans);
            tiles=Map.copyOf(tiles);protectedBounds=List.copyOf(protectedBounds);frozenGateY=Map.copyOf(frozenGateY);
            // 只复用拥有独立存储的地基快照，其他调用者仍进行防御性复制。
            foundationFloor=FoundationFloorSnapshot.copyOf(foundationFloor);
            foundations=List.copyOf(foundations);
            // 已冻结的逐列证据供构件重试共享；外部可变表仍建立独立快照。
            columns=EntranceColumns.copyOf(columns);
            if(gateRevision<0)throw new IllegalArgumentException("negative revision");
            local.plaincraft.greatwall.model.WallTypes.requireHash(protectionHash);
        }
    }
    private final SurfaceProbe probe;
    private final Map<SiteKind,ComponentTemplate> templates;
    private final WorldRecipe recipe;
    private final local.plaincraft.greatwall.decay.BiomePaletteIndex biomeIndex;

    /** 根堡垒实现失败时置位的共享诊断标记，由 {@link #resetRootDegraded} 显式清除。 */
    private static final java.util.concurrent.atomic.AtomicBoolean ROOT_DEGRADED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 返回根堡垒退化诊断标记。 */
    public static boolean rootDegraded() { return ROOT_DEGRADED.get(); }

    /** 清除退化标记，重置时机由调用方决定。 */
    public static void resetRootDegraded() { ROOT_DEGRADED.set(false); }

    public RealizationPlanner(SurfaceProbe probe,Map<SiteKind,ComponentTemplate> templates){this(null,probe,templates);}
    public RealizationPlanner(WorldRecipe recipe,SurfaceProbe probe,Map<SiteKind,ComponentTemplate> templates){
        this(recipe,probe,null,templates);
    }
    public RealizationPlanner(WorldRecipe recipe,SurfaceProbe probe,
            local.plaincraft.greatwall.decay.BiomePaletteIndex biomeIndex,Map<SiteKind,ComponentTemplate> templates){
        this(recipe,probe,biomeIndex,templates,null);
    }
    private RealizationPlanner(WorldRecipe recipe,SurfaceProbe probe,
            local.plaincraft.greatwall.decay.BiomePaletteIndex biomeIndex,Map<SiteKind,ComponentTemplate> templates,
            RealizationWindow memos){
        this.recipe=recipe;this.probe=Objects.requireNonNull(probe);this.biomeIndex=biomeIndex;
        this.templates=Map.copyOf(templates);this.memos=memos;
    }
    /** 共享不可变配方/模板，窗口独占缓存以及实现期可变计数，不修改源实现器。 */
    public RealizationWindow openWindow(){return new RealizationWindow(this);}
    RealizationPlanner forkForWindow(RealizationWindow window){
        return new RealizationPlanner(recipe,probe,biomeIndex,templates,window);
    }

    private final RealizationWindow memos;

    /** 独占窗口负责所有缓存清理；独立实现器不保留派生缓存。 */
    public void clearCompiledBuildings(){if(memos!=null)memos.close();}
    public ImportedBuildingMemo.Stats buildingMemoStats(){
        return memos==null?new ImportedBuildingMemo.Stats(0,0,0,0,0):memos.buildingMemoStats();
    }
    public ImportedProjectionMemo.Stats projectionMemoStats(){
        return memos==null?new ImportedProjectionMemo.Stats(0,0,0,0):memos.projectionMemoStats();
    }
    public local.plaincraft.greatwall.diagnostics.CompileWindowMemory.Retained windowMemoStats(){
        return memos==null?new local.plaincraft.greatwall.diagnostics.CompileWindowMemory.Retained(0,0,0):memos.windowMemoStats();
    }
    public int templateVersion() { return recipe == null ? 1 : recipe.config().templateVersion(); }

    private List<Station> stationList(PlanWindow plans) {
        if (memos == null || plans.plans().size() != 1) return stations(plans);
        var plan = plans.plans().getFirst();
        return memos.stations(plan,()->stations(plans));
    }

    private List<SiteRecord> siteList(PlanWindow plans) {
        if (memos == null || plans.plans().size() != 1) return sites(plans);
        var plan = plans.plans().getFirst();
        return memos.sites(plan,()->sites(plans));
    }

    private List<WaterEvidence> waterList(PlanWindow plans) {
        if (memos == null || plans.plans().size() != 1) return waters(plans);
        var plan = plans.plans().getFirst();
        return memos.waters(plan,()->waters(plans));
    }

    /** 单计划窗口按计划实例和 XZ 列缓存 {@link WallSection#contract}，供各归属区块复用。 */
    private WallSection.ColumnContract contractFor(Input input, List<Station> stations, int x, int z) {
        if (memos == null || input.plans().plans().size() != 1) return WallSection.contract(stations, x, z);
        var plan = input.plans().plans().getFirst();
        long key = ((long) x << 32) ^ (z & 0xffffffffL);
        return memos.contract(plan,key,()->WallSection.contract(stations,x,z));
    }

    /** 单计划窗口按计划实例和单元键缓存取证摘要，避免各归属区块重复排序与哈希同一份列证据。 */
    private String evidenceHashFor(Input input) {        if (memos == null || input.plans().plans().size() != 1) return evidenceHash(input);
        var plan = input.plans().plans().getFirst();
        return memos.evidence(plan,input.key(),()->evidenceHash(input));
    }
    public RealizationCell resolve(Input input) {
        return resolve(input,null,null,null);
    }
    /** 接收锁外解析器预先签发的地面出口证明。 */
    public RealizationCell resolve(Input input,List<GroundExitDecision> decisions) {
        Objects.requireNonNull(decisions);
        return resolve(input,List.copyOf(decisions),null,null);
    }
    public GroundExitDecision.Slice inspect(Input input) {
        GroundExitDecision.Slice[] result={null};
        resolve(input,null,s->result[0]=s,null);
        return Objects.requireNonNull(result[0],"missing exit slice");
    }

    /** 补采只需要真实断点；复用同一判定链，但不编普通墙、不认证自然出口或缓存旧列摘要。 */
    public List<BreakInterval> inspectBreaks(Input input) {
        return inspectBreaks(input,null);
    }
    /** 整段共享同一套判据；启动补采不必为每个64格单元反复扫描重叠的160格邻域。 */
    public List<BreakInterval> inspectPlanBreaks(Input input,ArcInterval range) {
        return inspectBreaks(input,Objects.requireNonNull(range));
    }
    private List<BreakInterval> inspectBreaks(Input input,ArcInterval range) {
        var result=new java.util.concurrent.atomic.AtomicReference<List<BreakInterval>>();
        resolve(input,null,null,result::set,range);
        return Objects.requireNonNull(result.get(),"missing break inspection");
    }
    public static long inspectionBytes(GroundExitDecision.Slice value){
        return inspectionBytes(value.cell(),value.exits(),value.breaks());
    }
    private static long inspectionBytes(CellKey cell,List<GroundExitDecision.Exit> exits,List<BreakInterval> breaks){
        long bytes=2048L+1024L*exits.size()+256L*(breaks.size()+1L)+16L*cell.dimension().length();
        for(var exit:exits)bytes=Math.addExact(bytes,16L*exit.site().wallId().length());
        return bytes;
    }
    public static long capVoteBytes(GroundExitDecision.CapVote value){
        return 2048L+value.cap().map(c->16L*c.site().wallId().length()).orElse(0L);
    }
    private static GroundExitDecision.Slice inspection(CellKey cell,List<GroundExitDecision.Exit> exits,
            List<BreakInterval> breaks,Optional<BreakInterval> terminal,String t0){
        CompiledAllocation.charge(inspectionBytes(cell,exits,breaks));
        return new GroundExitDecision.Slice(cell,exits,breaks,terminal,t0);
    }
    private static GroundExitDecision.CapVote capVote(Optional<GroundExitDecision.Cap> cap,String t0){
        CompiledAllocation.charge(2048L+cap.map(c->16L*c.site().wallId().length()).orElse(0L));
        return new GroundExitDecision.CapVote(cap,t0);
    }
    private RealizationCell resolve(Input input,List<GroundExitDecision> decisions,
            java.util.function.Consumer<GroundExitDecision.Slice> inspection,
            java.util.function.Consumer<List<BreakInterval>> breakInspection) {
        return resolve(input,decisions,inspection,breakInspection,null);
    }
    private RealizationCell resolve(Input input,List<GroundExitDecision> decisions,
            java.util.function.Consumer<GroundExitDecision.Slice> inspection,
            java.util.function.Consumer<List<BreakInterval>> breakInspection,ArcInterval range) {
        long temporary=workingBytes(input);
        CompiledAllocation.charge(temporary);
        try { return ProtectedColumnView.indexed(input.protectedBounds(),input.columns().keySet(),
                ()->resolveAccounted(input,decisions,inspection,breakInspection,range)); }
        finally { CompiledAllocation.discard(temporary); }
    }
    private RealizationCell resolveAccounted(Input input,List<GroundExitDecision> decisions,
            java.util.function.Consumer<GroundExitDecision.Slice> inspection,
            java.util.function.Consumer<List<BreakInterval>> breakInspection,ArcInterval range) {
        if(input.key().arcCell()<0)throw new IllegalArgumentException("negative arc cell");
        if(recipe!=null&&(!recipe.recipeHash().equals(input.key().recipeHash())||!recipe.dimension().equals(input.key().dimension())))
            throw new WallFailure(FailureCode.RECIPE_MISMATCH,"foreign realization request");
        var stations=stationList(input.plans());var accepted=new ArrayList<ComponentVoxels>();var breaks=new ArrayList<BreakInterval>();
        long from=Math.multiplyExact(input.key().arcCell(),64L*256),to=Math.addExact(from,64L*256);
        if(range!=null&&!stations.isEmpty()){from=Math.max(range.fromQ8(),stations.getFirst().globalSQ8());to=Math.min(range.toQ8(),stations.getLast().globalSQ8());}
        String t0=hash(input.tiles().values().stream().map(t->t.key().identity()+":"+t.hash()).sorted().toList().toString());
        if(stations.size()<2||from>=stations.getLast().globalSQ8()) {
            if(breakInspection!=null){breakInspection.accept(List.of());return null;}
            if(inspection!=null)inspection.accept(inspection(input.key(),List.of(),List.of(),terminal(input.plans()),evidenceHashFor(input)));
            return result(input,breaks,accepted,t0);
        }
        // 单元起点早于首站时，实物墙保留与路线相交的部分，其余情况返回空单元。
        if(from<stations.getFirst().globalSQ8()) {
            if(ImportedSiteGeometry.enabled(recipe)&&to>stations.getFirst().globalSQ8())from=stations.getFirst().globalSQ8();
            else {
                if(breakInspection!=null){breakInspection.accept(List.of());return null;}
                if(inspection!=null)inspection.accept(inspection(input.key(),List.of(),List.of(),terminal(input.plans()),evidenceHashFor(input)));
                return result(input,breaks,accepted,t0);
            }
        }
        to=Math.min(to,stations.getLast().globalSQ8());
        // 段内终点后的站仅供端帽插值。要求它们的整幅墙带会把废弃路线重新补采并拒绝整窗。
        long evidenceEnd=Math.min(to,terminal(input.plans()).map(end->end.range().fromQ8()).orElse(Long.MAX_VALUE));
        var bounds=recipe!=null?recipe.bounds():new DimensionBounds(
                input.tiles().keySet().stream().mapToInt(TerrainTile.Key::minY).min().orElseThrow(),
                input.tiles().keySet().stream().mapToInt(k->k.maxY()+1).max().orElseThrow(),29_999_000);
        String wall=recipe!=null?recipe.wallId():input.plans().plans().stream().flatMap(p->p.sites().stream()).findFirst()
                .map(s->s.id().wallId()).orElse(input.key().recipeHash());
        var field=new DecayField(recipe==null?0:recipe.seed(),templateVersion());
        var sites=siteList(input.plans());var maintained=new ArrayList<Long>();var exits=new ArrayList<GroundExitDecision.Exit>();
        var waters=waterList(input.plans());long terminal=Long.MAX_VALUE;BreakReason terminalReason=BreakReason.RIVER_WIDE;
        for(var p:input.plans().plans()){
            breaks.addAll(p.stations().breaks());
            if(p.geometry().terminal().isPresent()) {
                var end=p.geometry().terminal().get();
                long s=p.prefix().lengthBeforeQ8()+end.localSQ8();
                if(s<terminal){terminal=s;terminalReason=end.kind()==TerminalKind.WORLD_LIMIT?BreakReason.WORLD_LIMIT:BreakReason.RIVER_WIDE;}
            }
        }
        if(terminal!=Long.MAX_VALUE)breaks.add(new BreakInterval(new ArcInterval(terminal,Long.MAX_VALUE),terminalReason,BreakScope.PLANNED));
        if(!field.weathers()) {
            // 宽水只收口这一段；两岸陆地都留给原施工链，不得沿段号把对岸整段作废。
            for(var w:waters) {
                if(w.classification()==WaterClass.WIDE) {
                    var gap = grounded() ? SeaShore.gap(w, waters) : w.crossing();
                    breaks.add(new BreakInterval(gap,BreakReason.RIVER_WIDE,BreakScope.PLANNED));
                }
                else if(w.classification()==WaterClass.SUPPORT_GAP)
                    breaks.add(new BreakInterval(w.crossing(),BreakReason.NO_SUPPORT,BreakScope.PLANNED));
            }
        }
        var supported=new HashMap<Point3i,ProbeResult>();
        var importedProjection=ImportedSiteGeometry.enabled(recipe)
                ?memos==null?new ImportedRibbonProjection(stations,sites):memos.projections.get(input.plans(),stations,sites):null;
        var ribbon = importedProjection == null ? null : new ImportedRibbonFootprint(stations, sites, importedProjection);
        boolean deepFoundation = ribbon != null && WallRecipeRules.shoreRouting(recipe.config());
        var weakBeds = new LinkedHashMap<Point3i, Long>();
        if(from<evidenceEnd && (inspection!=null || decisions!=null || breakInspection!=null)) {
            if(importedProjection==null) requireRibbonColumns(input,stations,from,evidenceEnd);
            else requireWallFootprint(input,ribbon,from,evidenceEnd);
        }
        var importedBoxes=ImportedSiteGeometry.enabled(recipe)?sites.stream().filter(s->s.state()==SiteState.PLANNED)
                .map(ImportedSiteGeometry::bounds).toList():List.<Bounds>of();
        // 调坡可能多占一格净空。存在外部保护盒时，给调坡器复用预检过的墙列视图。
        var protectedWall = importedProjection != null && !input.protectedBounds().isEmpty()
                && inspection == null && breakInspection == null ? new HashMap<Point3i,SurfaceProbe.ColumnView>() : null;
        long wallStart = from, wallEnd = to;
        var columnPositions=input.columns().keySet().stream().sorted(
                Comparator.comparingInt(Point3i::z).thenComparingInt(Point3i::x).thenComparingInt(Point3i::y)).toList();
        for(var position:columnPositions) {
            if(position.y()!=0)throw new IllegalArgumentException("column keys use y=0, independent of contract W");
            int x=position.x(),z=position.z();
            // 大楼背后低地不属于接引墙，不可夹到端面并制造一段假的无支撑缺口。
            if(importedProjection!=null&&importedBoxes.stream().anyMatch(b->x>=b.minX()&&x<b.maxXExclusive()&&z>=b.minZ()&&z<b.maxZExclusive()))continue;
            var contract=importedProjection==null?contractFor(input,stations,x,z):importedProjection.contract(x,z);
            if(contract==null||importedProjection!=null&&(contract.globalSQ8()<stations.getFirst().globalSQ8()
                    ||contract.globalSQ8()>=stations.getLast().globalSQ8()))continue;
            if(contract.globalSQ8()<Math.max(0,from-160L*256)||contract.globalSQ8()>=to+160L*256)continue;
            var gap=ProtectedColumnView.use(input.columns().get(position),position,input.protectedBounds(),column->{
                var value=probe.probe(column,contract.walkY(),bounds);
                supported.put(new Point3i(x,contract.walkY(),z),value);
                int lateral=contract.lateralCell();
                if(importedProjection!=null && Math.abs(lateral)<=5) {
                    // 预检按实际净空及深地基验收；有冲突交给收口流程，保留单元中其余区块。
                    if (protectedWall != null && contract.globalSQ8() >= wallStart && contract.globalSQ8() < wallEnd)
                        protectedWall.put(position, column);
                    return ImportedConstructionGuard.wallBreak(column,contract,bounds,stations,sites);
                }
                if(importedProjection==null && lateral>=-5 && lateral<5
                        && value.kind()!=ProbeKind.SUPPORTED && value.kind()!=ProbeKind.WATER) return reason(value.kind());
                return null;
            });
            if(gap!=null) {
                long bin=Math.floorDiv(contract.globalSQ8(),256)*256;
                var raw = input.columns().get(position);
                if (deepFoundation && gap == BreakReason.NO_SUPPORT && raw.water(raw.highestNonPlantFeet())) {
                    weakBeds.put(position, bin);
                } else {
                    breaks.add(new BreakInterval(new ArcInterval(Math.max(0,bin-8L*256),bin+9L*256),gap,BreakScope.REALIZED));
                }
            }
        }
        var occupied=new ArrayList<ArcInterval>();
        var gateWalkIntervals=new ArrayList<ArcInterval>();
        var gateEndPlanes=new ArrayList<Frame>();
        String evidence=null;
        for(var site:sites) {
            if(site.state()==SiteState.SUPPRESSED||site.state()==SiteState.ABSORBED)continue;
            long extent=siteExtent(site);
            // 关城半长 58 格，冲突区还要外扩 8 格。按真实范围选择相邻单元，防止边缘两列漏检。
            long reach = Math.max(64L * 256, extent + 8L * 256);
            if (site.globalSQ8() < from - reach || site.globalSQ8() >= to + reach) continue;
            if(extent==0&&!ImportedSiteGeometry.enabled(recipe))continue;
            if(site.globalSQ8()>=terminal)continue;
            // 非干地跨越段交给水文构件处理，跳过的楼体仍保留原站点编号。
            long siteFrom=Math.max(0,site.globalSQ8()-extent),siteTo=site.globalSQ8()+Math.max(256,extent);
            if(site.id().kind()!=SiteKind.SLUICE && site.id().kind()!=SiteKind.COAST
                    && waters.stream().anyMatch(w->w.classification()!=WaterClass.DRY&&w.crossing().fromQ8()-8L*256<siteTo
                    &&w.crossing().toQ8()+8L*256>siteFrom))continue;
            // 敌楼实际占地为 [-5,6)，替换墙体时保留接缝列，水文和出口仍使用原规划保护宽度。
            long replacementFrom=!ImportedSiteGeometry.enabled(recipe)&&site.id().kind()==SiteKind.ENEMY_TOWER
                    ?site.globalSQ8()-5L*256:site.globalSQ8()-extent;
            var replacement=new ArcInterval(Math.max(0,replacementFrom),
                    site.globalSQ8()+extent+(ImportedSiteGeometry.enabled(recipe)?256:0));
            // 各相关单元核对楼体完整占地，只有包含中心站的单元发布该构件。
            ComponentVoxels component=compile(site.id().kind(),()->componentInput(input,site,stations,
                    field.sample(site.globalSQ8(),PaletteFamily.STONE,List.of(site.globalSQ8())),List.of(),bounds,supported),input);
            if(component==null||component.voxels().isEmpty()){
                occupied.add(replacement);
                // 根堡垒失败只记录自身缺口和退化诊断，其他站点继续按各自的轴线与高程实现。
                if(site.id().kind()==SiteKind.FORT&&site.id().ordinal()==0){
                    breaks.add(new BreakInterval(new ArcInterval(Math.max(0,site.globalSQ8()-extent-8L*256),
                            site.globalSQ8()+extent+8L*256),BreakReason.CONFLICT,BreakScope.REALIZED));
                    ROOT_DEGRADED.set(true);                    local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                            "[GreatWall:S1C] FORT0_DEGRADED site={} s={} reason=realization-failed; "
                                    + "the wall continues without its root fort",site.id(),site.globalSQ8());
                } else {
                    breaks.add(new BreakInterval(new ArcInterval(Math.max(0,site.globalSQ8()-extent-8L*256),site.globalSQ8()+extent+8L*256),BreakReason.CONFLICT,BreakScope.REALIZED));
                }
            }else {
                if(site.id().kind()==SiteKind.GATE&&!ImportedSiteGeometry.enabled(recipe)) {
                    gateEndPlanes.add(site.frame());gateWalkIntervals.add(replacement);
                }else occupied.add(replacement);
                maintained.add(site.globalSQ8());
                if(site.globalSQ8()>=from&&site.globalSQ8()<to&&site.globalSQ8()<terminal) {
                    // 断点预检不发布楼体，不能把整段成功建筑额外强留到预检结束。
                    if(breakInspection==null)accepted.add(component);
                    // 只有出口预检消费凭证。施工和断点补采无需再遍历楼梯及全窗证据。
                    if(inspection!=null&&naturalExit(input,site,component)) {
                        if(evidence==null)evidence=evidenceHashFor(input);
                        exits.add(new GroundExitDecision.Exit(site.id(),site.globalSQ8(),
                                new ArcInterval(siteFrom,siteTo),component.hash(),evidence));
                    }
                }
            }
        }
        for(var water:waters) {
            if(water.classification()!=WaterClass.NARROW)continue;
            // 新普通世界的跨水段使用连续实物墙并下填，不能再交给50格水门产生空占位。
            if(water.banks().isEmpty()&&recipe!=null
                    &&local.plaincraft.greatwall.model.WallRecipeRules.landFirst(recipe.config()))continue;
            long center=(water.crossing().fromQ8()+water.crossing().toQ8())/2;
            if(ImportedSiteGeometry.enabled(recipe)&&center>=terminal)continue;
            if(!field.weathers()&&water.crossing().toQ8()+8L*256>terminal) {
                breaks.add(new BreakInterval(water.crossing(),BreakReason.RIVER_WIDE,BreakScope.PLANNED));
                continue;
            }
            if(center<Math.max(0,from-128L*256)||center>=to+128L*256)continue;
            occupied.add(new ArcInterval(Math.max(0,water.crossing().fromQ8()-8L*256),water.crossing().toQ8()+8L*256));
            var site=site(wall,SiteKind.WATER_GATE,water.crossing().fromQ8(),center,stations);
            var component=compile(SiteKind.WATER_GATE,()->componentInput(input,site,stations,
                    field.sample(center,PaletteFamily.STONE,maintained),List.of(water),bounds,supported),input);
            if(component==null||component.voxels().isEmpty())breaks.add(new BreakInterval(water.crossing(),BreakReason.NO_SUPPORT,BreakScope.REALIZED));
            else if(breakInspection==null&&center>=from&&center<to&&center<terminal)accepted.add(component);
        }
        // 先排除宽海和保护冲突，再核对两端实墩。无法短跨时只避开失效站。
        for (var entry : weakBeds.entrySet()) {
            if (!ImportedConstructionGuard.canBridge(entry.getKey(), input, ribbon, bounds, stations, sites, breaks)) {
                long bin = entry.getValue();
                breaks.add(new BreakInterval(new ArcInterval(bin, bin + 256), BreakReason.NO_SUPPORT, BreakScope.REALIZED));
            }
        }
        var merged=merge(breaks);var excluded=new ArrayList<>(occupied);merged.forEach(b->excluded.add(b.range()));
        var walkBreaks=new ArrayList<>(merged);
        long decayFrom=Math.max(stations.getFirst().globalSQ8(),Math.max(0,from-160L*256));
        long decayTo=Math.min(stations.getLast().globalSQ8(),Math.min(terminal,to+160L*256));
        // 从源头跳过废墟断点，通行证明与实际落下的马道必须一致。
        if(field.weathers())for(long s=Math.floorDiv(decayFrom,256)*256;s<decayTo;s+=256){
            var d=field.sample(s,PaletteFamily.STONE,maintained);
            boolean seam=nearImportedSeam(s,sites);
            if(!seam&&(d.state()==DecayState.RUIN||d.state()==DecayState.BURIED))
                walkBreaks.add(new BreakInterval(new ArcInterval(s,Math.min(s+256,decayTo)),BreakReason.BURIED,BreakScope.REALIZED));
        }
        var walkMerged=merge(walkBreaks);
        if(breakInspection!=null) {
            breakInspection.accept(coreBreaks(walkMerged,from,to));
            return null;
        }
        if(inspection!=null) {
            var core=coreBreaks(walkMerged,from,to);
            inspection.accept(inspection(input.key(),exits,core,terminal(input.plans()),evidence==null?evidenceHashFor(input):evidence));
            return result(input,walkMerged,accepted,t0);
        }
        var capExclusions=new ArrayList<ArcInterval>();
        // 记录已接受收口的预留范围，供后续候选检查重叠。
        var capPlacements=new ArrayList<CapPlacement>();
        if(decisions==null)for(var gap:walkMerged){
            addCap(input,wall,gap.range().fromQ8(),false,from,to,terminal,stations,field,maintained,bounds,supported,accepted,capExclusions,capPlacements);
            if(gap.range().toQ8()!=Long.MAX_VALUE&&gap.range().toQ8()<terminal&&gap.range().toQ8()<decayTo)
                addCap(input,wall,gap.range().toQ8(),true,from,to,terminal,stations,field,maintained,bounds,supported,accepted,capExclusions,capPlacements);
        }
        else {
            validateDecisions(input,decisions,from,to);
            var certifiedBreaks=new ArrayList<BreakInterval>();
            for(var decision:decisions) {
                certifiedBreaks.addAll(decision.breaks());capExclusions.addAll(decision.exclusions());
                for(var cap:decision.caps()) {
                    long s=cap.edge().sQ8();
                    if(s<from||s>=to&&!(s==to&&s==stations.getLast().globalSQ8()))continue;
                    var original=capSite(wall,s,cap.edge().reverse(),stations);
                    var attempt=EndCap.candidates(original,stations).stream().filter(a->a.globalSQ8()==cap.actualSQ8()).findFirst()
                            .orElseThrow(()->new WallFailure(FailureCode.T0_CORRUPT,"certified cap left station ribbon"));
                    var compiled=CompiledAllocation.component(()->((EndCap)templates.get(SiteKind.END_CAP)).compileAt(componentInput(input,attempt,stations,
                            new DecaySample(DecayState.INTACT,0,20),List.of(),bounds,supported),c->c.hash().equals(cap.componentHash())));
                    if(!compiled.id().equals(cap.site())||!compiled.hash().equals(cap.componentHash()))
                        throw new WallFailure(FailureCode.T0_CORRUPT,"certified cap changed before APPLY");
                    accepted.add(compiled);
                }
            }
            // 各单元共用最终裁切范围，范围内已接受的楼体也一并撤回。
            accepted.removeIf(c->{
                if(c.id().kind()==SiteKind.END_CAP)return false;
                long center=c.id().kind()==SiteKind.WATER_GATE?waters.stream().filter(w->w.crossing().fromQ8()==c.id().ordinal())
                        .mapToLong(w->w.crossing().fromQ8()+(w.crossing().toQ8()-w.crossing().fromQ8())/2).findFirst().orElseThrow():
                        sites.stream().filter(s->s.id().equals(c.id())).mapToLong(SiteRecord::globalSQ8).findFirst().orElseThrow();
                return capExclusions.stream().anyMatch(r->center>=r.fromQ8()&&center<r.toQ8());
            });
            walkMerged=merge(certifiedBreaks);
        }
        excluded.addAll(capExclusions);
        var buildable=subtract(new ArcInterval(from,to),excluded);
        if(!buildable.isEmpty()){
            // 段缝可以穿过 64 格单元，两份半墙用不同身份提交，不能互相去重或报哈希冲突。
            long segment=input.plans().plans().getFirst().geometry().key().index();
            if(ImportedSiteGeometry.enabled(recipe)&&(segment<0||segment>Integer.MAX_VALUE||input.key().arcCell()>0xffffffffL))
                throw new WallFailure(FailureCode.OUT_OF_BOUNDS,"实物墙构件身份超出范围");
            long ordinal=ImportedSiteGeometry.enabled(recipe)?(segment<<32)|input.key().arcCell():input.key().arcCell();
            var site=site(wall,SiteKind.WALL,ordinal,input.key().arcCell()*64L*256+32L*256,stations);
            // 墙体复用当前计划的统一材料带，与楼体使用相同的材料解析入口。
            var candidate=new ComponentInput(site,stations,supported,field.sample(site.globalSQ8(),PaletteFamily.STONE,maintained),
                    PaletteFamily.STONE,false,List.of(),wallMaterials(input,stations),
                    ImportedSiteGeometry.enabled(recipe)?new GroundEntranceContract.Evidence(
                            GroundEntranceContract.Source.DURABLE_T0,bounds,protectedWall == null ? input.columns() : protectedWall)
                            :GroundEntranceContract.Evidence.analytic(supported),
                    input.foundationFloor(),input.foundations());
            var template=templates.get(SiteKind.WALL);
            if(!(template instanceof IntervalWallTemplate section))throw new IllegalArgumentException("WALL template must support build intervals");
            var walkExcluded=new ArrayList<>(excluded);walkMerged.forEach(b->walkExcluded.add(b.range()));
            walkExcluded.addAll(gateWalkIntervals);
            ComponentVoxels component;
            try {
                component=section instanceof ImportedRibbonSection imported
                        ? imported.compileIntervals(candidate,buildable,subtract(new ArcInterval(from,to),walkExcluded),
                                s->field.sample(s,PaletteFamily.STONE,maintained),gateEndPlanes,sites,importedProjection,weakBeds.keySet())
                        : section.compileIntervals(candidate,buildable,subtract(new ArcInterval(from,to),walkExcluded),
                                s->field.sample(s,PaletteFamily.STONE,maintained),gateEndPlanes,sites);
                if(ImportedSiteGeometry.enabled(recipe))component=ImportedConstructionGuard.validate(component,input,bounds);
            } catch (IllegalArgumentException outsideCell) {
                // 记录区间或高程契约拒绝的原因并跳过本段墙体，已接受的其他构件继续保留。
                local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                        "[GreatWall:corridor] WALL_SECTION_INTERVAL_REJECTED arc=[{},{}] reason={}",
                        from, to, outsideCell.getMessage());
                var rejected=new ArrayList<>(walkMerged);
                rejected.add(new BreakInterval(new ArcInterval(from,to),BreakReason.STRUCTURE_CONFLICT,BreakScope.REALIZED));
                walkMerged=merge(rejected);
                component=null;
            }
            if(component!=null&&!component.voxels().isEmpty())accepted.add(component);
        }
        var resolved=result(input,walkMerged,accepted,t0);
        if(decisions==null)return resolved;
        return new RealizationCell(resolved.key(),resolved.breaks(),resolved.components(),resolved.t0Hash(),resolved.gateRevision(),
                resolved.protectionHash(),hash(resolved.hash()+"\n"+decisions.stream().map(GroundExitDecision::hash).sorted().toList()));
    }

    private static List<BreakInterval> coreBreaks(List<BreakInterval> gaps,long from,long to) {
        var result=new ArrayList<BreakInterval>();
        for(var gap:gaps) {
            long a=Math.max(from,gap.range().fromQ8()),b=Math.min(to,gap.range().toQ8());
            if(a<b)result.add(new BreakInterval(new ArcInterval(a,b),gap.reason(),gap.scope()));
        }
        return List.copyOf(result);
    }
    public GroundExitDecision.CapVote probeCap(Input input,GroundExitDecision.Edge edge) {
        if (WallRecipeRules.hasAuthoredAccess(templateVersion()))
            return capVote(Optional.empty(), evidenceHashFor(input));
        long temporary=workingBytes(input);
        CompiledAllocation.charge(temporary);
        try { return ProtectedColumnView.indexed(input.protectedBounds(),input.columns().keySet(),
                ()->probeCapAccounted(input,edge)); }
        finally { CompiledAllocation.discard(temporary); }
    }
    private GroundExitDecision.CapVote probeCapAccounted(Input input,GroundExitDecision.Edge edge) {
        var ribbon=stationList(input.plans());
        String wall=recipe==null?siteList(input.plans()).getFirst().id().wallId():recipe.wallId();
        var limits=recipe==null?new DimensionBounds(input.tiles().keySet().stream().mapToInt(TerrainTile.Key::minY).min().orElseThrow(),
                input.tiles().keySet().stream().mapToInt(k->k.maxY()+1).max().orElseThrow(),29_999_000):recipe.bounds();
        var original=capSite(wall,edge.sQ8(),edge.reverse(),ribbon);
        var occupied=capObstacles(input,ribbon,limits,edge.sQ8());
        var capSupports = memos == null ? new CapSupportMemo() : memos.capSupports;
        for(var attempt:EndCap.candidates(original,ribbon)) {
            long a=edge.reverse()?attempt.globalSQ8():attempt.globalSQ8()-30L*256;
            long b=edge.reverse()?attempt.globalSQ8()+30L*256:attempt.globalSQ8();
            if(a<edge.allowed().fromQ8()||b>edge.allowed().toQ8())continue;
            if (capSupports.unsupported(attempt.frame(), p -> capSupport(input, p, limits, Map.of())) != null) continue;
            try {
                var c=CompiledAllocation.component(()->((EndCap)templates.get(SiteKind.END_CAP)).compileAt(componentInput(input,attempt,ribbon,
                        new DecaySample(DecayState.INTACT,0,20),List.of(),limits,Map.of()),candidate->{
                            var footprint=capFootprint(input,candidate,ribbon);
                            return footprint.fromQ8()>=edge.allowed().fromQ8()&&footprint.toQ8()<=edge.allowed().toQ8()
                                    &&occupied.stream().noneMatch(r->r.fromQ8()<footprint.toQ8()&&r.toQ8()>footprint.fromQ8());
                        }));
                if(!c.voxels().isEmpty()) {
                    return capVote(Optional.of(new GroundExitDecision.Cap(c.id(),edge,
                            attempt.globalSQ8(),c.hash(),capFootprint(input,c,ribbon))),evidenceHashFor(input));
                }
            }catch(WallFailure e){if(e.code()!=FailureCode.OWNERSHIP_CONFLICT)throw e;}
        }
        return capVote(Optional.empty(),evidenceHashFor(input));
    }
    private ProbeResult capSupport(Input input, Point3i point, DimensionBounds bounds, Map<Point3i, ProbeResult> known) {
        var existing = known.get(point);
        if (existing != null) return existing;
        var pos = new Point3i(point.x(), 0, point.z());
        var column = input.columns().get(pos);
        if (column == null) return null;
        return ProtectedColumnView.use(column, pos, input.protectedBounds(), view -> probe.probe(view, point.y(), bounds));
    }

    private ArcInterval capFootprint(Input input,ComponentVoxels component,List<Station> ribbon) {
        long min=Long.MAX_VALUE,max=Long.MIN_VALUE;
        for(var voxel:component.voxels()) {
            long s=contractFor(input,ribbon,voxel.pos().x(),voxel.pos().z()).globalSQ8();
            min=Math.min(min,Math.floorDiv(s,256)*256);max=Math.max(max,(Math.floorDiv(s,256)+1)*256);
        }
        return new ArcInterval(min,max);
    }
    private List<ArcInterval> capObstacles(Input input,List<Station> ribbon,DimensionBounds limits,long edge) {
        var result=new ArrayList<ArcInterval>();var field=new DecayField(recipe==null?0:recipe.seed(),templateVersion());
        var water=waterList(input.plans());
        for(var w:water)if(w.classification()!=WaterClass.DRY)result.add(new ArcInterval(Math.max(0,w.crossing().fromQ8()-8*256L),w.crossing().toQ8()+8*256L));
        for(var s:siteList(input.plans())) {
            if(Math.abs(s.globalSQ8()-edge)>192*256L||s.state()==SiteState.SUPPRESSED||s.state()==SiteState.ABSORBED)continue;
            // 实物接口和接引段共同拥有通路；断头坡道不能退让到楼旁再把这段墙裁掉。
            if(ImportedSiteGeometry.enabled(recipe)) {
                long reach=ImportedSiteGeometry.reach(s.id())*256L;
                result.add(new ArcInterval(Math.max(0,s.globalSQ8()-reach),s.globalSQ8()+reach+256));
                continue;
            }
            long extent=siteExtent(s);
            if(extent==0)continue;
            var range=new ArcInterval(Math.max(0,s.globalSQ8()-extent),s.globalSQ8()+extent);
            if(result.stream().anyMatch(r->r.fromQ8()<range.toQ8()&&r.toQ8()>range.fromQ8()))continue;
            var c=compile(s.id().kind(),()->componentInput(input,s,ribbon,
                    field.sample(s.globalSQ8(),PaletteFamily.STONE,List.of(s.globalSQ8())),List.of(),limits,Map.of()),input);
            if(c!=null&&!c.voxels().isEmpty())result.add(range);
        }
        return List.copyOf(result);
    }
    private static SiteRecord capSite(String wall,long s,boolean reverse,List<Station> ribbon) {
        var value=site(wall,SiteKind.END_CAP,Math.addExact(Math.multiplyExact(s,2),reverse?1:0),s,ribbon);
        if(!reverse)return value;
        var f=value.frame();return new SiteRecord(value.id(),s,new Frame(f.center(),-f.txQ30(),-f.tzQ30(),f.walkY(),!f.mirror()),
                value.bounds(),value.state(),value.absorbedBy(),value.reason());
    }

    /** 预检和正式构件按同一方向、退让次序及楼址接引范围选候选。 */
    List<SiteRecord> capCandidates(SegmentPlan plan, long edge, boolean reverse) {
        if (WallRecipeRules.hasAuthoredAccess(templateVersion())) return List.of();
        var stations = plan.stations().stations();
        if (edge <= 0 || stations.size() < 2 || edge < stations.getFirst().globalSQ8()
                || edge > stations.getLast().globalSQ8()) return List.of();
        return capCandidates(recipe.wallId(), edge, reverse, stations, plan.sites(),
                seaEdge(new PlanWindow(List.of(plan)), edge));
    }

    private List<SiteRecord> capCandidates(String wall, long edge, boolean reverse, List<Station> stations,
            List<SiteRecord> sites, boolean shore) {
        var candidates = EndCap.candidates(capSite(wall, edge, reverse, stations), stations);
        if (!ImportedSiteGeometry.enabled(recipe)) return candidates;
        var planned = sites.stream().filter(v -> v.state() == SiteState.PLANNED).toList();
        return candidates.stream().filter(attempt -> {
            if (shore && Math.abs(edge - attempt.globalSQ8()) < EndCap.SHORE_LANDING * 256L) return false;
            // 海端只在墙侧接梯，楼外接引曲线仍由配套墙施工。双向坡道都要避开楼口直段。
            long behind = (shore ? EndCap.SHORE_BOUNDS.maxXExclusive() : 30L) * 256;
            long from = reverse ? edge : Math.max(0, attempt.globalSQ8() - behind);
            long to = reverse ? attempt.globalSQ8() + behind : edge;
            return planned.stream().noneMatch(site -> {
                long reach = (shore ? ImportedSiteGeometry.extent(site.id()) + ImportedSiteGeometry.STRAIGHT
                        : ImportedSiteGeometry.reach(site.id())) * 256L;
                return from < site.globalSQ8() + reach + 256 && to > Math.max(0, site.globalSQ8() - reach);
            });
        }).toList();
    }

    /** 已取得当前候选整幅证据后，用正式四朝向、保护和地面出口裁决决定是否还需退让。 */
    boolean acceptsCap(Input input, SiteRecord attempt) {
        return ProtectedColumnView.indexed(input.protectedBounds(), input.columns().keySet(), () -> {
            if (!seaEdge(input.plans(), attempt.id().ordinal() / 2)
                    && memos.capSupports.unsupported(attempt.frame(), p -> capSupport(input, p, recipe.bounds(), Map.of())) != null)
                return false;
            try {
                var cap = compileCap((EndCap) templates.get(SiteKind.END_CAP), input, attempt,
                        stationList(input.plans()), recipe.bounds(), Map.of());
                return !cap.voxels().isEmpty();
            } catch (WallFailure failure) {
                if (failure.code() == FailureCode.OWNERSHIP_CONFLICT) return false;
                throw failure;
            }
        });
    }

    private ComponentVoxels compileCap(EndCap template, Input input, SiteRecord attempt, List<Station> stations,
            DimensionBounds bounds, Map<Point3i, ProbeResult> known) {
        boolean shore = seaEdge(input.plans(), attempt.id().ordinal() / 2);
        return CompiledAllocation.component(() -> {
            var component = componentInput(input, attempt, stations,
                    new DecaySample(DecayState.INTACT, 0, 20), List.of(), bounds, known);
            if (!shore) return template.compileAt(component);
            var access = template.shoreAccess(component);
            return ImportedConstructionGuard.validate(access, input, bounds);
        });
    }

    private boolean grounded() {
        return ImportedSiteGeometry.enabled(recipe) && WallRecipeRules.groundedApproaches(recipe.config());
    }

    /** 预检只给启用贴地梯的配方补列；沿用正式世界的高度和边界。 */
    public Optional<DimensionBounds> gateApproachBounds() {
        return grounded() ? Optional.of(recipe.bounds()) : Optional.empty();
    }

    private List<ImportedGateAccess.Tread> gateTreads(ComponentInput candidate, Input input) {
        if (!ImportedGateAccess.hasStairs(candidate.site(), templateVersion()) || !grounded()) return List.of();
        var access = ImportedGateAccess.survey(candidate.site(), candidate.stations(), siteList(input.plans()),
                templateVersion(), recipe.bounds(), p -> {
                    var column = input.columns().get(p);
                    if (column == null || input.protectedBounds().isEmpty()) return column;
                    return ProtectedColumnView.wrap(column, p, input.protectedBounds());
                });
        if (!access.missing().isEmpty())
            throw new WallFailure(FailureCode.T0_MISSING, "登城梯缺列 " + access.missing().getFirst());
        return access.treads();
    }

    private boolean seaEdge(PlanWindow plans, long arc) {
        if (!grounded()) return false;
        var waters = waterList(plans);
        for (var water : waters) if (SeaShore.measuredOcean(water)) {
            var gap = SeaShore.gap(water, waters);
            if (gap.fromQ8() == arc || gap.toQ8() == arc) return true;
        }
        return false;
    }
    private static Optional<BreakInterval> terminal(PlanWindow plans) {
        return plans.plans().stream().filter(p->p.geometry().terminal().isPresent()).map(p->{
            var t=p.geometry().terminal().orElseThrow();return new BreakInterval(new ArcInterval(p.prefix().lengthBeforeQ8()+t.localSQ8(),Long.MAX_VALUE),
                    t.kind()==TerminalKind.WORLD_LIMIT?BreakReason.WORLD_LIMIT:BreakReason.RIVER_WIDE,BreakScope.PLANNED);
        }).min(Comparator.comparingLong(b->b.range().fromQ8()));
    }
    private static String evidenceHash(Input input) {
        long temporary=Math.addExact(4096,Math.addExact(Math.multiplyExact(768L,input.columns().size()),
                Math.multiplyExact(512L,input.tiles().size())));
        CompiledAllocation.charge(temporary);
        try { return evidenceHashAccounted(input); }
        finally { CompiledAllocation.discard(temporary); }
    }
    private static String evidenceHashAccounted(Input input) {
        var columns=input.columns().entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparingInt(Point3i::x).thenComparingInt(Point3i::z)))
                .map(e->e.getKey()+":"+e.getValue().hash()).toList();
        return hash(input.key()+"\n"+input.plans().plans().stream().map(SegmentPlan::hash).sorted().toList()+"\n"
                +input.tiles().values().stream().map(t->t.key().identity()+":"+t.hash()).sorted().toList()+"\n"+columns+"\n"
                +input.protectionHash()+"\n"+input.gateRevision()+"\n"+input.frozenGateY().entrySet().stream().map(Object::toString).sorted().toList());
    }
    private static void validateDecisions(Input input,List<GroundExitDecision> decisions,long from,long to) {
        long cursor=from;
        for(var d:decisions.stream().sorted(Comparator.comparingLong(d->d.key().range().fromQ8())).toList()) {
            if(!d.key().recipeHash().equals(input.key().recipeHash())||!d.key().dimension().equals(input.key().dimension())
                    ||!d.hash().equals(local.plaincraft.greatwall.persistence.GroundExitCodec.hashed(d).hash()))
                throw new WallFailure(FailureCode.RECIPE_MISMATCH,"foreign exit decision");
            if(d.key().range().fromQ8()>cursor)throw new WallFailure(FailureCode.MISSING_FEATURES_PLAN,"gap in exit decisions");
            cursor=Math.max(cursor,d.key().range().toQ8());
        }
        if(cursor<to)throw new WallFailure(FailureCode.MISSING_FEATURES_PLAN,"uncertified cell cannot APPLY");
    }
    static boolean naturalExit(Input input,SiteRecord site,ComponentVoxels component) {
        if(component.requiredRoutes().isEmpty())return false;
        var solids=new HashSet<Point3i>();
        for(var v:component.voxels()) {
            if(v.kind()==IntentKind.SOLID)solids.add(v.pos());
        }
        var feet=new HashSet<Point3i>();
        for(var v:component.voxels())if(v.walkable()) {
            var p=new Point3i(v.pos().x(),v.pos().y()+1,v.pos().z());
            if(!solids.contains(p)&&!solids.contains(new Point3i(p.x(),p.y()+1,p.z())))feet.add(p);
        }
        var queue=new ArrayDeque<Point3i>();var seen=new HashSet<Point3i>();
        for(var p:feet)if(p.y()==site.frame().walkY()){queue.add(p);seen.add(p);}
        var box=component.bounds();
        Point3i missing = null;
        while(!queue.isEmpty()) {
            var p=queue.removeFirst();
            for(var dir:new int[][]{{1,0},{-1,0},{0,1},{0,-1}})for(int dy=-1;dy<=1;dy++) {
                var n=new Point3i(p.x()+dir[0],p.y()+dy,p.z()+dir[1]);
                if(feet.contains(n)){if(seen.add(n))queue.addLast(n);continue;}
                if (n.y() >= site.frame().walkY() || seen.contains(n) || solids.contains(n)
                        || solids.contains(new Point3i(n.x(), n.y() + 1, n.z()))) continue;
                var column=input.columns().get(new Point3i(n.x(),0,n.z()));
                // 出口只需一条已证实的通路。先检查其余方向，避免结果依赖遍历顺序。
                if (column == null) {
                    if (missing == null) missing = n;
                    continue;
                }
                boolean natural=ProtectedColumnView.use(column,n,input.protectedBounds(),view->
                        view.highestNonPlantFeet()==n.y()&&view.solidSupport(n.y()-1)
                        &&view.airOrReplaceablePlant(n.y())&&view.airOrReplaceablePlant(n.y()+1)
                        &&!view.protectedBetween(n.y()-1,n.y()+2));
                if(natural) {
                    if(n.x()<box.minX()||n.x()>=box.maxXExclusive()||n.z()<box.minZ()||n.z()>=box.maxZExclusive())return true;
                    if(seen.add(n))queue.addLast(n);
                }
            }
        }
        if (missing != null) throw new WallFailure(FailureCode.T0_MISSING, "ground-exit apron not captured: site="
                + site.id() + " neighbor=" + missing + " componentBounds=" + box);
        return false;
    }
    private void addCap(Input input,String wall,long s,boolean reverse,long from,long to,long terminal,List<Station> stations,
            DecayField field,List<Long> maintained,DimensionBounds bounds,Map<Point3i,ProbeResult> known,List<ComponentVoxels> components,
            List<ArcInterval> exclusions,List<CapPlacement> caps){
        if (WallRecipeRules.hasAuthoredAccess(templateVersion())) return;
        if(s<=0||s<Math.max(0,from-160L*256)||s>to+160L*256||s>stations.getLast().globalSQ8())return;
        if(!(templates.get(SiteKind.END_CAP) instanceof EndCap template))throw new IllegalArgumentException("missing EndCap");
        boolean shore = seaEdge(input.plans(), s);
        if (shore && (s < from || s >= to && s != stations.getLast().globalSQ8())) return;
        var sites = siteList(input.plans());
        // 有限墙的末端已经由临海台封口，避免把同一个断面再次当作缺失的下墙坡道。
        if (!reverse && sites.stream().anyMatch(site -> site.state() == SiteState.PLANNED
                && site.id().kind() == SiteKind.COAST && site.globalSQ8() + 24L * 256 == s)) return;
        var candidates=capCandidates(wall,s,reverse,stations,sites,shore);
        // 编译拒绝与空体素分别计数，每类只记录首个候选的细节，避免多候选重复刷屏。
        int capFailed=0,capEmpty=0;
        var capSupports = memos == null ? new CapSupportMemo() : memos.capSupports;
        String entranceReason = null;
        for(var attempt:candidates){
            var unsupported = shore ? null : capSupports.unsupported(attempt.frame(), p -> capSupport(input, p, bounds, known));
            if (unsupported != null) {
                capEmpty++;
                if (entranceReason == null) entranceReason = "unsupported_all_variants at " + unsupported;
                continue;
            }
            ComponentVoxels cap;
            try{cap=compileCap(template,input,attempt,stations,bounds,known);}
            catch(WallFailure failure){
                // 归属冲突或缺列时继续尝试更靠内的候选，其余失败交回调用方。
                if(failure.code()!=FailureCode.OWNERSHIP_CONFLICT&&failure.code()!=FailureCode.T0_MISSING)throw failure;
                capFailed++;
                if (entranceReason == null) entranceReason = failure.code() + " " + failure.getMessage();
                continue;
            }
            if(cap.voxels().isEmpty()){
                capEmpty++;
                if (entranceReason == null) entranceReason = Objects.requireNonNullElse(
                        GroundEntranceContract.lastRejectionReason(), "no_admissible_variant");
                continue;
            }
            long actual=attempt.globalSQ8();
            if (shore) {
                // 海端沿冻结站线用配套墙整幅下填到床面。退让只移动登城梯，不裁掉已经认证的入海墙身。
                components.add(cap);
                return;
            }
            var span=reverse?new ArcInterval(s,actual+30L*256):new ArcInterval(Math.max(0,actual-30L*256),s);
            // 两个收口的预留范围相交时同时撤销，并释放对应裁切区间供普通墙体使用。
            CapPlacement clash=null;
            for(var earlier:caps){
                if(earlier.toQ8()>span.fromQ8()&&span.toQ8()>earlier.fromQ8()){clash=earlier;break;}
            }
            if(clash!=null){
                caps.remove(clash);
                components.remove(clash.voxels());
                exclusions.remove(new ArcInterval(clash.fromQ8(),clash.toQ8()));
                capsMutual++;
                if(capsMutual<=8){
                    local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                            "[GreatWall:S1C] WALL_END_CAP_MUTUAL dropped both at={} and={} total={}",
                            s,clash.edgeQ8(),capsMutual);
                }
                return;
            }
            exclusions.add(span);
            caps.add(new CapPlacement(span.fromQ8(),span.toQ8(),actual,cap));
            if(s>=from&&(s<to||s==to&&s==stations.getLast().globalSQ8()))components.add(cap);
            return;
        }
        // 无可用收口时保留平直墙端，只累计退化诊断。
        if (memos != null && !memos.degradedEnds.add(new RealizationWindow.CapEdge(wall, s, reverse))) return;
        capsDegraded++;
        if(capsDegraded<=8||capsDegraded%512==0){
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:S1C] WALL_END_CAP_DEGRADED break={} reverse={} candidates={} empty={} failed={} firstReason={} degraded={}",
                    s, reverse, candidates.size(), capEmpty, capFailed, entranceReason, capsDegraded);
        }
    }
    private ComponentVoxels compile(SiteKind kind,java.util.function.Supplier<ComponentInput> preparation,Input input) {
        var template=templates.get(kind);if(template==null)throw new IllegalArgumentException("missing template "+kind);
        try{
            return CompiledAllocation.component(()->{
            var candidate=preparation.get();
            if(template instanceof Gate gate){
                Integer ground=input.frozenGateY().get(new GateId(candidate.site().id().wallId(),"planned",candidate.site().id().ordinal()));
                return ground==null?gate.compile(candidate):gate.compileAtGround(candidate,ground);
            }
            if(template instanceof ImportedBuildingTemplate building) {
                var treads = gateTreads(candidate, input);
                java.util.function.Supplier<ComponentVoxels> production = () ->
                        ImportedConstructionGuard.validate(building.compile(candidate, treads),input,recipe.bounds());
                return memos == null ? production.get() : memos.buildings.get(candidate,input,treads,production);
            }
            // 水门继续走自身认证，不能拿实物楼体缓存或禁挖规则替代。
            return template.compile(candidate);
            });
        }catch(WallFailure failure){
            // 归属冲突或缺少地形证据只跳过本构件，调用方记录局部缺口；其他错误继续上抛。
            if(failure.code()!=FailureCode.OWNERSHIP_CONFLICT&&failure.code()!=FailureCode.T0_MISSING)throw failure;
            if(failure.code()==FailureCode.T0_MISSING||ImportedSiteGeometry.enabled(recipe)){
                // 缺列及实物楼体拒绝都记录原因，便于区分采样覆盖与构件归属问题。
                local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                        "[GreatWall:S1C] COMPONENT_SKIPPED kind={} reason={}; the wall leaves a gap here",
                        kind, failure.getMessage());
            }
            return null;
        }
    }
    /** 构件发现缺列后统计完整占地的覆盖数与缺列包围盒，完整覆盖时不输出。 */
    private static void logFootprintCoverage(SiteRecord site,Bounds world,Map<Point3i,SurfaceProbe.ColumnView> columns) {
        try {
            int width=world.maxXExclusive()-world.minX(),depth=world.maxZExclusive()-world.minZ();
            int footprint=width*depth,missing=0;
            int minX=Integer.MAX_VALUE,maxX=Integer.MIN_VALUE,minZ=Integer.MAX_VALUE,maxZ=Integer.MIN_VALUE;
            for(int z=world.minZ();z<world.maxZExclusive();z++)for(int x=world.minX();x<world.maxXExclusive();x++) {
                if(columns.get(new Point3i(x,0,z))!=null)continue;
                missing++;
                if(x<minX)minX=x; if(x>maxX)maxX=x;
                if(z<minZ)minZ=z; if(z>maxZ)maxZ=z;
            }
            if(missing==0)return;
            // 将占地横向需求与横截面采样常量一同输出，供排查缺列；实际缺列原因仍由采样证据判断。
            long nx=-(long)site.frame().tzQ30(),nz=(long)site.frame().txQ30();
            long cx8=site.frame().center().xQ8(),cz8=site.frame().center().zQ8();
            int lateralNeed=0;
            for(int[] corner:new int[][]{{world.minX(),world.minZ()},{world.minX(),world.maxZExclusive()-1},
                    {world.maxXExclusive()-1,world.minZ()},{world.maxXExclusive()-1,world.maxZExclusive()-1}}) {
                long dx8=((long)corner[0]<<8)-cx8,dz8=((long)corner[1]<<8)-cz8;
                long lateralQ8=Math.abs((dx8*nx+dz8*nz)>>30);
                lateralNeed=Math.max(lateralNeed,(int)(lateralQ8>>8));
            }
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:diag] COMPONENT_FOOTPRINT site={} kind={} ordinal={} footprint={}x{}={} sampled={} missing={} missingBox=[{},{}]..[{},{}] "
                            + "lateralNeed={} narrowBand={} wideBand={} exceedsNarrow={}",
                    site.id().wallId(),site.id().kind(),site.id().ordinal(),width,depth,footprint,
                    footprint-missing,missing,minX,minZ,maxX,maxZ,
                    lateralNeed,local.plaincraft.greatwall.planning.WallFinePlanner.BASE_LATERAL,
                    local.plaincraft.greatwall.planning.WallFinePlanner.LATERAL,
                    lateralNeed>local.plaincraft.greatwall.planning.WallFinePlanner.BASE_LATERAL);
        } catch(RuntimeException logOnly) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn("[GreatWall:diag] COMPONENT_FOOTPRINT could not be computed",logOnly);
        }
    }

    private ComponentInput componentInput(Input input,SiteRecord site,List<Station> stations,DecaySample decay,List<WaterEvidence> waters,
            DimensionBounds bounds,Map<Point3i,ProbeResult> known) {
        var materials=materials(input,stations);
        var template=templates.get(site.id().kind());if(template==null)throw new IllegalArgumentException("missing template "+site.id().kind());
        var evidence=new GroundEntranceContract.Evidence(
                recipe==null?GroundEntranceContract.Source.ANALYTIC_FIXTURE:GroundEntranceContract.Source.DURABLE_T0,
                bounds,input.columns());
        if (template instanceof ImportedBuildingTemplate) {
            // 实物模板按底板、楼梯和最终体素直接读冻结列，外接矩形中的空白列不参与施工。
            return new ComponentInput(site,stations,Map.of(),decay,PaletteFamily.STONE,false,waters,materials,
                    evidence,input.foundationFloor(),input.foundations());
        }
        var provisional=new ComponentInput(site,stations,Map.of(),decay,PaletteFamily.STONE,false,waters,materials);
        boolean shore = template instanceof EndCap && seaEdge(input.plans(), site.id().ordinal() / 2);
        Bounds world=template instanceof ExactFootprintTemplate exact?exact.worldBounds(provisional)
                :Rasterizer.worldBounds(site.frame(),shore ? EndCap.SHORE_BOUNDS : template.localBounds(provisional));
        long columns=Math.multiplyExact((long)world.maxXExclusive()-world.minX(),(long)world.maxZExclusive()-world.minZ());
        CompiledAllocation.charge(Math.addExact(1024,Math.multiplyExact(columns,256)));
        // 按构件完整授权占地建立支撑表，只复用相同坐标和行走高度的已有探测值。
        var supports=new HashMap<Point3i,ProbeResult>();
        for(int z=world.minZ();z<world.maxZExclusive();z++)for(int x=world.minX();x<world.maxXExclusive();x++) {
            var pos=new Point3i(x,0,z);var column=input.columns().get(pos);
            if(column==null){
                // 正常构件只遍历一次占地；确实缺证据时再统计完整缺列包围盒，保留原故障诊断。
                logFootprintCoverage(site,world,input.columns());
                throw new WallFailure(FailureCode.T0_MISSING,"complete component T0 column missing: "+pos);
            }
            var key=new Point3i(x,site.frame().walkY(),z);
            var existing=known.get(key);
            supports.put(key,existing!=null?existing:ProtectedColumnView.use(column,pos,input.protectedBounds(),
                    view->probe.probe(view,key.y(),bounds)));
        }
        if(Boolean.getBoolean("greatwall.s1c.protectionTrace")&&site.id().kind()==SiteKind.FORT&&site.id().ordinal()==0) {
            var counts=new EnumMap<ProbeKind,Integer>(ProbeKind.class);
            supports.values().forEach(v->counts.merge(v.kind(),1,Integer::sum));
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:protection-source] fort0 cell={} bounds={} supportKinds={} intersectingBoxes={}",
                    input.key(),world,counts,input.protectedBounds().stream().filter(b->
                            b.minX()<world.maxXExclusive()&&b.maxXExclusive()>world.minX()
                            &&b.minZ()<world.maxZExclusive()&&b.maxZExclusive()>world.minZ()
                            &&b.minY()<world.maxYExclusive()&&b.maxYExclusive()>world.minY()).distinct().toList());
        }
        var candidate=new ComponentInput(site,stations,supports,decay,PaletteFamily.STONE,false,waters,materials,evidence,
                input.foundationFloor(),input.foundations());
        if(Boolean.getBoolean("greatwall.s1c.protectionTrace")&&site.id().kind()==SiteKind.FORT&&site.id().ordinal()==0){
            var certificate=GroundEntranceContract.inspect(site.frame(),GroundEntranceContract.Corridor.fort(),supports,evidence);
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:entrance] fort0 frame={} source={} certificate={}",site.frame(),evidence.source(),certificate);
        }
        return candidate;
    }
    private long siteExtent(SiteRecord site) {
        if(ImportedSiteGeometry.enabled(recipe))return ImportedSiteGeometry.extent(site.id())*256L;
        return switch(site.id().kind()){case FORT->24L*256;case GATE->30L*256;case ENEMY_TOWER->6L*256;case BEACON->5L*256;default->0;};
    }
    private boolean nearImportedSeam(long s,List<SiteRecord> sites) {
        return ImportedSiteGeometry.enabled(recipe)&&sites.stream().anyMatch(site->site.state()==SiteState.PLANNED
                // 接引区不能被旧断头坡道反向占走，衰败从回到原路线之后再恢复。
                && Math.abs(site.globalSQ8()-s)<=ImportedSiteGeometry.reach(site.id())*256L);
    }
    /** 同一计划的各单元复用材料带，换段或计划换版时按其冻结群系重新解析。 */
    private List<local.plaincraft.greatwall.decay.PaletteTypes.BiomeStation> wallMaterials(
            Input input, List<Station> stations) {
        if (memos == null || input.plans().plans().size() != 1) return materials(input, stations);
        var plan = input.plans().plans().getFirst();
        return memos.materials(plan, () -> materials(input, stations));
    }

    private List<local.plaincraft.greatwall.decay.PaletteTypes.BiomeStation> materials(Input input, List<Station> stations) {
        if (biomeIndex == null) return List.of();
        var keys = new java.util.HashMap<Long, String>();
        for (var plan : input.plans().plans()) keys.putAll(plan.stations().biomeKeys());
        var ribbon = biomeIndex.ribbonByKey(stations, keys);
        if (ribbon.isEmpty()) return ribbon;
        var anchor = ribbon.getFirst();
        return List.of(
                new local.plaincraft.greatwall.decay.PaletteTypes.BiomeStation(0, anchor.biomeKey(), anchor.variant()),
                new local.plaincraft.greatwall.decay.PaletteTypes.BiomeStation(Long.MAX_VALUE / 8,
                        anchor.biomeKey(), anchor.variant()));
    }
    private static long workingBytes(Input input) {
        long bytes=Math.addExact(8192,Math.multiplyExact(256L,input.columns().size()));
        bytes=Math.addExact(bytes,Math.multiplyExact(512L,input.tiles().size()));
        for(var plan:input.plans().plans()) {
            bytes=Math.addExact(bytes,Math.multiplyExact(256L,plan.stations().stations().size()));
            bytes=Math.addExact(bytes,Math.multiplyExact(512L,plan.sites().size()+plan.geometry().water().size()+plan.stations().breaks().size()));
        }
        return bytes;
    }
    private static void requireWallFootprint(Input input, ImportedRibbonFootprint footprint, long from, long to) {
        // 整段预检也按施工单元分框。只逆投影缺列，墙外留白和楼体内部不属于普通墙。
        long cell = 64L * 256;
        for (long base = Math.floorDiv(from, cell) * cell; base < to; base += cell) {
            long start = Math.max(base, from), end = Math.min(base + cell, to);
            var box = footprint.bounds(start, end);
            for (int z = box.minZ(); z < box.maxZExclusive(); z++) {
                for (int x = box.minX(); x < box.maxXExclusive(); x++) {
                    if (!input.columns().containsKey(new Point3i(x, 0, z)) && footprint.contract(x, z, start, end) != null)
                        throw new WallFailure(FailureCode.T0_MISSING, "配套墙缺少地形列: " + x + "," + z);
                }
            }
        }
    }
    private static void requireRibbonColumns(Input input,List<Station> ribbon,long from,long to) {
        for(long s=from;s<to;s+=256) {
            var center=site("probe",SiteKind.WALL,0,s,ribbon).frame().center();
            int x=FixedMath.floorBlock(center.xQ8()),z=FixedMath.floorBlock(center.zQ8());
            for(int dz=-7;dz<=7;dz++)for(int dx=-7;dx<=7;dx++)
                if(!input.columns().containsKey(new Point3i(x+dx,0,z+dz)))
                    throw new WallFailure(FailureCode.T0_MISSING,"wall core T0 column missing");
        }
    }
    private static SiteRecord site(String wall,SiteKind kind,long ordinal,long s,List<Station> stations) {
        int i=1;while(i<stations.size()-1&&stations.get(i).globalSQ8()<s)i++;
        var a=stations.get(i-1);var b=stations.get(i);long length=b.globalSQ8()-a.globalSQ8(),offset=s-a.globalSQ8();
        long dx=b.point().xQ8()-a.point().xQ8(),dz=b.point().zQ8()-a.point().zQ8();
        var point=new Point2q(a.point().xQ8()+FixedMath.mulDiv(dx,offset,length),a.point().zQ8()+FixedMath.mulDiv(dz,offset,length));
        int w=a.walkY()+(int)FixedMath.roundDiv((long)(b.walkY()-a.walkY())*offset,length);
        double norm=StrictMath.hypot(dx,dz);
        var frame=new Frame(point,(int)StrictMath.round(dx*(1L<<30)/norm),(int)StrictMath.round(dz*(1L<<30)/norm),w,false);
        int x=FixedMath.floorBlock(point.xQ8()),z=FixedMath.floorBlock(point.zQ8());
        return new SiteRecord(new SiteId(wall,kind,ordinal),s,frame,new Bounds(x-33,w-35,z-33,x+34,w+8,z+34),SiteState.PLANNED,Optional.empty(),Optional.empty());
    }
    private static List<Station> stations(PlanWindow plans){
        var values=new TreeMap<Long,Station>();for(var p:plans.plans())for(var s:p.stations().stations()){
            var old=values.putIfAbsent(s.globalSQ8(),s);
            if(old!=null&&(old.walkY()!=s.walkY()||!old.point().equals(s.point())))throw new IllegalArgumentException("inconsistent seam");
        }return List.copyOf(values.values());
    }
    private static List<SiteRecord> sites(PlanWindow plans){
        var values=new TreeMap<SiteId,SiteRecord>(Comparator.comparing(SiteId::wallId).thenComparing(s->s.kind().name()).thenComparingLong(SiteId::ordinal));
        for(var p:plans.plans())for(var s:p.sites()){var old=values.putIfAbsent(s.id(),s);if(old!=null&&!old.equals(s))throw new IllegalArgumentException("inconsistent site");}
        return List.copyOf(values.values());
    }
    private static List<WaterEvidence> waters(PlanWindow plans){
        var values=new TreeMap<String,WaterEvidence>();
        for(var p:plans.plans())for(var w:p.geometry().water()){
            long start=p.prefix().lengthBeforeQ8()+w.crossing().fromQ8(),end=p.prefix().lengthBeforeQ8()+w.crossing().toQ8();
            // 跨水区间换算到全局弧长后若起点为负，则跳过该区间。
            if(start<0)continue;
            var range=new ArcInterval(start,end);
            String key=range+":"+w.waterTopY()+":"+w.banks();
            var value=new WaterEvidence(range,w.classification(),w.channelWidthQ8(),w.crossingSpanQ8(),w.waterTopY(),w.banks(),w.piers(),w.inputHash());
            var old=values.putIfAbsent(key,value);
            if(old!=null&&(old.channelWidthQ8()!=value.channelWidthQ8()||old.classification()!=value.classification()))
                throw new WallFailure(FailureCode.HYDROLOGY_UNRESOLVED,"seam water evidence differs");
        }return List.copyOf(values.values());
    }
    private static List<BreakInterval> merge(List<BreakInterval> values){
        var sorted=values.stream().sorted(Comparator.comparingLong((BreakInterval b)->b.range().fromQ8()).thenComparing(b->b.reason().name())).toList();
        var result=new ArrayList<BreakInterval>();
        for(var b:sorted){if(result.isEmpty()||result.getLast().range().toQ8()<b.range().fromQ8())result.add(b);
            else{var old=result.removeLast();boolean terminal=b.range().toQ8()==Long.MAX_VALUE;
                result.add(new BreakInterval(new ArcInterval(old.range().fromQ8(),Math.max(old.range().toQ8(),b.range().toQ8())),
                        terminal?b.reason():old.reason(),terminal?b.scope():old.scope()));}}
        return List.copyOf(result);
    }
    private static List<ArcInterval> subtract(ArcInterval span,List<ArcInterval> gaps){
        var result=new ArrayList<ArcInterval>();long cursor=span.fromQ8();
        for(var gap:gaps.stream().sorted(Comparator.comparingLong(ArcInterval::fromQ8)).toList()){
            if(gap.toQ8()<=cursor||gap.fromQ8()>=span.toQ8())continue;
            if(gap.fromQ8()>cursor)result.add(new ArcInterval(cursor,Math.min(gap.fromQ8(),span.toQ8())));
            cursor=Math.max(cursor,gap.toQ8());if(cursor>=span.toQ8())break;
        }
        if(cursor<span.toQ8())result.add(new ArcInterval(cursor,span.toQ8()));return List.copyOf(result);
    }
    private static BreakReason reason(ProbeKind kind){return switch(kind){case PROTECTED->BreakReason.STRUCTURE_CONFLICT;case UPPER_CENSORED->BreakReason.BURIED;default->BreakReason.NO_SUPPORT;};}
    private static RealizationCell result(Input input,List<BreakInterval> breaks,List<ComponentVoxels> components,String t0){
        var sorted=components.stream().sorted(Comparator.comparing((ComponentVoxels c)->c.id().kind().name()).thenComparingLong(c->c.id().ordinal())).toList();
        String hash=hash(input.key()+"\n"+t0+"\n"+input.gateRevision()+"\n"+input.protectionHash()+"\n"+breaks+"\n"+sorted.stream().map(ComponentVoxels::hash).toList());
        return new RealizationCell(input.key(),breaks,sorted,t0,input.gateRevision(),input.protectionHash(),hash);
    }
    private static String hash(String value){return DeterministicHash.sha256(value.getBytes(StandardCharsets.UTF_8));}
}
