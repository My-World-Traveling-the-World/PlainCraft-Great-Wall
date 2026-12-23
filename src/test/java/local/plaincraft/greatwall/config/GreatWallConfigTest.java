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
    @Test void historicalStructureMarginKeepsItsReferenceBounds() {
        var c=new GreatWallConfig();
        c.setObstacleMarginBlocks(Integer.MAX_VALUE);
        assertEquals(32,c.semantic().obstacleMarginBlocks());
        c.setObstacleMarginBlocks(-8);
        assertEquals(0,c.obstacleMarginBlocks());
    }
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
        config.setFineStep(3);
        config.setFineSampleGridStep(GreatWallConfig.MAX_FINE_SAMPLE_GRID_STEP);
        config.setSteepThreshold(9);
        config.setRefineWater(false);
        config.setCoreHalfWidth(5);
        config.setUnlimitedPrewarmBlocks(8193);
        config.setOceanBreakLengthBlocks(1024);
    }

    /** 先写入另一组值，使遗漏字段无法凭默认值碰巧通过。 */
    private static void disturb(GreatWallConfig config) {
        config.setFineSampleDriverIntervalMs(2);
        config.setLaneBatchOperations(128);
        config.setFineStep(1);
        config.setFineSampleGridStep(3);
        config.setSteepThreshold(4);
        config.setRefineWater(true);
        config.setCoreHalfWidth(20);
        config.setUnlimitedPrewarmBlocks(2048);
        config.setOceanBreakLengthBlocks(256);
    }

    private static void assertConfigured(GreatWallConfig config) {
        assertEquals(7, config.fineSampleDriverIntervalMs());
        assertEquals(64, config.laneBatchOperations());
        assertEquals(3, config.fineStep());
        assertEquals(GreatWallConfig.MAX_FINE_SAMPLE_GRID_STEP, config.fineSampleGridStep());
        assertEquals(9, config.steepThreshold());
        assertFalse(config.refineWater());
        assertEquals(5, config.coreHalfWidth());
        assertEquals(8193, config.unlimitedPrewarmBlocks());
        assertEquals(1024, config.oceanBreakLengthBlocks());
    }

    /** 每个几何参数独立改变完整摘要，避免修改生成结果却复用旧配方身份。 */
    private static final java.util.List<java.util.function.Consumer<GreatWallConfig>> SEMANTIC_EDITS =
            java.util.List.of(
                    config -> config.setWallLengthBlocks(40000L),
                    config -> config.setRidgeWeight(9),
                    config -> config.setRidgeProminenceWeight(7),
                    config -> config.setRidgeSlopeWeight(-11),
                    config -> config.setRidgeTurnWeight(-3),
                    config -> config.setRidgeWetWeight(-13),
                    config -> config.setRidgeDepartureWeight(-4),
                    config -> config.setSummitFlatThreshold(5),
                    config -> config.setSummitFlatReward(8),
                    config -> config.setKnifeRidgePenalty(-9),
                    config -> config.setRidgeAsymmetryWeight(-6),
                    config -> config.setRidgeAccumulatedSlopeWeight(-12),
                    config -> config.setObstacleMarginBlocks(16),
                    config -> config.setFineStep(1),
                    config -> config.setFineSampleGridStep(2),
                    config -> config.setSteepThreshold(8),
                    config -> config.setRefineWater(false),
                    config -> config.setCoreHalfWidth(20),
                    config -> config.setOceanBreakLengthBlocks(1024));

    @Test void everySemanticValueMovesTheDigest() {
        var config = new GreatWallConfig();
        String reference = config.semantic().digest();
        assertTrue(reference.matches("[0-9a-f]{64}"), reference);
        var seen = new java.util.HashSet<String>();
        seen.add(reference);
        for (var edit : SEMANTIC_EDITS) {
            var edited = new GreatWallConfig();
            edit.accept(edited);
            String digest = edited.semantic().digest();
            assertNotEquals(reference, digest, "digest did not move for " + edit);
            // 漏字段会与默认摘要相同，写错字段顺序则可能让两次独立编辑互相碰撞。
            assertTrue(seen.add(digest), "digest collision for " + edit);
        }
    }

    @Test void performanceKnobsStayOutOfTheDigest() {
        var config = new GreatWallConfig();
        String reference = config.semantic().digest();
        config.setFineSampleDriverIntervalMs(9);
        config.setLaneBatchOperations(32);
        config.setUnlimitedPrewarmBlocks(8193);
        assertEquals(reference, config.semantic().digest(),
                "scheduling knobs must not invalidate an existing world");
    }

    @Test void landFirstWorldIgnoresRetiredKnobsButRecordsGeometryChanges() {
        var config = new GreatWallConfig();
        var original = config.semantic();
        // 旧配置留下的字段不得让现行世界的施工计划失效，但历史夹具仍保留原口径。
        config.setRidgeWetWeight(original.ridgeWetWeight() + 1);
        config.setFineSampleGridStep(4);
        config.setObstacleMarginBlocks(32);
        assertEquals(original.landFirstDigest(), config.semantic().landFirstDigest());
        assertNotEquals(original.digest(), config.semantic().digest());
        config.setWallLengthBlocks(original.wallLengthBlocks() == 8000 ? 9000 : 8000);
        assertNotEquals(original.landFirstDigest(), config.semantic().landFirstDigest());
    }

    @Test void aFrozenSnapshotOutlivesLiveEdits() throws IOException {
        Path path = GreatWallConfig.file();
        byte[] original = Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
        try {
            var config = GreatWallConfig.get();
            config.setRidgeWeight(4);
            GreatWallConfig.freezeParameters();
            String frozen = GreatWallConfig.parameters().digest();
            config.setRidgeWeight(11);
            assertEquals(4, GreatWallConfig.parameters().ridgeWeight(),
                    "the wall keeps the parameters it was created with");
            assertEquals(frozen, GreatWallConfig.parameters().digest());
            assertNotEquals(frozen, GreatWallConfig.parameterDigest(),
                    "the live digest is the drift detector the reload check reads");
            GreatWallConfig.save();
            GreatWallConfig.reload();
            assertEquals(11, GreatWallConfig.parameters().ridgeWeight(),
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

    /** 核对采样网格的默认关闭值，以及访问器和界面共用的可配置范围。 */
    @Test void samplingGridStepClampsIntoItsDocumentedWindow() {
        var config = new GreatWallConfig();
        assertEquals(1, config.fineSampleGridStep(), "默认必须是网格关闭（历史行为）");
        config.setFineSampleGridStep(0);
        assertEquals(1, config.fineSampleGridStep());
        config.setFineSampleGridStep(-7);
        assertEquals(1, config.fineSampleGridStep());
        config.setFineSampleGridStep(GreatWallConfig.MAX_FINE_SAMPLE_GRID_STEP + 1);
        assertEquals(GreatWallConfig.MAX_FINE_SAMPLE_GRID_STEP, config.fineSampleGridStep(),
                "访问器上限必须等于界面上的 setMax，否则手改文件能超出界面的窗口");
        config.setFineSampleGridStep(3);
        assertEquals(3, config.fineSampleGridStep());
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
            Files.writeString(path, "{\"chunkCacheLimit\":8,\"obstacleMarginBlocks\":32,\"laneBatchOperations\":64}");
            GreatWallConfig.reload();
            assertEquals(64, GreatWallConfig.get().laneBatchOperations());
            assertEquals(new GreatWallConfig().obstacleMarginBlocks(), GreatWallConfig.get().obstacleMarginBlocks());
            GreatWallConfig.save();
            assertFalse(Files.readString(path).contains("chunkCacheLimit"),
                    "现行会话缓存未消费的旧字段应从保存文件中清退");
            assertFalse(Files.readString(path).contains("obstacleMarginBlocks"));
        } finally {
            if (original == null) Files.deleteIfExists(path);
            else Files.write(path, original);
            GreatWallConfig.reload();
        }
    }
}
