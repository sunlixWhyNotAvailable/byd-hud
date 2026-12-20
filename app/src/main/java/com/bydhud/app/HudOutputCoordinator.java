package com.bydhud.app;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

// Serializes every HUD producer through one SOME/IP owner.
final class HudOutputCoordinator {
    private final com.bydhud.mapcapture.RepeatedFailure transportFailures = new com.bydhud.mapcapture.RepeatedFailure();
    private final com.bydhud.mapcapture.RepeatedFailure protocolFailures = new com.bydhud.mapcapture.RepeatedFailure();
    private final com.bydhud.mapcapture.RepeatedFailure finalClearFailures = new com.bydhud.mapcapture.RepeatedFailure();
    enum Source {
        NONE,
        DIRECT,
        MANUAL
    }

    static final class SpatialOutputState {
        private boolean spatialSent;

        boolean resetRequired(HudSpatialGeometry.Result desired) {
            return spatialSent && desired != null && desired.mode == HudSpatialGeometry.Mode.OFF;
        }

        void recordSuccessfulPayload(DirectTbtPayload.Prepared payload) {
            HudSpatialGeometry.Mode mode = payload == null ? null : payload.spatialMode();
            spatialSent = mode == HudSpatialGeometry.Mode.REAL
                    || mode == HudSpatialGeometry.Mode.SCHEMATIC;
        }

        void recordSuccessfulClear() {
            spatialSent = false;
        }

        boolean spatialSent() { return spatialSent; }
    }

    private static final String TAG = "BydHudOutput";
    private static final long DIRECT_INTERVAL_MS = 100L;
    private static final long DEFAULT_INTERVAL_MS = 1000L;
    private static final long MAP_LIVE_COALESCE_MS = 32L;
    private static final long SOURCE_CLEAR_DELAY_MS = 120L;
    private static final int FINAL_CLEAR_COUNT = 5;
    private static final long FINAL_CLEAR_INTERVAL_MS = 120L;
    private static final long FINAL_STOP_DELAY_MS = 300L;
    private static final long FINAL_CLEAR_TIMEOUT_MS = 6_000L;
    private static final long BIND_RETRY_MS = 200L;
    private static final int BIND_RETRY_LIMIT = 30;
    private static final long BIND_TIMEOUT_MS = BIND_RETRY_MS * BIND_RETRY_LIMIT;
    private static final long DIRECT_LEASE_MS = 15_000L;
    private static final int RESULT_OK = 0;
    private static final int RESULT_NOT_STARTED = 11;
    private static final int RESULT_ALREADY_STARTED = 13;
    private static final long[] PROTOCOL_RETRY_DELAYS_MS = {1_000L, 2_000L, 5_000L};
    private static final long STATS_INTERVAL_MS = 30_000L;

    private static volatile HudOutputCoordinator instance;
    private volatile String vehiclePositionOwner = "";

    static boolean allowsVehiclePosition(String owner) {
        HudOutputCoordinator current = instance;
        return current != null && owner != null && !owner.isEmpty()
                && owner.equals(current.vehiclePositionOwner)
                && !ShanghaiOutputGate.isSuspended();
    }

    static String vehiclePositionOwner(Source active, Source desired, String owner,
            DirectTbtFrame frame, boolean suspended) {
        return active == Source.DIRECT && desired == Source.DIRECT && !suspended
                && frame != null && frame.hasGuidance() ? safe(owner) : "";
    }

    private void updateVehiclePositionOutput() {
        String next = vehiclePositionOwner(activeSource, desiredSource(),
                directOwnerPackage, directFrame, ShanghaiOutputGate.isSuspended());
        if (next.equals(vehiclePositionOwner)) return;
        vehiclePositionOwner = next;
        HudRuntimeService.refreshVehiclePosition();
        VehicleRouteRuntime.changed();
    }

    static synchronized HudOutputCoordinator get(Context context) {
        if (instance == null) {
            instance = new HudOutputCoordinator(context.getApplicationContext());
        }
        return instance;
    }

    /** Reads the existing owner only; never initializes or recovers a transport. */
    static JSONObject configurationSnapshot() throws Exception {
        HudOutputCoordinator current = instance;
        if (current == null) {
            return new JSONObject().put("status", "unavailable")
                    .put("reason", "not_initialized");
        }
        if (Looper.myLooper() == current.worker.getLooper()) {
            return current.configurationSnapshotOnWorker();
        }
        FutureTask<JSONObject> capture = new FutureTask<>(current::configurationSnapshotOnWorker);
        if (!current.worker.post(capture)) {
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
            current.worker.removeCallbacks(capture);
            capture.cancel(false);
        }
    }

    private JSONObject configurationSnapshotOnWorker() throws Exception {
        return new JSONObject().put("status", "ok").put("source", "process_memory")
                .put("capturedElapsedMs", SystemClock.elapsedRealtime())
                .put("coherence", "existing_owner_thread")
                .put("activeOwner", activeSource.name()).put("pendingOwner", pendingSource.name())
                .put("manualEnabled", manualEnabled).put("directEnabled", directEnabled)
                .put("manualMapLiveRunning", manualMapLiveSession != 0L)
                .put("manualMapLiveSession", manualMapLiveSession)
                .put("directOwnerPackage", directOwnerPackage)
                .put("directOwnerSessionGeneration", directOwnerSessionGeneration)
                .put("navigatorMapOwner", mapOwnerPackage)
                .put("navigatorMapMode", navigatorMapMode)
                .put("mapProfileCalibrationSession", mapProfileCalibrationSession)
                .put("navigatorMapRevision", mapRevision)
                .put("navigatorMapPngBytes", navigatorMapPng.length)
                .put("nativeMapClearPending", nativeMapClearPending)
                .put("directFramePresent", directFrame != null)
                .put("boundReferencePresent", client.isBound()).put("bindingPresent", client.hasBinding())
                .put("serviceStarted", serviceStarted).put("generation", generation)
                .put("bindGeneration", bindGeneration).put("bindCheckScheduled", bindCheckScheduled)
                .put("sendScheduled", sendScheduled).put("protocolRetryScheduled", protocolRetryScheduled)
                .put("protocolFailureCount", protocolFailureCount)
                .put("completedNonClearSendCount", sendCount).put("sendFailureCount", sendFailures)
                .put("sendCounterMeaning", "non_clear_calls_returned; failures_also_include_bind_protocol_and_exceptions")
                .put("sendSuccessCount", new JSONObject().put("status", "unsupported")
                        .put("reason", "not_recorded"))
                .put("lastTransportOwner", lastTransportSource.name())
                .put("lastTransportChannel", lastTransportChannel)
                .put("deliverySummary", HudDeliveryStatus.uiStatus())
                .put("lastTransportResult", new JSONObject().put("status", "unsupported")
                        .put("reason", "not_recorded"))
                .put("finalClearInProgress", finalClearInProgress)
                .put("physicalRenderAcknowledgement", "not_available");
    }

    private final Context context;
    private final HandlerThread workerThread = new HandlerThread("BydHudOutput");
    private final Handler worker;
    private final SomeIpHudClient client;
    private final SomeIpTxLog txLog;
    private final NativeSpeedLimitController nativeSpeed;
    private final HudCheckDiagnostics hudCheckDiagnostics = new HudCheckDiagnostics();
    private String mapOwnerPackage = "";
    private long mapOwnerGeneration = Long.MIN_VALUE;
    private HudMapProfile.Source mapOwnerExpectedSource;
    private long mapProfileCalibrationSession;
    private HudMapProfile mapProfileCalibrationDraft;
    private Runnable mapProfileCalibrationChanged;
    private int navigatorMapMode = HudMapSettings.OFF;
    private long mapRevision = -1L;
    private int loggedMapMode = -1;
    private HudMapProfile.Source loggedMapSource;
    private byte[] navigatorMapPng = new byte[0];
    private byte[] nativeMapPayload = new byte[0];
    private boolean nativeMapMayBeVisible;
    private boolean nativeMapClearPending;
    private long nativeMapAttemptAtMs = -1L;
    private byte[] lastNativeMapPayload = new byte[0];

    private boolean manualEnabled;
    private boolean directEnabled;
    private HudState manualState;
    private boolean denzaOemRawPacketMayBeVisible;
    private boolean denzaOemAwaitingRecovery;
    private Runnable denzaOemRecoveryListener;
    private Runnable pendingWriterRetirementCompletion;
    private boolean manualWriterRetirementHeld;
    private DirectTbtFrame manualMapLiveFrame;
    private long manualMapLiveSession;
    private HudMapSettings manualMapLiveSettings;
    private final Object mapLivePublishLock = new Object();
    private HudState pendingMapLiveState;
    private DirectTbtFrame pendingMapLiveFrame;
    private long pendingMapLiveSession;
    private String pendingMapLiveReason = "";
    private volatile long closedMapLiveSession;
    private long lastMapLivePublishSession;
    private boolean mapLivePublishScheduled;
    private HudCheckState preparedHudCheck;
    private HudCheckState lastSentHudCheck;
    private byte[] preparedHudCheckPayload;
    private List<HudCheckPayload.Packet> hudCheckPackets = Collections.emptyList();
    private final Set<Long> hudCheckReadyServices = new LinkedHashSet<>();
    private final Set<Long> hudCheckOwnedServices = new LinkedHashSet<>();
    private final Set<Long> hudCheckActiveTopics = new LinkedHashSet<>();
    private final Set<Long> hudCheckPendingClearTopics = new LinkedHashSet<>();
    private long hudCheckAuxiliarySentAtMs;
    private volatile int hudCheckRoadResult;
    private volatile int hudCheckAuxiliaryResult;
    private volatile boolean hudCheckHasAuxiliary;
    private DirectTbtFrame directFrame;
    private String directSourceRoad = "";
    private volatile Source activeSource = Source.NONE;
    private Source pendingSource = Source.NONE;
    private String pendingReason = "";
    private boolean pendingNeedsClear;
    private long pendingActivationNotBeforeMs;
    private boolean serviceStarted;
    private boolean sendScheduled;
    private boolean protocolRetryScheduled;
    private int protocolFailureCount;
    private int generation;
    private int directCounter;
    private int bindGeneration;
    private long bindDeadlineMs;
    private boolean bindCheckScheduled;
    private long sendCount;
    private long sendFailures;
    private long sendDurationMs;
    private long lastStatsLogMs;
    private DirectTbtFrame preparedDirectFrame;
    private DirectTbtFrame preparedOutputFrame;
    private HudSpatialGeometry.Result preparedSpatialResult;
    private boolean preparedSpatialUsable;
    private boolean preparedSpatialReset;
    private final SpatialOutputState spatialOutputState = new SpatialOutputState();
    private String liveSpatialTxDiagnostic = "";
    private final NativeHudSpeedLimit nativeHudSpeed = new NativeHudSpeedLimit();
    private String nativeHudSpeedDiagnostic = "";
    private String maneuverGeometryDiagnostic = "";
    private DirectTbtPayload.Prepared preparedDirectPayload;
    private DirectTbtPayload.Prepared candidateDirectPayload;
    private DirectTbtPayload.Options preparedDirectOptions;
    private String preparedEtaContext = "";
    private long preparedEtaWallMinute = Long.MIN_VALUE;
    private String preparedEtaCacheKey = "";
    private final EtaStreetTextGate etaStreetTextGate = new EtaStreetTextGate();
    private GMapsDirectChannel.BitmapSelection directBitmapSelection;
    private GMapsDirectChannel.BitmapSelection preparedDirectBitmapSelection;
    private Consumer<String> directBitmapTxLogger;
    private Consumer<String> preparedDirectBitmapTxLogger;
    private String lastBitmapTxDiagnosticKey = "";
    private String directChannel = "waze_direct";
    private Source lastTransportSource = Source.NONE;
    private String lastTransportChannel = "transport";
    private int preparedDirectOptionsRevision = -1;
    private boolean directAlertClearPending;
    private boolean directLossClearPending;
    private boolean directLossClearSent;
    private String directOwnerPackage = "";
    private long directOwnerSessionGeneration = Long.MIN_VALUE;
    private long directGuidanceClearAtMs = Long.MIN_VALUE;
    private long directLeaseDeadlineMs;
    private long pendingDirectReceivedAtMs;
    private String pendingDirectReason = "";
    private long directFirstFrameAtMs;
    private long directServiceReadyAtMs;
    private boolean directFirstPhysicalSendLogged;
    private Runnable pendingFinalClearCompletion;
    private Runnable pendingTransitionClearCompletion;
    private boolean pendingFinalClearSucceeded;
    private boolean finalClearCompletionDispatched;
    private boolean finalClearInProgress;
    private long finalClearStartedAtMs;
    private final Runnable directLeaseExpiry = this::expireDirectLease;

    private final Runnable sendLoop = new Runnable() {
        @Override
        public void run() {
            sendScheduled = false;
            sendActive("loop");
        }
    };

    private final Runnable transportRecovery = new Runnable() {
        @Override
        public void run() {
            if (desiredSource() == Source.NONE) {
                return;
            }
            if (isHudCheckIsolatedManual()) {
                if (pendingSource != Source.NONE) continuePendingTransition(generation);
                else activateDesired("transport-recovery-isolated");
                return;
            }
            if (pendingSource != Source.NONE) {
                continuePendingTransition(generation);
            } else {
                ensureBoundOnWorker("transport-recovery");
            }
        }
    };

    private final Runnable protocolRetry = new Runnable() {
        @Override
        public void run() {
            protocolRetryScheduled = false;
            if (desiredSource() == Source.NONE) {
                return;
            }
            if (isHudCheckIsolatedManual()) {
                if (pendingSource != Source.NONE) continuePendingTransition(generation);
                else activateDesired("protocol-retry-isolated");
                return;
            }
            if (isDenzaOemManual()) {
                recoverDenzaOemProtocol();
                return;
            }
            if (!client.isBound()) {
                ensureBoundOnWorker("protocol-retry");
                return;
            }
            resumeActivation("protocol-retry");
        }
    };

    private HudOutputCoordinator(Context context) {
        this.context = context;
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        nativeSpeed = new NativeSpeedLimitController(context, worker,
                () -> activeSource != Source.NONE && activeSource == desiredSource()
                        && hasFrame(activeSource) && serviceStarted && clientBoundForNative(),
                owner -> {
                    preparedDirectOptionsRevision = -1;
                    if ("manual".equals(owner) && manualMapLiveSession != 0L) {
                        scheduleImmediate("map-live-native-speed-fallback");
                    } else {
                        NavHudLiveSender.onNativeSpeedBitmapChanged(owner);
                    }
                });
        txLog = SomeIpTxLog.get(context);
        client = new SomeIpHudClient(context, new SomeIpHudClient.Listener() {
            @Override
            public void onClientLog(String line) {
                log("someip " + line);
            }

            @Override
            public void onTransportConnected() {
                worker.post(() -> {
                    finishBindAttempt();
                    flushPendingDirectLossClear();
                    resumeActivation("connected");
                });
            }

            @Override
            public void onTransportUnavailable(String reason) {
                worker.post(() -> handleTransportFailure(reason, null));
            }
        });
    }

    boolean isBound() {
        return client.isBound();
    }

    String hudCheckStatus(boolean ukrainian) {
        return hudCheckStatus(ukrainian ? "uk" : "en");
    }

    String hudCheckStatus(String language) {
        String status = "RoadInfo: " + checkResultText(hudCheckRoadResult, language);
        if (hudCheckHasAuxiliary) {
            status += ("uk".equals(language) ? " · Додаткові поля: "
                    : "ru".equals(language) ? " · Дополнительные поля: " : " · Additional fields: ")
                    + checkResultText(hudCheckAuxiliaryResult, language);
        }
        return status;
    }

    private static String checkResultText(int result, String language) {
        if (result > 0) return "uk".equals(language) ? "надіслано" : "ru".equals(language) ? "отправлено" : "sent";
        if (result == -2) return "uk".equals(language) ? "пропущено" : "ru".equals(language) ? "пропущено" : "skipped";
        if (result < 0) return "uk".equals(language) ? "недоступно/помилка" : "ru".equals(language) ? "недоступно/ошибка" : "unavailable/error";
        return "uk".equals(language) ? "очікування" : "ru".equals(language) ? "ожидание" : "waiting";
    }

    private static String checkResultText(int result, boolean ukrainian) {
        if (result > 0) return ukrainian ? "надіслано" : "sent";
        if (result == -2) return ukrainian ? "пропущено" : "skipped";
        if (result < 0) return ukrainian ? "недоступно/помилка" : "unavailable/error";
        return ukrainian ? "очікування" : "waiting";
    }

