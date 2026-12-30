package local.plaincraft.greatwall.generation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import local.plaincraft.greatwall.component.ImportedWallTemplate;
import local.plaincraft.greatwall.component.ImportedWallTemplate.Asset;
import local.plaincraft.greatwall.gameplay.TemplateLoot;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.geometry.CanonicalCodec;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class ImportedTemplateContainersTest {
    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @ParameterizedTest @ValueSource(ints = {5, 6, 7, 8, 9, 10, 11})
    void allRealTemplatesGiveEveryChestAndBarrelASeedWithoutCopyingSampleStock(int version) {
        // 用实物数量防空转：漏掉整个模板或一类容器都不能只靠循环内部的断言放行。
        int[] solids = {37522, 19812, 9253, 9119, 117425, 90400, 10104, 16552, 28892, 17156, 27709, 10261, 5972, version >= 10 ? 23809 : 18805};
        int[] interiors = {31, 35, 16, 21, 221, 64, 51, 53, 54, 30, 57, 28, 20, 0};
        var workstations = Map.of(Asset.POST_HOUSE, 69, Asset.CHENGHAI_TOWER, 40, Asset.BEACON, 7);
        int[] entities = {44, 73, 23, 52, 439, 114, 21, 33, 58, 13, 68, 13, 15, 4};
        int[] containers = {18, 21, 4, 25, 142, 44, 11, 16, 17, 7, 32, 4, 6, 4};
        var allSeeds = new HashSet<Long>();
        for (Asset asset : Asset.values()) {
            if (!asset.available(version)) continue;
            var template = asset.template(version);
            assertSame(template, asset.template(version));
            int added = version >= 8 ? interiors[asset.ordinal()] : 0;
            if (version == 11) added += workstations.getOrDefault(asset, 0);
            assertEquals(solids[asset.ordinal()] + added, template.cells().size());
            if (version >= 8) {
                var previous = asset.template(version == 11 ? 10 : 7);
                assertEquals(previous.size(), template.size());
                if (version == 10 && asset == Asset.POST_HOUSE) {
                    assertEquals(18805, asset.template(9).cells().size());
                } else {
                    assertEquals(previous.cells(), template.cells().subList(0, previous.cells().size()));
                }
                assertEquals(0, sealedBarrels(template), asset.name());
            }
            int entityCount = 0, containerCount = 0;
            var site = new SiteId("fixture-wall", SiteKind.GATE, asset.ordinal());
            for (var cell : template.cells()) {
                if (cell.entity() == null) continue;
                entityCount++;
                var intent = template.entityIntent(cell, cell.local(), 314159, site);
                var tag = PlannedBlockEntityNbt.encode(intent);
                if (cell.entity().type().equals("minecraft:barrel") || cell.entity().type().equals("minecraft:chest")) {
                    containerCount++;
                    assertEquals("{}", cell.entity().decoration());
                    assertTrue(TemplateLoot.isLootTable(tag.getString("LootTable")));
                    assertNotEquals(0L, tag.getLong("LootTableSeed"));
                    assertTrue(allSeeds.add(tag.getLong("LootTableSeed")));
                    assertFalse(tag.contains("Items"));
                }
            }
            assertEquals(entities[asset.ordinal()], entityCount);
            assertEquals(containers[asset.ordinal()], containerCount);
        }
        assertEquals(version >= 9 ? 351 : 347, allSeeds.size());
    }

    @Test void correctedDetailsAreIsolatedFromFrozenTemplatesAndOpenTheSevenSealedBarrels() {
        int supports = 0, barrels = 0, fires = 0, sealedBefore = 0, sealedAfter = 0;
        for (var asset : Asset.values()) {
            var original = asset.template(6);
            var revised = asset.template(7);
            assertSame(original, asset.template(5));
            assertSame(original, asset.template());
            sealedBefore += sealedBarrels(original);
            sealedAfter += sealedBarrels(revised);
            assertEquals(original.cells().size(), revised.cells().size());
            for (int i = 0; i < original.cells().size(); i++) {
                var old = original.cells().get(i);
                var cell = revised.cells().get(i);
                if (cell.equals(old)) continue;
                assertEquals(old.entity(), cell.entity());
                var before = original.state(old, Rotation.NONE);
                var after = revised.state(cell, Rotation.NONE);
                var p = cell.local();
                assertEquals((p.y() * revised.size().z() + p.z()) * revised.size().x() + p.x(), cell.localId());
                if (old.local().equals(p)) {
                    assertEquals(before.id(), after.id());
                    assertFalse(BlockCatalog.resolveState(before).isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.DOWN));
                    assertTrue(BlockCatalog.resolveState(after).isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.DOWN));
                    supports++;
                } else {
                    assertEquals(old.local().y(), p.y());
                    assertEquals(before, after);
                    switch (after.id()) {
                        case "minecraft:barrel" -> barrels++;
                        case "minecraft:campfire" -> {
                            assertEquals("false", after.properties().get("lit"));
                            fires++;
                        }
                        default -> fail("意外移动的模板格 " + p);
                    }
                }
            }
        }
        assertEquals(10, supports);
        assertEquals(7, barrels);
        assertEquals(1, fires);
        assertEquals(7, sealedBefore);
        assertEquals(0, sealedAfter);
    }

    private static long sealedBarrels(ImportedWallTemplate template) {
        var blocks = new HashMap<Point3i, BlockSpec>();
        for (var cell : template.cells()) assertNull(blocks.put(cell.local(), template.state(cell, Rotation.NONE)));
        return template.cells().stream().filter(c -> blocks.get(c.local()).id().equals("minecraft:barrel"))
                .filter(c -> {
                    var p = c.local();
                    for (var d : Direction.values()) {
                        var neighbor = blocks.get(new Point3i(p.x() + d.getStepX(), p.y() + d.getStepY(), p.z() + d.getStepZ()));
                        if (neighbor == null || !Block.isShapeFullBlock(BlockCatalog.resolveState(neighbor)
                                .getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO))) return false;
                    }
                    return true;
                }).count();
    }

    @Test void cornerTurnRotatesStairStateAndBothWallEndsTogether() {
        var corner = Asset.CORNER_TOWER.template();
        var stair = corner.cells().stream().filter(cell -> corner.state(cell, Rotation.NONE).id().endsWith("_stairs"))
                .findFirst().orElseThrow();
        String facing = corner.state(stair, Rotation.NONE).properties().get("facing");
        var expected = net.minecraft.core.Direction.byName(facing).getClockWise().getName();
        assertEquals(expected, corner.state(stair, Rotation.CLOCKWISE_90).properties().get("facing"));
        // 原样北端指向东，东端指向南，避免用建筑正面代替墙端轴。
        assertEquals(new Point3i(1, 0, 0), ImportedWallTemplate.rotateOffset(new Point3i(0, 0, -1), Rotation.CLOCKWISE_90));
        assertEquals(new Point3i(0, 0, 1), ImportedWallTemplate.rotateOffset(new Point3i(1, 0, 0), Rotation.CLOCKWISE_90));
    }

    @Test void actualColoredBannerAndWallSignKeepNativeEntityProofs() {
        var template = Asset.CHENGHAI_TOWER.template();
        var id = new SiteId("fixture-wall", SiteKind.GATE, 0);
        var voxels = new java.util.ArrayList<VoxelIntent>();
        var entities = new java.util.ArrayList<BlockEntityIntent>();
        var before = new java.util.HashMap<Point3i, String>();
        // 取实物调色板和实体；两个不同注册名必须同时进入施工计划与区块写入证明。
        for (String type : List.of("minecraft:banner", "minecraft:sign")) {
            var cell = template.cells().stream().filter(c -> c.entity() != null && c.entity().type().equals(type)
                    && !template.state(c, Rotation.NONE).id().equals(type)).findFirst().orElseThrow();
            var pos = new Point3i(15 + voxels.size(), 70, 1);
            var state = template.state(cell, Rotation.CLOCKWISE_90);
            voxels.add(new VoxelIntent(pos, IntentKind.SOLID, Part.CORE, state, id, 700, true, false));
            entities.add(template.entityIntent(cell, pos, 42, id));
            before.put(pos, ChunkPlanCompiler.token(new BlockSpec("minecraft:air", Map.of())));
        }
        var compiler = new ChunkPlanCompiler();
        String h = "a".repeat(64);
        var bounds = new Bounds(15, 70, 1, 17, 71, 2);
        var raw = new ComponentVoxels(id, bounds, voxels, entities, List.of(), List.of(), h);
        var body = new ComponentVoxels(id, bounds, voxels, entities, List.of(), List.of(), CanonicalCodec.componentHash(raw));
        var cell = new RealizationCell(new CellKey(h, "minecraft:overworld", 0), List.of(), List.of(body), h, 0, h, h);
        for (int x = 0; x < 2; x++) {
            var plan = compiler.compile(new ChunkKey("minecraft:overworld", x, 0), h, List.of(cell), before);
            assertEquals(List.of(entities.get(x)), plan.blockEntities());
            assertEquals(1, plan.proofs().size());
            assertTrue(plan.proofs().getFirst().afterState().endsWith(":be=true"));
        }
        // 交换 NBT 类型仍能过哈希校验，必须由原版类型规则拒绝。
        var sign = entities.getLast();
        var illegal = List.of(new BlockEntityIntent(sign.pos(), "minecraft:barrel", id, sign.localId(), sign.fields()));
        var invalid = new ComponentVoxels(id, bounds, voxels, illegal, List.of(), List.of(), h);
        var signed = new ComponentVoxels(id, bounds, voxels, illegal, List.of(), List.of(), CanonicalCodec.componentHash(invalid));
        var bad = new RealizationCell(cell.key(), List.of(), List.of(signed), h, 0, h, h);
        assertEquals(FailureCode.OWNERSHIP_CONFLICT, assertThrows(WallFailure.class,
                () -> compiler.compile(new ChunkKey("minecraft:overworld", 1, 0), h, List.of(bad), before)).code());
    }
}
