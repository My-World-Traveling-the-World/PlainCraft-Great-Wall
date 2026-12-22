package local.plaincraft.greatwall.component;

import java.util.Objects;
import local.plaincraft.greatwall.decay.DecayField;
import local.plaincraft.greatwall.decay.PaletteBinding;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 四十八格见方的基础堡垒模板，包含地基、环道、穿行通道和内部楼梯。 */
public final class FortPlaceholder implements ComponentTemplate {
    private final DecayField decay;
    private final PaletteBinding palette;
    public FortPlaceholder(DecayField decay,PaletteBinding palette){this.decay=Objects.requireNonNull(decay);this.palette=Objects.requireNonNull(palette);}
    @Override public Bounds localBounds(ComponentInput input){Objects.requireNonNull(input);return new Bounds(-24,-33,-24,24,8,24);}
    @Override public ComponentVoxels compile(ComponentInput input) {
        boolean root=input.site().id().ordinal()==0;
        if(root) input=new ComponentInput(input.site(),input.stations(),input.supports(),new DecaySample(DecayState.INTACT,0,20),
                input.family(),input.redSandstone(),input.waters(),input.materials(),input.entranceEvidence());
        var entrance=Ramp.entrance(input,-2,-24,2,24);
        int groundFeet=entrance.map(GroundEntranceContract.Certificate::lowerFeetY).orElse(Integer.MIN_VALUE);
        if(groundFeet==Integer.MIN_VALUE) {
            // 入口不可承托时返回空堡垒，调用方记录缺口并继续其他墙段。
            //
            //
            //
            if(root) {
                local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                        "[GreatWall:S1C] FORT0_DEGRADED site={} walkY={} reason=no-supported-entrance "
                                + "contractRejection={} entranceSource={} supports={}",
                        input.site().id(), input.site().frame().walkY(),
                        GroundEntranceContract.lastRejectionReason(),
                        input.entranceEvidence()==null?null:input.entranceEvidence().source(),
                        input.supports().size());
            }
            return ComponentAssembly.empty(input.site().id(),input.site().bounds());
        }
        // 记录根堡垒通过认证的马道、落脚高程及证据来源，供预检与施工对照。
        if(root) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.info(
                    "[GreatWall:S1C] FORT0_ENTRANCE_OK site={} walkY={} lowerFeetY={} entranceSource={} supports={}",
                    input.site().id(), input.site().frame().walkY(), groundFeet,
                    input.entranceEvidence()==null?null:input.entranceEvidence().source(),
                    input.supports().size());
        }
        int lower=groundFeet-input.site().frame().walkY(),height=-lower;
        int stairStart=Math.max(-19,10-height),stairEnd=stairStart+height;
        var a=new ComponentAssembly(input,localBounds(input),decay,palette);
        a.foundation(-24,-24,24,24,lower-1);
        a.floor(-24,-24,24,24,lower,Part.FLOOR,"north");
        // 院落地板与环墙楼梯分开组装，中央通道单独声明必需净空。
        var shell=new ComponentAssembly(input,localBounds(input),decay,palette);
        for(int z=-24;z<24;z++) for(int x=-24;x<24;x++) {
            if(x< -20 || x>=20 || z< -20 || z>=20) {
                shell.foundation(x,z,x+1,z+1,-1);
                shell.floor(x,z,x+1,z+1,0,Part.FLOOR,"north");
            }
        }
        // 环道下方只保留中央地面通道的院落净空。
        shell.floor(-2,-24,2,24,lower,Part.FLOOR,"north");
        shell.box(-2,lower,-24,2,lower+5,24,Part.AIR,true);
        for(int side:new int[]{-20,17}) {
            shell.foundation(side,stairStart-3,side+3,stairStart,lower-1);
            shell.floor(side,stairStart-3,side+3,stairStart,lower,Part.FLOOR,"north");
            for(int j=0;j<height;j++) {
                int feet=lower+j+1;
                shell.foundation(side,stairStart+j,side+3,stairStart+j+1,feet-1);
                shell.floor(side,stairStart+j,side+3,stairStart+j+1,feet,Part.STAIR,shell.facing(0,1));
            }
            int lo=side<0?-24:17,hi=side<0?-17:24;
            shell.foundation(lo,stairEnd,hi,stairEnd+3,-1);shell.floor(lo,stairEnd,hi,stairEnd+3,0,Part.FLOOR,"north");
            shell.route(new Point3i(side+1,lower,stairStart-2),new Point3i(side+1,0,stairEnd+1),new Point3i(side<0?-22:22,0,stairEnd+1));
        }
        shell.route(new Point3i(0,lower,-24),new Point3i(0,lower,23));
        var ground=a.finish();
        // 院落去掉整片空气意图，砌体净空由外围构件的明确通路声明。
        ground=ComponentAssembly.hashed(ground.id(),ground.bounds(),ground.voxels().stream()
                .filter(v->v.kind()!=IntentKind.OWNED_VOID).toList(),ground.blockEntities(),ground.spawnSlots(),ground.requiredRoutes());
        var result=ComponentComposer.merge(input,java.util.List.of(ground,shell.finish()));
        // 根堡垒整幅合成失败时保留退化日志，其余墙段继续由调用方处理。
        if(root && result.voxels().isEmpty()) {
            local.plaincraft.greatwall.GreatWallMod.LOGGER.warn(
                    "[GreatWall:S1C] FORT0_DEGRADED site={} walkY={} reason=footprint-not-supported; "
                            + "the wall continues without its root fort",
                    input.site().id(), input.site().frame().walkY());
        }
        return result;
    }
}
