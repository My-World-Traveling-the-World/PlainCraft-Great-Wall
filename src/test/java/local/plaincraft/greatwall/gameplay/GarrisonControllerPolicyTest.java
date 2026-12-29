package local.plaincraft.greatwall.gameplay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import local.plaincraft.greatwall.generation.TerrainMarkers;
import local.plaincraft.greatwall.model.WallTypes.DecayState;
import local.plaincraft.greatwall.model.WallTypes.Point3i;
import org.junit.jupiter.api.Test;

/** 驻军允许的距离和夜间时段均按实际边界判定。 */
class GarrisonControllerPolicyTest {
    private static GameplayTypes.PolicyInput permissive() {
        return new GameplayTypes.PolicyInput(false, true, true, distanceSquaredAt(32), 18_000L, DecayState.INTACT);
    }

    private static double distanceSquaredAt(double blocks) {
        return blocks * blocks;
    }

    @Test void aFullyPermissiveInputIsAllowed() {
        assertTrue(GarrisonController.allowed(permissive()), "完整楼体、夜间、玩家在激活范围内可以出生");
    }

    @Test void aMobRemovedDuringItsJoinCallbackDoesNotConsumeTheSlot() {
        assertTrue(GarrisonController.landed(true, false, true));
        assertFalse(GarrisonController.landed(false, false, false));
        assertFalse(GarrisonController.landed(true, true, false));
        assertFalse(GarrisonController.landed(true, false, false));
    }

    @Test void onlyTheCurrentUntouchedFloorCanTriggerALookup() {
        var feet = new Point3i(-16, 72, 0);
        var floor = new Point3i(-16, 71, 0);
        var adjacent = new Point3i(-15, 71, 0);
        var ownership = new TerrainMarkers.Ownership(7L, Set.of(floor), Set.of());
        assertTrue(GarrisonController.ownsFloor(feet, 7L, ownership, null));
        assertTrue(GarrisonController.ownsFloor(feet, 7L, ownership, Set.of(adjacent)));
        assertFalse(GarrisonController.ownsFloor(feet, 7L, ownership, Set.of(floor)));
        assertFalse(GarrisonController.ownsFloor(feet, 7L, ownership, Set.of(feet)));
        assertFalse(GarrisonController.ownsFloor(feet, 8L, ownership, null));
        assertFalse(GarrisonController.ownsFloor(feet, 7L, null, null));
        assertFalse(GarrisonController.ownsFloor(new Point3i(-15, 72, 0), 7L, ownership, null));
    }

    @Test void theNightWindowIsRespected() {
        assertTrue(GarrisonController.allowed(withDayTime(13_000L)));
        assertTrue(GarrisonController.allowed(withDayTime(22_999L)));
        assertFalse(GarrisonController.allowed(withDayTime(12_999L)));
        assertFalse(GarrisonController.allowed(withDayTime(23_000L)));
        assertFalse(GarrisonController.allowed(withDayTime(0L)));
        assertFalse(GarrisonController.allowed(withDayTime(6_000L)));
    }

    @Test void theDayTimeWrapsRatherThanEscapingTheWindow() {
        assertTrue(GarrisonController.allowed(withDayTime(24_000L + 18_000L)));
        assertFalse(GarrisonController.allowed(withDayTime(24_000L + 6_000L)));
        assertTrue(GarrisonController.allowed(withDayTime(-6_000L)));
    }

    @Test void theDistanceBandIsTwentyFourToSixtyFourBlocks() {
        assertFalse(GarrisonController.allowed(withDistance(23.999)));
        assertTrue(GarrisonController.allowed(withDistance(24.0)));
        assertTrue(GarrisonController.allowed(withDistance(64.0)));
        assertFalse(GarrisonController.allowed(withDistance(64.001)), "距离平方不能取整后再判定");
        assertFalse(GarrisonController.allowed(withDistance(500.0)));
    }

    @Test void peacefulAndNonSpawningWorldsNeverSpawn() {
        assertFalse(GarrisonController.allowed(new GameplayTypes.PolicyInput(true, true, true,
                distanceSquaredAt(32), 18_000L, DecayState.INTACT)));
        assertFalse(GarrisonController.allowed(new GameplayTypes.PolicyInput(false, false, true,
                distanceSquaredAt(32), 18_000L, DecayState.INTACT)));
    }

    @Test void aSiteWithNoNearbyPlayerNeverSpawns() {
        assertFalse(GarrisonController.allowed(new GameplayTypes.PolicyInput(false, true, false,
                distanceSquaredAt(32), 18_000L, DecayState.INTACT)));
    }

    @Test void onlyIntactOrPartialWallsGarrison() {
        assertTrue(GarrisonController.allowed(withDecay(DecayState.INTACT)));
        assertTrue(GarrisonController.allowed(withDecay(DecayState.PARTIAL)));
        assertFalse(GarrisonController.allowed(withDecay(DecayState.RUIN)));
        assertFalse(GarrisonController.allowed(withDecay(DecayState.BURIED)));
    }

    @Test void thePolicyRejectsMalformedInputRatherThanGuessing() {
        assertThrows(NullPointerException.class, () -> GarrisonController.allowed(null));
        assertThrows(IllegalArgumentException.class, () -> new GameplayTypes.PolicyInput(false, true, true,
                -1L, 18_000L, DecayState.INTACT));
        assertThrows(NullPointerException.class, () -> new GameplayTypes.PolicyInput(false, true, true,
                distanceSquaredAt(32), 18_000L, null));
    }

    private static GameplayTypes.PolicyInput withDayTime(long dayTime) {
        var base = permissive();
        return new GameplayTypes.PolicyInput(base.peaceful(), base.mobSpawning(), base.playerNear(),
                base.nearestPlayerDistanceSquared(), dayTime, base.decay());
    }

    private static GameplayTypes.PolicyInput withDistance(double blocks) {
        var base = permissive();
        return new GameplayTypes.PolicyInput(base.peaceful(), base.mobSpawning(), base.playerNear(),
                distanceSquaredAt(blocks), base.dayTime(), base.decay());
    }

    private static GameplayTypes.PolicyInput withDecay(DecayState decay) {
        var base = permissive();
        return new GameplayTypes.PolicyInput(base.peaceful(), base.mobSpawning(), base.playerNear(),
                base.nearestPlayerDistanceSquared(), base.dayTime(), decay);
    }
}
