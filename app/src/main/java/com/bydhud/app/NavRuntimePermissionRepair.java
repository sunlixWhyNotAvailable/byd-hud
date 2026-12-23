package com.bydhud.app;

//repairs runtime permissions through adb so DiLink updates do not silently break capture.

import android.content.Context;

import org.json.JSONObject;

//defines the NavRuntimePermissionRepair module boundary so related behavior stays readable inside one unit.
final class NavRuntimePermissionRepair {
    static final String RESULT_ALREADY_RUNNING = "Permission repair already running";
    private static final Object LOCK = new Object();
    private static final long MIN_REPAIR_INTERVAL_MS = 60_000L;
    private static final long REBIND_SETTLE_MS = 1_000L;
    private static final long FORCE_WAIT_FOR_ACTIVE_REPAIR_MS = 70_000L;
    private static final long[] ACCESSIBILITY_RETRY_DELAYS_MS = {3_000L, 10_000L, 30_000L};
    private static boolean running;
    private static long lastStartedMs;

    enum AsyncRepairAdmission {
        START,
        RUNNING,
        COOLDOWN
    }

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private NavRuntimePermissionRepair() {
    }

    static boolean isRunning() {
        synchronized (LOCK) {
            return running;
        }
    }

    /** Observes the repair state only; does not inspect permissions, authorize, or request repair. */
    static JSONObject configurationSnapshot() throws Exception {
        synchronized (LOCK) {
            long now = android.os.SystemClock.elapsedRealtime();
            return new JSONObject().put("status", "ok").put("source", "process_memory")
                    .put("capturedElapsedMs", now).put("coherence", "existing_state_lock")
                    .put("running", running)
                    .put("lastStartedElapsedMs", lastStartedMs > 0L ? lastStartedMs : JSONObject.NULL)
                    .put("lastStartedAgeMs", lastStartedMs > 0L
                            ? Math.max(0L, now - lastStartedMs) : JSONObject.NULL)
                    .put("lastResult", new JSONObject().put("status", "unsupported")
                            .put("reason", "not_recorded"));
        }
    }

    //Applies cooldown only to a recorded prior attempt; an active repair always wins over FORCE.
    static AsyncRepairAdmission asyncRepairAdmission(
            boolean repairRunning, long nowMs, long previousStartedMs, boolean force) {
        if (repairRunning) {
            return AsyncRepairAdmission.RUNNING;
        }
        if (!force && previousStartedMs > 0L
                && nowMs - previousStartedMs < MIN_REPAIR_INTERVAL_MS) {
            return AsyncRepairAdmission.COOLDOWN;
        }
        return AsyncRepairAdmission.START;
    }

