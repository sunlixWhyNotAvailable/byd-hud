package com.bydhud.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public final class ManeuverTrafficLightTest {
    @Test public void unsupportedSelectorDoesNotDisableOtherGroupsOrForgiveEarlierWrites() {
        int[] primary = HudCheckTrafficLight.selectors(0);
        int[] other = HudCheckTrafficLight.selectors(1);
        java.util.Set<Integer> supported = new java.util.HashSet<>();
        for (int fid : primary) supported.add(fid);
        for (int fid : other) supported.add(fid);
        supported.remove(primary[primary.length - 1]);
        assertEquals(primary[primary.length - 1], HudCheckTrafficLight.missing(supported, primary));
        assertEquals(0, HudCheckTrafficLight.missing(supported, other));
        assertEquals(0, HudCheckTrafficLight.missing(null, primary));

        HudCheckTrafficLight.Output output = new HudCheckTrafficLight.Output();
        output.initialized(false);
        assertFalse(output.isOwned());
        output.dispatched(1);
        output.dispatched(HudCheckTrafficLight.Output.DISTANCE);
        output.initialized(false);
        output.cleared(1);
        org.junit.Assert.assertTrue(output.needsClear(HudCheckTrafficLight.Output.DISTANCE));
        assertFalse(output.needsClear(0));
        output.cleared(HudCheckTrafficLight.Output.DISTANCE);
        assertFalse(output.isOwned());
    }

    @Test public void replacementProxyCannotAcknowledgeAnEarlierUnconfirmedWrite() throws Exception {
        HudCheckTrafficLight.Dispatches writes = new HudCheckTrafficLight.Dispatches();
        int live = HudCheckTrafficLight.Dispatches.MANEUVER;
        boolean first = writes.begin(live, 1);
        writes.rejected(live, 1, first);
        writes.requireClean();
        writes.begin(live, 1);
        first = writes.begin(live, 1);
        writes.rejected(live, 1, first);
        writes.begin(live, 2);
        writes.begin(HudCheckTrafficLight.Dispatches.MANUAL, 2);
        writes.cleared(2, true);
        org.junit.Assert.assertThrows(java.io.IOException.class, writes::requireClean);
        writes.cleared(1, true);
        writes.requireClean();
    }

    @Test public void tripTimeSurvivesCoalescingWithoutGeometryAndKeepsItsAge() {
        WazeTripStateQueue<String, String> queue = new WazeTripStateQueue<>();
        queue.merge(update(10, 1_000, "turn", "route6", "", 37, 1_000));
        queue.merge(update(11, 1_200, "turn", "route6", "", -1, -1));
        ManeuverTrafficLight.Reading retained = queue.take().lightReading;
        assertEquals(37, retained.value(ManeuverTrafficLight.TIME, 1_200));
        assertEquals(1_000, retained.timeAtMs);
        assertEquals(-1, retained.value(ManeuverTrafficLight.TIME, 6_001));
        queue.finishProcessing();
        queue.merge(update(12, 1_300, "turn", "route6", "step21", -1, -1));
        assertEquals(37, queue.take().lightReading.seconds);
        queue.finishProcessing();
        queue.merge(update(13, 1_400, "turn", "route6", "step21", -1, 1_400));
        assertEquals(-1, queue.take().lightReading.seconds);
        queue.finishProcessing();
        queue.merge(update(14, 1_500, "turn", "route6", "step21", 12, 1_500));
        queue.merge(update(16, 1_700, "turn", "route6", "step21", -1, -1));
        queue.discardThrough(15);
        assertEquals(-1, queue.take().lightReading.timeAtMs);
        queue.finishProcessing();
        ManeuverTrafficLight.WazeUpdate control = update(15, 1_600, "turn", "route6", "step21", 11, 1_600).light;
        queue.restoreControlLight(15, control);
        assertEquals(11, queue.take().lightReading.seconds);
    }

    @Test public void lateTripCanFillLatestStepButCannotCrossManeuverRouteOrControlBarriers() {
        WazeTripStateQueue<String, String> queue = new WazeTripStateQueue<>();
        queue.merge(update(11, 1_100, "A", "route6", "", -1, -1));
        queue.merge(update(10, 1_000, "A", "route6", "", 34, 1_000));
        assertEquals(34, queue.take().lightReading.seconds);
        queue.finishProcessing();
        queue.merge(update(12, 1_200, "B", "route6", "", -1, -1));
        queue.merge(update(13, 1_300, "A", "route6", "", -1, -1));
        queue.merge(update(10, 1_000, "A", "route6", "", 34, 1_000));
        assertEquals(-1, queue.take().lightReading.timeAtMs);
        WazeTripStateQueue<String, String> reordered = new WazeTripStateQueue<>();
        reordered.merge(update(10, 1_000, "A", "route6", "", 34, 1_000));
        reordered.merge(update(12, 1_200, "A", "route6", "", -1, -1));
        reordered.merge(update(11, 1_100, "B", "route6", "", -1, -1));
        assertEquals(-1, reordered.take().lightReading.timeAtMs);
        queue.finishProcessing();
        queue.merge(update(14, 1_400, "A", "route6", "", 8, 1_400));
        queue.merge(update(15, 1_500, "A", "route7", "", -1, -1));
        assertEquals(-1, queue.take().lightReading.seconds);
        queue.finishProcessing();
        queue.resetThrough(16);
        assertFalse(queue.merge(update(14, 1_400, "A", "route6", "", 8, 1_400)));
        queue.merge(update(17, 1_700, "A", "route7", "", -1, -1));
        assertEquals(-1, queue.take().lightReading.timeAtMs);
    }

    private static WazeTripStateQueue.Update<String, String> update(long sequence, long at,
            String step, String route, String indices, long seconds, long timeAt) {
        ManeuverTrafficLight.Reading reading = new ManeuverTrafficLight.Reading(1, 90, at, seconds, timeAt);
        return new WazeTripStateQueue.Update<>(sequence, at, true, step, true, 90,
                false, 1, false, false, null,
                new ManeuverTrafficLight.WazeUpdate(step, route, indices, reading));
    }

    @Test public void zeroAndPartialReadingsAgeIndependently() {
        ManeuverTrafficLight.Reading reading = new ManeuverTrafficLight.Reading(
                HudCheckTrafficLight.DIRECTION_LEFT, -1, -1, 0, 3_000);
        assertEquals(-1, reading.value(ManeuverTrafficLight.DISTANCE, 3_000));
        assertEquals(0, reading.value(ManeuverTrafficLight.TIME, 8_000));
        assertFalse(ManeuverTrafficLight.displayable(reading.value(ManeuverTrafficLight.TIME, 8_001)));
        assertEquals(0, ManeuverTrafficLight.digits(0));
        assertEquals(254, ManeuverTrafficLight.digits(254));
        assertEquals(255, ManeuverTrafficLight.digits(255));
        assertFalse(ManeuverTrafficLight.displayable(256));
        assertFalse(ManeuverTrafficLight.displayable(Long.MAX_VALUE));
    }

    @Test public void visibleValuesFollowColorThresholdsIncluding255() {
        int colors = ManeuverTrafficLight.ALL_COLORS;
        assertEquals(ManeuverTrafficLight.YELLOW,
                ManeuverTrafficLight.color(50, colors, false, 50, 150, 50));
        assertEquals(ManeuverTrafficLight.RED,
                ManeuverTrafficLight.color(255, colors, true, 50, 150, 50));
        int two = ManeuverTrafficLight.YELLOW | ManeuverTrafficLight.GREEN;
        assertEquals(ManeuverTrafficLight.YELLOW,
                ManeuverTrafficLight.color(254, two, false, 0, 0, 255));
        assertEquals(ManeuverTrafficLight.GREEN,
                ManeuverTrafficLight.color(255, two, false, 0, 0, 255));
        assertEquals(ManeuverTrafficLight.YELLOW,
                ManeuverTrafficLight.color(255, ManeuverTrafficLight.YELLOW, true, 0, 0, 0));
    }

    @Test public void offRetainsBothUnitsAndTwoColorThresholdsOnReload() {
        ManeuverTrafficLight.Settings saved = new ManeuverTrafficLight.Settings(
                ManeuverTrafficLight.OFF, ManeuverTrafficLight.TIME,
                ManeuverTrafficLight.RED | ManeuverTrafficLight.GREEN, true,
                48, 146, 62, 7, 15, 9);
        ManeuverTrafficLight.Settings loaded = ManeuverTrafficLight.Settings.decode(saved.encode());
        assertEquals(ManeuverTrafficLight.OFF, loaded.mode);
        assertEquals(ManeuverTrafficLight.TIME, loaded.lastUnit);
        assertEquals(7, loaded.secondsFirst);
        assertEquals(15, loaded.secondsSecond);
        assertEquals(9, loaded.secondsTwo);
        assertEquals(48, loaded.metersFirst);
        assertEquals(146, loaded.metersSecond);
        assertEquals(62, loaded.metersTwo);
    }
}
