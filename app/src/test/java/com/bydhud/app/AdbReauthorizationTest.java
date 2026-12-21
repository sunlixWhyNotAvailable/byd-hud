package com.bydhud.app;

import static com.bydhud.app.LocalAdbBridge.AuthorizationPromptMode.AUTO_ONCE;
import static com.bydhud.app.LocalAdbBridge.AuthorizationPromptMode.FORCE;
import static com.bydhud.app.LocalAdbBridge.AuthorizationPromptMode.NEVER;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class AdbReauthorizationTest {
    @Test public void missingAuthorizationIsNotRejectionAndOnlyTheSameKeyQualifies() {
        assertFalse(LocalAdbBridge.AuthorizationSnapshot.forKey("current", "", "", "")
                .reauthorizationRequired);
        assertFalse(LocalAdbBridge.AuthorizationSnapshot.forKey("current", "", "", "previous")
                .reauthorizationRequired);
        LocalAdbBridge.AuthorizationSnapshot rejected =
                LocalAdbBridge.AuthorizationSnapshot.forKey("current", "", "current", "current");
        assertTrue(rejected.reauthorizationRequired);
        assertFalse(rejected.verifiedThisProcess);
        LocalAdbBridge.AuthorizationSnapshot restored =
                LocalAdbBridge.AuthorizationSnapshot.forKey("current", "current", "current", "");
        assertFalse(restored.reauthorizationRequired);
        assertTrue(restored.verifiedThisProcess);
    }

    @Test public void firstGrantIsAutomaticButRejectedKeyNeedsExplicitConsent() {
        assertTrue(LocalAdbBridge.shouldSendPublicKeyForMode(AUTO_ONCE, false));
        assertFalse(LocalAdbBridge.shouldSendPublicKeyForMode(AUTO_ONCE, true));
        assertFalse(LocalAdbBridge.shouldSendPublicKeyForMode(NEVER, false));
        assertFalse(LocalAdbBridge.shouldSendPublicKeyForMode(NEVER, true));
        assertTrue(LocalAdbBridge.shouldSendPublicKeyForMode(FORCE, true));
        assertTrue(LocalAdbBridge.shouldSendPublicKeyForMode(FORCE, false));
    }

    @Test public void rejectionWaitsForTheForegroundAndCanClearBeforeOpening() {
        AdbAuthorizationUiPolicy.Reminder reminder = new AdbAuthorizationUiPolicy.Reminder();
        assertFalse(reminder.canShow(false, true, true, true, ""));
        assertFalse(reminder.canShow(true, false, true, true, ""));
        assertFalse(reminder.canShow(true, true, false, false, ""));
        assertFalse(reminder.canShow(true, true, true, false, ""));
        assertFalse(reminder.canShow(true, true, true, true, "setup"));
        assertFalse(reminder.canShow(false, true, true, true, ""));
        assertTrue(reminder.canShow(true, true, true, true, ""));
    }

    @Test public void onlyLeavingTheAppRearmsTheReminder() {
        AdbAuthorizationUiPolicy.Reminder reminder = new AdbAuthorizationUiPolicy.Reminder();
        reminder.acknowledge();
        assertFalse(reminder.due(true));
        reminder.onStop(false, true);
        assertFalse(reminder.canShow(true, true, true, true, ""));
        reminder.onStop(true, false);
        assertFalse(reminder.due(false));
        assertFalse(reminder.due(true));
        reminder.onStop(false, false);
        assertFalse(reminder.due(false));
        assertTrue(reminder.canShow(true, true, true, true, ""));
    }
}
