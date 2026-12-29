package local.plaincraft.greatwall.gameplay;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import local.plaincraft.greatwall.component.ImportedGateBody;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import local.plaincraft.greatwall.model.WallTypes.SiteId;
import local.plaincraft.greatwall.model.WallTypes.SiteKind;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.flag.FeatureElement;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Rotation;
import org.junit.jupiter.api.Test;

/** 验证基础物资、稀有奖励、可选模组珍品的抽取参数与资源引用。 */
class LootResourceTest {

    /** 每张表：主池抽数 + 稀有触发概率。 */
    private static final Map<String, double[]> TIERS = Map.of(
            "armory", new double[] {3, 5, 0.10},
            "supplies", new double[] {3, 5, 0.08},
            "ordinary", new double[] {2, 4, 0.06},
            "weathered", new double[] {2, 4, 0.05});

    /** 允许引用的外部标签，其余标签应属于本模组的战利品命名空间。 */
    private static final Set<String> ALLOWED_EXTERNAL_TAGS = Set.of(
            "artifacts:artifacts",
            "minecraft:decorated_pot_sherds");

    @Test
    void onlyTemplateContainersGainAnIndependentModRoll() throws IOException {
        for (var entry : TIERS.entrySet()) {
            String name = entry.getKey();
            double[] tier = entry.getValue();
            JsonObject table = resource("loot_table/chests/" + name);
            assertEquals(Set.of("type", "pools"), table.keySet(), name + ": no surprise fields");
            assertEquals("minecraft:chest", table.get("type").getAsString());
            JsonArray pools = table.getAsJsonArray("pools");
            assertEquals(name.equals("weathered") ? 3 : 4, pools.size(), name);

            // 必给层：固定 1 抽，不吃幸运
            JsonObject guaranteed = pools.get(0).getAsJsonObject();
            assertEquals(Set.of("rolls", "entries"), guaranteed.keySet(), name + ": 必给层不得带 bonus_rolls");
            assertEquals(1, guaranteed.get("rolls").getAsInt(), name + ": 必给层固定 1 抽");
            assertEquals(1, guaranteed.getAsJsonArray("entries").size(), name + ": 必给层只有一条");

            // 主池采用均匀抽数分布。
            JsonObject common = pools.get(1).getAsJsonObject();
            assertEquals(Set.of("rolls", "entries"), common.keySet(), name + ": 主池不得带 bonus_rolls");
            uniform(common.getAsJsonObject("rolls"), (int) tier[0], (int) tier[1]);
            assertTrue(common.getAsJsonArray("entries").size() >= 4, name + ": 主池至少 4 条");

            // 稀有池采用二项分布触发。
            JsonObject rare = pools.get(2).getAsJsonObject();
            assertEquals(Set.of("rolls", "entries"), rare.keySet(), name + ": 稀有池不得带 bonus_rolls");
            JsonObject rolls = rare.getAsJsonObject("rolls");
            assertEquals("minecraft:binomial", rolls.get("type").getAsString());
            assertEquals(1, rolls.get("n").getAsInt());
            assertEquals(tier[2], rolls.get("p").getAsDouble(), 1.0e-9);
            assertTrue(rare.getAsJsonArray("entries").size() >= 3, name + ": 稀有池至少 3 条");
            if (name.equals("weathered")) continue;
            var bonus = pools.get(3).getAsJsonObject();
            assertEquals(Set.of("rolls", "conditions", "entries"), bonus.keySet());
            assertEquals(1, bonus.get("rolls").getAsInt());
            var condition = bonus.getAsJsonArray("conditions").get(0).getAsJsonObject();
            assertEquals("minecraft:random_chance", condition.get("condition").getAsString());
            assertEquals(0.001, condition.get("chance").getAsDouble(), 1.0e-9);
            assertEquals(1, bonus.getAsJsonArray("entries").size());
            assertEquals("plaincraft_great_wall:mod_treasure",
                    bonus.getAsJsonArray("entries").get(0).getAsJsonObject().get("type").getAsString());
        }
    }

