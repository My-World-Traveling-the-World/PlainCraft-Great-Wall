package local.plaincraft.greatwall.lifecycle;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/** 单块结案依次发布占地、群系和站点；跨刻只续办尚未完成的阶段。 */
public final class WallChunkPublication {
    private final Runnable[] stages;
    private int next;

    WallChunkPublication(Runnable footprint, Runnable biomes, Runnable sites) {
        stages = new Runnable[]{Objects.requireNonNull(footprint), Objects.requireNonNull(biomes),
                Objects.requireNonNull(sites)};
    }

    public boolean advance(BooleanSupplier shouldYield) {
        while (next < stages.length) {
            if (shouldYield.getAsBoolean()) return false;
            stages[next].run();
            next++;
        }
        return true;
    }
}
