package local.plaincraft.greatwall.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** 配置读写、副本应用和配方摘要使用同一组实际参数，避免菜单修改在重启后丢失。 */
class GreatWallConfigTest {
    @Test void oceanThresholdUsesTheSameHonestBoundsAndChangesTheFrozenLandFirstDigest() {
        var config = new GreatWallConfig();
        var before = config.semantic().landFirstDigest();
        config.setOceanBreakLengthBlocks(1024);
        assertNotEquals(before, config.semantic().landFirstDigest());
        config.setOceanBreakLengthBlocks(100000);
        assertEquals(2048, config.oceanBreakLengthBlocks());
        config.setOceanBreakLengthBlocks(0);
        assertEquals(64, config.oceanBreakLengthBlocks());
    }

    /** 每个参数使用可区分的合法值，检查所有往返入口。 */
    private static void configure(GreatWallConfig config) {
        config.setFineSampleDriverIntervalMs(7);
        config.setLaneBatchOperations(64);
        config.setWallLengthBlocks(8000);
        config.setRidgeSlopeWeight(-11);
        config.setRidgeTurnWeight(-3);
        config.setRidgeDepartureWeight(-4);
        config.setRidgeAccumulatedSlopeWeight(-12);
        config.setUnlimitedPrewarmBlocks(8193);
        config.setOceanBreakLengthBlocks(1024);
    }

    /** 先写入另一组值，使遗漏字段无法凭默认值碰巧通过。 */
    private static void disturb(GreatWallConfig config) {
        config.setFineSampleDriverIntervalMs(2);
        config.setLaneBatchOperations(128);
        config.setWallLengthBlocks(4096);
        config.setRidgeSlopeWeight(-2);
        config.setRidgeTurnWeight(-5);
        config.setRidgeDepartureWeight(-6);
        config.setRidgeAccumulatedSlopeWeight(-4);
        config.setUnlimitedPrewarmBlocks(2048);
        config.setOceanBreakLengthBlocks(256);
    }

    private static void assertConfigured(GreatWallConfig config) {
        assertEquals(7, config.fineSampleDriverIntervalMs());
        assertEquals(64, config.laneBatchOperations());
        assertEquals(8000, config.wallLengthBlocks());
        assertEquals(-11, config.ridgeSlopeWeight());
        assertEquals(-3, config.ridgeTurnWeight());
        assertEquals(-4, config.ridgeDepartureWeight());
        assertEquals(-12, config.ridgeAccumulatedSlopeWeight());
        assertEquals(8193, config.unlimitedPrewarmBlocks());
        assertEquals(1024, config.oceanBreakLengthBlocks());
    }

    /** 每个几何参数独立改变完整摘要，避免修改生成结果却复用旧配方身份。 */
    private static final java.util.List<java.util.function.Consumer<GreatWallConfig>> SEMANTIC_EDITS =
            java.util.List.of(
                    config -> config.setWallLengthBlocks(40000L),
                    config -> config.setRidgeSlopeWeight(-11),
                    config -> config.setRidgeTurnWeight(-3),
                    config -> config.setRidgeDepartureWeight(-4),
                    config -> config.setRidgeAccumulatedSlopeWeight(-12),
                    config -> config.setOceanBreakLengthBlocks(1024));

    @Test void everySemanticValueMovesTheDigest() {
        var config = new GreatWallConfig();
        String reference = config.semantic().landFirstDigest();
        assertTrue(reference.matches("[0-9a-f]{64}"), reference);
        var seen = new java.util.HashSet<String>();
        seen.add(reference);
        for (var edit : SEMANTIC_EDITS) {
            var edited = new GreatWallConfig();
            edit.accept(edited);
            String digest = edited.semantic().landFirstDigest();
            assertNotEquals(reference, digest, "digest did not move for " + edit);
            // 漏字段会与默认摘要相同，写错字段顺序则可能让两次独立编辑互相碰撞。
            assertTrue(seen.add(digest), "digest collision for " + edit);
        }
    }

    @Test void performanceKnobsStayOutOfTheDigest() {
        var config = new GreatWallConfig();
        String reference = config.semantic().landFirstDigest();
        config.setFineSampleDriverIntervalMs(9);
        config.setLaneBatchOperations(32);
        config.setUnlimitedPrewarmBlocks(8193);
        assertEquals(reference, config.semantic().landFirstDigest(),
                "scheduling knobs must not invalidate an existing world");
    }

