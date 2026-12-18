package com.bydhud.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.SystemClock;

import java.util.concurrent.FutureTask;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/** Event-driven admission from a real Waze window plus a coalesced process check. */
final class WazeStartCoordinator {
    private static final ReconcileGate RECONCILE = new ReconcileGate();
    private static final AdbRecoveryGate ADB_RECOVERY = new AdbRecoveryGate();
    private static final Object PROCESS_CHECK_LOCK = new Object();
    private static ProcessCheck pendingProcessCheck;
    private static String lastDecision = "";

    enum Presence { RUNNING, ABSENT, UNAVAILABLE, DEFERRED }

    static boolean refreshRuntime(Context context) {
        boolean enabled = UserRuntimeSession.PROCESS.allowsRuntime(
                HudPrefs.isBootEnabled(context), HudPrefs.isUserShutdownActive(context))
                && (NavCapturePrefs.isHudEnabled(context, WazeDirectChannel.OWNER_PACKAGE)
                || NavHudLiveSender.shouldObserveTbtWithoutHud(context, WazeDirectChannel.OWNER_PACKAGE));
        long updateMs = Long.MIN_VALUE;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(
                    WazeDirectChannel.OWNER_PACKAGE, 0);
            updateMs = info.lastUpdateTime;
        } catch (Exception missing) {
            enabled = false;
        }
        boolean bridgeSupported = WazeRouteLifecycleStore.isBridgeSupported(context);
        synchronized (WazeStartAdmission.PROCESS) {
            WazeStartAdmission.PROCESS.updateRuntime(enabled, updateMs, bridgeSupported);
            ADB_RECOVERY.retainEpoch(enabled && !bridgeSupported
                    ? WazeStartAdmission.PROCESS.epoch() : -1L);
        }
        return enabled;
    }

    static void onAdbDisconnected() {
        ADB_RECOVERY.disconnected();
    }

    static void onAdbConnected(Context context) {
        long epoch = ADB_RECOVERY.connected();
        if (epoch >= 0L && epoch == WazeStartAdmission.PROCESS.epoch()) {
            // This only queues a worker; the handshake may still hold the ADB connection lock.
            requestLegacyReconcile(context, "adb-recovered", epoch);
        }
    }

    static void acceptedRoute(Context context, WazeRouteLifecycleStore.RecordResult result,
            long eventElapsedMs) {
        refreshRuntime(context);
        WazeStartAdmission.PROCESS.acceptedRoute(result.snapshot.active,
                result.rawNavigating, result.terminal, eventElapsedMs);
    }

    static void requestLegacyReconcile(Context context, String reason) {
        requestLegacyReconcile(context, reason, -1L);
    }

    private static void requestLegacyReconcile(Context context, String reason, long expectedEpoch) {
        Context appContext = context.getApplicationContext();
        if (!RECONCILE.request(reason, expectedEpoch)) return;
        Thread worker = new Thread(() -> {
            ReconcileGate.Request request;
            while ((request = RECONCILE.next()) != null) {
                String trigger = request.reason;
                try {
                    if (!refreshRuntime(appContext)
                            || WazeRouteLifecycleStore.isBridgeSupported(appContext)) continue;
                    long epoch = WazeStartAdmission.PROCESS.epoch();
                    if (!request.appliesTo(epoch)) continue;
                    long windowObservedMs = NavAccessibilityService.observeWazeApplicationWindow();
                    refreshRuntime(appContext);
                    boolean windowAccepted = WazeStartAdmission.PROCESS.observedWindow(epoch, windowObservedMs);
                    if (!windowAccepted || !WazeStartAdmission.PROCESS.hasFreshLegacyWindow(
                            epoch, SystemClock.elapsedRealtime())) {
                        ADB_RECOVERY.clear(epoch);
                        logDecision(appContext, "waiting_window", trigger, epoch);
                        continue;
                    }
                    ProcessObservation observation = readProcess(appContext, epoch);
                    refreshRuntime(appContext);
                    observation.publish(WazeStartAdmission.PROCESS, epoch, SystemClock.elapsedRealtime());
                    WazeStartAdmission.Permit permit = WazeStartAdmission.PROCESS.acquire(
                            SystemClock.elapsedRealtime());
                    boolean admitted = permit != null && permit.source == WazeStartAdmission.Source.LEGACY_WINDOW;
                    logDecision(appContext, admitted ? "window_ready" : "waiting_evidence",
                            trigger, epoch);
                    if (admitted) NavHudLiveSender.onWazeLegacyWindowObserved(appContext, trigger);
                } catch (RuntimeException unavailable) {
                    if (AppEventLogger.routine(appContext, "waze-start-reconcile-failed")) {
                        AppEventLogger.event(appContext, FailureDiagnostics.format(
                                unavailable, "waze-start", "reconcile"));
                    }
                    logDecision(appContext, "waiting_UNAVAILABLE", trigger,
                            WazeStartAdmission.PROCESS.epoch());
                }
            }
        }, "BydHudWazePresence");
        worker.setDaemon(true);
        worker.start();
    }

    /** Called only on a channel worker before a new bind, never from the UI thread. */
    static WazeStartAdmission.Permit beforeBind(Context context, boolean retry, String reason) {
        if (!refreshRuntime(context)) return null;
        WazeStartAdmission.Permit permit = beforeBind(WazeStartAdmission.PROCESS, retry,
                SystemClock::elapsedRealtime, epoch -> readProcess(context, epoch),
                () -> refreshRuntime(context));
        logDecision(context, permit == null ? "waiting" : "admitted_" + permit.source,
                reason, WazeStartAdmission.PROCESS.epoch());
        return permit;
    }

    /** The final decision is shared by both channel modes; collaborators keep its races testable. */
    static WazeStartAdmission.Permit beforeBind(WazeStartAdmission admission, boolean retry,
            LongSupplier clock, LongFunction<ProcessObservation> processRead, Runnable refresh) {
        long epoch = admission.epoch();
        WazeStartAdmission.Permit permit = admission.acquire(clock.getAsLong());
        if (retry && (permit == null || permit.source == WazeStartAdmission.Source.LEGACY_WINDOW)
                && admission.hasFreshLegacyWindow(epoch, clock.getAsLong())) {
            ProcessObservation observation = processRead.apply(epoch);
            refresh.run();
            observation.publish(admission, epoch, clock.getAsLong());
            permit = admission.acquire(clock.getAsLong());
        }
        return epoch == admission.epoch() ? permit : null;
    }

    static ProcessObservation readProcess(Context context, long epoch) {
        ProcessCheck check;
        boolean owner;
        ProcessObservation observation;
        synchronized (PROCESS_CHECK_LOCK) {
            if (epoch != WazeStartAdmission.PROCESS.epoch()) {
                return new ProcessObservation(Presence.UNAVAILABLE, epoch, -1L);
            }
            owner = pendingProcessCheck == null || pendingProcessCheck.epoch != epoch;
            if (owner) pendingProcessCheck = new ProcessCheck(context, epoch);
            check = pendingProcessCheck;
        }
        try {
            if (owner) check.task.run();
            observation = check.task.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            AppEventLogger.event(context, FailureDiagnostics.format(
                    interrupted, "waze-start", "wait-process-query"));
            observation = new ProcessObservation(Presence.UNAVAILABLE, epoch, -1L);
        } catch (Exception unavailable) {
            if (AppEventLogger.routine(context, "waze-start-process-failed")) {
                AppEventLogger.event(context, FailureDiagnostics.format(
                        unavailable, "waze-start", "process-query"));
            }
            observation = new ProcessObservation(Presence.UNAVAILABLE, epoch, -1L);
        } finally {
            if (owner) synchronized (PROCESS_CHECK_LOCK) {
                if (pendingProcessCheck == check) pendingProcessCheck = null;
            }
        }
        // Detach the completed query before a fast authorization can trigger a fresh observation.
        if (owner && observation.presence == Presence.DEFERRED) {
            synchronized (WazeStartAdmission.PROCESS) {
                if (WazeStartAdmission.PROCESS.acceptsLegacyObservation(epoch)) {
                    LocalAdbBridge.afterForegroundAuthorization(ADB_RECOVERY, () -> {
                        if (ADB_RECOVERY.consumeConsentRetry(epoch)) {
                            requestLegacyReconcile(context, "adb-consent-ended", epoch);
                        }
                    });
                }
            }
        }
        return observation;
    }

    private static final class ProcessCheck {
        final long epoch;
        final FutureTask<ProcessObservation> task;

        ProcessCheck(Context context, long epoch) {
            this.epoch = epoch;
            task = new FutureTask<>(() -> {
                // Conservative lower bound: sleep or descheduling after the shell read
                // must never make an old result appear freshly observed by its waiter.
                long started = SystemClock.elapsedRealtime();
                long connectionRevision = ADB_RECOVERY.revision();
                Presence presence;
                try {
                    LocalAdbBridge.ShellResult result = LocalAdbBridge.runRuntimeShellCommandOnce(
                            context, "pidof com.waze");
                    presence = result.deferred() ? Presence.DEFERRED
                            : parsePresence(result.exitCode, result.output);
                    if (presence == Presence.UNAVAILABLE
                            && AppEventLogger.routine(context, "waze-start-process-unavailable")) {
                        AppEventLogger.event(context, "waze_start process_query unavailable "
                                + FailureDiagnostics.redact("exit=" + result.exitCode
                                + " status=" + result.status + " error=" + result.error
                                + " truncated=" + result.truncated + " droppedBytes=" + result.droppedBytes
                                + " output=" + result.output + " raw=" + result.raw));
                    }
                } catch (Exception unavailable) {
                    if (AppEventLogger.routine(context, "waze-start-process-command-failed")) {
                        AppEventLogger.event(context, FailureDiagnostics.format(
                                unavailable, "waze-start", "process-command"));
                    }
                    presence = Presence.UNAVAILABLE;
                }
                // Publish recovery once per actual query, before any coalesced waiter can return.
                refreshRuntime(context);
                synchronized (WazeStartAdmission.PROCESS) {
                    if (WazeStartAdmission.PROCESS.acceptsLegacyObservation(epoch)) {
                        if (presence == Presence.DEFERRED) {
                            // Invalidate old proof once, before any waiter can start a new query.
                            WazeStartAdmission.PROCESS.observedProcess(epoch, false, started);
                            ADB_RECOVERY.awaitConsent(epoch);
                        } else if (presence == Presence.UNAVAILABLE) {
                            if (ADB_RECOVERY.awaitRecovery(epoch, connectionRevision)) {
                                requestLegacyReconcile(context, "adb-recovered-during-check", epoch);
                            }
                        } else {
                            ADB_RECOVERY.clear(epoch);
                        }
                    }
                }
                return new ProcessObservation(presence, epoch, started);
            });
        }
    }

    static final class ProcessObservation {
        final Presence presence;
        final long epoch;
        final long startedElapsedMs;

        ProcessObservation(Presence presence, long epoch, long startedElapsedMs) {
            this.presence = presence;
            this.epoch = epoch;
            this.startedElapsedMs = startedElapsedMs;
        }

        void publish(WazeStartAdmission admission, long expectedEpoch, long nowElapsedMs) {
            if (presence != Presence.DEFERRED) {
                admission.observedProcess(expectedEpoch, canAdmit(expectedEpoch, nowElapsedMs),
                        startedElapsedMs);
            }
        }

        boolean canAdmit(long expectedEpoch, long nowElapsedMs) {
            return presence == Presence.RUNNING && epoch == expectedEpoch
                    && startedElapsedMs >= 0L && nowElapsedMs >= startedElapsedMs
                    && nowElapsedMs - startedElapsedMs <= WazeStartAdmission.FRESH_MS;
        }
    }

    static Presence parsePresence(int exitCode, String output) {
        String value = output == null ? "" : output.trim();
        if ((exitCode == 0 || exitCode == 1) && value.isEmpty()) return Presence.ABSENT;
        if (exitCode != 0 || !value.matches("[1-9][0-9]*(\\s+[1-9][0-9]*)*")) {
            return Presence.UNAVAILABLE;
        }
        return Presence.RUNNING;
    }

    private static synchronized void logDecision(Context context, String decision,
            String reason, long epoch) {
        String key = decision + ":" + epoch;
        if (key.equals(lastDecision)) return;
        lastDecision = key;
        AppEventLogger.event(context, "waze_start " + decision + " epoch=" + epoch
                + " trigger=" + reason);
    }

    /** One worker plus one coalesced follow-up; a launch during a check is not lost. */
    static final class ReconcileGate {
        private boolean running;
        private Request pending;

        static final class Request {
            final String reason;
            final long expectedEpoch;

            Request(String reason, long expectedEpoch) {
                this.reason = reason;
                this.expectedEpoch = expectedEpoch;
            }

            boolean appliesTo(long epoch) {
                return expectedEpoch < 0L || expectedEpoch == epoch;
            }
        }

        synchronized boolean request(String reason, long expectedEpoch) {
            // A reconnect must not replace an independently observed user/window event.
            if (pending == null || expectedEpoch < 0L
                    || (pending.expectedEpoch >= 0L && expectedEpoch >= pending.expectedEpoch)) {
                pending = new Request(reason == null ? "event" : reason, expectedEpoch);
            }
            if (running) return false;
            running = true;
            return true;
        }

        synchronized Request next() {
            Request next = pending;
            pending = null;
            if (next == null) running = false;
            return next;
        }
    }
}
