package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.LinkedHashSet;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import org.junit.jupiter.api.Test;

/** 与正式候选轮询组合，确认单刻限速不会丢掉长走廊后面的请求。 */
class WallBackfillRequestsTest {
    @Test void everyTickHasOneAttemptAndAllPendingChunksEventuallyGetRequested() {
        var candidates = new BackfillCandidateSelection();
        var pending = new LinkedHashSet<ChunkKey>();
        for (int i = 0; i < 137; i++) pending.add(new ChunkKey("minecraft:overworld", i, 0));
        var requested = new HashSet<ChunkKey>();
        for (int tick = 0; tick < 500 && requested.size() < pending.size(); tick++) {
            var budget = new WallBackfillSlice.Requests();
            int before = requested.size();
            var batch = candidates.next(pending, 64, true, 8, 8, () -> false);
            candidates.inspect(batch, () -> false, key -> {
                if (!requested.contains(key) && budget.claim()) assertTrue(requested.add(key));
                return false;
            });
            assertTrue(requested.size() - before <= 1);
        }
        assertEquals(pending, requested);
        assertEquals(137, pending.size(), "请求不代表施工完成");
    }

    @Test void failedAttemptConsumesOnlyThisTickAndDoesNotBlockLoadedWork() {
        var budget = new WallBackfillSlice.Requests();
        assertTrue(budget.claim());
        assertFalse(budget.claim(), "请求失败也不能同刻重发昂贵操作");
        assertTrue(new WallBackfillSlice.Requests().claim(), "下刻可以继续主动施工");
        var candidates = new BackfillCandidateSelection();
        var keys = java.util.List.of(new ChunkKey("minecraft:overworld", 0, 0),
                new ChunkKey("minecraft:overworld", 1, 0));
        var visited = new java.util.ArrayList<ChunkKey>();
        candidates.inspect(keys, () -> false, key -> {
            visited.add(key);
            if (key.x() == 0) {
                assertFalse(budget.claim());
                return false;
            }
            return true;
        });
        assertEquals(keys, visited, "额度只限制主动请求，已加载区块仍能开始施工");
    }
}
