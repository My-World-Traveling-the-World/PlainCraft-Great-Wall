package local.plaincraft.greatwall.planning;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
import local.plaincraft.greatwall.model.WallTypes.ColumnSample;
import local.plaincraft.greatwall.model.WallTypes.Quality;
import org.junit.jupiter.api.Test;

/** 验证侧翼抽稀保持中心带、回填不低于两侧实测值，以及水体触发完整断面的规则。探针间的窄特征由对应盲区用例明确覆盖。 */
class FineSamplePlanTest {

    private static final int SIZE = 49;
    private static final FineSamplePlan.Rules AUTO =
            new FineSamplePlan.Rules(FineSamplePlan.Mode.AUTO, 2, 3, true, 12);

    @Test
    void coreBandIsNeverThinnedAndBothEdgesAreAlwaysProbed() {
        var order = new ArrayList<Integer>();
        run(new FineSamplePlan(SIZE, AUTO), flat(70), none(), order);
        for (int slot = 0; slot < SIZE; slot++) {
            if (Math.abs(slot - SIZE / 2) <= 12 || slot == 0 || slot == SIZE - 1) {
                assertTrue(order.contains(slot), "core or edge slot must be probed: " + slot);
            }
        }
    }

    @Test
    void flatTerrainThinsTheFlanksButKeepsEveryCentreColumnExact() {
        int[] terrain = flat(70);
        var order = new ArrayList<Integer>();
        int[] emitted = run(new FineSamplePlan(SIZE, AUTO), terrain, none(), order);
        assertArrayEquals(terrain, emitted, "a flat cross-section must come out unchanged");
        assertTrue(order.size() < SIZE, "a flat cross-section must probe fewer than every column");
        // 侧翼每两列采一次，中心带保持完整。
        assertTrue(order.size() <= 38, "only the flanks may thin (core 25 + even flank columns)");
    }

    @Test
    void filledColumnsAreNeverBelowEitherProbedNeighbour() {
        int[] terrain = new int[SIZE];
        for (int slot = 0; slot < SIZE; slot++) terrain[slot] = 64 + (slot % 7) * 3;
        var order = new ArrayList<Integer>();
        int[] emitted = run(new FineSamplePlan(SIZE, AUTO), terrain, none(), order);
        for (int slot = 0; slot < SIZE; slot++) {
            if (order.contains(slot)) {
                assertEquals(terrain[slot], emitted[slot], "a probed column keeps its exact height");
                continue;
            }
            int left = nearest(order, slot, -1);
            int right = nearest(order, slot, +1);
            assertTrue(left >= 0 && right >= 0, "a fill always has probed neighbours on both sides");
            int floor = Math.max(terrain[left], terrain[right]);
            assertEquals(floor, emitted[slot], "a fill takes the maximum of its probed neighbours");
            assertTrue(emitted[slot] >= terrain[left] && emitted[slot] >= terrain[right],
                    "never shave: the fill is not below either probed neighbour");
        }
    }

    @Test
    void aHeightsStepOnTheFlankIsProbedNotFilled() {
        int[] terrain = flat(70);
        terrain[4] = 85;                    // 在已采侧翼第 4、6 列之间设置断崖。
        var order = new ArrayList<Integer>();
        int[] emitted = run(new FineSamplePlan(SIZE, AUTO), terrain, none(), order);
        assertTrue(order.contains(5), "the midpoint of a stepped pair must be probed");
        assertEquals(85, emitted[4], "the cliff top is exact");
        assertEquals(70, emitted[5], "the refined midpoint reports the real terrain there");
        assertEquals(70, emitted[3], "a stepped gap is probed outright, not filled, so it reports real terrain");
    }

    @Test
    void waterEscalatesTheWholeCrossSectionAndNeverGetsFilled() {
        boolean[] water = new boolean[SIZE];
        water[2] = true;
        var order = new ArrayList<Integer>();
        var plan = new FineSamplePlan(SIZE, AUTO);
        int[] emitted = run(plan, flat(70), water, order);
        assertTrue(plan.escalated(), "water must escalate the cross-section");
        assertEquals(SIZE, order.size(), "an escalated cross-section probes every column");
        assertEquals(OptionalInt.of(63), plan.column(2).waterTopY(), "the water column keeps its level");
        for (int slot = 0; slot < SIZE; slot++) {
            if (slot == 2) continue;
            assertTrue(plan.column(slot).waterTopY().isEmpty(),
                    "no other column may invent a water level: " + slot);
        }
        assertEquals(70, emitted[0]);
    }

    @Test
    void carriedWaterEscalatesBeforeAnyProbeOfThisSectionSeesIt() {
        // 前断面已因水体加密时，下一断面应继承加密状态。
        var order = new ArrayList<Integer>();
        var plan = new FineSamplePlan(SIZE, AUTO, true);
        run(plan, flat(70), none(), order);
        assertTrue(plan.escalated(), "a carried escalation must not be forgotten");
        assertEquals(SIZE, order.size(), "a carried cross-section probes every column");
    }

    @Test
    void theScheduleIsAPureFunctionOfTheProbedValues() {
        int[] terrain = new int[SIZE];
        for (int slot = 0; slot < SIZE; slot++) terrain[slot] = 60 + (slot * slot) % 13;
        var first = new ArrayList<Integer>();
        var second = new ArrayList<Integer>();
        int[] a = run(new FineSamplePlan(SIZE, AUTO), terrain, none(), first);
        int[] b = run(new FineSamplePlan(SIZE, AUTO), terrain, none(), second);
        assertEquals(first, second, "same terrain must yield the same probe order");
        assertArrayEquals(a, b, "same terrain must yield the same emitted columns");
    }

    @Test
    void fullModeStillProbesEveryColumn() {
        var order = new ArrayList<Integer>();
        var plan = new FineSamplePlan(SIZE, FineSamplePlan.Rules.full());
        run(plan, flat(70), none(), order);
        assertEquals(SIZE, order.size(), "FULL must behave exactly like the old fixed sweep");
        assertFalse(plan.escalated(), "FULL never needs to escalate");
    }


    private static int[] run(FineSamplePlan plan, int[] terrain, boolean[] water, List<Integer> order) {
        int[] emitted = new int[terrain.length];
        int slot;
        while ((slot = plan.nextSlot()) >= 0) {
            order.add(slot);
            plan.record(slot, sample(terrain, water, slot));
        }
        assertTrue(plan.probingDone(), "probing must be finished before columns are read");
        for (int i = 0; i < terrain.length; i++) emitted[i] = plan.column(i).groundTopY();
        return emitted;
    }

    private static ColumnSample sample(int[] terrain, boolean[] water, int slot) {
        boolean wet = water != null && water[slot];
        return new ColumnSample(terrain[slot],
                wet ? OptionalInt.of(63) : OptionalInt.empty(),
                wet ? OptionalInt.of(62) : OptionalInt.empty(),
                "minecraft:plains", Quality.REFERENCE, false);
    }

    private static int nearest(List<Integer> order, int slot, int direction) {
        for (int i = slot + direction; i >= 0 && i < SIZE; i += direction) {
            if (order.contains(i)) return i;
        }
        return -1;
    }

    private static int[] flat(int height) {
        int[] terrain = new int[SIZE];
        java.util.Arrays.fill(terrain, height);
        return terrain;
    }

    private static boolean[] none() { return new boolean[SIZE]; }
}
