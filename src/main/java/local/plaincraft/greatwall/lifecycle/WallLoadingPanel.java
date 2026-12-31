package local.plaincraft.greatwall.lifecycle;

import java.util.Locale;
import net.minecraft.network.chat.Component;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress.Snapshot;
import local.plaincraft.greatwall.lifecycle.PrewarmProgress.Stage;

/** 只读取一次预热快照。阶段切换时同时替换标题、计数和详情，避免把上一阶段的分母带到下一阶段。 */
public record WallLoadingPanel(Component heading, Component primary, Component secondary,
        Row first, Row second, Component operation) {
    private static final String PREFIX = "plaincraft.great_wall.loading_progress.panel.";

    public record Row(Component label, Component value) {}

    public static Component text(String key, Object... args) {
        return Component.translatable(PREFIX + key, args);
    }

    private static Row row(String label, String value, Object... args) {
        return new Row(text(label), text(value, args));
    }

    private static String number(long value) {
        return value < 1000 ? Long.toString(value) : String.format(Locale.ROOT, "%,d", value);
    }

    /** 只有已知总量时才显示分数，绿色只用于已经处理的部分。 */
    private static Component count(String key, long done, long total) {
        if (total <= 0) return text(key, number(done));
        return text(key, Component.literal(number(done)).withStyle(style -> style.withColor(0x7FD07F))
                .append(Component.literal(" / " + number(total)).withStyle(style -> style.withColor(0xF0E6CC))));
    }

    public static String clock(long millis) {
        long seconds = Math.max(0L, millis) / 1000;
        return (seconds < 600 ? "0" : "") + seconds / 60 + ":" + (seconds % 60 < 10 ? "0" : "") + seconds % 60;
    }

    private static Component name(String suffix) {
        return Component.translatable("plaincraft.great_wall.loading_progress." + suffix);
    }

    public static Component summary(Snapshot s) {
        if (s.failed()) return text("stopped");
        return text(s.finished() ? "total" : "estimate", s.overallPercent());
    }

    public static WallLoadingPanel from(Snapshot s) {
        WallLoadingPanel current = switch (s.stage()) {
            case ROOT_SEARCH -> root(s);
            case STRUCTURE_SCAN -> scan(s);
            case PREWARM, FINE_SAMPLE -> terrain(s);
            case COMPILE -> compile(s);
            case DONE, BACKFILL -> protection(s);
        };
        if (!s.failed()) return current;
        return new WallLoadingPanel(text("failed", current.heading), current.primary, current.secondary,
                new Row(text("stoppedAt"), current.operation), current.first, text("seeLog"));
    }

    private static WallLoadingPanel root(Snapshot s) {
        var details = s.details();
        int phase = s.rootPhase();
        var title = name("root." + PrewarmUiModel.rootStep(phase));
        boolean macro = phase == PrewarmProgress.ROOT_MACRO_SURVEY;
        var progress = switch (phase) {
            case PrewarmProgress.ROOT_MACRO_SURVEY -> count("grid", s.rootCandidate(), s.rootTotal());
            case 0 -> count("origins", s.rootCandidate(), s.rootTotal());
            case 4 -> count("checked", s.structureCandidate(), s.structureTotal());
            default -> text("screened", number(details.candidates()));
        };
        var second = macro && s.rootTotal() > 0 ? text("left", number(s.rootTotal() - s.rootCandidate()))
                : text("selected", number(details.shortlisted()));
        var detail = s.rootTotal() > 0 && phase > 0 && !macro
                ? row("review", "work", number(s.rootCandidate()), number(s.rootTotal()))
                : row("scope", "terrain");
        return new WallLoadingPanel(title, progress, second, detail, row("method", "landFirst"),
                text(macro ? "surveyOp" : "chooseOp"));
    }

    private static WallLoadingPanel scan(Snapshot s) {
        var origin = s.details().origin();
        Row position = origin == null ? row("scope", "terrain")
                : row("origin", "point", origin.x(), origin.y(), origin.z());
        return new WallLoadingPanel(text("scan"), s.subTotal() > 0
                ? count("checked", s.subDone(), s.subTotal()) : text("chosen"),
                text("area", number(s.details().segments())), position, row("protection", "policy"), text("scanOp"));
    }

    private static WallLoadingPanel terrain(Snapshot s) {
        var probe = s.subFor(Stage.PREWARM);
        var fine = s.subFor(Stage.FINE_SAMPLE);
        var segments = count("planned", s.completed(), s.total());
        if (s.stage() == Stage.PREWARM || fine[0] == 0 && s.completed() < s.total()) {
            return new WallLoadingPanel(text("plan"), segments, text("inspected", number(probe[1])),
                    row("planTime", "elapsed", clock(s.workElapsedMillis(Stage.PREWARM))),
                    row("reuse", "reuseDetail", number(s.details().columnHits()), number(probe[0])), text("planOp"));
        }
        // 早期切片只覆盖已定线段。整窗并集冻结前，旧预估列数不能充当整线分母。
        if (s.completed() < s.total() || fine[1] <= 0 || fine[0] > fine[1]) {
            return new WallLoadingPanel(text("overlap"), segments, text("sampled", number(fine[0])),
                    row("routes", "inProgress", number(probe[1]), s.total() - s.completed()),
                    row("fineScope", "slices", number(s.details().pendingSlices())), text("overlapOp"));
        }
        long elapsed = s.workElapsedMillis(Stage.FINE_SAMPLE);
        var speed = elapsed < 1000 || fine[0] == 0 ? row("fineTime", "elapsed", clock(elapsed))
                : row("speed", "rate", number(Math.round(fine[0] * 1000.0 / elapsed)), clock(elapsed));
        return new WallLoadingPanel(text("fine"), count("columns", fine[0], fine[1]),
                text("remainingColumns", number(fine[1] - fine[0])),
                row("plan", "coverage", s.completed(), s.total(), number(probe[1])), speed, text("fineOp"));
    }

    private static WallLoadingPanel compile(Snapshot s) {
        var cap = s.cap();
        var checked = row("cap", "summary", cap.pass(), s.details().rounds(), number(s.details().supplementColumns()));
        var fine = row("fine", "fineResult", number(s.subFor(Stage.FINE_SAMPLE)[0]));
        var elapsed = row("stepTime", "elapsed", clock(s.compileStepElapsedMillis()));
        return switch (s.compileStep()) {
            case CAP_EVIDENCE -> cap.round() > 0
                    ? new WallLoadingPanel(text("refill"), count("roundColumns", cap.completed(), cap.requested()),
                            text("remainingColumns", number(cap.requested() - cap.completed())),
                            row("inspection", "round", cap.pass(), cap.round(), number(cap.reused())), fine, text("refillOp"))
                    : new WallLoadingPanel(name("compile.cap_evidence"), count("examined", cap.inspected(), cap.segments()),
                            text("pass", cap.pass()), fine, row("inspection", "checking"), text("checkOp"));
            case PUBLISH_CHUNKS -> {
                // 先算完的区块可在后续区块编译时写盘。编译数与已发布数始终分开。
                boolean writing = s.subTotal() > 0 && s.compiled() >= s.subTotal();
                int done = writing ? s.subDone() : s.compiled();
                int restored = s.details().restoredPlans();
                if (restored > 0) {
                    yield new WallLoadingPanel(text(writing ? "publish" : "restore"),
                            count(writing ? "published" : "prepared", done, s.subTotal()),
                            text("remainingPlans", number(s.subTotal() - done)), checked,
                            row("plans", "reuseCounts", number(restored), number(s.subDone())),
                            text(writing ? "publishOp" : "restoreOp"));
                }
                yield new WallLoadingPanel(text(writing ? "publish" : "compile"),
                        count(writing ? "published" : "compiled", done, s.subTotal()),
                        s.subTotal() > 0 ? text("remainingPlans", number(s.subTotal() - done)) : text("counting"),
                        checked, row("plans", "planCounts", number(s.compiled()), number(s.subDone()), number(s.total())),
                        text(writing ? "publishOp" : "compileOp"));
            }
            default -> new WallLoadingPanel(name("compile." + s.compileStep().name().toLowerCase(Locale.ROOT)),
                    count("planned", s.completed(), s.total()), text("sampled", number(s.subFor(Stage.FINE_SAMPLE)[0])),
                    fine, elapsed, text(switch (s.compileStep()) {
                        case ASSEMBLE_WINDOW -> "joinOp";
                        case HEIGHT_ENVELOPE -> "gradeOp";
                        default -> "freezeOp";
                    }));
        };
    }

    private static WallLoadingPanel protection(Snapshot s) {
        int[] plans = s.subFor(Stage.COMPILE);
        if (s.finished() && !s.failed()) {
            return new WallLoadingPanel(text("done"), count("published", plans[0], plans[1]),
                    text("area", s.total()), row("fine", "fineResult", number(s.subFor(Stage.FINE_SAMPLE)[0])),
                    row("queue", "queueInfo", number(plans[0])), text("handoff"));
        }
        return new WallLoadingPanel(text("guard"), count("verified", s.subDone(), s.subTotal()),
                s.subTotal() > 0 ? text("left", number(s.subTotal() - s.subDone())) : text("counting"),
                row("plans", "saved", number(plans[0]), s.total()), row("protection", "footprint"), text("guardOp"));
    }

    public static Row sampling(Snapshot s) {
        String key = switch (s.stage()) {
            case ROOT_SEARCH, STRUCTURE_SCAN -> "land";
            case PREWARM -> "columnsMode";
            case FINE_SAMPLE -> "natural";
            case COMPILE -> s.compileStep() == PrewarmProgress.CompileStep.CAP_EVIDENCE ? "onDemand" : "reuseFine";
            case BACKFILL, DONE -> "sampledAll";
        };
        return row("sampling", key);
    }

    public static Row workers(Snapshot s) {
        return s.activeLanes() < 0 ? row("workers", "lanes", s.lanes())
                : row("workers", "active", s.activeLanes(), s.lanes());
    }
}
