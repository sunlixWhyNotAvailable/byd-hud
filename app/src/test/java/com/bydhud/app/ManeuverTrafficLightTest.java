package com.bydhud.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class ManeuverTrafficLightTest {
    @Test public void zeroAndPartialReadingsAgeIndependently() {
        ManeuverTrafficLight.Reading reading = new ManeuverTrafficLight.Reading(
                HudCheckTrafficLight.DIRECTION_LEFT, -1, -1, 0, 3_000);
        assertEquals(-1, reading.value(ManeuverTrafficLight.DISTANCE, 3_000));
        assertEquals(0, reading.value(ManeuverTrafficLight.TIME, 8_000));
        assertEquals(255, ManeuverTrafficLight.digits(
                reading.value(ManeuverTrafficLight.TIME, 8_001)));
        assertEquals(254, ManeuverTrafficLight.digits(254));
        assertEquals(255, ManeuverTrafficLight.digits(256));
    }

    @Test public void knownLargeValuesUseTheRealThresholdWhileUnknownUsesLastColor() {
        int colors = ManeuverTrafficLight.ALL_COLORS;
        assertEquals(ManeuverTrafficLight.YELLOW,
                ManeuverTrafficLight.color(50, colors, false, 50, 150, 50));
        assertEquals(ManeuverTrafficLight.RED,
                ManeuverTrafficLight.color(-1, colors, true, 50, 150, 50));
        int two = ManeuverTrafficLight.YELLOW | ManeuverTrafficLight.GREEN;
        assertEquals(ManeuverTrafficLight.YELLOW,
                ManeuverTrafficLight.color(254, two, false, 0, 0, 255));
        assertEquals(ManeuverTrafficLight.GREEN,
                ManeuverTrafficLight.color(270, two, false, 0, 0, 255));
        assertEquals(ManeuverTrafficLight.YELLOW,
                ManeuverTrafficLight.color(270, ManeuverTrafficLight.YELLOW, true, 0, 0, 0));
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
