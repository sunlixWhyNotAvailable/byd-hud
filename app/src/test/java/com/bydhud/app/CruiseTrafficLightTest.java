package com.bydhud.app;

import static org.junit.Assert.*;
import java.util.Arrays;
import org.junit.Test;

public final class CruiseTrafficLightTest {
    @Test public void nativeAndRepositoryIdentityShareOneWarningLifecycle() {
        String id = com.bydhud.navexport.WazeRouteExport.CameraIdentity.canonical(
                "InsightsInfra:Camera:378824047:355138", "InsightsInfra", "355138");
        assertEquals("uuid:InsightsInfra:Camera:378824047:355138", id);
        assertEquals("provider:1:abc",
                com.bydhud.navexport.WazeRouteExport.CameraIdentity.canonical("", "a", "bc"));
        assertNotEquals("provider:1:abc",
                com.bydhud.navexport.WazeRouteExport.CameraIdentity.canonical("", "ab", "c"));
        CruiseTrafficLight lights = new CruiseTrafficLight();
        ManeuverTrafficLight.Settings settings = ManeuverTrafficLight.Settings.decode("1,1,7,0,50,150,50,5,15,5");
        lights.accept(event("start", id, 1, 1, 1_000, -1, -1));
        assertTrue(CruiseTrafficLight.isClear(lights.frame(settings, 1_000).values));
        lights.accept(event("repository", id, 1, 2, 1_100, 213, -1));
        assertEquals(Arrays.asList(id), lights.frame(settings, 1_200).ids);
        lights.accept(event("end", id, 1, 3, 1_300, -1, -1));
        assertFalse(lights.hasActive());
        lights.accept(event("start", id, 1, 4, 1_450, -1, -1));
        lights.accept(event("repository", id, 1, 5, 1_300, 87, 10));
        assertTrue(lights.frame(settings, 1_500).ids.isEmpty());
        lights.accept(event("repository", id, 1, 6, 1_400, 60, 8));
        assertEquals(60, lights.frame(settings, 1_500).values[1]);
        lights.accept(new CruiseTrafficLight.Event("repository", id, 1, 7, 1_600, true, 35, 4, "active"));
        lights.accept(event("start", id, 1, 8, 1_650, -1, -1));
        assertTrue(lights.frame(settings, 1_700).ids.isEmpty());
    }

    @Test public void lifecycleRanksUpToThreeAndBuildsDistinctNativeGroups() {
        CruiseTrafficLight lights = new CruiseTrafficLight();
        ManeuverTrafficLight.Settings settings = ManeuverTrafficLight.Settings.decode("1,1,7,0,50,150,50,5,15,5");
        assertTrue(lights.accept(event("repository", "far", 1, 1, 1_000, 256, 20)));
        assertFalse(lights.hasActive());
        assertTrue(lights.accept(event("start", "far", 1, 2, 1_000, -1, -1)));
        assertTrue(CruiseTrafficLight.isClear(lights.frame(settings, 1_000).values));
        lights.accept(event("start", "near", 1, 3, 1_000, -1, -1));
        lights.accept(event("repository", "near", 1, 4, 1_000, 0, 0));
        assertArrayEquals(new int[]{2,0,1,1,0,0,1,0,0}, lights.frame(settings, 1_000).values);
        lights.accept(event("start", "unknown", 1, 5, 1_000, -1, -1));
        lights.accept(event("start", "tie", 1, 6, 1_000, -1, -1));
        lights.accept(event("repository", "tie", 1, 7, 1_000, 0, 0));
        assertEquals(Arrays.asList("near", "tie"), lights.frame(settings, 1_000).ids);
        lights.accept(event("repository", "far", 1, 8, 1_001, 255, 20));
        assertArrayEquals(new int[]{2,0,1,2,0,1,3,255,1}, lights.frame(settings, 1_001).values);
        lights.accept(event("start", "near", 1, 9, 1_001, -1, -1));
        lights.accept(event("end", "unrelated", 1, 10, 1_001, -1, -1));
        assertEquals(Arrays.asList("near", "tie", "far"), lights.frame(settings, 1_001).ids);
        lights.accept(event("end", "near", 1, 11, 1_002, -1, -1));
        assertEquals(Arrays.asList("tie", "far"), lights.frame(settings, 1_002).ids);
        assertTrue(CruiseTrafficLight.validValues(lights.frame(settings, 1_002).values));
        assertFalse(CruiseTrafficLight.validValues(new int[]{3,256,1,1,0,0,1,0,0}));
    }

    @Test public void staleMetricsOldEventsAndModeHandoverCannotResurrectCameras() {
        CruiseTrafficLight lights = new CruiseTrafficLight();
        ManeuverTrafficLight.Settings time = ManeuverTrafficLight.Settings.decode("2,2,5,1,50,150,50,5,15,5");
        lights.accept(event("start", "one", 1, 1, 100, -1, -1));
        lights.accept(event("repository", "one", 1, 2, 100, 254, 4));
        assertArrayEquals(new int[]{3,4,1,1,0,0,1,0,0}, lights.frame(time, 5_100).values);
        assertTrue(CruiseTrafficLight.isClear(lights.frame(time, 5_101).values));
        assertFalse(lights.accept(event("end", "one", 1, 1, 200, -1, -1)));
        assertTrue(lights.hasActive());
        assertTrue(CruiseTrafficLight.isClear(lights.frame(ManeuverTrafficLight.Settings.DEFAULT, 200).values));
        assertTrue(lights.hasActive());
        lights.discardThrough(300);
        assertFalse(lights.accept(event("start", "one", 1, 3, 299, -1, -1)));
        assertFalse(lights.hasActive());
        lights.accept(event("start", "new", 400, 1, 401, -1, -1));
        assertFalse(lights.accept(event("end", "new", 1, 4, 402, -1, -1)));
        assertTrue(lights.frame(time, 402).ids.isEmpty());
        lights.accept(event("repository", "new", 400, 2, 403, 5, 255));
        assertEquals(Arrays.asList("new"), lights.frame(time, 403).ids);
        lights.accept(event("coverage", "", 500, 1, 501, -1, -1));
        assertFalse(lights.hasActive());
    }

    private static CruiseTrafficLight.Event event(String kind, String id, long generation,
            long sequence, long at, long meters, long seconds) {
        return new CruiseTrafficLight.Event(kind, id, generation, sequence, at, true, meters, seconds, "unknown");
    }
}
