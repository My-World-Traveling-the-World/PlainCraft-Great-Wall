package local.plaincraft.greatwall.component;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import local.plaincraft.greatwall.decay.DecayField;
import local.plaincraft.greatwall.decay.PaletteBinding;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.geometry.Projection;
import local.plaincraft.greatwall.geometry.Rasterizer;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.diagnostics.CompiledAllocation;

/** 在断点一侧连接完整地面出口的渐缩收口构件。 */
public final class EndCap implements ComponentTemplate {
    private static final Bounds ENVELOPE=new Bounds(-30,-33,-15,30,3,15);
    /** 海端以陆侧平台为定位点；复合坡道的上平台在模板局部 x=-28。 */
    public static final int SHORE_LANDING = 28;
    /** 坡道连同入口邻列的两向占地，限制在原收口取证范围内。 */
    public static final Bounds SHORE_BOUNDS = new Bounds(-23, -33, -14, 23, 3, 14);
    private final DecayField decay;
    private final PaletteBinding palette;
    public EndCap(DecayField decay,PaletteBinding palette) {this.decay=Objects.requireNonNull(decay);this.palette=Objects.requireNonNull(palette);}
    /** 供双向及各复合坡道朝向共用的潜在占地范围。 */
    public static Bounds potentialLocalBounds() { return ENVELOPE; }
    @Override public Bounds localBounds(ComponentInput input) {Objects.requireNonNull(input);return ENVELOPE;}
    /** 各退让候选都从不可变站带重新取得位置和高程，反向收口同样适用。 */
    public static List<SiteRecord> candidates(SiteRecord site,List<Station> stations) {
        if(stations.size()<2)throw new IllegalArgumentException("cap needs station ribbon");
        Station[] original=edge(stations,site.globalSQ8());
        // 断点超出站带时返回空候选，由调用方保留平直墙端。
        if(original==null)return List.of();
        long dx=original[1].point().xQ8()-original[0].point().xQ8();
        long dz=original[1].point().zQ8()-original[0].point().zQ8();
        int direction=dx*site.frame().txQ30()+dz*site.frame().tzQ30()>=0?1:-1;
        var result=new java.util.ArrayList<SiteRecord>();
        for(int retreat=0;retreat<=128;retreat+=4) {
            long s=site.globalSQ8()-direction*retreat*256L;
            if(s<stations.getFirst().globalSQ8()||s>stations.getLast().globalSQ8())break;
            Station[] pair=edge(stations,s);
            if(pair==null)continue;
            var a=pair[0];var b=pair[1];
            long length=b.globalSQ8()-a.globalSQ8(),offset=s-a.globalSQ8();
            dx=b.point().xQ8()-a.point().xQ8();dz=b.point().zQ8()-a.point().zQ8();
            var point=new Point2q(a.point().xQ8()+FixedMath.mulDiv(dx,offset,length),a.point().zQ8()+FixedMath.mulDiv(dz,offset,length));
            int w=a.walkY()+(int)FixedMath.roundDiv((long)(b.walkY()-a.walkY())*offset,length);
            double norm=StrictMath.hypot(dx,dz);
            var frame=new Frame(point,direction*(int)StrictMath.round(dx*(1L<<30)/norm),
                    direction*(int)StrictMath.round(dz*(1L<<30)/norm),w,site.frame().mirror());
            Bounds bounds=Rasterizer.worldBounds(frame,ENVELOPE);
            result.add(new SiteRecord(site.id(),s,frame,bounds,site.state(),site.absorbedBy(),site.reason()));
        }
        return List.copyOf(result);
    }
    private static Station[] edge(List<Station> stations,long s) {
        if (s < stations.getFirst().globalSQ8() || s > stations.getLast().globalSQ8()) return null;
        // 找到首个不小于 s 的后站。恰落在转角时仍沿用前一段的方向。
        int left = 1, right = stations.size() - 1;
        while (left < right) {
            int mid = (left + right) >>> 1;
            if (stations.get(mid).globalSQ8() < s) left = mid + 1;
            else right = mid;
        }
        return new Station[]{stations.get(left - 1), stations.get(left)};
    }
    @Override public ComponentVoxels compile(ComponentInput input) {
        ComponentVoxels last=null;
        for(var candidate:candidates(input.site(),input.stations())) {
            var current=ComponentComposer.frame(input,candidate.frame(),candidate.globalSQ8());
            try {
                last=compileAt(current);
                if(!last.voxels().isEmpty()) return last;
            } catch(WallFailure failure) {
                if(failure.code()!=FailureCode.OWNERSHIP_CONFLICT) throw failure;
            }
        }
        return last==null?ComponentAssembly.empty(input.site().id(),input.site().bounds()):
                ComponentAssembly.empty(input.site().id(),last.bounds());
    }
    /** 编译一个已选退让位置，候选结果的发布由实现规划器负责。 */
    public ComponentVoxels compileAt(ComponentInput current) {
        return compileAt(current,result->true);
    }
    /** 在当前退让位置依次检查四种组合朝向，并应用传入的准入条件。 */
    public ComponentVoxels compileAt(ComponentInput current,Predicate<ComponentVoxels> admissible) {
        Objects.requireNonNull(admissible);
        for(int candidate=0;candidate<4;candidate++)try {
            int variant=candidate;
            var result=CompiledAllocation.component(()->compileVariant(current,variant));
            if(!result.voxels().isEmpty()&&admissible.test(result))return result;
            CompiledAllocation.discard(CompiledAllocation.bytes(result));
        }catch(WallFailure e){if(e.code()!=FailureCode.OWNERSHIP_CONFLICT)throw e;}
        return ComponentAssembly.empty(current.site().id(),Rasterizer.worldBounds(current.site().frame(),ENVELOPE));
    }

