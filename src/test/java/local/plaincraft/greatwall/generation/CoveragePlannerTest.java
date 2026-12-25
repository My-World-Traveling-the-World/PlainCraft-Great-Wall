package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.geometry.Rasterizer;
import org.junit.jupiter.api.Test;

class CoveragePlannerTest {
    private static final String H="a".repeat(64);

    @Test void legacyTemplateEvidenceIsNotDroppedWhenNearbyFootprintsExceed256Owners() {
        var source = window(640).plans().getFirst();
        var sites = new ArrayList<SiteRecord>();
        var expected = new HashSet<ChunkKey>();
        var templates = local.plaincraft.greatwall.component.S1TemplateSet.create(0);
        for (int n = 0; n < 20; n++) {
            // 模板中心在读窗外但完整足迹仍与扩展窗相交，旧数量门曾依顺序跳过这些依赖。
            var site = new SiteRecord(new SiteId("fixture", SiteKind.FORT, n), 300L * 256,
                    new Frame(new Point2q(300L * 256, n * 96L * 256), 1 << 30, 0, 84, false),
                    new Bounds(276, 49, n * 96 - 24, 324, 92, n * 96 + 24),
                    SiteState.PLANNED, Optional.empty(), Optional.empty());
            sites.add(site);
            var input = new ComponentInput(site, List.of(), Map.of(), new DecaySample(DecayState.INTACT, 0, 20),
                    PaletteFamily.STONE, false, List.of(), List.of());
            var b = Rasterizer.worldBounds(site.frame(), templates.get(SiteKind.FORT).localBounds(input));
            expected.addAll(Rasterizer.owners("minecraft:overworld",
                    new Bounds(b.minX() - 1, b.minY(), b.minZ() - 1, b.maxXExclusive() + 1,
                            b.maxYExclusive(), b.maxZExclusive() + 1)));
        }
        assertTrue(expected.size() > 256);
        var plan = new SegmentPlan(source.geometry(), source.prefix(), source.stations(), sites, H);
        var lookup = new CoveragePlanner().prepareOwners(new PlanWindow(List.of(plan)));
        assertTrue(new HashSet<>(lookup.forCell(new CellKey(H, "minecraft:overworld", 0))).containsAll(expected));
    }

    @Test void exactDiagonalCapsKeepCompleteCaptureBeyondTheLegacyOwnerLimit() {
        var source = window(1600).plans().getFirst();
        var stations = source.stations().stations().stream().map(s -> new Station(s.globalSQ8(),
                new Point2q(Math.round(s.point().xQ8() * 0.8660254037844386),
                        s.point().xQ8() / 2), s.walkY(), s.flags())).toList();
        var plan = new SegmentPlan(source.geometry(), source.prefix(),
                new StationTable(stations, List.of(), H), List.of(), H);
        var gaps = new ArrayList<BreakInterval>();
        for (long s = 64L * 256; s < 1536L * 256; s += 64L * 256)
            gaps.add(new BreakInterval(new ArcInterval(s, s + 256),
                    BreakReason.NO_SUPPORT, BreakScope.REALIZED));
        var caps = local.plaincraft.greatwall.planning.ImportedSamplingFootprint.realizedCaps(plan, gaps);
        var lookup = new CoveragePlanner(3, true, Map.of(0L, caps)).prepareOwners(new PlanWindow(List.of(plan)));
        var key = new CellKey(H, "minecraft:overworld", 12);
        var expected = new TreeSet<ChunkKey>(Comparator.comparing(ChunkKey::dimension)
                .thenComparingInt(ChunkKey::x).thenComparingInt(ChunkKey::z));
        long lower = (12 * 64 - 192) * 256L, upper = (13 * 64 + 192) * 256L;
        for (var station : stations) {
            if (station.globalSQ8() < lower || station.globalSQ8() > upper) continue;
            int x = (int) Math.floorDiv(station.point().xQ8(), 256), z = (int) Math.floorDiv(station.point().zQ8(), 256);
            expected.addAll(Rasterizer.owners(key.dimension(), new Bounds(x - 16, 0, z - 16, x + 17, 1, z + 17)));
        }
        for (var cap : caps) {
            if (cap.arc() < lower || cap.arc() > upper) continue;
            var b = cap.bounds();
            expected.addAll(Rasterizer.owners(key.dimension(), new Bounds(b.minX() - 1, b.minY(), b.minZ() - 1,
                    b.maxXExclusive() + 1, b.maxYExclusive(), b.maxZExclusive() + 1)));
        }
        assertTrue(expected.size() > 256, "斜向收口的真实读取范围必须越过旧上限");
        assertEquals(List.copyOf(expected), lookup.forCell(key));
        assertEquals(List.copyOf(expected), lookup.forCell(key), "重复查询不能改变归属或丢失附件");
        assertTrue(lookup.writeOwners(key).size() < expected.size(), "读取余量不能全部变成施工区块");
    }

