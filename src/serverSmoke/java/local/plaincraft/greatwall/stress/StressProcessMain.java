package local.plaincraft.greatwall.stress;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * 压力配置参数的独立校验入口，输出服务端夹具将读取的完整属性。
 * 根目录须位于隔离压力测试目录内，并包含隔离世界标记。
 */
public final class StressProcessMain {
    private static final String MARKER = "greatwall_test_world";
    private static final long MINUTES_MAX = 24L * 60L;

    private StressProcessMain() {}

    public static void main(String[] args) throws Exception {
        Path workspace = Path.of("").toAbsolutePath().normalize();
        Path root = null;
        long minutes = -1L;
        for (int index = 0; index < args.length; index++) {
            switch (args[index]) {
                case "--root" -> root = Path.of(requireValue(args, ++index, "--root"));
                case "--minutes" -> minutes = parseMinutes(requireValue(args, ++index, "--minutes"));
                default -> throw new IllegalArgumentException("unknown argument: " + args[index]);
            }
        }
        if (root == null) throw new IllegalArgumentException("--root is required");
        if (minutes <= 0) throw new IllegalArgumentException("--minutes is required and must be positive");
        if (!root.isAbsolute()) throw new IllegalArgumentException("root must be absolute: " + root);
        // 仅接纳隔离冒烟子目录，约束测试写入范围。

        Path smokeRuns = workspace.resolve("build").resolve("run").normalize();
        Path normalized = root.normalize();
        if (!normalized.startsWith(smokeRuns) || normalized.equals(smokeRuns)) {
            throw new IllegalArgumentException("root must be a strict descendant of " + smokeRuns);
        }
        Path marker = normalized.resolve(MARKER);
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("isolated test-world marker missing at " + marker);
        }
        // 输出待转交的属性，由构建任务传入实际服务端子进程。

        System.out.println("STRESS_PROFILE_VALIDATED root=" + normalized + " minutes=" + minutes
                + " mode=MIXED_24H requires=-Dgreatwall.s5.stress=true -Dgreatwall.stress.minutes=" + minutes);
    }

    private static String requireValue(String[] args, int index, String flag) {
        if (index >= args.length) throw new IllegalArgumentException(flag + " requires a value");
        return args[index];
    }

    private static long parseMinutes(String raw) {
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException malformed) {
            throw new IllegalArgumentException("malformed --minutes value: " + raw, malformed);
        }
        if (value <= 0 || value > MINUTES_MAX) {
            throw new IllegalArgumentException("--minutes must be within 1.." + MINUTES_MAX + ", found " + value);
        }
        return value;
    }
}