    /** 入海部分由配套墙沿原曲线施工。收口只在陆侧接梯，允许左右换侧，梯脚永远朝岸。 */
    public ComponentVoxels shoreAccess(ComponentInput input) {
        var ribbon = new ImportedRibbonProjection(input.stations(), List.of());
        var ramp = new Ramp(decay, palette);
        for (int side = 0; side < 4; side++) {
            var f = rampFrame(bodyFrame(input.site().frame(), side), side);
            // 实物墙横断面为 [-5,5]。局部正向的平台从第四格开始，往外移一格恰好在垛口开门。
            boolean reverse = ((input.site().id().ordinal() & 1L) != 0) ^ (side >= 2);
            int outset = f.mirror() == reverse ? (f.mirror() ? -256 : 256) : 0;
            var center = Projection.local(f, SHORE_LANDING * 256L, outset);
            var frame = new Frame(center, f.txQ30(), f.tzQ30(), f.walkY(), f.mirror());
            var candidate = ComponentComposer.frame(input, frame, input.site().globalSQ8());
            try {
                var access = CompiledAllocation.component(() -> ramp.compileInFrame(candidate));
                if (joinsWalkway(access, ribbon)) return access;
                CompiledAllocation.discard(CompiledAllocation.bytes(access));
            } catch (WallFailure failure) {
                if (failure.code() != FailureCode.OWNERSHIP_CONFLICT) throw failure;
            }
        }
        return ComponentAssembly.empty(input.site().id(), input.site().bounds());
    }

    private static boolean joinsWalkway(ComponentVoxels access, ImportedRibbonProjection ribbon) {
        boolean joined = false;
        for (var voxel : access.voxels()) {
            if (voxel.part() == Part.FOUNDATION) continue;
            var p = voxel.pos();
            var contract = ribbon.contract(p.x(), p.z());
            if (contract == null || Math.abs(contract.lateralCell()) > PairedWallProfile.HALF) continue;
            // 入口可以把外沿一列垛口改成接坡踏面；内侧九格马道不可切低。
            int step = Math.abs(contract.lateralCell()) == PairedWallProfile.HALF ? 1 : 0;
            if (voxel.kind() == IntentKind.OWNED_VOID && p.y() < contract.walkY() - step) return false;
            if (voxel.walkable()) {
                if (Math.abs(p.y() + 1 - contract.walkY()) > step) return false;
                joined = true;
            }
        }
        return joined;
    }
    static Frame bodyFrame(Frame f, int candidate) {
        return new Frame(f.center(), f.txQ30(), f.tzQ30(), f.walkY(), f.mirror() ^ (candidate % 2 == 1));
    }
    static Frame rampFrame(Frame body, int candidate) {
        if (candidate < 2) return body;
        return new Frame(body.center(), -body.txQ30(), -body.tzQ30(), body.walkY(), !body.mirror());
    }
    private ComponentVoxels compileVariant(ComponentInput input,int candidate) {
                boolean positiveX=candidate>=2;
                var bodyFrame=bodyFrame(input.site().frame(),candidate);
                var current=ComponentComposer.frame(input,bodyFrame,input.site().globalSQ8());
                // 入口无效的组合最终必为空；先验证同一个出口，避免构造随后丢弃的整座收口。
                var rampFrame=rampFrame(bodyFrame,candidate);
                var rampInput=ComponentComposer.frame(current,rampFrame,current.site().globalSQ8());
                int lower=Ramp.ground(rampInput);
                if(lower==Integer.MIN_VALUE)return ComponentAssembly.empty(current.site().id(),Rasterizer.worldBounds(current.site().frame(),localBounds(current)));
                var a=new ComponentAssembly(current,localBounds(current),decay,palette);
                a.foundation(-30,-5,0,5,-20);
                for(int x=-30;x<0;x++) {
                    int height=x< -8?20:Math.max(2,(-x*20+7)/8);
                    a.box(x,-20,-5,x+1,-20+Math.min(12,height),5,Part.CORE,false);
                    if(height>12) a.box(x,-8,-4,x+1,-20+height,4,Part.CORE,false);
                }
                a.floor(-30,-3,-8,3,0,Part.FLOOR,"east");
                a.floor(-29,3,-26,5,0,Part.FLOOR,"north");
                a.route(new Point3i(-29,0,0),new Point3i(-9,0,0),new Point3i(-28,0,4));
                if(positiveX) {
                    a.foundation(-29,3,29,6,-1);
                    a.floor(-29,3,29,6,0,Part.FLOOR,"east");
                    a.route(new Point3i(-28,0,3),new Point3i(28,0,4));
                }
                var ramp=new Ramp(decay,palette).compileBetween(rampInput,lower,rampFrame.walkY());
                var body=a.finish();
                var result=ComponentComposer.merge(current,List.of(body,ramp));
                boolean functional=current.decay().state()==DecayState.INTACT||current.decay().state()==DecayState.PARTIAL;
                if(!result.voxels().isEmpty()&&functional) {
                    if(body.requiredRoutes().isEmpty()||ramp.requiredRoutes().isEmpty()
                            ||!new local.plaincraft.greatwall.decay.SupportGraph().reachable(result,
                                    body.requiredRoutes().getFirst().getFirst(),ramp.requiredRoutes().getFirst().getFirst()))
                        return ComponentAssembly.empty(current.site().id(),result.bounds());
                }
                return result;
    }
}