    @Test void preparedLookupMatchesFullScanOnBothSidesOfASeam() {
        String dimension = "minecraft:overworld";
        var base = window(1280).plans().getFirst();
        var source = base.stations().stations();
        // 两段共享 640 格的站；站表从负坐标跨零，且查询边界恰好穿过若干站。
        var all = source.stream().map(s -> new Station(s.globalSQ8(),
                new Point2q(s.point().xQ8() - 640L * 256, s.point().zQ8()), s.walkY(), s.flags())).toList();
        var site = new SiteRecord(new SiteId("fixture", SiteKind.FORT, 0), 640L * 256,
                new Frame(new Point2q(0, 0), 759250125, 759250125, 84, false),
                new Bounds(-40, 49, -40, 40, 92, 40), SiteState.PLANNED, Optional.empty(), Optional.empty());
        var left = new SegmentPlan(base.geometry(), base.prefix(), new StationTable(all.subList(0, 161), List.of(), H),
                List.of(site), H);
        var right = new SegmentPlan(base.geometry(), base.prefix(), new StationTable(all.subList(160, all.size()), List.of(), H),
                List.of(), H);
        var plans = new PlanWindow(List.of(left, right));
        var lookup = new CoveragePlanner().prepareOwners(plans);
        var input = new ComponentInput(site, List.of(), Map.of(), new DecaySample(DecayState.INTACT, 0, 20),
                PaletteFamily.STONE, false, List.of(), List.of());
        var bounds = Rasterizer.worldBounds(site.frame(),
                local.plaincraft.greatwall.component.S1TemplateSet.create(0).get(site.id().kind()).localBounds(input));
        var footprint = Rasterizer.owners(dimension, new Bounds(bounds.minX() - 1, bounds.minY(), bounds.minZ() - 1,
                bounds.maxXExclusive() + 1, bounds.maxYExclusive(), bounds.maxZExclusive() + 1));
        // 原规则逐站检查，不采用索引下界。小夹具远低于 256，确保比对走正常准入路径。
        for (long cell = 0; cell < 28; cell++) {
            long from = Math.max(0, cell * 64 - 192), to = (cell + 1) * 64 + 192;
            var expected = new TreeSet<ChunkKey>(Comparator.comparingInt(ChunkKey::x).thenComparingInt(ChunkKey::z));
            for (var station : all) {
                long arc = station.globalSQ8() / 256;
                if (arc < from || arc > to) continue;
                int x = (int) (station.point().xQ8() / 256);
                int z = (int) (station.point().zQ8() / 256);
                expected.addAll(Rasterizer.owners(dimension, new Bounds(x - 16, 0, z - 16, x + 17, 1, z + 17)));
            }
            // 旧准入用旋转后的足迹外包络推算弧长余量；站点即使在窗口外也可以入选。
            long reach = Math.max(Math.max(Math.abs(bounds.minX()), Math.abs(bounds.maxXExclusive())),
                    Math.max(Math.abs(bounds.minZ()), Math.abs(bounds.maxZExclusive())));
            assertTrue(expected.size() + footprint.size() <= 256, "夹具不能误入预算分支");
            if (640 + reach >= from - 64 && 640 - reach <= to + 64) expected.addAll(footprint);
            assertEquals(List.copyOf(expected), lookup.forCell(new CellKey(H, dimension, cell)), "cell=" + cell);
        }
        assertFalse(lookup.forCell(new CellKey(H, dimension, 10)).isEmpty());
        assertTrue(lookup.forCell(new CellKey(H, dimension, 27)).isEmpty());
    }
    @Test void rotatedFortReadDomainIncludesTheActualRasterGuardAndExternalApron(){
        var frame=new Frame(new Point2q(52736,243968),247565951,1044812234,87,false);
        var site=new SiteRecord(new SiteId("fixture",SiteKind.FORT,0),0,frame,
                new Bounds(177,54,924,235,95,982),SiteState.PLANNED,Optional.empty(),Optional.empty());
        var start=new Boundary(0,frame.center(),87,H);
        var end=new Boundary(1,new Point2q(269*256L,1202*256L),87,H);
        var geometry=new SegmentGeometry(new SegmentKey(H,"minecraft:overworld",0),
                List.of(start.point(),end.point()),List.of(0L,256L*256),List.of(),Optional.empty(),start,end,0,0,H);
        var stations=new StationTable(List.of(new Station(0,start.point(),87,0),new Station(256L*256,end.point(),87,0)),List.of(),H);
        var plan=new SegmentPlan(geometry,new PrefixSummary(0,0,Optional.empty(),H),stations,List.of(site),H);
        var owners=new HashSet<>(new CoveragePlanner().realizationOwners(new CellKey(H,"minecraft:overworld",0),
                new PlanWindow(List.of(plan))));
        var actual=Rasterizer.worldBounds(frame,new Bounds(-24,-33,-24,24,8,24));
        var apron=new Bounds(actual.minX()-1,actual.minY(),actual.minZ()-1,
                actual.maxXExclusive()+1,actual.maxYExclusive(),actual.maxZExclusive()+1);
        assertTrue(owners.containsAll(Rasterizer.owners("minecraft:overworld",apron)),
                "all potential exit proof columns must be captured before realization");
        assertTrue(owners.contains(new ChunkKey("minecraft:overworld",10,59)),
                "retained seed17 witness: x=175 falls in owner10, not the old owner11 floor");
        assertTrue(owners.size()<=256,"the existing finite capture owner budget is not increased");
    }
    @Test void canonicalCoverageIncludesLowerGuardUpperSentinelAndNegativePages() {
        var stations=new StationTable(List.of(new Station(0,new Point2q(-256,0),-20,0),
                new Station(64L*256,new Point2q(63L*256,0),-20,0)),List.of(),H);
        var boundary=new Boundary(0,new Point2q(-256,0),-20,H);
        var geometry=new SegmentGeometry(new SegmentKey(H,"minecraft:overworld",0),
                stations.stations().stream().map(Station::point).toList(),List.of(0L,64L*256),List.of(),Optional.empty(),boundary,boundary,0,0,H);
        var plan=new SegmentPlan(geometry,new PrefixSummary(0,0,Optional.empty(),H),stations,List.of(),H);
        var window=new PlanWindow(List.of(plan));var compiler=new CoveragePlanner();var key=new ChunkKey("minecraft:overworld",-1,0);
        var c=compiler.forChunk(key,window,new DimensionBounds(-64,8192,29_999_000));
        assertEquals(-55,c.readBounds().minY());assertEquals(-12,c.readBounds().maxYExclusive());
        assertEquals(List.of(-128),c.tileBases());
        assertEquals(c,compiler.forChunk(key,new PlanWindow(List.of(plan,plan)),new DimensionBounds(-64,8192,29_999_000)));
    }

