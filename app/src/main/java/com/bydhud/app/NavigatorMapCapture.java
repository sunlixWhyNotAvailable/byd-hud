package com.bydhud.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.SharedMemory;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;

import com.bydhud.mapcapture.CapturePollPolicy;
import com.bydhud.mapcapture.MapPalette;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.UUID;

/** Receives bounded live map frames from the selected patched navigator. */
public final class NavigatorMapCapture {
    static final String WAZE_PACKAGE = "com.waze";
    static final String MAPS_PACKAGE = GMapsDirectChannel.PACKAGE_NAME;

    private static final Object LOCK = new Object();
    private static final com.bydhud.mapcapture.RepeatedFailure bitmapFailures = new com.bydhud.mapcapture.RepeatedFailure();
    private static final com.bydhud.mapcapture.RepeatedFailure processingFailures = new com.bydhud.mapcapture.RepeatedFailure();
    private static final com.bydhud.mapcapture.RepeatedFailure artifactFailures = new com.bydhud.mapcapture.RepeatedFailure();
    private static final long POST_STOP_JOURNAL_MS = 10000L;
    private static final long MAX_BITMAP_BYTES = 1920L * 1920L * 4L;
    private static final int MAX_BITMAP_SIDE = 1920;
    private static final java.util.Set<String> PENDING_ARTIFACTS =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final byte[] EMPTY_PNG = new byte[0];
    private static final NavigatorMapSessionState FRAME = new NavigatorMapSessionState();

    private static Context appContext;
    private static HandlerThread workerThread;
    private static Handler worker;
    private static Runnable expiryRunnable;
    private static Runnable recropRunnable;
    private static long recropSerial;
    private static Runnable onFrameChanged;
    private static Snapshot cachedSnapshot;
    private static Bitmap rawBitmap;
    private static long rawFrameReceiptElapsedMs;
    private static long rawFrameSequence;
    private static HudMapProfile.Source rawSource;
    private static String rawInputPixelHash = "";
    private static String rawSourceMetadata = "";
    private static String rawBackgroundState = "";
    private static String ownerPackage = "";
    private static long ownerGeneration = -1L;
    private static HudMapProfile.Source expectedSource;
    private static HudMapProfile.Source activeSourceMode;
    private static long activeSourceModeRevision;
    private static long requestSourceModeRevision = -1L;
    private static HudMapProfile.Source requestSourceMode;
    private static HudMapProfile overrideProfile;
    private static long profileEpoch;
    private static long catalogRevision = -1L;
    private static String session = "";
    private static String stoppedOwnerPackage = "";
    private static String stoppedSession = "";
    private static long stoppedAtElapsedMs;
    private static long requestSerial;
    private static long pendingId;
    private static long pendingAtElapsedMs;
    private static long lastRequestAtElapsedMs = -1L;
    private static long lastPollIntervalMs = -1L;
    private static long processingId;
    private static long skippedPollCount;
    private static long skippedPollStartedAtElapsedMs = -1L;
    private static String lastPollSkipReason = "";
    private static long processingWaitAccumulatedMs;
    private static long lastRejectedLogAtElapsedMs;
    private static String lastProducerState = "";
    private static String lastRenderStatsState = "";
    private static long lastRenderStatsAt = -1;

    private NavigatorMapCapture() {
    }

    /** Immutable receiver view. PNG access returns a defensive copy. */
    public static final class Snapshot {
        private final byte[] png;
        private final long revision;
        private final long receivedAtElapsedMs;
        private final HudMapProfile.Source source;

        Snapshot(byte[] png, long revision, long receivedAtElapsedMs) {
            this(png, revision, receivedAtElapsedMs, null);
        }

        Snapshot(byte[] png, long revision, long receivedAtElapsedMs,
                 HudMapProfile.Source source) {
            this.png = png == null || png.length == 0
                    ? EMPTY_PNG
                    : Arrays.copyOf(png, png.length);
            this.revision = revision;
            this.receivedAtElapsedMs = receivedAtElapsedMs;
            this.source = png == null || png.length == 0 ? null : source;
        }

        public byte[] png() {
            return png.length == 0 ? EMPTY_PNG : Arrays.copyOf(png, png.length);
        }

        public long revision() {
            return revision;
        }

        public long receivedAtElapsedMs() {
            return receivedAtElapsedMs;
        }

        public HudMapProfile.Source source() {
            return source;
        }
    }

    public static void activate(
            Context context,
            String selectedOwnerPackage,
            long selectedOwnerGeneration,
            Runnable frameChanged) {
        activate(context, selectedOwnerPackage, selectedOwnerGeneration, null, frameChanged);
    }

    public static void activate(
            Context context,
            String selectedOwnerPackage,
            long selectedOwnerGeneration,
            HudMapProfile.Source selectedSource,
            Runnable frameChanged) {
        Context app = context == null ? null : context.getApplicationContext();
        if (app == null || !isSupportedPackage(selectedOwnerPackage)
                || (selectedSource != null
                && !selectedOwnerPackage.equals(selectedSource.packageName()))) {
            stop("invalid_owner");
            log(app, "navigator_map_capture activation_rejected owner="
                    + field(selectedOwnerPackage, 96)
                    + " expectedSource=" + sourceName(selectedSource));
            return;
        }

        String nextSession = UUID.randomUUID().toString();
        String replacedOwner = "";
        String replacedSession = "";
        Bitmap replacedRaw;
        Handler cleanupWorker;
        boolean changed;
        Runnable notify;
        synchronized (LOCK) {
            appContext = app;
            if (ownerPackage.equals(selectedOwnerPackage)
                    && ownerGeneration == selectedOwnerGeneration
                    && expectedSource == selectedSource
                    && !session.isEmpty()) {
                onFrameChanged = frameChanged;
                ensureWorkerLocked();
                return;
            }
            if (!session.isEmpty()) {
                replacedOwner = ownerPackage;
                replacedSession = session;
                rememberStoppedLocked();
            }
            replacedRaw = detachRawLocked();
            cleanupWorker = worker;
            ownerPackage = selectedOwnerPackage;
            ownerGeneration = selectedOwnerGeneration;
            expectedSource = selectedSource;
            session = nextSession;
            pendingId = 0L;
            pendingAtElapsedMs = 0L;
            requestSourceMode = null;
            requestSourceModeRevision = -1L;
            lastRequestAtElapsedMs = -1L;
            lastPollIntervalMs = -1L;
            processingId = 0L;
            skippedPollCount = 0L;
            skippedPollStartedAtElapsedMs = -1L;
            lastPollSkipReason = "";
            processingWaitAccumulatedMs = 0L;
            LOCK.notifyAll();
            lastProducerState = "";
            lastRenderStatsState = "";
            lastRenderStatsAt = -1;
            overrideProfile = null;
            profileEpoch++;
            catalogRevision = -1L;
            onFrameChanged = frameChanged;
            changed = FRAME.activate(ownerPackage, ownerGeneration, session);
            cachedSnapshot = null;
            cancelExpiryLocked();
            cancelRecropLocked();
            ensureWorkerLocked();
            notify = changed ? onFrameChanged : null;
        }
        recycleAfterPendingWork(cleanupWorker, replacedRaw);
        if (!replacedSession.isEmpty()) {
            log(app, "navigator_map_capture replaced owner=" + field(replacedOwner, 96)
                    + " session=" + replacedSession);
        }
        log(app, "navigator_map_capture started owner=" + field(selectedOwnerPackage, 96)
                + " generation=" + selectedOwnerGeneration + " session=" + nextSession
                + " expectedSource=" + sourceName(selectedSource));
        runCallback(notify, app);
    }

    /** Supplies the current Waze mode from the live navigation runtime, or null when unknown. */
    public static void setActiveSourceMode(HudMapProfile.Source source) {
        if (source != HudMapProfile.Source.WAZE
                && source != HudMapProfile.Source.WAZE_SURFACE) {
            source = null;
        }
        synchronized (LOCK) {
            if (activeSourceMode == source) return;
            HudMapProfile.Source previous = captureSource(expectedSource, activeSourceMode);
            activeSourceMode = source;
            if (previous == captureSource(expectedSource, activeSourceMode)) return;
            activeSourceModeRevision++;
            FRAME.resetCadence();
        }
    }

    static HudMapProfile.Source captureSource(HudMapProfile.Source selected,
            HudMapProfile.Source runtime) {
        return selected != null ? selected : runtime;
    }

    /** Applies an unsaved calibration value to the latest frame; null restores saved settings. */
    public static void setProfileOverride(HudMapProfile profile) {
        Context app;
        synchronized (LOCK) {
            if (profile != null && expectedSource != null && profile.source != expectedSource) return;
            if (profile == null ? overrideProfile == null : profile.equals(overrideProfile)) return;
            overrideProfile = profile;
            profileEpoch++;
            FRAME.resetCadence();
            app = appContext;
            scheduleRecropLocked();
        }
        if (app != null) log(app, "navigator_map_capture profile_override source="
                + sourceName(profile == null ? null : profile.source));
    }

    /** Reloads saved profiles, clears any edit override, and crops the retained source again. */
    public static void refreshProfiles() {
        Context app;
        long nextCatalogRevision;
        synchronized (LOCK) {
            app = appContext;
        }
        if (app == null) return;
        nextCatalogRevision = HudMapProfiles.revision(app);
        synchronized (LOCK) {
            if (catalogRevision != nextCatalogRevision) {
                catalogRevision = nextCatalogRevision;
            }
            overrideProfile = null;
            profileEpoch++;
            FRAME.resetCadence();
            scheduleRecropLocked();
        }
    }

