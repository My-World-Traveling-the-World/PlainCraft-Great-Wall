package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import java.util.HashSet;
import java.util.Map;
import local.plaincraft.greatwall.model.WallTypes.*;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.gameplay.TemplateLoot;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 原生区块按项安装实体，验证暂停、改块和重试的实际 NBT。 */
class WallEntitySettlementTest {
    private static MappedRegistry<Biome> biomes;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var source = VanillaRegistries.createLookup().lookupOrThrow(Registries.BIOME);
        biomes = new MappedRegistry<>(Registries.BIOME, Lifecycle.stable());
        biomes.register(Biomes.PLAINS, source.getOrThrow(Biomes.PLAINS).value(), RegistrationInfo.BUILT_IN);
        biomes.freeze();
    }

    @Test void pauseAndItemBudgetPreserveEveryEntityExactlyOnce() {
        var plan = plan(37);
        var prepared = WallPlanSupport.prepare(plan, () -> {});
        var chunk = chunk(plan);
        var touched = prepared.ownership().mask();
        assertEquals(0, WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, 0, 16, () -> true));
        assertEquals(0, chunk.writes);
        int next = WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, 0, 16, () -> chunk.writes >= 3);
        assertEquals(3, next);
        assertEquals(3, chunk.writes);
        next = WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, next, 16, () -> false);
        assertEquals(19, next);
        next = WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, next, 16, () -> false);
        assertEquals(35, next);
        next = WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, next, 16, () -> false);
        assertEquals(37, next);
        assertEquals(37, chunk.writes);
        assertEquals(37, chunk.positions.size());
        assertEquals(37, WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, next, 16, () -> false));
        assertEquals(37, chunk.writes);
        for (var entity : plan.blockEntities()) {
            var tag = chunk.getBlockEntityNbt(pos(entity.pos()));
            assertNotNull(tag);
            assertEquals(entity.localId(), tag.getCompound("plaincraft_great_wall").getInt("localId"));
        }
    }

    @Test void changedBottomBlockStopsBeforeInstallingTheNextEntityAndCanRetry() {
        var plan = plan(3);
        var prepared = WallPlanSupport.prepare(plan, () -> {});
        var chunk = chunk(plan);
        var touched = prepared.ownership().mask();
        assertEquals(1, WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, 0, 1, () -> false));
        var second = pos(plan.blockEntities().get(1).pos());
        chunk.setBlockState(second, Blocks.DIRT.defaultBlockState(), false);
        assertThrows(IllegalStateException.class, () ->
                WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, 1, 16, () -> false));
        assertEquals(1, chunk.writes);
        assertNull(chunk.getBlockEntityNbt(second));
        chunk.setBlockState(second, Blocks.CHEST.defaultBlockState(), false);
        assertEquals(3, WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, 1, 16, () -> false));
        assertEquals(3, chunk.writes);
    }

    @Test void unsatisfiedEntitiesStillConsumeItemBudgetAndNeverReceiveNbt() {
        var plan = plan(37);
        var prepared = WallPlanSupport.prepare(plan, () -> {});
        var chunk = chunk(plan);
        var touched = java.util.Set.of(plan.blockEntities().getLast().pos());
        int next = WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, 0, 16, () -> false);
        assertEquals(16, next);
        assertEquals(0, chunk.writes);
        next = WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, next, 16, () -> false);
        assertEquals(32, next);
        assertEquals(0, chunk.writes);
        assertEquals(37, WallPlanSupport.writeBlockEntities(chunk, plan, touched, prepared, next, 16, () -> false));
        assertEquals(1, chunk.writes);
    }

    @Test void aNewAttemptRetainsExistingLootReceiptAndOnlyInstallsMissingEntities() {
        var original = plan(3);
        var entities = original.blockEntities().stream().map(entity -> new BlockEntityIntent(entity.pos(),
                entity.type(), entity.site(), entity.localId(),
                TemplateLoot.fields(entity.type(), 0, 20261225L, entity.site(), entity.localId()))).toList();
        var plan = new ChunkWritePlan(original.owner(), original.recipeHash(), original.inputHash(), original.voxels(),
                original.proofs(), entities, original.postprocess(), original.fluidTicks(), original.walkwayFeet(),
                original.metadata(), original.hash());
        var prepared = WallPlanSupport.prepare(plan, () -> {});
        var chunk = chunk(plan);
        assertEquals(1, WallPlanSupport.writeBlockEntities(chunk, plan, prepared.ownership().mask(), prepared,
                0, 1, () -> false));
        var first = chunk.getBlockEntityNbt(pos(entities.getFirst().pos()));
        var originalTag = first.copy();
        assertEquals(3, WallPlanSupport.writeBlockEntities(chunk, plan, prepared.ownership().mask(), prepared,
                0, 16, () -> false), "新事务从头核对，已初始化容器继续按原收据跳过");
        assertEquals(3, chunk.writes);
        assertSame(first, chunk.getBlockEntityNbt(pos(entities.getFirst().pos())));
        assertEquals(originalTag, first);

        // 模拟开空后重新存盘，原版会移除延迟抽取字段，重试只剩持久收据可用。
        assertTrue(first.contains("LootTable"));
        first.remove("LootTable");
        first.remove("LootTableSeed");
        first.remove("plaincraft_great_wall");
        assertEquals(0, WallPlanSupport.writeBlockEntities(chunk, plan, prepared.ownership().mask()));
        assertEquals(3, chunk.writes);
        assertFalse(chunk.getBlockEntityNbt(pos(entities.getFirst().pos())).contains("LootTable"));
    }

    private static ChunkWritePlan plan(int count) {
        var original = WallSettlementCursorTest.plan(count);
        var chest = new BlockSpec("minecraft:chest", Map.of());
        var voxels = original.voxels().stream().map(voxel -> new VoxelIntent(voxel.pos(), voxel.kind(),
                voxel.part(), chest, voxel.component(), voxel.priority(), voxel.required(), voxel.walkable())).toList();
        var entities = java.util.stream.IntStream.range(0, count).mapToObj(i -> new BlockEntityIntent(
                voxels.get(i).pos(), "minecraft:chest", voxels.get(i).component(), i, Map.<String, String>of())).toList();
        return new ChunkWritePlan(original.owner(), original.recipeHash(), original.inputHash(), voxels,
                original.proofs(), entities, original.postprocess(), original.fluidTicks(), original.walkwayFeet(),
                original.metadata(), original.hash());
    }

    private static RecordingChunk chunk(ChunkWritePlan plan) {
        var chunk = new RecordingChunk();
        chunk.setPersistedStatus(ChunkStatus.FEATURES);
        for (var entity : plan.blockEntities()) chunk.setBlockState(pos(entity.pos()), Blocks.CHEST.defaultBlockState(), false);
        return chunk;
    }

    private static BlockPos pos(Point3i p) { return new BlockPos(p.x(), p.y(), p.z()); }

    private static final class RecordingChunk extends ProtoChunk {
        private int writes;
        private final HashSet<BlockPos> positions = new HashSet<>();

        RecordingChunk() {
            super(new ChunkPos(0, 0), UpgradeData.EMPTY, LevelHeightAccessor.create(-64, 384), biomes, null);
        }

        @Override public void setBlockEntityNbt(CompoundTag tag) {
            writes++;
            positions.add(new BlockPos(tag.getInt("x"), tag.getInt("y"), tag.getInt("z")));
            super.setBlockEntityNbt(tag);
        }
    }
}
