package local.plaincraft.greatwall.decay;

import local.plaincraft.greatwall.model.WallTypes.*;

/** 将构件部位及坐标解析为方块状态，几何占位由构件模板决定。 */
@FunctionalInterface
public interface PaletteBinding {
    BlockSpec resolve(ComponentInput input, Part part, Point3i local,
            Point3i world, long globalSQ8, long voxelHash);
}