    public static void stop(String reason) {
        Context app;
        HandlerThread threadToStop;
        Handler cleanupWorker;
        Bitmap rawToRecycle;
        Runnable notify;
        String stoppedPackage;
        String stoppedToken;
        long stoppedGeneration;
        boolean changed;
        synchronized (LOCK) {
            app = appContext;
            if (session.isEmpty()) {
                return;
            }
            stoppedPackage = ownerPackage;
            stoppedToken = session;
            stoppedGeneration = ownerGeneration;
            rememberStoppedLocked();
            changed = FRAME.stop();
            rawToRecycle = detachRawLocked();
            cleanupWorker = worker;
            ownerPackage = "";
            ownerGeneration = -1L;
            expectedSource = null;
            session = "";
            pendingId = 0L;
            pendingAtElapsedMs = 0L;
            requestSourceMode = null;
            requestSourceModeRevision = -1L;
            lastRequestAtElapsedMs = -1L;
            lastPollIntervalMs = -1L;
            processingId = 0L;
            skippedPollCount = 0L;
            skippedPollStartedAtElapsedMs = -1L;
            lastPollSkipReason = "";
            processingWaitAccumulatedMs = 0L;
            LOCK.notifyAll();
            lastProducerState = "";
            lastRenderStatsState = "";
            lastRenderStatsAt = -1;
            notify = changed ? onFrameChanged : null;
            onFrameChanged = null;
            cancelExpiryLocked();
            cancelRecropLocked();
            threadToStop = workerThread;
            workerThread = null;
            worker = null;
        }
        recycleAfterPendingWork(cleanupWorker, rawToRecycle);
        if (threadToStop != null) {
            threadToStop.quitSafely();
        }
        log(app, "navigator_map_capture stopped owner=" + field(stoppedPackage, 96)
                + " generation=" + stoppedGeneration + " session=" + stoppedToken
                + " reason=" + field(reason, 96));
        runCallback(notify, app);
    }

