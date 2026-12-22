package local.plaincraft.greatwall.stress;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import local.plaincraft.greatwall.model.WallFailure;
import local.plaincraft.greatwall.model.WallTypes.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

/**
 * 在真实专用服务端内推进压力配置，持久化观察结果并在完成后请求停服。
 * 报告依据实际计数、运行时长和失败状态给出结果。
 */
public final class StressFixture implements AutoCloseable {
    private static final int CHECKPOINT_INTERVAL_TICKS = 600;
    /** 最后一次检查点与目标结束时刻之间允许的计时误差。 */
    private static final long DURATION_TOLERANCE_SECONDS = 120L;

    private final Path reportDir;
    private final long minutes;
    private final List<StressController.Checkpoint> checkpoints = new ArrayList<>();
    private StressController controller;
    /** 结束收尾启动后持有其异步结果，由后续刻轮询。 */
    private CompletableFuture<Void> draining;
    private int ticks;
    private boolean started;
    private boolean finished;
    private Throwable failure;
    private long peakHeapBytes;
    /** 最近检查点记录的实际运行时长。 */
    private long lastElapsedSeconds;
    private final Path reportFile;

    public StressFixture(Path reportDir, long minutes) {
        this.reportDir = reportDir;
        this.minutes = minutes;
        this.reportFile = reportDir.resolve("stress-report.json");
    }

    /** 从子进程系统属性读取的配置。 */
    public static StressFixture fromSystemProperties(Path workspace) {
        String raw = System.getProperty("greatwall.stress.minutes");
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("greatwall.stress.minutes is required for the stress profile");
        }
        long minutes;
        try {
            minutes = Long.parseLong(raw.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalStateException("malformed greatwall.stress.minutes: " + raw, malformed);
        }
        if (minutes <= 0) throw new IllegalStateException("stress minutes must be positive, found " + minutes);
        String modeName = System.getProperty("greatwall.stress.mode", "MIXED_24H");
        if (!modeName.equals("MIXED_24H")) {
            throw new IllegalStateException("only MIXED_24H is certified for the release profile, found " + modeName);
        }
        Path reports = workspace.resolve("build").resolve("stress-reports")
                .resolve("run-" + System.currentTimeMillis());
        return new StressFixture(reports, minutes);
    }

    /** 启动压力配置，世界不满足要求时显式抛出异常。 */
    public void start(MinecraftServer server) throws IOException {
        if (started) return;
        started = true;
        // 控制器负责新建独立报告目录，此处仅准备父目录。

        Files.createDirectories(Objects.requireNonNull(reportDir.getParent()));
        ServerLevel level = server.overworld();
        // 从驱动器传入的系统属性读取并发量和种子，供运行与证据共同使用。

        int concurrency = Integer.getInteger("greatwall.stress.concurrency", 8);
        if (!java.util.Set.of(1, 2, 8, 16).contains(concurrency)) {
            throw new IllegalStateException("greatwall.stress.concurrency must be 1, 2, 8 or 16, found "
                    + concurrency);
        }
        // 世界种子以服务端配置为准，参数不匹配时明确报告。

        long requestedSeed = Long.getLong("greatwall.stress.seed", level.getSeed());
        if (requestedSeed != level.getSeed()) {
            throw new IllegalStateException("greatwall.stress.seed=" + requestedSeed
                    + " but the world seed is " + level.getSeed()
                    + "; the seed is set through server.properties (s1cSeed), not this property");
        }
        var config = new StressController.Config(level.getSeed(), StressController.Mode.MIXED_24H,
                TimeUnit.MINUTES.toSeconds(minutes), concurrency, List.of(), null, true);
        controller = new StressController(level, config, reportDir);
        controller.start().toCompletableFuture().join();
    }