    @Test void aFrozenSnapshotOutlivesLiveEdits() throws IOException {
        Path path = GreatWallConfig.file();
        byte[] original = Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
        try {
            var config = GreatWallConfig.get();
            config.setRidgeSlopeWeight(4);
            GreatWallConfig.freezeParameters();
            String frozen = GreatWallConfig.parameters().landFirstDigest();
            config.setRidgeSlopeWeight(11);
            assertEquals(4, GreatWallConfig.parameters().ridgeSlopeWeight(),
                    "the wall keeps the parameters it was created with");
            assertEquals(frozen, GreatWallConfig.parameters().landFirstDigest());
            assertNotEquals(frozen, config.semantic().landFirstDigest(),
                    "the live digest is the drift detector the reload check reads");
            GreatWallConfig.save();
            GreatWallConfig.reload();
            assertEquals(11, GreatWallConfig.parameters().ridgeSlopeWeight(),
                    "reload drops the snapshot, so the next world uses the edited values");
        } finally {
            if (original == null) Files.deleteIfExists(path);
            else Files.write(path, original);
            GreatWallConfig.reload();
        }
    }

    @Test void copyCarriesEveryKnob() {
        var config = new GreatWallConfig();
        configure(config);
        assertConfigured(config.copy());
    }

    @Test void applyFromCarriesEveryKnob() {
        var target = new GreatWallConfig();
        disturb(target);
        var source = new GreatWallConfig();
        configure(source);
        target.applyFrom(source);
        assertConfigured(target);
    }

    @Test void finiteLengthStaysEditableAndManualJsonUsesTheSameCap() throws IOException {
        var config = new GreatWallConfig();
        config.setWallLengthBlocks(12_345L);
        assertEquals(12_345L, config.semantic().wallLengthBlocks());
        config.setWallLengthBlocks(100_001L);
        assertEquals(100_000L, config.semantic().wallLengthBlocks());
        assertEquals(49L, config.prewarmSegmentsTarget());
        config.setWallLengthBlocks(0L);
        assertFalse(config.bounded(), "以前的无限模式仍有独立的预热配置");

        // 用真实配置读取入口，防止菜单限制了上限但手改文件能绕开。
        Path path = GreatWallConfig.file();
        byte[] original = Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, "{\"wallLengthBlocks\":900000}");
            GreatWallConfig.reload();
            assertEquals(100_000L, GreatWallConfig.get().wallLengthBlocks());
            assertEquals(49L, GreatWallConfig.get().prewarmSegmentsTarget());
        } finally {
            if (original == null) Files.deleteIfExists(path);
            else Files.write(path, original);
            GreatWallConfig.reload();
        }
    }

    @Test void savedKnobsSurviveAReload() throws IOException {
        Path path = GreatWallConfig.file();
        byte[] original = Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
        try {
            var config = GreatWallConfig.get();
            disturb(config);
            configure(config);
            GreatWallConfig.save();
            GreatWallConfig.reload();
            assertConfigured(GreatWallConfig.get());
        } finally {
            // 按原字节恢复开发者的文件并丢弃缓存，防止测试值泄漏到同进程其他用例。
            if (original == null) Files.deleteIfExists(path);
            else Files.write(path, original);
            GreatWallConfig.reload();
        }
    }

    @Test void retiredCacheAndBuildingAvoidanceFieldsAreIgnoredAndRemovedOnSave() throws IOException {
        Path path = GreatWallConfig.file();
        byte[] original = Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, """
                    {"wallLengthBlocks":8000,"laneBatchOperations":64,"chunkCacheLimit":8,
                     "ridgeWeight":99,"ridgeProminenceWeight":12,"ridgeWetWeight":-5,
                     "summitFlatThreshold":5,"summitFlatReward":8,"knifeRidgePenalty":-9,
                     "ridgeAsymmetryWeight":-6,"obstacleMarginBlocks":32,"fineStep":4,
                     "fineSampleGridStep":4,"steepThreshold":7,"refineWater":false,"coreHalfWidth":0}
                    """);
            GreatWallConfig.reload();
            var expected = new GreatWallConfig();
            expected.setWallLengthBlocks(8000);
            assertEquals(expected.semantic(), GreatWallConfig.get().semantic());
            assertEquals(64, GreatWallConfig.get().laneBatchOperations());
            GreatWallConfig.save();
            var json = com.google.gson.JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            assertEquals(java.util.Set.of("wallLengthBlocks", "unlimitedPrewarmBlocks", "prewarmSegmentsDerived",
                    "oceanBreakLengthBlocks", "ridgeSlopeWeight", "ridgeTurnWeight", "ridgeDepartureWeight",
                    "ridgeAccumulatedSlopeWeight", "fineSampleDriverIntervalMs", "laneBatchOperations"), json.keySet());
            assertEquals(4, json.get("prewarmSegmentsDerived").getAsInt());
        } finally {
            if (original == null) Files.deleteIfExists(path);
            else Files.write(path, original);
            GreatWallConfig.reload();
        }
    }
}
