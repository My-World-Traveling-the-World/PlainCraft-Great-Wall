package local.plaincraft.greatwall.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicLongArray;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 验证重复阶段上报保持原计时起点，阶段切换及会话结束时正确结算。 */
final class WallStartupAccountTest {
    @BeforeEach
    @AfterEach
    void clear() {
        PrewarmProgress.clear();
    }

    @Test
    void aRepeatedStageCallIsAProgressTickNotATransition() throws Exception {
        PrewarmProgress.beginRootSearch(2);
        PrewarmProgress.setStage(PrewarmProgress.Stage.STRUCTURE_SCAN);
        var nanosField = PrewarmProgress.class.getDeclaredField("STAGE_NANOS");
        nanosField.setAccessible(true);
        var nanos = (AtomicLongArray) nanosField.get(null);
        var sinceField = PrewarmProgress.class.getDeclaredField("stageSinceNanos");
        sinceField.setAccessible(true);
        long since = System.nanoTime() - 1_000_000_000L;
        long settled = 2_000_000L;
        long root = nanos.get(PrewarmProgress.Stage.ROOT_SEARCH.ordinal());
        nanos.set(PrewarmProgress.Stage.STRUCTURE_SCAN.ordinal(), settled);
        sinceField.setLong(null, since);

        // 重复进度上报应保留该阶段的原计时起点。
        PrewarmProgress.setStage(PrewarmProgress.Stage.STRUCTURE_SCAN);
        PrewarmProgress.setStage(PrewarmProgress.Stage.STRUCTURE_SCAN);
        assertEquals(since, sinceField.getLong(null));
        assertEquals(settled, nanos.get(PrewarmProgress.Stage.STRUCTURE_SCAN.ordinal()));

        PrewarmProgress.setStage(PrewarmProgress.Stage.FINE_SAMPLE);
        long nextSince = sinceField.getLong(null);
        long expected = settled + Math.max(0L, nextSince - since);
        assertEquals(expected, nanos.get(PrewarmProgress.Stage.STRUCTURE_SCAN.ordinal()));
        assertEquals(expected / 1_000_000L,
                PrewarmProgress.accountedMillis(PrewarmProgress.Stage.STRUCTURE_SCAN));
        assertEquals(root, nanos.get(PrewarmProgress.Stage.ROOT_SEARCH.ordinal()));
        assertEquals(0L, nanos.get(PrewarmProgress.Stage.FINE_SAMPLE.ordinal()));

        PrewarmProgress.setStage(PrewarmProgress.Stage.FINE_SAMPLE);
        assertEquals(nextSince, sinceField.getLong(null));
        assertEquals(expected, nanos.get(PrewarmProgress.Stage.STRUCTURE_SCAN.ordinal()));
    }

    @Test
    void finishChargesTheRunningStageAndClosesTheAccount() throws Exception {
        PrewarmProgress.beginRootSearch(2);
        PrewarmProgress.setStage(PrewarmProgress.Stage.COMPILE);
        var nanosField = PrewarmProgress.class.getDeclaredField("STAGE_NANOS");
        nanosField.setAccessible(true);
        var nanos = (AtomicLongArray) nanosField.get(null);
        var sinceField = PrewarmProgress.class.getDeclaredField("stageSinceNanos");
        sinceField.setAccessible(true);
        for (var stage : PrewarmProgress.Stage.values()) nanos.set(stage.ordinal(), stage.ordinal() + 1L);
        long root = nanos.get(PrewarmProgress.Stage.ROOT_SEARCH.ordinal());
        long compileBefore = nanos.get(PrewarmProgress.Stage.COMPILE.ordinal());
        sinceField.setLong(null, System.nanoTime() - 1_000_000_000L);
        PrewarmProgress.finish(false);

        assertTrue(nanos.get(PrewarmProgress.Stage.COMPILE.ordinal()) > compileBefore);
        assertEquals(root, nanos.get(PrewarmProgress.Stage.ROOT_SEARCH.ordinal()));
        assertEquals(0L, sinceField.getLong(null));
        assertFalse(PrewarmProgress.snapshot().active());
        assertTrue(PrewarmProgress.snapshot().failed());

        var charged = new long[nanos.length()];
        for (int i = 0; i < charged.length; i++) charged[i] = nanos.get(i);
        PrewarmProgress.finish(true);
        for (int i = 0; i < charged.length; i++) assertEquals(charged[i], nanos.get(i));
        assertEquals(0L, sinceField.getLong(null));
        assertTrue(PrewarmProgress.snapshot().failed(), "重复结束不能改写首次失败结果");
    }
}
