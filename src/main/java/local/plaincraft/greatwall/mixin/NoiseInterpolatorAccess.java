package local.plaincraft.greatwall.mixin;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 数组仅供所属 NoiseChunk 采样通道使用，规划结果不持有这些可变引用。 */
@Mixin(targets="net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
public interface NoiseInterpolatorAccess {
    @Accessor("slice0") double[][] greatwall$slice0();
    @Accessor("slice1") double[][] greatwall$slice1();
    @Accessor("noiseFiller") DensityFunction greatwall$filler();
}
