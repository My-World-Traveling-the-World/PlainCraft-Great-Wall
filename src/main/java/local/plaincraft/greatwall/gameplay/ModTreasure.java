package local.plaincraft.greatwall.gameplay;

import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import local.plaincraft.greatwall.BuildContract;
import local.plaincraft.greatwall.GreatWallMod;
import net.fabricmc.fabric.api.event.lifecycle.v1.CommonLifecycleEvents;
import net.minecraft.Util;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.flag.FeatureElement;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.item.GameMasterBlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.SpawnEggItem;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.entries.LootPoolEntryType;
import net.minecraft.world.level.storage.loot.entries.LootPoolSingletonContainer;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;

/** 长城箱桶共用的模组珍品。数据包控制整池触发率，物品注册表决定当次可供抽取的内容。 */
public final class ModTreasure extends LootPoolSingletonContainer {
    private static final LootPoolEntryType TYPE = new LootPoolEntryType(
            RecordCodecBuilder.<ModTreasure>mapCodec(instance -> singletonFields(instance).apply(instance, ModTreasure::new)));
    private static final TagKey<Item> COLLECTIBLES = tag("collectibles");
    private static final TagKey<Item> EXCLUDED = tag("treasure_exclusions");
    private static volatile Function<FeatureFlagSet, List<Item>> candidates = features -> List.of();

    private ModTreasure(int weight, int quality, List<LootItemCondition> conditions, List<LootItemFunction> functions) {
        super(weight, quality, conditions, functions);
    }

    private static TagKey<Item> tag(String file) {
        return TagKey.create(Registries.ITEM, ResourceLocation.fromNamespaceAndPath(BuildContract.MOD_ID, "loot/" + file));
    }

    public static void register() {
        Registry.register(BuiltInRegistries.LOOT_POOL_ENTRY_TYPE,
                ResourceLocation.fromNamespaceAndPath(BuildContract.MOD_ID, "mod_treasure"), TYPE);
        CommonLifecycleEvents.TAGS_LOADED.register((registries, client) -> {
            if (client) return;
            var items = registries.registryOrThrow(Registries.ITEM);
            // 不同模组注册顺序可能变化，按物品名排序以保持同种子、同物品集的结果一致。
            var sorted = items.holders()
                    .filter(holder -> !holder.is(EXCLUDED))
                    .filter(holder -> eligible(holder.key().location(), holder.value(), holder.is(COLLECTIBLES)))
                    .sorted(Comparator.comparing(holder -> holder.key().location()))
                    .map(holder -> holder.value())
                    .toList();
            candidates = enabledPools(sorted);
            GreatWallMod.LOGGER.info("[GreatWall:loot] 模组珍品池已更新，候选物品 {} 种", sorted.size());
        });
    }

    static <T extends FeatureElement> Function<FeatureFlagSet, List<T>> enabledPools(List<T> sorted) {
        // 抽取前排除当前世界未启用的物品，避免浪费一次珍品奖励。标签重载时连同缓存一起替换。
        return Util.memoize(features -> sorted.stream().filter(item -> item.isEnabled(features)).toList());
    }

    static boolean eligible(ResourceLocation id, Item item, boolean collectible) {
        if (id.getNamespace().equals("minecraft") || id.getNamespace().equals(BuildContract.MOD_ID)) return false;
        if (item instanceof SpawnEggItem || item instanceof GameMasterBlockItem) return false;
        Rarity rarity = item.components().getOrDefault(DataComponents.RARITY, Rarity.COMMON);
        return collectible || rarity == Rarity.RARE || rarity == Rarity.EPIC;
    }

    @Override
    public LootPoolEntryType getType() {
        return TYPE;
    }

    @Override
    protected void createItemStack(Consumer<ItemStack> output, LootContext context) {
        var pool = candidates.apply(context.getLevel().enabledFeatures());
        if (pool.isEmpty()) return;
        Item chosen = pool.get(context.getRandom().nextInt(pool.size()));
        output.accept(new ItemStack(chosen));
    }
}