    /** An attempt can end without our entry in the shared list; -1 leaves recovery to the watchdog. */
    static long accessibilityRetryDelay(LocalAdbBridge.Result.Code code,
            boolean accessibilityListed, int completedRetries) {
        boolean transportReached = code == LocalAdbBridge.Result.Code.PARTIAL
                || code == LocalAdbBridge.Result.Code.FAILED;
        return !transportReached || accessibilityListed
                || completedRetries >= ACCESSIBILITY_RETRY_DELAYS_MS.length
                ? -1L : ACCESSIBILITY_RETRY_DELAYS_MS[completedRetries];
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static void checkAndRepairAsync(
            Context context,
            String reason,
            boolean allowAdb,
            LocalAdbBridge.AuthorizationPromptMode promptMode) {
        checkAndRepairAsync(context, reason, allowAdb, promptMode, 0);
    }

    private static void checkAndRepairAsync(
            Context context,
            String reason,
            boolean allowAdb,
            LocalAdbBridge.AuthorizationPromptMode promptMode,
            int accessibilityRetry) {
        Context appContext = context.getApplicationContext();
        if (HudPrefs.isUserShutdownActive(appContext)) {
            AppEventLogger.event(appContext, "nav_permission_repair skipped shutdown_active reason="
                    + safe(reason));
            return;
        }
        LocalAdbBridge.AuthorizationPromptMode safeMode = promptMode == null
                ? LocalAdbBridge.AuthorizationPromptMode.NEVER
                : promptMode;
        NavRuntimePermissionStatus status = NavRuntimePermissionStatus.check(appContext);
        boolean keyKnown = LocalAdbBridge.isCurrentKeyKnownAuthorized(appContext);
        if (status.readyForCapture()
                && LocalAdbBridge.canShortCircuitReadyForCapture(appContext, safeMode)) {
            AppEventLogger.event(appContext, "nav_permission_repair skipped reason="
                    + safe(reason) + " status=ready keyKnown=" + keyKnown);
            return;
        }
        synchronized (LOCK) {
            long now = android.os.SystemClock.elapsedRealtime();
            boolean skipCooldown = safeMode == LocalAdbBridge.AuthorizationPromptMode.FORCE
                    || accessibilityRetry > 0;
            AsyncRepairAdmission admission =
                    asyncRepairAdmission(running, now, lastStartedMs, skipCooldown);
            if (admission == AsyncRepairAdmission.RUNNING) {
                AppEventLogger.event(appContext, "nav_permission_repair skipped running=true reason="
                        + safe(reason) + " nowElapsedMs=" + now
                        + " lastStartedElapsedMs=" + lastStartedMs);
                return;
            }
            if (admission == AsyncRepairAdmission.COOLDOWN) {
                long ageMs = Math.max(0L, now - lastStartedMs);
                AppEventLogger.event(appContext, "nav_permission_repair skipped cooldown=true reason="
                        + safe(reason) + " nowElapsedMs=" + now
                        + " lastStartedElapsedMs=" + lastStartedMs
                        + " ageMs=" + ageMs + " intervalMs=" + MIN_REPAIR_INTERVAL_MS);
                return;
            }
            running = true;
            lastStartedMs = now;
        }
        long authorizationGeneration = LocalAdbBridge.authorizationCancellationGeneration();
        Thread worker = new Thread(() -> {
            LocalAdbBridge.Result result;
            try {
                result = checkAndRepairBlockingOwned(
                        appContext, reason, allowAdb, safeMode, authorizationGeneration);
            } finally {
                finishRepair(appContext);
            }
            if (allowAdb) scheduleAccessibilityRetry(appContext, reason, result.code, accessibilityRetry);
        }, "BydHudNavPermissionRepair");
        worker.start();
    }

    private static void scheduleAccessibilityRetry(Context appContext, String reason,
            LocalAdbBridge.Result.Code code, int completedRetries) {
        long delayMs = accessibilityRetryDelay(code,
                NavPermissionStatus.check(appContext).accessibilityServiceEnabled, completedRetries);
        if (delayMs < 0L) return;
        int retry = completedRetries + 1;
        AppEventLogger.event(appContext, "nav_permission_repair accessibility_retry scheduled reason="
                + safe(reason) + " attempt=" + retry + " delayMs=" + delayMs);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                () -> checkAndRepairAsync(appContext, reason, true,
                        LocalAdbBridge.AuthorizationPromptMode.NEVER, retry), delayMs);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static LocalAdbBridge.Result checkAndRepairBlocking(
            Context context,
            String reason,
            boolean allowAdb,
            LocalAdbBridge.AuthorizationPromptMode promptMode,
            long authorizationGeneration) {
        Context appContext = context.getApplicationContext();
        if (HudPrefs.isUserShutdownActive(appContext)) {
            return LocalAdbBridge.Result.partial("Shutdown active");
        }
        LocalAdbBridge.AuthorizationPromptMode safeMode = promptMode == null
                ? LocalAdbBridge.AuthorizationPromptMode.NEVER
                : promptMode;
        synchronized (LOCK) {
            if (safeMode != LocalAdbBridge.AuthorizationPromptMode.NEVER
                    && !LocalAdbBridge.isAuthorizationGenerationCurrent(authorizationGeneration)) {
                return LocalAdbBridge.authorizationSuperseded(appContext, "repair_admission");
            }
            if (running && safeMode == LocalAdbBridge.AuthorizationPromptMode.FORCE) {
                LocalAdbBridge.AuthorizationCancellation cancellation =
                        LocalAdbBridge.cancelPendingAuthorization(authorizationGeneration);
                if (cancellation == null) {
                    return LocalAdbBridge.authorizationSuperseded(appContext, "repair_wait_start");
                }
                authorizationGeneration = cancellation.generation;
                try {
                    AppEventLogger.event(appContext, "nav_permission_repair force_wait"
                            + " pending_auth_cancelled=" + cancellation.socketClosed);
                    long deadline = android.os.SystemClock.elapsedRealtime()
                            + FORCE_WAIT_FOR_ACTIVE_REPAIR_MS;
                    while (running) {
                        long remaining = deadline - android.os.SystemClock.elapsedRealtime();
                        if (remaining <= 0L) {
                            break;
                        }
                        try {
                            LOCK.wait(remaining);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return LocalAdbBridge.Result.partial(
                                    "Interrupted while waiting for active permission repair");
                        }
                    }
                } finally {
                    //Release this wait's cancellation even if no FORCE grant follows.
                    LocalAdbBridge.clearPendingAuthorizationCancellation(cancellation.generation);
                }
            }
            if (safeMode != LocalAdbBridge.AuthorizationPromptMode.NEVER
                    && !LocalAdbBridge.isAuthorizationGenerationCurrent(authorizationGeneration)) {
                return LocalAdbBridge.authorizationSuperseded(appContext, "repair_wait_end");
            }
            if (running) {
                AppEventLogger.event(appContext, "nav_permission_repair skipped reason="
                        + safe(reason) + " running=true");
                return LocalAdbBridge.Result.partial(RESULT_ALREADY_RUNNING);
            }
            running = true;
            lastStartedMs = android.os.SystemClock.elapsedRealtime();
        }
        try {
            return checkAndRepairBlockingOwned(
                    appContext,
                    reason,
                    allowAdb,
                    safeMode,
                    authorizationGeneration);
        } finally {
            finishRepair(appContext);
        }
    }

    //runs one repair after the shared single-flight gate has been acquired.
    private static LocalAdbBridge.Result checkAndRepairBlockingOwned(
            Context appContext,
            String reason,
            boolean allowAdb,
            LocalAdbBridge.AuthorizationPromptMode safeMode,
            long authorizationGeneration) {
        if (HudPrefs.isUserShutdownActive(appContext)) {
            return LocalAdbBridge.Result.partial("Shutdown active");
        }
        if (safeMode != LocalAdbBridge.AuthorizationPromptMode.NEVER
                && !LocalAdbBridge.isAuthorizationGenerationCurrent(authorizationGeneration)) {
            return LocalAdbBridge.authorizationSuperseded(appContext, "repair_owned");
        }
        NavRuntimePermissionStatus before = NavRuntimePermissionStatus.check(appContext);
        boolean keyKnown = LocalAdbBridge.isCurrentKeyKnownAuthorized(appContext);
        AppEventLogger.event(appContext, "nav_permission_repair start reason="
                + safe(reason) + " status=" + before.summary()
                + " keyKnown=" + keyKnown + " mode=" + safeMode);
        if (before.readyForCapture()
                && LocalAdbBridge.canShortCircuitReadyForCapture(appContext, safeMode)) {
            return LocalAdbBridge.Result.alreadyGranted(before.summary());
        }

        if (before.settingsGranted() && !before.readyForCapture()) {
            NavNotificationListenerService.requestRuntimeRebind(appContext, reason);
            sleepQuietly(REBIND_SETTLE_MS);
            if (HudPrefs.isUserShutdownActive(appContext)) {
                return LocalAdbBridge.Result.partial("Shutdown active");
            }
            NavRuntimePermissionStatus rebound = NavRuntimePermissionStatus.check(appContext);
            if (rebound.readyForCapture()
                    && LocalAdbBridge.canShortCircuitReadyForCapture(appContext, safeMode)) {
                AppEventLogger.event(appContext,
                        "nav_permission_repair rebound_ready reason=" + safe(reason));
                return LocalAdbBridge.Result.granted(rebound.summary());
            }
        }

        if (!allowAdb) {
            NavRuntimePermissionStatus afterRebind = NavRuntimePermissionStatus.check(appContext);
            return LocalAdbBridge.Result.partial(afterRebind.summary());
        }

        if (HudPrefs.isUserShutdownActive(appContext)) {
            return LocalAdbBridge.Result.partial("Shutdown active");
        }

        LocalAdbBridge.Result result =
                LocalAdbBridge.grantNavCapturePermissions(
                        appContext, safeMode, authorizationGeneration);
        AppEventLogger.event(appContext, "nav_permission_repair adb_result "
                + result.code + " " + result.message);
        return result;
    }

    private static void finishRepair(Context appContext) {
        synchronized (LOCK) {
            running = false;
            LOCK.notifyAll();
        }
        MainActivity.requestRuntimeStatusRefresh(appContext, true, "permission-repair-result");
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void sleepQuietly(long delayMs) {
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
