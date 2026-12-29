package local.plaincraft.greatwall.component;

import java.util.List;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 正常世界只编译实物楼体；接引墙由冻结站表统一施工，不能再叠一份展台直墙。 */
public final class ImportedBuildingTemplate implements ExactFootprintTemplate {
    private final long seed;
    private final int version;

    public ImportedBuildingTemplate(long seed, int version) {
        this.seed = seed;
        this.version = version;
    }

    @Override public Bounds localBounds(ComponentInput input) {
        var b = worldBounds(input);
        var frame = input.site().frame();
        int x = local.plaincraft.greatwall.geometry.FixedMath.floorBlock(frame.center().xQ8());
        int z = local.plaincraft.greatwall.geometry.FixedMath.floorBlock(frame.center().zQ8());
        int radius = Math.max(Math.max(x - b.minX(), b.maxXExclusive() - x), Math.max(z - b.minZ(), b.maxZExclusive() - z));
        return new Bounds(-radius, b.minY() - frame.walkY(), -radius, radius + 1, b.maxYExclusive() - frame.walkY(), radius + 1);
    }

    @Override public Bounds worldBounds(ComponentInput input) { return ImportedSiteGeometry.bounds(input.site()); }

    @Override public ComponentVoxels compile(ComponentInput input) {
        return compile(input, List.of());
    }

    public ComponentVoxels compile(ComponentInput input, boolean grounded) {
        if (!grounded || !ImportedGateAccess.hasStairs(input.site(), version)) return compile(input);
        var evidence = input.entranceEvidence();
        var stairs = ImportedGateAccess.survey(input.site(), input.stations(), List.of(input.site()),
                version, evidence.bounds(), evidence.columns()::get);
        if (!stairs.missing().isEmpty())
            throw new WallFailure(FailureCode.T0_MISSING, "登城梯缺列 " + stairs.missing().getFirst());
        return compile(input, stairs.treads());
    }

    public ComponentVoxels compile(ComponentInput input, List<ImportedGateAccess.Tread> treads) {
        var layout = ImportedSiteGeometry.layout(input.site());
        var evidence = input.entranceEvidence();
        if (evidence.source() != GroundEntranceContract.Source.DURABLE_T0) {
            throw new IllegalArgumentException("正式建筑必须使用已冻结的施工前地表");
        }
        boolean landmarks = WallRecipeRules.hasLandmarks(version);
        var body = layout.asset() == ImportedWallTemplate.Asset.GATE
                ? ImportedGateBody.compileInternal(input.site().id(), layout.feet(), layout.rotation(), seed,
                        evidence.bounds(), evidence.columns()::get, treads, landmarks)
                : ImportedTowerBody.compile(layout.asset(), input.site().id(), layout.localAnchor(), layout.feet(),
                        layout.rotation(), seed, evidence.bounds(), evidence.columns()::get,
                        AuthoredStair.attached(input.site()) ? List.of() : treads, landmarks);
        if (AuthoredStair.attached(input.site())) body = AuthoredStair.attach(body, layout, evidence, treads, landmarks);
        return ImportedBuildingGameplay.attach(body, landmarks ? BuildingLandmarks.of(input.site()) : null);
    }
}
