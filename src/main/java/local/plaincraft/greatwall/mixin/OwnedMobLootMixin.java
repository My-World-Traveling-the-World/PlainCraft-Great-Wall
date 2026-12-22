package local.plaincraft.greatwall.mixin;

import local.plaincraft.greatwall.generation.TerrainMarkers;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.storage.loot.LootTable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 仅对持有永久 OWNED_MOB 附件的驻军替换掉落表并归零经验。
 * 其他实体沿用原版逻辑，死亡克隆不继承该附件。
 */
@Mixin(Mob.class)
public abstract class OwnedMobLootMixin {
    private static final ResourceKey<LootTable> GARRISON = ResourceKey.create(Registries.LOOT_TABLE,
            ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall", "entities/garrison"));

    @Inject(method = "getLootTable", at = @At("RETURN"), cancellable = true, require = 1)
    private void greatwall$loot(CallbackInfoReturnable<ResourceKey<LootTable>> cir) {
        var mob = (Mob) (Object) this;
        if (mob.getAttached(TerrainMarkers.OWNED_MOB) != null) {
            cir.setReturnValue(GARRISON);
        }
    }

    @Inject(method = "getBaseExperienceReward", at = @At("RETURN"), cancellable = true, require = 1)
    private void greatwall$xp(CallbackInfoReturnable<Integer> cir) {
        var mob = (Mob) (Object) this;
        if (mob.getAttached(TerrainMarkers.OWNED_MOB) != null) {
            cir.setReturnValue(0);
        }
    }
}
