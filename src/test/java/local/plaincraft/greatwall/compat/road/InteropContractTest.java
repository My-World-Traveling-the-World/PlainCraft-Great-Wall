package local.plaincraft.greatwall.compat.road;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.api.WallRoadApi;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress;
import local.plaincraft.greatwall.lifecycle.WorldServices;
import org.junit.jupiter.api.Test;

/** 核对道路保护门面、预热等待入口与进度快照的公开方法签名。此处仅检查类元数据。 */
class InteropContractTest {

    private static Method staticMethod(Class<?> owner, String name, Class<?>... parameters) throws Exception {
        Method method = owner.getMethod(name, parameters);
        assertTrue(Modifier.isStatic(method.getModifiers()),
                owner.getSimpleName() + "." + name + " 必须是 static（道路侧按静态门面调用）");
        return method;
    }

    /** 道路侧使用的静态方法，签名与返回类型都不许动。 */
    @Test
    void wallRoadApiSignaturesAreFrozen() throws Exception {
        assertEquals(boolean.class, staticMethod(WallRoadApi.class, "blocks",
                int.class, int.class, int.class).getReturnType());
        assertEquals(boolean.class, staticMethod(WallRoadApi.class, "blocksVolume",
                int.class, int.class, int.class, int.class, int.class, int.class).getReturnType());
        assertEquals(boolean.class, staticMethod(WallRoadApi.class, "blocksWithin",
                int.class, int.class, int.class, int.class).getReturnType());
        assertEquals(boolean.class, staticMethod(WallRoadApi.class, "coarseMayAffect",
                int.class, int.class).getReturnType());
        assertEquals(boolean.class, staticMethod(WallRoadApi.class, "biomeExcludesRoadBox",
                int.class, int.class, int.class, int.class).getReturnType());
        assertEquals(long.class, staticMethod(WallRoadApi.class, "millisSinceLastMark").getReturnType());
        assertEquals(boolean.class, staticMethod(WallRoadApi.class, "hasMarks").getReturnType());
    }

    /** 核对预热等待入口和进度快照的九个无参公开访问器。 */
    @Test
    void prewarmGateContractIsFrozen() throws Exception {
        staticMethod(WorldServices.class, "awaitPrewarm", long.class, TimeUnit.class);
        Method snapshotAccessor = staticMethod(WorldServices.class, "prewarmSnapshot");
        assertEquals(PrewarmProgress.Snapshot.class, snapshotAccessor.getReturnType());

        String[] progressComponents = {
                "active", "failed", "stage", "completed",
                "rootSearch", "rootCandidate", "rootPhase",
                "structureCandidate", "subDone"
        };
        for (String component : progressComponents) {
            Method accessor = PrewarmProgress.Snapshot.class.getMethod(component);
            assertTrue(Modifier.isPublic(accessor.getModifiers()), "Snapshot." + component + " 必须 public");
            assertTrue(accessor.getParameterCount() == 0, "Snapshot." + component + " 必须是 record 访问器");
        }
    }

    /** 核对 API 门面方法和同一运行包内的保护实现类均存在。 */
    @Test
    void apiFacadeStillDelegatesToTheGuard() throws Exception {
        for (String name : new String[] {"blocks", "blocksWithin", "coarseMayAffect"}) {
            assertTrue(WallRoadApi.class.getDeclaredMethod(name,
                            name.equals("blocksWithin")
                                    ? new Class<?>[] {int.class, int.class, int.class, int.class}
                                    : name.equals("coarseMayAffect")
                                            ? new Class<?>[] {int.class, int.class}
                                            : new Class<?>[] {int.class, int.class, int.class})
                    != null);
        }
        // 运行时应能加载门面依赖的保护实现类。
        Class.forName("local.plaincraft.greatwall.compat.road.WallRoadGuard", false,
                InteropContractTest.class.getClassLoader());
    }
}