    @Test void triggerDomainUsesTheSameOwnerFunctionAsDurableCapture(){
        var window=window(128);
        var planner=new CoveragePlanner();
        var potentialOwners=new TreeSet<>(Comparator.comparingInt(ChunkKey::x).thenComparingInt(ChunkKey::z));
        for(long cell=0;cell<=2;cell++) {
            var key=new CellKey(H,"minecraft:overworld",cell);
            for(var owner:planner.realizationOwners(key,window)) {
                potentialOwners.add(owner);
                assertTrue(planner.cellsForChunk(owner,window).contains(key),
                        "every captured station/site owner remains dispatchable: "+owner+" cell="+cell);
            }
        }
        for(var owner:potentialOwners) {
            for(var cell:planner.cellsForChunk(owner,window))
                assertTrue(planner.realizationOwners(cell,window).contains(owner),
                        "dispatch must be a subset of durable capture owners");
        }
        var fringe=new ChunkKey("minecraft:overworld",2,6);
        assertTrue(planner.cellsForChunk(fringe,window).isEmpty(),
                "the old lateral-halo fringe is explicitly a non-owner after A+C");
    }

    @Test void everyTemplateWaterGateAndExitEnvelopeOwnerRemainsDispatchableInFiveOrientations() {
        var templates=local.plaincraft.greatwall.component.S1TemplateSet.create(0);
        for(int[] direction:List.of(new int[]{1<<30,0},new int[]{0,1<<30},
                new int[]{-1<<30,0},new int[]{759250125,759250125},
                new int[]{247565951,1044812234})) {
            for(var entry:templates.entrySet()) {
                if(entry.getKey()==SiteKind.WATER_GATE)continue;
                var base=window(256).plans().getFirst();
                long s=128L*256;
                var frame=new Frame(new Point2q(s,0),direction[0],direction[1],84,false);
                var site=new SiteRecord(new SiteId("fixture",entry.getKey(),0),s,frame,
                        new Bounds(0,49,-64,256,92,64),SiteState.PLANNED,Optional.empty(),Optional.empty());
                var input=new ComponentInput(site,List.of(),Map.of(),new DecaySample(DecayState.INTACT,0,20),
                        PaletteFamily.STONE,false,List.of(),List.of());
                var actual=Rasterizer.worldBounds(frame,entry.getValue().localBounds(input));
                var plan=new SegmentPlan(base.geometry(),base.prefix(),base.stations(),List.of(site),H);
                var plans=new PlanWindow(List.of(plan));
                var planner=new CoveragePlanner();
                var cell=new CellKey(H,"minecraft:overworld",2);
                for(var owner:Rasterizer.owners("minecraft:overworld",actual)) {
                    assertTrue(planner.realizationOwners(cell,plans).contains(owner),
                            entry.getKey()+" potential write owner is captured: "+owner);
                    assertTrue(planner.cellsForChunk(owner,plans).contains(cell),
                            entry.getKey()+" potential write owner is dispatched: "+owner);
                }
            }
        }
    }

