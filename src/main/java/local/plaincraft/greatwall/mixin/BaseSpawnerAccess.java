package local.plaincraft.greatwall.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import net.minecraft.world.level.BaseSpawner;

/**
 * 暴露 BaseSpawner.spawnDelay，供所属刷怪笼守卫暂停或重置倒计时。
 * 仅访问该字段，客户端继续接收原版动画同步。
 */
@Mixin(BaseSpawner.class)
public interface BaseSpawnerAccess {
    @Accessor("spawnDelay") int greatwall$delay();
    @Accessor("spawnDelay") void greatwall$delay(int value);
}