    void ensureBound(String reason) {
        worker.post(() -> {
            if (isHudCheckIsolatedManual()) return;
            ensureBoundOnWorker(reason);
        });
    }

    void setDenzaOemRecoveryListener(Runnable listener) {
        worker.post(() -> denzaOemRecoveryListener = listener);
    }

    void configureHudCheckOutput(HudCheckState check, String reason) {
        worker.post(() -> {
            HudCheckState previous = manualState == null ? null : manualState.hudCheck;
            if (check == null) {
                if (previous != null) manualState = null;
                clearDenzaOemPreparedState();
                denzaOemAwaitingRecovery = false;
                return;
            }
            boolean sameWriter = previous != null
                    && !HudCheckChannelPolicy.changesWriter(previous, check);
            HudState selected = check.toHudState();
            selected.hudCheck = check;
            manualState = selected;
            if (!sameWriter || previous == null || previous.isDenzaOem() != check.isDenzaOem()) {
                clearDenzaOemPreparedState();
                if (check.isDenzaOem()) denzaOemAwaitingRecovery = false;
            }
            if (check.isDenzaOem() && sameWriter && previous.isDenzaOem()) {
                // Basic/Extended sample changes must not restart or rewind the captured writer.
                if (manualEnabled && check.usesSomeIp() && !client.isBound()) {
                    denzaOemAwaitingRecovery = true;
                }
                return;
            }
            int selectedResult = check.usesSomeIp() ? 0 : -2;
            setHudCheckRoadResult(selectedResult,
                    check.usesSomeIp() ? "sample-selected" : "channel-excluded");
            if (manualEnabled) reconcile(reason);
        });
    }

    void publishDenzaOemRoadInfo(HudCheckState check, DenzaOemRecording.Frame frame,
            String reason, Consumer<Boolean> completion) {
        if (frame == null || check == null) {
            postDenzaOemCompletion(completion, false);
            return;
        }
        worker.post(() -> sendDenzaOemRoadInfoOnWorker(check, frame, reason, completion));
    }

    private void sendDenzaOemRoadInfoOnWorker(HudCheckState check,
            DenzaOemRecording.Frame frame, String reason, Consumer<Boolean> completion) {
        if (!manualEnabled || activeSource != Source.MANUAL || pendingSource != Source.NONE
                || manualState == null || manualState.hudCheck == null
                || !manualState.hudCheck.isDenzaOem() || !check.isDenzaOem()
                || HudCheckChannelPolicy.changesWriter(manualState.hudCheck, check)
                || !manualState.hudCheck.usesSomeIp() || !check.usesSomeIp()) {
            denzaOemAwaitingRecovery = true;
            postDenzaOemCompletion(completion, false);
            return;
        }
        if (!client.isBound()) {
            denzaOemAwaitingRecovery = true;
            ensureBoundOnWorker("denza-oem:" + safe(reason));
            postDenzaOemCompletion(completion, false);
            return;
        }
        long startedAtMs = SystemClock.elapsedRealtime();
        byte[] payload = frame.payload();
        try {
            if (!serviceStarted) {
                int startResult = startService(Source.MANUAL, "hud_check_denza_oem",
                        "denza-oem-start:" + safe(reason));
                if (!isStartReadyResult(startResult)) {
                    logDenzaOemRawResult(frame, reason, startResult,
                            "service-start-result", SystemClock.elapsedRealtime() - startedAtMs);
                    handleProtocolResult("denza-oem start", startResult);
                    denzaOemAwaitingRecovery = true;
                    postDenzaOemCompletion(completion, false);
                    return;
                }
                serviceStarted = true;
            }
            denzaOemRawPacketMayBeVisible = true;
            int result = sendPayload(Source.MANUAL, "hud_check_denza_oem",
                    "denza_oem_recorded_roadinfo", reason, payload);
            long duration = SystemClock.elapsedRealtime() - startedAtMs;
            logDenzaOemRawResult(frame, reason, result, "send-result", duration);
            if (!isPayloadSuccessResult(result)) {
                handleProtocolResult("denza-oem send", result);
                denzaOemAwaitingRecovery = true;
                postDenzaOemCompletion(completion, false);
                return;
            }
            recordPayloadSuccess();
            sendCount++;
            sendDurationMs += duration;
            HudDeliveryStatus.recordNonClearResult(result);
            setHudCheckRoadResult(1, "denza-oem-sequence-" + frame.sourceSequence);
            notifyDenzaOemRecovery("roadinfo-ready");
            postDenzaOemCompletion(completion, true);
        } catch (RemoteException error) {
            sendFailures++;
            logDenzaOemRawFailure(frame, reason, error);
            handleTransportFailure("denza-oem send source=manual", error);
            denzaOemAwaitingRecovery = true;
            postDenzaOemCompletion(completion, false);
        } catch (RuntimeException error) {
            sendFailures++;
            logDenzaOemRawFailure(frame, reason, error);
            handleProtocolException("denza-oem send source=manual", error);
            denzaOemAwaitingRecovery = true;
            postDenzaOemCompletion(completion, false);
        }
    }

    private void logDenzaOemRawResult(DenzaOemRecording.Frame frame, String reason,
            int result, String outcome, long durationMs) {
        log("hud_check oem roadinfo " + outcome + " sequence=" + frame.sourceSequence
                + " offsetNs=" + frame.offsetNanos + " sha256=" + frame.payloadSha256
                + " result=" + result + " durationMs=" + durationMs
                + " reason=" + safe(reason));
    }

    private void logDenzaOemRawFailure(DenzaOemRecording.Frame frame, String reason,
            Throwable error) {
        String detail = "hud_check oem roadinfo exception sequence=" + frame.sourceSequence
                + " offsetNs=" + frame.offsetNanos + " sha256=" + frame.payloadSha256
                + " exception=" + error.getClass().getName() + ":" + safe(error.getMessage())
                + " cause=" + causeSummary(error.getCause()) + " reason=" + safe(reason)
                + " stack=" + Log.getStackTraceString(error);
        Log.e(TAG, detail, error);
        log(detail);
    }

    private static String causeSummary(Throwable cause) {
        if (cause == null) return "none";
        return cause.getClass().getName() + ":" + safe(cause.getMessage());
    }

    private void postDenzaOemCompletion(Consumer<Boolean> completion, boolean success) {
        if (completion != null) completion.accept(success);
    }

    private void clearDenzaOemPreparedState() {
        preparedHudCheck = null;
        preparedHudCheckPayload = null;
        hudCheckPackets = Collections.emptyList();
        hudCheckHasAuxiliary = false;
        hudCheckAuxiliarySentAtMs = 0L;
    }

    void publishManual(HudState state, String reason) {
        HudState copy = state == null ? null : state.copy();
        worker.post(() -> {
            boolean changed = !HudCheckDiagnostics.sampleKey(copy == null ? null : copy.hudCheck)
                    .equals(HudCheckDiagnostics.sampleKey(
                            manualState == null ? null : manualState.hudCheck));
            manualState = copy;
            if (copy != null && copy.hudCheck != null && !copy.hudCheck.usesSomeIp()) {
                setHudCheckRoadResult(-2, "channel-excluded");
            } else if (changed) {
                setHudCheckRoadResult(0, "sample-selected");
            }
            if (activeSource == Source.MANUAL && !isHudCheckIsolatedManual()
                    && !isDenzaOemManual()) {
                scheduleImmediate(reason);
            }
        });
    }

    void publishManualMapLive(HudState state, DirectTbtFrame frame,
            long session, String reason) {
        HudState copy = state == null ? null : state.copy();
        if (copy == null || frame == null || session <= 0L) return;
        boolean newSession;
        synchronized (mapLivePublishLock) {
            if (session <= closedMapLiveSession) return;
            newSession = session > lastMapLivePublishSession;
            lastMapLivePublishSession = Math.max(lastMapLivePublishSession, session);
            pendingMapLiveState = copy;
            pendingMapLiveFrame = frame;
            pendingMapLiveSession = session;
            pendingMapLiveReason = safe(reason);
            if (mapLivePublishScheduled) return;
            mapLivePublishScheduled = true;
        }
        if (!worker.postDelayed(this::drainManualMapLive,
                newSession ? 0L : MAP_LIVE_COALESCE_MS)) {
            synchronized (mapLivePublishLock) { mapLivePublishScheduled = false; }
        }
    }

    void endMapLiveSession(long session, String reason) {
        if (session <= 0L) return;
        synchronized (mapLivePublishLock) {
            closedMapLiveSession = Math.max(closedMapLiveSession, session);
            if (pendingMapLiveSession == session) {
                pendingMapLiveState = null;
                pendingMapLiveFrame = null;
                pendingMapLiveSession = 0L;
                pendingMapLiveReason = "";
            }
        }
        worker.post(() -> clearManualMapLive(session, reason));
    }

    void startMapProfileCalibration(long session, HudMapProfile profile,
            Runnable frameChanged) {
        worker.post(() -> configureMapProfileCalibration(session, profile, frameChanged));
    }

    void updateMapProfileCalibration(long session, HudMapProfile profile,
            Runnable frameChanged) {
        worker.post(() -> {
            if (mapProfileCalibrationSession == session) {
                configureMapProfileCalibration(session, profile, frameChanged);
            }
        });
    }

    private void configureMapProfileCalibration(long session, HudMapProfile profile,
            Runnable frameChanged) {
        if (session <= 0L || profile == null) return;
        boolean sameCapture = mapProfileCalibrationSession == session
                && mapProfileCalibrationDraft != null
                && mapProfileCalibrationDraft.source == profile.source
                && mapOwnerPackage.equals(profile.source.packageName())
                && mapOwnerGeneration == session
                && mapOwnerExpectedSource == profile.source;
        if (!sameCapture && !mapOwnerPackage.isEmpty()) {
            stopNavigatorMap("map-profile-source-change");
        }
        mapProfileCalibrationSession = session;
        mapProfileCalibrationDraft = profile;
        mapProfileCalibrationChanged = frameChanged;
        if (!sameCapture) {
            mapOwnerPackage = profile.source.packageName();
            mapOwnerGeneration = session;
            mapOwnerExpectedSource = profile.source;
            mapRevision = -1L;
            navigatorMapMode = HudPrefs.mapSettings(context).mode;
            String owner = mapOwnerPackage;
            HudMapProfile.Source expectedSource = profile.source;
            NavigatorMapCapture.activate(context, owner, session, expectedSource, () -> {
                worker.post(() -> {
                    if (mapProfileCalibrationSession != session
                            || mapProfileCalibrationDraft == null
                            || mapProfileCalibrationDraft.source != expectedSource
                            || mapOwnerGeneration != session) return;
                    Runnable changed = mapProfileCalibrationChanged;
                    if (changed != null) changed.run();
                    scheduleImmediate("map-profile-frame");
                });
            });
            NavigatorMapCapture.refreshProfiles();
            log("map_profile capture started session=" + session + " source=" + profile.source);
        }
        // activate() and refreshProfiles() both clear transient overrides. Apply the draft
        // last so the next source frame and any retained-frame recrop use the visible values.
        NavigatorMapCapture.setProfileOverride(profile);
        if (sameCapture && frameChanged != null) {
            frameChanged.run();
        }
        preparedDirectOptionsRevision = -1;
        scheduleImmediate("map-profile-update");
    }

    void endMapProfileCalibration(long session, String reason) {
        if (session <= 0L) return;
        worker.post(() -> {
            if (mapProfileCalibrationSession != session) return;
            mapProfileCalibrationSession = 0L;
            mapProfileCalibrationDraft = null;
            mapProfileCalibrationChanged = null;
            NavigatorMapCapture.setProfileOverride(null);
            NavigatorMapCapture.refreshProfiles();
            if (mapOwnerGeneration == session) stopNavigatorMap("map-profile-end:" + reason);
            preparedDirectOptionsRevision = -1;
            log("map_profile capture ended session=" + session + " reason=" + safe(reason));
        });
    }

    private void drainManualMapLive() {
        HudState state;
        DirectTbtFrame frame;
        long session;
        String reason;
        synchronized (mapLivePublishLock) {
            state = pendingMapLiveState;
            frame = pendingMapLiveFrame;
            session = pendingMapLiveSession;
            reason = pendingMapLiveReason;
            pendingMapLiveState = null;
            pendingMapLiveFrame = null;
            pendingMapLiveSession = 0L;
            pendingMapLiveReason = "";
            mapLivePublishScheduled = false;
            if (session <= closedMapLiveSession) return;
        }
        if (state == null || frame == null || session <= closedMapLiveSession
                || session < manualMapLiveSession) return;
        manualState = state;
        manualMapLiveFrame = frame;
        manualMapLiveSession = session;
        HudMapSettings settings = HudPrefs.mapSettings(context);
        if (!settings.equals(manualMapLiveSettings)) {
            manualMapLiveSettings = settings;
            log("map_live settings session=" + session + " reason=" + reason
                    + " " + settings.diagnostics());
        }
        if (activeSource == Source.MANUAL) scheduleImmediate(reason);
    }

    private void clearManualMapLive(long session, String reason) {
        if (manualMapLiveSession != session) return;
        manualMapLiveSession = 0L;
        manualMapLiveFrame = null;
        manualMapLiveSettings = null;
        nativeSpeed.endMapLiveSession(session, reason);
        log("map_live ended session=" + session + " reason=" + safe(reason));
    }

    void setManualEnabled(boolean enabled, String reason) {
        worker.post(() -> {
            boolean started = enabled && !manualEnabled;
            if (enabled) manualWriterRetirementHeld = false;
            if (manualEnabled != enabled) hudCheckDiagnostics.reset();
            manualEnabled = enabled;
            if (started && isHudCheckIsolatedSelection()) {
                setHudCheckRoadResult(-2, "channel-excluded");
            } else if (started) {
                setHudCheckRoadResult(0, "sample-selected");
            }
            if (!enabled) {
                releaseHudCheckAuxiliary(reason);
                preparedHudCheck = null;
                preparedHudCheckPayload = null;
                hudCheckPackets = Collections.emptyList();
                hudCheckHasAuxiliary = false;
                hudCheckRoadResult = 0;
            }
            reconcile(reason);
        });
    }

    void publishDirect(DirectTbtFrame frame, String reason, long receivedAtMs,
            String ownerPackage, long ownerSessionGeneration) {
        publishDirect(frame, reason, receivedAtMs, null, null,
                ownerPackage, ownerSessionGeneration);
    }

    void stopManualOutput(String reason, Runnable completion) {
        worker.post(() -> {
            if (manualMapLiveSession != 0L) {
                long session = manualMapLiveSession;
                synchronized (mapLivePublishLock) {
                    closedMapLiveSession = Math.max(closedMapLiveSession, session);
                }
                clearManualMapLive(session, reason);
            }
            manualEnabled = false;
            hudCheckDiagnostics.reset();
            reconcile(reason, SystemClock.elapsedRealtime(), () -> {
                releaseHudCheckAuxiliary(reason);
                preparedHudCheck = null;
                preparedHudCheckPayload = null;
                hudCheckPackets = Collections.emptyList();
                hudCheckHasAuxiliary = false;
                hudCheckRoadResult = 0;
                runCompletion(completion);
            });
        });
    }

    /** Stops the current manual writer and waits until its source transition is retired. */
    void stopManualOutputForWriterChange(String reason, Runnable completion) {
        worker.post(() -> {
            manualWriterRetirementHeld = true;
            if (manualMapLiveSession != 0L) {
                long session = manualMapLiveSession;
                synchronized (mapLivePublishLock) {
                    closedMapLiveSession = Math.max(closedMapLiveSession, session);
                }
                clearManualMapLive(session, reason);
            }
            manualEnabled = false;
            hudCheckDiagnostics.reset();
            pendingWriterRetirementCompletion = chainCompletions(
                    pendingWriterRetirementCompletion, completion);
            reconcile(reason, SystemClock.elapsedRealtime(), null);
        });
    }

    void completeManualWriterChange(String reason) {
        worker.post(() -> {
            manualWriterRetirementHeld = false;
            reconcile(reason);
        });
    }

    void publishDirect(DirectTbtFrame frame, String reason, long receivedAtMs,
            String ownerPackage, long ownerSessionGeneration, String sourceRoad) {
        publishDirect(frame, reason, receivedAtMs, null, null,
                ownerPackage, ownerSessionGeneration, sourceRoad);
    }

    void publishDirect(DirectTbtFrame frame, String reason, long receivedAtMs,
            GMapsDirectChannel.BitmapSelection bitmapSelection,
            Consumer<String> bitmapTxLogger,
            String ownerPackage, long ownerSessionGeneration) {
        publishDirect(frame, reason, receivedAtMs, bitmapSelection, bitmapTxLogger,
                ownerPackage, ownerSessionGeneration, frame == null ? "" : frame.getRoadText());
    }