    @Test void dynamicWaterGateAndBothExitDirectionsAreCoveredWithoutSyntheticPlannedSites() {
        var templates=local.plaincraft.greatwall.component.S1TemplateSet.create(0);
        for(int[] direction:List.of(new int[]{1<<30,0},new int[]{0,1<<30},
                new int[]{-1<<30,0},new int[]{759250125,759250125},
                new int[]{247565951,1044812234})) {
            var stations=new ArrayList<Station>();
            for(int s=0;s<=256;s+=4)stations.add(new Station(s*256L,
                    new Point2q(local.plaincraft.greatwall.geometry.FixedMath.mulDiv(s*256L,direction[0],1L<<30),
                            local.plaincraft.greatwall.geometry.FixedMath.mulDiv(s*256L,direction[1],1L<<30)),84,0));
            var water=new WaterEvidence(new ArcInterval(104*256L,152*256L),WaterClass.NARROW,
                    48*256L,48*256L,66,List.of(),List.of(),H);
            var start=new Boundary(0,stations.getFirst().point(),84,H);
            var end=new Boundary(1,stations.getLast().point(),84,H);
            var geometry=new SegmentGeometry(new SegmentKey(H,"minecraft:overworld",0),
                    List.of(start.point(),end.point()),List.of(0L,256*256L),List.of(water),
                    Optional.of(new Terminal(0,256*256L,TerminalKind.WORLD_LIMIT)),start,end,0,0,H);
            var plans=new PlanWindow(List.of(new SegmentPlan(geometry,new PrefixSummary(0,0,Optional.empty(),H),
                    new StationTable(stations,List.of(),H),List.of(),H)));
            var planner=new CoveragePlanner();
            var cell=new CellKey(H,"minecraft:overworld",2);
            for(SiteKind kind:List.of(SiteKind.WATER_GATE,SiteKind.END_CAP))for(boolean reverse:List.of(false,true)) {
                var frame=new Frame(stations.get(32).point(),reverse?-direction[0]:direction[0],
                        reverse?-direction[1]:direction[1],84,false);
                var site=new SiteRecord(new SiteId("fixture",kind,0),128*256L,frame,
                        new Bounds(-256,49,-256,256,92,256),SiteState.PLANNED,Optional.empty(),Optional.empty());
                var input=new ComponentInput(site,stations,Map.of(),new DecaySample(DecayState.INTACT,0,20),
                        PaletteFamily.STONE,false,kind==SiteKind.WATER_GATE?List.of(water):List.of(),List.of());
                var local=templates.get(kind).localBounds(input);
                var envelope=Rasterizer.worldBounds(frame,local);
                var writes=new HashSet<ChunkKey>();
                for(int x=envelope.minX();x<envelope.maxXExclusive();x++)
                    for(int z=envelope.minZ();z<envelope.maxZExclusive();z++) {
                        var p=Rasterizer.localCell(frame,new Point3i(x,84,z));
                        if(p.x()>=local.minX()&&p.x()<local.maxXExclusive()
                                &&p.z()>=local.minZ()&&p.z()<local.maxZExclusive())
                            writes.add(new ChunkKey("minecraft:overworld",Math.floorDiv(x,16),Math.floorDiv(z,16)));
                    }
                assertFalse(writes.isEmpty(),"the full inverse-rasterized template domain is exercised");
                for(var owner:writes) {
                    assertTrue(planner.realizationOwners(cell,plans).contains(owner),kind+" captured "+owner);
                    assertTrue(planner.cellsForChunk(owner,plans).contains(cell),kind+" dispatched "+owner);
                }
            }
        }
    }

