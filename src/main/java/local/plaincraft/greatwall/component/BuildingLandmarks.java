package local.plaincraft.greatwall.component;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.Direction;

/** 到访区、驻军脚点和朝向共用楼体的整数变换。配置坐标以各自原始模板为准。 */
public record BuildingLandmarks(List<Zone> zones, List<Post> posts) {
    public record Zone(String name, Bounds bounds) {}
    public record Post(SpawnSlot slot, Direction facing) {}
    private record LocalPost(int[] feet, String kind, String facing) {}
    private record Template(List<int[]> areas, List<LocalPost> posts) {}
    public static final String SITES_V9 = "/data/plaincraft_great_wall/wall_templates/sites_v9.json";
    private static final Map<String, Template> TEMPLATES = read();

    private static Map<String, Template> read() {
        var sites = new HashMap<>(load("/data/plaincraft_great_wall/wall_templates/sites.json"));
        sites.putAll(load(SITES_V9));
        return Map.copyOf(sites);
    }

    private static Map<String, Template> load(String resource) {
        try (var stream = BuildingLandmarks.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IOException("缺少楼体到访区及驻军配置");
            var reader = new InputStreamReader(stream, StandardCharsets.UTF_8);
            var type = new TypeToken<Map<String, Template>>() {};
            return Map.copyOf(new Gson().fromJson(reader, type));
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取长城楼体配置", ex);
        }
    }

    public static Set<String> names() { return TEMPLATES.keySet(); }

    public static BuildingLandmarks of(SiteRecord site) {
        var layout = ImportedSiteGeometry.layout(site);
        var zones = new ArrayList<Zone>();
        var posts = new ArrayList<Post>();
        add(site.id(), layout, layout.asset().name().toLowerCase(Locale.ROOT), zones, posts);
        // 附属马道单独到访，驻军编号接续同一烽火台，避免共用同一份出生凭据。
        if (AuthoredStair.attached(site)) add(site.id(), layout, "stair2", zones, posts);
        return new BuildingLandmarks(List.copyOf(zones), List.copyOf(posts));
    }

    private static void add(SiteId site, ImportedWallLayout layout, String name, List<Zone> zones, List<Post> posts) {
        var template = TEMPLATES.get(name);
        boolean stair = name.equals("stair2");
        for (var area : template.areas()) {
            var a = place(layout, area, 0, stair);
            var b = place(layout, area, 3, stair);
            // 模板中的两个角均含端点，旋转后再转成施工使用的左闭右开区间。
            zones.add(new Zone(name, new Bounds(Math.min(a.x(), b.x()), a.y(), Math.min(a.z(), b.z()),
                    Math.max(a.x(), b.x()) + 1, b.y() + 1, Math.max(a.z(), b.z()) + 1)));
        }
        for (var post : template.posts()) {
            var feet = place(layout, post.feet(), 0, stair);
            var facing = Direction.valueOf(post.facing().toUpperCase(Locale.ROOT));
            var slot = new SpawnSlot(site, posts.size(), feet, "minecraft:" + post.kind());
            posts.add(new Post(slot, layout.rotation().rotate(stair ? facing.getOpposite() : facing)));
        }
    }

    private static Point3i place(ImportedWallLayout layout, int[] xyz, int offset, boolean stair) {
        int x = xyz[offset], y = xyz[offset + 1], z = xyz[offset + 2];
        return layout.place(stair ? AuthoredStair.local(x, y, z) : new Point3i(x, y, z));
    }
}
