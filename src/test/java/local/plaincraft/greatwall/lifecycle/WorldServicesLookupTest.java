package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.server.MinecraftServer;
import org.junit.jupiter.api.Test;

/** 验证客户端共用入口尚无服务端实例时，世界服务查询正确处理空值。 */
class WorldServicesLookupTest {
    @Test void nullServerYieldsNoServicesInsteadOfThrowing() {
        // 显式选择接收服务端实例的重载。
        assertNull(WorldServices.find((MinecraftServer) null),
                "a null server is the normal client case and must resolve to 'no services'");
    }

    @Test void nullServerIsHandledWithoutThrowing() {
        assertDoesNotThrow(() -> WorldServices.find((MinecraftServer) null));
    }
}
