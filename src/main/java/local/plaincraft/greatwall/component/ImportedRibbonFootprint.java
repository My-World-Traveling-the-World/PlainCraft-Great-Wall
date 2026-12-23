package local.plaincraft.greatwall.component;

import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.geometry.FixedMath;
import local.plaincraft.greatwall.model.WallTypes.*;

/** 预检和正式墙体共用投影足迹，转角外沿也必须取得真实地形列。 */
public final class ImportedRibbonFootprint {
    @FunctionalInterface
    public interface ColumnConsumer {
        void accept(int x, int z, WallSection.ColumnContract contract);
    }

    private final List<Station> stations;
    private final List<Bounds> buildings;
    private final ImportedRibbonProjection projection;

    public ImportedRibbonFootprint(List<Station> stations, List<SiteRecord> sites) {
        this(stations, sites, new ImportedRibbonProjection(stations, sites));
    }

    public ImportedRibbonFootprint(List<Station> stations, List<SiteRecord> sites, ImportedRibbonProjection projection) {
        this.stations = stations;
        this.buildings = sites.stream().filter(site -> site.state() == SiteState.PLANNED)
                .map(ImportedSiteGeometry::bounds).toList();
        this.projection = projection;
    }

    /** 同一六十四格单元的扫描框，同时覆盖段内站点和两端插值站。 */
    public Bounds bounds(long from, long to) {
        var candidates = new ArrayList<Station>();
        candidates.add(ImportedRibbonSection.at(stations, from));
        candidates.add(ImportedRibbonSection.at(stations, to));
        for (var station : stations)
            if (station.globalSQ8() > from && station.globalSQ8() < to) candidates.add(station);
        int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        int y0 = Integer.MAX_VALUE, y1 = Integer.MIN_VALUE;
        for (var station : candidates) {
            int x = FixedMath.floorBlock(station.point().xQ8());
            int z = FixedMath.floorBlock(station.point().zQ8());
            x0 = Math.min(x0, x - 8); x1 = Math.max(x1, x + 9);
            z0 = Math.min(z0, z - 8); z1 = Math.max(z1, z + 9);
            y0 = Math.min(y0, station.walkY() - 15); y1 = Math.max(y1, station.walkY() + 3);
        }
        return new Bounds(x0, y0, z0, x1, y1, z1);
    }

    /** 返回普通墙拥有的列，楼体内部及门洞继续交给完整模板。 */
    public WallSection.ColumnContract contract(int x, int z, long from, long to) {
        var contract = projection.contract(x, z);
        if (contract == null || contract.globalSQ8() < from || contract.globalSQ8() >= to
                || contract.lateralCell() < -5 || contract.lateralCell() > 5) return null;
        for (var building : buildings)
            if (x >= building.minX() && x < building.maxXExclusive()
                    && z >= building.minZ() && z < building.maxZExclusive()) return null;
        return contract;
    }

    /** 只枚举可能实际编译的列，不能用更窄的墙心方形替代转角投影。 */
    public void forEach(long from, long to, ColumnConsumer consumer) {
        var bounds = bounds(from, to);
        for (int z = bounds.minZ(); z < bounds.maxZExclusive(); z++)
            for (int x = bounds.minX(); x < bounds.maxXExclusive(); x++) {
                var contract = contract(x, z, from, to);
                if (contract != null) consumer.accept(x, z, contract);
            }
    }
}
