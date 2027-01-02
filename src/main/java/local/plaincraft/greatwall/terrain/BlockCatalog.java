package local.plaincraft.greatwall.terrain;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/** 在注册表所属线程冻结方块分类，未知状态报告资源错误，查询无需访问邻列或区块。 */
public final class BlockCatalog {
    private static final TagKey<Block> SUPPORT=tag("foundation_support");
    private static final TagKey<Block> VEGETATION=tag("replaceable_vegetation");
    private static final TagKey<Block> PROTECTED=tag("protected");
    private static final TagKey<Block> NATURAL_REPLACEABLE=tag("natural_replaceable");
    public record Flags(boolean support,boolean replaceablePlant,boolean water,boolean gravity,boolean blockEntity,boolean protectedBlock) {}

    /** 计划外接地不得穿过显式保护或方块实体，包括含水实体。 */
    public static boolean protectedForFooting(BlockState state) {
        return state.hasBlockEntity() || state.is(PROTECTED);
    }

    /** 墙顶开天只处理天然覆土和植被，含水方块、方块实体与显式保护始终保留。 */
    public static boolean removableOverburden(BlockState state) {
        if (state.hasBlockEntity() || !state.getFluidState().isEmpty() || state.is(PROTECTED)) return false;
        return state.is(SUPPORT) || state.is(NATURAL_REPLACEABLE) || state.is(VEGETATION)
                || state.is(BlockTags.SAND) || state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)
                || state.is(Blocks.SNOW) || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.VINE)
                || state.getBlock() instanceof net.minecraft.world.level.block.DoublePlantBlock;
    }
    private final Map<String,Flags> flags;
    private final String hash;
    public BlockCatalog(RegistryAccess registries) {
        Objects.requireNonNull(registries);
        var values=new TreeMap<String,Flags>();
        var distinct = new HashMap<Flags, Flags>();
        var token = new StringBuilder(128);
        for (var block : BuiltInRegistries.BLOCK) {
            String id = BuiltInRegistries.BLOCK.getKey(block).toString();
            WallTypes.requireResourceKey(id);
            var properties = sortedProperties(block);
            for (var state : block.getStateDefinition().getPossibleStates()) {
                var normal = classify(id, state);
                var withEntity = new Flags(false, false, normal.water(), normal.gravity(), true, true);
                tokenPrefix(token, id, state, properties);
                int prefixLength = token.length();
                values.put(token.append(false).toString(), distinct.computeIfAbsent(normal, key -> key));
                token.setLength(prefixLength);
                values.put(token.append(true).toString(), distinct.computeIfAbsent(withEntity, key -> key));
            }
        }
        flags=Map.copyOf(values);
        // 旧存档对 TreeMap.toString() 取摘要。键顺序、两个实体标记和分隔符都参与身份。
        var descriptions = new HashMap<Flags, String>();
        hash = DeterministicHash.sha256Text(out -> {
            out.write('{');
            boolean first = true;
            for (var entry : values.entrySet()) {
                if (!first) out.write(", ");
                first = false;
                out.write(entry.getKey());
                out.write('=');
                out.write(descriptions.computeIfAbsent(entry.getValue(), Flags::toString));
            }
            out.write('}');
        });
    }

    private static Flags classify(String id, BlockState state) {
        boolean entity = state.hasBlockEntity(), gravity = state.getBlock() instanceof FallingBlock;
        boolean explicitProtection = state.is(PROTECTED) || entity || !id.startsWith("minecraft:")
                || state.getFluidState().is(net.minecraft.tags.FluidTags.LAVA);
        boolean plant = !explicitProtection && (state.isAir() || state.is(VEGETATION) && state.getFluidState().isEmpty()
                && !gravity && !state.is(Blocks.POWDER_SNOW) && !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS)
                && (!state.is(Blocks.SNOW) || state.getValue(SnowLayerBlock.LAYERS) < 8));
        boolean water = state.getFluidState().is(net.minecraft.tags.FluidTags.WATER);
        boolean natural = state.is(SUPPORT);
        boolean naturalReplaceable = state.is(NATURAL_REPLACEABLE);
        boolean support = natural && !explicitProtection && !gravity && state.getFluidState().isEmpty()
                && !state.is(Blocks.POWDER_SNOW) && !state.is(BlockTags.LOGS) && !state.is(BlockTags.LEAVES)
                && state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.UP);
        // 暴露的单层天然冰由 SnapshotColumnView 单独授权，其他冰仍在那里执行保护检查。
        boolean protectedBlock = explicitProtection || !natural && !naturalReplaceable && !plant && !water && !state.is(Blocks.ICE);
        return new Flags(support, plant, water, gravity, entity, protectedBlock);
    }
    public Flags flags(String canonicalState) {
        var result=flags.get(canonicalState);
        if(result==null)throw new WallFailure(FailureCode.INVALID_RESOURCE,"unknown captured block state "+canonicalState);
        return result;
    }
    public BlockState resolve(BlockSpec spec) {return resolveState(spec);}
    public String hash(){return hash;}
    public static BlockState resolveState(BlockSpec spec) {
        var id=ResourceLocation.parse(spec.id());
        if(!BuiltInRegistries.BLOCK.containsKey(id))throw new WallFailure(FailureCode.INVALID_RESOURCE,"unknown block "+id);
        BlockState state=BuiltInRegistries.BLOCK.get(id).defaultBlockState();
        for(var e:spec.properties().entrySet()) {
            Property<?> property=state.getBlock().getStateDefinition().getProperty(e.getKey());
            if(property==null)throw new WallFailure(FailureCode.INVALID_RESOURCE,"unknown property "+e.getKey()+" for "+id);
            state=with(state,property,e.getValue());
        }
        return state;
    }
    public static BlockSpec specification(BlockState state) {
        var values=new TreeMap<String,String>();
        state.getProperties().forEach(p->values.put(p.getName(),serialized(state,p)));
        return new BlockSpec(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),values);
    }
    public static String token(BlockState state,boolean entity) {
        String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        WallTypes.requireResourceKey(id);
        var token = new StringBuilder(128);
        tokenPrefix(token, id, state, sortedProperties(state.getBlock()));
        return token.append(entity).toString();
    }

    private static List<Property<?>> sortedProperties(Block block) {
        var properties = new java.util.ArrayList<>(block.getStateDefinition().getProperties());
        properties.sort(Comparator.comparing(Property::getName));
        for (var property : properties) WallTypes.requireBoundedAscii(property.getName());
        return properties;
    }

    /** 同一方块所有状态共享属性名与顺序。格式与原先排序后的属性表完全一致。 */
    private static void tokenPrefix(StringBuilder token, String id, BlockState state, List<Property<?>> properties) {
        token.setLength(0);
        token.append(id).append('{');
        for (int index = 0; index < properties.size(); index++) {
            if (index > 0) token.append(", ");
            var property = properties.get(index);
            String value = serialized(state, property);
            WallTypes.requireBoundedAscii(value);
            token.append(property.getName()).append('=').append(value);
        }
        token.append("}:fluid=").append(BuiltInRegistries.FLUID.getKey(state.getFluidState().getType())).append(":be=");
    }
    private static <T extends Comparable<T>> BlockState with(BlockState state,Property<T> property,String value) {
        T parsed=property.getValue(value).orElseThrow(()->new WallFailure(FailureCode.INVALID_RESOURCE,"invalid block property value "+value));
        return state.setValue(property,parsed);
    }
    private static <T extends Comparable<T>> String serialized(BlockState state,Property<T> property) {
        return property.getName(state.getValue(property));
    }
    private static TagKey<Block> tag(String path) {
        return TagKey.create(Registries.BLOCK,ResourceLocation.fromNamespaceAndPath("plaincraft_great_wall",path));
    }
}