    @Test
    void tagReferencesStayInsideTheWhitelist() throws IOException {
        for (String name : TIERS.keySet()) {
            JsonArray pools = resource("loot_table/chests/" + name).getAsJsonArray("pools");
            for (JsonElement poolElement : pools) {
                for (JsonElement entryElement : poolElement.getAsJsonObject().getAsJsonArray("entries")) {
                    JsonObject entry = entryElement.getAsJsonObject();
                    if (!"minecraft:tag".equals(entry.get("type").getAsString())) continue;
                    String tag = entry.get("name").getAsString();
                    boolean ours = tag.startsWith("plaincraft_great_wall:loot/");
                    assertTrue(ours || ALLOWED_EXTERNAL_TAGS.contains(tag), name + ": 未登记的标签引用 " + tag);
                    assertTrue(entry.get("expand").getAsBoolean(), name + ": 标签必须 expand");
                }
            }
        }
    }

    @Test
    void ourOwnLootTagsOnlyReferenceOptionalExternalTags() throws IOException {
        for (String file : List.of("armory_common", "armory_rare", "supplies_common",
                "supplies_rare", "ordinary_common", "ordinary_rare", "weathered_common",
                "collectibles", "treasure_exclusions")) {
            JsonObject tag = resource("tags/item/loot/" + file);
            assertEquals(Set.of("replace", "values"), tag.keySet(), file);
            assertFalse(tag.get("replace").getAsBoolean());
            JsonArray values = tag.getAsJsonArray("values");
            assertFalse(values.isEmpty(), file + ": 不能是空标签");
            for (JsonElement value : values) {
                if (value.isJsonObject()) {
                    JsonObject ref = value.getAsJsonObject();
                    String id = ref.get("id").getAsString();
                    assertTrue(id.startsWith("#"), file + ": 对象形式必须是标签引用");
                    assertFalse(ref.get("required").getAsBoolean(),
                            file + ": 外部标签必须 required=false，否则缺 mod 时整包加载失败");
                } else {
                    String id = value.getAsString();
                    assertFalse(id.startsWith("#"), file + ": 裸字符串必须是具体物品 id");
                    assertTrue(id.contains(":"), file + ": 物品 id 必须带命名空间");
                }
            }
        }
    }

    @Test
    void valuablesAreLimitedToTheBonusRollOfTemplateContainers() throws IOException {
        var valuables = Set.of("minecraft:diamond", "minecraft:gold_ingot", "minecraft:enchanted_book");
        for (String name : TIERS.keySet()) {
            var pools = resource("loot_table/chests/" + name).getAsJsonArray("pools");
            for (int i = 0; i < 3; i++) {
                var items = new HashSet<String>();
                for (var element : pools.get(i).getAsJsonObject().getAsJsonArray("entries")) {
                    var entry = element.getAsJsonObject();
                    String id = entry.get("name").getAsString();
                    items.add(id);
                    if (id.startsWith("plaincraft_great_wall:loot/")) {
                        for (var member : resource("tags/item/" + id.split(":")[1]).getAsJsonArray("values")) {
                            if (member.isJsonPrimitive()) items.add(member.getAsString());
                        }
                    }
                    if (!entry.has("functions")) continue;
                    for (var action : entry.getAsJsonArray("functions")) {
                        var function = action.getAsJsonObject();
                        if (!function.get("function").getAsString().equals("minecraft:enchant_randomly")) continue;
                        assertEquals("minecraft:book", id);
                        assertEquals("#minecraft:on_random_loot", function.get("options").getAsString());
                        items.add("minecraft:enchanted_book");
                    }
                }
                assertFalse(items.stream().anyMatch(id -> id.contains("netherite") || id.contains("experience")));
                items.retainAll(valuables);
                boolean bonus = i == 2 && !name.equals("weathered");
                assertEquals(bonus ? valuables : Set.of(), items, name + " 第 " + (i + 1) + " 层奖励配置");
            }
        }
    }

