package local.plaincraft.greatwall.generation;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.compat.road.WallRoadGuard;
import local.plaincraft.greatwall.component.ImportedWallLayout;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.model.WallRecipeRules;
import local.plaincraft.greatwall.model.WallTypes.IntentKind;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.VoxelIntent;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class ImportedShowcaseTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest @ValueSource(ints = {10, 11})
    void bothPostHouseFlightsDescendFromTheWallToTheCourtyard(int version) {
        var feet = new Point3i(-400, 88, 0);
        var layout = new ImportedWallLayout(Asset.POST_HOUSE, feet, Rotation.NONE);
        var plan = ImportedShowcase.compile(Asset.POST_HOUSE, feet, 42, version);
        var blocks = new HashMap<Point3i, VoxelIntent>();
        for (var v : plan.voxels()) {
            if (v.kind() == IntentKind.SOLID) assertNull(blocks.put(v.pos(), v));
        }
        // 每跑三列各下 28 个半格，再从侧门转入南侧横巷。
        for (int first : new int[]{1, 61}) {
            for (int x = first; x < first + 3; x++) {
                for (int z = 9; z <= 44; z++) {
                    int step = Math.clamp(z - 10, 0, 28);
                    int y = 14 - step / 2;
                    var floor = blocks.get(layout.place(new Point3i(x, y, z)));
                    assertNotNull(floor);
                    assertEquals(step % 2 == 1, floor.state().id().endsWith("_slab"));
                    for (int dy = 1; dy <= 2; dy++) {
                        assertFalse(blocks.containsKey(layout.place(new Point3i(x, y + dy, z))));
                    }
                }
            }
        }
        for (int x = 1; x < 64; x++) {
            assertTrue(blocks.containsKey(layout.place(new Point3i(x, 0, 42))));
            for (int y = 1; y <= 2; y++) {
                assertFalse(blocks.containsKey(layout.place(new Point3i(x, y, 42))));
            }
        }
    }

    @ParameterizedTest @EnumSource(value = Asset.class, names = {"POST_HOUSE", "CHENGHAI_TOWER", "BEACON"})
    void workstationsRetainEveryExistingExhibitVoxelAndItsClearance(Asset asset) {
        var feet = new Point3i(-400, -45, asset.ordinal() * 160);
        var previous = ImportedShowcase.compile(asset, feet, 42, WallRecipeRules.POST_HOUSE_STAIRS);
        var current = ImportedShowcase.compile(asset, feet, 42, WallRecipeRules.WORKSTATIONS);
        assertEquals(previous.bounds(), current.bounds());
        assertEquals(previous.requiredRoutes(), current.requiredRoutes());
        assertEquals(previous.blockEntities(), current.blockEntities());
        var writes = new HashMap<Point3i, VoxelIntent>();
        for (var voxel : current.voxels()) assertNull(writes.put(voxel.pos(), voxel));
        for (var voxel : previous.voxels()) assertEquals(voxel, writes.remove(voxel.pos()));
        var originalCount = asset.template(WallRecipeRules.POST_HOUSE_STAIRS).cells().size();
        var revised = asset.template(WallRecipeRules.WORKSTATIONS);
        assertEquals(revised.cells().size() - originalCount, writes.size());
        assertTrue(writes.values().stream().allMatch(voxel -> voxel.kind() == IntentKind.SOLID));
    }

    @ParameterizedTest @EnumSource(Asset.class)
    void eachExhibitWritesItsRealBuildingAndAttachedWalls(Asset asset) {
        var feet = new Point3i(-400, -45, asset.ordinal() * 160);
        var plot = ImportedShowcase.plot(asset, 0, 0);
        var previous = ImportedShowcase.compile(asset, feet, 42, asset == Asset.POST_HOUSE ? 9 : WallRecipeRules.LANTERNS_AND_BARRELS);
        var plan = ImportedShowcase.compile(asset, feet, 42, WallRecipeRules.POST_HOUSE);
        assertEquals(previous.bounds(), plan.bounds());
        assertEquals(previous.requiredRoutes(), plan.requiredRoutes());
        assertEquals(previous.blockEntities(), plan.blockEntities());
        var writes = new HashMap<Point3i, VoxelIntent>();
        for (int cursor = 0; cursor < plan.voxels().size();) {
            int next = ImportedShowcase.writeSlice(plan, cursor, v -> assertNull(writes.put(v.pos(), v)));
            assertTrue(next > cursor && next - cursor <= 4000, "一批必须前进且保留每 tick 上限");
            cursor = next;
        }
        // 用导出清单实数作独立判据；墙为每四列 678 个实物格，净空不计落块。
        int building = switch (asset) {
            case GATE -> 37522;
            case ENEMY_TOWER -> 19812;
            // 马道顶端打开三格宽入口，马道侧移除九格、烽火台侧移除六格。
            case BEACON -> 9253 + 3113 - 9 - 6;
            case CORNER_TOWER -> 9119;
            case CHENGHAI_TOWER -> 117425;
            case PASS -> 90400 + 11 * 19;
            case OUTPOST -> 10104;
            case WATER -> 16552;
            case BASTION -> 28892;
            case COAST -> 17156;
            case CAMP -> 27709;
            case LODGE -> 10261;
            case SIGNAL -> 5972;
            case POST_HOUSE -> 18805;
        };
        int arms = asset == Asset.CHENGHAI_TOWER || asset == Asset.COAST ? 1 : 2;
        int additions = asset.template(WallRecipeRules.POST_HOUSE).cells().size() - asset.template().cells().size();
        assertEquals(building + 678 * 6 * arms + additions, writes.size());
        for (var original : previous.voxels()) {
            if (original.kind() == IntentKind.SOLID) assertEquals(original, writes.get(original.pos()));
            else assertFalse(writes.containsKey(original.pos()), "新陈设占用了原展位净空");
        }
        assertTrue(writes.keySet().stream().allMatch(p -> p.x() >= plot.minX() && p.x() <= plot.maxX()
                && p.z() >= plot.minZ() && p.z() <= plot.maxZ()));
        if (asset == Asset.BEACON) {
            var layout = new ImportedWallLayout(asset, feet, Rotation.NONE);
            for (int x = 40; x <= 42; x++) for (int z = -1; z <= 0; z++) {
                assertFalse(writes.containsKey(layout.place(new Point3i(x, 15, z))));
            }
            for (int z = -10; z <= -3; z++) {
                assertTrue(writes.containsKey(layout.place(new Point3i(12, 0, z))));
            }
        }
        // 门洞贯通，放置器不能把声明的净空写成实体或填入地基。
        if (asset == Asset.GATE) for (int z = -19; z <= 12; z++) {
            assertFalse(writes.containsKey(new Point3i(-400, -60, z)));
        }
    }

    @Test void oldWorkshopWithoutAuthorizationIsUntouched(@TempDir Path root) throws Exception {
        assertTrue(ImportedShowcaseReceipt.open(root, false, 42, 10, 20).isEmpty());
        assertFalse(Files.exists(root.resolve("greatwall")));
    }

    @Test void roadsUseAllPublishedPlotsBeforeTheFirstStampingTick() {
        PrewarmProgress.clear();
        ShowcaseGate.reset();
        WallRoadGuard.clear();
        try {
            var gate = ImportedShowcase.plot(Asset.GATE, 0, 0);
            var beacon = ImportedShowcase.plot(Asset.BEACON, 0, 0);
            var saved = ImportedShowcase.plot(Asset.POST_HOUSE, 0, 0);
            ShowcaseGate.expect(gate.name());
            ShowcaseGate.expect(beacon.name());
            ShowcaseGate.publish(saved);
            ShowcaseGate.publish(gate);
            PrewarmProgress.finish(true);
            assertFalse(WorldServices.awaitPrewarm(0, TimeUnit.NANOSECONDS), "烽火台占地仍待发布");
            ShowcaseGate.publish(beacon);
            assertTrue(WorldServices.awaitPrewarm(0, TimeUnit.NANOSECONDS));
            assertFalse(PrewarmProgress.isPublished(), "展台只发布矩形保护");
            assertTrue(ShowcaseGate.pending(), "首刻前仍需施工");
            assertEquals(3, WallRoadGuard.rectCount());
            assertTrue(WallRoadGuard.blocks(saved.minX(), 80, saved.minZ()), "重开恢复已完工展位保护");
            assertTrue(WallRoadGuard.blocks(beacon.maxX(), 80, beacon.maxZ()));
            ShowcaseGate.done(gate.name());
            ShowcaseGate.done(beacon.name());
            assertFalse(ShowcaseGate.pending());
            assertTrue(WorldServices.awaitPrewarm(0, TimeUnit.NANOSECONDS));
        } finally {
            WallRoadGuard.clear();
            ShowcaseGate.reset();
            PrewarmProgress.clear();
        }
    }

    @Test void stampingTracksOnePendingEntryPerNamedPlot() {
        ShowcaseGate.reset();
        try {
            for (var asset : Asset.values()) ShowcaseGate.expect(ImportedShowcase.plot(asset, 0, 0).name());
            for (var asset : Asset.values()) {
                if (asset != Asset.BEACON) ShowcaseGate.done(ImportedShowcase.plot(asset, 0, 0).name());
            }
            assertTrue(ShowcaseGate.pending());
            ShowcaseGate.done(ImportedShowcase.plot(Asset.BEACON, 0, 0).name());
            assertFalse(ShowcaseGate.pending(), "马道随烽火台完成，无需等待额外展位");
        } finally {
            ShowcaseGate.reset();
        }
    }

    @Test void interruptedWorkshopKeepsOriginalLocationAndOnlySkipsSavedPieces(@TempDir Path root) throws Exception {
        var first = ImportedShowcaseReceipt.open(root, true, -42, 10, 20).orElseThrow();
        assertEquals(0, first.completed());
        first.save(root, 0b00101);
        var reopened = ImportedShowcaseReceipt.open(root, false, -42, 90, 100).orElseThrow();
        assertEquals(new ImportedShowcaseReceipt(-42, 10, 20, 0b00101, 11), reopened);
        assertTrue(reopened.contains(0));
        assertTrue(reopened.contains(2));
        assertFalse(reopened.contains(1));
        assertThrows(java.io.IOException.class, () -> ImportedShowcaseReceipt.open(root, false, 42, 10, 20));
    }

    @Test void oldWorkshopRetainsItsBarrelLayoutOnResumeAndRestamp(@TempDir Path root) throws Exception {
        var file = root.resolve("greatwall/imported-showcase-v2.txt");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "42 10 20 1\n");
        var saved = ImportedShowcaseReceipt.open(root, false, 42, 0, 0).orElseThrow().save(root, 3);
        assertEquals(6, saved.templateVersion());
        assertEquals("42 10 20 3\n", Files.readString(file));
        var feet = new Point3i(-400, -45, 0);
        var old = ImportedShowcase.compile(Asset.GATE, feet, 42, saved.templateVersion());
        Files.writeString(file, "42 10 20 1 7\n");
        var v7 = ImportedShowcaseReceipt.open(root, false, 42, 0, 0).orElseThrow().save(root, 3);
        assertEquals(7, v7.templateVersion());
        assertEquals("42 10 20 3 7\n", Files.readString(file));
        var current = ImportedShowcase.compile(Asset.GATE, feet, 42, v7.templateVersion());
        assertEquals(old.requiredRoutes(), current.requiredRoutes());
        assertEquals(old.blockEntities().size(), current.blockEntities().size());
        assertEquals(2, old.blockEntities().stream().filter(e -> !current.blockEntities().contains(e)).count());
        Files.writeString(file, "42 10 20 1 10\n");
        var v10 = ImportedShowcaseReceipt.open(root, false, 42, 0, 0).orElseThrow().save(root, 3);
        assertEquals(10, v10.templateVersion());
        assertEquals("42 10 20 3 10\n", Files.readString(file));
        Files.writeString(file, "42 10 20 3 99\n");
        assertThrows(java.io.IOException.class, () -> ImportedShowcaseReceipt.open(root, false, 42, 0, 0));
    }
}