    void publishDirect(DirectTbtFrame frame, String reason, long receivedAtMs,
            GMapsDirectChannel.BitmapSelection bitmapSelection,
            Consumer<String> bitmapTxLogger,
            String ownerPackage, long ownerSessionGeneration, String sourceRoad) {
        worker.post(() -> {
            if (!claimDirectOwner(ownerPackage, ownerSessionGeneration)) return;
            if (directGuidanceClearAtMs != Long.MIN_VALUE
                    && (receivedAtMs <= 0L || receivedAtMs < directGuidanceClearAtMs)) {
                log("direct stale frame rejected owner=" + safe(ownerPackage)
                        + " session=" + ownerSessionGeneration
                        + " receivedAtElapsedMs=" + receivedAtMs
                        + " guidanceClearAtElapsedMs=" + directGuidanceClearAtMs);
                return;
            }
            directFrame = frame == null ? DirectTbtFrame.empty()
                    : frame.hasGuidance() ? frame : frame.withoutGuidance();
            updateVehiclePositionOutput();
            directSourceRoad = directFrame.hasGuidance() && sourceRoad != null
                    ? sourceRoad : "";
            preparedDirectFrame = null;
            preparedOutputFrame = null;
            preparedSpatialResult = null;
            preparedSpatialUsable = false;
            preparedSpatialReset = false;
            preparedDirectPayload = null;
            preparedDirectBitmapSelection = null;
            preparedDirectBitmapTxLogger = null;
            directBitmapSelection = directFrame.hasGuidance() ? bitmapSelection : null;
            directBitmapTxLogger = directFrame.hasGuidance() ? bitmapTxLogger : null;
            directChannel = GMapsDirectChannel.OWNER_PACKAGE.equals(safe(ownerPackage))
                    ? "gmaps_direct" : "waze_direct";
            if (directBitmapSelection == null) lastBitmapTxDiagnosticKey = "";
            pendingDirectReceivedAtMs = receivedAtMs;
            pendingDirectReason = safe(reason);
            if (directFirstFrameAtMs <= 0L) {
                directFirstFrameAtMs = receivedAtMs > 0L
                        ? receivedAtMs : SystemClock.elapsedRealtime();
            }
            directLossClearSent = false;
            renewDirectLeaseOnWorker(ownerPackage, ownerSessionGeneration, reason);
            if (activeSource == Source.DIRECT && !sendScheduled) {
                scheduleSend(0L);
            }
        });
    }

    void clearDirectGuidance(String ownerPackage, long ownerSessionGeneration,
            String reason, long nowMs) {
        worker.post(() -> {
            if (!matchesDirectOwner(ownerPackage, ownerSessionGeneration)
                    || !directSelectedOnWorker()) {
                log("direct guidance clear rejected owner=" + safe(ownerPackage)
                        + " session=" + ownerSessionGeneration
                        + " reason=" + safe(reason));
                return;
            }
            long clearedAtMs = nowMs > 0L ? nowMs : SystemClock.elapsedRealtime();
            if (directGuidanceClearAtMs != Long.MIN_VALUE
                    && clearedAtMs < directGuidanceClearAtMs) {
                log("direct guidance clear stale owner=" + safe(ownerPackage)
                        + " session=" + ownerSessionGeneration
                        + " clearedAtElapsedMs=" + clearedAtMs
                        + " currentClearAtElapsedMs=" + directGuidanceClearAtMs);
                return;
            }
            directGuidanceClearAtMs = clearedAtMs;
            directFrame = directFrame == null
                    ? DirectTbtFrame.empty() : directFrame.withoutGuidance();
            updateVehiclePositionOutput();
            directSourceRoad = "";
            preparedDirectFrame = null;
            preparedOutputFrame = null;
            preparedSpatialResult = null;
            preparedSpatialUsable = false;
            preparedSpatialReset = false;
            preparedDirectPayload = null;
            candidateDirectPayload = null;
            preparedDirectOptions = null;
            preparedDirectOptionsRevision = -1;
            preparedEtaContext = "";
            preparedEtaWallMinute = Long.MIN_VALUE;
            preparedEtaCacheKey = "";
            preparedDirectBitmapSelection = null;
            preparedDirectBitmapTxLogger = null;
            directBitmapSelection = null;
            directBitmapTxLogger = null;
            lastBitmapTxDiagnosticKey = "";
            maneuverGeometryDiagnostic = "";
            liveSpatialTxDiagnostic = "";
            resetEtaStreetText("guidance-unavailable:" + safe(reason));
            pendingDirectReceivedAtMs = clearedAtMs;
            pendingDirectReason = "guidance-unavailable:" + safe(reason);
            renewDirectLeaseOnWorker(ownerPackage, ownerSessionGeneration, reason);
            log("direct guidance unavailable owner=" + safe(ownerPackage)
                    + " session=" + ownerSessionGeneration
                    + " reason=" + safe(reason));
            if (activeSource == Source.DIRECT) {
                worker.removeCallbacks(sendLoop);
                sendScheduled = false;
                scheduleImmediate("guidance-unavailable:" + safe(reason));
            }
        });
    }

    void claimDirectOwnerForPromotion(String ownerPackage, long ownerSessionGeneration,
            String reason, Consumer<Boolean> completion) {
        worker.post(() -> {
            DirectPromotionDecision decision = directPromotionDecision(
                    directSelectedOnWorker(), directOwnerPackage,
                    directOwnerSessionGeneration, ownerPackage, ownerSessionGeneration);
            if (decision == DirectPromotionDecision.REPLACE_DORMANT) {
                invalidateDirectOwnerOnWorker("promotion:" + reason);
            }
            boolean claimed = decision != DirectPromotionDecision.REJECT
                    && claimDirectOwner(ownerPackage, ownerSessionGeneration);
            log("direct promotion owner=" + safe(ownerPackage)
                    + " session=" + ownerSessionGeneration
                    + " decision=" + decision
                    + " reason=" + safe(reason));
            runCompletion(completion, claimed);
        });
    }

    void clearDirectAlertAndRepublish(String ownerPackage, long ownerSessionGeneration,
            DirectTbtFrame frame, String reason, long receivedAtMs, String sourceRoad) {
        worker.post(() -> {
            if (!matchesDirectOwner(ownerPackage, ownerSessionGeneration)
                    || frame == null || (!directEnabled
                    && activeSource != Source.DIRECT
                    && pendingSource != Source.DIRECT)) {
                return;
            }
            directFrame = frame;
            updateVehiclePositionOutput();
            directSourceRoad = sourceRoad == null ? "" : sourceRoad;
            preparedDirectFrame = null;
            preparedDirectPayload = null;
            directBitmapSelection = null;
            directBitmapTxLogger = null;
            lastBitmapTxDiagnosticKey = "";
            pendingDirectReceivedAtMs = receivedAtMs;
            pendingDirectReason = safe(reason);
            directAlertClearPending = requiresAlertClear(
                    DirectTbtPayload.Options.from(context).presentation.separateWarning());
            renewDirectLeaseOnWorker(ownerPackage, ownerSessionGeneration, reason);
            if (activeSource == Source.DIRECT) {
                worker.removeCallbacks(sendLoop);
                sendScheduled = false;
                scheduleImmediate(reason);
            }
        });
    }

    static boolean requiresAlertClear(boolean separateWarning) {
        // An empty auxiliary region replaces its previous pixels in the next full
        // plane; a global clear would unnecessarily blank live route guidance.
        return !separateWarning;
    }

    void selectNavigationSource(Source source, String reason) {
        selectNavigationSource(source, reason, "", -1L);
    }

    void selectNavigationSource(Source source, String reason,
            String ownerPackage, long ownerSessionGeneration) {
        if (source != Source.DIRECT && source != Source.NONE) {
            throw new IllegalArgumentException("navigation source=" + source);
        }
        worker.post(() -> {
            if (source == Source.DIRECT
                    && !matchesDirectOwner(ownerPackage, ownerSessionGeneration)) {
                log("direct source rejected owner=" + safe(ownerPackage)
                        + " session=" + ownerSessionGeneration);
                return;
            }
            if (source != Source.DIRECT) {
                invalidateDirectOwnerOnWorker("source=" + source + " reason=" + reason);
            }
            directEnabled = source == Source.DIRECT;
            if (source != Source.DIRECT) {
                directAlertClearPending = false;
                lastBitmapTxDiagnosticKey = "";
            }
            if (source == Source.NONE) {
                directFrame = null;
                directBitmapSelection = null;
                directBitmapTxLogger = null;
            }
            reconcile(reason);
        });
    }

    void endDirectOutput(String ownerPackage, long ownerSessionGeneration,
            String reason, long detectedAtMs) {
        endDirectOutput(ownerPackage, ownerSessionGeneration, reason, detectedAtMs, null);
    }

    void endDirectOutput(String ownerPackage, long ownerSessionGeneration,
            String reason, long detectedAtMs, Runnable firstClearCompletion) {
        worker.post(() -> {
            endDirectOutputOnWorker(ownerPackage, ownerSessionGeneration, reason,
                    detectedAtMs, firstClearCompletion, false);
        });
    }

    void endNavigationOutput(String ownerPackage, long ownerSessionGeneration,
            String reason, long detectedAtMs, Runnable firstClearCompletion) {
        worker.post(() -> {
            boolean directSelected = directSelectedOnWorker();
            if (directSelected) {
                endDirectOutputOnWorker(ownerPackage, ownerSessionGeneration, reason,
                        detectedAtMs, firstClearCompletion, true);
                return;
            }
            invalidateDirectOwnerOnWorker("navigation-end:" + reason);
            reconcile(reason, detectedAtMs, firstClearCompletion);
        });
    }

    private void endDirectOutputOnWorker(String ownerPackage, long ownerSessionGeneration,
            String reason, long detectedAtMs, Runnable firstClearCompletion,
            boolean administrativeStop) {
        if (!directSelectedOnWorker()) {
            invalidateDormantDirectOwnerOnWorker(
                    ownerPackage, ownerSessionGeneration, "end:" + reason);
            logAsync("direct end ignored reason=" + safe(reason)
                    + " detectedAtElapsedMs=" + detectedAtMs);
            reconcile(reason, detectedAtMs, firstClearCompletion);
            return;
        }
        if (!claimDirectOwner(ownerPackage, ownerSessionGeneration)) {
            logAsync("direct end rejected owner=" + safe(ownerPackage)
                    + " session=" + ownerSessionGeneration
                    + " reason=" + safe(reason));
            if (!administrativeStop) return;
            if (!shouldClearForAdministrativeStopForTest(
                    directOwnerPackage, ownerPackage)) {
                logAsync("direct administrative stop skipped; owner already moved current="
                        + safe(directOwnerPackage) + " requested=" + safe(ownerPackage));
                runCompletion(firstClearCompletion);
                return;
            }
            logAsync("direct administrative stop continuing with current output reason="
                    + safe(reason));
        }
        long now = SystemClock.elapsedRealtime();
        logAsync("direct end accepted reason=" + safe(reason)
                + " detectedAtElapsedMs=" + detectedAtMs
                + " workerHandoffMs=" + Math.max(0L, now - detectedAtMs));
        directEnabled = false;
        directFrame = null;
        preparedDirectFrame = null;
        preparedDirectPayload = null;
        directBitmapSelection = null;
        preparedDirectBitmapSelection = null;
        directBitmapTxLogger = null;
        preparedDirectBitmapTxLogger = null;
        lastBitmapTxDiagnosticKey = "";
        directAlertClearPending = false;
        directLossClearPending = false;
        directLossClearSent = false;
        pendingDirectReceivedAtMs = 0L;
        pendingDirectReason = "";
        invalidateDirectOwnerOnWorker("end:" + reason);
        reconcile(reason, detectedAtMs, firstClearCompletion);
    }

    void renewDirectLease(String ownerPackage, long ownerSessionGeneration, String reason) {
        worker.post(() -> {
            if (!matchesDirectOwner(ownerPackage, ownerSessionGeneration)) return;
            renewDirectLeaseOnWorker(ownerPackage, ownerSessionGeneration, reason);
        });
    }

    void clearDirectFrameForLoss(String ownerPackage, long ownerSessionGeneration,
            String reason, long detectedAtMs) {
        worker.post(() -> clearDirectFrameForLossOnWorker(
                ownerPackage, ownerSessionGeneration, reason, detectedAtMs));
    }

    void clearDirectFrameForSupersedingSession(String ownerPackage,
            long newSessionGeneration, String reason, long detectedAtMs) {
        worker.post(() -> {
            String owner = safe(ownerPackage);
            long previousSessionGeneration = directOwnerSessionGeneration;
            if (!shouldClearForSupersedingDirectSession(
                    directSelectedOnWorker(), directOwnerPackage,
                    previousSessionGeneration, owner, newSessionGeneration)) {
                return;
            }
            clearDirectFrameForLossOnWorker(
                    owner, previousSessionGeneration, reason, detectedAtMs);
        });
    }

    void resetTransport(String reason) {
        worker.post(() -> {
            Runnable interruptedCompletion = takePendingClearCompletions();
            generation++;
            cancelScheduledWork();
            stopServiceAndUnbind(reason);
            activeSource = Source.NONE;
            pendingSource = Source.NONE;
            pendingReason = "";
            pendingNeedsClear = false;
            pendingActivationNotBeforeMs = 0L;
            serviceStarted = false;
            directAlertClearPending = false;
            invalidateDirectOwnerOnWorker("transport-reset:" + reason);
            lastBitmapTxDiagnosticKey = "";
            HudDeliveryStatus.reset();
            runCompletion(interruptedCompletion);
            reconcile("reset:" + reason);
        });
    }

    void shutdown(String reason) {
        worker.post(() -> {
            // A repeated shutdown must not cut short the already bounded terminal clear.
            if (finalClearInProgress && desiredSource() == Source.NONE) {
                log("shutdown joined final clear reason=" + reason);
                return;
            }
            boolean interruptedClear = finalClearInProgress
                    || pendingFinalClearCompletion != null
                    || pendingTransitionClearCompletion != null;
            Runnable interruptedCompletion = takePendingClearCompletions();
            manualEnabled = false;
            hudCheckDiagnostics.reset();
            releaseHudCheckAuxiliary(reason);
            directEnabled = false;
            manualState = null;
            directFrame = null;
            directBitmapSelection = null;
            directBitmapTxLogger = null;
            lastBitmapTxDiagnosticKey = "";
            directAlertClearPending = false;
            denzaOemAwaitingRecovery = false;
            invalidateDirectOwnerOnWorker("shutdown:" + reason);
            if (interruptedClear) {
                generation++;
                cancelScheduledWork();
                stopServiceAndUnbind(reason);
                activeSource = Source.NONE;
                pendingSource = Source.NONE;
                pendingReason = "";
                pendingNeedsClear = false;
                pendingActivationNotBeforeMs = 0L;
                HudDeliveryStatus.reset();
                runCompletion(interruptedCompletion);
            } else {
                reconcile(reason);
            }
        });
    }

    private void reconcile(String reason) {
        reconcile(reason, 0L, null);
    }

    private void reconcile(String reason, long endDetectedAtMs) {
        reconcile(reason, endDetectedAtMs, null);
    }

