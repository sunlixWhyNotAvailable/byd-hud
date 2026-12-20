package com.bydhud.app;

import org.junit.Test;
import static org.junit.Assert.*;

public final class GMapsIncidentStateTest {
    @Test public void nativeLifecycleKeepsLargeIdsAndDoesNotRefreshMetricTimeOnIconUpdate() {
        GMapsIncidentState state = new GMapsIncidentState();
        long camera = 4_294_967_305L;
        assertTrue(state.accept(event("start", camera, 3, 1, 100, 100, 120), 100));
        assertEquals(camera, state.overlay(100).getId());
        assertTrue(state.accept(event("update", camera, 3, 2, 4_000, -1, -1), 4_000));
        assertEquals(120, state.overlay(5_100).getDistanceMeters());
        assertFalse(state.overlay(5_101).isDistanceKnown());
        assertFalse(state.accept(event("end", camera, 3, 1, 4_100, -1, -1), 4_100));
        assertTrue(state.accept(event("end", camera + 1, 3, 3, 4_100, -1, -1), 4_100));
        assertEquals(900, state.remainingMs(8_100));
        assertFalse(state.overlay(9_000).isActive());
        assertTrue(state.accept(event("end", camera, 3, 4, 9_001, -1, -1), 9_001));
        assertFalse(state.overlay(9_001).isActive());
    }

    @Test public void replacedRoutesRejectOldEventsAndUnactivatedUpdates() {
        GMapsIncidentState state = new GMapsIncidentState();
        assertTrue(state.accept(event("start", 1, 3, 1, 100, 100, 0), 100));
        assertEquals(0, state.overlay(100).getDistanceMeters());
        assertTrue(state.accept(event("start", 2, 4, 2, 200, -1, -1), 200));
        assertFalse(state.overlay(200).isDistanceKnown());
        assertFalse(state.accept(event("end", 2, 3, 3, 300, -1, -1), 300));
        assertFalse(state.accept(event("update", 1, 4, 4, 300, 300, 9), 300));
        assertEquals(2, state.overlay(300).getId());
        assertFalse(state.accept(event("start", 1, 4, 5, 500, 500, 9), 300));
        state.reset();
        assertFalse(state.overlay(300).isActive());
    }

    private static GMapsIncidentState.Event event(String kind, long id, long epoch,
            long sequence, long observed, long metric, long meters) {
        return new GMapsIncidentState.Event(kind, id, "SPEED_CAMERA", "Camera", null,
                epoch, sequence, observed, metric, meters, -1);
    }
}
