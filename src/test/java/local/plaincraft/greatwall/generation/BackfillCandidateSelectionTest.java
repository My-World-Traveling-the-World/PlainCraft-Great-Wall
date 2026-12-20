package local.plaincraft.greatwall.generation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import local.plaincraft.greatwall.model.WallTypes.ChunkKey;
import org.junit.jupiter.api.Test;

/** 与完整稳定排序对照，并用施工入口同一轮询逻辑检查缺块、缺计划和预算中断。 */
class BackfillCandidateSelectionTest {
    @Test void heapAndSmallQueueKeepExactStablePrefix() {
        var random = new Random(39551);
        for (int n : new int[]{1, 63, 64, 65, 512, 4096}) {
            var input = new ArrayList<ChunkKey>();
            for (int i = 0; i < n; i++) {
                input.add(new ChunkKey("minecraft:overworld", random.nextInt(2000) - 1000, random.nextInt(2000) - 1000));
            }
            for (int run = 0; run < 40; run++) {
                double cx = random.nextInt(5000) - 2500;
                double cz = random.nextInt(5000) - 2500;
                var expected = new ArrayList<>(input);
                expected.sort(Comparator.comparingDouble(key -> {
                    double dx = (key.x() << 4) + 8 - cx;
                    double dz = (key.z() << 4) + 8 - cz;
                    return dx * dx + dz * dz;
                }));
                var actual = BackfillCandidateSelection.select(input, 64, true, cx, cz);
                assertEquals(Math.min(64, n), actual.size());
                assertEquals(expected.subList(0, Math.min(64, n)), actual);
            }
        }
    }

    @Test void tiedDistancesKeepEncounterOrderAndNoPlayerKeepsUnsortedPrefix() {
        var tied = new ArrayList<ChunkKey>();
        for (int i = 0; i < 200; i++) {
            tied.add(new ChunkKey("fixture:dimension_" + i, i % 2 == 0 ? -1 : 0, i % 2 == 0 ? 0 : -1));
        }
        assertEquals(tied.subList(0, 64), BackfillCandidateSelection.select(tied, 64, true, 0, 0));
        Collections.reverse(tied);
        assertEquals(tied.subList(0, 64), BackfillCandidateSelection.select(tied, 64, false, 900, 700));
        assertEquals(List.of(), BackfillCandidateSelection.select(tied, 0, true, 0, 0));
        assertEquals(List.of(), BackfillCandidateSelection.select(List.of(), 64, true, 0, 0));
    }

    @Test void unloadedAndPlanlessPrefixesCannotBlockLoadedChunks() {
        var selection = new BackfillCandidateSelection();
        var pending = corridor(131);
        var started = new ArrayList<ChunkKey>();
        var reads = new LinkedHashSet<ChunkKey>();
        for (int round = 0; round < 3; round++) {
            var candidates = selection.next(pending, 64, true, 8, 8, () -> false);
            int inspected = selection.inspect(candidates, () -> false, key -> {
                if (key.x() < 64) return false;
                if (key.x() < 128) {
                    assertTrue(reads.add(key), "本轮已提交的异步读取无需重复提交");
                    return false;
                }
                started.add(key);
                return true;
            });
            assertEquals(round < 2 ? 64 : 1, inspected);
        }
        assertEquals(64, reads.size());
        assertEquals(List.of(key(128)), started, "越过两个不可施工的前缀后优先施工最近可用块");
        assertEquals(131, pending.size(), "暂缓或开始施工都不能冒充完工");

        pending.remove(key(128));
        selection.ready(key(80));
        selection.ready(key(9));
        assertEquals(List.of(key(9), key(80), key(129), key(130)),
                selection.next(pending, 64, true, 8, 8, () -> false), "已加载和计划回执可立即恢复就近优先");
    }

    @Test void withoutPlayersTheSixtyFifthChunkStillGetsAChance() {
        var selection = new BackfillCandidateSelection();
        var pending = corridor(65);
        var checked = new LinkedHashSet<ChunkKey>();
        for (int i = 0; i < 2; i++) {
            var candidates = selection.next(pending, 64, false, 0, 0, () -> false);
            selection.inspect(candidates, () -> false, key -> {
                assertTrue(checked.add(key));
                return key.x() == 64;
            });
        }
        assertEquals(pending, checked);
        pending.remove(key(64));
        assertEquals(64, selection.next(pending, 64, false, 0, 0, () -> false).size(), "一轮结束后缺项可重试");
    }

