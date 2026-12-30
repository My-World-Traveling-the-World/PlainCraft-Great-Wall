package local.plaincraft.greatwall.component;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import local.plaincraft.greatwall.geometry.DeterministicHash;
import local.plaincraft.greatwall.model.WallTypes.BlockSpec;
import local.plaincraft.greatwall.terrain.BlockCatalog;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

/** 楼体之间的墙身按四列循环砌筑，展位接墙与普通世界共用同一断面。 */
public final class PairedWallProfile {
    static final int HALF = 5;
    static final int HEIGHT = 18;
    static final int FEET = 15;
    static final int PERIOD = 4;
    private static final String SLAB = "stone_brick_slab[type=bottom,waterlogged=false]";
    private static final String STAIR = "stone_brick_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]";

    private PairedWallProfile() {}

    private static final class Holder {
        // 规划只需配方摘要。首次施工才解析方块状态并预计算四种朝向。
        static final BlockSpec[][][][] STATES = load();
    }

    static BlockSpec at(int phase, int lateral, int bottomY, Direction merlonSide) {
        // 模块原本的垛口在 +Z；旋转方块属性时只看这条横轴。
        var rotation = switch (merlonSide) {
            case SOUTH -> Rotation.NONE;
            case WEST -> Rotation.CLOCKWISE_90;
            case NORTH -> Rotation.CLOCKWISE_180;
            case EAST -> Rotation.COUNTERCLOCKWISE_90;
            default -> throw new IllegalArgumentException("垛口侧必须为水平轴");
        };
        return Holder.STATES[rotation.ordinal()][phase][bottomY][lateral + HALF];
    }

    private static String material(int phase, int lateral, int y) {
        boolean edge = Math.abs(lateral) == HALF;
        if (y < FEET - 1) return y >= 3 && edge ? "stone_bricks" : "stone";
        if (y == FEET - 1) return edge ? "quartz_block" : "stone_bricks";
        if (!edge) return "";
        if (y == FEET) return "stone_bricks";
        if (lateral == -HALF) return y == FEET + 1 ? SLAB : "";
        // 外缘每四格留一处垛口，正中半砖，左右两侧整砖。
        if (phase == 3) return "";
        if (y == FEET + 1) return phase == 1 ? SLAB : "stone_bricks";
        return STAIR;
    }

    /** 空格也计入摘要，垛口位置改变后不能复用原计划。 */
    public static String fingerprint() {
        var text = new StringBuilder();
        for (int p = 0; p < PERIOD; p++) for (int y = 0; y < HEIGHT; y++) {
            for (int x = -HALF; x <= HALF; x++) text.append(material(p, x, y)).append('\n');
        }
        return DeterministicHash.sha256(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static BlockSpec[][][][] load() {
        var states = new BlockSpec[Rotation.values().length][PERIOD][HEIGHT][HALF * 2 + 1];
        var parsed = new HashMap<String, BlockState>();
        for (int p = 0; p < PERIOD; p++) for (int y = 0; y < HEIGHT; y++) {
            for (int x = -HALF; x <= HALF; x++) {
                String name = material(p, x, y);
                if (name.isEmpty()) continue;
                var state = parsed.computeIfAbsent(name, PairedWallProfile::parse);
                for (var rotation : Rotation.values()) {
                    states[rotation.ordinal()][p][y][x + HALF] = BlockCatalog.specification(state.rotate(rotation));
                }
            }
        }
        return states;
    }

    static BlockState parse(String text) {
        var state = resolveMaterial(text);
        if (state.hasBlockEntity()) throw new IllegalArgumentException("无效墙模块方块: " + text);
        return state;
    }

    static BlockState resolveMaterial(String text) {
        int open = text.indexOf('[');
        String id = open < 0 ? text : text.substring(0, open);
        var properties = new HashMap<String, String>();
        if (open >= 0) {
            if (!text.endsWith("]")) throw new IllegalArgumentException("不完整的墙模块方块属性: " + text);
            for (var entry : text.substring(open + 1, text.length() - 1).split(",")) {
                var pair = entry.split("=", -1);
                if (pair.length != 2 || properties.putIfAbsent(pair[0], pair[1]) != null) {
                    throw new IllegalArgumentException("无效或重复的墙模块方块属性: " + text);
                }
            }
        }
        // 墙身和马道共用材质解析，留空格由各自的几何规则决定。
        var state = BlockCatalog.resolveState(new BlockSpec(id.contains(":") ? id : "minecraft:" + id, properties));
        if (state.isAir()) throw new IllegalArgumentException("无效墙模块方块: " + text);
        return state;
    }
}
