package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.lifecycle.WorldServices;
import local.plaincraft.greatwall.generation.WholeStructureRemoval;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在结构实际落块前屏蔽整座结构；规划时扫描不能挡住后来才创建的起点。 */
@Mixin(StructureStart.class)
public abstract class StructureStartMixin {
    @Inject(method = "placeInChunk", at = @At("HEAD"), cancellable = true)
    private void greatwall$protectFootprint(WorldGenLevel world, StructureManager manager,
            ChunkGenerator generator, RandomSource random, BoundingBox chunkBounds, ChunkPos chunk, CallbackInfo ci) {
        var level = world.getLevel();
        if (!Level.OVERWORLD.equals(level.dimension())) return;
        var services = WorldServices.find(level.getServer());
        if (services == null || !services.productionFixture()) return;
        if (WholeStructureRemoval.suppress(world, (StructureStart) (Object) this, chunk)) ci.cancel();
    }

    @Inject(method = "placeInChunk", at = @At("RETURN"))
    private void greatwall$rememberPlacedStructure(WorldGenLevel world, StructureManager manager,
            ChunkGenerator generator, RandomSource random, BoundingBox chunkBounds, ChunkPos chunk, CallbackInfo ci) {
        WholeStructureRemoval.placed(world.getLevel(), (StructureStart) (Object) this);
    }
}
