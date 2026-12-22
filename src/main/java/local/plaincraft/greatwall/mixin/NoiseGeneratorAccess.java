package local.plaincraft.greatwall.mixin;

import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 注册表与世界加载初始化完成后冻结实际流体供应器，包含 Tectonic 替换后的实现。 */
@Mixin(NoiseBasedChunkGenerator.class)
public interface NoiseGeneratorAccess {
    @Accessor("globalFluidPicker") Supplier<Aquifer.FluidPicker> greatwall$fluidPicker();
}
