package com.bydhud.app;

//converts parser snapshots into HUD commands so live route evidence reaches the cluster consistently.

import android.content.Context;
import android.app.ActivityManager;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

//defines the NavHudLiveSender module boundary so related behavior stays readable inside one unit.
final class NavHudLiveSender {
    private static final String TAG = "BydHudNavLive";
    private static final String WAZE_PACKAGE = "com.waze";
    private static final String MANUAL_TBT_OWNER = VehicleTbtPublisher.MANUAL_OWNER;
    private static final long SEND_INTERVAL_MS = 1000L;
    private static final long HUD_CHECK_INTERVAL_MS = 500L;
    private static final HudCheckState IDLE_HUD_CHECK = new HudCheckState();
    private static final long TBT_TEARDOWN_RETRY_MS = 30_000L;
    private static final long ACTIVE_ROUTE_STALE_CLEAR_MS = 15000L;
    private static final long WAZE_DIRECT_TIMEOUT_MS = 5000L;
    private static final long WAZE_ROUTE_STATE_REQUEST_INTERVAL_MS = 5000L;
    private static final long WAZE_SPEED_LIMIT_EXPIRY_MS = 60_000L;
    static final int WAZE_CAP_SPEED_LIMIT_HEARTBEAT = 1;
    private static final long WAZE_SURFACE_READY_TIMEOUT_MS = 5000L;
    private static final long WAZE_SURFACE_HANDOFF_POLL_MS = 100L;
    private static final long GMAPS_DIRECT_TIMEOUT_MS = 5000L;

    private static volatile NavHudLiveSender instance;
    private static boolean wazeBridgeMetadataSeen;
    private static long acceptedWazeBridgeGeneration;
    private static int acceptedWazeBridgeCapabilities;

    //keeps this HUD step isolated so cluster payload behavior stays predictable.
    static synchronized NavHudLiveSender get(Context context) {
        if (instance == null) {
            instance = new NavHudLiveSender(context.getApplicationContext());
        }
        return instance;
    }

    static void onWazeCamera(Context context, CruiseTrafficLight.Event event) {
        NavHudLiveSender current = instance;
        if (current == null && HudPrefs.cruiseLightUiSettings(context).mode != ManeuverTrafficLight.OFF
                && UserRuntimeSession.PROCESS.allowsRuntime(
                        HudPrefs.isBootEnabled(context), HudPrefs.isUserShutdownActive(context))) {
            current = get(context);
        }
        if (current == null) return;
        NavHudLiveSender target = current;
        target.handler.post(() -> {
            if (!target.isRuntimeEnabled()) return;
            if (!target.cruiseLights.accept(event)) {
                if (HudPrefs.cruiseLightUiSettings(target.context).mode != ManeuverTrafficLight.OFF) {
                    target.lightDiagnostic("cruise_rejected:stale_or_capacity");
                }
                return;
            }
            if (!target.maneuverLightTickPending || "active".equals(event.routeState) || "end".equals(event.kind)) {
                target.refreshManeuverLight();
            }
        });
    }

    static boolean usesWazeSurfaceTransfer(Context context) {
        NavHudLiveSender current = instance;
        return current != null && current.wazeDirectNavigating
                && current.wazeSurfaceTransferForRoute != null
                ? current.wazeSurfaceTransferForRoute
                : HudPrefs.isWazeCustomSurfaceEnabled(context);
    }