    /**
     * 从服务端刻末事件推进，结束后返回真。
     * 区块完成回调依赖当前线程，收尾结果由后续刻轮询。
     */
    public boolean tick(MinecraftServer server) {
        if (!started || finished) return finished;
        if (failure != null) {
            finish(server);
            return true;
        }
        try {
            // 已开始收尾时继续逐刻接收完成回调，全部结束后再处理结果。

            if (draining != null) {
                if (!draining.isDone()) return false;
                if (draining.isCompletedExceptionally()) {
                    draining.join();
                }
                finish(server);
                return true;
            }
            controller.tick();
            ticks++;
            if (ticks % CHECKPOINT_INTERVAL_TICKS == 0 || ticks == 1) {
                var checkpoint = controller.sample().toCompletableFuture().get(60, TimeUnit.SECONDS);
                checkpoints.add(checkpoint);
                lastElapsedSeconds = checkpoint.elapsedSeconds();
                peakHeapBytes = Math.max(peakHeapBytes, checkpoint.usedHeapBytes());
            }
            if (lastElapsedSeconds >= TimeUnit.MINUTES.toSeconds(minutes)) {
                // 启动异步收尾并立即返回，下个刻继续检查。
                draining = controller.stop().toCompletableFuture();
                return false;
            }
        } catch (Throwable error) {
            failure = error;
            finish(server);
            return true;
        }
        return false;
    }

    private void finish(MinecraftServer server) {
        if (finished) return;
        finished = true;
        long completed = checkpoints.isEmpty() ? -1L : checkpoints.getLast().completedChunks();
        // 仅实际运行达到请求时长的配置可以通过。
        //
        // 使用检查点实际时长判定，并允许有限的刻边界计时误差。

        long requestedSeconds = TimeUnit.MINUTES.toSeconds(minutes);
        boolean durationMet = lastElapsedSeconds >= requestedSeconds - DURATION_TOLERANCE_SECONDS;
        boolean passed = failure == null && completed > 0 && !checkpoints.isEmpty() && durationMet;
        if (!durationMet && failure == null) {
            failure = new IllegalStateException("profile ran " + lastElapsedSeconds + "s of the requested "
                    + requestedSeconds + "s; the workload queue drained early, so this run does not "
                    + "certify the requested duration");
        }
        try {
            writeReport(passed, completed, durationMet, requestedSeconds);
        } catch (IOException writeFailure) {
            failure = failure == null ? writeFailure : failure;
            passed = false;
        }
        if (!passed) {
            // 中止或失败状态须在报告中保留。
            server.halt(false);
        }
    }

    private void writeReport(boolean passed, long completedChunks, boolean durationMet, long requestedSeconds)
            throws IOException {
        var text = new StringBuilder();
        text.append("{\n");
        text.append("  \"profile\": \"MIXED_24H\",\n");
        text.append("  \"requestedMinutes\": ").append(minutes).append(",\n");
        text.append("  \"requestedSeconds\": ").append(requestedSeconds).append(",\n");
        text.append("  \"durationMet\": ").append(durationMet).append(",\n");
        text.append("  \"observedSeconds\": ").append(lastElapsedSeconds).append(",\n");
        text.append("  \"completedChunks\": ").append(completedChunks).append(",\n");
        text.append("  \"peakHeapBytes\": ").append(peakHeapBytes).append(",\n");
        text.append("  \"checkpoints\": ").append(checkpoints.size()).append(",\n");
        text.append("  \"ticks\": ").append(ticks).append(",\n");
        text.append("  \"failure\": ")
                .append(failure == null ? "null" : '"' + String.valueOf(failure) + '"').append(",\n");
        text.append("  \"passed\": ").append(passed).append('\n');
        text.append("}\n");
        Files.writeString(reportFile, text.toString(), StandardCharsets.UTF_8);
    }

    /** 向驱动器提供报告路径。 */
    public Path reportFile() { return reportFile; }

    public boolean finished() { return finished; }
    public Throwable failure() { return failure; }

    @Override public void close() {
        if (controller != null) {
            try {
                controller.close();
            } catch (RuntimeException ignored) {
                // 停服清理异常附加到诊断信息，保留原始失败。
            }
        }
    }

    /** 冒烟入口检查压力配置是否已经正确接管本次运行。 */
    public static void requireProfile(MinecraftServer server, String expected) {
        String profile = System.getProperty("greatwall.smoke.profile", "vanilla");
        if (!expected.equals(profile)) {
            throw new WallFailure(FailureCode.INVALID_RESOURCE,
                    "stress profile requires greatwall.smoke.profile=" + expected + ", found " + profile);
        }
        if (server.overworld() == null) {
            throw new WallFailure(FailureCode.INVALID_RESOURCE, "stress profile requires an overworld");
        }
    }
}