    public static Snapshot snapshot() {
        Runnable notify = null;
        Context app = null;
        boolean expired;
        Snapshot result;
        long revision;
        Bitmap expiredRaw = null;
        Handler cleanupWorker = null;
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            expired = FRAME.expireIfStale(now);
            if (expired) {
                cancelExpiryLocked();
                cachedSnapshot = null;
                expiredRaw = detachRawLocked();
                cleanupWorker = worker;
                notify = onFrameChanged;
                app = appContext;
            }
            revision = FRAME.revision();
            long receivedAt = FRAME.receivedAtElapsedMs();
            if (cachedSnapshot == null
                    || cachedSnapshot.revision() != revision
                    || cachedSnapshot.receivedAtElapsedMs() != receivedAt) {
                cachedSnapshot = new Snapshot(FRAME.pngForSnapshot(), revision, receivedAt,
                        FRAME.source());
            }
            result = cachedSnapshot;
        }
        recycleAfterPendingWork(cleanupWorker, expiredRaw);
        if (expired) {
            log(app, "navigator_map_capture frame_expired revision=" + revision);
            runCallback(notify, app);
        }
        return result;
    }

    static void initialize(Context context) {
        Context app = context == null ? null : context.getApplicationContext();
        if (app != null) {
            synchronized (LOCK) {
                if (appContext == null) {
                    appContext = app;
                }
            }
        }
    }

    static Bundle providerCall(Context context, String method, Bundle data, int callingUid) {
        try {
        Bundle answer = new Bundle();
        if (context == null || data == null
                || (!"poll".equals(method) && !"result".equals(method) && !"journal".equals(method))) {
            return answer;
        }
        Context app = context.getApplicationContext();
        String callerPackage = string(data, "package", "");
        if (!isSupportedPackage(callerPackage) || !uidOwnsPackage(app, callingUid, callerPackage)) {
            logRejectedCaller(app, callingUid, callerPackage);
            return answer;
        }
        if ("journal".equals(method)) return journal(app, data, callerPackage, answer);
        if ("poll".equals(method)) {
            return poll(app, data, callerPackage, answer);
        }
        return receiveResult(app, data, callerPackage, answer);
        } finally {
            // Close the receiver's descriptor even for rejected/stale requests.
            if (data != null) try {
                SharedMemory memory = data.getParcelable("sourceMemory");
                if (memory != null) memory.close();
            } catch (RuntimeException ignored) { }
        }
    }

    private static boolean storeJournalBatch(Context app, String owner, String producer,
            String frameSession, java.util.List<org.json.JSONObject> fragments) {
        long wall = System.currentTimeMillis();
        java.util.List<String> lines = new java.util.ArrayList<>(fragments.size());
        for (org.json.JSONObject fragment : fragments) {
            lines.add(AppEventLogger.queuedEvent(
                    "navigator_map_capture producer_lifecycle owner=" + field(owner, 96)
                    + " session=" + field(frameSession, 96) + " producerSession=" + field(producer, 96)
                    + " fragment=" + fragment, wall));
        }
        return WazeCaptureDebugWriter.get().writeEventsSynchronously(
                app, NavCaptureStore.todayDir(wall), lines);
    }

    private static Bundle journal(Context app, Bundle data, String callerPackage, Bundle answer) {
        answer.putBoolean("journalTransport", true);
        if (!callerPackage.equals(string(data, "lifecycleOwner", ""))) return answer;
        String frameSession;
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (callerPackage.equals(ownerPackage) && !session.isEmpty()
                    && FRAME.isCurrent(ownerPackage, ownerGeneration, session)) {
                frameSession = session;
            } else if (callerPackage.equals(stoppedOwnerPackage) && !stoppedSession.isEmpty()
                    && stoppedSession.equals(string(data, "captureSession", ""))
                    && now - stoppedAtElapsedMs < POST_STOP_JOURNAL_MS) {
                frameSession = stoppedSession;
            } else return answer;
        }
        String producerSession = string(data, "lifecycleSessionId", "");
        try {
            boolean acceptsPending = data.getBoolean("journalAcceptsPending", false);
            NavigatorMapLifecycleJournal.Result saved = NavigatorMapLifecycleJournal.collect(app,
                    callerPackage, producerSession, new JSONArray(string(data, "lifecycleEvents", "[]")),
                    longValue(data, "lifecycleCursorSequence", 0L),
                    longValue(data, "lifecycleChunkSequence", 0L), integer(data, "lifecycleChunkIndex", 0),
                    (owner, producer, fragments) -> storeJournalBatch(app, owner, producer, frameSession, fragments),
                    acceptsPending ? 0L : NavigatorMapLifecycleJournal.LEGACY_WAIT_MS);
            if (!saved.error.isEmpty()) answer.putString("journalError", saved.error);
            if (saved.resumeSequence > 0) {
                answer.putString("journalOwner", callerPackage);
                answer.putString("journalSessionId", producerSession);
                answer.putLong("journalResumeSequence", saved.resumeSequence);
                answer.putInt("journalResumeChunk", saved.resumeChunk);
            }
            if (acceptsPending && saved.pending) {
                answer.putBoolean("journalPending", true);
                answer.putString("journalOwner", callerPackage);
                answer.putString("journalSessionId", producerSession);
            }
            if (saved.accepted) {
                answer.putBoolean("journalAccepted", true);
                answer.putString("journalOwner", callerPackage);
                answer.putString("journalSessionId", producerSession);
                answer.putLong("journalAckSequence", saved.ackSequence);
                answer.putLong("journalAckChunkSequence", saved.ackChunkSequence);
                answer.putInt("journalAckChunkIndex", saved.ackChunkIndex);
            }
        } catch (JSONException error) {
            answer.putString("journalError", android.util.Log.getStackTraceString(error));
            log(app, "navigator_map_capture journal_parse_error owner=" + field(callerPackage, 96)
                    + " producerSession=" + field(producerSession, 96) + " cause=" + android.util.Log.getStackTraceString(error));
        }
        return answer;
    }

    private static Bundle poll(Context app, Bundle data, String callerPackage, Bundle answer) {
        long now = SystemClock.elapsedRealtime();
        boolean detailed = HudPrefs.isDetailedDebugArtifactsEnabled(app);
        answer.putBoolean("detailedLogs", detailed);
        int updateRateHz = HudPrefs.mapUpdateRateHz(app);
        java.util.Map<HudMapProfile.Source, HudMapProfile> savedProfiles = HudMapProfiles.profiles(app);
        String lifeEvents = string(data, "lifecycleEvents", "[]");
        String logRequest = null;
        String timeoutLog = null;
        String cadenceLog = null;
        String producerStateLog = null;
        String renderStatsLog = null;
        String lifeSession = "";
        boolean acceptLifecycle = false;
        boolean modernLifecycle = false;
        String producerJournalOwner = string(data, "lifecycleOwner", "");
        String producerJournalSession = string(data, "lifecycleSessionId", "");
        modernLifecycle = !producerJournalSession.isEmpty();
        boolean lifecycleIdentityValid = !modernLifecycle
                || callerPackage.equals(producerJournalOwner);
        synchronized (LOCK) {
            if (!session.isEmpty()
                    && callerPackage.equals(ownerPackage)
                    && FRAME.isCurrent(ownerPackage, ownerGeneration, session)) {
                renderStatsLog = renderStatsLocked(data, callerPackage, session, now);
                answer.putBoolean("active", true);
                answer.putBoolean("journalEnabled", true);
                answer.putBoolean("fullSourceMemory", true);
                answer.putInt("outputMaxEdge", MAX_BITMAP_SIDE);
                answer.putLong("frameTimeoutMs", 2500L);
                answer.putLong("leaseMs", 6000L);
                answer.putString("session", session);
                HudMapProfile.Source paletteSource = MAPS_PACKAGE.equals(callerPackage)
                        ? HudMapProfile.Source.GOOGLE_MAPS : captureSource(expectedSource, activeSourceMode);
                if (paletteSource == null) paletteSource = HudMapProfile.Source.WAZE;
                if (paletteSource != null) {
                    HudMapProfile paletteProfile = overrideProfile != null && overrideProfile.source == paletteSource
                            ? overrideProfile : savedProfiles.get(paletteSource);
                    answer.putIntArray(MapPalette.KEY, (paletteProfile == null
                            ? MapPalette.DEFAULT : paletteProfile.palette).encode());
                }
                if (!"[]".equals(lifeEvents) && !lifeEvents.isEmpty() && lifecycleIdentityValid) {
                    acceptLifecycle = true;
                    lifeSession = session;
                }
                String producerState = "build=" + field(string(data, "build", ""), 96)
                        + " fullSourceMemory=" + booleanValue(data, "fullSourceMemory", false)
                        + " revision=" + field(string(data, "revision", ""), 64)
                        + " pid=" + integer(data, "pid", 0)
                        + " controller=" + field(string(data, "controller", ""), 160)
                        + " producerError=" + field(string(data, "producerError", ""), 384)
                        + " lifecycleJournalError=" + field(string(data, "lifecycleJournalError", ""), 128)
                        + " lifecyclePending=" + integer(data, "lifecyclePendingCount", 0)
                        + " lifecycleUnackedBatch=" + integer(data, "lifecycleUnackedBatchCount", 0)
                        + " lifecycleUnpersisted=" + longValue(data, "lifecycleUnpersistedCount", 0L)
                        + " backgroundState=" + field(string(data, "backgroundState", ""), 96)
                        + " carReadiness=" + field(string(data, "carReadiness", ""), 192);
                if (!producerState.equals(lastProducerState)) {
                    lastProducerState = producerState;
                    producerStateLog = "navigator_map_capture producer_state owner="
                            + field(ownerPackage, 96) + " session=" + session + " " + producerState;
                }
                if (pendingId != 0L && now - pendingAtElapsedMs >= NavigatorMapSessionState.FRESHNESS_MS) {
                    timeoutLog = "navigator_map_capture request_timeout owner="
                            + field(ownerPackage, 96) + " id=" + pendingId;
                    pendingId = 0L;
                    pendingAtElapsedMs = 0L;
                    requestSourceMode = null;
                    requestSourceModeRevision = -1L;
                    FRAME.resetCadence();
                }
                long producerMinimum = longValue(data, "minPollIntervalMs", 0L);
                long interval = Math.max(FRAME.requestIntervalMs(), producerMinimum > 0L
                        ? producerMinimum : NavigatorMapSessionState.IDLE_INTERVAL_MS);
                interval = Math.max(interval, 1000L / updateRateHz);
                boolean busy = booleanValue(data, "busy", false);
                boolean deadlinePoll = booleanValue(data, "deadlinePollSupported", false);
                long processingWaitMs = 0L;
                boolean waitTimedOut = false;
                boolean waitInterrupted = false;
                long deliveredId = longValue(data, "captureDeliveredId", 0L);
                String deliveredSession = string(data, "captureDeliveredSession", "");
                boolean matchingDelivery = deadlinePoll && !busy && deliveredId != 0L
                        && session.equals(deliveredSession) && processingId == deliveredId;
                if (matchingDelivery) {
                    String waitSession = session;
                    String waitOwner = ownerPackage;
                    long waitGeneration = ownerGeneration;
                    long waitStartedAt = SystemClock.elapsedRealtime();
                    long waitDeadline = waitStartedAt + 1000L;
                    while (session.equals(waitSession) && ownerPackage.equals(waitOwner)
                            && ownerGeneration == waitGeneration
                            && FRAME.isCurrent(waitOwner, waitGeneration, waitSession)
                            && processingId == deliveredId) {
                        long remaining = waitDeadline - SystemClock.elapsedRealtime();
                        if (remaining <= 0L) break;
                        try {
                            LOCK.wait(remaining);
                        } catch (InterruptedException interrupted) {
                            waitInterrupted = true;
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    long waitEndedAt = SystemClock.elapsedRealtime();
                    processingWaitMs = Math.max(0L, waitEndedAt - waitStartedAt);
                    waitTimedOut = !waitInterrupted && processingWaitMs >= 1000L
                            && session.equals(waitSession) && ownerPackage.equals(waitOwner)
                            && ownerGeneration == waitGeneration && processingId == deliveredId;
                    int refreshedRateHz = HudPrefs.mapUpdateRateHz(app);
                    now = SystemClock.elapsedRealtime();
                    if (!session.equals(waitSession) || !ownerPackage.equals(waitOwner)
                            || ownerGeneration != waitGeneration
                            || !FRAME.isCurrent(waitOwner, waitGeneration, waitSession)) {
                        answer.putBoolean("active", false);
                        answer.putLong("id", 0L);
                    } else {
                        updateRateHz = refreshedRateHz;
                        interval = Math.max(FRAME.requestIntervalMs(), producerMinimum > 0L
                                ? producerMinimum : NavigatorMapSessionState.IDLE_INTERVAL_MS);
                        interval = Math.max(interval, 1000L / updateRateHz);
                    }
                }
                if (deadlinePoll) answer.putBoolean("deadlinePoll", true);
                answer.putLong("pollIntervalMs", interval);
                if (interval != lastPollIntervalMs) {
                    cadenceLog = "navigator_map_capture cadence owner=" + field(ownerPackage, 96)
                            + " session=" + session + " pollIntervalMs=" + interval
                            + " cropIntervalMs=" + FRAME.requestIntervalMs()
                            + " updateRateHz=" + updateRateHz
                            + " producerMinMs=" + producerMinimum;
                    lastPollIntervalMs = interval;
                }
                boolean stillActive = answer.getBoolean("active", false);
                boolean canRequest = stillActive && pendingId == 0L && processingId == 0L && !busy;
                boolean due = lastRequestAtElapsedMs < 0L || now - lastRequestAtElapsedMs >= interval;
                if (canRequest && due) {
                    long requestStartedNs = SystemClock.elapsedRealtimeNanos();
                    now = requestStartedNs / 1_000_000L;
                    pendingId = nextRequestIdLocked();
                    pendingAtElapsedMs = now;
                    requestSourceMode = captureSource(expectedSource, activeSourceMode);
                    requestSourceModeRevision = activeSourceModeRevision;
                    lastRequestAtElapsedMs = now;
                    answer.putLong("id", pendingId);
                    if ("com.waze".equals(ownerPackage)) answer.putString("requestedWazeSource",
                            requestSourceMode == HudMapProfile.Source.WAZE_SURFACE ? "waze_surface" : "waze");
                    answer.putLong("requestNs", requestStartedNs);
                    answer.putLong("pollSkipCount", skippedPollCount);
                    answer.putLong("pollSkipElapsedMs", skippedPollStartedAtElapsedMs < 0L
                            ? 0L : Math.max(0L, now - skippedPollStartedAtElapsedMs));
                    answer.putString("pollSkipReason", lastPollSkipReason);
                    answer.putLong("processingWaitMs", processingWaitAccumulatedMs + processingWaitMs);
                    skippedPollCount = 0L;
                    skippedPollStartedAtElapsedMs = -1L;
                    lastPollSkipReason = "";
                    processingWaitAccumulatedMs = 0L;
                    if (detailed) logRequest = "navigator_map_capture request owner="
                            + field(ownerPackage, 96) + " session=" + session + " id=" + pendingId
                            + " requestedSource=" + sourceName(requestSourceMode)
                            + " pollIntervalMs=" + interval;
                } else if (stillActive) {
                    if (skippedPollCount == 0L) skippedPollStartedAtElapsedMs = now;
                    skippedPollCount++;
                    lastPollSkipReason = busy ? "producer_busy"
                            : pendingId != 0L ? "request_pending"
                            : processingId != 0L ? (waitTimedOut ? "processing_wait_timeout" : "processing")
                            : "cadence";
                    processingWaitAccumulatedMs = processingWaitMs
                            > Long.MAX_VALUE - processingWaitAccumulatedMs
                            ? Long.MAX_VALUE : processingWaitAccumulatedMs + processingWaitMs;
                }
                if (stillActive && deadlinePoll) {
                    long nextDelay = waitTimedOut ? CapturePollPolicy.MIN_MS
                            : CapturePollPolicy.nextPollDelayMs(lastRequestAtElapsedMs,
                                    interval, now, !canRequest && (busy || pendingId != 0L
                                            || processingId != 0L));
                    answer.putLong("nextPollDelayMs", nextDelay);
                }
            } else if (callerPackage.equals(stoppedOwnerPackage)
                    && string(data, "captureSession", "").equals(stoppedSession)
                    && !stoppedSession.isEmpty()
                    && now - stoppedAtElapsedMs < POST_STOP_JOURNAL_MS) {
                answer.putBoolean("journalEnabled", true);
                if (!"[]".equals(lifeEvents) && !lifeEvents.isEmpty() && lifecycleIdentityValid) {
                    acceptLifecycle = true;
                    lifeSession = stoppedSession;
                }
                renderStatsLog = renderStatsLocked(data, callerPackage, stoppedSession, now);
            }
        }
        if (timeoutLog != null) {
            log(app, timeoutLog);
        }
        if (cadenceLog != null) log(app, cadenceLog);
        if (renderStatsLog != null) log(app, renderStatsLog);
        if (producerStateLog != null) {
            log(app, producerStateLog);
        }
        if (logRequest != null) {
            log(app, logRequest);
        }
        if (acceptLifecycle) {
            if (modernLifecycle) {
                try {
                    final String journalFrameSession = lifeSession;
                    NavigatorMapLifecycleJournal.Result journal = NavigatorMapLifecycleJournal.acceptLater(
                            app, callerPackage, producerJournalSession, new JSONArray(lifeEvents),
                            longValue(data, "lifecycleCursorSequence", 0L),
                            longValue(data, "lifecycleChunkSequence", 0L),
                            integer(data, "lifecycleChunkIndex", 0),
                            (journalOwner, producerSession, fragments) -> storeJournalBatch(
                                    app, journalOwner, producerSession, journalFrameSession, fragments));
                    if (!journal.error.isEmpty()) answer.putString("journalError", journal.error);
                    if (journal.accepted) {
                        answer.putBoolean("journalAccepted", true);
                        answer.putString("journalOwner", callerPackage);
                        answer.putString("journalSessionId", producerJournalSession);
                        answer.putLong("journalAckSequence", journal.ackSequence);
                        answer.putLong("journalAckChunkSequence", journal.ackChunkSequence);
                        answer.putInt("journalAckChunkIndex", journal.ackChunkIndex);
                    }
                } catch (JSONException error) {
                    log(app, "navigator_map_capture journal_parse_error owner="
                            + field(callerPackage, 96) + " session=" + field(producerJournalSession, 96)
                            + " cause=" + android.util.Log.getStackTraceString(error));
                }
            } else {
                logLifecycleEvents(app, callerPackage, lifeSession, lifeEvents);
                answer.putBoolean("journalAccepted", true);
            }
        }
        return answer;
    }

    private static Bundle receiveResult(
            Context app,
            Bundle data,
            String callerPackage,
            Bundle answer) {
        long receivedAt = SystemClock.elapsedRealtime();
        long id = longValue(data, "id", 0L);
        String resultSession = string(data, "session", "");
        long generation;
        long modeRevision;
        HudMapProfile.Source modeAtRequest;
        HudMapProfile.Source expectedAtRequest;
        Handler receiverWorker;
        boolean rejected;
        synchronized (LOCK) {
            rejected = session.isEmpty()
                    || !callerPackage.equals(ownerPackage)
                    || !FRAME.isCurrent(ownerPackage, ownerGeneration, session)
                    || !session.equals(resultSession)
                    || id == 0L || id != pendingId || processingId != 0L;
            if (!rejected) {
                pendingId = 0L;
                pendingAtElapsedMs = 0L;
                modeAtRequest = requestSourceMode;
                modeRevision = requestSourceModeRevision;
                requestSourceMode = null;
                requestSourceModeRevision = -1L;
                expectedAtRequest = expectedSource;
                processingId = id;
                generation = ownerGeneration;
                receiverWorker = worker;
            } else {
                generation = -1L;
                modeRevision = -1L;
                modeAtRequest = null;
                expectedAtRequest = null;
                receiverWorker = null;
            }
        }
        if (rejected) {
            log(app, "navigator_map_capture result_rejected owner="
                    + field(callerPackage, 96) + " session=" + field(resultSession, 96)
                    + " id=" + id + " reason=stale_session_or_request");
            return answer;
        }

        String status = string(data, "status", "missing_status");
        boolean detailedCopy = HudPrefs.isDetailedDebugArtifactsEnabled(app);
        long copyStarted = detailedCopy ? SystemClock.elapsedRealtimeNanos() : 0L;
        if (detailedCopy) data.putLong("collectorReceiptMs", receivedAt);
        Bitmap bitmap;
        try {
            bitmap = bitmap(data);
            logFailureEpisode(app, bitmapFailures.recovered());
        } catch (android.system.ErrnoException | RuntimeException | OutOfMemoryError error) {
            logFailureEpisode(app, bitmapFailures.record(FailureDiagnostics.format(error, "map-bitmap", callerPackage)));
            finishProcessing(resultSession, id);
            if (detailedCopy) data.putLong("receiverCopyNs", SystemClock.elapsedRealtimeNanos() - copyStarted);
            logResultError(app, callerPackage, resultSession, id, status, "bitmap_decode_failed", data);
            answer.putString("error", "bitmap_decode_failed");
            return answer;
        }
        if (detailedCopy) data.putLong("receiverCopyNs", SystemClock.elapsedRealtimeNanos() - copyStarted);
        String invalidReason = validateBitmap(bitmap, status);
        answer.putBoolean("accepted", true);
        if (invalidReason != null) {
            recycle(bitmap);
            finishProcessing(resultSession, id);
            logResultError(app, callerPackage, resultSession, id, status, invalidReason, data);
            return answer;
        }
        HudMapProfile.Source validatedSource = classifySource(callerPackage, string(data, "source", ""),
                string(data, "frameSourceMode", ""), string(data, "backgroundState", ""), modeAtRequest,
                longValue(data, "captureProtocol", 0L));
        if (!NavigatorMapSessionState.isFreshReceipt(receivedAt, SystemClock.elapsedRealtime())) {
            recycle(bitmap);
            finishProcessing(resultSession, id);
            logResultError(app, callerPackage, resultSession, id, status, "expired_during_copy", data);
            return answer;
        }
        synchronized (LOCK) {
            if ((expectedAtRequest != null && validatedSource != expectedAtRequest)
                    || (WAZE_PACKAGE.equals(callerPackage) && activeSourceModeRevision != modeRevision)
                    || !FRAME.acceptReceipt(callerPackage, generation, resultSession, receivedAt,
                            SystemClock.elapsedRealtime())) {
                recycle(bitmap);
                finishProcessing(resultSession, id);
                FRAME.resetCadence();
                log(app, "navigator_map_capture result_rejected owner=" + field(callerPackage, 96)
                        + " id=" + id + " reason=wrong_source_or_stale_receipt"
                        + " frameSourceMode=" + field(string(data, "frameSourceMode", ""), 64));
                return answer;
            }
            scheduleExpiryLocked(callerPackage, generation, resultSession, FRAME.frameSequence(), receivedAt);
        }
        Bitmap acceptedBitmap = bitmap;
        if (detailedCopy) {
            data.putLong("collectorEnqueueNs", SystemClock.elapsedRealtimeNanos());
        }
        if (receiverWorker == null || !receiverWorker.post(() -> processFrame(
                app, callerPackage, generation, resultSession, id, receivedAt,
                modeAtRequest, modeRevision, expectedAtRequest,
                status, data, acceptedBitmap))) {
            recycle(acceptedBitmap);
            finishProcessing(resultSession, id);
            logResultError(app, callerPackage, resultSession, id, status, "receiver_stopped", data);
        }
        return answer;
    }

    private static void processFrame(
            Context app,
            String callerPackage,
            long generation,
            String resultSession,
            long id,
            long receivedAt,
            HudMapProfile.Source modeAtRequest,
            long modeRevisionAtRequest,
            HudMapProfile.Source expectedAtRequest,
            String status,
            Bundle data,
            Bitmap bitmap) {
        boolean retained = false;
        Bitmap crop = null;
        final boolean detailedTiming = data.containsKey("collectorEnqueueNs")
                && HudPrefs.isDetailedDebugArtifactsEnabled(app);
        if (detailedTiming) {
            data.putLong("collectorQueueNs", SystemClock.elapsedRealtimeNanos()
                    - data.getLong("collectorEnqueueNs"));
        }
        try {
            String sourceMetadata = string(data, "source", "");
            String backgroundState = string(data, "backgroundState", "");
            HudMapProfile.Source frameSource = classifySource(
                    callerPackage, sourceMetadata, string(data, "frameSourceMode", ""), backgroundState, modeAtRequest, longValue(data, "captureProtocol", 0L));
            if (expectedAtRequest != null && frameSource != expectedAtRequest) {
                synchronized (LOCK) {
                    if (session.equals(resultSession)) FRAME.resetCadence();
                }
                log(app, "navigator_map_capture result_rejected owner="
                        + field(callerPackage, 96) + " id=" + id + " reason=wrong_source"
                        + " expectedSource=" + sourceName(expectedAtRequest)
                        + " actualSource=" + sourceName(frameSource)
                        + " frameSourceMode=" + field(string(data, "frameSourceMode", ""), 64)
                        + " sourceMetadata=" + field(sourceMetadata, 160)
                        + " backgroundState=" + field(backgroundState, 96));
                return;
            }
            synchronized (LOCK) {
                if (WAZE_PACKAGE.equals(callerPackage)
                        && activeSourceModeRevision != modeRevisionAtRequest) {
                    log(app, "navigator_map_capture result_rejected owner="
                            + field(callerPackage, 96) + " id=" + id
                            + " reason=source_mode_changed");
                    return;
                }
            }

            if (!NavigatorMapSessionState.isFreshReceipt(receivedAt, SystemClock.elapsedRealtime())) {
                logResultError(app, callerPackage, resultSession, id, status, "expired_before_crop", data);
                return;
            }
            ProfileSelection selection = profileSelection(app, frameSource);
            long cropStart = SystemClock.elapsedRealtimeNanos();
            long cpuStart = detailedTiming ? android.os.Debug.threadCpuTimeNanos() : 0L;
            crop = HudMapImage.profileCrop(bitmap, selection.profile);
            if (detailedTiming) data.putLong("cropCpuNs", android.os.Debug.threadCpuTimeNanos() - cpuStart);
            if (crop == null) throw new IllegalStateException("empty_crop");
            if (detailedTiming) data.putLong("cropNs", SystemClock.elapsedRealtimeNanos() - cropStart);
            long compareStart = SystemClock.elapsedRealtimeNanos();
            cpuStart = detailedTiming ? android.os.Debug.threadCpuTimeNanos() : 0L;
            String inputHash = pixelHash(crop);
            if (detailedTiming) data.putLong("cropHashCpuNs", android.os.Debug.threadCpuTimeNanos() - cpuStart);
            if (detailedTiming) data.putLong("cropHashNs", SystemClock.elapsedRealtimeNanos() - compareStart);
            NavigatorMapSessionState.FrameUpdate update = NavigatorMapSessionState.FrameUpdate.REJECTED;
            long sequence = 0L;
            long revision = 0L;
            Runnable notify = null;
            boolean sameInput = false;
            byte[] samePng = EMPTY_PNG;
            Bitmap replacedRaw = null;
            synchronized (LOCK) {
                if (processingId == id
                        && FRAME.isCurrent(callerPackage, generation, resultSession)
                        && selection.epoch == profileEpoch
                        && (!WAZE_PACKAGE.equals(callerPackage)
                        || activeSourceModeRevision == modeRevisionAtRequest)
                        && rawBitmap != null && !rawBitmap.isRecycled()
                        && FRAME.hasSameInputPixels(callerPackage, generation, resultSession,
                                inputHash, frameSource, selection.epoch)) {
                    update = FRAME.refreshSameInput(
                            callerPackage, generation, resultSession, inputHash,
                            frameSource, selection.epoch,
                            receivedAt, SystemClock.elapsedRealtime());
                    sameInput = update == NavigatorMapSessionState.FrameUpdate.SAME;
                }
                if (sameInput) {
                    replacedRaw = retainRawLocked(bitmap, receivedAt, frameSource,
                            inputHash, sourceMetadata, backgroundState);
                    retained = true;
                    samePng = FRAME.pngForSnapshot();
                    sequence = FRAME.frameSequence();
                    rawFrameSequence = sequence;
                    revision = FRAME.revision();
                    scheduleExpiryLocked(callerPackage, generation, resultSession, sequence, receivedAt);
                }
            }
            if (sameInput) {
                recycle(replacedRaw);
                logFrame(app, callerPackage, resultSession, id, status, "same", bitmap,
                        receivedAt, data, inputHash, samePng, frameSource, selection);
                return;
            }

            if (!NavigatorMapSessionState.isFreshReceipt(receivedAt, SystemClock.elapsedRealtime())) {
                logResultError(app, callerPackage, resultSession, id, status, "expired_before_encode", data);
                return;
            }
            long encodeStart = SystemClock.elapsedRealtimeNanos();
            cpuStart = detailedTiming ? android.os.Debug.threadCpuTimeNanos() : 0L;
            byte[] png = HudMapImage.encodePng(crop);
            if (detailedTiming) data.putLong("pngEncodeCpuNs", android.os.Debug.threadCpuTimeNanos() - cpuStart);
            if (detailedTiming) data.putLong("pngEncodeNs", SystemClock.elapsedRealtimeNanos() - encodeStart);
            if (png == null || png.length == 0) {
                logResultError(app, callerPackage, resultSession, id, status, "empty_cropped_png", data);
                return;
            }
            if (!NavigatorMapSessionState.isFreshReceipt(receivedAt, SystemClock.elapsedRealtime())) {
                logResultError(app, callerPackage, resultSession, id, status, "expired_after_encode", data);
                return;
            }
            long publishStart = detailedTiming ? SystemClock.elapsedRealtimeNanos() : 0;
            String outputHash = sha256(png);
            long latestCatalogRevision = HudMapProfiles.revision(app);
            String publishFailure = null;
            replacedRaw = null;
            synchronized (LOCK) {
                if (processingId == id) {
                    if (WAZE_PACKAGE.equals(callerPackage)
                            && activeSourceModeRevision != modeRevisionAtRequest) {
                        publishFailure = "stale_source_mode";
                    } else if (latestCatalogRevision != selection.catalogRevision) {
                        if (catalogRevision != latestCatalogRevision) {
                            catalogRevision = latestCatalogRevision;
                            profileEpoch++;
                        }
                        if (FRAME.isCurrent(callerPackage, generation, resultSession)) {
                            replacedRaw = retainRawLocked(bitmap, receivedAt, frameSource,
                                    inputHash, sourceMetadata, backgroundState);
                            retained = true;
                            scheduleRecropLocked();
                        }
                        publishFailure = "stale_profile_revision";
                    } else if (selection.epoch != profileEpoch) {
                        if (FRAME.isCurrent(callerPackage, generation, resultSession)) {
                            replacedRaw = retainRawLocked(bitmap, receivedAt, frameSource,
                                    inputHash, sourceMetadata, backgroundState);
                            retained = true;
                            scheduleRecropLocked();
                        }
                        publishFailure = "stale_profile_epoch";
                    } else {
                        update = FRAME.publish(
                                callerPackage, generation, resultSession, inputHash, outputHash,
                                png, frameSource, selection.epoch,
                                receivedAt, SystemClock.elapsedRealtime());
                    }
                    sequence = FRAME.frameSequence();
                    revision = FRAME.revision();
                    if (update != NavigatorMapSessionState.FrameUpdate.REJECTED) {
                        replacedRaw = retainRawLocked(bitmap, receivedAt, frameSource,
                                inputHash, sourceMetadata, backgroundState);
                        retained = true;
                        rawFrameSequence = sequence;
                        scheduleExpiryLocked(callerPackage, generation, resultSession, sequence, receivedAt);
                    }
                    if (update == NavigatorMapSessionState.FrameUpdate.CHANGED) {
                        cachedSnapshot = null;
                        notify = onFrameChanged;
                    }
                }
            }
            recycle(replacedRaw);
            if (detailedTiming) data.putLong("collectorPublishNs", SystemClock.elapsedRealtimeNanos() - publishStart);
            if (publishFailure != null) {
                log(app, "navigator_map_capture frame_discarded owner="
                        + field(callerPackage, 96) + " id=" + id + " reason=" + publishFailure
                        + " profile=" + profileName(selection.profile)
                        + " profileRevision=" + selection.catalogRevision
                        + " source=" + sourceName(frameSource));
                return;
            }
            if (update == NavigatorMapSessionState.FrameUpdate.REJECTED) {
                logResultError(app, callerPackage, resultSession, id, status,
                        NavigatorMapSessionState.isFreshReceipt(receivedAt, SystemClock.elapsedRealtime())
                                ? "stale_session" : "expired_at_publish", data);
                return;
            }
            logFrame(app, callerPackage, resultSession, id, status,
                    update == NavigatorMapSessionState.FrameUpdate.SAME ? "same_crop" : "changed",
                    bitmap, receivedAt, data, inputHash, png, frameSource, selection);
            logFailureEpisode(app, processingFailures.recovered());
            runCallback(notify, app);
        } catch (RuntimeException | NoSuchAlgorithmException | OutOfMemoryError error) {
            logFailureEpisode(app, processingFailures.record(FailureDiagnostics.format(error, "map-process", callerPackage)));
            logResultError(app, callerPackage, resultSession, id, status,
                    "processing_" + error.getClass().getSimpleName(), data);
        } finally {
            recycle(crop);
            if (!retained) recycle(bitmap);
            finishProcessing(resultSession, id);
        }
    }

    private static ProfileSelection profileSelection(
            Context app,
            HudMapProfile.Source source) {
        long savedRevision = HudMapProfiles.revision(app);
        HudMapProfile saved = source == null ? null : HudMapProfiles.resolve(app, source);
        synchronized (LOCK) {
            if (catalogRevision != savedRevision) {
                catalogRevision = savedRevision;
                profileEpoch++;
                FRAME.resetCadence();
            }
            HudMapProfile selected = source != null && overrideProfile != null
                    && overrideProfile.source == source ? overrideProfile : saved;
            return new ProfileSelection(selected, savedRevision, profileEpoch);
        }
    }

    private static HudMapProfile.Source classifySource(
            String owner,
            String sourceMetadata,
            String producerMode,
            String backgroundState,
            HudMapProfile.Source activeMode, long protocol) {
        String className = rendererClassName(sourceMetadata);
        if (MAPS_PACKAGE.equals(owner)) {
            return className.isEmpty() ? null : HudMapProfile.Source.GOOGLE_MAPS;
        }
        if (!WAZE_PACKAGE.equals(owner) || (protocol < 2L && !"com.waze.map.opengl.w".equals(className))) {
            return null;
        }
        // New producers identify the exact renderer at capture time, independently
        // of direct navigation or lifecycle metadata sampled later on another thread.
        if (!producerMode.isEmpty()) {
            if ("waze".equals(producerMode)) return HudMapProfile.Source.WAZE;
            if ("waze_surface".equals(producerMode)) return HudMapProfile.Source.WAZE_SURFACE;
            return null;
        }
        if ("waze_car_frame_received".equals(backgroundState)) {
            return HudMapProfile.Source.WAZE_SURFACE;
        }
        if ("waze_frame_received".equals(backgroundState)) {
            return HudMapProfile.Source.WAZE;
        }
        if (activeMode == HudMapProfile.Source.WAZE
                || activeMode == HudMapProfile.Source.WAZE_SURFACE) {
            return activeMode;
        }
        return null;
    }

    private static String rendererClassName(String sourceMetadata) {
        int at = sourceMetadata == null ? -1 : sourceMetadata.lastIndexOf('@');
        if (at <= 0 || at == sourceMetadata.length() - 1) return "";
        for (int i = at + 1; i < sourceMetadata.length(); i++) {
            char value = sourceMetadata.charAt(i);
            if (!((value >= '0' && value <= '9') || (value >= 'a' && value <= 'f')
                    || (value >= 'A' && value <= 'F'))) return "";
        }
        return sourceMetadata.substring(0, at);
    }

    private static Bitmap retainRawLocked(
            Bitmap bitmap,
            long receivedAt,
            HudMapProfile.Source source,
            String inputPixelHash,
            String sourceMetadata,
            String backgroundState) {
        Bitmap previous = rawBitmap;
        rawBitmap = bitmap;
        rawFrameReceiptElapsedMs = receivedAt;
        rawFrameSequence = FRAME.frameSequence();
        rawSource = source;
        rawInputPixelHash = inputPixelHash;
        rawSourceMetadata = field(sourceMetadata, 160);
        rawBackgroundState = field(backgroundState, 96);
        return previous == bitmap ? null : previous;
    }

    private static void scheduleRecropLocked() {
        if (worker == null || session.isEmpty() || rawBitmap == null) return;
        cancelRecropLocked();
        long serial = ++recropSerial;
        String expectedOwner = ownerPackage;
        long expectedGeneration = ownerGeneration;
        String expectedSession = session;
        long expectedRawSequence = rawFrameSequence;
        Runnable task = () -> recropLatest(
                expectedOwner, expectedGeneration, expectedSession, expectedRawSequence, serial);
        recropRunnable = task;
        worker.post(task);
    }

    private static void cancelRecropLocked() {
        if (worker != null && recropRunnable != null) worker.removeCallbacks(recropRunnable);
        recropRunnable = null;
        recropSerial++;
    }

    private static void recropLatest(
            String expectedOwner,
            long expectedGeneration,
            String expectedSession,
            long expectedRawSequence,
            long serial) {
        Bitmap sourceBitmap;
        HudMapProfile.Source source;
        long receivedAt;
        String inputHash;
        String sourceMetadata;
        String backgroundState;
        synchronized (LOCK) {
            if (serial != recropSerial || rawBitmap == null
                    || rawFrameSequence != expectedRawSequence
                    || !FRAME.isCurrent(expectedOwner, expectedGeneration, expectedSession)) return;
            recropRunnable = null;
            sourceBitmap = rawBitmap;
            source = rawSource;
            receivedAt = rawFrameReceiptElapsedMs;
            inputHash = rawInputPixelHash;
            sourceMetadata = rawSourceMetadata;
            backgroundState = rawBackgroundState;
        }
        Context app = appContext;
        if (app == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - receivedAt >= NavigatorMapSessionState.FRESHNESS_MS) {
            expireRetainedFrame(expectedOwner, expectedGeneration, expectedSession, source,
                    sourceMetadata, backgroundState);
            return;
        }
        ProfileSelection selection = profileSelection(app, source);
        Bitmap crop = HudMapImage.profileCrop(sourceBitmap, selection.profile);
        if (crop == null) return;
        byte[] png;
        String outputHash;
        try {
            inputHash = pixelHash(crop);
            png = HudMapImage.encodePng(crop);
            if (png.length == 0) return;
            outputHash = sha256(png);
        } catch (NoSuchAlgorithmException impossible) {
            return;
        } finally { recycle(crop); }
        long latestCatalogRevision = HudMapProfiles.revision(app);
        Runnable notify = null;
        long revision = 0L;
        long sequence = 0L;
        NavigatorMapSessionState.FrameUpdate update = NavigatorMapSessionState.FrameUpdate.REJECTED;
        boolean expired = false;
        Bitmap expiredRaw = null;
        synchronized (LOCK) {
            if (serial != recropSerial || rawBitmap != sourceBitmap
                    || rawFrameSequence != expectedRawSequence
                    || !FRAME.isCurrent(expectedOwner, expectedGeneration, expectedSession)) return;
            if (latestCatalogRevision != selection.catalogRevision) {
                if (catalogRevision != latestCatalogRevision) {
                    catalogRevision = latestCatalogRevision;
                    profileEpoch++;
                }
                scheduleRecropLocked();
                return;
            }
            if (selection.epoch != profileEpoch) {
                scheduleRecropLocked();
                return;
            }
            update = FRAME.publish(expectedOwner, expectedGeneration, expectedSession,
                    inputHash, outputHash, png, source, selection.epoch,
                    receivedAt, SystemClock.elapsedRealtime());
            if (update == NavigatorMapSessionState.FrameUpdate.REJECTED) {
                expired = FRAME.expireIfStale(SystemClock.elapsedRealtime());
                if (expired) {
                    cancelExpiryLocked();
                    cachedSnapshot = null;
                    expiredRaw = detachRawLocked();
                    notify = onFrameChanged;
                }
            } else {
                sequence = FRAME.frameSequence();
                rawFrameSequence = sequence;
                revision = FRAME.revision();
                scheduleExpiryLocked(expectedOwner, expectedGeneration, expectedSession,
                        sequence, receivedAt);
                if (update == NavigatorMapSessionState.FrameUpdate.CHANGED) {
                    cachedSnapshot = null;
                    notify = onFrameChanged;
                }
            }
        }
        if (expiredRaw != null) recycle(expiredRaw);
        log(app, "navigator_map_capture frame_recropped owner=" + field(expectedOwner, 96)
                + " session=" + expectedSession + " source=" + sourceName(source)
                + " sourceMetadata=" + field(sourceMetadata, 160)
                + " backgroundState=" + field(backgroundState, 96)
                + " profile=" + profileName(selection.profile)
                + " profileRevision=" + selection.catalogRevision
                + " profileEpoch=" + selection.epoch
                + " revision=" + revision
                + " result=" + update.name().toLowerCase(java.util.Locale.ROOT));
        if (update != NavigatorMapSessionState.FrameUpdate.REJECTED) {
            saveFrameArtifacts(app, expectedOwner, expectedSession, sequence,
                    png, source, selection);
        }
        runCallback(notify, app);
    }

    private static void expireRetainedFrame(
            String expectedOwner,
            long expectedGeneration,
            String expectedSession,
            HudMapProfile.Source source,
            String sourceMetadata,
            String backgroundState) {
        Context app = appContext;
        Runnable notify = null;
        Bitmap expiredRaw = null;
        long revision;
        boolean expired;
        synchronized (LOCK) {
            expired = FRAME.isCurrent(expectedOwner, expectedGeneration, expectedSession)
                    && FRAME.expireIfStale(SystemClock.elapsedRealtime());
            if (expired) {
                cancelExpiryLocked();
                cachedSnapshot = null;
                expiredRaw = detachRawLocked();
                notify = onFrameChanged;
            }
            revision = FRAME.revision();
        }
        if (expiredRaw != null) recycle(expiredRaw);
        if (expired) {
            log(app, "navigator_map_capture frame_expired owner=" + field(expectedOwner, 96)
                    + " session=" + expectedSession + " source=" + sourceName(source)
                    + " sourceMetadata=" + field(sourceMetadata, 160)
                    + " backgroundState=" + field(backgroundState, 96)
                    + " revision=" + revision);
            runCallback(notify, app);
        }
    }

    private static Bitmap detachRawLocked() {
        Bitmap detached = rawBitmap;
        rawBitmap = null;
        rawFrameReceiptElapsedMs = 0L;
        rawFrameSequence = 0L;
        rawSource = null;
        rawInputPixelHash = "";
        rawSourceMetadata = "";
        rawBackgroundState = "";
        return detached;
    }

    private static void recycleAfterPendingWork(Handler handler, Bitmap bitmap) {
        if (bitmap == null) return;
        if (handler == null || !handler.post(() -> recycle(bitmap))) recycle(bitmap);
    }

    private static final class ProfileSelection {
        final HudMapProfile profile;
        final long catalogRevision;
        final long epoch;

        ProfileSelection(HudMapProfile profile, long catalogRevision, long epoch) {
            this.profile = profile;
            this.catalogRevision = catalogRevision;
            this.epoch = epoch;
        }
    }

    private static void onExpiry(
            String expectedOwner,
            long expectedGeneration,
            String expectedSession,
            long expectedFrameSequence) {
        Runnable notify = null;
        Context app = null;
        boolean expired;
        long revision;
        HudMapProfile.Source source;
        Bitmap expiredRaw = null;
        synchronized (LOCK) {
            expiryRunnable = null;
            long now = SystemClock.elapsedRealtime();
            source = FRAME.source();
            expired = FRAME.isCurrent(expectedOwner, expectedGeneration, expectedSession)
                    && FRAME.expireIfDue(expectedSession, expectedFrameSequence, now);
            if (expired) {
                cachedSnapshot = null;
                expiredRaw = detachRawLocked();
                notify = onFrameChanged;
                app = appContext;
            } else if (FRAME.isCurrent(expectedOwner, expectedGeneration, expectedSession)
                    && FRAME.hasFrame()) {
                scheduleExpiryLocked(expectedOwner, expectedGeneration, expectedSession,
                        FRAME.frameSequence(), FRAME.receivedAtElapsedMs());
            }
            revision = FRAME.revision();
        }
        if (expired) {
            recycle(expiredRaw);
            log(app, "navigator_map_capture frame_expired owner=" + field(expectedOwner, 96)
                    + " session=" + expectedSession + " source=" + sourceName(source)
                    + " revision=" + revision);
            runCallback(notify, app);
        }
    }

    private static void scheduleExpiryLocked(
            String expectedOwner,
            long expectedGeneration,
            String expectedSession,
            long frameSequence,
            long receivedAt) {
        if (worker == null) {
            return;
        }
        cancelExpiryLocked();
        long age = Math.max(0L, SystemClock.elapsedRealtime() - receivedAt);
        long delay = Math.max(0L, NavigatorMapSessionState.FRESHNESS_MS - age);
        Runnable task = () -> onExpiry(
                expectedOwner, expectedGeneration, expectedSession, frameSequence);
        expiryRunnable = task;
        worker.postDelayed(task, delay);
    }

    private static void cancelExpiryLocked() {
        if (worker != null && expiryRunnable != null) {
            worker.removeCallbacks(expiryRunnable);
        }
        expiryRunnable = null;
    }

    private static void finishProcessing(String expectedSession, long id) {
        synchronized (LOCK) {
            if (session.equals(expectedSession) && processingId == id) {
                processingId = 0L;
                LOCK.notifyAll();
            }
        }
    }

    private static long nextRequestIdLocked() {
        requestSerial++;
        if (requestSerial == 0L) {
            requestSerial++;
        }
        return requestSerial;
    }

    private static void rememberStoppedLocked() {
        stoppedOwnerPackage = ownerPackage;
        stoppedSession = session;
        stoppedAtElapsedMs = SystemClock.elapsedRealtime();
    }

    private static void ensureWorkerLocked() {
        if (workerThread != null && worker != null) {
            return;
        }
        workerThread = new HandlerThread(
                "BydHudNavigatorMapReceiver", Process.THREAD_PRIORITY_BACKGROUND);
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
    }

    private static boolean isSupportedPackage(String packageName) {
        return WAZE_PACKAGE.equals(packageName) || MAPS_PACKAGE.equals(packageName);
    }

    private static boolean uidOwnsPackage(Context context, int uid, String packageName) {
        if (context == null) {
            return false;
        }
        String[] packages = context.getPackageManager().getPackagesForUid(uid);
        if (packages == null) {
            return false;
        }
        for (String candidate : packages) {
            if (packageName.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static Bitmap bitmap(Bundle data) throws android.system.ErrnoException {
            data.setClassLoader(Bitmap.class.getClassLoader());
            SharedMemory shared = data.getParcelable("sourceMemory");
            if (shared != null) {
                Bitmap source = null;
                try {
                    int width = data.getInt("bitmapWidth"), height = data.getInt("bitmapHeight");
                    long bytes = (long) width * height * 4;
                    if (width < 1 || height < 1 || width > MAX_BITMAP_SIDE || height > MAX_BITMAP_SIDE
                            || bytes != shared.getSize()) throw new IllegalArgumentException("Invalid shared bitmap dimensions or size");
                    source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                    ByteBuffer pixels = shared.mapReadOnly();
                    try { source.copyPixelsFromBuffer(pixels); }
                    finally { SharedMemory.unmap(pixels); }
                    Bitmap result = source;
                    source = null;
                    return result;
                } finally {
                    recycle(source);
                }
            }
            Object value = data.getParcelable("bitmap");
            return value instanceof Bitmap ? (Bitmap) value : null;
    }

    private static void logFailureEpisode(Context app, String detail) {
        if (detail != null) log(app, detail);
    }

    private static String validateBitmap(Bitmap bitmap, String status) {
        if (!"ok".equals(status)) {
            return "producer_status";
        }
        if (bitmap == null || bitmap.isRecycled()) {
            return "bitmap_missing";
        }
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        long byteCount = bitmap.getByteCount();
        Bitmap.Config config = bitmap.getConfig();
        if (width < 1 || height < 1 || width > MAX_BITMAP_SIDE || height > MAX_BITMAP_SIDE
                || (long) width * height > (long) MAX_BITMAP_SIDE * MAX_BITMAP_SIDE
                || byteCount < 1L || byteCount > MAX_BITMAP_BYTES
                || config == null || config == Bitmap.Config.HARDWARE) {
            return "bitmap_bounds";
        }
        return null;
    }

    private static String pixelHash(Bitmap bitmap) throws NoSuchAlgorithmException {
        byte[] config = bitmap.getConfig().name().getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(bitmap.getByteCount() + config.length + 12);
        buffer.putInt(bitmap.getWidth());
        buffer.putInt(bitmap.getHeight());
        buffer.putInt(config.length);
        buffer.put(config);
        bitmap.copyPixelsToBuffer(buffer);
        return sha256(buffer.array());
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        char[] digits = "0123456789abcdef".toCharArray();
        char[] result = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int value = digest[i] & 0xff;
            result[i * 2] = digits[value >>> 4];
            result[i * 2 + 1] = digits[value & 0x0f];
        }
        return new String(result);
    }

    private static String frameLogSession = "";
    private static long lastFrameHealthMs;
    private static long framesSinceHealth;

    private static void logFrame(
            Context app,
            String callerPackage,
            String frameSession,
            long id,
            String status,
            String pixelChange,
            Bitmap bitmap,
            long receivedAt,
            Bundle data,
            String inputHash,
            byte[] png,
            HudMapProfile.Source source,
            ProfileSelection selection) {
        long age = Math.max(0L, SystemClock.elapsedRealtime() - receivedAt);
        saveFrameArtifacts(app, callerPackage, frameSession, id, png, source, selection);
        markProcessingComplete(data);
        if (!HudPrefs.isDetailedDebugArtifactsEnabled(app)) {
            long now = SystemClock.elapsedRealtime();
            long requestNs = longValue(data, "requestNs", 0L);
            long totalMs = requestNs > 0L ? Math.max(0L, now - requestNs / 1_000_000L) : 0L;
            boolean first = !frameSession.equals(frameLogSession);
            framesSinceHealth++;
            if (first || now - lastFrameHealthMs >= 10000L || totalMs >= 1000L) {
                log(app, "navigator_map_capture frame_health owner=" + field(callerPackage, 96)
                        + " session=" + frameSession + " id=" + id + " first=" + first
                        + " frames=" + framesSinceHealth + " totalMs=" + totalMs
                        + " receivedAgeMs=" + age + " paletteApplied=" + paletteApplied(data));
                lastFrameHealthMs = now; frameLogSession = frameSession; framesSinceHealth = 0L;
            }
            return;
        }
        log(app, "navigator_map_capture frame owner=" + field(callerPackage, 96)
                + " session=" + frameSession + " id=" + id
                + " status=" + field(status, 64) + " source=" + field(string(data, "source", ""), 96)
                + " receiverCopyNs=" + longValue(data, "receiverCopyNs", 0L)
                + " collectorQueueNs=" + longValue(data, "collectorQueueNs", 0L)
                + " cropCpuNs=" + longValue(data, "cropCpuNs", 0L)
                + " cropHashCpuNs=" + longValue(data, "cropHashCpuNs", 0L)
                + " pngEncodeCpuNs=" + longValue(data, "pngEncodeCpuNs", 0L)
                + " producerFinishQueueNs=" + longValue(data, "producerFinishQueueNs", 0L)
                + " producerFinishCpuNs=" + longValue(data, "producerFinishCpuNs", 0L)
                + " cropNs=" + longValue(data, "cropNs", 0L)
                + " cropHashNs=" + longValue(data, "cropHashNs", 0L)
                + " pngEncodeNs=" + longValue(data, "pngEncodeNs", 0L)
                + " conversionNs=" + longValue(data, "conversionNs", 0L)
                + " sharedCopyNs=" + longValue(data, "sharedCopyNs", 0L)
                + " collectorPublishNs=" + longValue(data, "collectorPublishNs", 0L)
                + " frameSource=" + sourceName(source)
                + " profile=" + profileName(selection.profile)
                + " profileRevision=" + selection.catalogRevision
                + " profileEpoch=" + selection.epoch
                + " paletteApplied=" + paletteApplied(data)
                + " size=" + bitmap.getWidth() + "x" + bitmap.getHeight()
                + " receivedAgeMs=" + age + " pixels=" + pixelChange
                + " inputHash=" + inputHash
                + timing(data));
    }

    private static void saveFrameArtifacts(Context app, String owner, String frameSession,
            long id, byte[] croppedPng,
            HudMapProfile.Source source, ProfileSelection selection) {
        if (!HudPrefs.isDetailedDebugArtifactsEnabled(app) || croppedPng.length == 0) return;
        String day = NavCaptureStore.todayDir();
        String cropHash;
        try { cropHash = sha256(croppedPng); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        String artifactKey = day + ":" + cropHash;
        if (!PENDING_ARTIFACTS.add(artifactKey)) return;
        try {
            String fileName = "map-hud-" + cropHash + ".png";
            boolean exists = NavigationLogStorage.withReadLock(() -> new File(
                    new File(NavigationLogStorage.logsDir(app, day), "map-frames"), fileName).isFile());
            if (exists) {
                PENDING_ARTIFACTS.remove(artifactKey);
                log(app, "navigator_map_capture artifacts id=" + id + " session=" + frameSession
                        + " day=" + day + " hud=" + fileName + " result=reused");
                return;
            }
            // Reuse the immutable crop already encoded for HUD. No diagnostic bitmap copy.
            boolean queued = WazeCaptureDebugWriter.mapFrames().directEvent(() -> {
                try {
                    if (!HudPrefs.isDetailedDebugArtifactsEnabled(app)) return;
                    NavigationLogStorage.withReadLock(() -> {
                        File dir = new File(NavigationLogStorage.logsDir(app, day), "map-frames");
                        String cropName = NavCaptureStore.writeDirectArtifactFileIfAbsent(
                                dir, fileName, croppedPng);
                        log(app, "navigator_map_capture artifacts owner=" + field(owner, 96)
                                + " session=" + frameSession + " id=" + id + " day=" + day
                                + " hud=" + cropName + " cropHash=" + cropHash
                                + " frameSource=" + NavigatorMapCapture.sourceName(source)
                                + " profile=" + profileName(selection.profile)
                                + " profileRevision=" + selection.catalogRevision
                                + " profileEpoch=" + selection.epoch
                                + " result=" + (cropName.isEmpty() ? "write_failed" : "saved"));
                    });
                } catch (RuntimeException | OutOfMemoryError error) {
                    logFailureEpisode(app, artifactFailures.record(FailureDiagnostics.format(error, "map-artifact", "write")));
                    WazeCaptureDebugWriter.recordMapArtifactFailure("map artifact write: " + error);
                    log(app, "navigator_map_capture artifacts_error id=" + id
                            + " reason=" + error.getClass().getSimpleName());
                } finally {
                    PENDING_ARTIFACTS.remove(artifactKey);
                }
            });
            if (queued) return;
            log(app, "navigator_map_capture artifacts_dropped id=" + id + " reason=writer_queue_full");
        } catch (RuntimeException | OutOfMemoryError error) {
            logFailureEpisode(app, artifactFailures.record(FailureDiagnostics.format(error, "map-artifact", "queue")));
            WazeCaptureDebugWriter.recordMapArtifactFailure("map artifact queue: " + error);
            log(app, "navigator_map_capture artifacts_error id=" + id
                    + " reason=" + error.getClass().getSimpleName());
        }
        PENDING_ARTIFACTS.remove(artifactKey);
    }
    private static void logResultError(
            Context app,
            String callerPackage,
            String frameSession,
            long id,
            String status,
            String reason,
            Bundle data) {
        synchronized (LOCK) {
            if (session.equals(frameSession)) FRAME.resetCadence();
        }
        markProcessingComplete(data);
        log(app, "navigator_map_capture result_error owner=" + field(callerPackage, 96)
                + " session=" + field(frameSession, 96) + " id=" + id
                + " status=" + field(status, 96) + " reason=" + field(reason, 96)
                + " source=" + field(string(data, "source", ""), 96)
                + " producerError=" + field(string(data, "producerError", ""), 384)
                + (HudPrefs.isDetailedDebugArtifactsEnabled(app) ? collectorTiming(data) : "")
                + timing(data));
    }

    private static void logRejectedCaller(Context app, int uid, String callerPackage) {
        long now = SystemClock.elapsedRealtime();
        synchronized (LOCK) {
            if (session.isEmpty() || now - lastRejectedLogAtElapsedMs < 1000L) {
                return;
            }
            lastRejectedLogAtElapsedMs = now;
        }
        log(app, "navigator_map_capture uid_rejected uid=" + uid
                + " package=" + field(callerPackage, 96));
    }

    // Cumulative counters allow rates/CPU time to be compared without per-frame logging.
    private static String renderStatsLocked(Bundle data, String owner, String frameSession, long now) {
        String raw = string(data, "renderStats", "");
        if (raw.isEmpty() || raw.length() > 2048) return null;
        try {
            JSONObject stats = new JSONObject(raw);
            String state = owner + frameSession + stats.optString("id") + stats.optBoolean("active")
                    + stats.optLong("intervalMs") + stats.optString("error");
            if (state.equals(lastRenderStatsState) && lastRenderStatsAt >= 0 && now - lastRenderStatsAt < 5000) return null;
            lastRenderStatsState = state;
            lastRenderStatsAt = now;
            return "navigator_map_capture render_stats owner=" + field(owner, 96)
                    + " session=" + field(frameSession, 96) + " draws=" + longValue(data, "draws", 0)
                    + " stats=" + stats;
        } catch (JSONException error) { return null; }
    }

    private static void logLifecycleEvents(
            Context app,
            String callerPackage,
            String frameSession,
            String rawEvents) {
        if (rawEvents == null || rawEvents.isEmpty() || "[]".equals(rawEvents)) {
            return;
        }
        try {
            JSONArray events = new JSONArray(rawEvents);
            for (int i = 0; i < events.length(); i++) {
                JSONObject event = events.optJSONObject(i);
                if (event == null) {
                    continue;
                }
                log(app, "navigator_map_capture producer_lifecycle owner="
                        + field(callerPackage, 96) + " session=" + field(frameSession, 96)
                        + " sequence=" + event.optLong("sequence")
                        + " event=" + field(event.optString("event", ""), 96)
                        + " ownerId=" + field(event.optString("owner", ""), 160)
                        + " detail=" + field(event.optString("detail", ""), 512));
            }
        } catch (JSONException error) {
            log(app, "navigator_map_capture producer_lifecycle_parse_error owner="
                    + field(callerPackage, 96) + " chars=" + rawEvents.length());
        }
    }

    private static String string(Bundle data, String key, String fallback) {
        try {
            String value = data.getString(key);
            return value == null ? fallback : value;
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static long longValue(Bundle data, String key, long fallback) {
        try {
            return data.getLong(key, fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static int integer(Bundle data, String key, int fallback) {
        try {
            return data.getInt(key, fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static boolean booleanValue(Bundle data, String key, boolean fallback) {
        try {
            return data.getBoolean(key, fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static String collectorTiming(Bundle data) {
        long receipt = longValue(data, "collectorReceiptMs", -1L);
        StringBuilder detail = new StringBuilder(256);
        if (receipt >= 0L) detail.append(" receivedAgeMs=").append(SystemClock.elapsedRealtime() - receipt);
        for (String key : new String[] {"receiverCopyNs", "collectorQueueNs", "cropNs", "cropCpuNs",
                "cropHashNs", "cropHashCpuNs", "pngEncodeNs", "pngEncodeCpuNs", "collectorPublishNs"}) {
            if (data.containsKey(key)) detail.append(' ').append(key).append('=').append(longValue(data, key, 0L));
        }
        return detail.toString();
    }

    private static String timing(Bundle data) {
        return " requestNs=" + longValue(data, "requestNs", 0L)
                + " producerRequestNs=" + longValue(data, "producerRequestNs", 0L)
                + " captureStartNs=" + longValue(data, "captureStartNs", 0L)
                + " callbackNs=" + longValue(data, "callbackNs", 0L)
                + " sendNs=" + longValue(data, "sendNs", 0L)
                + " producerReadyNs=" + longValue(data, "producerReadyNs", 0L)
                + " producerDeadlineMissMs=" + longValue(data, "producerDeadlineMissMs", 0L)
                + " receiverProcessingCompleteNs=" + longValue(data, "receiverProcessingCompleteNs", 0L)
                + " receiverDeadlineLateMs=" + longValue(data, "receiverDeadlineLateMs", 0L)
                + " processingWaitMs=" + longValue(data, "processingWaitMs", 0L)
                + " nextPollDelayMs=" + longValue(data, "nextPollDelayMs", 0L)
                + " pollSkipCount=" + longValue(data, "pollSkipCount", 0L)
                + " pollSkipElapsedMs=" + longValue(data, "pollSkipElapsedMs", 0L)
                + " pollSkipReason=" + field(string(data, "pollSkipReason", ""), 64)
                + " sourceSize=" + integer(data, "sourceWidth", 0) + "x"
                + integer(data, "sourceHeight", 0)
                + " mapsState=" + field(string(data, "mapsState", ""), 512);
    }

    private static void markProcessingComplete(Bundle data) {
        long completedNs = SystemClock.elapsedRealtimeNanos();
        data.putLong("receiverProcessingCompleteNs", completedNs);
        long requestNs = longValue(data, "requestNs", 0L);
        if (requestNs > 0L) {
            long interval = longValue(data, "pollIntervalMs", NavigatorMapSessionState.IDLE_INTERVAL_MS);
            data.putLong("receiverDeadlineLateMs", Math.max(0L,
                    completedNs / 1_000_000L - requestNs / 1_000_000L - interval));
        }
    }

    private static String sourceName(HudMapProfile.Source source) {
        return source == null ? "unknown" : source.name();
    }

    private static String profileName(HudMapProfile profile) {
        return profile == null ? "none" : profile.source.name() + ":"
                + profile.x + "," + profile.y + "," + profile.scale + ":" + profile.palette;
    }

    private static String paletteApplied(Bundle data) {
        int[] wire = data.getIntArray("hudPaletteApplied");
        if (wire == null) return "unsupported";
        try { return MapPalette.decode(wire).toString(); }
        catch (IllegalArgumentException error) { return "invalid:" + error.getMessage(); }
    }

    private static String field(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        String clean = value.replace('\n', ' ').replace('\r', ' ');
        return clean.length() <= maxLength ? clean : clean.substring(0, maxLength);
    }

    private static void log(Context context, String line) {
        if (context != null) {
            AppEventLogger.event(context, line);
        }
    }

    private static void runCallback(Runnable callback, Context context) {
        if (callback == null) {
            return;
        }
        try {
            callback.run();
        } catch (RuntimeException error) {
            log(context, "navigator_map_capture callback_error type="
                    + error.getClass().getSimpleName());
        }
    }

    private static void recycle(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }
}
