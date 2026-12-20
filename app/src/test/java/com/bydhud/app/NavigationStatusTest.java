package com.bydhud.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public final class NavigationStatusTest {
    @Test public void recoveryRequiresNewObservedActiveToIdleEdge() {
        VehicleTbtPublisher.StatusSamples samples = new VehicleTbtPublisher.StatusSamples();
        assertFalse(samples.observe(1));
        assertFalse(samples.observe(1));
        assertFalse(samples.observe(2));
        assertFalse(samples.observe(2));
        assertTrue(samples.observe(1));
        assertFalse(samples.observe(1));
        assertFalse(samples.observe(2));
        assertTrue(samples.observe(1));
        assertFalse(samples.observe(2));
        assertFalse(samples.observe(4));
        assertFalse(samples.observe(1));
    }
}
