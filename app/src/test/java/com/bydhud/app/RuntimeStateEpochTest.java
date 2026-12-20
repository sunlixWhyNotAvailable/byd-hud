package com.bydhud.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class RuntimeStateEpochTest {
    @Test public void knownBootIdentifiesReusableCheckpointsAcrossProcessRestart() {
        assertTrue(RuntimeStateEpoch.matches(42, "old-process", 42, "new-process"));
        assertTrue(RuntimeStateEpoch.matches(42, "", 42, "new-process"));
        assertFalse(RuntimeStateEpoch.matches(41, "same-process", 42, "same-process"));
    }

    @Test public void unknownBootRequiresTheProcessThatCreatedTheRecord() {
        assertTrue(RuntimeStateEpoch.matches(-1, "same-process", -1, "same-process"));
        assertTrue(RuntimeStateEpoch.matches(42, "same-process", -1, "same-process"));
        assertTrue(RuntimeStateEpoch.matches(-1, "same-process", 42, "same-process"));
        assertFalse(RuntimeStateEpoch.matches(-1, "old-process", -1, "new-process"));
        assertFalse(RuntimeStateEpoch.matches(42, "old-process", -1, "new-process"));
        assertFalse(RuntimeStateEpoch.matches(-1, "old-process", 42, "new-process"));
    }

    @Test public void missingLegacyIdentityDoesNotProveOwnership() {
        assertFalse(RuntimeStateEpoch.matches(-1, "", 42, "current"));
        assertFalse(RuntimeStateEpoch.matches(-1, null, -1, "current"));
        assertFalse(RuntimeStateEpoch.matches(-1, "", -1, ""));
        assertFalse(RuntimeStateEpoch.matches(-1, "current", -1, null));
    }
}
