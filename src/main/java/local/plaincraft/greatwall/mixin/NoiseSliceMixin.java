package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.terrain.NoiseSlices;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 在分配前检查插值器所属的 NoiseChunk，只有长城的私有扫描器提供临时数组。 */
@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
abstract class NoiseSliceMixin {
    // 1.21.1 中该合成外部引用在 named 和 intermediary 下同名。
    @Shadow(remap = false) @Final private NoiseChunk field_34622;

    @Inject(method = "allocateSlice", at = @At("HEAD"), cancellable = true, require = 0)
    private void greatwall$borrowSlice(int cellsY, int cellsXZ, CallbackInfoReturnable<double[][]> result) {
        if (field_34622 instanceof NoiseSlices.Owner owner) {
            result.setReturnValue(owner.greatwall$allocateSlice(cellsY, cellsXZ));
        }
    }
}
