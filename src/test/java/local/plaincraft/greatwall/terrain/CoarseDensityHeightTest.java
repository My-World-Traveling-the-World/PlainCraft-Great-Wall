package local.plaincraft.greatwall.terrain;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import local.plaincraft.greatwall.model.WallTypes.DimensionBounds;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 洞穴和悬空层会使密度非单调，粗采必须保持最高命中格点的定义。 */
class CoarseDensityHeightTest {
    @org.junit.jupiter.api.BeforeAll static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    @Test void multipleSolidBandsKeepTheHighestHitWithoutAssumingMonotonicDensity() {
        var bounds = new DimensionBounds(-64, 320, 10000);
        for (int step : List.of(4, 8, 16)) for (int upper : List.of(95, 183, 295)) {
            var visited = new ArrayList<Integer>();
            var density = (DensityFunction) Proxy.newProxyInstance(DensityFunction.class.getClassLoader(),
                    new Class<?>[] {DensityFunction.class}, (proxy, method, args) -> {
                        if (!method.getName().equals("compute")) throw new AssertionError(method.getName());
                        var point = (DensityFunction.FunctionContext) args[0];
                        assertEquals(-17, point.blockX());
                        assertEquals(33, point.blockZ());
                        int y = point.blockY();
                        visited.add(y);
                        return y <= 20 || y <= upper && y >= upper - 20 ? 0.8 : -0.1;
                    });
            int expected = 319;
            while (expected > upper) expected -= step;
            assertEquals(expected + 1, CpuTerrainOracle.coarseHeight(density, bounds, step, -17, 33));
            assertEquals(319, visited.getFirst());
            assertEquals(expected, visited.getLast());
            for (int i = 1; i < visited.size(); i++) assertEquals(step, visited.get(i - 1) - visited.get(i));
        }
    }
}