    /** 站点只要进入本单元的实现窗口，其足迹区块就应进入覆盖集合，并维持既定区块预算。 */
    @Test void aSiteRealizedPastTheCellWindowStillOwnsItsFootprintChunks(){
        var templates=local.plaincraft.greatwall.component.S1TemplateSet.create(0);
        // 本单元覆盖窗口为 [-192,256] 格，实现窗口延伸至 320 格，使用 300 格站点验证外侧足迹覆盖。
        long centre=300L*256;
        var base=window(1024).plans().getFirst();
        var frame=new Frame(new Point2q(centre,0),1<<30,0,84,false);
        var site=new SiteRecord(new SiteId("fixture",SiteKind.FORT,0),centre,frame,
                new Bounds(0,49,-64,320,92,64),SiteState.PLANNED,Optional.empty(),Optional.empty());
        var input=new ComponentInput(site,List.of(),Map.of(),new DecaySample(DecayState.INTACT,0,20),
                PaletteFamily.STONE,false,List.of(),List.of());
        var envelope=Rasterizer.worldBounds(frame,templates.get(SiteKind.FORT).localBounds(input));
        var plans=new PlanWindow(List.of(new SegmentPlan(base.geometry(),base.prefix(),base.stations(),
                List.of(site),H)));
        var owners=new HashSet<>(new CoveragePlanner().realizationOwners(
                new CellKey(H,"minecraft:overworld",0),plans));
        assertTrue(owners.containsAll(Rasterizer.owners("minecraft:overworld",envelope)),
                "中心在 owner 窗口外、足迹入窗的站点必须带来它的足迹 chunk（否则组件静默掉洞）");
        assertTrue(owners.size()<=256,"owner 预算不被提高");
    }

    private static PlanWindow window(int length) {
        var stations=new ArrayList<Station>();
        for(int x=0;x<=length;x+=4) stations.add(new Station(x*256L,new Point2q(x*256L,0),84,0));
        var start=new Boundary(0,new Point2q(0,0),84,H);
        var end=new Boundary(1,new Point2q(length*256L,0),84,H);
        var geometry=new SegmentGeometry(new SegmentKey(H,"minecraft:overworld",0),
                List.of(start.point(),end.point()),List.of(0L,length*256L),List.of(),
                Optional.of(new Terminal(0,length*256L,TerminalKind.WORLD_LIMIT)),start,end,0,0,H);
        var fort=new SiteRecord(new SiteId("fixture",SiteKind.FORT,0),0,
                new Frame(new Point2q(0,0),1<<30,0,84,false),
                new Bounds(-24,49,-24,24,92,24),SiteState.PLANNED,Optional.empty(),Optional.empty());
        return new PlanWindow(List.of(new SegmentPlan(geometry,
                new PrefixSummary(0,0,Optional.empty(),H),
                new StationTable(stations,List.of(),H),List.of(fort),H)));
    }
}