    @Test void exhaustedTimeDefersOnlyCheckedKeysAndReopenRebuildsPriority() {
        var selection = new BackfillCandidateSelection();
        var pending = corridor(130);
        var first = selection.next(pending, 64, true, 8, 8, () -> false);
        assertEquals(0, selection.inspect(first, () -> true, key -> fail("预算耗尽后不得查块")));
        assertTrue(selection.hasContinuation());
        assertEquals(first, selection.next(pending, 64, true, 8, 8, () -> fail("已排序不得重扫")));
        assertFalse(selection.hasContinuation());
        var checked = new ArrayList<ChunkKey>();
        assertEquals(3, selection.inspect(first, () -> checked.size() == 3, key -> {
            checked.add(key);
            return false;
        }));
        assertEquals(first.subList(0, 3), checked);
        assertEquals(key(3), selection.next(pending, 64, true, 8, 8, () -> false).getFirst());
        assertEquals(key(129), selection.next(pending, 64, true, 129 * 16 + 8, 8, () -> false).getFirst(),
                "玩家移动后按新位置选择未检查的区块");
        var reopened = new BackfillCandidateSelection();
        assertEquals(first, reopened.next(pending, 64, true, 8, 8, () -> false), "重开时从待建实况重新排序");
    }

    @Test void smallQueuesCycleEvenWhenNoPlanReturns() {
        var selection = new BackfillCandidateSelection();
        var pending = corridor(5);
        var first = selection.next(pending, 64, true, 8, 8, () -> false);
        for (int i = 0; i < 3; i++) {
            var batch = selection.next(pending, 64, true, 8, 8, () -> false);
            assertEquals(first, batch);
            assertFalse(batch.isEmpty());
            assertEquals(5, selection.inspect(batch, () -> false, key -> false));
        }
    }

    @Test void scanResumesAtBudgetBoundaryWithoutChangingTheNearestPrefix() {
        var selection = new BackfillCandidateSelection();
        var pending = corridor(4096);
        var expected = BackfillCandidateSelection.select(pending, 64, true, 30000, 8);
        for (int tick = 0; tick < 64; tick++) {
            var checks = new AtomicInteger();
            var batch = selection.next(pending, 64, true, 30000 + tick * 100, 8,
                    () -> checks.getAndIncrement() >= 1);
            assertEquals(tick < 63, selection.hasContinuation());
            assertEquals(tick < 63 ? List.of() : expected, batch);
        }
        assertEquals(key(0), selection.next(pending, 64, true, 8, 8, () -> false).getFirst(),
                "下轮跟随玩家新位置");
    }

    @Test void resumedBatchExcludesRetiredKeysAndNextRoundSeesNewOwners() {
        var selection = new BackfillCandidateSelection();
        Set<ChunkKey> pending = ConcurrentHashMap.newKeySet();
        pending.addAll(corridor(256));
        var retired = pending.iterator().next();
        var checks = new AtomicInteger();
        var first = selection.next(pending, 64, true, retired.x() * 16 + 8, 8,
                () -> checks.incrementAndGet() > 1);
        assertTrue(first.isEmpty());
        assertTrue(selection.hasContinuation());
        pending.remove(retired);
        pending.add(key(-1));
        var resumed = selection.next(pending, 64, true, 0, 0, () -> false);
        assertFalse(resumed.isEmpty());
        assertFalse(resumed.contains(retired));
        assertEquals(key(-1), selection.next(pending, 64, true, -8, 8, () -> false).getFirst());
    }

    private static Set<ChunkKey> corridor(int size) {
        var pending = new LinkedHashSet<ChunkKey>();
        for (int i = 0; i < size; i++) pending.add(key(i));
        return pending;
    }

    private static ChunkKey key(int x) {
        return new ChunkKey("minecraft:overworld", x, 0);
    }
}
