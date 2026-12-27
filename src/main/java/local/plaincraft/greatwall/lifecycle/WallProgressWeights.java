package local.plaincraft.greatwall.lifecycle;

/** 把不同单位的完成量折算到同一进度条。权重表示工序份额，耗时由阶段时钟单独记录。 */
final class WallProgressWeights {
    private WallProgressWeights() {}

    static double fraction(int done, int total) {
        return total <= 0 ? 0 : Math.clamp((double) done / total, 0, 1);
    }

    static double root(int phase, int done, int total, int structures, int structureTotal) {
        double step = fraction(done, total);
        return switch (phase) {
            case PrewarmProgress.ROOT_MACRO_SURVEY -> 2 * step;
            case 0 -> (total == 0 ? 0 : 2) + 2 * step;
            case PrewarmProgress.ROOT_ENDPOINT_GROUND -> 4 + 2 * step;
            case PrewarmProgress.ROOT_ENDPOINT_STRUCTURES -> 6;
            case 4 -> 4 + 2 * fraction(structures, structureTotal);
            case 1, 2, 5 -> 6 + step;
            case 3 -> 7;
            default -> 0;
        };
    }

    static int overall(PrewarmProgress.Snapshot s) {
        // 按开局墙钟分配工序份额，分段和精采分别推进，收口至发布保留约三分之一。
        double score = switch (s.stage()) {
            case ROOT_SEARCH -> root(s.rootPhase(), s.rootCandidate(), s.rootTotal(),
                    s.structureCandidate(), s.structureTotal());
            case STRUCTURE_SCAN, FINE_SAMPLE, PREWARM -> {
                var scan = s.subFor(PrewarmProgress.Stage.STRUCTURE_SCAN);
                var fine = s.subFor(PrewarmProgress.Stage.FINE_SAMPLE);
                double scanned = s.stage() == PrewarmProgress.Stage.STRUCTURE_SCAN ? fraction(scan[0], scan[1]) : 1;
                // 初始估计 1 列而缓存已命中多列时，分母尚未建立，不能把整个精采份额算满。
                double sampled = fine[1] <= 1 && fine[0] > 1 ? 0 : fraction(fine[0], fine[1]);
                // 其他段未定线时无法知道有多少列；少量份额来自已完成切片，不拿局部分母推算整窗。
                double sliceCredit = 6 * fraction(s.fineSlicesDone(), s.fineSliceLimit());
                yield 7 + scanned + Math.max(17 * sampled, sliceCredit) + 39 * fraction(s.completed(), s.total());
            }
            case COMPILE -> switch (s.compileStep()) {
                case ASSEMBLE_WINDOW -> 64;
                case HEIGHT_ENVELOPE -> 65;
                case CAP_EVIDENCE -> {
                    int round = s.cap().round();
                    double part = fraction(s.subDone(), s.subTotal());
                    // 断点可能继续退让，当前轮完成后仍须复核。总轮数未知时预留下一轮。
                    yield round == 0 ? 65 + 2 * part : 67 + 7 * (round - 1 + part) / (round + 1.0);
                }
                case FREEZE_PLANS -> 74;
                case PUBLISH_CHUNKS -> 75 + 18 * fraction(s.compiled(), s.subTotal()) + 5 * fraction(s.subDone(), s.subTotal());
            };
            case DONE -> 98 + 2 * fraction(s.subDone(), s.subTotal());
            case BACKFILL -> 99;
        };
        // 保护清单的最后一项也可能读失败，只有成功终态才能提供最后一分。
        return Math.min(99, (int) Math.floor(score));
    }
}