    private void reconcile(String reason, long endDetectedAtMs,
            Runnable firstClearCompletion) {
        Source target = desiredSource();
        updateVehiclePositionOutput();
        boolean isolatedHudCheckTarget = target == Source.MANUAL
                && isHudCheckIsolatedManual();
        if (pendingSource == Source.NONE && target == activeSource) {
            if (target == Source.NONE && (finalClearInProgress
                    || pendingFinalClearCompletion != null)) {
                if (finalClearCompletionDispatched) {
                    runCompletion(firstClearCompletion);
                } else {
                    pendingFinalClearCompletion = chainCompletions(
                            pendingFinalClearCompletion, firstClearCompletion);
                }
                return;
            }
            runCompletion(firstClearCompletion);
            if (isolatedHudCheckTarget && client.hasBinding()) {
                if (denzaOemRawPacketMayBeVisible) {
                    sendDenzaOemOwnedClearBestEffort(target,
                            "writer-retire:" + safe(reason));
                }
                stopServiceAndUnbind("hud-check-isolated:" + reason);
            }
            if (target == Source.NONE && client.hasBinding()) {
                stopServiceAndUnbind(reason);
                HudDeliveryStatus.reset();
            } else if (target == Source.NONE) {
                dispatchWriterRetirementCompletion();
            }
            return;
        }
        if (pendingSource == target && target != Source.NONE) {
            pendingTransitionClearCompletion = chainCompletions(
                    pendingTransitionClearCompletion, firstClearCompletion);
            if (!pendingNeedsClear) completeTransitionClear();
            return;
        }
        int transitionGeneration = ++generation;
        cancelScheduledWork();
        boolean unfinishedFinalClear = pendingFinalClearCompletion != null;
        Runnable carriedCompletion = chainCompletions(
                pendingFinalClearCompletion, pendingTransitionClearCompletion);
        pendingFinalClearCompletion = null;
        pendingTransitionClearCompletion = null;
        finalClearInProgress = false;
        finalClearStartedAtMs = 0L;
        Runnable clearCompletion = chainCompletions(carriedCompletion, firstClearCompletion);
        Source previous = activeSource;
        boolean previousHudCheckIsolated = previous == Source.MANUAL
                && isHudCheckIsolatedSelection();
        resetEtaStreetText("source-transition");
        boolean stillNeedsClear = pendingNeedsClear || unfinishedFinalClear;
        long existingBarrierDeadline = pendingActivationNotBeforeMs;
        activeSource = Source.NONE;
        pendingSource = Source.NONE;
        pendingReason = "";
        pendingNeedsClear = false;
        pendingActivationNotBeforeMs = 0L;
        HudDeliveryStatus.reset();
        if (target == Source.NONE && previousHudCheckIsolated) {
            pendingFinalClearCompletion = clearCompletion;
            pendingFinalClearSucceeded = true;
            finalClearCompletionDispatched = false;
            finalClearInProgress = false;
            finalClearStartedAtMs = 0L;
            stopServiceAndUnbind("isolated-manual-stop:" + safe(reason));
            HudDeliveryStatus.reset();
            releaseFinalClearCompletionOnce();
            return;
        }
        if (target == Source.NONE) {
            pendingFinalClearCompletion = clearCompletion;
            pendingFinalClearSucceeded = false;
            finalClearCompletionDispatched = false;
            finalClearInProgress = previous != Source.NONE;
            finalClearStartedAtMs = finalClearInProgress
                    ? SystemClock.elapsedRealtime() : 0L;
            beginFinalStop(previous, reason, transitionGeneration, 1, endDetectedAtMs);
            return;
        }
        pendingTransitionClearCompletion = clearCompletion;
        pendingSource = target;
        pendingReason = reason;
        // A pure HUD Check target does not need SomeIP, but a previously active
        // SomeIP writer still has to retire its RoadInfo before it is unbound.
        pendingNeedsClear = !previousHudCheckIsolated
                && (previous != Source.NONE || stillNeedsClear);
        if ((isolatedHudCheckTarget || previousHudCheckIsolated)
                && (previous != Source.NONE || client.hasBinding())) {
            if (!pendingNeedsClear && denzaOemRawPacketMayBeVisible && client.isBound()) {
                sendDenzaOemOwnedClearBestEffort(previous,
                        "writer-retire:" + safe(reason));
            }
            // Retire an isolated writer immediately. A previous SomeIP writer
            // instead goes through its bounded terminal clear before unbinding.
            if (!pendingNeedsClear) {
                stopServiceAndUnbind("hud-check-isolated:" + reason);
            }
        }
        if (!pendingNeedsClear) {
            pendingActivationNotBeforeMs = existingBarrierDeadline;
        } else if (isolatedHudCheckTarget) {
            worker.postDelayed(() -> {
                if (transitionGeneration != generation || pendingSource != Source.MANUAL
                        || !pendingNeedsClear || !isHudCheckIsolatedManual()) return;
                log("hud_check previous SomeIP cleanup unconfirmed after timeout; target="
                        + manualState.hudCheck.channel + " reason=" + safe(reason));
                cancelScheduledWork();
                stopServiceAndUnbind("isolated-retirement-timeout:" + safe(reason));
                pendingNeedsClear = false;
                pendingActivationNotBeforeMs = 0L;
                completeTransitionClear();
                finishPendingTransition(transitionGeneration);
            }, FINAL_CLEAR_TIMEOUT_MS);
        }
        continuePendingTransition(transitionGeneration);
    }

    private void continuePendingTransition(int transitionGeneration) {
        if (transitionGeneration != generation || pendingSource == Source.NONE) {
            return;
        }
        if (desiredSource() != pendingSource) {
            reconcile("pending-target-changed");
            return;
        }
        if (protocolRetryScheduled) {
            return;
        }
        if (!pendingNeedsClear) {
            completeTransitionClear();
            long remainingMs = pendingActivationNotBeforeMs - SystemClock.elapsedRealtime();
            if (remainingMs > 0L) {
                worker.postDelayed(
                        () -> finishPendingTransition(transitionGeneration),
                        remainingMs);
                return;
            }
            finishPendingTransition(transitionGeneration);
            return;
        }
        if (!client.isBound()) {
            ensureBoundOnWorker("transition-clear");
            return;
        }
        if (!sendTransitionClear()) {
            return;
        }
        pendingNeedsClear = false;
        completeTransitionClear();
        pendingActivationNotBeforeMs =
                SystemClock.elapsedRealtime() + SOURCE_CLEAR_DELAY_MS;
        HudDeliveryStatus.reset();
        worker.postDelayed(
                () -> finishPendingTransition(transitionGeneration),
                SOURCE_CLEAR_DELAY_MS);
    }

    private void finishPendingTransition(int transitionGeneration) {
        if (transitionGeneration != generation || pendingSource == Source.NONE) {
            return;
        }
        Source target = pendingSource;
        String reason = pendingReason;
        if (desiredSource() != target) {
            reconcile("pending-target-changed");
            return;
        }
        pendingSource = Source.NONE;
        pendingReason = "";
        pendingNeedsClear = false;
        pendingActivationNotBeforeMs = 0L;
        activeSource = target;
        dispatchWriterRetirementCompletion();
        activateDesired(reason);
    }

    private void activateDesired(String reason) {
        if (pendingSource != Source.NONE) {
            continuePendingTransition(generation);
            return;
        }
        Source target = desiredSource();
        if (target == Source.NONE) {
            return;
        }
        activeSource = target;
        updateVehiclePositionOutput();
        if (target == Source.MANUAL && isHudCheckIsolatedManual()) {
            HudDeliveryStatus.reset();
            setHudCheckRoadResult(-2, "channel-excluded");
            return;
        }
        if (target == Source.MANUAL && isDenzaOemManual()) {
            if (!client.isBound()) {
                denzaOemAwaitingRecovery = true;
                ensureBoundOnWorker(reason);
            } else {
                notifyDenzaOemRecovery("output-owner-ready:" + safe(reason));
            }
            return;
        }
        if (!client.isBound()) {
            ensureBoundOnWorker(reason);
        }
        if (target == Source.DIRECT && directLossClearPending) {
            if (!client.isBound()) {
                return;
            }
            flushPendingDirectLossClear();
            if (directLossClearPending) return;
        }
        if (!clearDeferredOemImage(target, reason)) return;
        if (!hasFrame(target)) {
            HudDeliveryStatus.reset();
            log("waiting source=" + target + " reason=" + reason);
            return;
        }
        if (!client.isBound()) return;
        scheduleImmediate(reason);
    }

    private Source desiredSource() {
        return manualWriterRetirementHeld ? Source.NONE
                : chooseSource(manualEnabled, directEnabled);
    }

    static Source chooseSource(boolean manual, boolean direct) {
        if (manual) return Source.MANUAL;
        if (direct) return Source.DIRECT;
        return Source.NONE;
    }

    private boolean hasFrame(Source source) {
        if (source == Source.MANUAL) {
            return manualState != null;
        }
        if (source == Source.DIRECT) {
            return directFrame != null;
        }
        return false;
    }

    private void ensureBoundOnWorker(String reason) {
        if (isHudCheckIsolatedManual() && !pendingNeedsClear) return;
        if (client.isBound()) {
            finishBindAttempt();
            flushPendingDirectLossClear();
            resumeActivation(reason);
            return;
        }
        if (!client.hasBinding()) {
            beginBindAttempt(reason);
            return;
        }
        scheduleBindCheck(bindGeneration);
    }

    private void beginBindAttempt(String reason) {
        int attemptGeneration = ++bindGeneration;
        bindDeadlineMs = SystemClock.elapsedRealtime() + BIND_TIMEOUT_MS;
        bindCheckScheduled = false;
        client.bind();
        log("bind requested generation=" + attemptGeneration + " reason=" + reason);
        scheduleBindCheck(attemptGeneration);
    }

    private void scheduleBindCheck(int attemptGeneration) {
        if (bindCheckScheduled || attemptGeneration != bindGeneration) return;
        bindCheckScheduled = true;
        worker.postDelayed(() -> checkBindAttempt(attemptGeneration), BIND_RETRY_MS);
    }

