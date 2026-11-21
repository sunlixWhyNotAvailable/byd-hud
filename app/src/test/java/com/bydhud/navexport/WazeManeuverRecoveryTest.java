package com.bydhud.navexport;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class WazeManeuverRecoveryTest {
    @Test public void retriesAtTwoThenFiveSecondsAndStopsAfterThreeAttempts() {
        WazeManeuverRecovery recovery = new WazeManeuverRecovery();

        assertEquals(1, recovery.beginAttempt());
        recovery.finishAttempt(1_000L, true);
        assertFalse(recovery.retryDue(2_999L));
        assertTrue(recovery.retryDue(3_000L));
        assertEquals(2_000L, recovery.retryDelayMs(1_000L));

        assertEquals(2, recovery.beginAttempt());
        recovery.finishAttempt(3_000L, true);
        assertFalse(recovery.retryDue(7_999L));
        assertTrue(recovery.retryDue(8_000L));

        assertEquals(3, recovery.beginAttempt());
        recovery.finishAttempt(8_000L, true);
        assertEquals(-1L, recovery.retryDelayMs(8_000L));
        assertEquals(0, recovery.beginAttempt());

        recovery.reset();
        assertEquals(1, recovery.beginAttempt());
        recovery.finishAttempt(20_000L, false);
        assertEquals(-1L, recovery.retryDelayMs(20_000L));
    }

    @Test public void countsOnlyMissingZeroCoordinatePairs() {
        RouteData.Maneuver missing = maneuver(0, 0);
        RouteData.Maneuver position = maneuver(49.5, 0);
        RouteData.Maneuver turn = maneuver(49.5, 30.5);

        assertEquals(1, WazeManeuverRecovery.missingCoordinateCount(
                new RouteData.Maneuver[] {missing, position, turn}));
        assertTrue(WazeManeuverRecovery.needsRetry(new RouteData.Maneuver[0]));
        assertTrue(WazeManeuverRecovery.needsRetry(new RouteData.Maneuver[] {missing}));
        assertFalse(WazeManeuverRecovery.needsRetry(new RouteData.Maneuver[] {turn}));
    }

    @Test public void keepsPriorUsefulCoordinatesWhenARepeatIsLessComplete() {
        RouteData.Maneuver[] prior = {
                maneuver("1:2", 49.5, 30.5), maneuver("3:4", 0, 0)};
        RouteData.Maneuver[] received = {
                maneuver("1:2", 0, 0), maneuver("3:4", 0, 0)};

        assertTrue(prior == WazeManeuverRecovery.preserveUsefulResponse(prior, received));
        assertEquals(1, WazeManeuverRecovery.missingCoordinateCount(prior));

        RouteData.Maneuver[] priorWithoutCoordinates = {maneuver("5:6", 0, 0)};
        assertTrue(priorWithoutCoordinates == WazeManeuverRecovery.preserveUsefulResponse(
                priorWithoutCoordinates, new RouteData.Maneuver[0]));

        RouteData.Maneuver[] priorWithTwoCoordinates = {
                maneuver("old-a", 49.5, 30.5), maneuver("old-b", 49.6, 30.6),
                maneuver("old-c", 0, 0)};
        RouteData.Maneuver[] changedPartial = {
                maneuver("new-a", 49.5, 30.5), maneuver("new-b", 0, 0)};
        assertTrue(priorWithTwoCoordinates == WazeManeuverRecovery.preserveUsefulResponse(
                priorWithTwoCoordinates, changedPartial));

        RouteData.Maneuver[] completeShorter = {maneuver("complete", 49.7, 30.7)};
        assertTrue(completeShorter == WazeManeuverRecovery.preserveUsefulResponse(
                priorWithTwoCoordinates, completeShorter));
    }

    @Test public void restoresRecordedOmittedCurrentTurnAndRejectsAmbiguousVertices() {
        // Actual 2026-11-04 10:54 route prefix: native list starts at segment 11, full route has turn 2.
        double[] points = {50.441274, 30.496666,
                50.441147, 30.496807,
                50.441147, 30.496807,
                50.440807, 30.497199,
                50.440807, 30.497199,
                50.440346, 30.497745,
                50.440346, 30.497745,
                50.43999, 30.496952,
                50.43999, 30.496952,
                50.439462, 30.495756,
                50.43918, 30.49516,
                50.43918, 30.49516,
                50.438791, 30.494344,
                50.438342, 30.493491,
                50.438342, 30.493491,
                50.438181, 30.493303,
                50.437805, 30.49304,
                50.437711, 30.492924,
                50.437202, 30.492033,
                50.437143, 30.491901,
                50.437097, 30.491759,
                50.437004, 30.491291,
                50.437004, 30.491291,
                50.436957, 30.491075,
                50.436945, 30.491021,
                50.436945, 30.491021,
                50.436887, 30.490736,
                50.436783, 30.490391,
                50.436655, 30.490061,
                50.436528, 30.489814,
                50.43643, 30.489623,
                50.43643, 30.489623,
                50.43612, 30.489019,
                50.43612, 30.489019};
        int[] lengths = {16, 47, 64, 67, 2, 156, 151, 224, 20, 81, 35, 55};
        String[] instructions = new String[lengths.length];
        java.util.Arrays.fill(instructions, "INSTRUCTION_NOT_SET");
        instructions[2] = instructions[11] = "TURN_RIGHT";
        RouteData.Maneuver next = maneuver("11:12", 50.43612, 30.489019);
        next.instructionSegmentIndex = 11; next.navigationSegmentIndex = 12; next.type = "2";
        RouteData.Maneuver[] completed = WazeManeuverRecovery.complete(points, lengths, instructions,
                new RouteData.Maneuver[]{next});
        assertEquals(2, completed.length);
        assertEquals(2, completed[0].instructionSegmentIndex);
        assertEquals("2", completed[0].type);
        assertEquals(5, completed[0].vertexIndex);
        assertEquals(50.440346, completed[0].latitude, 0);
        assertEquals(30.497745, completed[0].longitude, 0);
        assertTrue(next == completed[1]);
        assertThrows(IllegalArgumentException.class, () -> WazeManeuverRecovery.complete(
                new double[]{0,0,0,0.00006}, new int[]{3}, new String[]{"TURN_RIGHT"}, new RouteData.Maneuver[0]));
        assertThrows(IllegalArgumentException.class, () -> WazeManeuverRecovery.complete(
                new double[]{0,0,0,0.001}, new int[]{40}, new String[]{"TURN_RIGHT"}, new RouteData.Maneuver[0]));
        instructions[11] = "TURN_LEFT";
        assertThrows(IllegalArgumentException.class, () -> WazeManeuverRecovery.complete(points,
                lengths, instructions, new RouteData.Maneuver[]{next}));
    }

    @Test public void restoresTurnBeforeKnownNearbyUTurn() {
        // The captured route prefix, with longitude shifted to keep the geometry without the location.
        double[] points = {50.445411, 0.440568, 50.445375, 0.440786, 50.445375, 0.440786,
                50.445303, 0.441217, 50.445303, 0.441217, 50.445256, 0.441196, 50.445256, 0.441196};
        RouteData.Maneuver uTurn = maneuver("2:3", 50.445256, 0.441197);
        uTurn.instructionSegmentIndex = 2;
        uTurn.type = "20";

        RouteData.Maneuver[] completed = WazeManeuverRecovery.complete(points, new int[]{15, 32, 5},
                new String[]{"INSTRUCTION_NOT_SET", "TURN_RIGHT", "U_TURN"}, new RouteData.Maneuver[]{uTurn});

        assertEquals(2, completed.length);
        assertEquals(1, completed[0].instructionSegmentIndex);
        assertEquals("2", completed[0].type);
        assertEquals(3, completed[0].vertexIndex);
        assertTrue(uTurn == completed[1]);
    }

    private static RouteData.Maneuver maneuver(double latitude, double longitude) {
        return maneuver("", latitude, longitude);
    }

    private static RouteData.Maneuver maneuver(String id, double latitude, double longitude) {
        RouteData.Maneuver value = new RouteData.Maneuver();
        value.id = id;
        value.latitude = latitude;
        value.longitude = longitude;
        return value;
    }
}
