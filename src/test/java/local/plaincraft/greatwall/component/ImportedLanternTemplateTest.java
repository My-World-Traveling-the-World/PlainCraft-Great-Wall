package local.plaincraft.greatwall.component;

import java.io.BufferedReader;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.model.WallTypes.BlockEntityIntent;
import local.plaincraft.greatwall.model.WallTypes.Part;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ImportedLanternTemplateTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test void stairCarriesSwingingLanternAtTheRotatedBlockWithoutReusingTowerIds() {
        var stair = AuthoredStair.template(state -> state.getValue(LanternBlock.HANGING)
                ? new ImportedWallTemplate.Entity("swinginglanterns:lantern", "{}") : null).get();
        var asset = ImportedWallTemplate.Asset.BEACON;
        var site = new SiteId("fixture", asset.kind(), 1);
        // CSV (29,4,11) 在楼体坐标系为 (14,4,-12)，相对西端口偏移 (14,-11,-17)。
        var positions = Map.of(Rotation.NONE, new Point3i(-2, 61, 14),
                Rotation.CLOCKWISE_90, new Point3i(1, 61, 45),
                Rotation.CLOCKWISE_180, new Point3i(-30, 61, 48),
                Rotation.COUNTERCLOCKWISE_90, new Point3i(-33, 61, 17));
        for (var rotation : Rotation.values()) {
            var layout = new ImportedWallLayout(asset, new Point3i(-16, 72, 31), rotation);
            var tower = ImportedTowerBody.compile(asset, site, layout.localAnchor(), layout.feet(), rotation, 1, null, null);
            var vanilla = AuthoredStair.attach(tower, layout, null, List.of(), true);
            var joined = stair.assemble(tower, layout, null, List.of(), true);
            assertEquals(tower.blockEntities(), vanilla.blockEntities());
            assertEquals(vanilla.voxels(), joined.voxels());
            assertEquals(3104, joined.voxels().stream().filter(v -> v.part() == Part.STAIR).count());
            var lamps = joined.voxels().stream().filter(v -> v.part() == Part.STAIR
                    && v.state().id().equals("minecraft:lantern")).toList();
            assertEquals(1, lamps.size());
            assertEquals(positions.get(rotation), lamps.getFirst().pos());
            assertEquals("true", lamps.getFirst().state().properties().get("hanging"));
            assertEquals("false", lamps.getFirst().state().properties().get("waterlogged"));
            var entities = joined.blockEntities();
            assertEquals(tower.blockEntities().size() + 1, entities.size());
            assertEquals(tower.blockEntities(), entities.subList(0, entities.size() - 1));
            // 楼体占 51 × 26 × 11 格，灯在马道内的固定偏移为 2610。
            assertEquals(new BlockEntityIntent(positions.get(rotation), "swinginglanterns:lantern", site, 17196,
                    Map.of(ImportedWallTemplate.DECORATION, "{}")), entities.getLast());
            assertNotEquals(vanilla.hash(), joined.hash());
        }
    }

    @Test void stairRejectsUnplannedEntitiesAndInvalidCellsBeforeAssembly() {
        assertThrows(IllegalArgumentException.class, () -> PairedWallProfile.parse("chest"));
        assertThrows(IllegalArgumentException.class, () -> PairedWallProfile.parse("air"));
        for (var row : List.of("0,0,0,chest", "0,0,0,air", "29,4,11,lantern[hanging=true,hanging=false]",
                "29,4,12,stone", "32,0,0,stone", "0,0,0,stone\n0,0,0,stone_bricks")) {
            var reader = new BufferedReader(new StringReader(row));
            assertThrows(IllegalArgumentException.class, () -> AuthoredStair.read(reader,
                    state -> fail("无效模板格不得交给灯笼工厂: " + state)), row);
        }
    }

    @Test void stairReportsFactoryFailureAndCachesOnlyACompleteRetry() {
        var calls = new AtomicInteger();
        var failure = new IllegalStateException("不兼容的灯笼实体工厂");
        var template = AuthoredStair.template(state -> {
            if (calls.incrementAndGet() == 1) throw failure;
            return ImportedWallTemplate.runtimeLanternEntity(state);
        });
        var error = assertThrows(IllegalStateException.class, template::get);
        assertSame(failure, error.getCause());
        assertTrue(error.getMessage().contains("stair2.csv"));
        assertSame(template.get(), template.get());
        assertEquals(2, calls.get());
    }

    @Test void fourRealTemplateCellsAcceptRuntimeLanternEntitiesWithoutChangingLayout() {
        var sites = Map.of("chenghai_tower", 208111, "enemy_tower", 38592, "beacon", 10939, "gate", 29207);
        var runtimeEntity = new ImportedWallTemplate.Entity("test:swinging_lantern", "{}");
        for (var site : sites.entrySet()) {
            // 离线只替换整合包的实体工厂，模板和原版状态仍走生产读取链。
            var added = ImportedWallTemplate.read(site.getKey(), state -> state.getValue(LanternBlock.HANGING)
                    ? runtimeEntity : null);
            var cell = added.cells().stream().filter(c -> c.localId() == site.getValue()).findFirst().orElseThrow();
            assertEquals("minecraft:lantern", added.state(cell, Rotation.NONE).id());
            assertEquals("true", added.state(cell, Rotation.CLOCKWISE_90).properties().get("hanging"));
            assertEquals(runtimeEntity, cell.entity());
            var vanilla = ImportedWallTemplate.read(site.getKey(), state -> null);
            assertEquals(vanilla.cells().size(), added.cells().size());
            assertNull(vanilla.cells().stream().filter(c -> c.localId() == site.getValue()).findFirst().orElseThrow().entity());
        }
    }
}