    private void checkBindAttempt(int attemptGeneration) {
        if (attemptGeneration != bindGeneration) return;
        bindCheckScheduled = false;
        if (desiredSource() == Source.NONE
                && activeSource == Source.NONE
                && pendingSource == Source.NONE) {
            finishBindAttempt();
            return;
        }
        if (client.isBound()) {
            finishBindAttempt();
            resumeActivation("bind-ready");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (bindDeadlineReachedForTest(bindDeadlineMs, now)) {
            HudDeliveryStatus.recordFailure();
            log("bind timeout generation=" + attemptGeneration
                    + " elapsedMs=" + BIND_TIMEOUT_MS);
            if (manualEnabled) setHudCheckRoadResult(-1, "bind-timeout");
            client.unbind();
            finishBindAttempt();
            worker.postDelayed(transportRecovery, DEFAULT_INTERVAL_MS);
            return;
        }
        scheduleBindCheck(attemptGeneration);
    }

    private void finishBindAttempt() {
        bindDeadlineMs = 0L;
        bindCheckScheduled = false;
    }

    static boolean bindDeadlineReachedForTest(long deadlineMs, long nowMs) {
        return deadlineMs > 0L && nowMs >= deadlineMs;
    }

    private void resumeActivation(String reason) {
        if (pendingSource != Source.NONE) {
            continuePendingTransition(generation);
        } else {
            activateDesired(reason);
        }
    }

    private void scheduleImmediate(String reason) {
        if (isHudCheckIsolatedManual() || isDenzaOemManual()) return;
        if (protocolRetryScheduled) {
            return;
        }
        if (activeSource == Source.DIRECT && sendScheduled) {
            return;
        }
        worker.removeCallbacks(sendLoop);
        sendScheduled = true;
        worker.post(sendLoop);
        if (!reason.startsWith("loop")) {
            log("send scheduled source=" + activeSource + " reason=" + reason);
        }
    }

    private void scheduleSend(long delayMs) {
        if (isHudCheckIsolatedManual() || isDenzaOemManual() || protocolRetryScheduled
                || activeSource == Source.NONE
                || !hasFrame(activeSource)) {
            return;
        }
        worker.removeCallbacks(sendLoop);
        sendScheduled = true;
        worker.postDelayed(sendLoop, Math.max(0L, delayMs));
    }

    void resumeAfterShanghai() {
        worker.post(() -> {
            reconcile("shanghai-finished");
            scheduleImmediate("shanghai-finished");
        });
    }

    private void sendActive(String reason) {
        updateVehiclePositionOutput();
        if (isHudCheckIsolatedManual() || isDenzaOemManual()) return;
        if (ShanghaiOutputGate.isSuspended()) {
            nativeSpeed.stop("shanghai");
            stopNavigatorMap("shanghai");
            if (mapProfileCalibrationSession != 0L) {
                NavHudLiveSender.stopMapProfile("shanghai-active");
            }
            scheduleSend(1000L);
            return;
        }
        Source source = activeSource;
        if (source == Source.NONE || source != desiredSource() || !hasFrame(source)) {
            stopNavigatorMap("no-active-output");
            return;
        }
        if (source == Source.MANUAL && manualMapLiveSession != 0L
                && !mapLiveOutputAllowed(manualMapLiveSession)) {
            if (manualMapLiveSession == mapProfileCalibrationSession) {
                NavHudLiveSender.stopMapProfile("output-gate");
            } else {
                NavHudLiveSender.stopMapLiveIfRunning("output-gate");
            }
            return;
        }
        if (!client.isBound()) {
            ensureBoundOnWorker("send-" + reason);
            return;
        }
        long startedAt = SystemClock.elapsedRealtime();
        try {
            if (!serviceStarted) {
                int startResult = startService(source, channelFor(source), reason);
                if (!isStartReadyResult(startResult)) {
                    handleProtocolResult("start source=" + source, startResult);
                    return;
                }
                serviceStarted = true;
                if (source == Source.DIRECT) {
                    directServiceReadyAtMs = SystemClock.elapsedRealtime();
                }
                log("service ready source=" + source + " result=" + startResult);
            }
            if (!clearDeferredOemImage(source, reason)) return;
            refreshNavigatorMap(source);
            flushNativeMapClear(reason, false);
            if (source == Source.DIRECT && directLossClearPending) {
                if (!sendRequiredClear("direct producer loss", source, "direct_loss_clear")) {
                    return;
                }
                directLossClearPending = false;
                directLossClearSent = true;
            }
            if (source == Source.DIRECT && directAlertClearPending) {
                if (requiresAlertClear(DirectTbtPayload.Options.from(context)
                        .presentation.separateWarning()) && !sendRequiredClear(
                        "direct alert preference disabled", source, "alert_clear")) {
                    return;
                }
                directAlertClearPending = false;
            }
            byte[] payload = buildPayload(source);
            HudCheckState hudCheck = source == Source.MANUAL && manualMapLiveSession == 0L
                    && manualState != null ? manualState.hudCheck : null;
            boolean comparisonClear = HudCheckPayload.needsComparisonClear(lastSentHudCheck, hudCheck);
            if (comparisonClear || HudCheckPayload.needsManeuverClear(lastSentHudCheck, hudCheck)) {
                byte[] clear = comparisonClear
                        ? HudCheckPayload.buildComparisonClear(context, lastSentHudCheck)
                        : HudCheckPayload.buildManeuverClear(context, hudCheck);
                String clearAction = comparisonClear ? "comparison_clear" : "maneuver_bitmap_clear";
                int clearResult = sendPayload(source, channelFor(source),
                        clearAction, reason, clear);
                log("hud_check " + clearAction + " from=" + HudCheckDiagnostics.sampleKey(lastSentHudCheck)
                        + " to=" + HudCheckDiagnostics.sampleKey(hudCheck)
                        + " result=" + clearResult);
                if (!isPayloadSuccessResult(clearResult)) {
                    handleProtocolResult(clearAction, clearResult);
                    return;
                }
                // Keep a successful transition clear consumed if the next payload needs a retry.
                lastSentHudCheck = null;
            }
            int result = sendPayload(source, channelFor(source), "payload", reason,
                    payload);
            long duration = SystemClock.elapsedRealtime() - startedAt;
            sendCount++;
            sendDurationMs += duration;
            HudDeliveryStatus.recordNonClearResult(result);
            if (!isPayloadSuccessResult(result)) {
                if (source == Source.MANUAL) {
                    recordHudCheck("roadinfo-send", -1, "result:" + result);
                }
                handleProtocolResult("send source=" + source, result);
                return;
            }
            recordPayloadSuccess();
            lastSentHudCheck = hudCheck;
            if (source == Source.DIRECT) {
                spatialOutputState.recordSuccessfulPayload(preparedDirectPayload);
                logLiveSpatialTx(preparedDirectPayload);
            }
            publishNativeMap(reason);
            if (source == Source.MANUAL && manualMapLiveSession != 0L) {
                nativeSpeed.refreshMapLive(manualMapLiveSession,
                        HudMapLiveFixture.SPEED_LIMIT_KPH,
                        mapProfileCalibrationSession == manualMapLiveSession);
            } else {
                nativeSpeed.refresh(source == Source.DIRECT ? directOwnerPackage : "manual",
                        source == Source.DIRECT ? directOwnerSessionGeneration : generation,
                        source == Source.DIRECT ? DirectSpeedLimitStore.snapshot(directOwnerPackage).getKph() : 0);
            }
            if (source == Source.MANUAL && manualState.hudCheck != null) {
                setHudCheckRoadResult(1, "sent");
                publishHudCheckAuxiliary(reason);
            } else if (!hudCheckPendingClearTopics.isEmpty()) {
                releaseHudCheckAuxiliary("hud-check-late-clear");
            }
            if (source == Source.DIRECT) {
                etaStreetTextGate.onSent(preparedDirectPayload.displayText(),
                        SystemClock.elapsedRealtime());
                logEtaStreetTextTransition();
                emitBitmapTxAfterSuccess(SystemClock.elapsedRealtime());
            }
            maybeLogStats(source, payload.length, duration);
            if (source == Source.DIRECT) {
                long sentAtMs = SystemClock.elapsedRealtime();
                if (!directFirstPhysicalSendLogged && directFirstFrameAtMs > 0L) {
                    long serviceReadyAtMs = directServiceReadyAtMs > 0L
                            ? directServiceReadyAtMs : sentAtMs;
                    log("direct first_physical_send firstFrameToServiceReadyMs="
                            + Math.max(0L, serviceReadyAtMs - directFirstFrameAtMs)
                            + " serviceReadyToSendMs="
                            + Math.max(0L, sentAtMs - serviceReadyAtMs)
                            + " firstFrameToSendMs="
                            + Math.max(0L, sentAtMs - directFirstFrameAtMs));
                    directFirstPhysicalSendLogged = true;
                }
                if (pendingDirectReceivedAtMs > 0L) {
                    if (AppEventLogger.routine(context, "hud.emitted_frame")) log("direct emitted_frame_first_send reason=" + pendingDirectReason
                            + " elapsedMs=" + Math.max(0L,
                            SystemClock.elapsedRealtime() - pendingDirectReceivedAtMs));
                    pendingDirectReceivedAtMs = 0L;
                    pendingDirectReason = "";
                }
                directCounter = (directCounter + 1) & 0xff;
            }
            scheduleSend(source == Source.DIRECT ? DIRECT_INTERVAL_MS : DEFAULT_INTERVAL_MS);
        } catch (RemoteException e) {
            sendFailures++;
            handleTransportFailure("send source=" + source, e);
        } catch (RuntimeException e) {
            handleProtocolException("send source=" + source, e);
        }
    }

    private void refreshNavigatorMap(Source source) {
        int mode = preparedDirectOptions != null
                && preparedDirectOptionsRevision == HudPrefs.outputOptionsRevision()
                ? preparedDirectOptions.mapSettings.mode : HudPrefs.mapSettings(context).mode;
        boolean profileCalibration = source == Source.MANUAL
                && manualMapLiveSession > 0L
                && manualMapLiveSession == mapProfileCalibrationSession
                && mapProfileCalibrationDraft != null;
        String owner = profileCalibration ? mapProfileCalibrationDraft.source.packageName()
                : directOwnerPackage;
        long ownerGeneration = profileCalibration ? mapProfileCalibrationSession
                : directOwnerSessionGeneration;
        HudMapProfile.Source expectedSource = profileCalibration
                ? mapProfileCalibrationDraft.source : null;
        boolean eligible = profileCalibration
                ? source == desiredSource() && mapLiveOutputAllowed(manualMapLiveSession)
                : source == Source.DIRECT && source == desiredSource()
                && directFrame != null && !HudPrefs.isUserShutdownActive(context)
                && !ShanghaiOutputGate.isSuspended()
                && (mode == HudMapSettings.NATIVE || mode == HudMapSettings.EXPERIMENTAL)
                && ("com.waze".equals(owner)
                    || GMapsDirectChannel.PACKAGE_NAME.equals(owner));
        eligible &= mode == HudMapSettings.NATIVE || mode == HudMapSettings.EXPERIMENTAL;
        if (!eligible) {
            stopNavigatorMap("output-gate");
            return;
        }
        if (!mapOwnerPackage.equals(owner) || mapOwnerGeneration != ownerGeneration
                || mapOwnerExpectedSource != expectedSource) {
            stopNavigatorMap("owner-change");
            mapOwnerPackage = owner;
            mapOwnerGeneration = ownerGeneration;
            mapOwnerExpectedSource = expectedSource;
            String activeOwner = mapOwnerPackage;
            long session = mapOwnerGeneration;
            NavigatorMapCapture.activate(context, activeOwner, session, expectedSource, () ->
                    worker.post(() -> {
                        if (!activeOwner.equals(mapOwnerPackage)
                                || session != mapOwnerGeneration
                                || mapOwnerExpectedSource != expectedSource) return;
                        if (profileCalibration
                                && mapProfileCalibrationSession == session
                                && mapProfileCalibrationDraft != null
                                && mapProfileCalibrationDraft.source == expectedSource) {
                            Runnable changed = mapProfileCalibrationChanged;
                            if (changed != null) changed.run();
                        }
                        // Map callbacks must not accelerate or restart the RoadInfo loop.
                        refreshNavigatorMap(activeSource);
                        flushNativeMapClear("navigator-map-frame", false);
                        publishNativeMap("navigator-map-frame");
                    }));
            if (profileCalibration
                    && mapProfileCalibrationSession == session
                    && mapProfileCalibrationDraft != null
                    && mapProfileCalibrationDraft.source == expectedSource) {
                // Output-source handoffs stop NavigatorMapCapture. Reapply the current
                // unsaved calibration draft whenever the manual owner reacquires it.
                NavigatorMapCapture.setProfileOverride(mapProfileCalibrationDraft);
            }
            log("navigator_map started owner=" + activeOwner + " session=" + session
                    + " expectedSource=" + expectedSource);
        }
        if (navigatorMapMode != mode) {
            if (navigatorMapMode == HudMapSettings.NATIVE && nativeMapMayBeVisible) {
                nativeMapClearPending = true;
                nativeMapAttemptAtMs = -1L;
            }
            navigatorMapMode = mode;
            preparedDirectOptionsRevision = -1;
        }
        NavigatorMapCapture.Snapshot snapshot = NavigatorMapCapture.snapshot();
        if (mapRevision != snapshot.revision()) {
            boolean hadFrame = navigatorMapPng.length != 0;
            boolean initial = mapRevision < 0;
            mapRevision = snapshot.revision();
            byte[] frame = snapshot.png();
            navigatorMapPng = expectedSource == null || snapshot.source() == expectedSource
                    ? frame : new byte[0];
            nativeMapPayload = navigatorMapPng.length == 0 ? new byte[0]
                    : HudMapImage.nativePayload(navigatorMapPng);
            preparedDirectOptionsRevision = -1;
            if (navigatorMapPng.length == 0 && nativeMapMayBeVisible) {
                nativeMapClearPending = true;
                nativeMapAttemptAtMs = -1L;
            }
            if (AppEventLogger.routine(context, "navigator_map_frame") || initial
                    || hadFrame != (navigatorMapPng.length != 0) || mode != loggedMapMode
                    || loggedMapSource != snapshot.source()) {
                log("navigator_map content revision=" + mapRevision + " bytes="
                        + navigatorMapPng.length + " mode=" + mode + " source=" + snapshot.source());
            }
            loggedMapMode = mode;
            loggedMapSource = snapshot.source();
        }
    }

    private void stopNavigatorMap(String reason) {
        if (!mapOwnerPackage.isEmpty()) {
            NavigatorMapCapture.stop(reason);
            log("navigator_map stopped owner=" + mapOwnerPackage + " reason=" + safe(reason));
            mapOwnerPackage = "";
            mapOwnerGeneration = Long.MIN_VALUE;
            mapOwnerExpectedSource = null;
            mapRevision = -1L;
            navigatorMapPng = new byte[0];
            nativeMapPayload = new byte[0];
            preparedDirectOptionsRevision = -1;
        }
        navigatorMapMode = HudMapSettings.OFF;
        if (nativeMapMayBeVisible && !nativeMapClearPending) {
            nativeMapClearPending = true;
            nativeMapAttemptAtMs = -1L;
        }
        flushNativeMapClear(reason, false);
    }

    private void publishNativeMap(String reason) {
        if (!serviceStarted || !client.isBound() || ShanghaiOutputGate.isSuspended()) return;
        boolean manualCalibration = activeSource == Source.MANUAL
                && manualMapLiveSession != 0L
                && manualMapLiveSession == mapProfileCalibrationSession;
        if ((activeSource != Source.DIRECT && !manualCalibration)
                || navigatorMapMode != HudMapSettings.NATIVE
                || nativeMapPayload.length == 0 || nativeMapClearPending) return;
        long now = SystemClock.elapsedRealtime();
        long interval = java.util.Arrays.equals(lastNativeMapPayload, nativeMapPayload)
                ? NavigatorMapSessionState.IDLE_INTERVAL_MS : NavigatorMapSessionState.FAST_INTERVAL_MS;
        interval = Math.max(interval, 1000L / HudPrefs.mapUpdateRateHz(context));
        if (nativeMapAttemptAtMs >= 0L && now - nativeMapAttemptAtMs < interval) return;
        nativeMapAttemptAtMs = now;
        lastNativeMapPayload = nativeMapPayload;
        // An uncertain write may have reached the receiver; retain ownership for cleanup.
        nativeMapMayBeVisible = true;
        sendNativeMap(nativeMapPayload, "map_frame", reason);
    }

    private void flushNativeMapClear(String reason, boolean force) {
        if (!nativeMapClearPending || !serviceStarted || !client.isBound()
                || ShanghaiOutputGate.isSuspended()) return;
        long now = SystemClock.elapsedRealtime();
        if (!force && nativeMapAttemptAtMs >= 0L
                && now - nativeMapAttemptAtMs < DEFAULT_INTERVAL_MS) return;
        nativeMapAttemptAtMs = now;
        if (sendNativeMap(HudMapImage.nativePayload(null), "map_clear", reason)) {
            nativeMapClearPending = false;
            nativeMapMayBeVisible = false;
            lastNativeMapPayload = new byte[0];
        }
    }

    private boolean sendNativeMap(byte[] payload, String kind, String reason) {
        if (isHudCheckIsolatedSelection() && !"map_clear".equals(kind)) return false;
        long startedAt = SystemClock.elapsedRealtime();
        Integer result = null;
        String error = "";
        try {
            result = client.sendToTopic(SomeIpHudClient.HUD_TOPIC_8003, payload);
            return isPayloadSuccessResult(result);
        } catch (RemoteException | RuntimeException failure) {
            error = failure.getClass().getSimpleName() + ":" + safe(failure.getMessage());
            return false;
        } finally {
            txLog.recordSend("direct", "navigator_map", SomeIpHudClient.HUD_TOPIC_8003,
                    kind, reason, payload, result, error,
                    startedAt, mapOwnerPackage, mapOwnerGeneration);
            log("navigator_map " + kind + " result=" + result + " bytes=" + payload.length
                    + " error=" + error + " reason=" + safe(reason));
        }
    }

    void onSpeedLimitModeChanged(int mode) {
        worker.post(() -> {
            if (mode != HudPrefs.SPEED_LIMIT_NATIVE_HUD) resetNativeHudSpeed("mode-exit");
            if (mode != HudPrefs.SPEED_LIMIT_NATIVE) nativeSpeed.stop("mode-changed");
            preparedDirectFrame = null;
        });
    }

    private DirectTbtFrame nativeHudFrame(DirectTbtFrame frame, DirectTbtPayload.Options options) {
        if (frame == null) return null;
        int incoming = frame.getSpeedLimit().getKph();
        int limit = nativeHudSpeed.update(options.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE_HUD,
                directOwnerPackage, directOwnerSessionGeneration, incoming);
        if (options.speedLimitMode != HudPrefs.SPEED_LIMIT_NATIVE_HUD) return frame;
        String diagnostic = "owner=" + directOwnerPackage + " session=" + directOwnerSessionGeneration
                + " inputKph=" + incoming + " outputKph=" + limit
                + " source=" + (incoming > 0 ? "navigator" : limit > 0 ? "retained" : "unavailable");
        if (!diagnostic.equals(nativeHudSpeedDiagnostic)) {
            nativeHudSpeedDiagnostic = diagnostic;
            log("native_hud_speed " + diagnostic);
        }
        return incoming == limit ? frame : frame.withSpeedLimit(
                new DirectTbtFrame.SpeedLimit(limit, limit, "km/h", 0L));
    }

    private void resetNativeHudSpeed(String reason) {
        nativeHudSpeed.reset();
        preparedOutputFrame = null;
        if (!nativeHudSpeedDiagnostic.isEmpty()) {
            log("native_hud_speed reset reason=" + reason);
            nativeHudSpeedDiagnostic = "";
        }
    }

    private byte[] buildPayload(Source source) {
        if (source == Source.DIRECT) {
            int optionsRevision = HudPrefs.outputOptionsRevision();
            long nowWallTimeMs = System.currentTimeMillis();
            long nowElapsedMs = SystemClock.elapsedRealtime();
            HudSpatialGeometry.Result spatial = VehicleRouteRuntime.snapshot(
                    directOwnerPackage, nowElapsedMs);
            if (spatial == null) spatial = HudSpatialGeometry.Result.off();
            boolean spatialUsable = spatial.usableAt(nowElapsedMs);
            boolean resetSpatial = spatialOutputState.resetRequired(spatial);
            long wallMinute = HudEtaResolver.epochMinute(nowWallTimeMs);
            boolean sourceChanged = candidateDirectPayload == null
                    || preparedDirectFrame != directFrame
                    || preparedDirectOptionsRevision != optionsRevision;
            boolean geometryChanged = !sameSpatialResult(preparedSpatialResult,
                    preparedSpatialUsable, spatial, spatialUsable)
                    || preparedSpatialReset != resetSpatial;
            if (!sourceChanged && preparedEtaWallMinute != wallMinute) {
                DirectTbtPayload.Options current = DirectTbtPayload.Options.from(context);
                sourceChanged = current.nativeEta24Hour != preparedDirectOptions.nativeEta24Hour;
            }
            if (sourceChanged) {
                preparedDirectFrame = directFrame;
                preparedDirectOptionsRevision = optionsRevision;
                preparedDirectOptions = NativeSpeedLimitController.outputOptions(context, directOwnerPackage)
                        .withMapPng(navigatorMapMode == HudMapSettings.EXPERIMENTAL
                                ? navigatorMapPng : null);
                preparedOutputFrame = nativeHudFrame(directFrame, preparedDirectOptions);
                preparedEtaContext = etaStreetContext(preparedDirectOptions,
                        HudPrefs.transliterationMode(context));
            }
            if (sourceChanged || geometryChanged || preparedEtaWallMinute != wallMinute) {
                String etaCacheKey = DirectTbtPayload.etaCacheKey(
                        preparedOutputFrame, preparedDirectOptions, nowWallTimeMs);
                if (sourceChanged || geometryChanged || !etaCacheKey.equals(preparedEtaCacheKey)) {
                    candidateDirectPayload = DirectTbtPayload.prepareLive(
                            preparedOutputFrame, preparedDirectOptions, nowWallTimeMs,
                            nowElapsedMs, spatial, resetSpatial);
                    logManeuverGeometry(directOwnerPackage, directOwnerSessionGeneration,
                            candidateDirectPayload);
                    preparedDirectPayload = null;
                    preparedSpatialResult = spatial;
                    preparedSpatialUsable = spatialUsable;
                    preparedSpatialReset = resetSpatial;
                    preparedDirectBitmapSelection = directBitmapSelection;
                    preparedDirectBitmapTxLogger = directBitmapTxLogger;
                }
                preparedEtaWallMinute = wallMinute;
                preparedEtaCacheKey = etaCacheKey;
            }
            String displayText = etaStreetTextGate.select(candidateDirectPayload.displayText(),
                    directSourceRoad, preparedEtaContext,
                    preparedDirectOptions.presentation.waitForFullText
                            && candidateDirectPayload.hasStreetEta(),
                    SystemClock.elapsedRealtime());
            logEtaStreetTextTransition();
            if (preparedDirectPayload == null
                    || !displayText.equals(preparedDirectPayload.displayText())) {
                preparedDirectPayload = candidateDirectPayload.withDisplayText(displayText);
            }
            return preparedDirectPayload.build(directCounter);
        }
        if (manualMapLiveSession != 0L && manualMapLiveFrame != null) {
            DirectTbtPayload.Options options = NativeSpeedLimitController.outputOptions(context, "manual")
                    .withMapCalibration(mapProfileCalibrationSession != manualMapLiveSession)
                    .withMapPng(mapProfileCalibrationSession == manualMapLiveSession
                            && HudPrefs.mapSettings(context).mode == HudMapSettings.EXPERIMENTAL
                            ? navigatorMapPng : null);
            DirectTbtPayload.Prepared prepared = DirectTbtPayload.prepareDiagnostic(
                    manualMapLiveFrame, options, options.png, options.nativeManeuver);
            logManeuverGeometry("map-live", manualMapLiveSession, prepared);
            return prepared.build(0);
        }
        HudState state = manualState.copy();
        if (state.hudCheck != null) {
            if (!sameHudCheckPayload(state.hudCheck, preparedHudCheck)) {
                hudCheckPendingClearTopics.addAll(hudCheckActiveTopics);
                hudCheckActiveTopics.clear();
                preparedHudCheck = state.hudCheck;
                if (preparedHudCheck.isLiveCheck()) {
                    DirectTbtPayload.Prepared prepared = HudCheckPayload.prepareLive(context, preparedHudCheck);
                    preparedHudCheckPayload = prepared.build(0);
                    logManeuverGeometry("hud-check-baseline:" + preparedHudCheck.liveScenarioKey(), generation, prepared);
                } else {
                    preparedHudCheckPayload = HudCheckPayload.buildRoadInfo(context, preparedHudCheck);
                }
                hudCheckPackets = HudCheckPayload.auxiliaryPackets(context, preparedHudCheck);
                hudCheckHasAuxiliary = !hudCheckPackets.isEmpty();
                hudCheckAuxiliarySentAtMs = 0L;
                hudCheckAuxiliaryResult = 0;
            }
            return preparedHudCheckPayload;
        }
        state = HudDisplayPolicy.apply(
                state,
                HudPrefs.isSmallDistanceClampEnabled(context));
        HudOutputPreferences.apply(context, state);
        return HudRoadPayload.build(state);
    }

    static boolean sameSpatialResult(HudSpatialGeometry.Result first,
            boolean firstUsable, HudSpatialGeometry.Result second, boolean secondUsable) {
        if (first == second) return firstUsable == secondUsable;
        if (first == null || second == null || firstUsable != secondUsable
                || first.mode != second.mode || first.identity != second.identity
                || first.stepSerial != second.stepSerial
                || !safe(first.reason).equals(safe(second.reason))
                || first.origin != second.origin) return false;
        if (first.header == null) return second.header == null;
        return first.header.sameSnapshot(second.header);
    }

    private void setHudCheckRoadResult(int result, String reason) {
        recordHudCheck("roadinfo", result, reason);
        if (hudCheckRoadResult == result) return;
        hudCheckRoadResult = result;
        MainActivity.publishSharedUiStateChange();
    }

    private boolean isDenzaOemManual() {
        return manualEnabled && manualState != null && manualState.hudCheck != null
                && manualState.hudCheck.isDenzaOem();
    }

    private boolean isHudCheckIsolatedSelection() {
        return manualState != null && manualState.hudCheck != null
                && !manualState.hudCheck.usesSomeIp();
    }

    private boolean isHudCheckIsolatedManual() {
        return manualEnabled && isHudCheckIsolatedSelection();
    }

    private void notifyDenzaOemRecovery(String reason) {
        if (!denzaOemAwaitingRecovery || !isDenzaOemManual()
                || !manualState.hudCheck.usesSomeIp()) return;
        denzaOemAwaitingRecovery = false;
        log("hud_check oem recovery_ready reason=" + safe(reason));
        Runnable listener = denzaOemRecoveryListener;
        if (listener != null) listener.run();
    }

    private void recoverDenzaOemProtocol() {
        if (!isDenzaOemManual() || !manualState.hudCheck.usesSomeIp()) return;
        if (pendingSource != Source.NONE) {
            continuePendingTransition(generation);
            return;
        }
        if (!client.isBound()) {
            denzaOemAwaitingRecovery = true;
            ensureBoundOnWorker("denza-oem-protocol-recovery");
            return;
        }
        if (activeSource != Source.MANUAL || desiredSource() != Source.MANUAL) {
            denzaOemAwaitingRecovery = true;
            resumeActivation("denza-oem-protocol-recovery");
            return;
        }
        if (!serviceStarted) {
            try {
                int result = startService(Source.MANUAL, "hud_check_denza_oem",
                        "denza-oem-protocol-recovery");
                if (!isStartReadyResult(result)) {
                    handleProtocolResult("denza-oem recovery start", result);
                    denzaOemAwaitingRecovery = true;
                    return;
                }
                serviceStarted = true;
            } catch (RemoteException error) {
                String detail = "hud_check oem recovery service start failed exception="
                        + error.getClass().getName() + ":" + safe(error.getMessage())
                        + " stack=" + Log.getStackTraceString(error);
                Log.e(TAG, detail, error);
                log(detail);
                denzaOemAwaitingRecovery = true;
                handleTransportFailure("denza-oem recovery start", error);
                return;
            } catch (RuntimeException error) {
                String detail = "hud_check oem recovery service start failed exception="
                        + error.getClass().getName() + ":" + safe(error.getMessage())
                        + " stack=" + Log.getStackTraceString(error);
                Log.e(TAG, detail, error);
                log(detail);
                denzaOemAwaitingRecovery = true;
                handleProtocolException("denza-oem recovery start", error);
                return;
            }
        }
        notifyDenzaOemRecovery("protocol-retry-ready");
    }

    private byte[] buildClearPayload() {
        if (!denzaOemRawPacketMayBeVisible) return DirectTbtPayload.buildClear();
        HudGraphicPayload.setContext(context);
        byte[] blankManeuver = HudGraphicPayload.buildOemTurnPng(
                HudState.TURN_BITMAP_BLANK_SOURCE_ID);
        if (blankManeuver == null || blankManeuver.length == 0) {
            throw new IllegalStateException("Denza OEM maneuver image clear is unavailable");
        }
        return DirectTbtPayload.buildClear(new byte[0], blankManeuver);
    }

    private boolean clearDeferredOemImage(Source source, String reason) {
        if (!denzaOemRawPacketMayBeVisible) return true;
        if (!client.isBound()) return false;
        try {
            if (!serviceStarted) {
                int result = startService(source, channelFor(source), "denza-oem-deferred-clear");
                if (!isStartReadyResult(result)) {
                    handleProtocolResult("denza-oem deferred clear start", result);
                    return false;
                }
                serviceStarted = true;
            }
            return sendRequiredClear(reason, source, "denza_oem_deferred_clear");
        } catch (RemoteException error) {
            log("denza-oem deferred clear failed stack=" + Log.getStackTraceString(error));
            handleTransportFailure("denza-oem deferred clear", error);
        } catch (RuntimeException error) {
            log("denza-oem deferred clear failed stack=" + Log.getStackTraceString(error));
            handleProtocolException("denza-oem deferred clear", error);
        }
        return false;
    }

    private long sendDenzaOemOwnedClearBestEffort(Source source, String reason) {
        if (!denzaOemRawPacketMayBeVisible || !client.isBound()) return -1L;
        return sendClearBestEffort(reason, source, "denza_oem_maneuver_clear");
    }

    private void dispatchWriterRetirementCompletion() {
        Runnable completion = pendingWriterRetirementCompletion;
        pendingWriterRetirementCompletion = null;
        runCompletion(completion);
    }

    private void logManeuverGeometry(String owner, long session, DirectTbtPayload.Prepared payload) {
        String key = "owner=" + owner + " session=" + session
                + " f28=" + payload.nativeManeuver() + " " + payload.geometryDiagnostics();
        if (key.equals(maneuverGeometryDiagnostic)) return;
        maneuverGeometryDiagnostic = key;
        log("maneuver_geometry prepared " + key + " distance=" + payload.distanceMeters());
    }

    private void logLiveSpatialTx(DirectTbtPayload.Prepared payload) {
        if (payload == null || payload.spatialMode() == null) return;
        String key = "mode=" + (payload.spatialReset() ? "reset"
                : payload.spatialMode().name().toLowerCase(java.util.Locale.ROOT))
                + " " + payload.geometryDiagnostics();
        if (key.equals(liveSpatialTxDiagnostic)) return;
        liveSpatialTxDiagnostic = key;
        log("maneuver_geometry tx " + key);
    }

    private void recordHudCheck(String plane, int result, String reason) {
        if (!manualEnabled || manualState == null) return;
        String line = hudCheckDiagnostics.changed(manualState.hudCheck, plane, result, reason);
        if (line != null) log(line);
    }

    static boolean sameHudCheckPayload(HudCheckState first, HudCheckState second) {
        if (first == null || second == null || first.mode != second.mode) return false;
        return (first.mode != HudCheckState.Mode.EXTENDED || first.extendedIndex == second.extendedIndex)
                && first.format == second.format
                && first.codeTable == second.codeTable
                && first.maneuverIndex == second.maneuverIndex
                && first.laneIndex == second.laneIndex
                && first.distanceIndex == second.distanceIndex
                && first.streetIndex == second.streetIndex
                && first.maneuverBitmap == second.maneuverBitmap
                && first.laneBitmap == second.laneBitmap
                && first.transliterate == second.transliterate
                && first.streetTestDestination == second.streetTestDestination
                && first.streetTestGuidePoint == second.streetTestGuidePoint
                && first.streetTestMapState == second.streetTestMapState
                && first.streetTestRoadClass == second.streetTestRoadClass
                && first.channel == second.channel
                && first.addSomeIp == second.addSomeIp
                && first.isDenzaOem() == second.isDenzaOem();
    }

    private void publishHudCheckAuxiliary(String reason) {
        if (isHudCheckIsolatedSelection()) return;
        long now = SystemClock.elapsedRealtime();
        if (hudCheckAuxiliarySentAtMs > 0L
                && now - hudCheckAuxiliarySentAtMs < DEFAULT_INTERVAL_MS) return;
        if (hudCheckAuxiliarySentAtMs > 0L && preparedHudCheck != null) {
            // A held sample still needs fresh protocol timestamps (e.g. light countdown).
            hudCheckPackets = HudCheckPayload.auxiliaryPackets(context, preparedHudCheck);
        }
        hudCheckAuxiliarySentAtMs = now;
        boolean success = flushHudCheckAuxiliaryClears(reason);
        if (success) {
            for (HudCheckPayload.Packet packet : hudCheckPackets) {
                if (!ensureHudCheckService(packet.serviceId, reason)) {
                    success = false;
                    continue;
                }
                // Remember even an uncertain write: it may have reached the vehicle.
                hudCheckActiveTopics.add(packet.topicId);
                success &= sendHudCheckPacket(packet, "hud_check", reason);
            }
        }
        hudCheckHasAuxiliary = !hudCheckPackets.isEmpty()
                || !hudCheckPendingClearTopics.isEmpty();
        int outcome = success ? 1 : -1;
        if (hudCheckHasAuxiliary) {
            recordHudCheck("auxiliary", outcome, success ? "sent" : "service-or-send-failed");
        }
        if (hudCheckAuxiliaryResult != outcome) {
            hudCheckAuxiliaryResult = outcome;
            MainActivity.publishSharedUiStateChange();
        }
    }

    private boolean ensureHudCheckService(long serviceId, String reason) {
        if (isHudCheckIsolatedSelection()) return false;
        if (serviceId == SomeIpHudClient.HUD_NAVI_INFO_SERVICE_ID) return serviceStarted;
        if (hudCheckReadyServices.contains(serviceId)) return true;
        if (!client.isBound()) return false;
        long startedAt = SystemClock.elapsedRealtime();
        String detail = reason + " service=0x" + Long.toHexString(serviceId);
        try {
            int result = client.startAuxiliaryService(serviceId);
            txLog.recordLifecycle("service_start", "manual", "hud_check_aux", detail,
                    result, "", SystemClock.elapsedRealtime() - startedAt);
            recordHudCheck("aux-service-" + Long.toHexString(serviceId),
                    isStartReadyResult(result) ? 1 : -1, "start-result:" + result);
            if (!isStartReadyResult(result)) return false;
            hudCheckReadyServices.add(serviceId);
            // Do not stop an already-running provider owned by another application.
            if (result == RESULT_OK) hudCheckOwnedServices.add(serviceId);
            return true;
        } catch (RemoteException | RuntimeException error) {
            String stack = Log.getStackTraceString(error);
            recordHudCheck("aux-service-" + Long.toHexString(serviceId),
                    -1, "start-" + error.getClass().getSimpleName());
            txLog.recordLifecycle("service_start", "manual", "hud_check_aux", detail,
                    null, error.getClass().getSimpleName() + ":" + safe(error.getMessage())
                            + " stack=" + stack,
                    SystemClock.elapsedRealtime() - startedAt);
            Log.e(TAG, "hud_check auxiliary service start failed " + detail, error);
            log("hud_check auxiliary service start failed " + detail + " stack=" + stack);
            return false;
        }
    }

    private boolean sendHudCheckPacket(HudCheckPayload.Packet packet, String kind,
            String reason) {
        if (isHudCheckIsolatedSelection()) return false;
        long startedAt = SystemClock.elapsedRealtime();
        try {
            if (packet.topicId == SomeIpHudClient.HUD_TOPIC_8003) {
                // The diagnostic now owns this plane, including uncertain writes.
                nativeMapMayBeVisible = false;
                nativeMapClearPending = false;
            }
            int result = client.sendToTopic(packet.topicId, packet.payload);
            recordHudCheck("aux-topic-" + Long.toHexString(packet.topicId) + ":" + kind,
                    isPayloadSuccessResult(result) ? 1 : -1, "send-result:" + result);
            txLog.recordSend("manual", "hud_check_aux", packet.topicId, kind, reason,
                    packet.payload, result, "", startedAt, "manual", generation);
            if (resultMarksServiceUnstarted(result)) {
                hudCheckReadyServices.remove(packet.serviceId);
                hudCheckOwnedServices.remove(packet.serviceId);
            }
            return isPayloadSuccessResult(result);
        } catch (RemoteException | RuntimeException error) {
            String stack = Log.getStackTraceString(error);
            recordHudCheck("aux-topic-" + Long.toHexString(packet.topicId) + ":" + kind,
                    -1, "send-" + error.getClass().getSimpleName());
            hudCheckReadyServices.remove(packet.serviceId);
            hudCheckOwnedServices.remove(packet.serviceId);
            txLog.recordSend("manual", "hud_check_aux", packet.topicId, kind, reason,
                    packet.payload, null,
                    error.getClass().getSimpleName() + ":" + safe(error.getMessage())
                            + " stack=" + stack,
                    startedAt, "manual", generation);
            Log.e(TAG, "hud_check auxiliary send failed kind=" + kind
                    + " topic=0x" + Long.toHexString(packet.topicId)
                    + " reason=" + safe(reason), error);
            log("hud_check auxiliary send failed kind=" + kind
                    + " topic=0x" + Long.toHexString(packet.topicId)
                    + " reason=" + safe(reason) + " stack=" + stack);
            return false;
        }
    }

    private boolean flushHudCheckAuxiliaryClears(String reason) {
        if (isHudCheckIsolatedSelection()) {
            hudCheckPendingClearTopics.clear();
            return true;
        }
        if (hudCheckPendingClearTopics.isEmpty()) return true;
        if (!client.isBound()) return false;
        List<HudCheckPayload.Packet> clears = HudCheckPayload.clearAuxiliaryPackets();
        for (long topic : new ArrayList<>(hudCheckPendingClearTopics)) {
            boolean found = false;
            boolean success = true;
            for (HudCheckPayload.Packet packet : clears) {
                if (packet.topicId != topic) continue;
                found = true;
                success &= ensureHudCheckService(packet.serviceId, reason)
                        && sendHudCheckPacket(packet, "hud_check_clear", reason);
            }
            if (found && success) hudCheckPendingClearTopics.remove(topic);
        }
        return hudCheckPendingClearTopics.isEmpty();
    }

    private void releaseHudCheckAuxiliary(String reason) {
        if (isHudCheckIsolatedSelection()) {
            if (!hudCheckActiveTopics.isEmpty() || !hudCheckPendingClearTopics.isEmpty()
                    || !hudCheckOwnedServices.isEmpty()) {
                log("hud_check auxiliary cleanup skipped channel="
                        + manualState.hudCheck.channel + " reason=" + safe(reason));
            }
            hudCheckActiveTopics.clear();
            hudCheckPendingClearTopics.clear();
            hudCheckOwnedServices.clear();
            hudCheckReadyServices.clear();
            hudCheckPackets = Collections.emptyList();
            hudCheckHasAuxiliary = false;
            hudCheckAuxiliarySentAtMs = 0L;
            return;
        }
        hudCheckPendingClearTopics.addAll(hudCheckActiveTopics);
        hudCheckActiveTopics.clear();
        flushHudCheckAuxiliaryClears(reason);
        if (!client.isBound()) return;
        for (long serviceId : new ArrayList<>(hudCheckOwnedServices)) {
            long startedAt = SystemClock.elapsedRealtime();
            String detail = reason + " service=0x" + Long.toHexString(serviceId);
            try {
                int result = client.stopAuxiliaryService(serviceId);
                txLog.recordLifecycle("service_stop", "manual", "hud_check_aux", detail,
                        result, "", SystemClock.elapsedRealtime() - startedAt);
                if (result == RESULT_OK || result == RESULT_NOT_STARTED) {
                    hudCheckOwnedServices.remove(serviceId);
                    hudCheckReadyServices.remove(serviceId);
                }
            } catch (RemoteException | RuntimeException error) {
                String stack = Log.getStackTraceString(error);
                txLog.recordLifecycle("service_stop", "manual", "hud_check_aux", detail,
                        null, error.getClass().getSimpleName() + ":" + safe(error.getMessage())
                                + " stack=" + stack,
                        SystemClock.elapsedRealtime() - startedAt);
                Log.e(TAG, "hud_check auxiliary service stop failed " + detail, error);
                log("hud_check auxiliary service stop failed " + detail + " stack=" + stack);
            }
        }
    }

    private void emitBitmapTxAfterSuccess(long sentAtMs) {
        String key = bitmapTxDiagnosticKey(
                0, preparedDirectBitmapSelection, preparedDirectPayload);
        if (key.isEmpty()) {
            if (preparedDirectPayload != null
                    && preparedDirectPayload.maneuverPngBytes() == 0) {
                lastBitmapTxDiagnosticKey = "";
            }
            return;
        }
        if (!shouldEmitBitmapTx(lastBitmapTxDiagnosticKey, key)) return;
        lastBitmapTxDiagnosticKey = key;
        if (!AppEventLogger.routine(context, "hud.bitmap_tx")) return;
        String message = preparedDirectBitmapSelection.txMessage(
                preparedDirectPayload, sentAtMs);
        try {
            if (preparedDirectBitmapTxLogger != null) {
                preparedDirectBitmapTxLogger.accept(message);
            } else {
                log(message);
            }
        } catch (RuntimeException error) {
            log("bitmap_tx log failed error=" + error.getClass().getSimpleName());
        }
    }

    static String bitmapTxDiagnosticKey(int sendResult,
            GMapsDirectChannel.BitmapSelection selection,
            DirectTbtPayload.Prepared prepared) {
        if (sendResult != 0 || selection == null || prepared == null) return "";
        return selection.txKey(prepared);
    }

    static boolean shouldEmitBitmapTx(String lastKey, String nextKey) {
        return nextKey != null && !nextKey.isEmpty() && !nextKey.equals(lastKey);
    }

    private void beginFinalStop(Source previous, String reason, int stopGeneration, int frame,
                                long endDetectedAtMs) {
        if (stopGeneration != generation) {
            return;
        }
        if (previous == Source.NONE) {
            pendingFinalClearSucceeded = true;
            finalClearInProgress = false;
            finalClearStartedAtMs = 0L;
            releaseFinalClearCompletionOnce();
            stopServiceAndUnbind(reason);
            HudDeliveryStatus.reset();
            return;
        }
        if (finalClearTimedOutForTest(
                finalClearStartedAtMs, SystemClock.elapsedRealtime())) {
            abortFinalClearAfterTimeout(previous, reason);
            return;
        }
        if (!client.isBound()) {
            if (!client.hasBinding()) {
                client.bind();
                log("final clear bind requested reason=" + reason);
            }
            worker.postDelayed(
                    () -> beginFinalStop(previous, reason, stopGeneration, frame,
                            endDetectedAtMs),
                    BIND_RETRY_MS);
            return;
        }
        if (!serviceStarted) {
            try {
                int startResult = startService(previous, channelFor(previous),
                        "final-clear:" + reason);
                if (!isStartReadyResult(startResult)) {
                    worker.postDelayed(
                            () -> beginFinalStop(previous, reason, stopGeneration, frame,
                                    endDetectedAtMs),
                            DEFAULT_INTERVAL_MS);
                    return;
                }
                serviceStarted = true;
            } catch (RemoteException | RuntimeException error) {
                logFailureEpisode(finalClearFailures.record(FailureDiagnostics.format(error, "final-clear", "start-service")));
                worker.postDelayed(
                        () -> beginFinalStop(previous, reason, stopGeneration, frame,
                                endDetectedAtMs),
                        DEFAULT_INTERVAL_MS);
                return;
            }
        }
        long clearedAtMs = sendClearBestEffort(
                "final " + previous + " frame=" + frame + " reason=" + reason,
                previous, "final_clear");
        if (clearedAtMs >= 0L) {
            logFailureEpisode(finalClearFailures.recovered());
            pendingFinalClearSucceeded = true;
            releaseFinalClearCompletionOnce();
        }
        long remainingEndDetectedAtMs = endDetectedAtMs;
        if (clearedAtMs >= 0L && endDetectedAtMs > 0L) {
            logAsync("direct end first_clear detectedAtElapsedMs=" + endDetectedAtMs
                    + " endToClearMs=" + Math.max(0L,
                    clearedAtMs - endDetectedAtMs));
            remainingEndDetectedAtMs = 0L;
        }
        if (frame < FINAL_CLEAR_COUNT) {
            long nextEndDetectedAtMs = remainingEndDetectedAtMs;
            worker.postDelayed(
                    () -> beginFinalStop(previous, reason, stopGeneration, frame + 1,
                            nextEndDetectedAtMs),
                    FINAL_CLEAR_INTERVAL_MS);
            return;
        }
        if (!pendingFinalClearSucceeded) {
            log("final clear retry reason=" + reason);
            long retryEndDetectedAtMs = remainingEndDetectedAtMs;
            worker.postDelayed(
                    () -> beginFinalStop(previous, reason, stopGeneration, 1,
                            retryEndDetectedAtMs),
                    DEFAULT_INTERVAL_MS);
            return;
        }
        worker.postDelayed(() -> {
            if (stopGeneration != generation) {
                return;
            }
            finalClearInProgress = false;
            finalClearStartedAtMs = 0L;
            boolean clearedOemManeuver = pendingFinalClearSucceeded;
            pendingFinalClearSucceeded = false;
            stopServiceAndUnbind(reason);
            if (clearedOemManeuver) denzaOemRawPacketMayBeVisible = false;
            HudDeliveryStatus.reset();
            releaseFinalClearCompletionOnce();
        }, FINAL_STOP_DELAY_MS);
    }

    private void abortFinalClearAfterTimeout(Source previous, String reason) {
        log("final clear timeout; hard transport reset source=" + previous
                + " reason=" + reason);
        finalClearInProgress = false;
        cancelScheduledWork();
        stopServiceAndUnbind("final-clear-timeout:" + reason);
        activeSource = Source.NONE;
        pendingSource = Source.NONE;
        pendingReason = "";
        pendingNeedsClear = false;
        pendingActivationNotBeforeMs = 0L;
        finalClearInProgress = false;
        finalClearStartedAtMs = 0L;
        pendingFinalClearSucceeded = false;
        HudDeliveryStatus.reset();
        releaseFinalClearCompletionOnce();
    }

    static boolean finalClearTimedOutForTest(long startedAtMs, long nowMs) {
        return startedAtMs > 0L && nowMs - startedAtMs >= FINAL_CLEAR_TIMEOUT_MS;
    }

    private boolean sendTransitionClear() {
        if (!client.isBound()) {
            return false;
        }
        try {
            if (!serviceStarted) {
                int startResult = startService(
                        pendingSource, channelFor(pendingSource), "transition-clear");
                if (!isStartReadyResult(startResult)) {
                    handleProtocolResult("transition-clear start", startResult);
                    return false;
                }
                serviceStarted = true;
                if (pendingSource == Source.DIRECT) {
                    directServiceReadyAtMs = SystemClock.elapsedRealtime();
                }
            }
            if (!sendRequiredClear(
                    pendingReason, pendingSource, "transition_clear")) {
                return false;
            }
            log("transition clear result=0 target=" + pendingSource
                    + " reason=" + pendingReason);
            return true;
        } catch (RemoteException e) {
            handleTransportFailure("transition-clear", e);
            return false;
        } catch (RuntimeException e) {
            handleProtocolException("transition-clear", e);
            return false;
        }
    }

    private void runCompletion(Runnable completion) {
        if (completion == null) return;
        try {
            completion.run();
        } catch (RuntimeException error) {
            log(FailureDiagnostics.format(error, "hud-output", "completion"));
        }
    }

    private void runCompletion(Consumer<Boolean> completion, boolean result) {
        if (completion == null) return;
        try {
            completion.accept(result);
        } catch (RuntimeException error) {
            log(FailureDiagnostics.format(error, "hud-output", "completion result=" + result));
        }
    }

    private Runnable chainCompletions(Runnable first, Runnable second) {
        if (first == null) return second;
        if (second == null) return first;
        return () -> {
            runCompletion(first);
            runCompletion(second);
        };
    }

    private void completeTransitionClear() {
        Runnable completion = pendingTransitionClearCompletion;
        pendingTransitionClearCompletion = null;
        runCompletion(completion);
    }

    private void completeFinalClear() {
        Runnable completion = pendingFinalClearCompletion;
        pendingFinalClearCompletion = null;
        runCompletion(completion);
    }

    private void releaseFinalClearCompletionOnce() {
        if (finalClearCompletionDispatched) return;
        finalClearCompletionDispatched = true;
        completeFinalClear();
    }

    private Runnable takePendingClearCompletions() {
        Runnable completion = chainCompletions(
                pendingFinalClearCompletion, pendingTransitionClearCompletion);
        pendingFinalClearCompletion = null;
        pendingTransitionClearCompletion = null;
        pendingFinalClearSucceeded = false;
        finalClearCompletionDispatched = false;
        finalClearInProgress = false;
        finalClearStartedAtMs = 0L;
        return completion;
    }

    // Only text-affecting options belong here: distance/lanes/colors must not
    // restart a street's first pass when their independent output changes.
    static String etaStreetContext(DirectTbtPayload.Options options, int transliterationMode) {
        return options.presentation.etaField + ":" + options.presentation.streetFormat
                + ":" + options.presentation.ukrainian + ":" + options.etaOutputMode
                + ":" + options.routeMetricsMode
                + ":" + options.showEta + ":" + options.showRemainingTime
                + ":" + options.showRemainingDistance + ":" + options.street
                + ":" + options.textDirection + ":" + transliterationMode;
    }

    private void logEtaStreetTextTransition() {
        String event = etaStreetTextGate.drainEvent();
        if (!event.isEmpty()) log("eta_street " + event);
    }

    private void resetEtaStreetText(String reason) {
        etaStreetTextGate.reset();
        candidateDirectPayload = null;
        preparedDirectPayload = null;
        String event = etaStreetTextGate.drainEvent();
        if (!event.isEmpty()) log("eta_street " + event + " trigger=" + safe(reason));
    }

    private boolean sendRequiredClear(String reason, Source source, String kind)
            throws RemoteException {
        flushNativeMapClear(reason, true);
        resetEtaStreetText("clear:" + kind);
        if (!manualEnabled) releaseHudCheckAuxiliary(reason);
        byte[] payload = buildClearPayload();
        int result = sendPayload(source, channelFor(source), kind, reason, payload);
        logAsync("clear result=" + result + " reason=" + reason);
        maneuverGeometryDiagnostic = "";
        if (!isPayloadSuccessResult(result)) {
            handleProtocolResult(kind, result);
            return false;
        }
        recordPayloadSuccess();
        if (!finalClearInProgress && denzaOemRawPacketMayBeVisible) {
            denzaOemRawPacketMayBeVisible = false;
        }
        spatialOutputState.recordSuccessfulClear();
        liveSpatialTxDiagnostic = "";
        lastSentHudCheck = null;
        return true;
    }

    private long sendClearBestEffort(String reason, Source source, String kind) {
        if (!client.isBound()) {
            return -1L;
        }
        try {
            flushNativeMapClear(reason, true);
            if (!manualEnabled) releaseHudCheckAuxiliary(reason);
            byte[] payload = buildClearPayload();
            int result = sendPayload(source, channelFor(source), kind, reason, payload);
            long completedAtMs = SystemClock.elapsedRealtime();
            logAsync("clear result=" + result + " reason=" + reason);
            maneuverGeometryDiagnostic = "";
            if (isPayloadSuccessResult(result)) {
                if (!finalClearInProgress && pendingFinalClearCompletion == null) {
                    denzaOemRawPacketMayBeVisible = false;
                }
                spatialOutputState.recordSuccessfulClear();
                liveSpatialTxDiagnostic = "";
                lastSentHudCheck = null;
            }
            return result == 0 ? completedAtMs : -1L;
        } catch (RemoteException | RuntimeException e) {
            logAsync(FailureDiagnostics.format(e, "hud-clear", reason));
            return -1L;
        }
    }

    private void stopServiceAndUnbind(String reason) {
        stopNavigatorMap("transport-stop:" + reason);
        flushNativeMapClear(reason, true);
        nativeSpeed.stop("transport-stop:" + reason);
        resetEtaStreetText("transport-stop:" + reason);
        releaseHudCheckAuxiliary(reason);
        ++bindGeneration;
        finishBindAttempt();
        worker.removeCallbacks(transportRecovery);
        worker.removeCallbacks(protocolRetry);
        protocolRetryScheduled = false;
        protocolFailureCount = 0;
        if (serviceStarted && client.isBound()) {
            long startedAtMs = SystemClock.elapsedRealtime();
            try {
                int result = client.stop();
                txLog.recordLifecycle("service_stop", sourceName(lastTransportSource),
                        lastTransportChannel, reason, result, "",
                        SystemClock.elapsedRealtime() - startedAtMs);
            } catch (RemoteException | RuntimeException e) {
                txLog.recordLifecycle("service_stop", sourceName(lastTransportSource),
                        lastTransportChannel, reason, null,
                        e.getClass().getSimpleName() + ":" + safe(e.getMessage()),
                        SystemClock.elapsedRealtime() - startedAtMs);
                log(FailureDiagnostics.format(e, "hud-stop", reason));
            }
        }
        serviceStarted = false;
        client.unbind();
        hudCheckReadyServices.clear();
        hudCheckOwnedServices.clear();
        lastSentHudCheck = null;
        clearDenzaOemPreparedState();
        directCounter = 0;
        lastTransportSource = Source.NONE;
        lastTransportChannel = "transport";
        log("transport stopped reason=" + reason);
        dispatchWriterRetirementCompletion();
    }

    private int startService(Source source, String channel, String reason) throws RemoteException {
        long startedAtMs = SystemClock.elapsedRealtime();
        lastTransportSource = source;
        lastTransportChannel = channel;
        try {
            int result = client.start();
            txLog.recordLifecycle("service_start", sourceName(source), channel,
                    reason, result, "", SystemClock.elapsedRealtime() - startedAtMs);
            return result;
        } catch (RemoteException | RuntimeException e) {
            txLog.recordLifecycle("service_start", sourceName(source), channel,
                    reason, null, e.getClass().getSimpleName() + ":" + safe(e.getMessage()),
                    SystemClock.elapsedRealtime() - startedAtMs);
            throw e;
        }
    }

    private int sendPayload(
            Source source,
            String channel,
            String kind,
            String reason,
            byte[] payload) throws RemoteException {
        long startedAtMs = SystemClock.elapsedRealtime();
        lastTransportSource = source;
        lastTransportChannel = channel;
        String owner = source == Source.DIRECT ? directOwnerPackage : sourceName(source);
        long ownerGeneration = source == Source.DIRECT ? directOwnerSessionGeneration : generation;
        try {
            int result = client.send(payload);
            txLog.recordSend(sourceName(source), channel, SomeIpHudClient.HUD_ROAD_INFO_TOPIC,
                    kind, reason, payload, result, "", startedAtMs, owner, ownerGeneration);
            return result;
        } catch (RemoteException | RuntimeException e) {
            txLog.recordSend(sourceName(source), channel, SomeIpHudClient.HUD_ROAD_INFO_TOPIC,
                    kind, reason, payload, null,
                    e.getClass().getSimpleName() + ":" + safe(e.getMessage()),
                    startedAtMs, owner, ownerGeneration);
            throw e;
        }
    }

    private String channelFor(Source source) {
        if (source == Source.DIRECT) return directChannel;
        if (source == Source.MANUAL) return "manual";
        return "transport";
    }

    private static String sourceName(Source source) {
        if (source == Source.DIRECT) return "direct";
        if (source == Source.MANUAL) return "manual";
        return "none";
    }

    private void handleTransportFailure(String reason, Throwable error) {
        stopNavigatorMap("transport-failure:" + reason);
        nativeSpeed.stop("transport-failure:" + reason);
        resetEtaStreetText("transport-failure:" + reason);
        HudDeliveryStatus.recordFailure();
        if (manualEnabled && manualState != null && manualState.hudCheck != null) {
            setHudCheckRoadResult(isHudCheckIsolatedSelection() ? -2 : -1,
                    isHudCheckIsolatedSelection() ? "channel-excluded" : "transport-unavailable");
            if (hudCheckHasAuxiliary) recordHudCheck("auxiliary", -1, "transport-unavailable");
            if (hudCheckHasAuxiliary && hudCheckAuxiliaryResult != -1) {
                hudCheckAuxiliaryResult = -1;
                MainActivity.publishSharedUiStateChange();
            }
        }
        hudCheckReadyServices.clear();
        hudCheckOwnedServices.clear();
        hudCheckAuxiliarySentAtMs = 0L;
        serviceStarted = false;
        sendScheduled = false;
        protocolRetryScheduled = false;
        protocolFailureCount = 0;
        directServiceReadyAtMs = 0L;
        directFirstPhysicalSendLogged = false;
        worker.removeCallbacks(sendLoop);
        ++bindGeneration;
        finishBindAttempt();
        worker.removeCallbacks(transportRecovery);
        worker.removeCallbacks(protocolRetry);
        client.unbind();
        logFailureEpisode(transportFailures.record(FailureDiagnostics.format(error, "hud-transport", reason)));
        if (manualMapLiveSession != 0L) {
            log("map_live transport_failure session=" + manualMapLiveSession
                    + " reason=" + safe(reason)
                    + (error == null ? "" : " error=" + error.getClass().getSimpleName()));
        }
        if (desiredSource() != Source.NONE) {
            if (!isHudCheckIsolatedManual() || pendingNeedsClear) {
                worker.postDelayed(transportRecovery, DEFAULT_INTERVAL_MS);
            }
        }
    }

    private void handleProtocolResult(String reason, int result) {
        sendFailures++;
        if (resultMarksServiceUnstarted(result)) {
            serviceStarted = false;
            resetEtaStreetText("service-unstarted");
        }
        handleProtocolFailure(reason + " result=" + result);
    }

    private void handleProtocolException(String reason, RuntimeException error) {
        sendFailures++;
        logFailureEpisode(protocolFailures.record(FailureDiagnostics.format(error, "hud-protocol", reason)));
        handleProtocolFailure(reason + " error=" + error.getClass().getSimpleName()
                + ":" + safe(error.getMessage()));
    }

    private void handleProtocolFailure(String detail) {
        nativeSpeed.stop("protocol-failure:" + detail);
        HudDeliveryStatus.recordFailure();
        if (manualEnabled && manualState != null && manualState.hudCheck != null) {
            setHudCheckRoadResult(isHudCheckIsolatedSelection() ? -2 : -1,
                    isHudCheckIsolatedSelection() ? "channel-excluded" : "protocol-failed");
        }
        sendScheduled = false;
        worker.removeCallbacks(sendLoop);
        if (isHudCheckIsolatedManual() && !pendingNeedsClear) return;
        if (protocolRetryScheduled || desiredSource() == Source.NONE) {
            return;
        }
        protocolFailureCount++;
        long delayMs = protocolRetryDelayMs(protocolFailureCount);
        protocolRetryScheduled = true;
        worker.postDelayed(protocolRetry, delayMs);
        log("protocol backoff delayMs=" + delayMs + " " + detail);
        if (manualMapLiveSession != 0L) {
            log("map_live transport_failure session=" + manualMapLiveSession
                    + " reason=" + safe(detail));
        }
    }

    private void recordPayloadSuccess() {
        logFailureEpisode(transportFailures.recovered());
        logFailureEpisode(protocolFailures.recovered());
        protocolFailureCount = 0;
        protocolRetryScheduled = false;
        worker.removeCallbacks(protocolRetry);
    }

    private void logFailureEpisode(String detail) { if (detail != null) log(detail); }

    static boolean isStartReadyResult(int result) {
        return result == RESULT_OK || result == RESULT_ALREADY_STARTED;
    }

    static boolean isPayloadSuccessResult(int result) {
        return result == RESULT_OK;
    }

    static boolean resultMarksServiceUnstarted(int result) {
        return result == RESULT_NOT_STARTED;
    }

    static long protocolRetryDelayMs(int failureCount) {
        int index = Math.max(1, failureCount) - 1;
        return PROTOCOL_RETRY_DELAYS_MS[Math.min(index, PROTOCOL_RETRY_DELAYS_MS.length - 1)];
    }

    private boolean directSelectedOnWorker() {
        return directEnabled
                || activeSource == Source.DIRECT
                || pendingSource == Source.DIRECT;
    }

    private boolean claimDirectOwner(String ownerPackage, long ownerSessionGeneration) {
        String owner = safe(ownerPackage);
        DirectOwnerDecision decision = directOwnerDecision(
                directOwnerPackage, directOwnerSessionGeneration,
                owner, ownerSessionGeneration);
        if (decision == DirectOwnerDecision.REJECT) {
            log("direct owner rejected owner=" + owner
                    + " session=" + ownerSessionGeneration);
            return false;
        }
        if (decision == DirectOwnerDecision.ADVANCE) {
            stopDirectPresentation("direct-session-advanced");
            boolean preservePendingLossClear = shouldPreservePendingLossClearOnAdvance(
                    directLossClearPending, directOwnerPackage,
                    directOwnerSessionGeneration, owner, ownerSessionGeneration);
            worker.removeCallbacks(directLeaseExpiry);
            directLeaseDeadlineMs = 0L;
            directLossClearPending = preservePendingLossClear;
            directLossClearSent = false;
            directFrame = null;
            preparedDirectFrame = null;
            preparedDirectPayload = null;
            directBitmapSelection = null;
            preparedDirectBitmapSelection = null;
            directBitmapTxLogger = null;
            preparedDirectBitmapTxLogger = null;
            directAlertClearPending = false;
            lastBitmapTxDiagnosticKey = "";
            pendingDirectReceivedAtMs = 0L;
            pendingDirectReason = "";
            directOwnerPackage = owner;
            directOwnerSessionGeneration = ownerSessionGeneration;
            updateVehiclePositionOutput();
            directGuidanceClearAtMs = Long.MIN_VALUE;
            resetDirectTransportTiming();
            log("direct owner advanced owner=" + owner
                    + " session=" + ownerSessionGeneration);
        }
        return true;
    }

    static DirectOwnerDecision directOwnerDecision(
            String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        String current = safe(currentOwner);
        String incoming = safe(incomingOwner);
        if (incoming.isEmpty() || incomingGeneration < 0L) {
            return DirectOwnerDecision.REJECT;
        }
        if (current.isEmpty()) return DirectOwnerDecision.ADVANCE;
        if (!current.equals(incoming) || incomingGeneration < currentGeneration) {
            return DirectOwnerDecision.REJECT;
        }
        return incomingGeneration == currentGeneration
                ? DirectOwnerDecision.ACCEPT
                : DirectOwnerDecision.ADVANCE;
    }

    static boolean shouldPreservePendingLossClearOnAdvance(boolean clearPending,
            String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        return clearPending
                && safe(currentOwner).equals(safe(incomingOwner))
                && incomingGeneration > currentGeneration;
    }

    static DirectPromotionDecision directPromotionDecision(
            boolean directSelected, String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        DirectOwnerDecision ownerDecision = directOwnerDecision(
                currentOwner, currentGeneration, incomingOwner, incomingGeneration);
        if (ownerDecision != DirectOwnerDecision.REJECT) {
            return DirectPromotionDecision.CLAIM;
        }
        String current = safe(currentOwner);
        String incoming = safe(incomingOwner);
        if (!directSelected && !current.isEmpty() && !incoming.isEmpty()
                && incomingGeneration >= 0L && !current.equals(incoming)) {
            return DirectPromotionDecision.REPLACE_DORMANT;
        }
        return DirectPromotionDecision.REJECT;
    }

    static boolean shouldClearForAdministrativeStopForTest(
            String currentOwner, String requestedOwner) {
        String current = safe(currentOwner);
        return current.isEmpty() || current.equals(safe(requestedOwner));
    }

    enum DirectOwnerDecision {
        REJECT,
        ACCEPT,
        ADVANCE
    }

    enum DirectPromotionDecision {
        REJECT,
        CLAIM,
        REPLACE_DORMANT
    }

    private boolean matchesDirectOwner(String ownerPackage, long ownerSessionGeneration) {
        return matchesDirectOwnerForTest(
                directOwnerPackage, directOwnerSessionGeneration,
                ownerPackage, ownerSessionGeneration);
    }

    static boolean matchesDirectOwnerForTest(
            String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        String current = safe(currentOwner);
        return !current.isEmpty()
                && current.equals(safe(incomingOwner))
                && currentGeneration == incomingGeneration;
    }

    static boolean shouldInvalidateDormantDirectOwnerForTest(
            boolean directSelected, String currentOwner, String requestedOwner) {
        String current = safe(currentOwner);
        return !directSelected && !current.isEmpty()
                && current.equals(safe(requestedOwner));
    }

    private void renewDirectLeaseOnWorker(String ownerPackage,
            long ownerSessionGeneration, String reason) {
        if (!matchesDirectOwner(ownerPackage, ownerSessionGeneration)) return;
        long now = SystemClock.elapsedRealtime();
        directLeaseDeadlineMs = now + DIRECT_LEASE_MS;
        worker.removeCallbacks(directLeaseExpiry);
        worker.postDelayed(directLeaseExpiry, DIRECT_LEASE_MS);
        if (!safe(reason).isEmpty() && AppEventLogger.routine(context, "hud.lease_renewed")) {
            log("direct lease renewed owner=" + safe(ownerPackage)
                    + " session=" + ownerSessionGeneration
                    + " reason=" + safe(reason));
        }
    }

    private void expireDirectLease() {
        if (directLeaseDeadlineMs <= 0L) return;
        long now = SystemClock.elapsedRealtime();
        if (!isDirectLeaseExpired(directLeaseDeadlineMs, now)) {
            worker.postDelayed(directLeaseExpiry, directLeaseDeadlineMs - now);
            return;
        }
        String owner = directOwnerPackage;
        long session = directOwnerSessionGeneration;
        directLeaseDeadlineMs = 0L;
        clearDirectFrameForLossOnWorker(owner, session, "direct-lease-expired", now);
    }

    private void clearDirectFrameForLossOnWorker(String ownerPackage,
            long ownerSessionGeneration, String reason, long detectedAtMs) {
        if (!matchesDirectOwner(ownerPackage, ownerSessionGeneration)
                || !directSelectedOnWorker()) {
            return;
        }
        if (!shouldQueueDirectLossClear(
                true, true, directLossClearSent, directLossClearPending)) return;
        stopDirectPresentation("producer-loss:" + reason);
        resetEtaStreetText("producer-loss:" + reason);
        directFrame = null;
        updateVehiclePositionOutput();
        preparedDirectFrame = null;
        preparedDirectPayload = null;
        directBitmapSelection = null;
        preparedDirectBitmapSelection = null;
        directBitmapTxLogger = null;
        preparedDirectBitmapTxLogger = null;
        lastBitmapTxDiagnosticKey = "";
        directAlertClearPending = false;
        pendingDirectReceivedAtMs = 0L;
        pendingDirectReason = "";
        worker.removeCallbacks(directLeaseExpiry);
        directLeaseDeadlineMs = 0L;
        directLossClearPending = true;
        logAsync("direct producer loss owner=" + safe(ownerPackage)
                + " session=" + ownerSessionGeneration
                + " reason=" + safe(reason)
                + " detectedAtElapsedMs=" + detectedAtMs);
        if (client.isBound()) {
            flushPendingDirectLossClear();
        }
        if (directLossClearPending) {
            ensureBoundOnWorker("direct-loss-clear");
        }
    }

    static boolean shouldQueueDirectLossClear(boolean ownerAccepted, boolean directSelected,
            boolean clearSent, boolean clearPending) {
        return ownerAccepted && directSelected && !clearSent && !clearPending;
    }

    static boolean shouldClearForSupersedingDirectSession(boolean directSelected,
            String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        return directSelected
                && safe(currentOwner).equals(safe(incomingOwner))
                && incomingGeneration > currentGeneration;
    }

    static boolean isDirectLeaseExpired(long deadlineMs, long nowMs) {
        return deadlineMs > 0L && nowMs >= deadlineMs;
    }

    private boolean flushPendingDirectLossClear() {
        if (!directLossClearPending || desiredSource() != Source.DIRECT || !client.isBound()) {
            return false;
        }
        try {
            if (!serviceStarted) {
                int startResult = startService(
                        Source.DIRECT, channelFor(Source.DIRECT), "direct-loss-clear");
                if (!isStartReadyResult(startResult)) {
                    handleProtocolResult("direct-loss-clear start", startResult);
                    return false;
                }
                serviceStarted = true;
            }
            if (!sendRequiredClear("direct producer loss", Source.DIRECT,
                    "direct_loss_clear")) {
                return false;
            }
            directLossClearPending = false;
            directLossClearSent = true;
            return true;
        } catch (RemoteException | RuntimeException error) {
            logAsync(FailureDiagnostics.format(error, "hud-clear", "direct-loss"));
            return false;
        }
    }

    private void stopDirectPresentation(String reason) {
        // Direct lifecycle events can arrive while manual calibration owns the HUD.
        if (desiredSource() == Source.MANUAL) return;
        stopNavigatorMap(reason);
        nativeSpeed.stop(reason);
    }

    private void invalidateDirectOwnerOnWorker(String reason) {
        stopDirectPresentation("owner-invalidated:" + reason);
        worker.removeCallbacks(directLeaseExpiry);
        directLeaseDeadlineMs = 0L;
        directOwnerPackage = "";
        directOwnerSessionGeneration = Long.MIN_VALUE;
        updateVehiclePositionOutput();
        directGuidanceClearAtMs = Long.MIN_VALUE;
        directLossClearPending = false;
        directLossClearSent = false;
        resetDirectTransportTiming();
        log("direct owner invalidated reason=" + safe(reason));
    }

    private void invalidateDormantDirectOwnerOnWorker(String ownerPackage,
            long ownerSessionGeneration, String reason) {
        if (shouldInvalidateDormantDirectOwnerForTest(
                directSelectedOnWorker(), directOwnerPackage, ownerPackage)) {
            invalidateDirectOwnerOnWorker("dormant:" + reason);
        }
    }

    private void resetDirectTransportTiming() {
        resetNativeHudSpeed("owner-session");
        resetEtaStreetText("owner-session");
        directFirstFrameAtMs = 0L;
        directServiceReadyAtMs = 0L;
        directFirstPhysicalSendLogged = false;
    }

    private void cancelScheduledWork() {
        stopNavigatorMap("hud-work-cancelled");
        nativeSpeed.stop("hud-work-cancelled");
        worker.removeCallbacks(sendLoop);
        ++bindGeneration;
        finishBindAttempt();
        worker.removeCallbacks(transportRecovery);
        worker.removeCallbacks(protocolRetry);
        sendScheduled = false;
        protocolRetryScheduled = false;
        protocolFailureCount = 0;
    }

    private boolean clientBoundForNative() { return client != null && client.isBound(); }

    private boolean mapLiveOutputAllowed(long session) {
        int mode = HudPrefs.mapSettings(context).mode;
        boolean supportedMode = mapProfileCalibrationSession == session
                ? mode == HudMapSettings.NATIVE || mode == HudMapSettings.EXPERIMENTAL
                : mode == HudMapSettings.EXPERIMENTAL;
        return session > closedMapLiveSession && supportedMode
                && !ShanghaiOutputGate.isSuspended()
                && !HudPrefs.isUserShutdownActive(context);
    }

    private void maybeLogStats(Source source, int payloadBytes, long lastSendMs) {
        long now = SystemClock.elapsedRealtime();
        if (lastStatsLogMs != 0L && now - lastStatsLogMs < STATS_INTERVAL_MS) {
            return;
        }
        long average = sendCount == 0L ? 0L : sendDurationMs / sendCount;
        log("stats source=" + source
                + " sends=" + sendCount
                + " failures=" + sendFailures
                + " lastSendMs=" + lastSendMs
                + " avgSendMs=" + average
                + " payloadBytes=" + payloadBytes);
        lastStatsLogMs = now;
    }

    private void log(String line) {
        Log.i(TAG, line);
        AppEventLogger.event(context, "hud_output " + line);
    }

    private void logAsync(String line) {
        Log.i(TAG, line);
        WazeCaptureDebugWriter.get().appEvent(context, "hud_output " + line);
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