    /** Captures independent cached channels without starting or querying either producer. */
    static JSONObject configurationSnapshot() throws Exception {
        NavHudLiveSender current = instance;
        if (current == null) {
            return new JSONObject().put("status", "unavailable")
                    .put("reason", "not_initialized");
        }
        if (Looper.myLooper() == current.handler.getLooper()) {
            return current.configurationSnapshotOnOwner();
        }
        FutureTask<JSONObject> capture = new FutureTask<>(current::configurationSnapshotOnOwner);
        if (!current.handler.post(capture)) {
            return new JSONObject().put("status", "unavailable")
                    .put("reason", "owner_thread_stopped");
        }
        try {
            return capture.get(1_500L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            return new JSONObject().put("status", "timeout").put("reason", "owner_thread_busy");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            current.handler.removeCallbacks(capture);
            capture.cancel(false);
        }
    }

    private JSONObject configurationSnapshotOnOwner() throws Exception {
        JSONObject waze = new JSONObject().put("handshakeAvailable", wazeDirectHandshakeAvailable)
                .put("navigating", wazeDirectNavigating).put("frameReceived", wazeDirectFrameReceived)
                .put("routeEnded", wazeDirectRouteEnded).put("terminalFence", wazeDirectRouteTerminalFence)
                .put("routeGeneration", wazeRouteGeneration)
                .put("terminalBridgeGeneration", wazeDirectTerminalBridgeGeneration)
                .put("clusterFramePresent", latestWazeClusterFrame != null)
                .put("clusterFrameSessionGeneration", latestWazeClusterFrameSessionGeneration)
                .put("surfaceFramePresent", latestWazeSurfaceFrame != null)
                .put("surfaceFrameSessionGeneration", latestWazeSurfaceFrameSessionGeneration)
                .put("surfaceActive", wazeSurfaceActive).put("surfaceVisible", wazeSurfaceVisible)
                .put("surfaceSourceSelected", wazeSurfaceSourceSelected)
                .put("surfaceLaunchPending", wazeSurfaceLaunchPending)
                .put("surfaceEnabledForRoute", wazeSurfaceEnabledForRoute)
                .put("surfaceDismissedForRoute", wazeSurfaceDismissedForRoute)
                .put("frameAgeMs", new JSONObject().put("status", "unsupported")
                        .put("reason", "not_recorded"));
        JSONObject gmaps = new JSONObject().put("handshakeAvailable", gmapsDirectHandshakeAvailable)
                .put("state", gmapsDirectState.name()).put("stateSessionGeneration", gmapsDirectStateSessionGeneration)
                .put("producerEpoch", gmapsDirectStateProducerEpoch)
                .put("routeGeneration", gmapsDirectStateRouteGeneration)
                .put("frameReceived", gmapsDirectFrameReceived).put("framePresent", latestGMapsDirectFrame != null)
                .put("frameSessionGeneration", latestGMapsDirectFrameSessionGeneration)
                .put("timedOut", gmapsDirectTimedOut).put("routeEnded", gmapsDirectRouteEnded)
                .put("frameAgeMs", new JSONObject().put("status", "unsupported")
                        .put("reason", "not_recorded"));
        return new JSONObject().put("status", "ok").put("source", "process_memory")
                .put("capturedElapsedMs", SystemClock.elapsedRealtime())
                .put("coherence", "existing_owner_thread").put("active", active)
                .put("activePackage", activePackage).put("stopInProgress", stopInProgress)
                .put("runtimeReinitInProgress", runtimeReinitInProgress)
                .put("sourceSwitchInProgress", sourceSwitchInProgress)
                .put("pendingSourceSwitchPackage", pendingSourceSwitchPackage)
                .put("lifecycleGeneration", tbtLifecycleToken).put("sourceSwitchGeneration", sourceSwitchToken)
                .put("manualTbtActive", manualTbtActive).put("manualTbtGeneration", manualTbtGeneration)
                .put("manualHudCheckRunning", hudCheckState.running)
                .put("manualMapLiveRunning", mapLiveState.running)
                .put("manualMapLiveSession", mapLiveState.session)
                .put("wazeObserver", tbtWazeObserver).put("gmapsObserver", tbtGMapsObserver)
                .put("waze", waze).put("gmaps", gmaps);
    }

    // Only UI/user entrypoints arm this bit; get(), callbacks and saved selections do not.
    static boolean activateUserRuntime(Context context) {
        if (HudPrefs.isUserShutdownActive(context)) return false;
        UserRuntimeSession.PROCESS.activate();
        ShellRuntimeSession.armAsync(context);
        ShanghaiTestController.get(context).recoverOwned("runtime-enable");
        return true;
    }

    static HudMapLiveState mapLiveSnapshot() {
        NavHudLiveSender current = instance;
        return current == null ? HudMapLiveState.STOPPED : current.mapLiveState;
    }

    public static HudMapProfileCalibrationState mapProfileSnapshot() {
        NavHudLiveSender current = instance;
        return current == null ? HudMapProfileCalibrationState.STOPPED
                : current.mapProfileCalibrationState;
    }

    public static void startMapProfile(Context context, HudMapProfile profile) {
        NavHudLiveSender current = get(context);
        if (profile == null) {
            current.handler.post(() -> current.rejectMapProfileStart("missing-profile"));
            return;
        }
        if (!activateUserRuntime(context)) {
            current.handler.post(() -> current.rejectMapProfileStart("user-shutdown"));
            return;
        }
        current.handler.post(() -> current.requestMapProfileStartOnWorker(profile));
    }

    public static void updateMapProfile(HudMapProfile profile) {
        NavHudLiveSender current = instance;
        if (current != null && profile != null) {
            current.handler.post(() -> {
                current.queuedMapProfileDraft = profile;
                if (!current.mapProfileUpdateQueued) {
                    current.mapProfileUpdateQueued = true;
                    current.handler.postDelayed(current.publishMapProfileDraft, 32L);
                }
            });
        }
    }

    public static void stopMapProfile(String reason) {
        NavHudLiveSender current = instance;
        if (current != null) {
            current.handler.post(() -> current.stopMapProfileOnWorker(reason));
        }
    }

    static void startMapLive(Context context) {
        NavHudLiveSender current = get(context);
        if (HudPrefs.isUserShutdownActive(context)) {
            current.handler.post(() -> current.log("map_live start rejected reason=user-shutdown"));
            return;
        }
        if (ShanghaiOutputGate.isSuspended()) {
            current.handler.post(() -> current.log("map_live start rejected reason=shanghai-active"));
            return;
        }
        if (HudPrefs.mapSettings(context).mode != HudMapSettings.EXPERIMENTAL) {
            current.handler.post(() -> current.log("map_live start rejected reason=map-mode-not-experimental"));
            return;
        }
        if (!activateUserRuntime(context)) {
            current.log("map_live start rejected reason=user-shutdown");
            return;
        }
        current.handler.post(current::requestMapLiveStartOnWorker);
    }

    static void stopMapLiveIfRunning(String reason) {
        NavHudLiveSender current = instance;
        if (current != null) current.handler.post(() -> current.stopMapLiveOnWorker(reason));
    }

    static void refreshMapLiveSettings(String reason) {
        NavHudLiveSender current = instance;
        if (current == null) return;
        HudMapLiveState snapshot = current.mapLiveState;
        if (!snapshot.running) return;
        synchronized (current) {
            current.queuedMapLiveSession = snapshot.session;
            current.queuedMapLiveReason = reason;
            if (current.mapLiveRefreshQueued) return;
            current.mapLiveRefreshQueued = true;
        }
        current.handler.postDelayed(current.publishMapLiveSettings, 32L);
    }

    static void onNativeSpeedBitmapChanged(String owner) {
        NavHudLiveSender current = instance;
        if (current == null) return;
        current.handler.post(() -> {
            if (!current.isRuntimeEnabled() || ShanghaiOutputGate.isSuspended()) return;
            current.republishLatestDirectFrame(owner, "native-speed-fallback");
        });
    }

    /** The navigator whose running route would switch the dashboard to TBT now, or empty. */
    static String automaticTbtOwner() {
        NavHudLiveSender current = instance;
        return current == null ? "" : current.tbtPublisher.automaticTbtOwner();
    }

    static void onStatusChecksAllowed(boolean allowed) {
        NavHudLiveSender current = instance;
        if (current != null) {
            current.handler.post(() -> current.tbtPublisher.onStatusChecksAllowed(allowed));
        }
    }

    void resumeAfterShanghai() {
        handler.post(() -> {
            if (!isRuntimeEnabled()) return;
            tbtPublisher.resumeAfterShanghai();
            String owner = normalizePackage(tbtPublisher.ownerPackage());
            if (!hasLatestDirectFrame(owner)) owner = normalizePackage(activePackage);
            if (hasLatestDirectFrame(owner) && replayPackageEnabled(owner)) {
                republishLatestDirectFrame(owner, "shanghai-finished");
            }
            hudOutput.resumeAfterShanghai();
        });
    }

    void reconcileRuntimeChannels(String reason) {
        handler.post(() -> {
            if (!isRuntimeEnabled() || HudRuntimeUpgradeGuard.hasPendingHardReset(context)) return;
            // A wait-route or observer request on this same handler also satisfies the refresh.
            lastWazeRouteStateRequestMs = 0L;
            String selected = NavCapturePrefs.getHudPackage(context);
            if (!selected.isEmpty()) startOnMain(selected, reason);
            refreshTbtObserversOnMain();
            if (lastWazeRouteStateRequestMs == 0L) requestWazeRouteStateSnapshot(reason, true);
        });
    }

    private boolean isRuntimeEnabled() {
        return UserRuntimeSession.PROCESS.allowsRuntime(
                HudPrefs.isBootEnabled(context), HudPrefs.isUserShutdownActive(context));
    }

    private void checkpointOutput() { checkpointOutput(null); }

    private void logHudCheckUserUpdate(HudCheckState state, String reason) {
        try {
            log("hud_check user_update reason=" + safeReason(reason)
                    + " state=" + state.checkpoint().toString());
        } catch (Exception error) {
            String detail = "hud_check user_update checkpoint failed exception="
                    + error.getClass().getName() + ":" + safeReason(error.getMessage())
                    + " stack=" + Log.getStackTraceString(error);
            Log.e(TAG, detail, error);
            log(detail);
        }
    }

    private void checkpointOutput(Runnable completion) {
        try {
            JSONObject check = hudCheckState.checkpoint();
            if (!HudCheckState.experimentalControlsEnabled()) {
                String saved = ShellRuntimeSession.prefs(context).getString("output", "");
                JSONObject previous = null;
                try {
                    if (!saved.isEmpty()) {
                        JSONObject priorOutput = new JSONObject(saved);
                        if (priorOutput.has("check")) previous = priorOutput.getJSONObject("check");
                    }
                } catch (org.json.JSONException error) {
                    Log.e(TAG, "cannot retain hidden HUD Check selections from invalid checkpoint", error);
                    log("cannot retain hidden HUD Check selections from invalid checkpoint "
                            + error.getClass().getName() + ":" + safeReason(error.getMessage())
                            + " stack=" + Log.getStackTraceString(error));
                }
                check = hudCheckState.checkpointForStableRelease(previous);
            }
            JSONObject state = new JSONObject().put("check", check)
                    .put("mapLive", mapLiveState.running);
            HudMapProfile draft = mapProfileCalibrationState.running ? mapProfileCalibrationState.draft : null;
            if (draft != null) state.put("profile", draft.toJson());
            ShellRuntimeSession.checkpointOutput(context, state.toString(),
                    completion == null ? null : () -> handler.post(completion));
        } catch (Exception error) {
            Log.e(TAG, "runtime output checkpoint failed", error);
            log("runtime output checkpoint failed " + error.getClass().getName()
                    + ":" + safeReason(error.getMessage()) + " stack=" + Log.getStackTraceString(error));
            if (completion != null) completion.run();
        }
    }

    void restoreOutputSession() {
        String checkpoint = ShellRuntimeSession.prefs(context).getString("output", "");
        if (checkpoint.isEmpty()) return;
        handler.post(() -> {
            if (!isRuntimeEnabled() || hudCheckState.running || mapLiveState.running
                    || mapLiveStartPending || mapProfileStartPending) return;
            try {
                JSONObject state = new JSONObject(checkpoint);
                JSONObject profile = state.optJSONObject("profile");
                if (profile != null) {
                    startMapProfile(context, HudMapProfile.fromJson(profile));
                } else if (state.optBoolean("mapLive")) {
                    startMapLive(context);
                } else if (state.has("check")) {
                    JSONObject savedCheck = state.getJSONObject("check");
                    HudCheckState restored = HudCheckState.restore(savedCheck);
                    String savedMode = savedCheck.optString("mode", HudCheckState.Mode.BASIC.name());
                    if (!restored.mode.name().equals(savedMode)) {
                        log("runtime output restore unknown check mode=" + savedMode + "; stopped Basic selected");
                    }
                    updateHudCheck(previous -> restored, "shell-session-recovery");
                }
            } catch (Exception error) {
                log(FailureDiagnostics.format(error, "output-session", "restore"));
            }
        });
    }

    static void onOutputPreferenceChanged(String key) {
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        if (current != null) {
            int speedLimitMode = "speed_limit_mode".equals(key)
                    ? HudPrefs.speedLimitMode(current.context) : -1;
            current.handler.post(() -> current.onOutputPreferenceChangedOnMain(
                    key, speedLimitMode));
        }
    }

    static void onNavigatorPackageChanged(String packageName, boolean removed) {
        NavigatorRouteReceiver.packageChanged(packageName);
        if (!NativeEtaTransportPolicy.isAmapPackageName(packageName) && !isDirectNavigator(packageName)) return;
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        if (current != null) {
            current.handler.post(() -> {
                if (!isDirectNavigator(packageName)) {
                    current.tbtPublisher.onPackageChanged(packageName);
                } else if (removed || !current.replayPackageEnabled(packageName)) {
                    if (WAZE_PACKAGE.equals(packageName)) {
                        current.latestWazeClusterFrame = null;
                        current.latestWazeSurfaceFrame = null;
                    } else {
                        current.latestGMapsDirectFrame = null;
                    }
                    current.tbtPublisher.invalidateDirectReplay(packageName, "package-lost");
                }
            });
        }
    }

    /** A validated V2 identity is a structural capability signal, not a signer
     * decision; refresh this sender's startup capability cache before dispatch. */
    static void noteWazeV2BridgeObserved(Context context) {
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        if (current != null) {
            current.handler.post(current::markWazeBridgeSupportedFromV2);
        }
    }

    private void markWazeBridgeSupportedFromV2() {
        long versionCode = Long.MIN_VALUE;
        long lastUpdateTime = Long.MIN_VALUE;
        try {
            PackageInfo packageInfo = context.getPackageManager().getPackageInfo(WAZE_PACKAGE, 0);
            versionCode = packageInfo.getLongVersionCode();
            lastUpdateTime = packageInfo.lastUpdateTime;
        } catch (Throwable error) {
            log("waze v2 capability metadata unavailable error="
                    + error.getClass().getSimpleName());
        }
        cachedWazeVersionCode = versionCode;
        cachedWazeLastUpdateTime = lastUpdateTime;
        cachedWazeBridgeSupported = true;
        log("waze v2 structural capability observed versionCode=" + versionCode
                + " lastUpdateTime=" + lastUpdateTime);
    }

    static void onWazeRouteLifecycleEvent(long eventElapsedMs,
            WazeRouteLifecycleStore.RecordResult result) {
        WazeRouteLifecycleStore.Snapshot snapshot = result.snapshot;
        boolean routeActive = snapshot.active;
        long bridgeGeneration = snapshot.bridgeGeneration;
        int bridgeCapabilities = snapshot.bridgeCapabilities;
        NavHudLiveSender current;
        boolean bridgeTransition = false;
        synchronized (NavHudLiveSender.class) {
            current = instance;
            if (routeActive) {
                bridgeTransition = shouldClearWazeSpeedForBridgeTransition(
                        wazeBridgeMetadataSeen,
                        acceptedWazeBridgeGeneration, acceptedWazeBridgeCapabilities,
                        bridgeGeneration, bridgeCapabilities);
                wazeBridgeMetadataSeen = true;
                acceptedWazeBridgeGeneration = bridgeGeneration;
                acceptedWazeBridgeCapabilities = bridgeCapabilities;
            }
        }
        if (result.terminal || bridgeTransition) DirectSpeedLimitStore.clear(WAZE_PACKAGE);
        if (current != null) {
            boolean clearSpeed = bridgeTransition;
            current.handler.post(() -> current.onWazeRouteLifecycleEventOnMain(
                    result, eventElapsedMs, clearSpeed));
        }
    }

    static boolean shouldClearWazeSpeedForBridgeTransition(
            boolean metadataSeen, long previousGeneration, int previousCapabilities,
            long bridgeGeneration, int bridgeCapabilities) {
        boolean heartbeatChanged = ((previousCapabilities ^ bridgeCapabilities)
                & WAZE_CAP_SPEED_LIMIT_HEARTBEAT) != 0;
        return metadataSeen
                ? previousGeneration != bridgeGeneration || heartbeatChanged
                : bridgeGeneration != 0L
                || (bridgeCapabilities & WAZE_CAP_SPEED_LIMIT_HEARTBEAT) != 0;
    }

    static boolean shouldRestartWazeDirectForLifecycle(
            boolean changed, boolean channelActive, boolean navigating) {
        return !channelActive || (changed && !navigating);
    }

    static boolean shouldRecoverWazeDirectForLifecycle(boolean changed, boolean navigating) {
        return navigating || !changed;
    }

    static boolean shouldCloseWazeForSupersedingInactiveSnapshotForTest(
            boolean supersedingInactive, boolean wazeNavigating, boolean observerActive,
            boolean publisherRouteActive, String publisherOwner) {
        return supersedingInactive && (wazeNavigating || observerActive
                || publisherRouteActive && WAZE_PACKAGE.equals(normalizePackage(publisherOwner)));
    }

    static boolean shouldAcceptWazeNavigationStartAfterTerminalForTest(
            boolean terminalFence) {
        return !terminalFence;
    }

    static boolean shouldAcceptWazeFrameAfterTerminalForTest(
            boolean terminalFence, boolean frameOtherwiseCurrent) {
        return !terminalFence && frameOtherwiseCurrent;
    }

    static boolean shouldOpenLegacyRearmForTest(
            boolean rearmPending, int sessionFloor, int callbackSessionGeneration) {
        return !rearmPending || callbackSessionGeneration > sessionFloor;
    }

    static boolean shouldOpenLegacyRearmForChannelForTest(
            boolean surfaceChannel,
            boolean directRearmPending, int directSessionFloor,
            boolean surfaceRearmPending, int surfaceSessionFloor,
            int callbackSessionGeneration) {
        return shouldOpenLegacyRearmForTest(
                surfaceChannel ? surfaceRearmPending : directRearmPending,
                surfaceChannel ? surfaceSessionFloor : directSessionFloor,
                callbackSessionGeneration);
    }

    /** A Surface frame may claim HUD guidance only when it contains route evidence. */
    static boolean isUsableWazeNavigationFrame(DirectTbtFrame frame) {
        return frame != null && frame.hasGuidance();
    }

    /** Separates display readiness from the data-source claim made by that display. */
    static boolean shouldSelectWazeSurfaceSource(
            boolean routeCurrent, boolean windowReady, boolean framePresent,
            boolean frameCurrent, boolean frameUsable, boolean terminal,
            boolean hudEnabled, boolean runtimeEnabled) {
        return runtimeEnabled && hudEnabled && routeCurrent && windowReady
                && !terminal && framePresent && frameCurrent && frameUsable;
    }

    static boolean shouldRestoreWazeClusterWithoutClear(
            boolean sourceSelected, boolean successorPresent,
            boolean successorCurrent, boolean successorUsable) {
        return sourceSelected && successorPresent
                && successorCurrent && successorUsable;
    }

    static boolean shouldRenewWazeLeaseForSource(
            boolean hudOwner, boolean surfaceCallback,
            boolean surfaceSourceSelected) {
        return hudOwner && surfaceCallback == surfaceSourceSelected;
    }

    static boolean shouldReleaseWazeSurfaceBeforeHudStopForTest(
            boolean wazePackage, boolean retainTbtRoute,
            boolean surfaceSourceSelected) {
        return wazePackage && retainTbtRoute && surfaceSourceSelected;
    }

    static boolean isCurrentWazeSurfaceCacheIdentityForTest(
            boolean framePresent, long frameDeliveryGeneration,
            long currentDeliveryGeneration) {
        return framePresent && frameDeliveryGeneration == currentDeliveryGeneration;
    }

    static boolean isCurrentWazeSurfaceWindowIdentity(
            long frameInstanceId, long frameEpoch,
            long currentInstanceId, long currentEpoch, boolean validSurface) {
        return validSurface && frameInstanceId > 0L && frameEpoch > 0L
                && frameInstanceId == currentInstanceId && frameEpoch == currentEpoch;
    }

    private boolean openLegacyRearmIfFreshSession(
            int callbackSessionGeneration, String source) {
        return openLegacyRearmIfFreshSession(
                callbackSessionGeneration, source, false);
    }

    private boolean openLegacyRearmIfFreshSession(
            int callbackSessionGeneration, String source, boolean surfaceChannel) {
        boolean rearmPending = surfaceChannel
                ? wazeLegacySurfaceRearmPending : wazeLegacyDirectRearmPending;
        int sessionFloor = surfaceChannel
                ? wazeLegacySurfaceSessionFloor : wazeLegacyDirectSessionFloor;
        if (!rearmPending) {
            return !wazeDirectRouteTerminalFence;
        }
        if (!shouldOpenLegacyRearmForChannelForTest(
                surfaceChannel,
                wazeLegacyDirectRearmPending, wazeLegacyDirectSessionFloor,
                wazeLegacySurfaceRearmPending, wazeLegacySurfaceSessionFloor,
                callbackSessionGeneration)) {
            log("legacy callback blocked by pending rearm source=" + safeReason(source)
                    + " callbackSession=" + callbackSessionGeneration
                    + " sessionFloor=" + sessionFloor
                    + " channel=" + (surfaceChannel ? "surface" : "cluster"));
            return false;
        }
        if (surfaceChannel) {
            wazeLegacySurfaceRearmPending = false;
            wazeLegacySurfaceSessionFloor = -1;
        } else {
            wazeLegacyDirectRearmPending = false;
            wazeLegacyDirectSessionFloor = -1;
        }
        wazeDirectRouteTerminalFence = false;
        log("legacy session proof opened source=" + safeReason(source)
                + " callbackSession=" + callbackSessionGeneration
                + " channel=" + (surfaceChannel ? "surface" : "cluster"));
        return true;
    }

    void onWazeAlertsPreferenceChanged(boolean enabled) {
        handler.post(() -> {
            if (!enabled) {
                DirectTbtFrame clusterFrame = latestWazeClusterFrame;
                if (clusterFrame != null) {
                    latestWazeClusterFrame = clusterFrame.withAlertOverlay(
                            DirectTbtFrame.AlertOverlay.inactive());
                }
                DirectTbtFrame surfaceFrame = latestWazeSurfaceFrame;
                if (surfaceFrame != null) {
                    latestWazeSurfaceFrame = surfaceFrame.withAlertOverlay(
                            DirectTbtFrame.AlertOverlay.inactive());
                }
                // Surface can retain a cluster alert without owning an alert callback.
                tbtPublisher.clearWazeAlert(wazeDirectChannel.sessionGeneration());
            }
        });
        wazeDirectChannel.onWazeAlertsPreferenceChanged(enabled);
        wazeSurfaceDirectChannel.onWazeAlertsPreferenceChanged(enabled);
    }

    boolean isWazeDirectChannelActiveForProbe() {
        return wazeDirectChannel.isActive();
    }

    static synchronized HudCheckState hudCheckSnapshot() {
        return instance == null ? IDLE_HUD_CHECK : instance.hudCheckState;
    }

    static synchronized String hudCheckStatus(boolean ukrainian) {
        return hudCheckStatus(ukrainian ? "uk" : "en");
    }

    static synchronized String hudCheckStatus(String language) {
        if (instance == null) return "";
        String startError = instance.hudCheckStartError;
        if (!startError.isEmpty()) {
            return ("uk".equals(language) ? "Denza OEM Test: помилка запуску: "
                    : "ru".equals(language) ? "Denza OEM Test: ошибка запуска: "
                    : "Denza OEM Test: start failed: ") + startError;
        }
        if (!instance.hudCheckState.running) return "";
        return instance.hudOutput.hudCheckStatus(language) + " · "
                + instance.tbtPublisher.hudCheckStatus(language);
    }

    void updateHudCheck(UnaryOperator<HudCheckState> action, String reason) {
        handler.post(() -> {
            HudCheckState previous = hudCheckState;
            HudCheckState updated = action.apply(previous);
            HudCheckState next = HudCheckState.experimentalControlsEnabled()
                    ? updated : updated.forStableRelease();
            if (next.running && !isRuntimeEnabled()) return;
            if (next.equals(previous)) return;
            hudCheckStartError = "";
            if (next.running && mapProfileCalibrationState.running) {
                stopMapProfileOnWorker("hud-check-start:" + safeReason(reason),
                        () -> updateHudCheck(action, reason));
                return;
            }
            if (next.running && mapProfileStartPending) {
                stopMapProfileOnWorker("hud-check-replaces-pending-map-profile");
                Runnable startHudCheck = () -> updateHudCheck(action, reason);
                if (mapLiveState.running) {
                    stopMapLiveOnWorker("hud-check-replaces-map-live", true, startHudCheck);
                } else {
                    stopManualOnWorker("hud-check-replaces-map-profile", true, startHudCheck);
                }
                return;
            }
            logHudCheckUserUpdate(next, reason);
            if (hudCheckWriterTransitionPending) {
                handler.removeCallbacks(hudCheckTick);
                if (!next.running) stopDenzaOemReplay("hud-check-stopped-during-writer-change");
                hudCheckState = next;
                checkpointOutput();
                MainActivity.publishSharedUiStateChange();
                return;
            }
            if ((!previous.running && next.running) || (previous.running && (!next.running
                    || HudCheckChannelPolicy.changesWriter(previous, next)))) {
                handler.removeCallbacks(hudCheckTick);
                stopDenzaOemReplay("hud-check-writer-change:" + safeReason(reason));
                hudCheckState = next;
                checkpointOutput();
                hudCheckWriterTransitionPending = true;
                surrenderManeuverLight();
                tbtPublisher.setHudCheckTransitionPending(true);
                advanceTbtLifecycleToken();
                long transition = ++hudCheckWriterTransitionGeneration;
                stopManualOnWorker("hud-check-writer-change:" + safeReason(reason), false,
                        () -> {
                            if (transition != hudCheckWriterTransitionGeneration) return;
                            hudCheckWriterTransitionPending = false;
                            tbtPublisher.setHudCheckTransitionPending(false);
                            if (hudCheckState.running && isRuntimeEnabled()) {
                                startManualOnWorker(hudCheckState.toHudState(),
                                        "hud-check-writer-change-complete:" + safeReason(reason));
                                if (!hudCheckState.isDenzaOem()) {
                                    handler.postDelayed(hudCheckTick,
                                            hudCheckIntervalMs(hudCheckState));
                                }
                            } else {
                                hudOutput.completeManualWriterChange("hud-check-transition-stopped");
                                if (isRuntimeEnabled() && !HudPrefs.isUserShutdownActive(context)) {
                                    selectRemainingTbtRoute(MANUAL_TBT_OWNER,
                                            "hud-check-stopped-during-writer-change");
                                }
                            }
                            MainActivity.publishSharedUiStateChange();
                        }, true, true);
                MainActivity.publishSharedUiStateChange();
                return;
            }
            handler.removeCallbacks(hudCheckTick);
            hudCheckState = next;
            checkpointOutput();
            if (next.running) {
                if (previous.running) {
                    if (next.isDenzaOem()) {
                        tbtPublisher.setHudCheckOutput(next);
                        hudOutput.configureHudCheckOutput(next, reason);
                    }
                    publishManualOnWorker(next.toHudState(), reason);
                }
                else startManualOnWorker(next.toHudState(), reason);
                if (!next.isDenzaOem()) {
                    handler.postDelayed(hudCheckTick, hudCheckIntervalMs(next));
                }
            }
            MainActivity.publishSharedUiStateChange();
        });
    }

    static void stopHudCheckIfRunning(String reason) {
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        // Enqueue even if Start is still waiting on the worker; FIFO makes Stop win.
        if (current != null) current.updateHudCheck(
                HudCheckState::stop, reason);
    }

    static void stopBasicHudCheckOnBackground() {
        // Keep the Basic background stop, but retain its format for the next diagnostic mode.
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        if (current != null) current.updateHudCheck(state -> state.mode == HudCheckState.Mode.BASIC
                ? state.stop() : state, "hud-check-background");
    }

    static boolean isCurrentMapLiveSessionForTest(HudMapLiveState state, long session) {
        return state != null && state.running && session > 0L && state.session == session;
    }

    private void requestMapLiveStartOnWorker() {
        if (mapLiveState.running || mapLiveStartPending) return;
        long request = ++mapLiveRequestGeneration;
        String rejected = mapLiveStartGateFailure();
        if (!rejected.isEmpty()) {
            log("map_live start rejected reason=" + rejected);
            return;
        }
        mapLiveStartPending = true;
        stopManualOnWorker("map-live-start-replaces-manual-test", false,
                () -> acceptMapLiveStart(request));
    }

    private void requestMapProfileStartOnWorker(HudMapProfile profile) {
        if (mapProfileCalibrationState.running) {
            updateMapProfileOnWorker(profile);
            return;
        }
        if (mapProfileStartPending) return;
        String rejected = mapProfileStartGateFailure(profile);
        if (!rejected.isEmpty()) {
            rejectMapProfileStart(rejected);
            return;
        }
        long request = ++mapProfileRequestGeneration;
        mapProfileStartPending = true;
        pendingMapProfileDraft = null;
        stopHudCheckForMapProfileOnWorker();
        Runnable begin = () -> acceptMapProfileStart(request, profile);
        if (mapLiveState.running) {
            stopMapLiveOnWorker("map-profile-replaces-layout-test", false, begin);
        } else if (manualTbtActive) {
            stopManualOnWorker("map-profile-replaces-manual-test", false, begin);
        } else {
            begin.run();
        }
    }

    private void acceptMapProfileStart(long request, HudMapProfile profile) {
        if (!mapProfileStartPending || request != mapProfileRequestGeneration) return;
        mapProfileStartPending = false;
        HudMapProfile acceptedProfile = pendingMapProfileDraft == null
                ? profile : pendingMapProfileDraft;
        pendingMapProfileDraft = null;
        String rejected = mapProfileStartGateFailure(acceptedProfile);
        if (!rejected.isEmpty()) {
            rejectMapProfileStart(rejected);
            return;
        }
        mapProfileDraft = acceptedProfile;
        beginMapLiveFixtureSession("map-profile-start", acceptedProfile);
    }

    private void stopHudCheckForMapProfileOnWorker() {
        if (!hudCheckState.running) return;
        handler.removeCallbacks(hudCheckTick);
        hudCheckState = hudCheckState.stop();
        checkpointOutput();
        MainActivity.publishSharedUiStateChange();
    }

    private void rejectMapProfileStart(String reason) {
        if (!mapProfileCalibrationState.running) {
            mapProfileCalibrationState = HudMapProfileCalibrationState.stopped(safeReason(reason));
            MainActivity.publishSharedUiStateChange();
        }
        log("map_profile start rejected reason=" + safeReason(reason));
    }

    private HudMapProfile queuedMapProfileDraft;
    private boolean mapLiveRefreshQueued;
    private long queuedMapLiveSession;
    private String queuedMapLiveReason;
    private final Runnable publishMapLiveSettings = () -> {
        long session;
        String reason;
        synchronized (this) {
            mapLiveRefreshQueued = false;
            session = queuedMapLiveSession;
            reason = queuedMapLiveReason;
        }
        refreshMapLiveSettingsOnWorker(session, reason);
    };
    private boolean mapProfileUpdateQueued;
    private final Runnable publishMapProfileDraft = () -> {
        mapProfileUpdateQueued = false;
        HudMapProfile draft = queuedMapProfileDraft;
        queuedMapProfileDraft = null;
        updateMapProfileOnWorker(draft);
    };

    private void updateMapProfileOnWorker(HudMapProfile profile) {
        if (profile == null) return;
        if (mapProfileStartPending) {
            String pendingRejected = mapProfileStartGateFailure(profile);
            if (!pendingRejected.isEmpty()) {
                log("map_profile pending update rejected reason=" + pendingRejected);
                return;
            }
            pendingMapProfileDraft = profile;
            return;
        }
        if (!mapProfileCalibrationState.running) return;
        boolean sourceChanged = mapProfileDraft == null
                || mapProfileDraft.source != profile.source;
        String rejected = mapProfileGateFailure(profile, sourceChanged);
        if (!rejected.isEmpty()) {
            log("map_profile update rejected session=" + mapProfileCalibrationState.session
                    + " reason=" + rejected);
            return;
        }
        if (profile.equals(mapProfileDraft)) return;
        HudMapProfileCalibrationState previous = mapProfileCalibrationState;
        boolean sameSource = previous.draft != null
                && previous.draft.source == profile.source;
        mapProfileDraft = profile;
        long session = previous.session;
        mapProfileCalibrationState = new HudMapProfileCalibrationState(
                true, session, profile, sameSource && previous.frameReady,
                sameSource ? previous.frameRevision : -1L,
                sameSource && previous.frameReady ? "" : "waiting_for_source",
                sameSource && previous.frameReady ? previous.png() : null);
        hudOutput.updateMapProfileCalibration(session, profile,
                () -> onMapProfileCaptureChanged(session, profile.source));
        checkpointOutput();
        MainActivity.publishSharedUiStateChange();
        log("map_profile updated session=" + session + " source=" + profile.source);
    }

    private void stopMapProfileOnWorker(String reason) {
        stopMapProfileOnWorker(reason, null);
    }

    private void stopMapProfileOnWorker(String reason, Runnable completion) {
        handler.removeCallbacks(publishMapProfileDraft);
        mapProfileUpdateQueued = false;
        queuedMapProfileDraft = null;
        ++mapProfileRequestGeneration;
        mapProfileStartPending = false;
        pendingMapProfileDraft = null;
        if (!mapProfileCalibrationState.running) {
            if (completion != null) completion.run();
            return;
        }
        long session = mapProfileCalibrationState.session;
        mapProfileDraft = null;
        mapProfileCalibrationState = HudMapProfileCalibrationState.STOPPED;
        checkpointOutput();
        hudOutput.endMapProfileCalibration(session, safeReason(reason));
        MainActivity.publishSharedUiStateChange();
        stopMapLiveOnWorker("map-profile-stop:" + safeReason(reason), true, completion);
    }

    private void onMapProfileCaptureChanged(long session, HudMapProfile.Source source) {
        handler.post(() -> {
            HudMapProfileCalibrationState current = mapProfileCalibrationState;
            if (!isCurrentMapProfileSession(current, session)
                    || current.draft.source != source) return;
            NavigatorMapCapture.Snapshot snapshot = NavigatorMapCapture.snapshot();
            byte[] png = snapshot.png();
            HudMapProfile.Source frameSource = snapshot.source();
            boolean ready = png.length > 0 && frameSource == source;
            String reason = ready ? "" : png.length == 0
                    ? "waiting_for_source" : "source_mismatch";
            HudMapProfileCalibrationState next = new HudMapProfileCalibrationState(
                    true, session, current.draft, ready, snapshot.revision(), reason, png);
            if (!next.equals(current)) {
                mapProfileCalibrationState = next;
                MainActivity.publishSharedUiStateChange();
            }
        });
    }

    static boolean isCurrentMapProfileSession(
            HudMapProfileCalibrationState state, long session) {
        return state != null && state.running && session > 0L && state.session == session;
    }

    static boolean mapProfileStartAllowedForTest(boolean runtimeEnabled,
            boolean shutdown, boolean shanghai, int mapMode, boolean sourceInstalled) {
        return runtimeEnabled && !shutdown && !shanghai && sourceInstalled
                && (mapMode == HudMapSettings.NATIVE || mapMode == HudMapSettings.EXPERIMENTAL);
    }

    private void beginMapLiveFixtureSession(String reason, HudMapProfile profile) {
        long session = ++mapLiveSessionCounter;
        mapLiveSourceFrame = HudMapLiveFixture.frame(
                context, System.currentTimeMillis(), SystemClock.elapsedRealtime());
        mapLiveFrame = HudMapLiveFixture.selectFrame(context, mapLiveSourceFrame,
                SystemClock.elapsedRealtime());
        mapLiveManualState = HudMapLiveFixture.manualState(context, mapLiveFrame);
        mapLiveSettings = HudPrefs.mapSettings(context);
        mapLiveState = new HudMapLiveState(true, session);
        if (profile != null) {
            refreshActiveWazeMapSourceMode();
            mapProfileCalibrationState = new HudMapProfileCalibrationState(
                    true, session, profile, false, -1L, "waiting_for_source", null);
            hudOutput.startMapProfileCalibration(session, profile,
                    () -> onMapProfileCaptureChanged(session, profile.source));
        }
        log("map_live started session=" + session + " " + mapLiveSettings.diagnostics()
                + (profile == null ? "" : " mapProfile=" + profile.source));
        logMapLiveSample();
        checkpointOutput();
        startManualOnWorker(mapLiveManualState, reason);
        scheduleMapLiveTick(session);
        MainActivity.publishSharedUiStateChange();
    }

    private void acceptMapLiveStart(long request) {
        if (!mapLiveStartPending || request != mapLiveRequestGeneration) return;
        mapLiveStartPending = false;
        String rejected = mapLiveStartGateFailure();
        if (!rejected.isEmpty()) {
            log("map_live start rejected reason=" + rejected);
            return;
        }
        beginMapLiveFixtureSession("map-live-start", null);
    }

    private String mapLiveStartGateFailure() {
        if (!isRuntimeEnabled() || HudPrefs.isUserShutdownActive(context)) {
            return "runtime-disabled";
        }
        if (ShanghaiOutputGate.isSuspended()) return "shanghai-active";
        if (HudPrefs.mapSettings(context).mode != HudMapSettings.EXPERIMENTAL) {
            return "map-mode-not-experimental";
        }
        return "";
    }

    private String mapProfileStartGateFailure(HudMapProfile profile) {
        return mapProfileGateFailure(profile, true);
    }

    private String mapProfileGateFailure(HudMapProfile profile, boolean validateSourceInstalled) {
        boolean runtimeEnabled = isRuntimeEnabled();
        boolean shutdown = HudPrefs.isUserShutdownActive(context);
        boolean shanghai = ShanghaiOutputGate.isSuspended();
        int mode = HudPrefs.mapSettings(context).mode;
        boolean sourceInstalled = profile != null && (!validateSourceInstalled
                || isInstalledPackage(context, profile.source.packageName()));
        if (mapProfileStartAllowedForTest(
                runtimeEnabled, shutdown, shanghai, mode, sourceInstalled)) return "";
        if (!runtimeEnabled || shutdown) return "runtime-disabled";
        if (shanghai) return "shanghai-active";
        if (mode != HudMapSettings.NATIVE && mode != HudMapSettings.EXPERIMENTAL) {
            return "map-mode-off";
        }
        return "source-unavailable";
    }

    private void refreshMapLiveSettingsOnWorker(long session, String reason) {
        if (!isCurrentMapLiveSessionForTest(mapLiveState, session)) return;
        boolean profileSession = isCurrentMapProfileSession(mapProfileCalibrationState, session);
        String rejected = profileSession
                ? mapProfileGateFailure(mapProfileCalibrationState.draft, false)
                : mapLiveStartGateFailure();
        if (!rejected.isEmpty()) {
            if (profileSession) stopMapProfileOnWorker("settings-gate:" + rejected);
            else stopMapLiveOnWorker("settings-gate:" + rejected);
            return;
        }
        HudMapSettings settings = HudPrefs.mapSettings(context);
        if (!settings.equals(mapLiveSettings)) {
            mapLiveSettings = settings;
            log("map_live settings session=" + session + " reason=" + safeReason(reason)
                    + " " + settings.diagnostics());
        }
        if (manualTbtActive) {
            mapLiveFrame = HudMapLiveFixture.selectFrame(context, mapLiveSourceFrame, SystemClock.elapsedRealtime());
            mapLiveManualState = HudMapLiveFixture.manualState(context, mapLiveFrame);
            logMapLiveSample();
            publishManualOnWorker(mapLiveManualState, "map-live-settings:" + safeReason(reason));
        }
    }

    private void stopMapLiveOnWorker(String reason) {
        stopMapLiveOnWorker(reason, true, null);
    }

    private void stopMapLiveOnWorker(String reason, boolean restoreDirect, Runnable completion) {
        ++mapLiveRequestGeneration;
        mapLiveStartPending = false;
        if (!mapLiveState.running) {
            if (completion != null) completion.run();
            return;
        }
        long session = mapLiveState.session;
        if (mapLiveTick != null) handler.removeCallbacks(mapLiveTick);
        mapLiveTick = null;
        mapLiveSourceFrame = null;
        mapLiveFrame = null;
        mapLiveManualState = null;
        mapLiveSettings = null;
        mapLiveState = HudMapLiveState.STOPPED;
        if (mapProfileCalibrationState.session == session) {
            mapProfileCalibrationState = HudMapProfileCalibrationState.STOPPED;
            mapProfileDraft = null;
            hudOutput.endMapProfileCalibration(session, safeReason(reason));
        }
        log("map_live stopped session=" + session + " reason=" + safeReason(reason));
        checkpointOutput();
        hudOutput.endMapLiveSession(session, safeReason(reason));
        stopManualOnWorker("map-live-stop:" + safeReason(reason), restoreDirect, completion);
        MainActivity.publishSharedUiStateChange();
    }

    private void scheduleMapLiveTick(long session) {
        mapLiveTick = () -> tickMapLive(session);
        handler.postDelayed(mapLiveTick, SEND_INTERVAL_MS);
    }

    private void tickMapLive(long session) {
        if (!isCurrentMapLiveSessionForTest(mapLiveState, session)) return;
        boolean profileSession = isCurrentMapProfileSession(mapProfileCalibrationState, session);
        if (profileSession) refreshActiveWazeMapSourceMode();
        String rejected = profileSession
                ? mapProfileGateFailure(mapProfileCalibrationState.draft, false)
                : mapLiveStartGateFailure();
        if (!manualTbtActive || !rejected.isEmpty()) {
            String reason = !rejected.isEmpty() ? "heartbeat-gate:" + rejected
                    : "manual-owner-ended";
            if (profileSession) stopMapProfileOnWorker(reason);
            else stopMapLiveOnWorker(reason);
            return;
        }
        DirectTbtFrame next = HudMapLiveFixture.selectFrame(context, mapLiveSourceFrame, SystemClock.elapsedRealtime());
        if (next.getAlertOverlay().isActive() != mapLiveFrame.getAlertOverlay().isActive()) {
            mapLiveFrame = next;
            mapLiveManualState = HudMapLiveFixture.manualState(context, next);
            logMapLiveSample();
            publishManualOnWorker(mapLiveManualState, "map-live-sample");
        } else if (latestManualTbtState != null) {
            tbtPublisher.publishManualFrame(MANUAL_TBT_OWNER, manualTbtGeneration,
                    latestManualTbtState, "map-live-hold");
        }
        scheduleMapLiveTick(session);
    }

    private void logMapLiveSample() {
        log("map_live sample session=" + mapLiveState.session
                + " warning=" + mapLiveFrame.getAlertOverlay().isActive()
                + " warningField=" + HudPrefs.wazeAlertField(context)
                + " maneuverPngBytes=" + mapLiveFrame.getManeuverPng().length
                + " lanePngBytes=" + mapLiveFrame.getLanePng().length
                + " warningPngBytes=" + mapLiveFrame.getAlertOverlay().getManeuverPng().length
                + " nativeEnabled=" + HudPrefs.isNativeOutputEnabled(context)
                + " pngEnabled=" + HudPrefs.isPngOutputEnabled(context)
                + " lanesEnabled=" + HudPrefs.isLaneOutputEnabled(context));
    }

    private void tickHudCheck() {
        if (!hudCheckState.running || hudCheckState.isDenzaOem()
                || !manualTbtActive || !isRuntimeEnabled()) return;
        HudCheckState previous = hudCheckState;
        hudCheckState = previous.tick();
        if (!hudCheckState.equals(previous)) {
            publishManualOnWorker(hudCheckState.toHudState(), "hud-check-auto");
            MainActivity.publishSharedUiStateChange();
        } else if (latestManualTbtState != null) {
            // Holds the selected sample and retries only failed Instrument operations.
            tbtPublisher.publishManualFrame(MANUAL_TBT_OWNER, manualTbtGeneration,
                    latestManualTbtState, "hud-check-hold");
        }
        handler.postDelayed(hudCheckTick, hudCheckIntervalMs(hudCheckState));
    }

    private void startDenzaOemReplay(String reason) {
        if (!hudCheckState.running || !hudCheckState.isDenzaOem()
                || !manualTbtActive || !isRuntimeEnabled()) return;
        handler.removeCallbacks(denzaOemTick);
        long generation = ++denzaOemReplayGeneration;
        ++denzaOemAttemptToken;
        denzaOemFrameInFlight = false;
        denzaOemAwaitingRecovery = false;
        denzaOemRecoveryReady = false;
        denzaOemPendingWriters = 0;
        denzaOemFrameIndex = 0;
        try {
            if (denzaOemRecording == null) {
                denzaOemRecording = DenzaOemRecording.load(context);
            }
        } catch (IOException error) {
            String detail = "Denza OEM recording load failed generation=" + generation
                    + " exception=" + error.getClass().getName()
                    + ":" + safeReason(error.getMessage())
                    + " cause=" + (error.getCause() == null ? "none"
                    : error.getCause().getClass().getName() + ":"
                    + safeReason(error.getCause().getMessage()));
            Log.e(TAG, detail, error);
            log(detail + " stack=" + Log.getStackTraceString(error));
            hudCheckStartError = error.toString();
            stopManualOnWorker("denza-oem-start-failed", true);
            logHudCheckUserUpdate(hudCheckState, "denza-oem-start-failed");
            return;
        }
        denzaOemReplayActive = true;
        denzaOemCycleStartNanos = SystemClock.elapsedRealtimeNanos();
        denzaOemReplayReason = safeReason(reason);
        log("hud_check oem replay_start generation=" + generation
                + " frames=" + denzaOemRecording.frames().size()
                + " durationNs=" + denzaOemRecording.cycleDurationNanos()
                + " source=" + denzaOemRecording.sourcePath()
                + " sourceSha256=" + denzaOemRecording.sourceSha256()
                + " reason=" + denzaOemReplayReason);
        handler.post(denzaOemTick);
    }

    private void restartDenzaOemReplay(String reason) {
        if (!manualTbtActive || !hudCheckState.running || !hudCheckState.isDenzaOem()
                || !isRuntimeEnabled()) return;
        if (denzaOemFrameInFlight) {
            denzaOemAwaitingRecovery = true;
            denzaOemRecoveryReady = true;
            log("hud_check oem replay_recovery_ready_deferred reason=" + safeReason(reason)
                    + " pendingWriters=" + denzaOemPendingWriters);
            return;
        }
        log("hud_check oem replay_restart reason=" + safeReason(reason));
        startDenzaOemReplay("recovery:" + safeReason(reason));
    }

    private void stopDenzaOemReplay(String reason) {
        boolean wasActive = denzaOemReplayActive || denzaOemAwaitingRecovery
                || denzaOemFrameInFlight;
        handler.removeCallbacks(denzaOemTick);
        ++denzaOemReplayGeneration;
        ++denzaOemAttemptToken;
        denzaOemReplayActive = false;
        denzaOemFrameInFlight = false;
        denzaOemAwaitingRecovery = false;
        denzaOemRecoveryReady = false;
        denzaOemPendingWriters = 0;
        denzaOemFrameIndex = 0;
        if (wasActive) {
            log("hud_check oem replay_stop reason=" + safeReason(reason));
        }
    }

    private void tickDenzaOemRecording() {
        if (!denzaOemReplayActive || denzaOemAwaitingRecovery
                || denzaOemFrameInFlight) return;
        if (!manualTbtActive || !isRuntimeEnabled()
                || !hudCheckState.running || !hudCheckState.isDenzaOem()) {
            stopDenzaOemReplay("selection-or-runtime-ended");
            return;
        }
        List<DenzaOemRecording.Frame> frames = denzaOemRecording.frames();
        if (denzaOemFrameIndex >= frames.size()) {
            denzaOemCycleStartNanos += denzaOemRecording.cycleDurationNanos();
            denzaOemFrameIndex = 0;
            log("hud_check oem replay_cycle generation=" + denzaOemReplayGeneration
                    + " anchorElapsedNs=" + denzaOemCycleStartNanos);
        }
        DenzaOemRecording.Frame frame = frames.get(denzaOemFrameIndex);
        long dueNanos = denzaOemCycleStartNanos + frame.offsetNanos;
        long nowNanos = SystemClock.elapsedRealtimeNanos();
        long remainingNanos = dueNanos - nowNanos;
        if (remainingNanos > 0L) {
            long delayMs = Math.max(1L, (remainingNanos + 999_999L) / 1_000_000L);
            handler.postDelayed(denzaOemTick, delayMs);
            return;
        }

        HudCheckState check = hudCheckState;
        long replayGeneration = denzaOemReplayGeneration;
        long attemptToken = ++denzaOemAttemptToken;
        long latenessNanos = Math.max(0L, nowNanos - dueNanos);
        denzaOemFrameInFlight = true;
        denzaOemPendingWriters = check.usesSomeIp() ? 2 : 1;
        log("hud_check oem replay_frame generation=" + replayGeneration
                + " sequence=" + frame.sourceSequence
                + " frameIndex=" + denzaOemFrameIndex
                + " offsetNs=" + frame.offsetNanos
                + " dueElapsedNs=" + dueNanos
                + " latenessNs=" + latenessNanos
                + " sha256=" + frame.payloadSha256
                + " writers=" + denzaOemPendingWriters);
        try {
            tbtPublisher.publishDenzaOemFrame(MANUAL_TBT_OWNER, manualTbtGeneration,
                    check, frame, "denza-oem-replay:" + frame.sourceSequence,
                    () -> handler.post(() -> onDenzaOemWriterComplete(
                            replayGeneration, attemptToken, false, true)));
        } catch (RuntimeException error) {
            String detail = "hud_check oem semantic attempt exception sequence="
                    + frame.sourceSequence + " offsetNs=" + frame.offsetNanos
                    + " exception=" + error.getClass().getName() + ":"
                    + safeReason(error.getMessage());
            Log.e(TAG, detail, error);
            log(detail + " stack=" + Log.getStackTraceString(error));
            handler.post(() -> onDenzaOemWriterComplete(
                    replayGeneration, attemptToken, false, true));
        }
        if (check.usesSomeIp()) {
            hudOutput.publishDenzaOemRoadInfo(check, frame,
                    "denza-oem-replay:" + frame.sourceSequence,
                    success -> handler.post(() -> onDenzaOemWriterComplete(
                            replayGeneration, attemptToken, true, success)));
        }
    }

    private void onDenzaOemWriterComplete(long replayGeneration, long attemptToken,
            boolean rawSomeIpWriter, boolean success) {
        if (!denzaOemReplayActive || replayGeneration != denzaOemReplayGeneration
                || attemptToken != denzaOemAttemptToken || !denzaOemFrameInFlight) return;
        if (rawSomeIpWriter && !success) {
            denzaOemAwaitingRecovery = true;
            denzaOemPendingWriters--;
            if (denzaOemPendingWriters <= 0) denzaOemFrameInFlight = false;
            handler.removeCallbacks(denzaOemTick);
            log("hud_check oem replay_paused generation=" + replayGeneration
                    + " frameIndex=" + denzaOemFrameIndex
                    + " pendingWriters=" + denzaOemPendingWriters
                    + " reason=raw-someip-unavailable; waiting for readiness");
            if (!denzaOemFrameInFlight && denzaOemRecoveryReady) {
                restartDenzaOemReplay("deferred-readiness");
            }
            return;
        }
        denzaOemPendingWriters--;
        if (denzaOemPendingWriters > 0) return;
        if (denzaOemAwaitingRecovery) {
            denzaOemFrameInFlight = false;
            log("hud_check oem replay_attempts_drained generation=" + replayGeneration
                    + " frameIndex=" + denzaOemFrameIndex
                    + " restartReady=" + denzaOemRecoveryReady);
            if (denzaOemRecoveryReady) restartDenzaOemReplay("deferred-readiness");
            return;
        }
        DenzaOemRecording.Frame completed = denzaOemRecording.frames().get(denzaOemFrameIndex);
        denzaOemFrameInFlight = false;
        denzaOemFrameIndex++;
        log("hud_check oem replay_frame_complete generation=" + replayGeneration
                + " sequence=" + completed.sourceSequence
                + " nextFrameIndex=" + denzaOemFrameIndex);
        handler.post(denzaOemTick);
    }

    static long hudCheckIntervalMs(HudCheckState state) {
        return state.mode == HudCheckState.Mode.EXTENDED && state.automatic
                ? state.isGeometryCheck() || state.isLivePipelineCheck()
                        ? 10_000L : HUD_CHECK_INTERVAL_MS : SEND_INTERVAL_MS;
    }

    void startManual(HudState state, String reason) {
        if (!activateUserRuntime(context)) return;
        HudState copy = state == null ? null : state.copy();
        handler.post(() -> startManualOnWorker(copy, reason));
    }

    void publishManual(HudState state, String reason) {
        HudState copy = state == null ? null : state.copy();
        if (copy == null) return;
        synchronized (manualPublishLock) {
            pendingManualPublishState = copy;
            pendingManualPublishReason = reason;
            if (manualPublishScheduled) return;
            manualPublishScheduled = true;
        }
        handler.post(this::drainManualPublish);
    }

    void stopManual(String reason) {
        stopManual(reason, true);
    }

    void stopManual(String reason, boolean restoreDirect) {
        stopManual(reason, restoreDirect, null);
    }

    void stopManual(String reason, boolean restoreDirect, Runnable completion) {
        handler.post(() -> stopManualOnWorker(reason, restoreDirect, completion));
    }

    private void startManualOnWorker(HudState state, String reason) {
        if (state == null || !isRuntimeEnabled()) return;
        HudCheckState selectedCheck = state.hudCheck;
        tbtPublisher.setHudCheckOutput(selectedCheck);
        if (selectedCheck != null) {
            hudOutput.configureHudCheckOutput(selectedCheck, reason);
        }
        if (!manualTbtActive) {
            manualTbtActive = true;
            manualTbtGeneration++;
            long generation = manualTbtGeneration;
            advanceTbtLifecycleToken();
            tbtPublisher.beginRoute(
                    MANUAL_TBT_OWNER, generation,
                    !mapLiveState.running || HudPrefs.isSwitchToTbtOnHudStartEnabled(context), true,
                    "manual-start:" + safeReason(reason));
            log("manual tbt start generation=" + manualTbtGeneration
                    + " reason=" + safeReason(reason));
            logRouteStartOutputPreferences("manual", generation, reason);
        }
        if (selectedCheck != null && selectedCheck.isDenzaOem()) {
            latestManualSourceState = state.copy();
            latestManualTbtState = effectiveManualState(state);
            hudOutput.setManualEnabled(true, "manual-start:" + safeReason(reason));
            hudOutput.ensureBound("manual-start");
            if (!denzaOemReplayActive) startDenzaOemReplay("manual-start:" + safeReason(reason));
            return;
        }
        publishManualOnWorker(state, reason);
        hudOutput.setManualEnabled(true, "manual-start:" + safeReason(reason));
        if (selectedCheck == null || selectedCheck.usesSomeIp()) {
            hudOutput.ensureBound("manual-start");
        }
    }

    private void publishManualOnWorker(HudState state, String reason) {
        if (state == null || !isRuntimeEnabled()) return;
        if (!manualTbtActive) {
            startManualOnWorker(state, reason);
            return;
        }
        latestManualSourceState = state.copy();
        latestManualTbtState = effectiveManualState(state);
        if (state.hudCheck != null && state.hudCheck.isDenzaOem()) {
            // A same-writer Basic/Extended update changes the semantic companions only.
            // The captured stream keeps its original cycle anchor and frame index.
            tbtPublisher.setHudCheckOutput(state.hudCheck);
            hudOutput.configureHudCheckOutput(state.hudCheck, reason);
            return;
        }
        tbtPublisher.publishManualFrame(
                MANUAL_TBT_OWNER, manualTbtGeneration,
                latestManualTbtState, "manual-frame:" + safeReason(reason));
        if (mapLiveState.running && mapLiveFrame != null) {
            hudOutput.publishManualMapLive(state, mapLiveFrame, mapLiveState.session, reason);
        } else {
            hudOutput.publishManual(state, reason);
        }
        log("manual tbt frame generation=" + manualTbtGeneration
                + " native=" + latestManualTbtState.maneuverId
                + " distanceM=" + latestManualTbtState.distanceToIntersection
                + " textMode=" + HudPrefs.transliterationMode(context)
                + " rawRoad=\"" + normalizeString(latestManualSourceState.roadName) + "\""
                + " sentRoad=\"" + normalizeString(latestManualTbtState.roadName) + "\""
                + " reason=" + safeReason(reason));
    }

    private void drainManualPublish() {
        HudState state;
        String reason;
        synchronized (manualPublishLock) {
            state = pendingManualPublishState;
            reason = pendingManualPublishReason;
            pendingManualPublishState = null;
            pendingManualPublishReason = "";
            manualPublishScheduled = false;
        }
        if (state != null && manualTbtActive) {
            publishManualOnWorker(state, reason);
        }
        synchronized (manualPublishLock) {
            if (pendingManualPublishState != null && !manualPublishScheduled) {
                manualPublishScheduled = true;
                handler.post(this::drainManualPublish);
            }
        }
    }

    private void stopManualOnWorker(String reason, boolean restoreDirect) {
        stopManualOnWorker(reason, restoreDirect, null);
    }

    private void stopManualOnWorker(String reason, boolean restoreDirect, Runnable completion) {
        stopManualOnWorker(reason, restoreDirect, completion, false, false);
    }

    private void stopManualOnWorker(String reason, boolean restoreDirect, Runnable completion,
            boolean writerChange, boolean preserveHudCheckSelection) {
        handler.removeCallbacks(hudCheckTick);
        stopDenzaOemReplay("manual-stop:" + safeReason(reason));
        if (hudCheckState.running && !preserveHudCheckSelection) {
            hudCheckState = hudCheckState.stop();
            MainActivity.publishSharedUiStateChange();
        }
        synchronized (manualPublishLock) {
            pendingManualPublishState = null;
            pendingManualPublishReason = "";
        }
        checkpointOutput();
        if (!manualTbtActive) {
            Runnable stopped = () -> handler.post(() -> {
                Runnable finished = () -> handler.post(() -> {
                    clearManualHudCheckSelection(manualTbtGeneration,
                            "manual-stop:" + safeReason(reason));
                    checkpointOutput(completion);
                });
                if (writerChange && tbtPublisher.isRouteActive()) {
                    tbtPublisher.endManualRoute(tbtPublisher.ownerPackage(),
                            tbtPublisher.ownerGeneration(), "hud-check-start-retirement",
                            () -> handler.post(() -> tbtPublisher.sendTeardownStatus(finished)));
                } else {
                    finished.run();
                }
            });
            if (writerChange) {
                hudOutput.stopManualOutputForWriterChange("manual-stop:" + safeReason(reason), stopped);
            } else {
                hudOutput.stopManualOutput("manual-stop:" + safeReason(reason), stopped);
            }
            return;
        }
        long generation = manualTbtGeneration;
        manualTbtActive = false;
        latestManualSourceState = null;
        latestManualTbtState = null;
        advanceTbtLifecycleToken();
        Runnable stopped =
                () -> handler.post(() -> {
                    if (generation == manualTbtGeneration && !manualTbtActive
                            && MANUAL_TBT_OWNER.equals(tbtPublisher.ownerPackage())
                            && generation == tbtPublisher.ownerGeneration()) {
                        tbtPublisher.endManualRoute(MANUAL_TBT_OWNER, generation,
                                "manual-stop:" + safeReason(reason),
                                () -> handler.post(() -> finishManualRouteStop(
                                        generation, reason, restoreDirect, completion)));
                        return;
                    }
                    clearManualHudCheckSelection(generation,
                            "manual-stop:" + safeReason(reason));
                    checkpointOutput(completion);
                });
        if (writerChange) {
            hudOutput.stopManualOutputForWriterChange("manual-stop:" + safeReason(reason), stopped);
        } else {
            hudOutput.stopManualOutput("manual-stop:" + safeReason(reason), stopped);
        }
    }

    private void finishManualRouteStop(long generation, String reason,
            boolean restoreDirect, Runnable completion) {
        if (generation != manualTbtGeneration || manualTbtActive) {
            checkpointOutput(completion);
            return;
        }
        String stopReason = "manual-stop:" + safeReason(reason);
        if (restoreDirect) {
            Runnable restoreRemaining = () -> {
                if (generation != manualTbtGeneration || manualTbtActive) return;
                clearManualHudCheckSelection(generation, stopReason);
                selectRemainingTbtRoute(MANUAL_TBT_OWNER, stopReason);
                log("manual tbt stop generation=" + generation
                        + " restored=" + tbtPublisher.ownerPackage()
                        + " reason=" + safeReason(reason));
                checkpointOutput(completion);
            };
            if (!tbtPublisher.isRouteActive()) {
                tbtPublisher.sendTeardownStatus(() -> handler.post(restoreRemaining));
            } else {
                restoreRemaining.run();
            }
            return;
        }
        if (!tbtPublisher.isRouteActive()) {
            tbtPublisher.sendTeardownStatus(() -> handler.post(() -> {
                clearManualHudCheckSelection(generation, stopReason);
                log("manual tbt stop generation=" + generation
                        + " restored=" + tbtPublisher.ownerPackage()
                        + " reason=" + safeReason(reason));
                checkpointOutput(completion);
            }));
            return;
        }
        clearManualHudCheckSelection(generation, stopReason);
        log("manual tbt stop generation=" + generation
                + " restored=" + tbtPublisher.ownerPackage()
                + " reason=" + safeReason(reason));
        checkpointOutput(completion);
    }

    private void clearManualHudCheckSelection(long generation, String reason) {
        if (generation != manualTbtGeneration || manualTbtActive
                || MANUAL_TBT_OWNER.equals(tbtPublisher.ownerPackage())) return;
        tbtPublisher.setHudCheckOutput(null);
        hudOutput.configureHudCheckOutput(null, reason);
    }

    private HudState effectiveManualState(HudState state) {
        if (state.hudCheck != null) return state.copy();
        HudState effective = HudDisplayPolicy.apply(
                state, HudPrefs.isSmallDistanceClampEnabled(context));
        int tbtManeuver = manualTbtManeuverForTest(effective.maneuverId);
        if (tbtManeuver != effective.maneuverId) {
            effective.maneuverId = tbtManeuver;
            effective.includeNativeArrow = false;
        }
        HudOutputPreferences.apply(context, effective);
        return effective;
    }

    private final Context context;
    private final HandlerThread stateThread;
    private final Handler handler;
    private final HudOutputCoordinator hudOutput;
    private final VehicleTbtPublisher tbtPublisher;
    private final WazeDirectChannel wazeDirectChannel;
    private final WazeDirectChannel wazeSurfaceDirectChannel;
    private final GMapsDirectChannel gmapsDirectChannel;
    private boolean tbtWazeObserver;
    private boolean tbtGMapsObserver;
    private boolean manualTbtActive;
    private String maneuverLightOwner = "";
    private long maneuverLightSession = -1L;
    private long maneuverLightSequence = -1L;
    private boolean maneuverLightFromSurface;
    private ManeuverTrafficLight.Reading maneuverLightReading;
    private long lightRequestId;
    private boolean lightQueued;
    private boolean maneuverLightNeedsClear;
    private boolean maneuverLightClearInFlight;
    private int maneuverLightClearAttempts;
    private final Runnable maneuverLightClearRetry = this::clearOwnedManeuverLight;
    private boolean maneuverLightTickPending;
    private long maneuverLightLastSendMs = -1L;
    private final CruiseTrafficLight cruiseLights = new CruiseTrafficLight();
    private int liveLightMode;
    private String liveLightDiagnostic = "";
    private String liveLightMetricState = "";
    private String liveLightCompletionState = "";
    private boolean cruiseSourceObserved;
    private String cruiseSourceVisibilityError = "";
    private final Runnable maneuverLightTick = this::refreshManeuverLight;
    private volatile HudCheckState hudCheckState = IDLE_HUD_CHECK;
    private volatile String hudCheckStartError = "";
    private final Runnable hudCheckTick = this::tickHudCheck;
    private final Runnable denzaOemTick = this::tickDenzaOemRecording;
    private DenzaOemRecording denzaOemRecording;
    private boolean denzaOemReplayActive;
    private boolean denzaOemFrameInFlight;
    private boolean denzaOemAwaitingRecovery;
    private boolean denzaOemRecoveryReady;
    private long denzaOemReplayGeneration;
    private long denzaOemCycleStartNanos;
    private long denzaOemAttemptToken;
    private int denzaOemFrameIndex;
    private int denzaOemPendingWriters;
    private String denzaOemReplayReason = "";
    private boolean hudCheckWriterTransitionPending;
    private long hudCheckWriterTransitionGeneration;
    private volatile HudMapLiveState mapLiveState = HudMapLiveState.STOPPED;
    private volatile HudMapProfileCalibrationState mapProfileCalibrationState =
            HudMapProfileCalibrationState.STOPPED;
    private HudMapProfile mapProfileDraft;
    private HudMapProfile pendingMapProfileDraft;
    private boolean mapProfileStartPending;
    private long mapProfileRequestGeneration;
    private DirectTbtFrame mapLiveSourceFrame;
    private DirectTbtFrame mapLiveFrame;
    private HudState mapLiveManualState;
    private HudMapSettings mapLiveSettings;
    private boolean mapLiveStartPending;
    private long mapLiveRequestGeneration;
    private long mapLiveSessionCounter;
    private Runnable mapLiveTick;
    private long manualTbtGeneration;
    private HudState latestManualSourceState;
    private HudState latestManualTbtState;
    private final Object manualPublishLock = new Object();
    private HudState pendingManualPublishState;
    private String pendingManualPublishReason = "";
    private boolean manualPublishScheduled;
    private long tbtLifecycleToken;
    private Runnable pendingTbtTeardownRetry;
    private boolean sourceSwitchInProgress;
    private long sourceSwitchToken;
    private String pendingSourceSwitchPackage = "";
    private String pendingSourceSwitchReason = "";
    private boolean stopInProgress;
    private String pendingStopStartPackage = "";
    private String pendingStopStartReason = "";
    private final java.util.List<Runnable> pendingStopCompletions = new java.util.ArrayList<>();
    private boolean pendingForcedDirectTeardown;
    private String pendingHudDemotionObserverPackage = "";
    private long wazeTbtRouteStartedAtMs;
    private long gmapsTbtRouteStartedAtMs;
    private final Object wazeDirectFrameLock = new Object();
    private final WazeListenerFrameSlot wazeListenerFrames = new WazeListenerFrameSlot();
    private final Runnable wazeListenerFrameDispatch = this::dispatchLatestWazeListenerFrames;
    private DirectTbtFrame pendingWazeDirectFrame;
    private String pendingWazeDirectFrameReason = "";
    private String pendingWazeDirectFrameOwner = "";
    private int pendingWazeDirectFrameSessionGeneration;
    private int pendingWazeDirectFramePublisherGeneration;
    private int pendingWazeDirectFrameGeneration;
    private boolean pendingWazeDirectFrameFromSurface;
    private long pendingWazeDirectGuidanceSequence = -1L;
    private WazeRouteTiming.Frame pendingWazeDirectFrameTiming;
    private int wazeDirectFrameGeneration;
    private int coalescedWazeDirectFrames;
    private boolean wazeDirectFrameDispatchScheduled;
    private final Runnable wazeDirectFrameDispatch = this::dispatchLatestWazeDirectFrame;
    private String activePackage = "";
    private volatile boolean active;
    private boolean runtimeReinitInProgress;
    private String pendingReinitStartPackage = "";
    private String pendingReinitStartReason = "";
    private boolean firstNavAfterPackageReplaceAwaitingSomeIp;
    private long firstNavAfterPackageReplaceConnectStartMs;
    private boolean wazeDirectHandshakeAvailable;
    private volatile boolean wazeDirectNavigating;
    private boolean wazeDirectFrameReceived;
    private boolean wazeDirectRouteEnded;
    private boolean wazeDirectRouteTerminalFence;
    private long wazeDirectTerminalBridgeGeneration;
    private boolean wazeLegacyDirectRearmPending;
    private int wazeLegacyDirectSessionFloor = -1;
    private boolean wazeLegacySurfaceRearmPending;
    private int wazeLegacySurfaceSessionFloor = -1;
    private boolean wazeDirectProbeScheduled;
    private int wazeDirectProbeSessionGeneration;
    private volatile int wazeRouteGeneration;
    private long lastWazeRouteStateRequestMs;
    private boolean wazeSurfaceLaunchPending;
    private volatile boolean wazeSurfaceActive;
    /** True only while Surface owns HUD guidance; active is window readiness. */
    private boolean wazeSurfaceSourceSelected;
    private boolean wazeSurfaceVisible;
    private volatile boolean wazeSurfaceEnabledForRoute;
    private volatile Boolean wazeSurfaceTransferForRoute;
    private volatile boolean wazeSurfaceDismissedForRoute;
    private int wazeSurfaceTaskId = -1;
    private long wazeSurfaceInstanceId;
    private volatile long wazeSurfaceReadyInstanceId;
    private volatile int wazeSurfaceReadyDisplayId = -1;
    private volatile long wazeSurfaceReadyEpoch;
    private volatile DirectTbtFrame latestWazeClusterFrame;
    private volatile String latestWazeClusterFrameReason = "";
    private volatile int latestWazeClusterFrameSessionGeneration;
    private volatile long latestWazeClusterGuidanceSequence = -1L;
    private volatile DirectTbtFrame latestWazeSurfaceFrame;
    private volatile String latestWazeSurfaceFrameReason = "";
    private volatile int latestWazeSurfaceFrameSessionGeneration;
    private volatile long latestWazeSurfaceGuidanceSequence = -1L;
    private volatile long latestWazeSurfaceFrameDeliveryGeneration;
    private volatile long latestWazeSurfaceFrameInstanceId;
    private volatile long latestWazeSurfaceFrameEpoch;
    private volatile long wazeSurfaceFrameDeliveryGeneration;
    private volatile int wazeSurfaceRouteGeneration = -1;
    private volatile int wazeSurfaceFailureRouteGeneration = -1;
    private volatile DirectTbtFrame latestGMapsDirectFrame;
    private volatile String latestGMapsDirectFrameReason = "";
    private volatile long latestGMapsDirectFrameSessionGeneration;
    private volatile GMapsDirectChannel.BitmapSelection latestGMapsBitmapSelection;
    private String speedOverlayOwner = "";
    private int speedOverlayDisplayValue;
    private int speedOverlayKph;
    private String speedOverlayUnit = "";
    private boolean speedOverlayVisible;
    private int speedOverlayPlacement = DirectTbtPayload.SPEED_PLACEMENT_NONE;
    private boolean speedOverlayOccupied;
    private long speedOverlayHideAtMs;
    private long wazeSpeedLimitExpiryAtMs;
    private long wazeSpeedLimitBridgeGeneration;
    private long wazeSpeedLimitEventElapsedMs;
    private boolean gmapsDirectFrameReceived;
    private boolean gmapsDirectHandshakeAvailable;
    private boolean gmapsDirectTimedOut;
    private boolean gmapsDirectRouteEnded;
    private boolean gmapsDirectTimeoutScheduled;
    private long gmapsDirectTimeoutSessionGeneration;
    private enum GMapsDirectState {
        UNKNOWN,
        QUIESCENT,
        ACTIVE_WAITING_FRAME,
        ACTIVE_FRAME
    }
    private GMapsDirectState gmapsDirectState = GMapsDirectState.UNKNOWN;
    private long gmapsDirectStateSessionGeneration = -1L;
    private long gmapsDirectStateProducerEpoch = -1L;
    private long gmapsDirectStateRouteGeneration = -1L;
    private volatile DirectSessionLog wazeDirectSession;
    private volatile DirectSessionLog gmapsDirectSession;
    private HudOutputPreferenceSnapshot lastOutputPreferenceSnapshot;
    private long lastManualOutputPreferenceGeneration = Long.MIN_VALUE;
    private long lastWazeOutputPreferenceGeneration = Long.MIN_VALUE;
    private long lastGMapsOutputPreferenceGeneration = Long.MIN_VALUE;
    private Boolean cachedWazeBridgeSupported;
    private long cachedWazeVersionCode = Long.MIN_VALUE;
    private long cachedWazeLastUpdateTime = Long.MIN_VALUE;

    private final Runnable wazeDirectProbeTimeout = this::onWazeDirectProbeTimeout;

    private void onWazeDirectProbeTimeout() {
        wazeDirectProbeScheduled = false;
        if (!active || !WAZE_PACKAGE.equals(activePackage)
                || !isCurrentWazeProbeToken()
                || wazeDirectFrameReceived
                || wazeDirectRouteEnded
                || wazeDirectRouteTerminalFence
                || !hasActiveWazeRoute()) {
            return;
        }
        log("waze direct frame timeout; no legacy capture fallback");
        hudOutput.clearDirectFrameForLoss(
                WAZE_PACKAGE, wazeDirectProbeSessionGeneration,
                "waze-direct-timeout", SystemClock.elapsedRealtime());
    }

    private final Runnable gmapsDirectTimeout = this::onGMapsDirectTimeout;
    private final Runnable speedOverlayTimeout = this::onSpeedOverlayTimeout;
    private final Runnable wazeSpeedLimitExpiry = this::onWazeSpeedLimitExpiry;
    private final Runnable wazeSurfaceReadyTimeout = () -> {
        if (!wazeSurfaceLaunchPending || wazeSurfaceActive) return;
        fallbackFromWazeSurface("surface-ready-timeout");
    };

    private void onGMapsDirectTimeout() {
        gmapsDirectTimeoutScheduled = false;
        if (!active || !GMapsDirectChannel.PACKAGE_NAME.equals(activePackage)
                || gmapsDirectRouteEnded
                || !isCurrentGMapsTimeoutToken()) {
            return;
        }
        if (gmapsDirectState == GMapsDirectState.QUIESCENT) {
            log("gmaps direct timeout ignored state=QUIESCENT");
            return;
        }
        hudOutput.clearDirectFrameForLoss(
                GMapsDirectChannel.OWNER_PACKAGE,
                gmapsDirectTimeoutSessionGeneration,
                "gmaps-direct-timeout",
                SystemClock.elapsedRealtime());
        gmapsDirectFrameReceived = false;
        gmapsDirectTimedOut = true;
        log("gmaps direct frame timeout; no legacy capture fallback");
    }

    private static final class SurfaceHandoffStart {
        final CountDownLatch ready = new CountDownLatch(1);
        boolean accepted;
        boolean required;
        int routeGeneration = -1;
    }

    static final class PendingWazeListenerFrame {
        final String ownerPackage;
        final int sessionGeneration;
        final DirectTbtFrame frame;
        final long guidanceSequence;
        final String reason;
        final WazeRouteTiming.Frame timing;
        final boolean fromSurface;
        final long surfaceDeliveryGeneration;
        final long surfaceInstanceId;
        final long surfaceEpoch;
        final int inputGeneration;
        final long ingressSequence;

        PendingWazeListenerFrame(String ownerPackage, int sessionGeneration,
                DirectTbtFrame frame, long guidanceSequence,
                String reason, WazeRouteTiming.Frame timing,
                boolean fromSurface, long surfaceDeliveryGeneration,
                long surfaceInstanceId, long surfaceEpoch, int inputGeneration,
                long ingressSequence) {
            this.ownerPackage = ownerPackage;
            this.sessionGeneration = sessionGeneration;
            this.frame = frame;
            this.guidanceSequence = guidanceSequence;
            this.reason = reason;
            this.timing = timing;
            this.fromSurface = fromSurface;
            this.surfaceDeliveryGeneration = surfaceDeliveryGeneration;
            this.surfaceInstanceId = surfaceInstanceId;
            this.surfaceEpoch = surfaceEpoch;
            this.inputGeneration = inputGeneration;
            this.ingressSequence = ingressSequence;
        }
    }

    static final class WazeListenerFrameBatch {
        final PendingWazeListenerFrame cluster;
        final PendingWazeListenerFrame surface;
        final int coalescedCluster;
        final int coalescedSurface;

        WazeListenerFrameBatch(PendingWazeListenerFrame cluster,
                PendingWazeListenerFrame surface, int coalescedCluster,
                int coalescedSurface) {
            this.cluster = cluster;
            this.surface = surface;
            this.coalescedCluster = coalescedCluster;
            this.coalescedSurface = coalescedSurface;
        }
    }

    /** Bounded source-specific slots; callers guard all methods with wazeDirectFrameLock. */
    static final class WazeListenerFrameSlot {
        private PendingWazeListenerFrame cluster;
        private PendingWazeListenerFrame surface;
        private int inputGeneration;
        private long ingressSequence;
        private int coalescedCluster;
        private int coalescedSurface;
        private boolean dispatchScheduled;
        private final TreeSet<Long> alertClearBarriers = new TreeSet<>();
        private long clusterGuidanceFence = -1L;
        private long surfaceGuidanceFence = -1L;

        boolean offer(String ownerPackage, int sessionGeneration, DirectTbtFrame frame,
                long guidanceSequence, String reason, WazeRouteTiming.Frame timing,
                boolean fromSurface,
                long deliveryGeneration, long instanceId, long surfaceEpoch) {
            PendingWazeListenerFrame incoming = new PendingWazeListenerFrame(
                    ownerPackage, sessionGeneration, frame, guidanceSequence,
                    reason, timing, fromSurface,
                    deliveryGeneration, instanceId, surfaceEpoch, inputGeneration,
                    ++ingressSequence);
            if (fromSurface) {
                if (surface != null) coalescedSurface++;
                surface = incoming;
            } else {
                if (cluster != null) coalescedCluster++;
                cluster = incoming;
            }
            if (dispatchScheduled || !alertClearBarriers.isEmpty()) return false;
            dispatchScheduled = true;
            return true;
        }

        WazeListenerFrameBatch take() {
            if (!dispatchScheduled || !alertClearBarriers.isEmpty()) {
                return new WazeListenerFrameBatch(null, null, 0, 0);
            }
            dispatchScheduled = false;
            WazeListenerFrameBatch batch = new WazeListenerFrameBatch(
                    cluster, surface, coalescedCluster, coalescedSurface);
            cluster = null;
            surface = null;
            coalescedCluster = 0;
            coalescedSurface = 0;
            return batch;
        }

        void invalidate() {
            invalidateFrames();
            alertClearBarriers.clear();
        }

        private void invalidateFrames() {
            inputGeneration++;
            cluster = null;
            surface = null;
            coalescedCluster = 0;
            coalescedSurface = 0;
            dispatchScheduled = false;
        }

        long beginAlertClear() {
            invalidateFrames();
            long sequence = ++ingressSequence;
            alertClearBarriers.add(sequence);
            return sequence;
        }

        long beginGuidanceClear() {
            long sequence = ++ingressSequence;
            dispatchScheduled = false;
            alertClearBarriers.add(sequence);
            return sequence;
        }

        void applyGuidanceClear(boolean fromSurface, long sourceGuidanceCutoff,
                boolean selected, long otherGuidanceCutoff) {
            if (fromSurface) {
                surfaceGuidanceFence = Math.max(surfaceGuidanceFence, sourceGuidanceCutoff);
                if (selected) {
                    clusterGuidanceFence = Math.max(clusterGuidanceFence, otherGuidanceCutoff);
                }
            } else {
                clusterGuidanceFence = Math.max(clusterGuidanceFence, sourceGuidanceCutoff);
                if (selected) {
                    surfaceGuidanceFence = Math.max(surfaceGuidanceFence, otherGuidanceCutoff);
                }
            }
        }

        boolean finishAlertClear(long sequence) {
            if (!alertClearBarriers.remove(sequence)) return false;
            if (!alertClearBarriers.isEmpty() || dispatchScheduled
                    || (cluster == null && surface == null)) return false;
            dispatchScheduled = true;
            return true;
        }

        boolean isCurrent(int generation) { return generation == inputGeneration; }

        boolean isCurrent(PendingWazeListenerFrame frame) {
            return isCurrent(frame.inputGeneration);
        }

        DirectTbtFrame frameWithCurrentGuidance(DirectTbtFrame frame,
                boolean fromSurface, long guidanceSequence) {
            return frame == null || guidanceSequence > (fromSurface
                    ? surfaceGuidanceFence : clusterGuidanceFence)
                    ? frame : frame.withoutGuidance();
        }
    }

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private NavHudLiveSender(Context context) {
        this.context = context;
        this.stateThread = new HandlerThread("BydHudNavState");
        this.stateThread.start();
        this.handler = new Handler(stateThread.getLooper());
        this.hudOutput = HudOutputCoordinator.get(context);
        this.tbtPublisher = new VehicleTbtPublisher(context, handler, this::canReplayDirectRoute);
        this.tbtPublisher.setHudCheckRecoveryListener(() -> handler.post(
                () -> restartDenzaOemReplay("instrument-proxy-ready")));
        this.hudOutput.setDenzaOemRecoveryListener(() -> handler.post(
                () -> restartDenzaOemReplay("someip-recovered")));
        InstrumentProxyManager.get(context).addReadyListener(() -> handler.post(() -> {
            if (maneuverLightNeedsClear) {
                maneuverLightClearAttempts = 0;
                clearOwnedManeuverLight();
            } else if (maneuverLightReading != null || cruiseLights.hasActive()) {
                refreshManeuverLight();
            }
        }));
        this.wazeDirectChannel = new WazeDirectChannel(context,
                new WazeDirectChannel.Listener() {
                    @Override
                    public void onHandshakeAvailable(String ownerPackage,
                            int sessionGeneration, String reason) {
                        handler.post(() -> onWazeDirectHandshakeAvailable(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onHandshakeUnavailable(String ownerPackage,
                            int sessionGeneration, String reason) {
                        invalidatePendingWazeDirectFrames();
                        handler.post(() -> onWazeDirectHandshakeUnavailable(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onNavigationStarted(String ownerPackage,
                            int sessionGeneration, String reason) {
                        invalidatePendingWazeDirectFrames();
                        handler.post(() -> {
                            if (!isCurrentWazeDirectCallback(ownerPackage, sessionGeneration)) {
                                return;
                            }
                            if (!openLegacyRearmIfFreshSession(
                                    sessionGeneration, "navigation_started")) {
                                return;
                            }
                            if (!shouldAcceptWazeNavigationStartAfterTerminalForTest(
                                    wazeDirectRouteTerminalFence)) {
                                log("waze direct navigation start ignored by terminal fence");
                                return;
                            }
                            ensureWazeDirectSession(
                                    "navigation-started:" + safeReason(reason));
                            eventWazeDirectSession("navigation_started", reason);
                            onWazeDirectNavigationStarted(
                                    ownerPackage, sessionGeneration, reason);
                        });
                    }

                    @Override
                    public void onFrame(String ownerPackage, int sessionGeneration,
                            DirectTbtFrame frame, long guidanceSequence, String reason,
                            WazeRouteTiming.Frame timing) {
                        enqueueWazeListenerFrame(ownerPackage, sessionGeneration,
                                frame, guidanceSequence, reason, timing,
                                false, 0L, 0L, 0L);
                    }

                    @Override
                    public void onGuidanceUnavailable(String ownerPackage,
                            int sessionGeneration, long sequence, String reason) {
                        enqueueWazeGuidanceUnavailable(ownerPackage, sessionGeneration,
                                sequence, reason, false);
                    }

                    @Override
                    public void onManeuverReading(String ownerPackage, int sessionGeneration,
                            long sequence, ManeuverTrafficLight.Reading reading) {
                        handler.post(() -> acceptManeuverLightReading(ownerPackage, sessionGeneration,
                                sequence, false, reading));
                    }

                    @Override
                    public void onAlertCleared(String ownerPackage, int sessionGeneration,
                            DirectTbtFrame frame, long guidanceSequence, String reason) {
                        long controlSequence = invalidatePendingWazeDirectFramesForAlertClear();
                        boolean posted = handler.post(() -> {
                            try {
                                if (!isCurrentWazeDirectCallback(
                                        ownerPackage, sessionGeneration)
                                        || !openLegacyRearmIfFreshSession(
                                        sessionGeneration, "alert_cleared")
                                        || wazeDirectRouteTerminalFence) return;
                                latestWazeClusterFrameReason = safeReason(reason);
                                latestWazeClusterFrameSessionGeneration = sessionGeneration;
                                latestWazeClusterGuidanceSequence = guidanceSequence;
                                latestWazeClusterFrame = currentWazeGuidanceFrame(
                                        frame, false, guidanceSequence);
                                if (wazeSurfaceSourceSelected || frame == null) return;
                                DirectTbtFrame outputFrame = applySpeedLimitOverlay(
                                        ownerPackage, latestWazeClusterFrame,
                                        SystemClock.elapsedRealtime());
                                outputFrame = effectiveDirectFrame(outputFrame);
                                if (isHudOutputOwner(ownerPackage)) {
                                    tbtPublisher.clearWazeAlert(sessionGeneration);
                                    hudOutput.clearDirectAlertAndRepublish(
                                            ownerPackage, sessionGeneration, outputFrame, reason,
                                            SystemClock.elapsedRealtime(),
                                            latestWazeClusterFrame.getRoadText());
                                }
                            } finally {
                                finishWazeAlertClear(controlSequence);
                            }
                        });
                        if (!posted) finishWazeAlertClear(controlSequence);
                    }

                    @Override
                    public void onNavigationEnded(String ownerPackage,
                            int routeGeneration, int callbackGeneration, String reason) {
                        invalidatePendingWazeDirectFrames();
                        long detectedAtMs = SystemClock.elapsedRealtime();
                        String safeEndReason = safeReason(reason);
                        if (normalizeString(reason).startsWith("stopped:")) {
                            return;
                        }
                        Log.i(TAG, "waze direct navigation ended detected reason="
                                + safeEndReason + " elapsedMs=" + detectedAtMs);
                        WazeCaptureDebugWriter.get().appEvent(context,
                                "nav_live waze_direct navigation_ended_detected reason="
                                        + safeEndReason + " elapsedMs=" + detectedAtMs);
                        handler.post(() -> {
                            if (!isCurrentWazeDirectCallback(
                                    ownerPackage, callbackGeneration)) {
                                return;
                            }
                            endWazeDirectSession("navigation-ended:" + safeEndReason);
                            onWazeDirectNavigationEnded(
                                    ownerPackage, routeGeneration, callbackGeneration,
                                    reason, detectedAtMs);
                        });
                    }

                    @Override
                    public void onLiveness(String ownerPackage, int sessionGeneration,
                            String reason) {
                        handler.post(() -> {
                            if (!isCurrentWazeDirectCallback(ownerPackage, sessionGeneration)
                                    || !openLegacyRearmIfFreshSession(
                                    sessionGeneration, "liveness")
                                    || wazeDirectRouteTerminalFence) {
                                return;
                            }
                            if (shouldRenewWazeLeaseForSource(
                                    isHudOutputOwner(ownerPackage), false,
                                    wazeSurfaceSourceSelected)) {
                                hudOutput.renewDirectLease(
                                        ownerPackage, sessionGeneration, reason);
                            }
                        });
                    }

                    @Override
                    public void onSurfaceReady(String ownerPackage, int sessionGeneration,
                            long activityInstanceId, int displayId, long surfaceEpoch) {
                        handler.post(() -> onWazeSurfaceReady(
                                ownerPackage, sessionGeneration,
                                activityInstanceId, displayId, surfaceEpoch));
                    }

                    @Override
                    public void onSurfaceUnavailable(String ownerPackage,
                            int sessionGeneration, String reason) {
                        handler.post(() -> onWazeSurfaceUnavailable(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onLog(String message) {
                        DirectSessionLog session = wazeDirectSession;
                        String detail = normalizeString(message);
                        boolean recorded = session != null && session.event("channel", detail);
                        if (recorded && (detail.startsWith("routing sequence=") || detail.startsWith("routing_next:")
                                || detail.startsWith("lanes preserved ") || detail.equals("callback success=getTemplate"))
                                && !HudPrefs.isDetailedDebugArtifactsEnabled(context)) return;
                        String line = "waze_direct " + detail;
                        Log.i(TAG, line);
                        WazeCaptureDebugWriter.get().appEvent(
                                context, "nav_live " + line);
                    }
                });
        this.wazeSurfaceDirectChannel = new WazeDirectChannel(
                context, createWazeSurfaceListener());
        this.gmapsDirectChannel = new GMapsDirectChannel(context,
                new GMapsDirectChannel.Listener() {
                    @Override
                    public void onChannelStarted(String ownerPackage,
                            long sessionGeneration, String reason) {
                        handler.post(() -> onGMapsDirectChannelStarted(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onHandshakeAvailable(String ownerPackage,
                            long sessionGeneration, String reason) {
                        handler.post(() -> onGMapsDirectHandshakeAvailable(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onHandshakeUnavailable(String ownerPackage,
                            long sessionGeneration, String reason) {
                        handler.post(() -> onGMapsDirectHandshakeUnavailable(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onRouteState(String ownerPackage,
                            long sessionGeneration, long producerEpoch,
                            long routeGeneration, boolean routeActive,
                            boolean routeActiveKnown, String reason) {
                        handler.post(() -> onGMapsDirectRouteState(
                                ownerPackage, sessionGeneration, producerEpoch,
                                routeGeneration, routeActive, routeActiveKnown, reason));
                    }

                    @Override
                    public void onNavigationStarted(String ownerPackage,
                            long sessionGeneration, String reason) {
                        handler.post(() -> onGMapsDirectNavigationStarted(
                                ownerPackage, sessionGeneration, reason));
                    }

                    @Override
                    public void onFrame(String ownerPackage, long sessionGeneration,
                            DirectTbtFrame frame, String reason,
                            GMapsDirectChannel.BitmapSelection bitmapSelection,
                            GMapsTimingDiagnostics.Frame timing) {
                        handler.post(() -> onGMapsDirectFrame(
                                ownerPackage, sessionGeneration, frame, reason,
                                bitmapSelection, timing));
                    }

                    @Override
                    public void onGuidanceUnavailable(String ownerPackage,
                            long sessionGeneration, long sequence, String reason) {
                        handler.post(() -> {
                            if (!isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration)
                                    || gmapsDirectRouteEnded) return;
                            if (latestGMapsDirectFrame != null) {
                                latestGMapsDirectFrame = latestGMapsDirectFrame.withoutGuidance();
                            }
                            latestGMapsBitmapSelection = null;
                            cancelGMapsDirectTimeout();
                            clearDirectGuidance(ownerPackage, sessionGeneration,
                                    sequence, reason);
                        });
                    }

                    @Override
                    public void onManeuverReading(String ownerPackage, long sessionGeneration,
                            long sequence, ManeuverTrafficLight.Reading reading) {
                        handler.post(() -> acceptManeuverLightReading(ownerPackage, sessionGeneration,
                                sequence, false, reading));
                    }

                    @Override
                    public void onSpeedLimit(String ownerPackage, long sessionGeneration,
                            int displayValue, int kph, String unit, long eventElapsedMs) {
                        handler.post(() -> {
                            if (!isCurrentGMapsDirectCallback(
                                    ownerPackage, sessionGeneration)) return;
                            onDirectSpeedLimitEvent(
                                    ownerPackage, displayValue, kph, unit, eventElapsedMs);
                        });
                    }

                    @Override
                    public void onNavigationEnded(String ownerPackage,
                            long routeGeneration, long callbackGeneration, String reason) {
                        long detectedAtMs = SystemClock.elapsedRealtime();
                        handler.post(() -> {
                            if (!isCurrentGMapsDirectCallback(
                                    ownerPackage, callbackGeneration)) {
                                return;
                            }
                            endGMapsDirectSession(
                                    "navigation-ended:" + safeReason(reason));
                            onGMapsDirectNavigationEnded(
                                    ownerPackage, routeGeneration, callbackGeneration,
                                    reason, detectedAtMs);
                        });
                    }

                    @Override
                    public void onLiveness(String ownerPackage, long sessionGeneration,
                            String reason) {
                        handler.post(() -> {
                            if (!isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration)) {
                                return;
                            }
                            if (isHudOutputOwner(ownerPackage)) {
                                hudOutput.renewDirectLease(
                                        ownerPackage, sessionGeneration, reason);
                            }
                        });
                    }

                    @Override
                    public void onLog(String message) {
                        logGMapsDirectChannelEvent(message);
                    }
                });
        NavCaptureIngressPolicy.refreshPreferencesAsync(context);
    }

    private WazeDirectChannel.Listener createWazeSurfaceListener() {
        return new WazeDirectChannel.Listener() {
            @Override
            public void onHandshakeAvailable(String ownerPackage,
                    int sessionGeneration, String reason) {
                handler.post(() -> {
                    if (!isCurrentWazeSurfaceCallback(ownerPackage, sessionGeneration)) return;
                    NavigatorRouteReceiver.sourceConnected(ownerPackage,
                            "waze-surface:" + sessionGeneration, reason);
                    log("waze surface channel ready reason=" + safeReason(reason));
                });
            }

            @Override
            public void onHandshakeUnavailable(String ownerPackage,
                    int sessionGeneration, String reason) {
                handler.post(() -> {
                    if (!isCurrentWazeSurfaceCallback(ownerPackage, sessionGeneration)) return;
                    if (wazeSurfaceLaunchPending || wazeSurfaceActive) {
                        fallbackFromWazeSurface("surface-channel-unavailable:"
                                + safeReason(reason));
                    }
                });
            }

            @Override
            public void onNavigationStarted(String ownerPackage,
                    int sessionGeneration, String reason) {
                handler.post(() -> {
                    if (!isCurrentWazeSurfaceCallback(
                            ownerPackage, sessionGeneration)
                            || !openLegacyRearmIfFreshSession(
                            sessionGeneration, "surface_navigation_started", true)
                            || wazeDirectRouteTerminalFence) return;
                    eventWazeDirectSession("surface_navigation_started", reason);
                });
            }

            @Override
            public void onFrame(String ownerPackage, int sessionGeneration,
                    DirectTbtFrame frame, long guidanceSequence, String reason,
                    WazeRouteTiming.Frame timing) {
                long callbackDeliveryGeneration = wazeSurfaceFrameDeliveryGeneration;
                long callbackInstanceId = WazeSurfaceActivity.activeInstanceId();
                long callbackEpoch = WazeSurfaceActivity.activeSurfaceEpoch();
                enqueueWazeListenerFrame(ownerPackage, sessionGeneration,
                        frame, guidanceSequence, reason, timing,
                        true, callbackDeliveryGeneration,
                        callbackInstanceId, callbackEpoch);
            }

            @Override
            public void onGuidanceUnavailable(String ownerPackage,
                    int sessionGeneration, long sequence, String reason) {
                enqueueWazeGuidanceUnavailable(ownerPackage, sessionGeneration,
                        sequence, reason, true);
            }

            @Override
            public void onManeuverReading(String ownerPackage, int sessionGeneration,
                    long sequence, ManeuverTrafficLight.Reading reading) {
                long delivery = wazeSurfaceFrameDeliveryGeneration;
                long instance = WazeSurfaceActivity.activeInstanceId();
                long epoch = WazeSurfaceActivity.activeSurfaceEpoch();
                handler.post(() -> {
                    if (isCurrentWazeSurfaceDelivery(delivery)
                            && isCurrentWazeSurfaceWindow(instance, epoch)) {
                        acceptManeuverLightReading(ownerPackage, sessionGeneration,
                                sequence, true, reading);
                    }
                });
            }

            @Override
            public void onAlertCleared(String ownerPackage, int sessionGeneration,
                    DirectTbtFrame frame, long guidanceSequence, String reason) {
                long callbackDeliveryGeneration = wazeSurfaceFrameDeliveryGeneration;
                long callbackInstanceId = WazeSurfaceActivity.activeInstanceId();
                long callbackEpoch = WazeSurfaceActivity.activeSurfaceEpoch();
                long controlSequence = invalidatePendingWazeDirectFramesForAlertClear();
                boolean posted = handler.post(() -> {
                    try {
                        if (!isCurrentWazeSurfaceCallback(
                                ownerPackage, sessionGeneration)
                                || !isCurrentWazeSurfaceDelivery(
                                callbackDeliveryGeneration)
                                || !isCurrentWazeSurfaceWindow(callbackInstanceId, callbackEpoch)
                                || !openLegacyRearmIfFreshSession(
                                sessionGeneration, "surface_alert_cleared", true)
                                || wazeDirectRouteTerminalFence) return;
                        latestWazeSurfaceFrameReason = safeReason(reason);
                        latestWazeSurfaceFrameSessionGeneration = sessionGeneration;
                        latestWazeSurfaceGuidanceSequence = guidanceSequence;
                        latestWazeSurfaceFrameDeliveryGeneration = callbackDeliveryGeneration;
                        latestWazeSurfaceFrameInstanceId = callbackInstanceId;
                        latestWazeSurfaceFrameEpoch = callbackEpoch;
                        latestWazeSurfaceFrame = currentWazeGuidanceFrame(
                                frame, true, guidanceSequence);
                        if (latestWazeSurfaceFrame == null) return;
                        if (!wazeSurfaceSourceSelected) {
                            if (isUsableWazeNavigationFrame(latestWazeSurfaceFrame)
                                    && shouldSelectWazeSurfaceSource()) {
                                selectWazeSurfaceSource(
                                        "surface-alert-cleared:" + safeReason(reason));
                            }
                            return;
                        }
                        DirectTbtFrame outputFrame = withRetainedWazeClusterAlert(
                                latestWazeSurfaceFrame);
                        if (outputFrame.getAlertOverlay().isActive()) {
                            enqueueLatestWazeDirectFrame(
                                    ownerPackage, sessionGeneration, outputFrame,
                                    "surface-alert-retained:" + safeReason(reason), true);
                        } else {
                            outputFrame = applySpeedLimitOverlay(
                                    ownerPackage, outputFrame, SystemClock.elapsedRealtime());
                            outputFrame = effectiveDirectFrame(outputFrame);
                            tbtPublisher.clearWazeAlert(wazeDirectChannel.sessionGeneration());
                            hudOutput.clearDirectAlertAndRepublish(
                                    ownerPackage, wazeDirectChannel.sessionGeneration(), outputFrame,
                                    "surface:" + safeReason(reason),
                                    SystemClock.elapsedRealtime(),
                                    latestWazeSurfaceFrame.getRoadText());
                        }
                    } finally {
                        finishWazeAlertClear(controlSequence);
                    }
                });
                if (!posted) finishWazeAlertClear(controlSequence);
            }

            @Override
            public void onNavigationEnded(String ownerPackage,
                    int routeGeneration, int callbackGeneration, String reason) {
                handler.post(() -> {
                    if (!isCurrentWazeSurfaceCallback(
                            ownerPackage, callbackGeneration)) return;
                    eventWazeDirectSession("surface_navigation_ended", reason);
                });
            }

            @Override
            public void onLiveness(String ownerPackage, int sessionGeneration, String reason) {
                handler.post(() -> {
                    if (!shouldRenewWazeLeaseForSource(
                            isHudOutputOwner(ownerPackage), true,
                            wazeSurfaceSourceSelected)
                            || !isCurrentWazeSurfaceCallback(
                            ownerPackage, sessionGeneration)
                            || !openLegacyRearmIfFreshSession(
                            sessionGeneration, "surface_liveness", true)
                            || wazeDirectRouteTerminalFence) return;
                    int publisherGeneration = wazeDirectChannel.sessionGeneration();
                    if (isCurrentWazeDirectCallback(ownerPackage, publisherGeneration)) {
                        hudOutput.renewDirectLease(
                                ownerPackage, publisherGeneration,
                                "surface:" + safeReason(reason));
                    }
                });
            }

            @Override
            public void onSurfaceReady(String ownerPackage, int sessionGeneration,
                    long activityInstanceId, int displayId, long surfaceEpoch) {
                handler.post(() -> onWazeSurfaceReady(
                        ownerPackage, sessionGeneration,
                        activityInstanceId, displayId, surfaceEpoch));
            }

            @Override
            public void onSurfaceUnavailable(String ownerPackage,
                    int sessionGeneration, String reason) {
                handler.post(() -> onWazeSurfaceUnavailable(
                        ownerPackage, sessionGeneration, reason));
            }

            @Override
            public void onLog(String message) {
                String line = "waze_surface_direct " + normalizeString(message);
                eventWazeDirectSession("surface_channel", message);
                Log.i(TAG, line);
                WazeCaptureDebugWriter.get().appEvent(context, "nav_live " + line);
            }
        };
    }

    //coalesces complete direct snapshots so a busy state worker never replays stale guidance.
    private void enqueueLatestWazeDirectFrame(String ownerPackage,
            int sessionGeneration, DirectTbtFrame frame, String reason,
            boolean fromSurface) {
        enqueueLatestWazeDirectFrame(ownerPackage, sessionGeneration, frame, reason,
                fromSurface, null);
    }

    private void enqueueLatestWazeDirectFrame(String ownerPackage,
            int sessionGeneration, DirectTbtFrame frame, String reason,
            boolean fromSurface, WazeRouteTiming.Frame timing) {
        enqueueLatestWazeDirectFrame(ownerPackage, sessionGeneration, frame, reason,
                fromSurface, timing, -1);
    }

    private void enqueueLatestWazeDirectFrame(String ownerPackage,
            int sessionGeneration, DirectTbtFrame frame, String reason,
            boolean fromSurface, WazeRouteTiming.Frame timing,
            int expectedInputGeneration) {
        if (frame == null || wazeDirectRouteTerminalFence) {
            return;
        }
        synchronized (wazeDirectFrameLock) {
            if (expectedInputGeneration >= 0
                    && !wazeListenerFrames.isCurrent(expectedInputGeneration)) return;
            long guidanceSequence = fromSurface
                    ? latestWazeSurfaceGuidanceSequence : latestWazeClusterGuidanceSequence;
            if (pendingWazeDirectFrame != null) {
                coalescedWazeDirectFrames++;
            }
            pendingWazeDirectFrame = wazeListenerFrames.frameWithCurrentGuidance(
                    frame, fromSurface, guidanceSequence);
            pendingWazeDirectFrameReason = safeReason(reason);
            pendingWazeDirectFrameOwner = normalizeString(ownerPackage);
            pendingWazeDirectFrameSessionGeneration = sessionGeneration;
            pendingWazeDirectFramePublisherGeneration = fromSurface
                    ? wazeDirectChannel.sessionGeneration() : sessionGeneration;
            pendingWazeDirectFrameGeneration = wazeDirectFrameGeneration;
            pendingWazeDirectFrameFromSurface = fromSurface;
            pendingWazeDirectGuidanceSequence = guidanceSequence;
            if (timing != null || pendingWazeDirectFrameTiming == null) {
                pendingWazeDirectFrameTiming = timing;
            }
            if (!wazeDirectFrameDispatchScheduled) {
                wazeDirectFrameDispatchScheduled = true;
                handler.post(wazeDirectFrameDispatch);
            }
        }
    }

    private void dispatchLatestWazeDirectFrame() {
        DirectTbtFrame frame;
        String reason;
        String ownerPackage;
        int sourceGeneration;
        int publisherGeneration;
        int generation;
        boolean fromSurface;
        long guidanceSequence;
        WazeRouteTiming.Frame timing;
        int coalesced;
        synchronized (wazeDirectFrameLock) {
            if (!wazeDirectFrameDispatchScheduled) {
                return;
            }
            wazeDirectFrameDispatchScheduled = false;
            frame = pendingWazeDirectFrame;
            reason = pendingWazeDirectFrameReason;
            ownerPackage = pendingWazeDirectFrameOwner;
            sourceGeneration = pendingWazeDirectFrameSessionGeneration;
            publisherGeneration = pendingWazeDirectFramePublisherGeneration;
            generation = pendingWazeDirectFrameGeneration;
            fromSurface = pendingWazeDirectFrameFromSurface;
            guidanceSequence = pendingWazeDirectGuidanceSequence;
            timing = pendingWazeDirectFrameTiming;
            coalesced = coalescedWazeDirectFrames;
            pendingWazeDirectFrame = null;
            pendingWazeDirectFrameReason = "";
            pendingWazeDirectFrameOwner = "";
            pendingWazeDirectFramePublisherGeneration = 0;
            pendingWazeDirectGuidanceSequence = -1L;
            pendingWazeDirectFrameTiming = null;
            coalescedWazeDirectFrames = 0;
        }
        boolean generationCurrent;
        synchronized (wazeDirectFrameLock) {
            generationCurrent = generation == wazeDirectFrameGeneration;
        }
        boolean sourceCurrent = fromSurface
                ? isCurrentWazeSurfaceCallback(ownerPackage, sourceGeneration)
                        && isCurrentWazeSurfaceWindow(
                                latestWazeSurfaceFrameInstanceId, latestWazeSurfaceFrameEpoch)
                : isCurrentWazeDirectCallback(ownerPackage, sourceGeneration);
        boolean publisherCurrent = isCurrentWazeDirectCallback(
                ownerPackage, publisherGeneration);
        if (!shouldAcceptWazeFrameForTest(
                frame != null, generationCurrent, sourceCurrent, publisherCurrent,
                fromSurface, wazeSurfaceSourceSelected)) return;
        if (!shouldAcceptWazeFrameAfterTerminalForTest(
                wazeDirectRouteTerminalFence, true)) return;
        frame = currentWazeGuidanceFrame(frame, fromSurface, guidanceSequence);
        if (coalesced > 0 && AppEventLogger.routine(context, "waze.frames_coalesced")) {
            WazeCaptureDebugWriter.get().appEvent(context,
                    "nav_live waze_direct frames_coalesced=" + coalesced);
        }
        onWazeDirectFrame(ownerPackage, publisherGeneration, frame, reason,
                fromSurface, sourceGeneration, timing);
    }

    //drops queued snapshots before lifecycle callbacks can switch or end the direct session.
    private void invalidatePendingWazeDirectFrames() {
        synchronized (wazeDirectFrameLock) {
            wazeDirectFrameGeneration++;
            wazeListenerFrames.invalidate();
            clearPendingWazeDirectOutputLocked();
            handler.removeCallbacks(wazeListenerFrameDispatch);
        }
    }

    private void invalidatePendingWazeDirectOutputFrames() {
        synchronized (wazeDirectFrameLock) {
            wazeDirectFrameGeneration++;
            clearPendingWazeDirectOutputLocked();
        }
    }

    private void clearPendingWazeDirectOutputLocked() {
        pendingWazeDirectFrame = null;
        pendingWazeDirectFrameReason = "";
        pendingWazeDirectFrameOwner = "";
        pendingWazeDirectFrameSessionGeneration = 0;
        pendingWazeDirectFrameGeneration = 0;
        pendingWazeDirectFramePublisherGeneration = 0;
        pendingWazeDirectFrameFromSurface = false;
        pendingWazeDirectGuidanceSequence = -1L;
        pendingWazeDirectFrameTiming = null;
        coalescedWazeDirectFrames = 0;
        wazeDirectFrameDispatchScheduled = false;
        handler.removeCallbacks(wazeDirectFrameDispatch);
    }

    private long invalidatePendingWazeDirectFramesForAlertClear() {
        synchronized (wazeDirectFrameLock) {
            wazeDirectFrameGeneration++;
            long controlSequence = wazeListenerFrames.beginAlertClear();
            clearPendingWazeDirectOutputLocked();
            handler.removeCallbacks(wazeListenerFrameDispatch);
            return controlSequence;
        }
    }

    private void finishWazeAlertClear(long controlSequence) {
        synchronized (wazeDirectFrameLock) {
            if (wazeListenerFrames.finishAlertClear(controlSequence)) {
                handler.post(wazeListenerFrameDispatch);
            }
        }
    }

    private void startWazeDirectProbe(String reason) {
        startWazeDirectHost(reason, true, true, false);
    }

    private void startWazeWhenAdmitted(String reason, boolean recovering) {
        WazeStartCoordinator.refreshRuntime(context);
        WazeStartAdmission.Permit permit = WazeStartAdmission.PROCESS.acquire(
                SystemClock.elapsedRealtime());
        if (permit == null) {
            waitForWazeRouteLifecycle(reason);
            WazeStartCoordinator.requestLegacyReconcile(context, reason);
        } else if (permit.source == WazeStartAdmission.Source.LEGACY_WINDOW) {
            startWazeDirectProbe(reason);
        } else {
            startWazeDirectForRoute(reason, recovering);
        }
    }

    static void onWazeLegacyWindowObserved(Context context, String reason) {
        if (!WazeStartCoordinator.refreshRuntime(context)) return;
        NavHudLiveSender current = get(context);
        current.handler.post(() -> {
            if (!WazeStartCoordinator.refreshRuntime(current.context)
                    || WazeStartAdmission.PROCESS.acquire(SystemClock.elapsedRealtime()) == null) return;
            if (NavCapturePrefs.isHudEnabled(current.context, WAZE_PACKAGE)) {
                current.startOnMain(WAZE_PACKAGE, "legacy-window:" + safeReason(reason));
            } else {
                current.refreshTbtObserversOnMain();
            }
        });
    }

    static void onWazeAdmissionWaiting(Context context, String reason) {
        NavHudLiveSender current = instance;
        if (current != null) current.handler.post(() ->
                current.requestWazeRouteStateSnapshot("admission:" + safeReason(reason), false));
    }

    private void startWazeDirectForRoute(String reason) {
        startWazeDirectForRoute(reason, false);
    }

    private void startWazeDirectForRoute(String reason, boolean recoveringRoute) {
        startWazeDirectHost(reason, false, false, recoveringRoute);
    }

    private void startWazeDirectHost(String reason, boolean clearLegacyRoute,
            boolean allowLegacyTimeout, boolean recoveringRoute) {
        boolean retainSurfaceRoute = recoveringRoute
                && wazeSurfaceEnabledForRoute && !wazeSurfaceDismissedForRoute
                && (wazeSurfaceLaunchPending || wazeSurfaceActive
                || WazeSurfaceActivity.isActive() || wazeSurfaceDirectChannel.isActive());
        DirectTbtFrame retainedSurfaceFrame = latestWazeSurfaceFrame;
        String retainedSurfaceReason = latestWazeSurfaceFrameReason;
        int retainedSurfaceSessionGeneration = latestWazeSurfaceFrameSessionGeneration;
        long retainedSurfaceGuidanceSequence = latestWazeSurfaceGuidanceSequence;
        long retainedSurfaceDeliveryGeneration = latestWazeSurfaceFrameDeliveryGeneration;
        long retainedSurfaceInstanceId = latestWazeSurfaceFrameInstanceId;
        long retainedSurfaceEpoch = latestWazeSurfaceFrameEpoch;
        endWazeDirectSession("restart:" + safeReason(reason));
        resetWazeDirectSessionState();
        if (recoveringRoute) wazeDirectNavigating = true;
        if (retainSurfaceRoute) {
            wazeSurfaceRouteGeneration = wazeRouteGeneration;
            latestWazeSurfaceFrameReason = retainedSurfaceReason;
            latestWazeSurfaceFrameSessionGeneration = retainedSurfaceSessionGeneration;
            latestWazeSurfaceGuidanceSequence = retainedSurfaceGuidanceSequence;
            latestWazeSurfaceFrameDeliveryGeneration = retainedSurfaceDeliveryGeneration;
            latestWazeSurfaceFrameInstanceId = retainedSurfaceInstanceId;
            latestWazeSurfaceFrameEpoch = retainedSurfaceEpoch;
            latestWazeSurfaceFrame = retainedSurfaceFrame;
        }
        wazeDirectSession = DirectSessionLog.start(
                context, NavigationLogStorage.WAZE_DIRECT_DIR, reason);
        if (clearLegacyRoute) {
            long now = SystemClock.elapsedRealtime();
            String resetReason = "waze-direct-probe:" + safeReason(reason);
            NavRouteStateStore.get(context).clearRoute(WAZE_PACKAGE, resetReason, now);
            WazeRouteTracker.get(context).onRouteEnded(resetReason, now);
        }
        hudOutput.selectNavigationSource(
                HudOutputCoordinator.Source.NONE,
                "waze-direct-probe:" + safeReason(reason));
        cancelWazeDirectColdTimeout();
        boolean legacySessionProof = !isWazeBridgeSupportedCached();
        if (legacySessionProof) {
            // Legacy has no bridge generation; the explicit host restart is
            // its session proof for opening the channel's terminal fence.
            wazeLegacyDirectRearmPending = true;
            wazeLegacyDirectSessionFloor = wazeDirectChannel.sessionGeneration();
            wazeLegacySurfaceRearmPending = true;
            wazeLegacySurfaceSessionFloor = wazeSurfaceDirectChannel.sessionGeneration();
            if (wazeDirectChannel.isActive()) {
                wazeDirectChannel.stop("legacy-session-restart");
            }
            if (wazeSurfaceDirectChannel.isActive()) {
                wazeSurfaceDirectChannel.stop("legacy-session-restart");
            }
            refreshActiveWazeMapSourceMode();
            wazeDirectChannel.openAcceptedFreshRoute(
                    "legacy-session-start:" + safeReason(reason), 0L);
            wazeSurfaceDirectChannel.openAcceptedFreshRoute(
                    "legacy-session-start:" + safeReason(reason), 0L);
        }
        wazeDirectChannel.start(reason, WazeDirectChannel.Mode.CLUSTER);
        if (allowLegacyTimeout) {
            scheduleWazeDirectColdTimeout(reason);
            log("waze source=waiting_direct routeAwareTimeoutMs=" + WAZE_DIRECT_TIMEOUT_MS
                    + " reason=" + safeReason(reason));
        } else {
            log("waze source=direct_route_active reason=" + safeReason(reason));
        }
    }

    private boolean replayPackageEnabled(String packageName) {
        try {
            return context.getPackageManager().getApplicationInfo(packageName, 0).enabled;
        } catch (PackageManager.NameNotFoundException absent) {
            return false;
        } catch (RuntimeException failure) {
            log("TBT package state unavailable " + FailureDiagnostics.format(failure, packageName, "replay"));
            return false;
        }
    }

    private boolean canReplayDirectRoute(String owner, long session) {
        if (!replayPackageEnabled(owner)) return false;
        if (WAZE_PACKAGE.equals(owner)) {
            return hasLatestDirectFrame(owner) && session == wazeDirectChannel.sessionGeneration()
                    && isCurrentWazeDirectCallback(owner, (int) session)
                    && wazeDirectNavigating && !wazeDirectRouteEnded && !wazeDirectRouteTerminalFence;
        }
        return isCurrentGMapsDirectCallback(owner, session)
                && !gmapsDirectRouteEnded && gmapsDirectChannel.isNavigating();
    }

    private void waitForWazeRouteLifecycle(String reason) {
        tbtPublisher.invalidateDirectReplay(WAZE_PACKAGE, "wait-route");
        endWazeDirectSession("wait-route:" + safeReason(reason));
        resetWazeDirectSessionState();
        wazeDirectChannel.stop("wait-route:" + safeReason(reason));
        wazeSurfaceDirectChannel.stop("wait-route:" + safeReason(reason));
        refreshActiveWazeMapSourceMode();
        hudOutput.selectNavigationSource(
                HudOutputCoordinator.Source.NONE,
                "waze-wait-route:" + safeReason(reason));
        log("waze source=waiting_route_lifecycle reason=" + safeReason(reason));
        requestWazeRouteStateSnapshot("wait-route:" + safeReason(reason), true);
    }

    private void onWazeDirectHandshakeAvailable(String ownerPackage,
            int sessionGeneration, String reason) {
        if (!isCurrentWazeDirectCallback(ownerPackage, sessionGeneration)) {
            return;
        }
        if (!openLegacyRearmIfFreshSession(sessionGeneration, "handshake")) {
            return;
        }
        wazeDirectHandshakeAvailable = true;
        if (shouldRenewWazeLeaseForSource(
                isHudOutputOwner(ownerPackage), false, wazeSurfaceSourceSelected)) {
            hudOutput.renewDirectLease(ownerPackage, sessionGeneration, reason);
        }
        NavigatorRouteReceiver.sourceConnected(ownerPackage,
                "waze-cluster:" + sessionGeneration, reason);
        log("waze direct handshake available reason=" + safeReason(reason));
    }

    private void onWazeDirectHandshakeUnavailable(String ownerPackage,
            int sessionGeneration, String reason) {
        if (!isCurrentWazeDirectCallback(ownerPackage, sessionGeneration)) {
            return;
        }
        wazeDirectHandshakeAvailable = false;
        if (wazeSurfaceSourceSelected && wazeSurfaceDirectChannel.isActive()) {
            log("waze cluster unavailable while surface channel remains active reason="
                    + safeReason(reason));
            return;
        }
        String normalizedReason = normalizeString(reason);
        if (wazeDirectRouteEnded
                || normalizedReason.startsWith("suspended:")
                || normalizedReason.startsWith("hard-stopped:")
                || normalizedReason.startsWith("mode-switch:")) {
            log("waze direct expected stop reason=" + safeReason(reason));
            return;
        }
        if (isHudOutputOwner(ownerPackage)) {
            hudOutput.clearDirectFrameForLoss(
                    ownerPackage, sessionGeneration,
                    "waze-direct-unavailable:" + safeReason(reason),
                    SystemClock.elapsedRealtime());
        }
        if (!isHudOutputOwner(ownerPackage)) {
            log("waze tbt observer unavailable reason=" + safeReason(reason));
            return;
        }
        if (isWazeBridgeSupportedCached()) {
            log("waze direct unavailable; active-route recovery retained reason="
                    + safeReason(reason));
            return;
        }
        if (wazeDirectFrameReceived
                && WazeRouteTracker.get(context).isRouteActive(
                SystemClock.elapsedRealtime())) {
            log("waze direct unavailable; capture fallback retired reason="
                    + safeReason(reason));
            wazeDirectFrameReceived = false;
            scheduleWazeDirectColdTimeout("direct-unavailable:" + safeReason(reason));
        } else {
            wazeDirectFrameReceived = false;
            scheduleWazeDirectColdTimeout("direct-unavailable:" + safeReason(reason));
        }
    }

    private void onWazeDirectNavigationStarted(String ownerPackage,
            int sessionGeneration, String reason) {
        if (!isCurrentWazeDirectCallback(ownerPackage, sessionGeneration)) {
            return;
        }
        if (!shouldAcceptWazeNavigationStartAfterTerminalForTest(
                wazeDirectRouteTerminalFence)) {
            log("waze direct navigation start rejected by terminal fence reason="
                    + safeReason(reason));
            return;
        }
        logRouteStartOutputPreferences("waze", sessionGeneration, reason);
        boolean newRoute = !wazeDirectNavigating;
        if (newRoute) {
            NavigatorRouteReceiver.sourceConnected(ownerPackage,
                    "waze-route:" + sessionGeneration + ":" + wazeRouteGeneration, reason);
            advanceTbtLifecycleToken();
            if (wazeTbtRouteStartedAtMs <= 0L) {
                wazeTbtRouteStartedAtMs = SystemClock.elapsedRealtime();
            }
            wazeDirectFrameReceived = false;
            rearmWazeSurfaceForRoute();
        }
        wazeDirectNavigating = true;
        wazeDirectHandshakeAvailable = true;
        wazeDirectRouteEnded = false;
        updateWazeSurfaceReentry();
        long now = SystemClock.elapsedRealtime();
        NavRouteStateStore.get(context).updateFromVisualRouteEvidence(
                WAZE_PACKAGE, "waze_direct", "navigation_started", now);
        WazeRouteTracker.get(context).onDirectRouteEvidence(
                "direct-navigation-started", now);
        boolean hudOwner = isHudOutputOwner(ownerPackage);
        if (!manualTbtActive) {
            tbtPublisher.beginRoute(ownerPackage, sessionGeneration,
                    shouldRequestDashboardForDirectRouteForTest(hudOwner,
                            HudPrefs.isSwitchToTbtOnHudStartEnabled(context)), hudOwner,
                    "waze-navigation-started:" + safeReason(reason));
        } else {
            tbtPublisher.recordDeferredLifecycle(
                    ownerPackage, sessionGeneration, "start",
                    "waze-navigation-started:" + safeReason(reason));
        }
        if (hudOwner) {
            hudOutput.selectNavigationSource(
                    HudOutputCoordinator.Source.DIRECT,
                    "waze-navigation-started:" + safeReason(reason),
                    ownerPackage, sessionGeneration);
            if (shouldRenewWazeLeaseForSource(
                    hudOwner, false, wazeSurfaceSourceSelected)) {
                hudOutput.renewDirectLease(ownerPackage, sessionGeneration, reason);
            }
        }
        if (hudOwner && !isWazeBridgeSupportedCached()) {
            scheduleWazeDirectColdTimeout("direct-navigation-started");
        }
        log("waze direct navigation started reason=" + safeReason(reason));
        if (hudOwner && wazeSurfaceActive && latestWazeSurfaceFrame != null) {
            selectWazeSurfaceSource(
                    "surface-recovery:" + latestWazeSurfaceFrameReason);
        }
        if (hudOwner) {
            if (newRoute) showWazeSurfaceForNewRoute("navigation-started:" + safeReason(reason));
            else maybeLaunchWazeSurface("navigation-started:" + safeReason(reason));
        }
    }

    void onWazeSurfaceActivityCreated(int taskId, long instanceId, boolean explicitReentry) {
        handler.post(() -> {
            if (instanceId != WazeSurfaceActivity.activeInstanceId()) return;
            if (explicitReentry && isWazeSurfaceRouteEligible()) {
                wazeSurfaceDismissedForRoute = false;
                wazeSurfaceFailureRouteGeneration = -1;
                log("surface_foreground reason=notification task=" + taskId);
            }
            wazeSurfaceTaskId = taskId;
            wazeSurfaceInstanceId = instanceId;
            if (wazeSurfaceReadyInstanceId != instanceId) {
                publishClusterAfterSurfaceLoss(
                        "surface-activity-created", wazeSurfaceSourceSelected);
                invalidateWazeSurfaceReadiness();
            }
            if (!shouldUseWazeSurface()) {
                log("waze surface activity rejected route/config no longer eligible");
                WazeSurfaceActivity.finishActive(context, "not-eligible");
                return;
            }
            wazeSurfaceRouteGeneration = wazeRouteGeneration;
            wazeSurfaceDirectChannel.start(
                    "surface-activity-created", WazeDirectChannel.Mode.MAIN_SURFACE);
            log("waze surface activity created task=" + taskId
                    + " clusterSession=" + wazeDirectChannel.sessionGeneration());
            updateWazeSurfaceReentry();
        });
    }

    void onWazeSurfaceActivityVisibilityChanged(long instanceId, boolean visible) {
        handler.post(() -> {
            if (instanceId != wazeSurfaceInstanceId) return;
            wazeSurfaceVisible = visible;
            updateWazeSurfaceReentry();
            log("waze surface activity visible=" + visible + " task=" + wazeSurfaceTaskId);
            if (visible && shouldUseWazeSurface()
                    && wazeSurfaceDirectChannel.isActive()
                    && hasCurrentWazeSurfaceReadyEvidence(
                            WazeSurfaceActivity.activeDisplayId(), wazeRouteGeneration)) {
                activateWazeSurface(wazeSurfaceDirectChannel.sessionGeneration());
            } else if (!visible && shouldUseWazeSurface()) {
                suspendWazeSurface("activity-backgrounded");
            }
        });
    }

    void onWazeSurfaceActivityDestroyed(
            int taskId, long instanceId, boolean changingConfigurations) {
        handler.post(() -> {
            if (taskId != wazeSurfaceTaskId || instanceId != wazeSurfaceInstanceId) return;
            if (changingConfigurations) {
                publishClusterAfterSurfaceLoss(
                        "surface-activity-recreated", wazeSurfaceSourceSelected);
                invalidateWazeSurfaceReadiness();
                return;
            }
            if (!changingConfigurations) {
                wazeSurfaceTaskId = -1;
                wazeSurfaceInstanceId = 0L;
                invalidateWazeSurfaceReadiness();
            }
            if (wazeSurfaceDismissedForRoute || !wazeDirectNavigating) return;
            suspendWazeSurface("surface-activity-destroyed");
        });
    }

    private void rearmWazeSurfaceForRoute() {
        wazeSurfaceEnabledForRoute = HudPrefs.isWazeCustomSurfaceEnabled(context);
        wazeSurfaceTransferForRoute = wazeSurfaceEnabledForRoute;
        wazeSurfaceDismissedForRoute = false;
        wazeSurfaceFailureRouteGeneration = -1;
        wazeSurfaceRouteGeneration = wazeRouteGeneration;
    }

    private void maybeLaunchWazeSurface(String reason) {
        requestWazeSurfaceActivity(reason);
    }

    private void showWazeSurfaceForNewRoute(String reason) {
        if (!shouldUseWazeSurface()) return;
        if (WazeSurfaceActivity.isActive()) {
            wazeSurfaceDirectChannel.start(reason, WazeDirectChannel.Mode.MAIN_SURFACE);
            if (!WazeSurfaceActivity.isVisible()) {
                WazeSurfaceActivity.launch(context, WazeSurfaceActivity.activeDisplayId());
                log("surface_foreground reason=new-route task=" + WazeSurfaceActivity.activeTaskId());
            }
        } else {
            requestWazeSurfaceActivity(reason);
        }
    }

    private void onWazeAppForegroundEventOnMain(
            long eventElapsedMs, long bridgeGeneration) {
        log("waze app foreground elapsedMs=" + eventElapsedMs
                + " bridgeGeneration=" + bridgeGeneration
                + " surfaceVisible=" + WazeSurfaceActivity.isVisible()
                + " surfaceTask=" + WazeSurfaceActivity.activeTaskId()
                + " surfaceDisplay=" + WazeSurfaceActivity.activeDisplayId()
                + " focus=routes-preserved");
        requestWazeRouteStateSnapshot("app-foreground", true);
    }

    private void requestWazeSurfaceActivity(String reason) {
        int projectedDisplay = ClusterProjectionService.projectedDisplayIdForPackage(WAZE_PACKAGE);
        requestWazeSurfaceActivity(reason, projectedDisplay > 0 ? projectedDisplay : 0);
    }

    private void requestWazeSurfaceActivity(String reason, int displayId) {
        if (!shouldUseWazeSurface() || wazeSurfaceLaunchPending
                || WazeSurfaceActivity.isActive()) return;
        if (!WazeSurfaceActivity.launch(context, displayId)) {
            if (WazeSurfaceActivity.isActive()) {
                log("waze surface launch failed; existing host preserved task="
                        + WazeSurfaceActivity.activeTaskId()
                        + " display=" + WazeSurfaceActivity.activeDisplayId()
                        + " reason=" + safeReason(reason));
            } else {
                fallbackFromWazeSurface("surface-launch-failed");
            }
            return;
        }
        wazeSurfaceLaunchPending = true;
        handler.removeCallbacks(wazeSurfaceReadyTimeout);
        handler.postDelayed(wazeSurfaceReadyTimeout, WAZE_SURFACE_READY_TIMEOUT_MS);
        log("waze surface launch requested display=" + displayId
                + " focus=initial-surface"
                + " timeoutMs=" + WAZE_SURFACE_READY_TIMEOUT_MS
                + " reason=" + safeReason(reason));
    }

    private boolean shouldUseWazeSurface() {
        return isWazeSurfaceRouteEligible() && !wazeSurfaceDismissedForRoute;
    }

    private boolean isWazeSurfaceRouteEligible() {
        return active
                && WAZE_PACKAGE.equals(activePackage)
                && wazeDirectNavigating
                && !wazeDirectRouteTerminalFence
                && !wazeDirectRouteEnded
                && NavCapturePrefs.isHudEnabled(context, WAZE_PACKAGE)
                && wazeSurfaceEnabledForRoute;
    }

    private boolean isCurrentWazeSurfaceFrame(DirectTbtFrame frame,
            int sessionGeneration) {
        frame = currentWazeGuidanceFrame(frame, true);
        return isUsableWazeNavigationFrame(frame)
                && isCurrentWazeSurfaceDelivery(
                latestWazeSurfaceFrameDeliveryGeneration)
                && isCurrentWazeSurfaceWindow(
                latestWazeSurfaceFrameInstanceId, latestWazeSurfaceFrameEpoch)
                && wazeDirectNavigating
                && !wazeDirectRouteEnded
                && !wazeDirectRouteTerminalFence
                && isCurrentWazeSurfaceCallback(WAZE_PACKAGE, sessionGeneration);
    }

    private boolean isCurrentWazeSurfaceDelivery(long frameDeliveryGeneration) {
        return isCurrentWazeSurfaceCacheIdentityForTest(
                true, frameDeliveryGeneration, wazeSurfaceFrameDeliveryGeneration);
    }

    private boolean isCurrentWazeSurfaceWindow(long frameInstanceId, long frameEpoch) {
        return isCurrentWazeSurfaceWindowIdentity(frameInstanceId, frameEpoch,
                WazeSurfaceActivity.activeInstanceId(),
                WazeSurfaceActivity.activeSurfaceEpoch(),
                WazeSurfaceActivity.hasValidSurface());
    }

    private boolean isCurrentWazeClusterFrame(DirectTbtFrame frame,
            int sessionGeneration) {
        frame = currentWazeGuidanceFrame(frame, false);
        return isUsableWazeNavigationFrame(frame)
                && wazeDirectNavigating
                && !wazeDirectRouteEnded
                && !wazeDirectRouteTerminalFence
                && isCurrentWazeDirectCallback(WAZE_PACKAGE, sessionGeneration);
    }

    private boolean shouldSelectWazeSurfaceSource() {
        DirectTbtFrame frame = currentWazeGuidanceFrame(latestWazeSurfaceFrame, true);
        int sessionGeneration = latestWazeSurfaceFrameSessionGeneration;
        return shouldSelectWazeSurfaceSource(
                shouldUseWazeSurface(), wazeSurfaceActive,
                frame != null,
                isCurrentWazeSurfaceFrame(frame, sessionGeneration),
                isUsableWazeNavigationFrame(frame),
                wazeDirectRouteTerminalFence,
                NavCapturePrefs.isHudEnabled(context, WAZE_PACKAGE),
                isRuntimeEnabled());
    }

    private boolean selectWazeSurfaceSource(String reason) {
        if (!shouldSelectWazeSurfaceSource()) return false;
        if (!wazeSurfaceSourceSelected) {
            setWazeSurfaceSourceSelected(true, reason);
        }
        enqueueLatestWazeDirectFrame(
                WAZE_PACKAGE, latestWazeSurfaceFrameSessionGeneration,
                withRetainedWazeClusterAlert(
                        currentWazeGuidanceFrame(latestWazeSurfaceFrame, true)),
                "surface:" + safeReason(reason), true);
        return true;
    }

    private void setWazeSurfaceSourceSelected(boolean selected, String reason) {
        if (wazeSurfaceSourceSelected == selected) return;
        invalidateManeuverLight(WAZE_PACKAGE);
        boolean previous = wazeSurfaceSourceSelected;
        invalidatePendingWazeDirectOutputFrames();
        wazeSurfaceSourceSelected = selected;
        refreshActiveWazeMapSourceMode();
        String detail = "waze data source switch previous="
                + (previous ? "surface" : "cluster")
                + " next=" + (selected ? "surface" : "cluster")
                + " frameGeneration=" + wazeDirectFrameGeneration
                + " routeGeneration=" + wazeRouteGeneration
                + " clusterSession=" + wazeDirectChannel.sessionGeneration()
                + " surfaceSession=" + wazeSurfaceDirectChannel.sessionGeneration()
                + " reason=" + safeReason(reason);
        log(detail);
        eventWazeDirectSession("data_source_switch", detail);
    }

    private void refreshActiveWazeMapSourceMode() {
        updateWazeSurfaceReentry();
        NavigatorMapCapture.setActiveSourceMode(wazeMapSourceMode(
                isRuntimeEnabled() && !HudPrefs.isUserShutdownActive(context),
                wazeDirectChannel.isActive(), wazeSurfaceDirectChannel.isActive()));
    }

    private void updateWazeSurfaceReentry() {
        int display = -1;
        if (isWazeSurfaceRouteEligible() && isRuntimeEnabled()
                && !HudPrefs.isUserShutdownActive(context)) {
            display = WazeSurfaceActivity.activeDisplayId();
            if (display < 0) display = Math.max(0,
                    ClusterProjectionService.projectedDisplayIdForPackage(WAZE_PACKAGE));
        }
        HudRuntimeService.setWazeSurfaceReentryDisplay(display);
    }

    static HudMapProfile.Source wazeMapSourceMode(boolean runtimeEnabled,
            boolean clusterChannelActive, boolean surfaceChannelActive) {
        if (!runtimeEnabled) return null;
        // The HUD renderer is independent of the tablet Surface's visibility/display.
        if (surfaceChannelActive) return HudMapProfile.Source.WAZE_SURFACE;
        return clusterChannelActive ? HudMapProfile.Source.WAZE : null;
    }

    private void enqueueWazeListenerFrame(String ownerPackage, int sessionGeneration,
            DirectTbtFrame frame, long guidanceSequence,
            String reason, WazeRouteTiming.Frame timing,
            boolean fromSurface, long deliveryGeneration, long instanceId,
            long surfaceEpoch) {
        synchronized (wazeDirectFrameLock) {
            boolean shouldPost = wazeListenerFrames.offer(ownerPackage, sessionGeneration,
                    frame, guidanceSequence, reason, timing, fromSurface, deliveryGeneration,
                    instanceId, surfaceEpoch);
            if (shouldPost) handler.post(wazeListenerFrameDispatch);
        }
    }

    private void enqueueWazeGuidanceUnavailable(String ownerPackage, int sessionGeneration,
            long sequence, String reason, boolean fromSurface) {
        long otherIngressCutoff = (fromSurface
                ? wazeDirectChannel : wazeSurfaceDirectChannel).latestIngressSequence();
        if (sessionGeneration != (fromSurface ? wazeSurfaceDirectChannel.sessionGeneration()
                : wazeDirectChannel.sessionGeneration())) return;
        long deliveryGeneration = wazeSurfaceFrameDeliveryGeneration;
        long instanceId = fromSurface ? WazeSurfaceActivity.activeInstanceId() : 0L;
        long surfaceEpoch = fromSurface ? WazeSurfaceActivity.activeSurfaceEpoch() : 0L;
        long controlSequence;
        synchronized (wazeDirectFrameLock) {
            if (sessionGeneration != (fromSurface ? wazeSurfaceDirectChannel.sessionGeneration()
                    : wazeDirectChannel.sessionGeneration())) return;
            controlSequence = wazeListenerFrames.beginGuidanceClear();
            handler.removeCallbacks(wazeListenerFrameDispatch);
        }
        boolean posted = handler.post(() -> {
            try {
                boolean current = fromSurface
                        ? isCurrentWazeSurfaceCallback(ownerPackage, sessionGeneration)
                                && isCurrentWazeSurfaceDelivery(deliveryGeneration)
                                && isCurrentWazeSurfaceWindow(instanceId, surfaceEpoch)
                        : isCurrentWazeDirectCallback(ownerPackage, sessionGeneration);
                if (!current || wazeDirectRouteTerminalFence) return;
                boolean selectedAtHandling = fromSurface == wazeSurfaceSourceSelected;
                synchronized (wazeDirectFrameLock) {
                    wazeListenerFrames.applyGuidanceClear(
                            fromSurface, sequence, selectedAtHandling, otherIngressCutoff);
                }
                sanitizeWazeGuidanceCaches();
                long selectedSourceCutoff = selectedAtHandling
                        ? sequence : otherIngressCutoff;
                if (republishCurrentWazeGuidanceAfterClear(selectedSourceCutoff)) return;
                if (!selectedAtHandling || fromSurface != wazeSurfaceSourceSelected) return;
                clearDirectGuidance(ownerPackage, wazeDirectChannel.sessionGeneration(),
                        sequence, (fromSurface ? "surface:" : "cluster:") + safeReason(reason));
            } finally {
                finishWazeAlertClear(controlSequence);
            }
        });
        if (!posted) finishWazeAlertClear(controlSequence);
    }

    private boolean republishCurrentWazeGuidanceAfterClear(long sourceCutoff) {
        boolean fromSurface = wazeSurfaceSourceSelected;
        long guidanceSequence = fromSurface
                ? latestWazeSurfaceGuidanceSequence : latestWazeClusterGuidanceSequence;
        if (guidanceSequence <= sourceCutoff) return false;
        DirectTbtFrame frame = currentWazeGuidanceFrame(fromSurface
                ? latestWazeSurfaceFrame : latestWazeClusterFrame, fromSurface);
        int sessionGeneration = fromSurface
                ? latestWazeSurfaceFrameSessionGeneration
                : latestWazeClusterFrameSessionGeneration;
        boolean current = fromSurface
                ? isCurrentWazeSurfaceFrame(frame, sessionGeneration)
                : isCurrentWazeClusterFrame(frame, sessionGeneration);
        if (!current) return false;
        if (fromSurface) frame = withRetainedWazeClusterAlert(frame);
        enqueueLatestWazeDirectFrame(WAZE_PACKAGE, sessionGeneration, frame,
                "guidance-after-clear:" + (fromSurface ? "surface" : "cluster"),
                fromSurface);
        return true;
    }

    private void clearDirectGuidance(String ownerPackage, long sessionGeneration,
            long sequence, String reason) {
        VehicleRouteRuntime.onGuidanceUnavailable(ownerPackage);
        hudOutput.clearDirectGuidance(ownerPackage, sessionGeneration,
                reason, SystemClock.elapsedRealtime());
        if (!manualTbtActive) {
            tbtPublisher.clearGuidance(ownerPackage, sessionGeneration, reason);
        }
        log("direct guidance unavailable owner=" + ownerPackage
                + " session=" + sessionGeneration + " sequence=" + sequence
                + " reason=" + safeReason(reason));
    }

    private DirectTbtFrame currentWazeGuidanceFrame(DirectTbtFrame frame,
            boolean fromSurface, long guidanceSequence) {
        synchronized (wazeDirectFrameLock) {
            return wazeListenerFrames.frameWithCurrentGuidance(
                    frame, fromSurface, guidanceSequence);
        }
    }

    private DirectTbtFrame currentWazeGuidanceFrame(
            DirectTbtFrame frame, boolean fromSurface) {
        return currentWazeGuidanceFrame(frame, fromSurface, fromSurface
                ? latestWazeSurfaceGuidanceSequence : latestWazeClusterGuidanceSequence);
    }

    private void sanitizeWazeGuidanceCaches() {
        synchronized (wazeDirectFrameLock) {
            latestWazeClusterFrame = wazeListenerFrames.frameWithCurrentGuidance(
                    latestWazeClusterFrame, false, latestWazeClusterGuidanceSequence);
            latestWazeSurfaceFrame = wazeListenerFrames.frameWithCurrentGuidance(
                    latestWazeSurfaceFrame, true, latestWazeSurfaceGuidanceSequence);
        }
    }

    private void dispatchLatestWazeListenerFrames() {
        WazeListenerFrameBatch batch;
        synchronized (wazeDirectFrameLock) {
            batch = wazeListenerFrames.take();
        }
        if ((batch.coalescedCluster > 0 || batch.coalescedSurface > 0)
                && AppEventLogger.routine(context, "waze.listener_frames_coalesced")) {
            WazeCaptureDebugWriter.get().appEvent(context,
                    "nav_live waze_direct listener_frames_coalesced="
                            + (batch.coalescedCluster + batch.coalescedSurface)
                            + " cluster=" + batch.coalescedCluster
                            + " surface=" + batch.coalescedSurface);
        }
        PendingWazeListenerFrame first = batch.cluster;
        PendingWazeListenerFrame second = batch.surface;
        if (first != null && second != null
                && second.ingressSequence < first.ingressSequence) {
            first = batch.surface;
            second = batch.cluster;
        }
        if (first != null) processWazeListenerFrame(first);
        if (second != null) processWazeListenerFrame(second);
    }

    private void processWazeListenerFrame(PendingWazeListenerFrame pending) {
        if (!isCurrentWazeListenerFrameInput(pending)) return;
        if (pending.fromSurface) {
            if (!isCurrentWazeSurfaceCallback(pending.ownerPackage,
                    pending.sessionGeneration)
                    || !isCurrentWazeSurfaceDelivery(pending.surfaceDeliveryGeneration)
                    || !isCurrentWazeSurfaceWindow(
                    pending.surfaceInstanceId, pending.surfaceEpoch)
                    || !openLegacyRearmIfFreshSession(
                    pending.sessionGeneration, "surface_frame", true)
                    || wazeDirectRouteTerminalFence) return;
            DirectTbtFrame frame;
            synchronized (wazeDirectFrameLock) {
                if (!wazeListenerFrames.isCurrent(pending)) return;
                frame = wazeListenerFrames.frameWithCurrentGuidance(
                        pending.frame, true, pending.guidanceSequence);
                latestWazeSurfaceFrameReason = safeReason(pending.reason);
                latestWazeSurfaceFrameSessionGeneration = pending.sessionGeneration;
                latestWazeSurfaceGuidanceSequence = pending.guidanceSequence;
                latestWazeSurfaceFrameDeliveryGeneration = pending.surfaceDeliveryGeneration;
                latestWazeSurfaceFrameInstanceId = pending.surfaceInstanceId;
                latestWazeSurfaceFrameEpoch = pending.surfaceEpoch;
                latestWazeSurfaceFrame = frame;
            }
            if (frame == null) return;
            if (wazeSurfaceSourceSelected) {
                enqueueLatestWazeDirectFrame(
                        pending.ownerPackage, pending.sessionGeneration,
                        withRetainedWazeClusterAlert(frame),
                        "surface:" + safeReason(pending.reason), true, null,
                        pending.inputGeneration);
            } else if (isUsableWazeNavigationFrame(frame)
                    && shouldSelectWazeSurfaceSource()) {
                String switchReason = "surface-frame:" + safeReason(pending.reason);
                setWazeSurfaceSourceSelected(true, switchReason);
                enqueueLatestWazeDirectFrame(
                        pending.ownerPackage, pending.sessionGeneration,
                        withRetainedWazeClusterAlert(frame),
                        "surface:" + safeReason(switchReason), true, null,
                        pending.inputGeneration);
            }
            return;
        }

        if (!isCurrentWazeDirectCallback(pending.ownerPackage, pending.sessionGeneration)
                || !openLegacyRearmIfFreshSession(
                pending.sessionGeneration, "frame")
                || !shouldAcceptWazeFrameAfterTerminalForTest(
                wazeDirectRouteTerminalFence, true)) return;
        DirectTbtFrame previousFrame;
        DirectTbtFrame frame;
        synchronized (wazeDirectFrameLock) {
            if (!wazeListenerFrames.isCurrent(pending)) return;
            frame = wazeListenerFrames.frameWithCurrentGuidance(
                    pending.frame, false, pending.guidanceSequence);
            previousFrame = latestWazeClusterFrame;
            latestWazeClusterFrameReason = safeReason(pending.reason);
            latestWazeClusterFrameSessionGeneration = pending.sessionGeneration;
            latestWazeClusterGuidanceSequence = pending.guidanceSequence;
            latestWazeClusterFrame = frame;
        }
        refreshActiveWazeMapSourceMode();
        if (!wazeSurfaceSourceSelected) {
            enqueueLatestWazeDirectFrame(pending.ownerPackage, pending.sessionGeneration,
                    frame, pending.reason, false, pending.timing,
                    pending.inputGeneration);
        } else if (wazeAlertStateChanged(previousFrame, frame)
                && isCurrentWazeSurfaceFrame(latestWazeSurfaceFrame,
                latestWazeSurfaceFrameSessionGeneration)) {
            enqueueLatestWazeDirectFrame(pending.ownerPackage,
                    latestWazeSurfaceFrameSessionGeneration,
                    withRetainedWazeClusterAlert(latestWazeSurfaceFrame),
                    "surface-alert-sync:" + safeReason(pending.reason), true, null,
                    pending.inputGeneration);
        }
    }

    private boolean isCurrentWazeListenerFrameInput(PendingWazeListenerFrame pending) {
        synchronized (wazeDirectFrameLock) {
            return wazeListenerFrames.isCurrent(pending);
        }
    }

    static boolean wazeSurfaceReadyForHandoff(
            boolean routeCurrent,
            boolean active,
            boolean visible,
            boolean validSurface,
            long activeInstanceId,
            long readyInstanceId,
            int actualDisplay,
            int readyDisplay,
            int targetDisplay,
            long activeSurfaceEpoch,
            long readySurfaceEpoch) {
        return routeCurrent && active && visible && validSurface
                && activeInstanceId > 0L
                && activeInstanceId == readyInstanceId
                && actualDisplay == targetDisplay
                && readyDisplay == targetDisplay
                && activeSurfaceEpoch > 0L
                && activeSurfaceEpoch == readySurfaceEpoch;
    }

    static boolean isTransientWazeSurfaceUnavailable(
            String reason, boolean routeEligible) {
        return routeEligible && "activity-surface-destroyed".equals(reason);
    }

    private boolean switchWazeSurfaceToClusterBeforeReadinessLoss(
            String reason, int expectedRouteGeneration,
            int expectedTaskId, long expectedInstanceId,
            int expectedClusterSessionGeneration,
            int expectedSurfaceSessionGeneration, long timeoutMs) {
        Runnable transition = () -> {
            if (expectedRouteGeneration != wazeRouteGeneration
                    || expectedTaskId != wazeSurfaceTaskId
                    || expectedInstanceId != wazeSurfaceInstanceId
                    || expectedClusterSessionGeneration
                    != wazeDirectChannel.sessionGeneration()
                    || expectedSurfaceSessionGeneration
                    != wazeSurfaceDirectChannel.sessionGeneration()) {
                log("surface-display-move transition ignored stale identity"
                        + " expectedRouteGeneration=" + expectedRouteGeneration
                        + " actualRouteGeneration=" + wazeRouteGeneration
                        + " expectedTask=" + expectedTaskId
                        + " actualTask=" + wazeSurfaceTaskId
                        + " expectedInstance=" + expectedInstanceId
                        + " actualInstance=" + wazeSurfaceInstanceId
                        + " expectedClusterSession="
                        + expectedClusterSessionGeneration
                        + " actualClusterSession="
                        + wazeDirectChannel.sessionGeneration()
                        + " expectedSurfaceSession="
                        + expectedSurfaceSessionGeneration
                        + " actualSurfaceSession="
                        + wazeSurfaceDirectChannel.sessionGeneration());
                return;
            }
            publishClusterAfterSurfaceLoss(reason, wazeSurfaceSourceSelected);
            invalidateWazeSurfaceReadiness();
        };
        if (timeoutMs <= 0L) return false;
        if (Looper.myLooper() == handler.getLooper()) {
            transition.run();
            return expectedRouteGeneration == wazeRouteGeneration
                    && expectedTaskId == wazeSurfaceTaskId
                    && expectedInstanceId == wazeSurfaceInstanceId
                    && expectedClusterSessionGeneration
                    == wazeDirectChannel.sessionGeneration()
                    && expectedSurfaceSessionGeneration
                    == wazeSurfaceDirectChannel.sessionGeneration();
        }
        CountDownLatch completed = new CountDownLatch(1);
        Object transitionGate = new Object();
        boolean[] claimed = new boolean[1];
        boolean[] cancelled = new boolean[1];
        boolean[] applied = new boolean[1];
        if (!handler.post(() -> {
            synchronized (transitionGate) {
                if (cancelled[0]) {
                    completed.countDown();
                    return;
                }
                claimed[0] = true;
            }
            try {
                if (expectedRouteGeneration == wazeRouteGeneration
                        && expectedTaskId == wazeSurfaceTaskId
                        && expectedInstanceId == wazeSurfaceInstanceId
                        && expectedClusterSessionGeneration
                        == wazeDirectChannel.sessionGeneration()
                        && expectedSurfaceSessionGeneration
                        == wazeSurfaceDirectChannel.sessionGeneration()) {
                    transition.run();
                    applied[0] = true;
                }
            } finally {
                completed.countDown();
            }
        })) return false;
        try {
            if (!completed.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                synchronized (transitionGate) {
                    // If the owner has not claimed the work, cancel it so a
                    // timed-out display move cannot mutate a later route.
                    if (!claimed[0]) cancelled[0] = true;
                }
                return false;
            }
        } catch (InterruptedException interrupted) {
            synchronized (transitionGate) {
                if (!claimed[0]) cancelled[0] = true;
            }
            Thread.currentThread().interrupt();
            return false;
        }
        return applied[0];
    }

    BooleanSupplier prepareWazeSurfaceTaskMoveBlocking(int taskId, String reason, long timeoutMs) {
        if (taskId != WazeSurfaceActivity.activeTaskId()) return null;
        int route = wazeRouteGeneration;
        boolean prepared = switchWazeSurfaceToClusterBeforeReadinessLoss(
                "surface-display-move:" + safeReason(reason), route,
                taskId, WazeSurfaceActivity.activeInstanceId(),
                wazeDirectChannel.sessionGeneration(),
                wazeSurfaceDirectChannel.sessionGeneration(), timeoutMs);
        if (!prepared) return null;
        wazeSurfaceDirectChannel.prepareSurfaceHandoff(reason);
        // Moving a task may recreate its Activity; route and task ownership must survive.
        return () -> {
            int currentTask = WazeSurfaceActivity.activeTaskId();
            return route == wazeRouteGeneration && !wazeSurfaceDismissedForRoute
                    && (currentTask < 0 || taskId == currentTask);
        };
    }

    boolean ensureWazeSurfaceOnDisplayBlocking(
            int targetDisplay, String reason, long timeoutMs) {
        return ensureWazeSurfaceOnDisplayBlocking(
                targetDisplay, reason, timeoutMs, false, () -> true);
    }

    boolean ensureWazeSurfaceOnDisplayBlocking(
            int targetDisplay, String reason, long timeoutMs,
            boolean recoverMissing, BooleanSupplier requestCurrent) {
        if (targetDisplay < 0 || timeoutMs <= 0L
                || Looper.myLooper() == handler.getLooper()) return false;
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        int expectedRoute = wazeRouteGeneration;
        BooleanSupplier current = () -> SystemClock.elapsedRealtime() < deadline
                && expectedRoute == wazeRouteGeneration
                && (!recoverMissing || !HudPrefs.isUserShutdownActive(context))
                && (requestCurrent == null || requestCurrent.getAsBoolean());
        SurfaceHandoffStart start = new SurfaceHandoffStart();
        handler.post(() -> {
            try {
                if (!current.getAsBoolean()) return;
                start.routeGeneration = wazeRouteGeneration;
                if (recoverMissing && isWazeSurfaceRouteEligible()) {
                    wazeSurfaceDismissedForRoute = false;
                    wazeSurfaceFailureRouteGeneration = -1;
                }
                start.required = shouldUseWazeSurface();
                if (recoverMissing && !start.required) return;
                if (recoverMissing && !WazeSurfaceActivity.isActive()) {
                    log("surface_recovery_requested target=" + targetDisplay
                            + " route=" + expectedRoute + " reason=" + safeReason(reason));
                    requestWazeSurfaceActivity("transfer-recovery:" + safeReason(reason), targetDisplay);
                }
                // Only an explicit return owns foreground. Routes/route updates never do.
                if (start.required && targetDisplay == 0
                        && NavAppDisplayController.isUserRequestedReturnForTest(reason)
                        && WazeSurfaceActivity.activeTaskId() >= 0
                        && WazeSurfaceActivity.activeDisplayId() == targetDisplay) {
                    if (!WazeSurfaceActivity.launch(context, targetDisplay)) return;
                    log("surface_foreground reason=explicit-return task="
                            + WazeSurfaceActivity.activeTaskId() + " display=" + targetDisplay);
                }
                start.accepted = true;
            } finally {
                start.ready.countDown();
            }
        });
        try {
            if (!start.ready.await(timeoutMs, TimeUnit.MILLISECONDS) || !start.accepted) return false;
            if (!current.getAsBoolean()) return false;
            if (!start.required) {
                return WazeSurfaceActivity.isActive()
                        && WazeSurfaceActivity.activeDisplayId() == targetDisplay;
            }
            while (current.getAsBoolean()) {
                if (start.routeGeneration != wazeRouteGeneration || wazeSurfaceDismissedForRoute
                        || wazeSurfaceFailureRouteGeneration == start.routeGeneration) return false;
                if (wazeSurfaceReadyForHandoff(true, wazeSurfaceActive,
                        WazeSurfaceActivity.isVisible(), WazeSurfaceActivity.hasValidSurface(),
                        WazeSurfaceActivity.activeInstanceId(), wazeSurfaceReadyInstanceId,
                        WazeSurfaceActivity.activeDisplayId(), wazeSurfaceReadyDisplayId,
                        targetDisplay, WazeSurfaceActivity.activeSurfaceEpoch(), wazeSurfaceReadyEpoch)) {
                    log("surface_ready task=" + WazeSurfaceActivity.activeTaskId()
                            + " display=" + targetDisplay + " reason=" + safeReason(reason));
                    return true;
                }
                Thread.sleep(WAZE_SURFACE_HANDOFF_POLL_MS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        log("surface_handoff_timeout target=" + targetDisplay
                + " task=" + WazeSurfaceActivity.activeTaskId()
                + " actual=" + WazeSurfaceActivity.activeDisplayId()
                + " reason=" + safeReason(reason));
        return false;
    }

    private void onWazeSurfaceReady(String ownerPackage, int sessionGeneration,
            long activityInstanceId, int displayId, long surfaceEpoch) {
        if (!isCurrentWazeSurfaceCallback(ownerPackage, sessionGeneration)
                || !openLegacyRearmIfFreshSession(
                sessionGeneration, "surface_ready", true)
                || wazeDirectRouteTerminalFence || !shouldUseWazeSurface()) return;
        if (activityInstanceId != WazeSurfaceActivity.activeInstanceId()
                || displayId != WazeSurfaceActivity.activeDisplayId()
                || surfaceEpoch != WazeSurfaceActivity.activeSurfaceEpoch()
                || !WazeSurfaceActivity.hasValidSurface()) {
            log("waze surface ready ignored stale instance=" + activityInstanceId
                    + " display=" + displayId + " epoch=" + surfaceEpoch);
            return;
        }
        wazeSurfaceReadyInstanceId = activityInstanceId;
        wazeSurfaceReadyDisplayId = displayId;
        wazeSurfaceReadyEpoch = surfaceEpoch;
        wazeSurfaceLaunchPending = false;
        if (hasCurrentWazeSurfaceReadyEvidence(displayId, wazeRouteGeneration)) {
            activateWazeSurface(sessionGeneration);
        } else {
            log("waze surface delivered while activity is hidden task="
                    + wazeSurfaceTaskId + " display=" + displayId);
        }
    }

    private boolean hasCurrentWazeSurfaceReadyEvidence(
            int targetDisplay, int routeGeneration) {
        return wazeSurfaceReadyForHandoff(
                routeGeneration == wazeRouteGeneration
                        && wazeSurfaceRouteGeneration == routeGeneration,
                true,
                WazeSurfaceActivity.isVisible(),
                WazeSurfaceActivity.hasValidSurface(),
                WazeSurfaceActivity.activeInstanceId(),
                wazeSurfaceReadyInstanceId,
                WazeSurfaceActivity.activeDisplayId(),
                wazeSurfaceReadyDisplayId,
                targetDisplay,
                WazeSurfaceActivity.activeSurfaceEpoch(),
                wazeSurfaceReadyEpoch);
    }

    private void activateWazeSurface(int sessionGeneration) {
        if (wazeSurfaceActive
                || !hasCurrentWazeSurfaceReadyEvidence(
                        WazeSurfaceActivity.activeDisplayId(), wazeRouteGeneration)) return;
        handler.removeCallbacks(wazeSurfaceReadyTimeout);
        wazeSurfaceLaunchPending = false;
        wazeSurfaceActive = true;
        wazeSurfaceVisible = true;
        wazeSurfaceFailureRouteGeneration = -1;
        int hudSessionGeneration = wazeDirectChannel.sessionGeneration();
        if (!selectWazeSurfaceSource("surface-ready:" + sessionGeneration)) {
            log("waze surface window ready; keeping cluster source until current route frame"
                    + " surfaceSession=" + sessionGeneration
                    + " clusterSession=" + hudSessionGeneration);
        }
        log("waze surface ready task=" + wazeSurfaceTaskId
                + " surfaceSession=" + sessionGeneration
                + " clusterSession=" + hudSessionGeneration);
    }

    private void invalidateWazeSurfaceReadiness() {
        wazeSurfaceActive = false;
        wazeSurfaceFrameDeliveryGeneration++;
        wazeSurfaceReadyInstanceId = 0L;
        wazeSurfaceReadyDisplayId = -1;
        wazeSurfaceReadyEpoch = 0L;
    }

    private void onWazeSurfaceUnavailable(String ownerPackage, int sessionGeneration,
            String reason) {
        if (!isCurrentWazeSurfaceCallback(ownerPackage, sessionGeneration)) return;
        if (isTransientWazeSurfaceUnavailable(reason, shouldUseWazeSurface())) {
            invalidateWazeSurfaceReadiness();
            suspendWazeSurface("surface-rebinding:" + safeReason(reason));
            return;
        }
        if (!wazeSurfaceVisible && WazeSurfaceActivity.isActive()) {
            suspendWazeSurface("surface-backgrounded:" + safeReason(reason));
            return;
        }
        if (wazeSurfaceLaunchPending || wazeSurfaceActive) {
            fallbackFromWazeSurface("surface-unavailable:" + safeReason(reason));
        } else {
            log("waze surface temporarily unavailable reason=" + safeReason(reason));
        }
    }

    static void onWazeSpeedLimitEvent(
            Context context, int displayValue, String unit, long eventElapsedMs) {
        onWazeSpeedLimitEvent(context, displayValue, unit, eventElapsedMs, 0L, 0);
    }

    static void onWazeSpeedLimitEvent(
            Context context, int displayValue, String unit, long eventElapsedMs,
            long bridgeGeneration, int bridgeCapabilities) {
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        if (current != null) {
            current.handler.post(() -> current.onDirectSpeedLimitEvent(
                    WAZE_PACKAGE, displayValue, -1, unit, eventElapsedMs,
                    bridgeGeneration, bridgeCapabilities));
        } else if (shouldRetainWazeSpeedWithoutSender(bridgeCapabilities)) {
            DirectSpeedLimitStore.update(
                    WAZE_PACKAGE, displayValue, -1, unit, eventElapsedMs);
        } else {
            DirectSpeedLimitStore.clear(WAZE_PACKAGE);
        }
    }

    static boolean shouldRetainWazeSpeedWithoutSender(int bridgeCapabilities) {
        return (bridgeCapabilities & WAZE_CAP_SPEED_LIMIT_HEARTBEAT) == 0;
    }

    static void onWazeAppForegroundEvent(
            Context context, long eventElapsedMs, long bridgeGeneration) {
        NavHudLiveSender current;
        synchronized (NavHudLiveSender.class) {
            current = instance;
        }
        if (current != null) {
            current.handler.post(() -> current.onWazeAppForegroundEventOnMain(
                    eventElapsedMs, bridgeGeneration));
        }
    }

    private void suspendWazeSurface(String reason) {
        handler.removeCallbacks(wazeSurfaceReadyTimeout);
        boolean wasSurfaceSourceSelected = wazeSurfaceSourceSelected;
        wazeSurfaceLaunchPending = false;
        wazeSurfaceActive = false;
        wazeSurfaceVisible = false;
        publishClusterAfterSurfaceLoss(reason, wasSurfaceSourceSelected);
        log("waze surface suspended reason=" + safeReason(reason));
    }

    private void fallbackFromWazeSurface(String reason) {
        handler.removeCallbacks(wazeSurfaceReadyTimeout);
        boolean wasSurfaceSourceSelected = wazeSurfaceSourceSelected;
        boolean wasSurface = wazeSurfaceLaunchPending || wazeSurfaceActive
                || WazeSurfaceActivity.isActive();
        wazeSurfaceFailureRouteGeneration = wazeRouteGeneration;
        wazeSurfaceLaunchPending = false;
        invalidateWazeSurfaceReadiness();
        wazeSurfaceVisible = false;
        wazeSurfaceTaskId = -1;
        wazeSurfaceInstanceId = 0L;
        wazeSurfaceDismissedForRoute = true;
        wazeSurfaceRouteGeneration = -1;
        WazeSurfaceActivity.finishActive(context, reason);
        NavAppDisplayController.get(context).onSurfaceTaskFinished(-1);
        //Stopping the main host during an active route invokes Waze onAppStop and ends navigation.
        if (!wasSurface || !active || !WAZE_PACKAGE.equals(activePackage)
                || !wazeDirectNavigating) return;
        if (!wasSurfaceSourceSelected) {
            log("waze surface attempt ended before HUD source switch reason="
                    + safeReason(reason));
            return;
        }
        publishClusterAfterSurfaceLoss(reason, wasSurfaceSourceSelected);
    }

    private void publishClusterAfterSurfaceLoss(String reason,
            boolean wasSurfaceSourceSelected) {
        if (!wasSurfaceSourceSelected) return;
        if (!active || !WAZE_PACKAGE.equals(activePackage) || !wazeDirectNavigating) {
            setWazeSurfaceSourceSelected(false, reason);
            return;
        }
        int clusterGeneration = wazeDirectChannel.sessionGeneration();
        DirectTbtFrame clusterFrame = currentWazeGuidanceFrame(
                latestWazeClusterFrame, false);
        boolean clusterCurrent = isCurrentWazeClusterFrame(
                clusterFrame, latestWazeClusterFrameSessionGeneration);
        if (shouldRestoreWazeClusterWithoutClear(
                wasSurfaceSourceSelected, clusterFrame != null,
                clusterCurrent, isUsableWazeNavigationFrame(clusterFrame))) {
            tbtPublisher.dropReplacedGuidance(WAZE_PACKAGE, "surface-fallback");
            setWazeSurfaceSourceSelected(false, reason);
            enqueueLatestWazeDirectFrame(
                    WAZE_PACKAGE, clusterGeneration, clusterFrame,
                    "surface-fallback:" + latestWazeClusterFrameReason, false);
            log("waze surface fallback switched to cluster without clear"
                    + " clusterSession=" + clusterGeneration
                    + " frameGeneration=" + wazeDirectFrameGeneration
                    + " routeGeneration=" + wazeRouteGeneration
                    + " reason=" + safeReason(reason));
            return;
        }
        setWazeSurfaceSourceSelected(false, reason);
        tbtPublisher.invalidateDirectReplay(WAZE_PACKAGE, "surface-lost");
        hudOutput.clearDirectFrameForLoss(
                WAZE_PACKAGE, clusterGeneration,
                "waze-surface-fallback:" + safeReason(reason),
                SystemClock.elapsedRealtime());
        log("waze surface fallback retained cluster session=" + clusterGeneration
                + " reason=" + safeReason(reason));
    }

    private DirectTbtFrame withRetainedWazeClusterAlert(DirectTbtFrame surfaceFrame) {
        if (surfaceFrame == null) {
            return surfaceFrame;
        }
        if (!HudPrefs.isWazeAlertsEnabled(context)) {
            return surfaceFrame.withAlertOverlay(DirectTbtFrame.AlertOverlay.inactive());
        }
        if (surfaceFrame.getAlertOverlay().isActive()) return surfaceFrame;
        DirectTbtFrame clusterFrame = currentWazeGuidanceFrame(
                latestWazeClusterFrame, false);
        if (clusterFrame == null
                || latestWazeClusterFrameSessionGeneration
                != wazeDirectChannel.sessionGeneration()
                || !clusterFrame.getAlertOverlay().isActive()) {
            return surfaceFrame;
        }
        return surfaceFrame.withAlertOverlay(clusterFrame.getAlertOverlay());
    }

    private static boolean wazeAlertStateChanged(
            DirectTbtFrame previousFrame, DirectTbtFrame nextFrame) {
        DirectTbtFrame.AlertOverlay previous = previousFrame == null
                ? DirectTbtFrame.AlertOverlay.inactive()
                : previousFrame.getAlertOverlay();
        DirectTbtFrame.AlertOverlay next = nextFrame == null
                ? DirectTbtFrame.AlertOverlay.inactive()
                : nextFrame.getAlertOverlay();
        if (previous.isActive() != next.isActive()) return true;
        if (!previous.isActive()) return false;
        return previous.getId() != next.getId()
                || previous.getDistanceMeters() != next.getDistanceMeters()
                || previous.useRouteFrame() != next.useRouteFrame()
                || !previous.getDisplayText().equals(next.getDisplayText())
                || !Arrays.equals(previous.getManeuverPng(), next.getManeuverPng());
    }

    private void closeWazeSurface(String reason) {
        handler.removeCallbacks(wazeSurfaceReadyTimeout);
        wazeSurfaceLaunchPending = false;
        setWazeSurfaceSourceSelected(false, "surface-close:" + safeReason(reason));
        invalidateWazeSurfaceReadiness();
        wazeSurfaceVisible = false;
        wazeSurfaceEnabledForRoute = false;
        wazeSurfaceDismissedForRoute = false;
        wazeSurfaceTaskId = -1;
        wazeSurfaceInstanceId = 0L;
        wazeSurfaceRouteGeneration = -1;
        wazeSurfaceFailureRouteGeneration = -1;
        WazeSurfaceActivity.finishActive(context, reason);
        updateWazeSurfaceReentry();
        NavAppDisplayController.get(context).onSurfaceTaskFinished(-1);
    }

    private void onWazeDirectFrame(String ownerPackage, int sessionGeneration,
            DirectTbtFrame frame, String reason, boolean fromSurface, int sourceGeneration,
            WazeRouteTiming.Frame timing) {
        long callbackEntryElapsedMs = SystemClock.elapsedRealtime();
        if (timing != null) timing.markListenerCallback(callbackEntryElapsedMs);
        if (!isCurrentWazeDirectCallback(ownerPackage, sessionGeneration)
                || (fromSurface && !isCurrentWazeSurfaceCallback(ownerPackage, sourceGeneration))
                || !wazeDirectNavigating || frame == null
                || !shouldAcceptWazeFrameAfterTerminalForTest(
                wazeDirectRouteTerminalFence, true)) {
            log("waze direct frame ignored active=" + active
                    + " navigating=" + wazeDirectNavigating
                    + " reason=" + safeReason(reason));
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!frame.hasGuidance()) {
            publishGuidanceIndependentFrame(ownerPackage, sessionGeneration, frame, reason, now);
            return;
        }
        wazeDirectHandshakeAvailable = true;
        wazeDirectFrameReceived = true;
        wazeDirectRouteEnded = false;
        cancelWazeDirectColdTimeout();
        NavRouteStateStore.get(context).updateFromVisualRouteEvidence(
                WAZE_PACKAGE, "waze_direct", safeReason(reason), now);
        WazeRouteTracker.get(context).onDirectRouteEvidence(
                "direct:" + safeReason(reason), now);
        DirectTbtFrame outputFrame = applySpeedLimitOverlay(
                ownerPackage, frame, now);
        int sourceDistanceMeters = outputFrame.getDistanceMeters();
        outputFrame = effectiveDirectFrame(outputFrame);
        long receivedWallClockMs = System.currentTimeMillis();
        DirectTbtFrame semanticFrame = effectiveMetricFrame(
                outputFrame, receivedWallClockMs);
        long tbtDispatchElapsedMs = WazeRouteTiming.UNSET;
        long hudDispatchElapsedMs = WazeRouteTiming.UNSET;
        boolean tbtDispatched = false;
        boolean hudDispatched = false;
        boolean firstTbtDispatch = false;
        boolean firstHudDispatch = false;
        boolean firstRouteEvidence = wazeTbtRouteStartedAtMs <= 0L;
        if (firstRouteEvidence) wazeTbtRouteStartedAtMs = now;
        advanceTbtLifecycleForFirstFrame();
        boolean hudOwner = isHudOutputOwner(ownerPackage);
        boolean semanticTbt = shouldDispatchSemanticTbtForDirectReason(reason);
        if (hudOwner && semanticTbt) VehicleRouteRuntime.onFrame(ownerPackage, frame);
        if (semanticTbt) {
            if (!manualTbtActive && shouldClaimTbtOwnerForFrameForTest(
                    tbtPublisher.isRouteActive(),
                    ownerPackage.equals(tbtPublisher.ownerPackage()),
                    hudOwner, firstRouteEvidence,
                    isHudOutputOwner(tbtPublisher.ownerPackage()))) {
                String frameReason = "waze-frame:" + safeReason(reason);
                if (!tbtPublisher.replaceDirectRoute(
                        tbtPublisher.ownerPackage(), tbtPublisher.ownerGeneration(),
                        ownerPackage, sessionGeneration,
                        shouldRequestDashboardForDirectRouteForTest(hudOwner,
                                HudPrefs.isSwitchToTbtOnHudStartEnabled(context)),
                        hudOwner, frameReason, semanticFrame, null)) {
                    tbtPublisher.beginRoute(ownerPackage, sessionGeneration,
                            shouldRequestDashboardForDirectRouteForTest(hudOwner,
                                    HudPrefs.isSwitchToTbtOnHudStartEnabled(context)), hudOwner,
                            frameReason);
                }
            }
            if (!manualTbtActive) {
                tbtPublisher.updateOwnerHudPriority(
                        ownerPackage, sessionGeneration, hudOwner);
                tbtPublisher.publishFrame(
                        ownerPackage, sessionGeneration, semanticFrame,
                        "waze-frame:" + safeReason(reason));
                tbtDispatched = true;
                tbtDispatchElapsedMs = SystemClock.elapsedRealtime();
                if (timing != null) {
                    firstTbtDispatch = timing.markFirstTbtDispatch(
                            tbtDispatchElapsedMs);
                }
            } else {
                tbtPublisher.recordDeferredFrame(
                        ownerPackage, sessionGeneration, semanticFrame,
                        "waze-frame:" + safeReason(reason));
            }
        } else {
            log("waze visual-only frame reason=" + safeReason(reason));
        }
        logWazeDirectFrame(frame, outputFrame, sourceDistanceMeters,
                reason, now, receivedWallClockMs,
                DirectTbtPayload.Options.from(context));
        if (!isHudOutputOwner(ownerPackage)) {
            if (timing != null && firstTbtDispatch) {
                log(timing.directLine("first_tbt_dispatch"));
            }
            logWazeDirectTiming(timing, tbtDispatchElapsedMs,
                    hudDispatchElapsedMs, tbtDispatched, hudDispatched);
            log("waze source=tbt-only reason=" + safeReason(reason));
            return;
        }
        hudOutput.publishDirect(
                outputFrame, reason, now, ownerPackage, sessionGeneration, frame.getRoadText());
        hudDispatched = true;
        hudDispatchElapsedMs = SystemClock.elapsedRealtime();
        if (timing != null) {
            firstHudDispatch = timing.markFirstHudDispatch(hudDispatchElapsedMs);
        }
        hudOutput.selectNavigationSource(
                HudOutputCoordinator.Source.DIRECT,
                "waze-direct-frame:" + safeReason(reason),
                ownerPackage, sessionGeneration);
        if (timing != null && (firstTbtDispatch || firstHudDispatch)) {
            log(timing.directLine("first_dispatch"));
        }
        logWazeDirectTiming(timing, tbtDispatchElapsedMs,
                hudDispatchElapsedMs, tbtDispatched, hudDispatched);
        if (AppEventLogger.routine(context, "waze.direct_delivery")) {
            String sourceLine = "waze source=direct reason=" + safeReason(reason);
            Log.i(TAG, sourceLine);
            WazeCaptureDebugWriter.get().appEvent(context, "nav_live " + sourceLine);
        }
    }

    private void logWazeDirectTiming(WazeRouteTiming.Frame timing,
            long tbtDispatchElapsedMs, long hudDispatchElapsedMs,
            boolean tbtDispatched, boolean hudDispatched) {
        if (timing == null) return;
        if (HudPrefs.isDetailedDebugArtifactsEnabled(context)) {
            log(timing.line(tbtDispatchElapsedMs, hudDispatchElapsedMs, tbtDispatched, hudDispatched));
        } else {
            String summary = timing.summary(tbtDispatchElapsedMs, hudDispatchElapsedMs);
            if (summary != null) log(summary);
        }
    }

    private long lastWazeFrameHealthMs, lastMapsFrameHealthMs;
    private long inactiveHeartbeatCount, lastInactiveHeartbeatLogMs;

    private void logDirectFrameHealth(boolean maps, DirectTbtFrame frame, String reason) {
        long now = android.os.SystemClock.elapsedRealtime();
        long previous = maps ? lastMapsFrameHealthMs : lastWazeFrameHealthMs;
        if (previous != 0L && now - previous < 10000L) return;
        if (maps) lastMapsFrameHealthMs = now; else lastWazeFrameHealthMs = now;
        log((maps ? "gmaps" : "waze") + " direct frame_health reason=" + safeReason(reason)
                + " maneuver=" + frame.getRawManeuverType() + " lanes=" + frame.getLanes().size()
                + " alert=" + frame.getAlertOverlay().isActive());
    }

    private void logWazeDirectFrame(DirectTbtFrame rawFrame, DirectTbtFrame frame,
                                    int sourceDistanceMeters, String reason,
                                    long receivedAtMs,
                                    long receivedWallClockMs,
                                    DirectTbtPayload.Options options) {
        if (!HudPrefs.isDetailedDebugArtifactsEnabled(context)) {
            logDirectFrameHealth(false, frame, reason);
            return;
        }
        byte[] maneuver = frame.getManeuverPng();
        byte[] lanes = frame.getLanePng();
        DirectTbtFrame.AlertOverlay alert = frame.getAlertOverlay();
        DirectTbtPayload.Prepared prepared = DirectTbtPayload.describe(
                frame, options, receivedWallClockMs);
        DirectSessionLog session = wazeDirectSession;
        String maneuverArtifact = "";
        String laneArtifact = "";
        String alertArtifact = "";
        if (session != null && HudPrefs.isDetailedDebugArtifactsEnabled(context)) {
            maneuverArtifact = session.saveArtifact("maneuver", maneuver);
            laneArtifact = session.saveArtifact("lane", lanes);
            if (alert.isActive()) {
                alertArtifact = session.saveArtifact("alert", alert.getManeuverPng());
            }
        }
        String raw = "reason=" + safeReason(reason)
                + " receivedAtElapsedMs=" + receivedAtMs
                + " receivedAtWallMs=" + receivedWallClockMs
                + " rawType=" + frame.getRawManeuverType()
                + " amap=" + frame.getAmapManeuver()
                + " byd=" + frame.getBydManeuver()
                + " distanceM=" + sourceDistanceMeters
                + " textMode=" + HudPrefs.transliterationMode(context)
                + " rawRoad=\"" + normalizeString(rawFrame.getRoadText()) + "\""
                + " rawCue=\"" + normalizeString(rawFrame.getCueText()) + "\""
                + " sentRoad=\"" + normalizeString(frame.getRoadText()) + "\""
                + " sentCue=\"" + normalizeString(frame.getCueText()) + "\""
                + " maneuverBytes=" + maneuver.length
                + " maneuverArtifact=\"" + maneuverArtifact + "\""
                + " laneCount=" + frame.getLanes().size()
                + " laneDirections=\"" + laneDirections(frame) + "\""
                + " laneBytes=" + lanes.length
                + " laneArtifact=\"" + laneArtifact + "\""
                + " speedLimit=" + frame.getSpeedLimit().getDisplayValue()
                + " speedLimitKph=" + frame.getSpeedLimit().getKph()
                + " speedUnit=\"" + frame.getSpeedLimit().getUnit() + "\""
                + " alert=" + alert.isActive()
                + " alertId=" + (alert.isActive() ? alert.getId() : -1)
                + " alertArtifact=\"" + alertArtifact + "\""
                + " hudManeuver=" + prepared.maneuverMode()
                + " hudNative=" + prepared.nativeManeuver()
                + " hudDistanceM=" + prepared.distanceMeters()
                + " hudText=\"" + normalizeString(prepared.displayText()) + "\""
                + " hudEtaMetrics=\"" + normalizeString(prepared.etaDiagnostics()) + "\""
                + " hudLaneCount=" + prepared.laneCount()
                + " hudDiagnostics=semantic-plan";
        NavCaptureStore.directRawEvent(context, session, "waze_direct", WAZE_PACKAGE,
                raw, receivedAtMs, receivedWallClockMs);
    }

    private void startGMapsDirectProbe(String reason) {
        endGMapsDirectSession("restart:" + safeReason(reason));
        resetGMapsDirectSessionState();
        gmapsDirectSession = DirectSessionLog.start(
                context, NavigationLogStorage.GMAPS_DIRECT_DIR, reason);
        hudOutput.selectNavigationSource(
                HudOutputCoordinator.Source.NONE,
                "gmaps-direct-probe:" + safeReason(reason));
        gmapsDirectChannel.start(reason);
        log("gmaps source=waiting_direct timeoutMs=" + GMAPS_DIRECT_TIMEOUT_MS
                + " reason=" + safeReason(reason));
    }

    private void onGMapsDirectChannelStarted(String ownerPackage,
            long sessionGeneration, String reason) {
        if (!acceptsGMapsChannelStartForTest(
                active,
                activePackage,
                ownerPackage,
                isHudOutputOwner(ownerPackage),
                gmapsDirectChannel.isRunning(),
                gmapsDirectChannel.sessionGeneration(),
                sessionGeneration)) {
            return;
        }
        scheduleGMapsDirectTimeout(sessionGeneration);
        log("gmaps direct channel started session=" + sessionGeneration
                + " reason=" + safeReason(reason));
    }

    private void onGMapsDirectHandshakeAvailable(String ownerPackage,
            long sessionGeneration, String reason) {
        if ("hello-producer-replaced".equals(reason)) {
            hudOutput.clearDirectFrameForSupersedingSession(
                    ownerPackage, sessionGeneration,
                    "gmaps-producer-replaced", SystemClock.elapsedRealtime());
        }
        if (!isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration)) return;
        gmapsDirectHandshakeAvailable = true;
        NavigatorRouteReceiver.sourceConnected(ownerPackage,
                "gmaps:" + sessionGeneration, reason);
        gmapsDirectTimeoutSessionGeneration = sessionGeneration;
        log("gmaps direct handshake available reason=" + safeReason(reason));
    }

    private void onGMapsDirectRouteState(String ownerPackage,
            long sessionGeneration, long producerEpoch, long routeGeneration,
            boolean routeActive, boolean routeActiveKnown, String reason) {
        if (!isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration)) return;
        if (!routeActiveKnown) {
            log("gmaps route state unknown session=" + sessionGeneration
                    + " producerEpoch=" + producerEpoch
                    + " routeGeneration=" + routeGeneration
                    + " reason=" + safeReason(reason));
            return;
        }
        if (!acceptsGMapsRouteStateFence(
                gmapsDirectStateSessionGeneration,
                gmapsDirectStateProducerEpoch,
                gmapsDirectStateRouteGeneration,
                sessionGeneration, producerEpoch, routeGeneration)) {
            log("gmaps route state ignored stale session=" + sessionGeneration
                    + " producerEpoch=" + producerEpoch
                    + " routeGeneration=" + routeGeneration);
            return;
        }
        boolean unchangedInactive = !routeActive && "heartbeat".equals(reason)
                && gmapsDirectState == GMapsDirectState.QUIESCENT
                && gmapsDirectStateSessionGeneration == sessionGeneration
                && gmapsDirectStateProducerEpoch == producerEpoch
                && gmapsDirectStateRouteGeneration == routeGeneration;
        boolean sameSession = gmapsDirectStateSessionGeneration == sessionGeneration;
        if (!unchangedInactive) {
            if (inactiveHeartbeatCount > 0L) {
                log("gmaps route inactive_heartbeat_summary count=" + inactiveHeartbeatCount
                        + " session=" + gmapsDirectStateSessionGeneration + " reason=state-change");
            }
            inactiveHeartbeatCount = 0L;
            lastInactiveHeartbeatLogMs = SystemClock.elapsedRealtime();
        }
        gmapsDirectStateSessionGeneration = sessionGeneration;
        gmapsDirectStateProducerEpoch = producerEpoch;
        gmapsDirectStateRouteGeneration = routeGeneration;
        if (!routeActive) {
            NavigatorRouteReceiver.sourceEnded(ownerPackage, "gmaps-inactive:" + reason, !unchangedInactive);
            gmapsDirectState = GMapsDirectState.QUIESCENT;
            gmapsDirectTimedOut = false;
            cancelGMapsDirectTimeout();
            gmapsDirectFrameReceived = false;
            if (unchangedInactive) {
                inactiveHeartbeatCount++;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastInactiveHeartbeatLogMs >= 60000L) {
                    log("gmaps route inactive_heartbeat_summary count=" + inactiveHeartbeatCount
                            + " session=" + sessionGeneration);
                    inactiveHeartbeatCount = 0L; lastInactiveHeartbeatLogMs = now;
                }
                return;
            }
            log("gmaps route state=QUIESCENT session=" + sessionGeneration
                    + " producerEpoch=" + producerEpoch
                    + " routeGeneration=" + routeGeneration
                    + " reason=" + safeReason(reason));
            return;
        }
        gmapsDirectState = gmapsDirectFrameReceived && sameSession
                ? GMapsDirectState.ACTIVE_FRAME
                : GMapsDirectState.ACTIVE_WAITING_FRAME;
        gmapsDirectRouteEnded = false;
        gmapsDirectTimedOut = false;
        if (gmapsDirectState == GMapsDirectState.ACTIVE_FRAME) {
            cancelGMapsDirectTimeout();
        } else {
            scheduleGMapsDirectTimeout(sessionGeneration);
        }
        log("gmaps route state=" + gmapsDirectState
                + " session=" + sessionGeneration
                + " producerEpoch=" + producerEpoch
                + " routeGeneration=" + routeGeneration
                + " reason=" + safeReason(reason));
    }

    static boolean acceptsGMapsRouteStateFence(
            long currentSessionGeneration, long currentProducerEpoch,
            long currentRouteGeneration, long incomingSessionGeneration,
            long incomingProducerEpoch, long incomingRouteGeneration) {
        if (incomingSessionGeneration < currentSessionGeneration) return false;
        if (incomingSessionGeneration > currentSessionGeneration) return true;
        if (currentProducerEpoch >= 0L && incomingProducerEpoch >= 0L) {
            if (incomingProducerEpoch < currentProducerEpoch) return false;
            if (incomingProducerEpoch > currentProducerEpoch) return true;
        }
        return currentRouteGeneration < 0L || incomingRouteGeneration < 0L
                || incomingRouteGeneration >= currentRouteGeneration;
    }

    private void onGMapsDirectHandshakeUnavailable(String ownerPackage,
            long sessionGeneration, String reason) {
        if (!isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration)
                || gmapsDirectRouteEnded) return;
        gmapsDirectHandshakeAvailable = false;
        gmapsDirectTimeoutSessionGeneration = sessionGeneration;
        if (isHudOutputOwner(ownerPackage)) {
            hudOutput.clearDirectFrameForLoss(
                    ownerPackage, sessionGeneration,
                    "gmaps-direct-unavailable:" + safeReason(reason),
                    SystemClock.elapsedRealtime());
        }
        if (!isHudOutputOwner(ownerPackage)) {
            log("gmaps tbt observer unavailable reason=" + safeReason(reason));
            return;
        }
        gmapsDirectFrameReceived = false;
        if (gmapsDirectState != GMapsDirectState.QUIESCENT
                && !gmapsDirectTimedOut && !gmapsDirectTimeoutScheduled) {
            scheduleGMapsDirectTimeout(sessionGeneration);
        }
        log("gmaps direct handshake unavailable reason=" + safeReason(reason));
    }

    private void onGMapsDirectNavigationStarted(String ownerPackage,
            long sessionGeneration, String reason) {
        boolean currentSession = isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration);
        hudOutput.clearDirectFrameForSupersedingSession(
                ownerPackage, sessionGeneration,
                "gmaps-route-superseded:" + safeReason(reason),
                SystemClock.elapsedRealtime());
        if (!currentSession) return;
        NavigatorRouteReceiver.sourceConnected(ownerPackage,
                "gmaps-route:" + sessionGeneration, reason);
        ensureGMapsDirectSession("navigation-started:" + safeReason(reason));
        eventGMapsDirectSession("navigation_started", reason);
        logRouteStartOutputPreferences("gmaps", sessionGeneration, reason);
        advanceTbtLifecycleToken();
        gmapsTbtRouteStartedAtMs = SystemClock.elapsedRealtime();
        if (shouldClearGMapsSpeedLimitOnDirectStart(reason)) {
            clearDirectSpeedLimit(ownerPackage);
        }
        gmapsDirectTimeoutSessionGeneration = sessionGeneration;
        gmapsDirectRouteEnded = false;
        gmapsDirectHandshakeAvailable = true;
        gmapsDirectFrameReceived = false;
        gmapsDirectTimedOut = false;
        gmapsDirectState = GMapsDirectState.ACTIVE_WAITING_FRAME;
        gmapsDirectStateSessionGeneration = sessionGeneration;
        boolean hudOwner = isHudOutputOwner(ownerPackage);
        if (!manualTbtActive) {
            tbtPublisher.beginRoute(ownerPackage, sessionGeneration,
                    shouldRequestDashboardForDirectRouteForTest(hudOwner,
                            HudPrefs.isSwitchToTbtOnHudStartEnabled(context)), hudOwner,
                    "gmaps-navigation-started:" + safeReason(reason));
        } else {
            tbtPublisher.recordDeferredLifecycle(
                    ownerPackage, sessionGeneration, "start",
                    "gmaps-navigation-started:" + safeReason(reason));
        }
        if (hudOwner) {
            hudOutput.selectNavigationSource(
                    HudOutputCoordinator.Source.DIRECT,
                    "gmaps-navigation-started:" + safeReason(reason),
                    ownerPackage, sessionGeneration);
        }
        if (hudOwner) scheduleGMapsDirectTimeout(sessionGeneration);
        log("gmaps direct navigation started reason=" + safeReason(reason));
    }

    private void onGMapsDirectFrame(String ownerPackage, long sessionGeneration,
            DirectTbtFrame frame, String reason,
            GMapsDirectChannel.BitmapSelection bitmapSelection,
            GMapsTimingDiagnostics.Frame timing) {
        if (!isCurrentGMapsDirectCallback(ownerPackage, sessionGeneration)
                || gmapsDirectRouteEnded || frame == null) {
            return;
        }
        if (!frame.hasGuidance()) {
            latestGMapsDirectFrame = frame;
            latestGMapsDirectFrameSessionGeneration = sessionGeneration;
            latestGMapsBitmapSelection = null;
            publishGuidanceIndependentFrame(ownerPackage, sessionGeneration,
                    frame, reason, SystemClock.elapsedRealtime());
            return;
        }
        long callbackEntryElapsedMs = SystemClock.elapsedRealtime();
        long tbtDispatchElapsedMs = -1L;
        long hudDispatchElapsedMs = -1L;
        boolean tbtDispatched = false;
        boolean hudDispatched = false;
        gmapsDirectTimeoutSessionGeneration = sessionGeneration;
        long now = SystemClock.elapsedRealtime();
        gmapsDirectFrameReceived = true;
        gmapsDirectHandshakeAvailable = true;
        gmapsDirectTimedOut = false;
        gmapsDirectState = GMapsDirectState.ACTIVE_FRAME;
        gmapsDirectStateSessionGeneration = sessionGeneration;
        latestGMapsDirectFrame = frame;
        latestGMapsDirectFrameReason = safeReason(reason);
        latestGMapsDirectFrameSessionGeneration = sessionGeneration;
        latestGMapsBitmapSelection = bitmapSelection;
        cancelGMapsDirectTimeout();
        NavRouteStateStore.get(context).updateFromVisualRouteEvidence(
                GMapsDirectChannel.PACKAGE_NAME, "gmaps_direct", safeReason(reason), now);
        DirectTbtFrame outputFrame = applySpeedLimitOverlay(
                ownerPackage, frame, now);
        int sourceDistanceMeters = outputFrame.getDistanceMeters();
        outputFrame = effectiveDirectFrame(outputFrame);
        long receivedWallClockMs = System.currentTimeMillis();
        DirectTbtFrame semanticFrame = effectiveMetricFrame(
                outputFrame, receivedWallClockMs);
        boolean firstRouteEvidence = gmapsTbtRouteStartedAtMs <= 0L;
        if (firstRouteEvidence) gmapsTbtRouteStartedAtMs = now;
        advanceTbtLifecycleForFirstFrame();
        boolean hudOwner = isHudOutputOwner(ownerPackage);
        boolean semanticTbt = shouldDispatchSemanticTbtForDirectReason(reason);
        if (hudOwner && semanticTbt) VehicleRouteRuntime.onFrame(ownerPackage, frame);
        if (semanticTbt) {
            if (!manualTbtActive && shouldClaimTbtOwnerForFrameForTest(
                    tbtPublisher.isRouteActive(),
                    ownerPackage.equals(tbtPublisher.ownerPackage()),
                    hudOwner, firstRouteEvidence,
                    isHudOutputOwner(tbtPublisher.ownerPackage()))) {
                String frameReason = "gmaps-frame:" + safeReason(reason);
                if (!tbtPublisher.replaceDirectRoute(
                        tbtPublisher.ownerPackage(), tbtPublisher.ownerGeneration(),
                        ownerPackage, sessionGeneration,
                        shouldRequestDashboardForDirectRouteForTest(hudOwner,
                                HudPrefs.isSwitchToTbtOnHudStartEnabled(context)),
                        hudOwner, frameReason, semanticFrame, null)) {
                    tbtPublisher.beginRoute(ownerPackage, sessionGeneration,
                            shouldRequestDashboardForDirectRouteForTest(hudOwner,
                                    HudPrefs.isSwitchToTbtOnHudStartEnabled(context)), hudOwner,
                            frameReason);
                }
            }
            if (!manualTbtActive) {
                tbtPublisher.updateOwnerHudPriority(
                        ownerPackage, sessionGeneration, hudOwner);
                tbtPublisher.publishFrame(
                        ownerPackage, sessionGeneration, semanticFrame,
                        "gmaps-frame:" + safeReason(reason));
                tbtDispatched = true;
                tbtDispatchElapsedMs = SystemClock.elapsedRealtime();
            } else {
                tbtPublisher.recordDeferredFrame(
                        ownerPackage, sessionGeneration, semanticFrame,
                        "gmaps-frame:" + safeReason(reason));
            }
        } else {
            log("gmaps visual-only frame reason=" + safeReason(reason));
        }
        logGMapsDirectFrame(frame, outputFrame, sourceDistanceMeters,
                reason, now, receivedWallClockMs);
        if (!isHudOutputOwner(ownerPackage)) {
            logGMapsDirectTiming(timing, callbackEntryElapsedMs,
                    tbtDispatchElapsedMs, hudDispatchElapsedMs,
                    tbtDispatched, hudDispatched);
            log("gmaps source=tbt-only reason=" + safeReason(reason));
            return;
        }
        hudOutput.publishDirect(
                outputFrame, reason, now, bitmapSelection, this::logGMapsDirectChannelEvent,
                ownerPackage, sessionGeneration, frame.getRoadText());
        hudDispatched = true;
        hudDispatchElapsedMs = SystemClock.elapsedRealtime();
        hudOutput.selectNavigationSource(
                HudOutputCoordinator.Source.DIRECT,
                "gmaps-direct-frame:" + safeReason(reason),
                ownerPackage, sessionGeneration);
        scheduleGMapsDirectTimeout(sessionGeneration);
        logGMapsDirectTiming(timing, callbackEntryElapsedMs,
                tbtDispatchElapsedMs, hudDispatchElapsedMs,
                tbtDispatched, hudDispatched);
        log("gmaps source=direct reason=" + safeReason(reason));
    }

    private void logGMapsDirectTiming(GMapsTimingDiagnostics.Frame timing,
            long callbackEntryElapsedMs, long tbtDispatchElapsedMs,
            long hudDispatchElapsedMs, boolean tbtDispatched,
            boolean hudDispatched) {
        if (timing == null || !timing.shouldLog(
                HudPrefs.isDetailedDebugArtifactsEnabled(context),
                callbackEntryElapsedMs, tbtDispatchElapsedMs,
                hudDispatchElapsedMs)) {
            return;
        }
        logGMapsDirectChannelEvent("timing " + timing.dispatchLine(
                callbackEntryElapsedMs, tbtDispatchElapsedMs,
                hudDispatchElapsedMs, tbtDispatched, hudDispatched));
    }

    private void logGMapsDirectFrame(DirectTbtFrame rawFrame, DirectTbtFrame frame,
            int sourceDistanceMeters, String reason, long receivedAtMs,
            long receivedWallClockMs) {
        if (!HudPrefs.isDetailedDebugArtifactsEnabled(context)) {
            logDirectFrameHealth(true, frame, reason);
            return;
        }
        DirectTbtPayload.Prepared prepared = DirectTbtPayload.describe(
                frame, DirectTbtPayload.Options.from(context), receivedWallClockMs);
        String raw = "reason=" + safeReason(reason)
                + " receivedAtElapsedMs=" + receivedAtMs
                + " receivedAtWallMs=" + receivedWallClockMs
                + " rawType=" + frame.getRawManeuverType()
                + " amap=" + frame.getAmapManeuver()
                + " byd=" + frame.getBydManeuver()
                + " distanceM=" + sourceDistanceMeters
                + " textMode=" + HudPrefs.transliterationMode(context)
                + " rawRoad=\"" + normalizeString(rawFrame.getRoadText()) + "\""
                + " rawCue=\"" + normalizeString(rawFrame.getCueText()) + "\""
                + " sentRoad=\"" + normalizeString(frame.getRoadText()) + "\""
                + " sentCue=\"" + normalizeString(frame.getCueText()) + "\""
                + " maneuverBytes=" + frame.getManeuverPng().length
                + " laneCount=" + frame.getLanes().size()
                + " laneDirections=\"" + laneDirections(frame) + "\""
                + " laneBytes=" + frame.getLanePng().length
                + " speedLimit=" + frame.getSpeedLimit().getDisplayValue()
                + " speedLimitKph=" + frame.getSpeedLimit().getKph()
                + " speedUnit=\"" + frame.getSpeedLimit().getUnit() + "\""
                + " hudManeuver=" + prepared.maneuverMode()
                + " hudNative=" + prepared.nativeManeuver()
                + " hudDistanceM=" + prepared.distanceMeters()
                + " hudText=\"" + normalizeString(prepared.displayText()) + "\""
                + " hudEtaMetrics=\"" + normalizeString(prepared.etaDiagnostics()) + "\""
                + " hudLaneCount=" + prepared.laneCount()
                + " hudDiagnostics=semantic-plan";
        DirectSessionLog session = gmapsDirectSession;
        NavCaptureStore.directRawEvent(context, session, "gmaps_direct",
                GMapsDirectChannel.PACKAGE_NAME, raw, receivedAtMs, receivedWallClockMs);
    }

    private void onDirectSpeedLimitEvent(String ownerPackage, int displayValue,
            int kph, String unit, long eventElapsedMs) {
        onDirectSpeedLimitEvent(
                ownerPackage, displayValue, kph, unit, eventElapsedMs, 0L, 0);
    }

    private void onDirectSpeedLimitEvent(String ownerPackage, int displayValue,
            int kph, String unit, long eventElapsedMs,
            long bridgeGeneration, int bridgeCapabilities) {
        boolean changed = DirectSpeedLimitStore.update(
                ownerPackage, displayValue, kph, unit, eventElapsedMs);
        if (WAZE_PACKAGE.equals(ownerPackage)) {
            updateWazeSpeedLimitExpiry(
                    displayValue, eventElapsedMs, bridgeGeneration, bridgeCapabilities);
        }
        DirectTbtFrame.SpeedLimit speed = DirectSpeedLimitStore.snapshot(ownerPackage);
        String line = "speed_limit owner=" + normalizeString(ownerPackage)
                + " value=" + speed.getDisplayValue()
                + " kph=" + speed.getKph()
                + " unit=" + speed.getUnit()
                + " changed=" + changed
                + " bridgeGeneration=" + bridgeGeneration
                + " bridgeCapabilities=" + bridgeCapabilities
                + " sourceElapsedMs=" + eventElapsedMs
                + " latencyMs=" + Math.max(
                0L, SystemClock.elapsedRealtime() - eventElapsedMs);
        if (WAZE_PACKAGE.equals(ownerPackage)) eventWazeDirectSession("speed_limit", line);
        else eventGMapsDirectSession("speed_limit", line);
        Log.i(TAG, line);
        if (changed) republishLatestDirectFrame(ownerPackage, "speed-limit-event");
    }

    private void updateWazeSpeedLimitExpiry(int displayValue, long eventElapsedMs,
            long bridgeGeneration, int bridgeCapabilities) {
        if (!shouldArmWazeSpeedLimitExpiry(displayValue, bridgeCapabilities)) {
            cancelWazeSpeedLimitExpiry();
            return;
        }
        handler.removeCallbacks(wazeSpeedLimitExpiry);
        wazeSpeedLimitBridgeGeneration = bridgeGeneration;
        wazeSpeedLimitEventElapsedMs = eventElapsedMs;
        wazeSpeedLimitExpiryAtMs = SystemClock.elapsedRealtime()
                + WAZE_SPEED_LIMIT_EXPIRY_MS;
        handler.postDelayed(wazeSpeedLimitExpiry, WAZE_SPEED_LIMIT_EXPIRY_MS);
    }

    static boolean shouldArmWazeSpeedLimitExpiry(
            int displayValue, int bridgeCapabilities) {
        return displayValue > 0
                && (bridgeCapabilities & WAZE_CAP_SPEED_LIMIT_HEARTBEAT) != 0;
    }

    private void cancelWazeSpeedLimitExpiry() {
        handler.removeCallbacks(wazeSpeedLimitExpiry);
        wazeSpeedLimitExpiryAtMs = 0L;
        wazeSpeedLimitBridgeGeneration = 0L;
        wazeSpeedLimitEventElapsedMs = 0L;
    }

    private void onWazeSpeedLimitExpiry() {
        long now = SystemClock.elapsedRealtime();
        if (wazeSpeedLimitExpiryAtMs <= 0L) return;
        if (now < wazeSpeedLimitExpiryAtMs) {
            handler.postDelayed(wazeSpeedLimitExpiry, wazeSpeedLimitExpiryAtMs - now);
            return;
        }
        long bridgeGeneration = wazeSpeedLimitBridgeGeneration;
        long eventElapsedMs = wazeSpeedLimitEventElapsedMs;
        cancelWazeSpeedLimitExpiry();
        DirectSpeedLimitStore.clear(WAZE_PACKAGE);
        if (WAZE_PACKAGE.equals(speedOverlayOwner)) resetSpeedOverlayState();
        republishLatestDirectFrame(WAZE_PACKAGE, "speed-limit-heartbeat-expired");
        log("waze speed limit heartbeat expired bridgeGeneration=" + bridgeGeneration
                + " eventElapsedMs=" + eventElapsedMs);
    }

    private DirectTbtFrame applySpeedLimitOverlay(
            String ownerPackage, DirectTbtFrame frame, long now) {
        if (frame == null) return null;
        String owner = normalizeString(ownerPackage);
        DirectTbtFrame.SpeedLimit speed = DirectSpeedLimitStore.snapshot(owner);
        DirectTbtPayload.Options options = NativeSpeedLimitController.outputOptions(context, owner);
        if (options.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE_HUD) {
            resetSpeedOverlayState();
            speedOverlayOwner = owner;
            speedOverlayDisplayValue = speed.getDisplayValue();
            speedOverlayKph = speed.getKph();
            speedOverlayUnit = speed.getUnit();
            return frame.withSpeedLimit(speed);
        }
        if (!owner.equals(speedOverlayOwner)) {
            resetSpeedOverlayState();
            speedOverlayOwner = owner;
        }
        boolean changed = speedOverlayDisplayValue != speed.getDisplayValue()
                || speedOverlayKph != speed.getKph()
                || !speedOverlayUnit.equals(speed.getUnit());
        speedOverlayDisplayValue = speed.getDisplayValue();
        speedOverlayKph = speed.getKph();
        speedOverlayUnit = speed.getUnit();
        // Native output uses the configured bitmap fallback only after readback failure.
        if (!speed.isActive() || options.speedLimitMode == HudPrefs.SPEED_LIMIT_OFF
                || options.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE) {
            cancelSpeedOverlayTimeout();
            speedOverlayVisible = false;
            speedOverlayPlacement = DirectTbtPayload.SPEED_PLACEMENT_NONE;
            speedOverlayOccupied = false;
            return frame.withSpeedLimit(DirectTbtFrame.SpeedLimit.inactive());
        }

        DirectTbtFrame candidate = frame.withSpeedLimit(speed);
        int placement = DirectTbtPayload.speedPlacement(candidate, options);
        boolean occupied = DirectTbtPayload.speedOverlaysOccupiedField(candidate, options);
        boolean transition = placement != speedOverlayPlacement
                || occupied != speedOverlayOccupied;
        speedOverlayPlacement = placement;
        speedOverlayOccupied = occupied;
        if (placement == DirectTbtPayload.SPEED_PLACEMENT_NONE) {
            cancelSpeedOverlayTimeout();
            speedOverlayVisible = false;
        } else if (!occupied) {
            cancelSpeedOverlayTimeout();
            speedOverlayVisible = true;
        } else if (changed || transition) {
            speedOverlayVisible = true;
            speedOverlayHideAtMs = now + options.speedLimitOverlaySeconds * 1000L;
            scheduleSpeedOverlayTimeout(now);
        } else if (speedOverlayHideAtMs > 0L && now >= speedOverlayHideAtMs) {
            cancelSpeedOverlayTimeout();
            speedOverlayVisible = false;
        }
        return frame.withSpeedLimit(speedOverlayVisible
                ? speed : DirectTbtFrame.SpeedLimit.inactive());
    }

    private void scheduleSpeedOverlayTimeout(long now) {
        handler.removeCallbacks(speedOverlayTimeout);
        handler.postDelayed(
                speedOverlayTimeout, Math.max(1L, speedOverlayHideAtMs - now));
    }

    private void cancelSpeedOverlayTimeout() {
        handler.removeCallbacks(speedOverlayTimeout);
        speedOverlayHideAtMs = 0L;
    }

    private void onSpeedOverlayTimeout() {
        long now = SystemClock.elapsedRealtime();
        if (speedOverlayHideAtMs <= 0L) return;
        if (now < speedOverlayHideAtMs) {
            scheduleSpeedOverlayTimeout(now);
            return;
        }
        speedOverlayHideAtMs = 0L;
        speedOverlayVisible = false;
        republishLatestDirectFrame(speedOverlayOwner, "speed-limit-timeout");
    }

    private void republishLatestDirectFrame(String ownerPackage, String reason) {
        if (WAZE_PACKAGE.equals(ownerPackage)) {
            boolean fromSurface = wazeSurfaceSourceSelected;
            DirectTbtFrame frame = fromSurface
                    ? latestWazeSurfaceFrame : latestWazeClusterFrame;
            frame = currentWazeGuidanceFrame(frame, fromSurface);
            int generation = fromSurface
                    ? latestWazeSurfaceFrameSessionGeneration
                    : latestWazeClusterFrameSessionGeneration;
            boolean current = fromSurface
                    ? isCurrentWazeSurfaceFrame(frame, generation)
                    : isCurrentWazeClusterFrame(frame, generation);
            if (current) {
                enqueueLatestWazeDirectFrame(
                        ownerPackage, generation,
                        fromSurface
                                ? withRetainedWazeClusterAlert(frame) : frame,
                        reason, fromSurface);
            }
            return;
        }
        if (GMapsDirectChannel.PACKAGE_NAME.equals(ownerPackage)
                && latestGMapsDirectFrame != null) {
            onGMapsDirectFrame(
                    ownerPackage, latestGMapsDirectFrameSessionGeneration,
                    latestGMapsDirectFrame, reason, latestGMapsBitmapSelection, null);
        }
    }

    private void publishGuidanceIndependentFrame(String ownerPackage, long sessionGeneration,
            DirectTbtFrame frame, String reason, long nowMs) {
        DirectTbtFrame output = effectiveDirectFrame(applySpeedLimitOverlay(
                ownerPackage, frame.withoutGuidance(), nowMs));
        if (!manualTbtActive) {
            tbtPublisher.publishFrame(ownerPackage, sessionGeneration,
                    effectiveMetricFrame(output, System.currentTimeMillis()), reason);
        }
        if (isHudOutputOwner(ownerPackage)) {
            hudOutput.publishDirect(output, reason, nowMs,
                    ownerPackage, sessionGeneration, "");
        }
    }

    private DirectTbtFrame effectiveDirectFrame(DirectTbtFrame frame) {
        DirectTbtFrame effective = HudDisplayPolicy.applyActiveFrame(
                frame, HudPrefs.isSmallDistanceClampEnabled(context));
        return HudTextTransliterator.transformFrame(
                effective, HudPrefs.transliterationMode(context));
    }

    static DirectTbtFrame effectiveMetricFrame(
            DirectTbtFrame frame, long nowWallTimeMs) {
        if (frame == null) return null;
        return frame.withTripMetrics(HudEtaResolver.resolve(
                frame.getTripMetrics(), nowWallTimeMs).effectiveMetrics());
    }

    private String remainingTbtOwner(String endedPackage) {
        if (!isRuntimeEnabled()) return "";
        String ended = normalizePackage(endedPackage);
        boolean wazeAvailable = !WAZE_PACKAGE.equals(ended)
                && wazeDirectNavigating
                && !wazeDirectRouteEnded
                && !wazeDirectRouteTerminalFence
                && wazeDirectChannel.isActive();
        boolean gmapsAvailable = !GMapsDirectChannel.PACKAGE_NAME.equals(ended)
                && !gmapsDirectRouteEnded
                && gmapsDirectChannel.isRunning()
                && gmapsDirectChannel.isNavigating();
        long wazeStartedAt = WAZE_PACKAGE.equals(ended) ? Long.MIN_VALUE
                : wazeTbtRouteStartedAtMs;
        long gmapsStartedAt = GMapsDirectChannel.PACKAGE_NAME.equals(ended) ? Long.MIN_VALUE
                : gmapsTbtRouteStartedAtMs;
        return selectRemainingTbtOwnerForTest(
                ended, wazeAvailable, gmapsAvailable, activePackage,
                wazeStartedAt, gmapsStartedAt);
    }

    private boolean selectRemainingTbtRoute(String endedPackage, String reason) {
        String ended = normalizePackage(endedPackage);
        String next = remainingTbtOwner(ended);
        if (next.isEmpty()) return false;
        DirectTbtFrame wazeFrame = latestRestorableWazeFrame();
        boolean handoff = tbtPublisher.isRouteActive()
                && ended.equals(normalizePackage(tbtPublisher.ownerPackage()));
        if (WAZE_PACKAGE.equals(next)) {
            int generation = wazeDirectChannel.sessionGeneration();
            boolean hudOwner = isHudOutputOwner(next);
            String restoreReason = "restore:" + safeReason(reason);
            DirectTbtFrame outputFrame = wazeFrame == null ? null
                    : effectiveDirectFrame(applySpeedLimitOverlay(
                            next, wazeFrame, SystemClock.elapsedRealtime()));
            outputFrame = effectiveMetricFrame(outputFrame, System.currentTimeMillis());
            if (handoff && tbtPublisher.replaceDirectRoute(
                    tbtPublisher.ownerPackage(), tbtPublisher.ownerGeneration(),
                    next, generation, false, hudOwner, restoreReason, outputFrame, null)) {
                advanceTbtLifecycleToken();
                log("tbt owner handed off package=" + next
                        + " reason=" + safeReason(reason));
                return true;
            }
            tbtPublisher.beginRoute(next, generation, false, hudOwner, restoreReason);
            if (outputFrame != null) tbtPublisher.publishFrame(
                    next, generation, outputFrame, restoreReason);
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(next)) {
            long generation = gmapsDirectChannel.sessionGeneration();
            boolean hudOwner = isHudOutputOwner(next);
            String restoreReason = "restore:" + safeReason(reason);
            DirectTbtFrame outputFrame = latestGMapsDirectFrame != null
                    && latestGMapsDirectFrameSessionGeneration == generation
                    ? effectiveDirectFrame(applySpeedLimitOverlay(
                            next, latestGMapsDirectFrame,
                            SystemClock.elapsedRealtime())) : null;
            outputFrame = effectiveMetricFrame(outputFrame, System.currentTimeMillis());
            if (handoff && tbtPublisher.replaceDirectRoute(
                    tbtPublisher.ownerPackage(), tbtPublisher.ownerGeneration(),
                    next, generation, false, hudOwner, restoreReason, outputFrame, null)) {
                advanceTbtLifecycleToken();
                log("tbt owner handed off package=" + next
                        + " reason=" + safeReason(reason));
                return true;
            }
            tbtPublisher.beginRoute(next, generation, false, hudOwner, restoreReason);
            if (outputFrame != null) tbtPublisher.publishFrame(
                    next, generation, outputFrame, restoreReason);
        }
        advanceTbtLifecycleToken();
        log("tbt owner resumed package=" + next + " reason=" + safeReason(reason));
        return true;
    }

    private boolean handoffOrEndDirectRoute(
            String ownerPackage, long generation, String reason,
            boolean allowHandoff) {
        boolean handedOff = allowHandoff
                && selectRemainingTbtRoute(ownerPackage, reason);
        if (!handedOff) {
            tbtPublisher.endRoute(ownerPackage, generation, reason);
        }
        return handedOff;
    }

    private DirectTbtFrame latestRestorableWazeFrame() {
        DirectTbtFrame surfaceFrame = currentWazeGuidanceFrame(
                latestWazeSurfaceFrame, true);
        DirectTbtFrame clusterFrame = currentWazeGuidanceFrame(
                latestWazeClusterFrame, false);
        return selectWazeRestoreFrameForTest(
                wazeSurfaceSourceSelected,
                surfaceFrame,
                latestWazeSurfaceFrameSessionGeneration
                        == wazeSurfaceDirectChannel.sessionGeneration()
                        && isCurrentWazeSurfaceFrame(
                        surfaceFrame,
                        latestWazeSurfaceFrameSessionGeneration),
                clusterFrame,
                latestWazeClusterFrameSessionGeneration
                        == wazeDirectChannel.sessionGeneration()
                        && isCurrentWazeClusterFrame(
                        clusterFrame,
                        latestWazeClusterFrameSessionGeneration));
    }

    static DirectTbtFrame selectWazeRestoreFrameForTest(
            boolean surfaceActive, DirectTbtFrame surfaceFrame, boolean surfaceCurrent,
            DirectTbtFrame clusterFrame, boolean clusterCurrent) {
        if (surfaceActive && surfaceCurrent && surfaceFrame != null) return surfaceFrame;
        return clusterCurrent ? clusterFrame : null;
    }

    static String selectRemainingTbtOwnerForTest(
            String endedPackage, boolean wazeAvailable, boolean gmapsAvailable,
            String hudOwnerPackage, long wazeStartedAtMs, long gmapsStartedAtMs) {
        String ended = normalizePackage(endedPackage);
        String hud = normalizePackage(hudOwnerPackage);
        if (WAZE_PACKAGE.equals(hud) && wazeAvailable && !WAZE_PACKAGE.equals(ended)) {
            return WAZE_PACKAGE;
        }
        if (GMapsDirectChannel.PACKAGE_NAME.equals(hud)
                && gmapsAvailable && !GMapsDirectChannel.PACKAGE_NAME.equals(ended)) {
            return GMapsDirectChannel.PACKAGE_NAME;
        }
        if (wazeAvailable && gmapsAvailable) {
            return gmapsStartedAtMs > wazeStartedAtMs
                    ? GMapsDirectChannel.PACKAGE_NAME : WAZE_PACKAGE;
        }
        if (wazeAvailable && !WAZE_PACKAGE.equals(ended)) return WAZE_PACKAGE;
        if (gmapsAvailable && !GMapsDirectChannel.PACKAGE_NAME.equals(ended)) {
            return GMapsDirectChannel.PACKAGE_NAME;
        }
        return "";
    }

    private void clearDirectSpeedLimit(String ownerPackage) {
        DirectSpeedLimitStore.clear(ownerPackage);
        if (WAZE_PACKAGE.equals(ownerPackage)) cancelWazeSpeedLimitExpiry();
        if (normalizeString(ownerPackage).equals(speedOverlayOwner)) {
            resetSpeedOverlayState();
        }
    }

    private void resetSpeedOverlayState() {
        cancelSpeedOverlayTimeout();
        speedOverlayOwner = "";
        speedOverlayDisplayValue = 0;
        speedOverlayKph = 0;
        speedOverlayUnit = "";
        speedOverlayVisible = false;
        speedOverlayPlacement = DirectTbtPayload.SPEED_PLACEMENT_NONE;
        speedOverlayOccupied = false;
    }

    private void logGMapsDirectChannelEvent(String message) {
        String normalized = normalizeString(message);
        String line = "gmaps_direct " + normalized;
        eventGMapsDirectSession("channel", normalized);
        Log.i(TAG, line);
        AppEventLogger.event(context, "nav_live " + line);
    }

    private void onGMapsDirectNavigationEnded(String ownerPackage,
            long routeGeneration, long callbackGeneration,
            String reason, long detectedAtMs) {
        if (!acceptsGMapsTeardownForTest(
                isCurrentGMapsDirectCallback(ownerPackage, callbackGeneration),
                routeGeneration, callbackGeneration)) return;
        tbtPublisher.releaseHudPriority(ownerPackage, routeGeneration, false, "navigation-ended");
        invalidateManeuverLight(ownerPackage);
        NavigatorRouteReceiver.sourceEnded(ownerPackage, "gmaps-ended:" + reason);
        if (manualTbtActive) {
            tbtPublisher.recordDeferredLifecycle(
                    ownerPackage, callbackGeneration, "end",
                    "gmaps-navigation-ended:" + safeReason(reason));
        }
        boolean hudOwner = isHudOutputOwner(GMapsDirectChannel.OWNER_PACKAGE);
        boolean lifecycleOwnsClear = (sourceSwitchInProgress || stopInProgress)
                && GMapsDirectChannel.PACKAGE_NAME.equals(activePackage);
        if (!lifecycleOwnsClear) advanceTbtLifecycleToken();
        Runnable finishTbt = () -> handler.post(() -> {
            if (!gmapsDirectRouteEnded) return;
            handoffOrEndDirectRoute(
                    ownerPackage, routeGeneration,
                    "navigation-ended:" + safeReason(reason), true);
            if (!tbtPublisher.isRouteActive()) {
                confirmTbtTeardown(GMapsDirectChannel.PACKAGE_NAME, tbtLifecycleToken);
            }
        });
        if (lifecycleOwnsClear) {
            log("gmaps route end deferred to lifecycle clear");
        } else if (hudOwner) {
            hudOutput.endNavigationOutput(
                    ownerPackage, routeGeneration,
                    "gmaps-direct-ended:" + safeReason(reason), detectedAtMs,
                    finishTbt);
        } else {
            finishTbt.run();
        }
        clearDirectSpeedLimit(GMapsDirectChannel.PACKAGE_NAME);
        cancelGMapsDirectTimeout();
        gmapsDirectFrameReceived = false;
        gmapsDirectState = GMapsDirectState.QUIESCENT;
        gmapsDirectStateSessionGeneration = callbackGeneration;
        gmapsDirectRouteEnded = true;
        gmapsTbtRouteStartedAtMs = 0L;
        NavRouteStateStore.get(context).markRouteEnded(
                GMapsDirectChannel.PACKAGE_NAME,
                "gmaps-direct-ended:" + safeReason(reason),
                detectedAtMs);
        log("gmaps direct navigation ended main_handoff_ms="
                + Math.max(0L, SystemClock.elapsedRealtime() - detectedAtMs)
                + " reason=" + safeReason(reason));
    }

    private void scheduleGMapsDirectTimeout(long sessionGeneration) {
        handler.removeCallbacks(gmapsDirectTimeout);
        if (!acceptsGMapsTimeoutForTest(
                active,
                activePackage,
                gmapsDirectRouteEnded,
                gmapsDirectTimedOut,
                gmapsDirectState == GMapsDirectState.QUIESCENT,
                gmapsDirectChannel.isRunning(),
                gmapsDirectChannel.sessionGeneration(),
                sessionGeneration)) {
            gmapsDirectTimeoutScheduled = false;
            return;
        }
        gmapsDirectTimeoutScheduled = true;
        gmapsDirectTimeoutSessionGeneration = sessionGeneration;
        handler.postDelayed(gmapsDirectTimeout, GMAPS_DIRECT_TIMEOUT_MS);
    }

    private void cancelGMapsDirectTimeout() {
        handler.removeCallbacks(gmapsDirectTimeout);
        gmapsDirectTimeoutScheduled = false;
        gmapsDirectTimeoutSessionGeneration = 0L;
    }

    private void resetGMapsDirectSessionState() {
        cancelGMapsDirectTimeout();
        gmapsDirectHandshakeAvailable = false;
        gmapsDirectFrameReceived = false;
        gmapsDirectTimedOut = false;
        gmapsDirectRouteEnded = false;
        gmapsDirectState = GMapsDirectState.UNKNOWN;
        gmapsDirectStateSessionGeneration = -1L;
        gmapsDirectStateProducerEpoch = -1L;
        gmapsDirectStateRouteGeneration = -1L;
        gmapsTbtRouteStartedAtMs = 0L;
        latestGMapsDirectFrame = null;
        latestGMapsDirectFrameReason = "";
        latestGMapsDirectFrameSessionGeneration = 0L;
        latestGMapsBitmapSelection = null;
    }

    static boolean acceptsGMapsChannelStartForTest(
            boolean active, String activePackage, String ownerPackage,
            boolean hudOwner, boolean running,
            long currentGeneration, long callbackGeneration) {
        return active
                && GMapsDirectChannel.PACKAGE_NAME.equals(normalizePackage(activePackage))
                && GMapsDirectChannel.OWNER_PACKAGE.equals(normalizePackage(ownerPackage))
                && hudOwner
                && running
                && currentGeneration == callbackGeneration;
    }

    static boolean acceptsGMapsTimeoutForTest(
            boolean active, String activePackage, boolean routeEnded,
            boolean timedOut, boolean quiescent, boolean running,
            long currentGeneration, long timeoutGeneration) {
        return active
                && GMapsDirectChannel.PACKAGE_NAME.equals(normalizePackage(activePackage))
                && !routeEnded
                && !timedOut
                && !quiescent
                && running
                && currentGeneration == timeoutGeneration;
    }

    static boolean shouldClearGMapsSpeedLimitOnDirectStart(String reason) {
        return "start".equals(reason) || "frame-missed-start".equals(reason);
    }

    private void eventGMapsDirectSession(String event, String detail) {
        DirectSessionLog session = gmapsDirectSession;
        if (session != null) session.event(event, normalizeString(detail));
    }

    private void ensureGMapsDirectSession(String reason) {
        if (gmapsDirectSession == null) {
            gmapsDirectSession = DirectSessionLog.start(
                    context, NavigationLogStorage.GMAPS_DIRECT_DIR, reason);
        }
    }

    private void endGMapsDirectSession(String reason) {
        DirectSessionLog session = gmapsDirectSession;
        gmapsDirectSession = null;
        if (session != null) session.end(safeReason(reason));
    }

    private static String laneDirections(DirectTbtFrame frame) {
        if (frame == null || frame.getLanes().isEmpty()) return "";
        StringBuilder value = new StringBuilder();
        int count = Math.min(8, frame.getLanes().size());
        for (int index = 0; index < count; index++) {
            DirectTbtFrame.Lane lane = frame.getLanes().get(index);
            if (index > 0) value.append('|');
            String raw = normalizeString(lane.getRawDirections());
            if (raw.length() > 32) raw = raw.substring(0, 32);
            value.append(lane.getAmapCode())
                    .append(',').append(lane.getAmapRecommendationCode())
                    .append(':').append(raw);
        }
        if (frame.getLanes().size() > count) value.append("|...");
        return value.toString();
    }

    private void onWazeDirectNavigationEnded(String ownerPackage, int routeGeneration,
            int callbackGeneration, String reason, long detectedAtMs) {
        if (!isCurrentWazeDirectCallback(ownerPackage, callbackGeneration)
                || !acceptsWazeTeardownForTest(routeGeneration, callbackGeneration)) {
            return;
        }
        boolean bridgeSupported = isWazeBridgeSupportedCached();
        WazeRouteLifecycleStore.RecordResult terminal = bridgeSupported
                ? WazeRouteLifecycleStore.recordLocalTerminal(context, detectedAtMs)
                : null;
        if (terminal != null && !terminal.accepted && terminal.snapshot.active) {
            log("waze route lifecycle stale terminal ignored reason=" + terminal.reason
                    + " detectedAtMs=" + detectedAtMs
                    + " storedAtMs=" + terminal.snapshot.eventElapsedMs);
            return;
        }
        if (bridgeSupported && wazeDirectRouteEnded && !wazeDirectChannel.isActive()) {
            log("waze direct terminal ignored; already applied reason=" + safeReason(reason));
            return;
        }
        tbtPublisher.releaseHudPriority(ownerPackage, routeGeneration, false, "navigation-ended");
        invalidateManeuverLight(ownerPackage);
        NavigatorRouteReceiver.sourceEnded(ownerPackage, "waze-ended:" + reason);
        WazeStartAdmission.PROCESS.invalidate();
        wazeDirectRouteTerminalFence = true;
        if (terminal != null && terminal.snapshot != null
                && terminal.snapshot.bridgeGeneration
                > wazeDirectTerminalBridgeGeneration) {
            wazeDirectTerminalBridgeGeneration = terminal.snapshot.bridgeGeneration;
        }
        wazeDirectChannel.noteRouteTerminalGeneration(
                "direct-navigation-ended:" + safeReason(reason),
                wazeDirectTerminalBridgeGeneration);
        wazeSurfaceDirectChannel.noteRouteTerminalGeneration(
                "direct-navigation-ended:" + safeReason(reason),
                wazeDirectTerminalBridgeGeneration);
        if (manualTbtActive) {
            tbtPublisher.recordDeferredLifecycle(
                    ownerPackage, callbackGeneration, "end",
                    "waze-navigation-ended:" + safeReason(reason));
        }
        log("waze direct navigation ended main_handoff_ms="
                + Math.max(0L, SystemClock.elapsedRealtime() - detectedAtMs)
                + " reason=" + safeReason(reason));
        boolean hudOwner = isHudOutputOwner(ownerPackage);
        boolean lifecycleOwnsClear = (sourceSwitchInProgress || stopInProgress)
                && ownerPackage.equals(activePackage);
        if (!lifecycleOwnsClear) advanceTbtLifecycleToken();
        Runnable finishTbt = () -> handler.post(() -> {
            if (!wazeDirectRouteEnded) return;
            handoffOrEndDirectRoute(
                    ownerPackage, routeGeneration,
                    "navigation-ended:" + safeReason(reason), true);
            if (!tbtPublisher.isRouteActive()) {
                confirmTbtTeardown(WAZE_PACKAGE, tbtLifecycleToken);
            }
        });
        if (lifecycleOwnsClear) {
            log("waze route end deferred to lifecycle clear");
        } else if (hudOwner) {
            hudOutput.endNavigationOutput(
                    ownerPackage, routeGeneration,
                    "waze-direct-ended:" + safeReason(reason), detectedAtMs,
                    finishTbt);
        } else {
            finishTbt.run();
        }
        clearDirectSpeedLimit(WAZE_PACKAGE);
        closeWazeSurface("navigation-ended:" + safeReason(reason));
        wazeSurfaceDirectChannel.stop("route-terminal:" + safeReason(reason));
        cancelWazeDirectColdTimeout();
        wazeDirectNavigating = false;
        wazeDirectFrameReceived = false;
        wazeDirectRouteEnded = true;
        wazeTbtRouteStartedAtMs = 0L;
        wazeRouteGeneration++;
        refreshActiveWazeMapSourceMode();
        long now = SystemClock.elapsedRealtime();
        NavRouteStateStore.get(context).markRouteEnded(
                WAZE_PACKAGE, "direct-navigation-ended", now);
        WazeRouteTracker.get(context).onRouteEnded("direct-navigation-ended", now);
        if (bridgeSupported) {
            if (!terminal.accepted && !terminal.snapshot.active) {
                log("waze route lifecycle terminal already recorded reason="
                        + terminal.reason);
            } else {
                log("waze route lifecycle terminal persisted=" + terminal.accepted
                        + " stateChanged=" + terminal.changed
                        + " reason=" + terminal.reason);
            }
        }
        tbtWazeObserver = false;
        wazeDirectChannel.stop("route-terminal:" + safeReason(reason));
        log("waze source=waiting_direct routeEnded=true reason=" + safeReason(reason));
    }

    private void closeWazeForSupersedingInactiveLifecycle(
            long detectedAtMs, String reason) {
        invalidateManeuverLight(WAZE_PACKAGE);
        NavigatorRouteReceiver.sourceEnded(WAZE_PACKAGE, reason);
        invalidatePendingWazeDirectFrames();
        int sessionGeneration = wazeDirectChannel.sessionGeneration();
        if (isCurrentWazeDirectCallback(WAZE_PACKAGE, sessionGeneration)) {
            endWazeDirectSession(reason);
            onWazeDirectNavigationEnded(
                    WAZE_PACKAGE, sessionGeneration, sessionGeneration,
                    reason, detectedAtMs);
            return;
        }
        if (tbtPublisher.isRouteActive()
                && WAZE_PACKAGE.equals(normalizePackage(tbtPublisher.ownerPackage()))) {
            handoffOrEndDirectRoute(
                    WAZE_PACKAGE,
                    tbtOwnerGeneration(WAZE_PACKAGE, sessionGeneration),
                    reason, true);
        }
        wazeDirectRouteTerminalFence = true;
        wazeDirectRouteEnded = true;
        wazeDirectNavigating = false;
        wazeDirectFrameReceived = false;
        wazeRouteGeneration++;
        refreshActiveWazeMapSourceMode();
        clearDirectSpeedLimit(WAZE_PACKAGE);
        long now = SystemClock.elapsedRealtime();
        NavRouteStateStore.get(context).markRouteEnded(WAZE_PACKAGE, reason, now);
        WazeRouteTracker.get(context).onRouteEnded(reason, now);
        tbtWazeObserver = false;
        wazeDirectChannel.noteRouteTerminalGeneration(
                reason, wazeDirectTerminalBridgeGeneration);
        wazeSurfaceDirectChannel.noteRouteTerminalGeneration(
                reason, wazeDirectTerminalBridgeGeneration);
        wazeSurfaceDirectChannel.stop(reason);
        refreshActiveWazeMapSourceMode();
        log("waze inactive newer-generation snapshot closed owner reason="
                + safeReason(reason));
    }

    private void onWazeRouteLifecycleEventOnMain(
            WazeRouteLifecycleStore.RecordResult result,
            long eventElapsedMs, boolean clearSpeedForBridgeTransition) {
        WazeRouteLifecycleStore.Snapshot snapshot = result.snapshot;
        boolean routeActive = snapshot.active;
        long bridgeGeneration = snapshot.bridgeGeneration;
        int bridgeCapabilities = snapshot.bridgeCapabilities;
        boolean lifecycleChanged = result.changed || result.freshRouteAccepted;
        String reason = result.reason;
        if (clearSpeedForBridgeTransition) {
            clearDirectSpeedLimit(WAZE_PACKAGE);
            republishLatestDirectFrame(WAZE_PACKAGE, "speed-limit-bridge-transition");
        }
        if (!isWazeBridgeSupportedCached()) return;
        log("waze route lifecycle routeActive=" + routeActive
                + " terminal=" + result.terminal
                + " elapsedMs=" + eventElapsedMs
                + " bridgeGeneration=" + bridgeGeneration
                + " bridgeCapabilities=" + bridgeCapabilities
                + " changed=" + result.changed
                + " freshRouteAccepted=" + result.freshRouteAccepted
                + " supersedingInactive=" + result.supersedingInactive
                + " reason=" + safeReason(reason));
        if (result.terminal
                || (bridgeCapabilities & WAZE_CAP_SPEED_LIMIT_HEARTBEAT) == 0) {
            cancelWazeSpeedLimitExpiry();
        }
        if (result.terminal) {
            NavigatorRouteReceiver.sourceEnded(WAZE_PACKAGE, "waze-terminal:" + reason);
            wazeLegacyDirectRearmPending = false;
            wazeLegacyDirectSessionFloor = -1;
            wazeLegacySurfaceRearmPending = false;
            wazeLegacySurfaceSessionFloor = -1;
            wazeDirectRouteTerminalFence = true;
            if (bridgeGeneration > wazeDirectTerminalBridgeGeneration) {
                wazeDirectTerminalBridgeGeneration = bridgeGeneration;
            }
            wazeDirectChannel.noteRouteTerminalGeneration(
                    "route-lifecycle-end:" + safeReason(reason),
                    wazeDirectTerminalBridgeGeneration);
            wazeSurfaceDirectChannel.noteRouteTerminalGeneration(
                    "route-lifecycle-end:" + safeReason(reason),
                    wazeDirectTerminalBridgeGeneration);
            closeWazeSurface("route-lifecycle-end:" + safeReason(reason));
            wazeSurfaceDirectChannel.stop(
                    "route-lifecycle-end:" + safeReason(reason));
            refreshActiveWazeMapSourceMode();
            if (!result.changed && !wazeDirectChannel.isActive()) {
                log("waze route lifecycle terminal ignored; state already inactive reason="
                        + safeReason(reason));
                return;
            }
            if ((active && WAZE_PACKAGE.equals(activePackage)) || tbtWazeObserver) {
                invalidatePendingWazeDirectFrames();
                int sessionGeneration = wazeDirectChannel.sessionGeneration();
                if (!isCurrentWazeDirectCallback(WAZE_PACKAGE, sessionGeneration)) {
                    return;
                }
                endWazeDirectSession("route-lifecycle-end");
                onWazeDirectNavigationEnded(
                        WAZE_PACKAGE, sessionGeneration, sessionGeneration,
                        "route-lifecycle-end", eventElapsedMs);
            }
            return;
        }
        if (!routeActive) {
            if (shouldCloseWazeForSupersedingInactiveSnapshotForTest(
                    result.supersedingInactive, wazeDirectNavigating, tbtWazeObserver,
                    tbtPublisher.isRouteActive(), tbtPublisher.ownerPackage())) {
                if (bridgeGeneration > wazeDirectTerminalBridgeGeneration) {
                    wazeDirectTerminalBridgeGeneration = bridgeGeneration;
                }
                closeWazeForSupersedingInactiveLifecycle(
                        eventElapsedMs, "route-lifecycle-inactive-new-generation");
                return;
            }
            log("waze route lifecycle nonterminal inactive reason=" + safeReason(reason));
            return;
        }
        if (result.freshRouteAccepted) {
            // A retained navigation boolean is not the identity of the new producer/route.
            rearmWazeSurfaceForRoute();
            wazeLegacyDirectRearmPending = false;
            wazeLegacyDirectSessionFloor = -1;
            wazeLegacySurfaceRearmPending = false;
            wazeLegacySurfaceSessionFloor = -1;
            wazeDirectRouteTerminalFence = false;
            wazeDirectRouteEnded = false;
            if (bridgeGeneration > wazeDirectTerminalBridgeGeneration) {
                wazeDirectTerminalBridgeGeneration = bridgeGeneration;
            }
            wazeDirectChannel.openAcceptedFreshRoute(
                    "route-lifecycle-start:" + safeReason(reason),
                    bridgeGeneration);
            wazeSurfaceDirectChannel.openAcceptedFreshRoute(
                    "route-lifecycle-start:" + safeReason(reason),
                    bridgeGeneration);
        }
        if (wazeDirectRouteTerminalFence) {
            log("waze route lifecycle active ignored by terminal fence reason="
                    + safeReason(reason));
            return;
        }
        if (lifecycleChanged && eventElapsedMs > 0L) {
            wazeTbtRouteStartedAtMs = eventElapsedMs;
        }
        boolean hudEnabled = NavCapturePrefs.isHudEnabled(context, WAZE_PACKAGE);
        boolean tbtEnabled = shouldObserveTbtWithoutHud(context, WAZE_PACKAGE);
        if (!isRuntimeEnabled() || (!hudEnabled && !tbtEnabled)) {
            return;
        }
        if (!active || !WAZE_PACKAGE.equals(activePackage)) {
            if (hudEnabled) {
                startOnMain(WAZE_PACKAGE, "route-lifecycle-start");
            } else {
                refreshTbtObserver(WAZE_PACKAGE);
            }
            return;
        }
        if (hudEnabled && shouldRestartWazeDirectForLifecycle(
                lifecycleChanged, wazeDirectChannel.isActive(), wazeDirectNavigating)) {
            startWazeDirectForRoute(
                    "route-lifecycle-start",
                    shouldRecoverWazeDirectForLifecycle(
                            lifecycleChanged, wazeDirectNavigating));
        } else if (hudEnabled || tbtWazeObserver) {
            wazeDirectChannel.start(
                    "route-lifecycle-ensure", WazeDirectChannel.Mode.CLUSTER);
        }
        if ((wazeSurfaceLaunchPending || wazeSurfaceActive)
                && !wazeSurfaceDirectChannel.isActive()) {
            wazeSurfaceDirectChannel.start(
                    "route-lifecycle-surface-ensure", WazeDirectChannel.Mode.MAIN_SURFACE);
        }
        if (result.freshRouteAccepted && hudEnabled) {
            showWazeSurfaceForNewRoute("accepted-fresh-route:" + safeReason(reason));
        }
    }

    private void resetWazeDirectSessionState() {
        invalidatePendingWazeDirectFrames();
        cancelWazeDirectColdTimeout();
        wazeSurfaceSourceSelected = false;
        wazeDirectHandshakeAvailable = false;
        wazeDirectNavigating = false;
        wazeDirectFrameReceived = false;
        wazeDirectRouteEnded = false;
        wazeRouteGeneration++;
        latestWazeClusterFrame = null;
        latestWazeClusterFrameReason = "";
        latestWazeClusterFrameSessionGeneration = 0;
        latestWazeClusterGuidanceSequence = -1L;
        latestWazeSurfaceFrame = null;
        latestWazeSurfaceFrameReason = "";
        latestWazeSurfaceFrameSessionGeneration = 0;
        latestWazeSurfaceGuidanceSequence = -1L;
        latestWazeSurfaceFrameDeliveryGeneration = 0L;
        latestWazeSurfaceFrameInstanceId = 0L;
        latestWazeSurfaceFrameEpoch = 0L;
        refreshActiveWazeMapSourceMode();
    }

    private void eventWazeDirectSession(String event, String detail) {
        DirectSessionLog session = wazeDirectSession;
        if (session != null) session.event(event, normalizeString(detail));
    }

    private void logRouteStartOutputPreferences(
            String source, long generation, String reason) {
        if (!claimOutputPreferenceRouteStart(source, generation)) return;
        UserSettingsDiagnostics.sessionStarted(context, source, generation);
        emitOutputPreferences(
                source, generation, "route-start:" + safeReason(reason),
                HudOutputPreferenceSnapshot.capture(context));
    }

    private boolean claimOutputPreferenceRouteStart(String source, long generation) {
        if ("manual".equals(source)) {
            if (lastManualOutputPreferenceGeneration == generation) return false;
            lastManualOutputPreferenceGeneration = generation;
            return true;
        }
        if ("waze".equals(source)) {
            if (lastWazeOutputPreferenceGeneration == generation) return false;
            lastWazeOutputPreferenceGeneration = generation;
            return true;
        }
        if (lastGMapsOutputPreferenceGeneration == generation) return false;
        lastGMapsOutputPreferenceGeneration = generation;
        return true;
    }

    private void logChangedOutputPreferences(String key) {
        HudOutputPreferenceSnapshot snapshot = HudOutputPreferenceSnapshot.capture(context);
        if (snapshot.equals(lastOutputPreferenceSnapshot)) return;
        emitOutputPreferences(
                "preferences", 0L, "changed:" + safeReason(key), snapshot);
    }

    private void onOutputPreferenceChangedOnMain(String key, int speedLimitMode) {
        if (HudPrefs.KEY_MANEUVER_TRAFFIC_LIGHT.equals(key)
                || HudPrefs.KEY_CRUISE_TRAFFIC_LIGHT_UI.equals(key)) {
            lightDiagnostic("preference_changed:" + key);
            refreshManeuverLight();
            return;
        }
        if ("speed_limit_mode".equals(key)) {
            hudOutput.onSpeedLimitModeChanged(speedLimitMode);
            if (isRuntimeEnabled() && !mapLiveState.running
                    && tbtPublisher.isRouteActive()) {
                String owner = normalizePackage(tbtPublisher.ownerPackage());
                if (hasLatestDirectFrame(owner)) {
                    republishLatestDirectFrame(owner, "speed-limit-mode-changed");
                }
            }
        }
        if (NativeEtaTransportPolicy.isEtaPreferenceKey(key)) {
            tbtPublisher.refreshNativeEta();
        } else if (HudPrefs.affectsHudGuidance(key) && isRuntimeEnabled()
                && !manualTbtActive && isHudOutputOwner(tbtPublisher.ownerPackage())) {
            tbtPublisher.refreshHudGuidance("preference:" + key);
        }
        logChangedOutputPreferences(key);
        if (mapLiveState.running) {
            refreshMapLiveSettingsOnWorker(mapLiveState.session, key);
            return;
        }
        if (!isRuntimeEnabled()) return;
        if (!HudPrefs.KEY_TEXT_TRANSLITERATION.equals(key)) return;

        String reason = "text-transliteration-mode-changed";
        String republished = "none";
        if (manualTbtActive && latestManualSourceState != null) {
            publishManualOnWorker(latestManualSourceState.copy(), reason);
            republished = "manual";
        } else {
            String owner = normalizePackage(activePackage);
            if (!isHudOutputOwner(owner) || !hasLatestDirectFrame(owner)) {
                owner = normalizePackage(tbtPublisher.ownerPackage());
            }
            if (hasLatestDirectFrame(owner)) {
                republishLatestDirectFrame(owner, reason);
                republished = owner;
            }
        }
        log("text transliteration changed mode=" + HudPrefs.transliterationMode(context)
                + " republished=" + republished);
    }

    private boolean hasLatestDirectFrame(String ownerPackage) {
        if (WAZE_PACKAGE.equals(ownerPackage)) {
            return wazeDirectNavigating && !wazeDirectRouteEnded
                    && !wazeDirectRouteTerminalFence && (wazeSurfaceSourceSelected
                    ? isCurrentWazeSurfaceFrame(
                    latestWazeSurfaceFrame, latestWazeSurfaceFrameSessionGeneration)
                    : isCurrentWazeClusterFrame(
                    latestWazeClusterFrame, latestWazeClusterFrameSessionGeneration));
        }
        return GMapsDirectChannel.PACKAGE_NAME.equals(ownerPackage)
                && !gmapsDirectRouteEnded
                && gmapsDirectChannel.isNavigating()
                && isCurrentGMapsDirectCallback(ownerPackage, latestGMapsDirectFrameSessionGeneration)
                && latestGMapsDirectFrame != null;
    }

    private void emitOutputPreferences(
            String source, long generation, String trigger,
            HudOutputPreferenceSnapshot snapshot) {
        lastOutputPreferenceSnapshot = snapshot;
        String detail = "source=" + source
                + " generation=" + generation
                + " trigger=" + trigger
                + " " + snapshot.compact();
        log("output_preferences " + detail);
        if ("waze".equals(source)) {
            eventWazeDirectSession("output_preferences", detail);
        } else if ("gmaps".equals(source)) {
            eventGMapsDirectSession("output_preferences", detail);
        } else if ("preferences".equals(source)) {
            eventWazeDirectSession("output_preferences", detail);
            eventGMapsDirectSession("output_preferences", detail);
        }
    }

    private void ensureWazeDirectSession(String reason) {
        if (wazeDirectSession == null) {
            wazeDirectSession = DirectSessionLog.start(
                    context, NavigationLogStorage.WAZE_DIRECT_DIR, reason);
        }
    }

    private void endWazeDirectSession(String reason) {
        DirectSessionLog session = wazeDirectSession;
        wazeDirectSession = null;
        if (session != null) session.end(safeReason(reason));
    }

    private void scheduleWazeDirectColdTimeout(String reason) {
        if (!active
                || !WAZE_PACKAGE.equals(activePackage)
                || wazeDirectFrameReceived
                || wazeDirectRouteEnded
                || wazeDirectRouteTerminalFence
                || wazeDirectProbeScheduled
                || !WazeRouteTracker.get(context).isRouteActive(
                SystemClock.elapsedRealtime())) {
            return;
        }
        wazeDirectProbeScheduled = true;
        wazeDirectProbeSessionGeneration = wazeDirectChannel.isActive()
                ? wazeDirectChannel.sessionGeneration()
                : wazeDirectChannel.sessionGeneration() + 1;
        handler.postDelayed(wazeDirectProbeTimeout, WAZE_DIRECT_TIMEOUT_MS);
        log("waze direct cold probe armed timeoutMs=" + WAZE_DIRECT_TIMEOUT_MS
                + " reason=" + safeReason(reason));
    }

    private boolean hasActiveWazeRoute() {
        return WazeRouteTracker.get(context).isRouteActive(SystemClock.elapsedRealtime());
    }

    private void cancelWazeDirectColdTimeout() {
        handler.removeCallbacks(wazeDirectProbeTimeout);
        wazeDirectProbeScheduled = false;
        wazeDirectProbeSessionGeneration = 0;
    }

    static boolean shouldObserveTbtWithoutHud(Context context, String packageName) {
        String normalized = normalizePackage(packageName);
        return shouldObserveTbtWithoutHudForTest(
                HudPrefs.isTbtWithoutHudOutputEnabled(context),
                NavCapturePrefs.isHudEnabled(context, normalized),
                WAZE_PACKAGE.equals(normalized),
                GMapsDirectChannel.PACKAGE_NAME.equals(normalized)
                        && isInstalledPackage(context, normalized));
    }

    static boolean shouldObserveTbtWithoutHudForTest(
            boolean tbtEnabled, boolean hudEnabled, boolean waze, boolean gmapsInstalled) {
        return tbtEnabled && !hudEnabled && (waze || gmapsInstalled);
    }

    static boolean shouldStartTbtObserverForTest(
            boolean waze, boolean wantsObserver, boolean ownsHud,
            boolean routeActive, boolean observerActive, boolean channelActive) {
        if (!wantsObserver || ownsHud || (waze && !routeActive)) return false;
        return !observerActive || !channelActive;
    }

    static boolean shouldPromoteTbtObserverForHudForTest(
            boolean hudEnabled, boolean observerActive) {
        return hudEnabled && observerActive;
    }

    static boolean shouldAcceptWazeFrameForTest(
            boolean framePresent, boolean queuedGenerationCurrent,
            boolean sourceCurrent, boolean publisherCurrent,
            boolean fromSurface, boolean surfaceSourceSelected) {
        return framePresent && queuedGenerationCurrent && sourceCurrent
                && publisherCurrent && fromSurface == surfaceSourceSelected;
    }

    static boolean acceptsGMapsTeardownForTest(
            boolean callbackIsCurrent, long routeGeneration, long callbackGeneration) {
        return callbackIsCurrent && callbackGeneration == routeGeneration + 1L;
    }

    static boolean acceptsWazeTeardownForTest(
            int routeGeneration, int callbackGeneration) {
        return callbackGeneration == routeGeneration
                || callbackGeneration == routeGeneration + 1;
    }

    static boolean acceptsHudStopCallbackForTest(long observedToken, long currentToken) {
        return observedToken == currentToken;
    }

    static long nextObserverLifecycleTokenForTest(long currentToken) {
        return currentToken + 1L;
    }

    static int manualTbtManeuverForTest(int nativeId) {
        VehicleTbtPublisher.ManualMapping mapping =
                VehicleTbtPublisher.manualMappingForTest(nativeId);
        return mapping.amapSupported ? mapping.instrumentId : HudState.NATIVE_BLANK_ID;
    }

    private boolean isTbtObserver(String packageName) {
        String normalized = normalizePackage(packageName);
        return (WAZE_PACKAGE.equals(normalized) && tbtWazeObserver)
                || (GMapsDirectChannel.PACKAGE_NAME.equals(normalized) && tbtGMapsObserver);
    }

    private boolean isHudOutputOwner(String packageName) {
        String normalized = normalizePackage(packageName);
        return active
                && !sourceSwitchInProgress
                && normalized.equals(activePackage)
                && NavCapturePrefs.isHudEnabled(context, normalized)
                && !isTbtObserver(normalized);
    }

    private void acceptManeuverLightReading(String owner, long session, long sequence,
            boolean fromSurface, ManeuverTrafficLight.Reading reading) {
        if (!isManeuverLightSourceCurrent(owner, session, fromSurface)) {
            lightDiagnostic("navigation_rejected:source_or_generation");
            return;
        }
        boolean sameSource = owner.equals(maneuverLightOwner)
                && session == maneuverLightSession && fromSurface == maneuverLightFromSurface;
        if (sameSource && sequence <= maneuverLightSequence) return;
        if (!sameSource) surrenderManeuverLight();
        maneuverLightOwner = owner;
        maneuverLightSession = session;
        maneuverLightSequence = sequence;
        maneuverLightFromSurface = fromSurface;
        maneuverLightReading = reading;
        if (reading == null || !maneuverLightTickPending) refreshManeuverLight();
    }

    private boolean isManeuverLightSourceCurrent(String owner, long session, boolean fromSurface) {
        if (!isRuntimeEnabled() || !isHudOutputOwner(owner)) return false;
        if (WAZE_PACKAGE.equals(owner)) {
            if (fromSurface != wazeSurfaceSourceSelected || !wazeDirectNavigating
                    || wazeDirectRouteEnded || wazeDirectRouteTerminalFence) return false;
            return fromSurface ? isCurrentWazeSurfaceCallback(owner, (int) session)
                    : isCurrentWazeDirectCallback(owner, (int) session);
        }
        return GMapsDirectChannel.OWNER_PACKAGE.equals(owner) && !gmapsDirectRouteEnded
                && isCurrentGMapsDirectCallback(owner, session);
    }

    private void refreshManeuverLight() {
        handler.removeCallbacks(maneuverLightTick);
        maneuverLightTickPending = false;
        boolean navigation = maneuverLightReading != null && isManeuverLightSourceCurrent(
                maneuverLightOwner, maneuverLightSession, maneuverLightFromSurface);
        if (!navigation) {
            maneuverLightReading = null;
        }
        boolean routeActive = hasLightNavigation();
        boolean cruise = !routeActive && !navigation && cruiseLights.hasActive();
        ManeuverTrafficLight.Settings settings = cruise ? HudPrefs.cruiseLightUiSettings(context)
                : HudPrefs.maneuverLightSettings(context);
        if (!isRuntimeEnabled() || (!navigation && !cruise)
                || settings.mode == ManeuverTrafficLight.OFF || ShanghaiOutputGate.isSuspended()
                || manualTbtActive || mapLiveState.running || !tbtPublisher.permitsLiveManeuverLight()) {
            lightDiagnostic(!isRuntimeEnabled() ? "blocked:runtime_off"
                    : (!navigation && !cruise) ? "blocked:no_active_reading"
                    : settings.mode == ManeuverTrafficLight.OFF ? "blocked:mode_off"
                    : "blocked:test_or_suspension");
            surrenderManeuverLight();
            return;
        }
        if (cruise && !cruiseSourceAvailable()) {
            cruiseLights.discardThrough(SystemClock.elapsedRealtime());
            lightDiagnostic("blocked:camera_process_lost");
            surrenderManeuverLight();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long value = navigation ? maneuverLightReading.value(settings.mode, now) : -1;
        CruiseTrafficLight.Frame frame = cruise ? cruiseLights.frame(settings, now) : null;
        if ((navigation && !ManeuverTrafficLight.displayable(value))
                || (cruise && frame.ids.isEmpty())) {
            lightDiagnostic("hidden:metric_unavailable_or_out_of_range unit=" + settings.mode
                    + (navigation ? " value=" + value : " cruise"));
            surrenderManeuverLight();
            return;
        }
        int nextMode = cruise ? 2 : 1;
        if ((lightQueued || InstrumentProxyManager.get(context).liveLightDispatched()) && liveLightMode != nextMode) {
            surrenderManeuverLight();
        }
        if (maneuverLightNeedsClear) {
            clearOwnedManeuverLight();
            return;
        }
        InstrumentProxyManager proxy = InstrumentProxyManager.get(context);
        if (!proxy.liveLightAvailable(cruise)) {
            lightDiagnostic("blocked:helper_capability mode=" + nextMode);
            return; // A ready callback or the next source observation retries without a new binding.
        }
        long delay = maneuverLightLastSendMs < 0L ? 0L
                : Math.max(0L, 1_000L - (now - maneuverLightLastSendMs));
        if (delay == 0L) {
            int digits = navigation ? ManeuverTrafficLight.digits(value) : 0;
            int color = ManeuverTrafficLight.nativeColor(settings.color(value, settings.mode));
            int direction = navigation ? maneuverLightReading.direction : 0;
            String metricState = cruise ? "cruise unit=" + settings.mode + " ids=" + frame.ids
                    + " values=" + Arrays.toString(frame.values)
                    : "navigation unit=" + settings.mode + " known=" + (value >= 0)
                            + " value=" + value + " direction=" + direction;
            if (!metricState.equals(liveLightMetricState)) {
                liveLightMetricState = metricState;
                log("traffic_light metrics " + metricState + (navigation
                        ? " distanceAgeMs=" + (maneuverLightReading.distanceAtMs < 0 ? -1
                                : now - maneuverLightReading.distanceAtMs)
                                + " timeAgeMs=" + (maneuverLightReading.timeAtMs < 0 ? -1
                                        : now - maneuverLightReading.timeAtMs) : ""));
            }
            long requestId = lightRequestId + 1;
            InstrumentProxyManager.ResultCallback completion = result -> handler.post(() -> {
                if (requestId == lightRequestId) lightQueued = false;
                StringBuilder outcome = new StringBuilder("mode=").append(nextMode);
                if (result == null) outcome.append(" result=null");
                else {
                    outcome.append(" available=").append(result.available)
                            .append(" skipped=").append(result.intentionallySkipped)
                            .append(" reason=").append(result.skipReason).append(" error=").append(result.error);
                    for (InstrumentProxyContract.Operation operation : result.operations) {
                        outcome.append(" ").append(operation.name).append("=").append(operation.result)
                                .append(" error=").append(operation.error);
                    }
                }
                String state = outcome.toString();
                if (!state.equals(liveLightCompletionState) || HudPrefs.isDetailedDebugArtifactsEnabled(context)) {
                    liveLightCompletionState = state;
                    log("traffic_light completion " + state);
                }
            });
            boolean accepted = cruise ? proxy.sendLiveCruiseLights(frame.values, completion)
                    : proxy.sendLiveManeuverLight(color, direction, digits, completion);
            if (accepted) {
                lightRequestId = requestId;
                lightQueued = true;
                maneuverLightLastSendMs = now;
                liveLightMode = nextMode;
            }
            lightDiagnostic((accepted ? "queued" : "queue_rejected") + " mode=" + nextMode);
            if (accepted && navigation && HudPrefs.isDetailedDebugArtifactsEnabled(context)) {
                log("maneuver traffic light owner=" + maneuverLightOwner
                        + " sequence=" + maneuverLightSequence + " unit=" + settings.mode
                        + " value=" + value + " digits=" + digits + " direction=" + direction
                        + " color=" + color + " freshness_basis="
                        + (WAZE_PACKAGE.equals(maneuverLightOwner) ? "trip_receipt" : "producer_frame"));
            }
            delay = 1_000L;
        }
        maneuverLightTickPending = handler.postDelayed(maneuverLightTick, delay);
    }

    private boolean hasLightNavigation() {
        return tbtPublisher.isRouteActive() || wazeDirectNavigating
                || WazeRouteLifecycleStore.snapshot(context).active;
    }

    private void lightDiagnostic(String state) {
        if (state.equals(liveLightDiagnostic)) return;
        liveLightDiagnostic = state;
        log("traffic_light state=" + state);
    }

    private boolean cruiseSourceAvailable() {
        try {
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            List<ActivityManager.RunningAppProcessInfo> processes = manager == null
                    ? null : manager.getRunningAppProcesses();
            cruiseSourceVisibilityError = "";
            if (processes == null) return true;
            boolean seesOtherUid = false;
            for (ActivityManager.RunningAppProcessInfo process : processes) {
                if (process.pkgList != null && Arrays.asList(process.pkgList).contains(WAZE_PACKAGE)) {
                    cruiseSourceObserved = true;
                    return true;
                }
                seesOtherUid |= process.uid != android.os.Process.myUid();
            }
            // A UID-filtered or unavailable process list is not proof that Waze has stopped.
            return !cruiseSourceObserved || !seesOtherUid;
        } catch (RuntimeException error) {
            String detail = FailureDiagnostics.format(error, "traffic-light", "camera-process");
            if (!detail.equals(cruiseSourceVisibilityError)) {
                cruiseSourceVisibilityError = detail;
                log("traffic_light source_visibility_unknown " + detail);
            }
            return true;
        }
    }

    private void surrenderManeuverLight() {
        handler.removeCallbacks(maneuverLightTick);
        maneuverLightTickPending = false;
        if (!maneuverLightNeedsClear && (lightQueued || InstrumentProxyManager.get(context).liveLightDispatched())) {
            // Drain a queued request as a barrier. The manager only clears a dispatched write.
            ++lightRequestId;
            lightQueued = false;
            maneuverLightNeedsClear = true;
            maneuverLightClearAttempts = 0;
        }
        clearOwnedManeuverLight();
    }

    private void invalidateManeuverLight(String owner) {
        if (!owner.equals(maneuverLightOwner)) return;
        maneuverLightReading = null;
        surrenderManeuverLight();
    }

    private void clearOwnedManeuverLight() {
        if (!maneuverLightNeedsClear || maneuverLightClearInFlight || maneuverLightClearAttempts >= 3) return;
        maneuverLightClearInFlight = true;
        maneuverLightClearAttempts++;
        InstrumentProxyManager.get(context).clearLiveManeuverLight(result -> handler.post(() -> {
            maneuverLightClearInFlight = false;
            if (result.available && result.error.isEmpty() && !result.intentionallySkipped) {
                maneuverLightNeedsClear = false;
                maneuverLightClearAttempts = 0;
                handler.removeCallbacks(maneuverLightClearRetry);
                if (maneuverLightReading != null || cruiseLights.hasActive()) refreshManeuverLight();
                return;
            }
            if ("retired_live_light_generation".equals(result.skipReason)) {
                log("maneuver traffic light clear unresolved: " + result.error);
                // A replacement helper does not own the old field. Only a current reading may reclaim it.
                maneuverLightNeedsClear = false;
                maneuverLightClearAttempts = 0;
                if (maneuverLightReading != null || cruiseLights.hasActive()) refreshManeuverLight();
                return;
            }
            log("maneuver traffic light clear attempt=" + maneuverLightClearAttempts
                    + " error=" + result.error + " skip=" + result.skipReason);
            if (maneuverLightClearAttempts < 3) {
                handler.removeCallbacks(maneuverLightClearRetry);
                handler.postDelayed(maneuverLightClearRetry, 1_000L);
            }
        }));
    }

    private void refreshTbtObserversOnMain() {
        WazeStartCoordinator.refreshRuntime(context);
        refreshTbtObserver(WAZE_PACKAGE);
        refreshTbtObserver(GMapsDirectChannel.PACKAGE_NAME);
    }

    private void refreshTbtObserver(String packageName) {
        if (!isRuntimeEnabled()) {
            stopTbtObserver(packageName, "runtime-disabled");
            return;
        }
        reconcileTbtOwnershipForHud(packageName);
        boolean wantsObserver = shouldObserveTbtWithoutHud(context, packageName);
        boolean ownsHud = isHudOutputOwner(packageName);
        if (WAZE_PACKAGE.equals(packageName)) {
            WazeStartCoordinator.refreshRuntime(context);
            WazeStartAdmission.Permit permit = WazeStartAdmission.PROCESS.acquire(
                    SystemClock.elapsedRealtime());
            boolean routeActive = WazeRouteLifecycleStore.isRouteActive(context)
                    && permit != null && permit.source != WazeStartAdmission.Source.LEGACY_WINDOW;
            if (wantsObserver && !ownsHud && !routeActive) {
                requestWazeRouteStateSnapshot("tbt-observer", false);
            }
            if (shouldStartTbtObserverForTest(
                    true, wantsObserver, ownsHud, routeActive,
                    tbtWazeObserver, wazeDirectChannel.isActive())) {
                if (tbtWazeObserver) {
                    stopTbtObserver(packageName, "tbt-observer-rebind");
                }
                long observerToken = nextObserverLifecycleTokenForTest(tbtLifecycleToken);
                tbtLifecycleToken = observerToken;
                tbtWazeObserver = true;
                wazeDirectChannel.start("tbt-observer-start", WazeDirectChannel.Mode.CLUSTER);
                log("tbt observer started package=" + packageName
                        + " token=" + observerToken);
            } else if ((!wantsObserver || ownsHud || !routeActive) && tbtWazeObserver) {
                String reason = !wantsObserver ? "tbt-observer-disabled"
                        : !routeActive ? "tbt-observer-route-ended"
                        : "tbt-observer-promoted";
                stopTbtObserver(packageName, reason);
            }
            updateTbtOwnerPriority(packageName);
            return;
        }
        if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)) {
            if (shouldStartTbtObserverForTest(
                    false, wantsObserver, ownsHud, true,
                    tbtGMapsObserver, gmapsDirectChannel.isRunning())) {
                if (tbtGMapsObserver) {
                    stopTbtObserver(packageName, "tbt-observer-rebind");
                }
                long observerToken = nextObserverLifecycleTokenForTest(tbtLifecycleToken);
                tbtLifecycleToken = observerToken;
                tbtGMapsObserver = true;
                gmapsDirectChannel.start("tbt-observer-start");
                log("tbt observer started package=" + packageName
                        + " token=" + observerToken);
            } else if ((!wantsObserver || ownsHud) && tbtGMapsObserver) {
                stopTbtObserver(packageName,
                        !wantsObserver ? "tbt-observer-disabled"
                                : "tbt-observer-promoted");
            }
            updateTbtOwnerPriority(packageName);
        }
    }

    private void reconcileTbtOwnershipForHud(String packageName) {
        if (!NavCapturePrefs.isHudEnabled(context, packageName)) return;
        if (WAZE_PACKAGE.equals(packageName)
                && shouldPromoteTbtObserverForHudForTest(true, tbtWazeObserver)) {
            tbtWazeObserver = false;
            log("tbt observer promoted to HUD package=" + packageName);
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)
                && shouldPromoteTbtObserverForHudForTest(true, tbtGMapsObserver)) {
            tbtGMapsObserver = false;
            log("tbt observer promoted to HUD package=" + packageName);
        }
    }

    private void updateTbtOwnerPriority(String packageName) {
        if (!active || !packageName.equals(activePackage)) return;
        if (WAZE_PACKAGE.equals(packageName) && wazeDirectChannel.isActive()) {
            tbtPublisher.updateOwnerHudPriority(
                    packageName, wazeDirectChannel.sessionGeneration(),
                    isHudOutputOwner(packageName) && !wazeDirectRouteEnded
                            && !wazeDirectRouteTerminalFence,
                    HudPrefs.isSwitchToTbtOnHudStartEnabled(context));
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)
                && gmapsDirectChannel.isRunning()) {
            tbtPublisher.updateOwnerHudPriority(
                    packageName, gmapsDirectChannel.sessionGeneration(),
                    isHudOutputOwner(packageName) && !gmapsDirectRouteEnded,
                    HudPrefs.isSwitchToTbtOnHudStartEnabled(context));
        }
    }

    private static boolean isInstalledPackage(Context context, String packageName) {
        try {
            context.getPackageManager().getApplicationInfo(packageName, 0);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void stopTbtObserver(String packageName, String reason) {
        boolean rebind = "tbt-observer-rebind".equals(reason);
        boolean explicitTeardown = "runtime-disabled".equals(reason);
        boolean stopped = false;
        if (WAZE_PACKAGE.equals(packageName) && tbtWazeObserver) {
            long generation = tbtOwnerGeneration(
                    packageName, wazeDirectChannel.sessionGeneration());
            tbtWazeObserver = false;
            wazeDirectChannel.stop(reason);
            refreshActiveWazeMapSourceMode();
            handoffOrEndDirectRoute(
                    packageName, generation, reason, !explicitTeardown);
            stopped = true;
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName) && tbtGMapsObserver) {
            long generation = tbtOwnerGeneration(
                    packageName, gmapsDirectChannel.sessionGeneration());
            tbtGMapsObserver = false;
            gmapsDirectChannel.stop(reason);
            handoffOrEndDirectRoute(
                    packageName, generation, reason, !explicitTeardown);
            stopped = true;
        }
        if (!stopped) return;
        long teardownToken = advanceTbtLifecycleToken();
        if (rebind || tbtPublisher.isRouteActive()) return;
        if (explicitTeardown) {
            tbtPublisher.sendTeardownStatus();
        } else if ("tbt-observer-route-ended".equals(reason)) {
            confirmTbtTeardown(packageName, teardownToken);
        }
    }

    void refreshTbtObservers() {
        handler.post(this::refreshTbtObserversOnMain);
    }

    private void requestWazeRouteStateSnapshot(String reason, boolean force) {
        boolean hudEnabled = NavCapturePrefs.isHudEnabled(context, WAZE_PACKAGE);
        boolean tbtEnabled = shouldObserveTbtWithoutHud(context, WAZE_PACKAGE);
        if (!shouldRequestWazeRouteStateForTest(
                HudPrefs.isUserShutdownActive(context), isRuntimeEnabled(),
                hudEnabled, tbtEnabled)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!force && lastWazeRouteStateRequestMs > 0L
                && now - lastWazeRouteStateRequestMs
                < WAZE_ROUTE_STATE_REQUEST_INTERVAL_MS) {
            return;
        }
        lastWazeRouteStateRequestMs = now;
        WazeRouteLifecycleV2Receiver.requestCurrentState(context, reason);
    }

    static boolean shouldRequestWazeRouteStateForTest(boolean userShutdown,
            boolean runtimeEnabled, boolean hudEnabled, boolean tbtEnabled) {
        return !userShutdown && runtimeEnabled && (hudEnabled || tbtEnabled);
    }

    private void confirmTbtTeardown(String packageName, long lifecycleToken) {
        if (Looper.myLooper() != handler.getLooper()) {
            if (!handler.post(() -> confirmTbtTeardown(packageName, lifecycleToken))) {
                log("tbt teardown confirmation could not reach owner thread token="
                        + lifecycleToken);
            }
            return;
        }
        final String normalized = normalizePackage(packageName);
        if (lifecycleToken != tbtLifecycleToken || tbtPublisher.isRouteActive()) {
            log("stale tbt teardown confirmation suppressed package=" + normalized
                    + " token=" + lifecycleToken + " current=" + tbtLifecycleToken
                    + " routeActive=" + tbtPublisher.isRouteActive());
            return;
        }
        cancelPendingTbtTeardownRetry();
        Thread worker = new Thread(() -> {
            try {
            NavAppTaskScanner.TeardownEvidence first =
                    NavAppTaskScanner.confirmTeardown(context, normalized);
            SystemClock.sleep(500L);
            NavAppTaskScanner.TeardownEvidence second =
                    NavAppTaskScanner.confirmTeardown(context, normalized);
            handler.post(() -> {
                try {
                log("tbt teardown evidence package=" + normalized
                        + " first=" + first.reason
                        + " second=" + second.reason);
                if (shouldApplyTeardownForTest(
                        lifecycleToken, tbtLifecycleToken,
                        tbtPublisher.isRouteActive(), first.positive(), second.positive())) {
                    cancelPendingTbtTeardownRetry();
                    tbtPublisher.sendTeardownStatus();
                } else if (shouldRetryTeardownForTest(
                        lifecycleToken, tbtLifecycleToken,
                        tbtPublisher.isRouteActive(),
                        first, second)) {
                    scheduleTbtTeardownRetry(normalized, lifecycleToken);
                }
                } catch (RuntimeException error) {
                    reportTbtTeardownFailure(normalized, lifecycleToken, error);
                }
            });
            } catch (RuntimeException error) {
                reportTbtTeardownFailure(normalized, lifecycleToken, error);
            }
        }, "BydHudTbtTeardown");
        worker.setDaemon(true);
        try { worker.start(); }
        catch (RuntimeException error) { reportTbtTeardownFailure(normalized, lifecycleToken, error); }
    }

    private void reportTbtTeardownFailure(String packageName, long lifecycleToken, RuntimeException error) {
        log(FailureDiagnostics.format(error, packageName, "tbt-teardown"));
        handler.post(() -> {
            if (lifecycleToken == tbtLifecycleToken && !tbtPublisher.isRouteActive()) {
                scheduleTbtTeardownRetry(packageName, lifecycleToken);
            }
        });
    }

    private long advanceTbtLifecycleToken() {
        cancelPendingTbtTeardownRetry();
        return ++tbtLifecycleToken;
    }

    private void cancelPendingTbtTeardownRetry() {
        Runnable retry = pendingTbtTeardownRetry;
        if (retry == null) return;
        handler.removeCallbacks(retry);
        pendingTbtTeardownRetry = null;
    }

    private void scheduleTbtTeardownRetry(String packageName, long lifecycleToken) {
        cancelPendingTbtTeardownRetry();
        Runnable retry = new Runnable() {
            @Override
            public void run() {
                if (pendingTbtTeardownRetry == this) pendingTbtTeardownRetry = null;
                confirmTbtTeardown(packageName, lifecycleToken);
            }
        };
        pendingTbtTeardownRetry = retry;
        if (!handler.postDelayed(retry, TBT_TEARDOWN_RETRY_MS)
                && pendingTbtTeardownRetry == retry) {
            pendingTbtTeardownRetry = null;
            log("tbt teardown retry could not be queued token=" + lifecycleToken);
        }
    }

    static boolean shouldApplyTeardownForTest(
            long observedToken, long currentToken, boolean routeActive,
            boolean firstPositive, boolean secondPositive) {
        return observedToken == currentToken
                && !routeActive && firstPositive && secondPositive;
    }

    static boolean shouldRetryTeardownForTest(
            long observedToken, long currentToken, boolean routeActive,
            NavAppTaskScanner.TeardownEvidence first, NavAppTaskScanner.TeardownEvidence second) {
        return observedToken == currentToken
                && !routeActive
                && (first.deferred || second.deferred
                || (first.adbAvailable && second.adbAvailable && !(first.positive() && second.positive())));
    }

    private void advanceTbtLifecycleForFirstFrame() {
        if (shouldAdvanceTbtLifecycleForTest(tbtPublisher.isRouteActive())) {
            advanceTbtLifecycleToken();
        }
    }

    static boolean shouldAdvanceTbtLifecycleForTest(boolean publisherRouteActive) {
        return !publisherRouteActive;
    }

    static boolean shouldClaimTbtOwnerForFrameForTest(
            boolean routeActive, boolean samePackage, boolean incomingHasHud,
            boolean firstRouteEvidence, boolean currentHasHud) {
        return !routeActive || samePackage || incomingHasHud
                || firstRouteEvidence && !currentHasHud;
    }

    /** Bitmap-only changes affect RoadInfo, not the separate semantic TBT lifecycle. */
    static boolean shouldDispatchSemanticTbtForDirectReason(String reason) {
        String normalized = normalizeDirectReasonForTest(reason);
        return !"maneuver-bitmap".equals(normalized) && !"native-speed-fallback".equals(normalized);
    }

    private static String normalizeDirectReasonForTest(String reason) {
        if (reason == null) return "";
        return reason.trim().toLowerCase(Locale.ROOT);
    }

    //starts or schedules work here so lifecycle recovery follows one controlled path.
    void start(String packageName, String reason) {
        final String normalized = normalizePackage(packageName);
        handler.post(() -> startOnMain(normalized, reason));
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    boolean isRunning() {
        return active || stopInProgress || runtimeReinitInProgress || manualTbtActive;
    }

    //stops or releases work here so stale capture and HUD output cannot keep running silently.
    void stop(String packageName, String reason, boolean clearHud) {
        stop(packageName, reason, clearHud, null);
    }

    //keeps package-replace teardown fenced until the serialized sender stop has completed.
    void stop(String packageName, String reason, boolean clearHud, Runnable completion) {
        final String normalized = normalizePackage(packageName);
        handler.post(() -> {
            if ("package-replace-hard-reset".equals(
                    NavTextNormalizer.lower(normalizeString(reason)))) {
                pendingForcedDirectTeardown = true;
            }
            if (sourceSwitchInProgress
                    && (normalized.isEmpty()
                    || normalized.equals(activePackage)
                    || normalized.equals(pendingSourceSwitchPackage))) {
                pendingSourceSwitchPackage = "";
                pendingSourceSwitchReason = reason;
                log("source switch converted to stop reason=" + safeReason(reason));
                if (completion != null) pendingStopCompletions.add(completion);
                return;
            }
            if (stopInProgress) {
                pendingStopStartPackage = "";
                pendingStopStartReason = "";
                log("stop already in progress reason=" + safeReason(reason));
                if (completion != null) pendingStopCompletions.add(completion);
                return;
            }
            if (runtimeReinitInProgress) {
                if (completion != null) pendingStopCompletions.add(completion);
                log("stop completion queued during package reinit reason="
                        + safeReason(reason));
                return;
            }
            if (!active && !normalized.isEmpty() && isTbtObserver(normalized)) {
                stopTbtObserver(normalized, reason);
                if (completion != null) completion.run();
                return;
            }
            if (!normalized.isEmpty() && !normalized.equals(activePackage)) {
                if (isTbtObserver(normalized)) {
                    stopTbtObserver(normalized, reason);
                }
                if (completion != null) completion.run();
                return;
            }
            if (completion != null) pendingStopCompletions.add(completion);
            stopOnMain(reason, clearHud);
            if (!stopInProgress) finishStopCompletion();
        });
    }

    void demoteHudToTbtObserver(String packageName, String reason, boolean clearHud) {
        final String normalized = normalizePackage(packageName);
        handler.post(() -> {
            pendingHudDemotionObserverPackage = normalized;
            if (GMapsDirectChannel.PACKAGE_NAME.equals(normalized)
                    && shouldObserveTbtWithoutHud(context, normalized)) {
                tbtGMapsObserver = true;
            }
            if (stopInProgress) {
                log("HUD demotion queued during stop package=" + normalized);
                return;
            }
            if (!active || !normalized.equals(activePackage)) {
                completeHudDemotionObserverRefresh();
                return;
            }
            stopOnMain(reason, clearHud);
        });
    }

    //starts or schedules work here so lifecycle recovery follows one controlled path.
    private void startOnMain(String packageName, String reason) {
        if (packageName.isEmpty() || !isRuntimeEnabled()
                || !NavCapturePrefs.isHudEnabled(context, packageName)) {
            return;
        }
        if (stopInProgress) {
            pendingStopStartPackage = packageName;
            pendingStopStartReason = reason;
            log("start deferred during HUD clear package=" + packageName
                    + " reason=" + safeReason(reason));
            return;
        }
        if (sourceSwitchInProgress) {
            pendingSourceSwitchPackage = packageName;
            pendingSourceSwitchReason = reason;
            log("source switch target updated package=" + packageName
                    + " reason=" + safeReason(reason));
            return;
        }
        if (runtimeReinitInProgress) {
            pendingReinitStartPackage = packageName;
            pendingReinitStartReason = reason;
            log("start deferred during package reinit package=" + packageName
                    + " reason=" + safeReason(reason));
            return;
        }
        if (HudRuntimeUpgradeGuard.consumePendingReinit(
                context, "nav-start:" + packageName + ":" + safeReason(reason))) {
            resetRuntimeAfterPackageReplace(packageName, reason);
            return;
        }
        if (active && packageName.equals(activePackage)) {
            reconcileTbtOwnershipForHud(packageName);
            updateTbtOwnerPriority(packageName);
            if (WAZE_PACKAGE.equals(packageName) && !wazeDirectChannel.isActive()) {
                startWazeWhenAdmitted("active-restart:" + safeReason(reason), true);
            }
            log("start ignored; already active package=" + packageName
                    + " reason=" + safeReason(reason));
            return;
        }
        String previousPackage = activePackage;
        if (active && !previousPackage.equals(packageName)) {
            beginSourceSwitch(previousPackage, packageName, reason);
            return;
        }
        if ("ui-start".equals(reason) || !packageName.equals(previousPackage)) {
            HudDeliveryStatus.reset();
        }
        active = true;
        activePackage = packageName;
        NavCaptureIngressPolicy.refreshPreferences(context);
        reconcileTbtOwnershipForHud(packageName);
        log("start package=" + packageName + " reason=" + reason);
        if (resumeExistingDirectRouteForHud(packageName, reason)) return;
        updateTbtOwnerPriority(packageName);
        if (WAZE_PACKAGE.equals(packageName)) {
            startWazeWhenAdmitted(reason, false);
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)) {
            startGMapsDirectProbe(reason);
        } else {
            log("unsupported HUD package remains log-only package=" + packageName);
        }
    }

    private void beginSourceSwitch(String previousPackage, String nextPackage, String reason) {
        String previous = normalizePackage(previousPackage);
        String next = normalizePackage(nextPackage);
        long channelGeneration = directSessionGeneration(previous);
        long tbtGeneration = tbtOwnerGeneration(previous, channelGeneration);
        boolean retainRoute = shouldRetainRouteForTbt(previous);
        sourceSwitchInProgress = true;
        tbtPublisher.releaseHudPriority(previous, tbtGeneration, retainRoute, "source-switch");
        maneuverLightReading = null;
        surrenderManeuverLight();
        long switchToken = ++sourceSwitchToken;
        pendingSourceSwitchPackage = next;
        pendingSourceSwitchReason = reason;
        if (WAZE_PACKAGE.equals(previous)) {
            tbtWazeObserver = retainRoute;
            cancelWazeDirectColdTimeout();
            closeWazeSurface("source-switch:" + next);
            wazeSurfaceDirectChannel.stop("source-switch:" + next);
            refreshActiveWazeMapSourceMode();
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(previous)) {
            tbtGMapsObserver = retainRoute;
            cancelGMapsDirectTimeout();
        }
        log("source switch begin previous=" + previous + " next=" + next
                + " retainTbt=" + retainRoute + " reason=" + safeReason(reason));
        hudOutput.endNavigationOutput(
                previous, channelGeneration, "source-switch:" + next,
                SystemClock.elapsedRealtime(),
                () -> handler.post(() -> completeSourceSwitch(
                        previous, tbtGeneration, switchToken, retainRoute)));
    }

    private void completeSourceSwitch(String previousPackage, long tbtGeneration,
            long switchToken, boolean retainRequested) {
        if (!sourceSwitchInProgress || switchToken != sourceSwitchToken) return;
        String nextPackage = pendingSourceSwitchPackage;
        String nextReason = pendingSourceSwitchReason;
        boolean retainRoute = retainRequested && shouldRetainRouteForTbt(previousPackage);
        boolean forceTeardown = pendingForcedDirectTeardown;
        if (!retainRoute || forceTeardown) {
            advanceTbtLifecycleToken();
            handoffOrEndDirectRoute(
                    previousPackage, tbtGeneration,
                    "source-switch:" + nextPackage, !forceTeardown);
            stopDirectNavigator(previousPackage, "source-switch:" + nextPackage);
        } else {
            tbtPublisher.restoreRetainedGuidance(previousPackage, tbtGeneration);
            log("source switch retained TBT route package=" + previousPackage);
        }
        active = false;
        activePackage = "";
        sourceSwitchInProgress = false;
        pendingSourceSwitchPackage = "";
        pendingSourceSwitchReason = "";
        HudDeliveryStatus.reset();
        if (!nextPackage.isEmpty()) {
            startOnMain(nextPackage, nextReason);
        } else {
            log("source switch completed as stop reason=" + safeReason(nextReason));
        }
        finishStopCompletion();
    }

    private boolean shouldRetainRouteForTbt(String packageName) {
        String normalized = normalizePackage(packageName);
        boolean runtimeEnabled = isRuntimeEnabled();
        boolean routeActive = WAZE_PACKAGE.equals(normalized)
                ? wazeDirectChannel.isActive() && wazeDirectNavigating
                && !wazeDirectRouteEnded && !wazeDirectRouteTerminalFence
                : GMapsDirectChannel.PACKAGE_NAME.equals(normalized)
                && gmapsDirectChannel.isRunning()
                && gmapsDirectChannel.isNavigating()
                && !gmapsDirectRouteEnded;
        return shouldRetainTbtRouteOnHudSwitchForTest(
                runtimeEnabled, shouldObserveTbtWithoutHud(context, normalized), routeActive);
    }

    static boolean shouldRetainTbtRouteOnHudSwitchForTest(
            boolean runtimeEnabled, boolean tbtWithoutHudEnabled, boolean routeActive) {
        return runtimeEnabled && tbtWithoutHudEnabled && routeActive;
    }

    private boolean resumeExistingDirectRouteForHud(String packageName, String reason) {
        String normalized = normalizePackage(packageName);
        if (WAZE_PACKAGE.equals(normalized)
                && wazeDirectChannel.isActive() && wazeDirectNavigating
                && !wazeDirectRouteEnded && !wazeDirectRouteTerminalFence
                && latestWazeClusterFrame != null
                && latestWazeClusterFrameSessionGeneration
                == wazeDirectChannel.sessionGeneration()) {
            ensureWazeDirectSession("hud-promoted:" + safeReason(reason));
            int generation = wazeDirectChannel.sessionGeneration();
            promoteExistingDirectRouteForHud(normalized, generation, reason, () -> {
                tbtPublisher.beginRoute(normalized, generation,
                        HudPrefs.isSwitchToTbtOnHudStartEnabled(context), true);
                republishLatestDirectFrame(
                        normalized, "hud-promoted:" + safeReason(reason));
                maybeLaunchWazeSurface("hud-promoted:" + safeReason(reason));
                log("waze existing direct route promoted to HUD");
            });
            return true;
        }
        if (GMapsDirectChannel.PACKAGE_NAME.equals(normalized)
                && gmapsDirectChannel.isRunning() && !gmapsDirectRouteEnded
                && latestGMapsDirectFrame != null
                && latestGMapsDirectFrameSessionGeneration
                == gmapsDirectChannel.sessionGeneration()) {
            ensureGMapsDirectSession("hud-promoted:" + safeReason(reason));
            long generation = gmapsDirectChannel.sessionGeneration();
            promoteExistingDirectRouteForHud(normalized, generation, reason, () -> {
                tbtPublisher.beginRoute(normalized, generation,
                        HudPrefs.isSwitchToTbtOnHudStartEnabled(context), true);
                republishLatestDirectFrame(
                        normalized, "hud-promoted:" + safeReason(reason));
                scheduleGMapsDirectTimeout(generation);
                log("gmaps existing direct route promoted to HUD");
            });
            return true;
        }
        return false;
    }

    private void promoteExistingDirectRouteForHud(String ownerPackage,
            long sessionGeneration, String reason, Runnable publishCachedFrame) {
        VehicleTbtPublisher.HudPromotion promotion =
                tbtPublisher.awaitHudClaim(ownerPackage, sessionGeneration);
        hudOutput.claimDirectOwnerForPromotion(
                ownerPackage, sessionGeneration,
                "hud-promoted:" + safeReason(reason),
                claimed -> handler.post(() -> {
                    // A rejected claim must not let a subsequent TBT frame promote this session.
                    if (!isHudOutputOwner(ownerPackage)
                            || !acceptsDirectPromotionForTest(
                                    claimed, active,
                                    sourceSwitchInProgress || stopInProgress || runtimeReinitInProgress,
                                    activePackage,
                                    directSessionGeneration(ownerPackage),
                                    ownerPackage, sessionGeneration)
                            || !tbtPublisher.confirmHudClaim(promotion)) {
                        log("direct route promotion rejected or stale package="
                                + ownerPackage + " session=" + sessionGeneration
                                + " claimed=" + claimed);
                        return;
                    }
                    publishCachedFrame.run();
                }));
    }

    static boolean acceptsDirectPromotionForTest(boolean claimed, boolean active,
            boolean transitionInProgress, String activePackage, long activeSessionGeneration,
            String ownerPackage, long ownerSessionGeneration) {
        return claimed && active && !transitionInProgress
                && normalizePackage(ownerPackage).equals(normalizePackage(activePackage))
                && activeSessionGeneration == ownerSessionGeneration;
    }

    static boolean shouldRequestDashboardForDirectRouteForTest(
            boolean hudOwner, boolean switchDashboardEnabled) {
        return hudOwner && switchDashboardEnabled;
    }

    private long directSessionGeneration(String packageName) {
        String normalized = normalizePackage(packageName);
        if (WAZE_PACKAGE.equals(normalized)) return wazeDirectChannel.sessionGeneration();
        if (GMapsDirectChannel.PACKAGE_NAME.equals(normalized)) {
            return gmapsDirectChannel.sessionGeneration();
        }
        return -1L;
    }

    private long tbtOwnerGeneration(String packageName, long fallbackGeneration) {
        return tbtOwnerGenerationForTest(
                packageName, tbtPublisher.ownerPackage(),
                tbtPublisher.ownerGeneration(), fallbackGeneration);
    }

    static long tbtOwnerGenerationForTest(String packageName, String ownerPackage,
            long ownerGeneration, long fallbackGeneration) {
        return normalizePackage(packageName).equals(normalizePackage(ownerPackage))
                ? ownerGeneration : fallbackGeneration;
    }

    private static boolean isDirectNavigator(String packageName) {
        String normalized = normalizePackage(packageName);
        return WAZE_PACKAGE.equals(normalized)
                || GMapsDirectChannel.PACKAGE_NAME.equals(normalized);
    }

    private void stopDirectNavigator(String packageName, String reason) {
        if (WAZE_PACKAGE.equals(packageName)) {
            tbtWazeObserver = false;
            closeWazeSurface(reason);
            endWazeDirectSession(reason);
            resetWazeDirectSessionState();
            wazeDirectChannel.stop(reason);
            wazeSurfaceDirectChannel.stop(reason);
            refreshActiveWazeMapSourceMode();
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)) {
            tbtGMapsObserver = false;
            endGMapsDirectSession(reason);
            resetGMapsDirectSessionState();
            gmapsDirectChannel.stop(reason);
        }
    }

    //stops or releases work here so stale capture and HUD output cannot keep running silently.
    private void stopOnMain(String reason, boolean clearHud) {
        WazeStartCoordinator.refreshRuntime(context);
        if (runtimeReinitInProgress) {
            pendingReinitStartPackage = "";
            pendingReinitStartReason = reason;
            log("package reinit will complete without restart reason=" + safeReason(reason));
            return;
        }
        if (sourceSwitchInProgress) {
            pendingSourceSwitchPackage = "";
            pendingSourceSwitchReason = reason;
            log("source switch converted to stop reason=" + safeReason(reason));
            return;
        }
        if (stopInProgress) {
            pendingStopStartPackage = "";
            pendingStopStartReason = "";
            log("stop already in progress reason=" + safeReason(reason));
            return;
        }
        String packageName = activePackage;
        int wazeGeneration = wazeDirectChannel.sessionGeneration();
        long gmapsGeneration = gmapsDirectChannel.sessionGeneration();
        long wazeTbtGeneration = tbtOwnerGeneration(WAZE_PACKAGE, wazeGeneration);
        long gmapsTbtGeneration = tbtOwnerGeneration(
                GMapsDirectChannel.PACKAGE_NAME, gmapsGeneration);
        boolean forceTeardown = "package-replace-hard-reset".equals(
                NavTextNormalizer.lower(normalizeString(reason)));
        boolean retainTbtRoute = !forceTeardown
                && isDirectNavigator(packageName)
                && shouldRetainRouteForTbt(packageName);
        if (isDirectNavigator(packageName)) {
            tbtPublisher.releaseHudPriority(packageName,
                    WAZE_PACKAGE.equals(packageName) ? wazeTbtGeneration : gmapsTbtGeneration,
                    retainTbtRoute, "hud-off");
        }
        if (WAZE_PACKAGE.equals(packageName) && retainTbtRoute) {
            tbtWazeObserver = true;
        } else if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)
                && retainTbtRoute) {
            tbtGMapsObserver = true;
        }
        if (shouldReleaseWazeSurfaceBeforeHudStopForTest(
                WAZE_PACKAGE.equals(packageName), retainTbtRoute,
                wazeSurfaceSourceSelected)) {
            setWazeSurfaceSourceSelected(false,
                    "waze-stop-retain:" + safeReason(reason));
        }
        if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)) {
            cancelGMapsDirectTimeout();
            gmapsDirectTimedOut = false;
        }
        active = false;
        stopInProgress = isDirectNavigator(packageName);
        maneuverLightReading = null;
        surrenderManeuverLight();
        if (WAZE_PACKAGE.equals(packageName)) {
            long teardownToken = advanceTbtLifecycleToken();
            hudOutput.endNavigationOutput(
                    WAZE_PACKAGE, wazeGeneration,
                    "waze-stop:" + safeReason(reason),
                    SystemClock.elapsedRealtime(),
                    () -> handler.post(() -> {
                        if (!acceptsHudStopCallbackForTest(
                                teardownToken, tbtLifecycleToken)) {
                            log("stale waze HUD clear callback ignored token="
                                    + teardownToken + " current=" + tbtLifecycleToken);
                            completeNavigationStop();
                            return;
                        }
                        if (retainTbtRoute && shouldRetainRouteForTbt(WAZE_PACKAGE)) {
                            tbtPublisher.restoreRetainedGuidance(WAZE_PACKAGE, wazeTbtGeneration);
                            log("waze route retained for TBT after HUD stop");
                            completeNavigationStop();
                            return;
                        }
                        handoffOrEndDirectRoute(
                                WAZE_PACKAGE, wazeTbtGeneration,
                                "sender-stop:" + reason, !forceTeardown);
                        stopDirectNavigator(WAZE_PACKAGE, reason);
                        if (!tbtPublisher.isRouteActive()) {
                            confirmTbtTeardown(WAZE_PACKAGE, teardownToken);
                        }
                        completeNavigationStop();
                    }));
        }
        if (GMapsDirectChannel.PACKAGE_NAME.equals(packageName)) {
            long teardownToken = advanceTbtLifecycleToken();
            hudOutput.endNavigationOutput(
                    GMapsDirectChannel.PACKAGE_NAME, gmapsGeneration,
                    "gmaps-stop:" + safeReason(reason),
                    SystemClock.elapsedRealtime(),
                    () -> handler.post(() -> {
                        if (!acceptsHudStopCallbackForTest(
                                teardownToken, tbtLifecycleToken)) {
                            log("stale gmaps HUD clear callback ignored token="
                                    + teardownToken + " current=" + tbtLifecycleToken);
                            completeNavigationStop();
                            return;
                        }
                        if (retainTbtRoute
                                && shouldRetainRouteForTbt(
                                GMapsDirectChannel.PACKAGE_NAME)) {
                            tbtPublisher.restoreRetainedGuidance(
                                    GMapsDirectChannel.PACKAGE_NAME, gmapsTbtGeneration);
                            log("gmaps route retained for TBT after HUD stop");
                            completeNavigationStop();
                            return;
                        }
                        handoffOrEndDirectRoute(
                                GMapsDirectChannel.PACKAGE_NAME, gmapsTbtGeneration,
                                "sender-stop:" + reason, !forceTeardown);
                        stopDirectNavigator(GMapsDirectChannel.PACKAGE_NAME, reason);
                        if (!tbtPublisher.isRouteActive()) {
                            confirmTbtTeardown(
                                    GMapsDirectChannel.PACKAGE_NAME, teardownToken);
                        }
                        completeNavigationStop();
                    }));
        }
        if (!isDirectNavigator(packageName)) {
            hudOutput.selectNavigationSource(
                    HudOutputCoordinator.Source.NONE,
                    reason + (clearHud ? ":clear" : ""));
        }
        log("stopped reason=" + reason);
    }

    private void completeNavigationStop() {
        stopInProgress = false;
        completeHudDemotionObserverRefresh();
        String nextPackage = pendingStopStartPackage;
        String nextReason = pendingStopStartReason;
        pendingStopStartPackage = "";
        pendingStopStartReason = "";
        if (!nextPackage.isEmpty()) {
            startOnMain(nextPackage, nextReason);
        }
        finishStopCompletion();
    }

    private void finishStopCompletion() {
        if (pendingForcedDirectTeardown) {
            pendingForcedDirectTeardown = false;
            try { hardStopDirectNavigatorsForPackageReplace(); }
            catch (RuntimeException error) { log("forced teardown failed " + error); }
        }
        java.util.List<Runnable> completions = new java.util.ArrayList<>(pendingStopCompletions);
        pendingStopCompletions.clear();
        for (Runnable completion : completions) {
            try { completion.run(); }
            catch (RuntimeException error) { log("stop completion failed " + error); }
        }
    }

    private void hardStopDirectNavigatorsForPackageReplace() {
        WazeStartAdmission.PROCESS.invalidate();
        if (tbtPublisher.isRouteActive()) {
            tbtPublisher.endRoute(
                    tbtPublisher.ownerPackage(), tbtPublisher.ownerGeneration(),
                    "package-replace-hard-reset");
        }
        stopDirectNavigator(WAZE_PACKAGE, "package-replace-hard-reset");
        wazeDirectChannel.hardStop("package-replace-hard-reset");
        wazeSurfaceDirectChannel.hardStop("package-replace-hard-reset");
        stopDirectNavigator(
                GMapsDirectChannel.PACKAGE_NAME, "package-replace-hard-reset");
        active = false;
        activePackage = "";
    }

    private void completeHudDemotionObserverRefresh() {
        String packageName = pendingHudDemotionObserverPackage;
        pendingHudDemotionObserverPackage = "";
        if (packageName.isEmpty()) return;
        refreshTbtObserver(packageName);
        log("HUD demotion observer reconciled package=" + packageName);
    }

    //resets stale post-update state before the first new navigation session binds SOME/IP again.
    private void resetRuntimeAfterPackageReplace(String packageName, String reason) {
        WazeStartAdmission.PROCESS.invalidate();
        runtimeReinitInProgress = true;
        pendingReinitStartPackage = packageName;
        pendingReinitStartReason = reason;
        String hudOwner = packageReinitOutputOwnerForTest(
                active, activePackage, tbtPublisher.isRouteActive(),
                tbtPublisher.ownerPackage());
        long hudGeneration = directSessionGeneration(hudOwner);
        String tbtOwner = tbtPublisher.isRouteActive()
                ? tbtPublisher.ownerPackage() : "";
        long tbtGeneration = tbtPublisher.ownerGeneration();
        long teardownToken = advanceTbtLifecycleToken();
        if (isDirectNavigator(hudOwner)) {
            tbtPublisher.releaseHudPriority(hudOwner, tbtGeneration, false, "package-replaced");
        }
        active = false;
        if (isDirectNavigator(hudOwner)) {
            hudOutput.endNavigationOutput(
                    hudOwner, hudGeneration,
                    "package-replaced-reinit", SystemClock.elapsedRealtime(),
                    () -> handler.post(() -> completeRuntimeResetAfterPackageReplace(
                            packageName, reason, tbtOwner, tbtGeneration, teardownToken)));
            return;
        }
        completeRuntimeResetAfterPackageReplace(
                packageName, reason, tbtOwner, tbtGeneration, teardownToken);
    }

    static String packageReinitOutputOwnerForTest(boolean active, String activePackage,
            boolean tbtRouteActive, String tbtOwner) {
        String selected = normalizePackage(activePackage);
        if (active && isDirectNavigator(selected)) return selected;
        String observed = normalizePackage(tbtOwner);
        return tbtRouteActive && isDirectNavigator(observed) ? observed : "";
    }

    private void completeRuntimeResetAfterPackageReplace(String packageName, String reason,
            String tbtOwner, long tbtGeneration, long teardownToken) {
        if (!runtimeReinitInProgress) return;
        if (acceptsHudStopCallbackForTest(teardownToken, tbtLifecycleToken)) {
            tbtPublisher.endRoute(
                    tbtOwner, tbtGeneration, "package-replaced-reinit");
            if (!tbtPublisher.isRouteActive() && isDirectNavigator(tbtOwner)) {
                confirmTbtTeardown(tbtOwner, teardownToken);
            }
        } else {
            log("stale package-reinit terminal callback ignored token="
                    + teardownToken + " current=" + tbtLifecycleToken);
        }
        activePackage = "";
        closeWazeSurface("package-replaced-reinit");
        endWazeDirectSession("package-replaced-reinit");
        resetWazeDirectSessionState();
        wazeDirectChannel.hardStop("package-replaced-reinit");
        wazeSurfaceDirectChannel.hardStop("package-replaced-reinit");
        endGMapsDirectSession("package-replaced-reinit");
        resetGMapsDirectSessionState();
        gmapsDirectChannel.stop("package-replaced-reinit");
        firstNavAfterPackageReplaceAwaitingSomeIp = true;
        firstNavAfterPackageReplaceConnectStartMs = SystemClock.elapsedRealtime();
        log("firstNavStartAfterPackageReplace package=" + packageName
                + " reason=" + safeReason(reason)
                + " reset=runtime,capture,someip");
        NavRuntimePermissionRepair.checkAndRepairAsync(
                context,
                "first-nav-after-package-replace",
                true,
                LocalAdbBridge.AuthorizationPromptMode.NEVER);
        hudOutput.selectNavigationSource(
                HudOutputCoordinator.Source.NONE,
                "package-replaced-reinit");
        hudOutput.resetTransport("package-replaced-reinit");
        finishPackageReinitAndRestart();
    }

    //restarts only after the package-replace transport reset has released stale bindings.
    private void finishPackageReinitAndRestart() {
        if (!runtimeReinitInProgress) {
            return;
        }
        String restartPackage = pendingReinitStartPackage;
        String restartReason = pendingReinitStartReason;
        runtimeReinitInProgress = false;
        pendingReinitStartPackage = "";
        pendingReinitStartReason = "";
        log("package reinit complete restartPackage=" + restartPackage
                + " reason=" + safeReason(restartReason));
        boolean forcedDirectTeardown = pendingForcedDirectTeardown;
        finishStopCompletion();
        if (forcedDirectTeardown) {
            log("package reinit restart suppressed by forced teardown");
        } else {
            startOnMain(restartPackage, restartReason);
        }
    }

    private boolean isCurrentWazeDirectCallback(String ownerPackage,
            int sessionGeneration) {
        return isRuntimeEnabled()
                && (isHudOutputOwner(ownerPackage) || tbtWazeObserver)
                && WAZE_PACKAGE.equals(ownerPackage)
                && wazeDirectChannel.sessionGeneration() == sessionGeneration;
    }

    private boolean isCurrentWazeSurfaceCallback(String ownerPackage,
            int sessionGeneration) {
        return isRuntimeEnabled() && active
                && WAZE_PACKAGE.equals(activePackage)
                && WAZE_PACKAGE.equals(ownerPackage)
                && wazeSurfaceRouteGeneration == wazeRouteGeneration
                && wazeSurfaceDirectChannel.sessionGeneration() == sessionGeneration;
    }

    private boolean isCurrentWazeProbeToken() {
        return wazeDirectChannel.sessionGeneration() == wazeDirectProbeSessionGeneration;
    }

    private boolean isCurrentGMapsTimeoutToken() {
        return gmapsDirectChannel.sessionGeneration() == gmapsDirectTimeoutSessionGeneration;
    }

    private boolean isCurrentGMapsDirectCallback(String ownerPackage,
            long sessionGeneration) {
        return isRuntimeEnabled()
                && (isHudOutputOwner(ownerPackage) || tbtGMapsObserver)
                && GMapsDirectChannel.OWNER_PACKAGE.equals(ownerPackage)
                && gmapsDirectChannel.sessionGeneration() == sessionGeneration;
    }

    private boolean isWazeBridgeSupportedCached() {
        long versionCode = Long.MIN_VALUE;
        long lastUpdateTime = Long.MIN_VALUE;
        try {
            PackageManager packageManager = context.getPackageManager();
            PackageInfo packageInfo = packageManager.getPackageInfo(WAZE_PACKAGE, 0);
            versionCode = packageInfo.getLongVersionCode();
            lastUpdateTime = packageInfo.lastUpdateTime;
        } catch (Throwable error) {
            log("waze capability package metadata unavailable error="
                    + error.getClass().getSimpleName());
        }
        if (cachedWazeBridgeSupported != null
                && cachedWazeVersionCode == versionCode
                && cachedWazeLastUpdateTime == lastUpdateTime) {
            return cachedWazeBridgeSupported;
        }
        boolean supported = WazeRouteLifecycleStore.isBridgeSupported(context);
        cachedWazeVersionCode = versionCode;
        cachedWazeLastUpdateTime = lastUpdateTime;
        cachedWazeBridgeSupported = supported;
        log("waze capability refreshed versionCode=" + versionCode
                + " lastUpdateTime=" + lastUpdateTime + " supported=" + supported);
        return supported;
    }

    //keeps this HUD step isolated so cluster payload behavior stays predictable.
    private void log(String line) {
        String output = line;
        if (firstNavAfterPackageReplaceAwaitingSomeIp
                && (line.startsWith("someip connected:")
                || line.startsWith("bind timeout"))) {
            long ageMs = firstNavAfterPackageReplaceConnectStartMs <= 0L
                    ? -1L
                    : SystemClock.elapsedRealtime() - firstNavAfterPackageReplaceConnectStartMs;
            output = output + " firstNavStartAfterPackageReplace someipConnectMs="
                    + Math.max(0L, ageMs);
            firstNavAfterPackageReplaceAwaitingSomeIp = false;
            firstNavAfterPackageReplaceConnectStartMs = 0L;
        }
        Log.i(TAG, output);
        AppEventLogger.event(context, "nav_live " + output);
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String normalizePackage(String packageName) {
        return packageName == null ? "" : packageName.trim();
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String normalizeString(String value) {
        return value == null ? "" : value.trim();
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String safeReason(String reason) {
        String normalized = normalizeString(reason).toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return "unknown";
        }
        StringBuilder builder = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '-') {
                builder.append(ch);
            } else {
                builder.append('-');
            }
        }
        return builder.toString();
    }

}