    @Test
    void modRarityAndOptionalCollectiblesDoNotRequireSpecificMods() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // 只借用原版物品的品质组件，物品身份分别模拟第三方和原版注册表条目。
        var mod = ResourceLocation.parse("example:find");
        assertTrue(ModTreasure.eligible(mod, Items.GOLDEN_APPLE, false));
        assertTrue(ModTreasure.eligible(mod, Items.ENCHANTED_GOLDEN_APPLE, false));
        assertFalse(ModTreasure.eligible(mod, Items.CARROT, false));
        assertTrue(ModTreasure.eligible(mod, Items.CARROT, true));
        assertFalse(ModTreasure.eligible(mod, Items.PIG_SPAWN_EGG, true));
        assertFalse(ModTreasure.eligible(mod, Items.COMMAND_BLOCK, true));
        assertFalse(ModTreasure.eligible(ResourceLocation.parse("minecraft:golden_apple"), Items.GOLDEN_APPLE, true));
    }

    @Test
    void treasureRollsOnlySeeEnabledItemsAndReloadDropsThePreviousPool() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        FeatureElement optional = () -> FeatureFlagSet.of(FeatureFlags.BUNDLE);
        var sorted = List.<FeatureElement>of(Items.GOLDEN_APPLE, optional, Items.ENCHANTED_GOLDEN_APPLE);
        var pools = ModTreasure.enabledPools(sorted);
        var vanilla = pools.apply(FeatureFlags.VANILLA_SET);
        assertEquals(List.of(Items.GOLDEN_APPLE, Items.ENCHANTED_GOLDEN_APPLE), vanilla);
        assertEquals(sorted, pools.apply(FeatureFlagSet.of(FeatureFlags.VANILLA, FeatureFlags.BUNDLE)));
        assertSame(vanilla, pools.apply(FeatureFlagSet.of(FeatureFlags.VANILLA)));

        var reloaded = ModTreasure.enabledPools(List.of(optional));
        assertTrue(reloaded.apply(FeatureFlags.VANILLA_SET).isEmpty());
        assertTrue(ModTreasure.enabledPools(List.of()).apply(FeatureFlags.VANILLA_SET).isEmpty());
    }

    @Test
    void gateBlockEntityTemplatePointsAtRealTables() throws IOException {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var gate = ImportedGateBody.compile(new SiteId("loot", SiteKind.GATE, 0),
                new Point3i(0, 80, 0), Rotation.NONE, 42);
        assertEquals(44, gate.blockEntities().size());
        int containers = 0;
        for (var entity : gate.blockEntities()) {
            String id = entity.fields().get(TemplateLoot.TABLE);
            if (id == null) continue;
            assertTrue(TemplateLoot.isLootTable(id), id);
            assertEquals("minecraft:chest", resource("loot_table/" + id.split(":", 2)[1]).get("type").getAsString());
            containers++;
        }
        assertEquals(18, containers);
    }

    @Test
    void garrisonOnlyHasNinetyEmptyAndTenArrowWeight() throws IOException {
        var table = resource("loot_table/entities/garrison");
        var pool = pool(table, "minecraft:entity");
        assertEquals(Set.of("rolls", "entries"), pool.keySet());
        assertTrue(pool.get("rolls").isJsonPrimitive());
        assertEquals(1, pool.get("rolls").getAsInt());
        var entries = pool.getAsJsonArray("entries");
        assertEquals(2, entries.size());
        var empty = entries.get(0).getAsJsonObject();
        assertEquals(Set.of("type", "weight"), empty.keySet());
        assertEquals("minecraft:empty", empty.get("type").getAsString());
        assertEquals(90, empty.get("weight").getAsInt());
        var arrow = entries.get(1).getAsJsonObject();
        assertEquals("minecraft:arrow", arrow.get("name").getAsString());
        assertEquals(10, arrow.get("weight").getAsInt());
        assertFalse(table.toString().contains("experience"), "XP belongs to the owned-mob guard, not this table");
    }

    private static JsonObject pool(JsonObject table, String type) {
        assertEquals(type, table.get("type").getAsString());
        assertEquals(1, table.getAsJsonArray("pools").size());
        return table.getAsJsonArray("pools").get(0).getAsJsonObject();
    }

    private static void uniform(JsonObject provider, int min, int max) {
        assertEquals(Set.of("type", "min", "max"), provider.keySet());
        assertEquals("minecraft:uniform", provider.get("type").getAsString());
        assertEquals(min, provider.get("min").getAsInt());
        assertEquals(max, provider.get("max").getAsInt());
    }

    private static JsonObject resource(String path) throws IOException {
        String name = "data/plaincraft_great_wall/" + path + ".json";
        var input = LootResourceTest.class.getClassLoader().getResourceAsStream(name);
        assertNotNull(input, name);
        try (var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(reader).getAsJsonObject();
        }
    }
}
