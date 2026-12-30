package local.plaincraft.greatwall.client.config;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.function.ObjIntConsumer;
import java.util.function.ToIntFunction;
import local.plaincraft.greatwall.config.GreatWallConfig;

/** 编辑中的空串、负号和越界数字会跨页保留。合法值只写进本次编辑的配置副本。 */
final class GreatWallConfigDraft {
    enum Page {
        LENGTH("length", 26), RIDGE("ridge", 1), PERFORMANCE("performance", 10);

        final String label;
        final int icon;

        Page(String name, int icon) {
            this.label = "config.plaincraft_great_wall.category." + name;
            this.icon = icon;
        }
    }

    private static final GreatWallConfig DEFAULTS = new GreatWallConfig();

    enum Option {
        LENGTH(Page.LENGTH, "wallLengthBlocks", "option.plaincraft_great_wall.wallLength", "blocks",
                0, Math.toIntExact(GreatWallConfig.MAX_WALL_LENGTH_BLOCKS),
                config -> Math.toIntExact(config.wallLengthBlocks()), GreatWallConfig::setWallLengthBlocks),
        PREWARM(Page.LENGTH, "unlimitedPrewarmBlocks", "option.plaincraft_great_wall.unlimitedPrewarmBlocks", "blocks",
                1, GreatWallConfig.MAX_UNLIMITED_PREWARM_BLOCKS,
                GreatWallConfig::unlimitedPrewarmBlocks, GreatWallConfig::setUnlimitedPrewarmBlocks),
        OCEAN(Page.LENGTH, "oceanBreakLengthBlocks", "option.plaincraft_great_wall.oceanBreakLengthBlocks", "blocks",
                64, GreatWallConfig.SEGMENT_BLOCKS,
                GreatWallConfig::oceanBreakLengthBlocks, GreatWallConfig::setOceanBreakLengthBlocks),
        SLOPE(Page.RIDGE, "ridgeSlopeWeight", "config.plaincraft_great_wall.ridge_slope_weight", "",
                -20, 20, GreatWallConfig::ridgeSlopeWeight, GreatWallConfig::setRidgeSlopeWeight),
        CLIMB(Page.RIDGE, "ridgeAccumulatedSlopeWeight", "config.plaincraft_great_wall.ridge_accumulated_slope_weight", "",
                -20, 20, GreatWallConfig::ridgeAccumulatedSlopeWeight, GreatWallConfig::setRidgeAccumulatedSlopeWeight),
        TURN(Page.RIDGE, "ridgeTurnWeight", "config.plaincraft_great_wall.ridge_turn_weight", "",
                -20, 20, GreatWallConfig::ridgeTurnWeight, GreatWallConfig::setRidgeTurnWeight),
        DEPARTURE(Page.RIDGE, "ridgeDepartureWeight", "config.plaincraft_great_wall.ridge_departure_weight", "",
                -20, 20, GreatWallConfig::ridgeDepartureWeight, GreatWallConfig::setRidgeDepartureWeight),
        INTERVAL(Page.PERFORMANCE, "fineSampleDriverIntervalMs", "config.plaincraft_great_wall.fine_sample_driver_interval_ms", "ms",
                1, 50, GreatWallConfig::fineSampleDriverIntervalMs, GreatWallConfig::setFineSampleDriverIntervalMs),
        BATCH(Page.PERFORMANCE, "laneBatchOperations", "config.plaincraft_great_wall.lane_batch_operations", "operations",
                1, GreatWallConfig.MAX_LANE_BATCH_OPERATIONS,
                GreatWallConfig::laneBatchOperations, GreatWallConfig::setLaneBatchOperations);

        final Page page;
        final String id;
        final String label;
        final String unit;
        final int min;
        final int max;
        final int defaultValue;
        private final ToIntFunction<GreatWallConfig> read;
        private final ObjIntConsumer<GreatWallConfig> write;

        Option(Page page, String id, String label, String unit, int min, int max,
               ToIntFunction<GreatWallConfig> read, ObjIntConsumer<GreatWallConfig> write) {
            this.page = page;
            this.id = id;
            this.label = label;
            this.unit = unit;
            this.min = min;
            this.max = max;
            this.read = read;
            this.write = write;
            this.defaultValue = read.applyAsInt(DEFAULTS);
        }
    }

    private final GreatWallConfig original;
    private final GreatWallConfig edited;
    private final EnumMap<Option, String> inputs = new EnumMap<>(Option.class);
    private final EnumSet<Option> invalid = EnumSet.noneOf(Option.class);
    private int lastFiniteLength = DEFAULTS.unlimitedPrewarmBlocks();

    GreatWallConfigDraft(GreatWallConfig current) {
        original = current.copy();
        edited = current.copy();
        for (var option : Option.values()) {
            edit(option, Integer.toString(value(option)));
        }
    }

    void edit(Option option, String text) {
        inputs.put(option, text);
        int number;
        try {
            number = Integer.parseInt(text.strip());
        } catch (NumberFormatException malformed) {
            invalid.add(option);
            return;
        }
        if (number < option.min || number > option.max) {
            invalid.add(option);
            return;
        }
        invalid.remove(option);
        option.write.accept(edited, number);
        if (option == Option.LENGTH && number > 0) lastFiniteLength = number;
    }

    String input(Option option) { return inputs.get(option); }
    int value(Option option) { return option.read.applyAsInt(edited); }
    int lastFiniteLength() { return lastFiniteLength; }
    boolean valid(Option option) { return !invalid.contains(option); }
    boolean changed(Option option) { return !valid(option) || value(option) != option.read.applyAsInt(original); }
    boolean atDefault(Option option) { return valid(option) && value(option) == option.defaultValue; }
    boolean bounded() { return valid(Option.LENGTH) && edited.bounded(); }

    /** 保留无限模式的预热值；若输入尚未修正，有限模式下也能继续编辑它。 */
    boolean enabled(Option option) {
        return option != Option.PREWARM || !bounded() || !valid(option);
    }

    long prewarmSegments() {
        if (!valid(Option.LENGTH) || (!bounded() && !valid(Option.PREWARM))) return 0;
        return edited.prewarmSegmentsTarget();
    }

    boolean save() {
        return invalid.isEmpty() && GreatWallConfig.saveEdited(edited);
    }
}
