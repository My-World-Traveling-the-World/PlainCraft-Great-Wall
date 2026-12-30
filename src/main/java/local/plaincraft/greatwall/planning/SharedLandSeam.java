package local.plaincraft.greatwall.planning;

import java.util.Map;
import java.util.function.LongPredicate;

/**
 * 相邻锚点先各自认证岸线，再把偏移投影到共同可达的包络。
 * 两端各留十六格直段后，每段允许1664格横移，逐格航向仍小于40度。
 * 岸线偏移不超过1512格，因此两段以外的锚点不会收紧包络，只需固定的三个锚点。
 */
final class SharedLandSeam {
    static final int MAX_CHANGE = 1664;
    private final long boundary;
    private final Map<Long, Integer> evidence;
    private final LongPredicate inside;
    private final boolean crossSeam;
    private final boolean prune;
    private final int oceanLimit;
    private long sampling;
    private LandSeam seam;

    SharedLandSeam(long boundary, Map<Long, Integer> evidence, LongPredicate inside, boolean crossSeam, boolean prune,
                   int oceanLimit) {
        this.boundary = boundary;
        this.evidence = evidence;
        this.inside = inside;
        this.crossSeam = crossSeam;
        this.prune = prune;
        this.oceanLimit = oceanLimit;
        evidence.putIfAbsent(0L, 0);
        next();
    }

    boolean done() { return seam == null; }
    long boundary() { return sampling; }
    int along() { return seam.along(); }
    int across() { return seam.across(); }

    void accept(int ground, boolean blocked, boolean wet, boolean ocean) {
        if (seam.accept(ground, blocked, wet, ocean)) {
            evidence.put(sampling, seam.result());
            next();
        }
    }

    private void next() {
        if (!evidence.containsKey(boundary)) {
            sampling = boundary;
            seam = new LandSeam(crossSeam, prune, oceanLimit);
            return;
        }
        // 中轴附近已能接入任意最远岸线，平原和全湿海域不必多扫相邻锚点。
        if (Math.abs(evidence.get(boundary)) <= MAX_CHANGE - LandSeam.MAX_OFFSET) {
            seam = null;
            return;
        }
        for (long index = Math.max(0, boundary - 1); index <= boundary + 1; index++) {
            if (!inside.test(index) || evidence.containsKey(index)) continue;
            sampling = index;
            seam = new LandSeam(crossSeam, prune, oceanLimit);
            return;
        }
        seam = null;
    }

    int result() {
        int lower = evidence.get(boundary), upper = lower;
        for (long index = Math.max(0, boundary - 1); index <= boundary + 1; index++) {
            if (!inside.test(index)) continue;
            Integer preferred = evidence.get(index);
            if (preferred == null) continue;
            int reach = Math.toIntExact(Math.abs(index - boundary) * MAX_CHANGE);
            lower = Math.max(lower, preferred - reach);
            upper = Math.min(upper, preferred + reach);
        }
        // 取上下包络的中点，邻段请求顺序、采样分片和横轴镜像都不会改变结果。
        return (lower + upper) / 2;
    }
}
