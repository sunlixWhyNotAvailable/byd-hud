package com.bydhud.app;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;

import com.bydhud.gmapswire.GmapsWireParser;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** Receives bounded navigation snapshots from the separately patched ReVanced GMaps process. */
final class GMapsDirectChannel {
    static final String PACKAGE_NAME = "app.revanced.android.apps.maps";
    static final String OWNER_PACKAGE = PACKAGE_NAME;

    private static final String RECEIVER =
            "com.google.android.libraries.geo.navcore.navinfo.NavigationInfoBroadcastReceiver";
    private static final String ACTION_REGISTER = "ACTION_START_CHANNEL";
    private static final String ACTION_UNREGISTER = "com.bydhud.gmapsbridge.UNREGISTER";
    private static final String EXTRA_CLIENT = "com.bydhud.gmapsbridge.CLIENT";
    private static final String EXTRA_PROTOCOL = "com.bydhud.gmapsbridge.PROTOCOL_VERSION";
    private static final String EXTRA_IDENTITY = "com.bydhud.gmapsbridge.IDENTITY";
    private static final String EXTRA_CHANNEL_ID = "com.bydhud.gmapsbridge.CHANNEL_ID";
    private static final String EXTRA_DIAGNOSTICS = "com.bydhud.gmapsbridge.DIAGNOSTICS";
    private static final String ACTION_READY = "com.bydhud.gmapsbridge.READY";
    private static final int PROTOCOL_VERSION = 3;
    private static final int MESSAGE_HELLO = 1;
    private static final int MESSAGE_START = 2;
    private static final int MESSAGE_FRAME = 3;
    private static final int MESSAGE_STOP = 4;
    private static final int MESSAGE_MANEUVER_BITMAP = 5;
    private static final int MESSAGE_SPEED_LIMIT = 6;
    private static final int MESSAGE_HEARTBEAT = 7;
    private static final int MESSAGE_DIAGNOSTIC = 8;
    private static final int MESSAGE_INCIDENT = 9;
    private static final int CAP_STATE_REPLAY = 1;
    private static final int CAP_HEARTBEAT = 1 << 1;
    private static final int CAP_BITMAP_GENERATION = 1 << 2;
    private static final int CAP_ROUTE_GENERATION = 1 << 3;
    private static final int CAP_READY_EVENTS = 1 << 4;
    private static final int CAP_INCIDENTS = 1 << 5;
    private static final int MAX_FRAME_BYTES = 512 * 1024;
    private static final int MAX_BITMAP_DIMENSION = 256;
    static final int MAX_MANEUVER_BITMAP_CACHE = 64;
    static final int MAX_ROUTE_PAYLOAD_HISTORY = 128;
    private static final long PRODUCER_LEASE_MS = 5000L;
    private static final long LEASE_CHECK_MS = 2000L;

    private final Context context;
    private final Listener listener;
    private final HandlerThread thread;
    private final Handler handler;
    private final Messenger inbound;
    private final GMapsDirectManeuverMap maneuverMap = new GMapsDirectManeuverMap();
    private final Map<String, ManeuverBitmap> maneuverBitmaps = newManeuverBitmapCache();
    private final RoutePayloadResurrectionFence routePayloadFence =
            new RoutePayloadResurrectionFence();
    private final Runnable registrationRetry = this::retryRegistration;
    private final Runnable leaseCheck = this::checkProducerLease;
    private final GMapsRegistrationSchedule registrationSchedule = new GMapsRegistrationSchedule();
    private final BroadcastReceiver readyReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context ignored, Intent intent) {
            handleReady(intent);
        }
    };
    private boolean readyReceiverRegistered;
    private boolean readyEvents;
    private boolean registrationPending;
    private long lastReadyEpoch = -1L;
    private long lastReadySequence = -1L;
    private String producerInstall = "";
    private final java.util.Set<String> capturedIdentityFailures = new java.util.HashSet<>();
    private volatile long identityEvidenceEpoch;

    private volatile boolean running;
    private boolean connected;
    private volatile boolean navigating;
    private boolean terminalLatched;
    private boolean firstStructuredFrame;
    private volatile long sessionGeneration;
    private long registrationNonce;
    private long producerEpoch = -1L;
    private long producerRouteGeneration = -1L;
    private long activeRouteGeneration = -1L;
    private long terminalRouteGeneration = -1L;
    private long lastHeartbeatElapsedMs;
    private boolean heartbeatCapable;
    private boolean generationAwareProducer;
    private boolean routeGenerationCapable;
    private volatile String channelId = "";
    private PendingIntent registrationIdentity;
    private String identityChannelId = "";
    private String registrationOutcome = "not_sent";
    private boolean registrationHelloReceived;
    private boolean identityEnvironmentLogged;
    private IdentityEvidenceRequest activeIdentityEvidence;
    private static final long IDENTITY_EVIDENCE_BACKOFF_MS = 60_000L;
    private final Object identitySystemCaptureLock = new Object();
    private final java.util.ArrayDeque<IdentityEvidenceRequest> pendingIdentityEvidence = new java.util.ArrayDeque<>();
    private final java.util.LinkedHashMap<String, Long> identityEvidenceBackoffByKey = new java.util.LinkedHashMap<>();
    private long lastSequence = -1L;
    private long currentStructuredFrameAtMs;
    private String currentManeuver = "";
    private byte[] currentFallbackPng = new byte[0];
    private int currentInstructionFallbackSource = -1;
    private String currentManeuverQualifierText = "";
    private String lastBitmapDiagnosticKey = "";
    private String lastBitmapSelectionState = "";
    private String lastGuidanceUnavailableReason = "";
    private boolean guidanceUnavailable;
    private long instructionStartSequence = -1L;
    private DirectTbtFrame currentFrame;
    private final GMapsLaneState laneState = new GMapsLaneState();
    private final GMapsIncidentState incidentState = new GMapsIncidentState();
    private final Runnable incidentExpiry = () -> publishIncidentFrame("incident-expired");
    private boolean incidentCapable;
    private int expectedProducerUid = -1;
    private String lastIncidentDiagnostic = "";
    private long lastIncidentMetricLogMs;
    private long nativeRouteRevision = -1;
    // Retain the last explicit index for identity fences; presence gates same-frame partial updates.
    private int activeCurrentStepIndex = -1;
    private boolean activeCurrentStepIndexPresent;

    private static final class IdentityEvidenceRequest {
        final String channelId;
        final String reason;
        final String key;
        final long epoch;

        IdentityEvidenceRequest(String channelId, String reason, long sessionGeneration, long epoch) {
            this.epoch = epoch;
            this.channelId = channelId == null ? "" : channelId;
            this.reason = reason == null ? "unknown" : reason;
            this.key = sessionGeneration + "\u0000" + this.reason;
        }
    }

    GMapsDirectChannel(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        thread = new HandlerThread("BydHudGMapsDirect", Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        handler = new Handler(thread.getLooper(), this::handleMessage);
        inbound = new Messenger(handler);
    }

    private boolean maneuverLightSupported;
    private ManeuverTrafficLight.Reading lastManeuverReading;
    private int lastLightStepIndex = -1;
    private int lastLightManeuver = -1;
    private String lastLightRoad;
    private String lastLightCue;
    private String lastLightQualifier;

    void start(String reason) {
        handler.post(() -> {
            identityEvidenceEpoch++;
            sessionGeneration++;
            running = true;
            connected = false;
            producerEpoch = -1L;
            producerRouteGeneration = -1L;
            activeRouteGeneration = -1L;
            terminalRouteGeneration = -1L;
            heartbeatCapable = false;
            generationAwareProducer = false;
            routeGenerationCapable = false;
            lastHeartbeatElapsedMs = 0L;
            navigating = false;
            terminalLatched = false;
            resetSession();
            producerInstall = producerInstall();
            readyEvents = !producerInstall.isEmpty() && producerInstall.equals(
                    context.getSharedPreferences("gmaps_direct", Context.MODE_PRIVATE)
                            .getString("ready_events_install", ""));
            registerReadyReceiver();
            beginRegistration("start:" + safe(reason));
            handler.removeCallbacks(leaseCheck);
            handler.postDelayed(leaseCheck, LEASE_CHECK_MS);
            listener.onChannelStarted(OWNER_PACKAGE, sessionGeneration, safe(reason));
        });
    }

    void ensureRegistered(String reason) {
        handler.post(() -> {
            if (!running) return;
            connected = false;
            beginRegistration("retry:" + safe(reason));
        });
    }

    void stop(String reason) {
        handler.post(() -> {
            if (!running) return;
            logRegistrationIdentity("stopping");
            sendRegistration(ACTION_UNREGISTER, false, PROTOCOL_VERSION);
            registrationIdentity = null;
            identityChannelId = "";
            identityEvidenceEpoch++;
            sessionGeneration++;
            running = false;
            connected = false;
            navigating = false;
            terminalLatched = false;
            handler.removeCallbacks(registrationRetry);
            registrationPending = false;
            handler.removeCallbacks(leaseCheck);
            if (readyReceiverRegistered) {
                context.unregisterReceiver(readyReceiver);
                readyReceiverRegistered = false;
            }
            resetSession();
            listener.onLog("stopped reason=" + safe(reason));
        });
    }

    long sessionGeneration() {
        return sessionGeneration;
    }

    boolean isRunning() {
        return running;
    }

    boolean isNavigating() {
        return navigating;
    }

    private boolean handleMessage(Message message) {
        long handlerEntryElapsedMs = SystemClock.elapsedRealtime();
        return runMessageBoundary(
                () -> handleMessageSafely(message, handlerEntryElapsedMs),
                error -> listener.onLog("message rejected reason=exception channelId=" + channelId
                        + " what=" + (message == null ? -1 : message.what)
                        + " error=" + GMapsIdentityDiagnostics.error(error)));
    }

    static boolean runMessageBoundary(MessageWork work, Consumer<Throwable> onError) {
        try {
            return work.run();
        } catch (Throwable error) {
            onError.accept(error);
            return true;
        }
    }

    interface MessageWork {
        boolean run();
    }

    static Map<String, ManeuverBitmap> newManeuverBitmapCache() {
        return new LinkedHashMap<String, ManeuverBitmap>(
                MAX_MANEUVER_BITMAP_CACHE, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ManeuverBitmap> eldest) {
                return size() > MAX_MANEUVER_BITMAP_CACHE;
            }
        };
    }

    static final class RoutePayloadResurrectionFence {
        private final Map<String, Integer> acceptedPayloads =
                new LinkedHashMap<String, Integer>(
                        MAX_ROUTE_PAYLOAD_HISTORY, 0.75f, false) {
                    @Override
                    protected boolean removeEldestEntry(
                            Map.Entry<String, Integer> eldest) {
                        return size() > MAX_ROUTE_PAYLOAD_HISTORY;
                    }
                };
        private String lastAcceptedPayloadDigest = "";
        private int lastAcceptedCurrentStepIndex = -1;

        boolean accepts(Integer currentStepIndex, boolean currentStepIndexPresent,
                String payloadDigest) {
            if (currentStepIndex == null || currentStepIndex < 0) return true;
            boolean digestAvailable = payloadDigest != null
                    && !payloadDigest.isEmpty()
                    && !"unavailable".equals(payloadDigest);
            if (!digestAvailable) return true;
            int acceptedCurrentStepIndex = currentStepIndexPresent ? currentStepIndex : -1;
            if (payloadDigest.equals(lastAcceptedPayloadDigest)) {
                acceptedPayloads.put(payloadDigest, acceptedCurrentStepIndex);
                lastAcceptedCurrentStepIndex = acceptedCurrentStepIndex;
                return true;
            }
            Integer acceptedStepIndex = acceptedPayloads.get(payloadDigest);
            if (acceptedStepIndex != null
                    && (acceptedCurrentStepIndex < 0 || acceptedStepIndex < 0
                    || acceptedStepIndex != acceptedCurrentStepIndex
                    || acceptedCurrentStepIndex != lastAcceptedCurrentStepIndex)) {
                return false;
            }
            acceptedPayloads.put(payloadDigest, acceptedCurrentStepIndex);
            lastAcceptedPayloadDigest = payloadDigest;
            lastAcceptedCurrentStepIndex = acceptedCurrentStepIndex;
            return true;
        }

        boolean fromPreviousRoute(long current, long incoming, String digest) {
            return current >= 0 && incoming >= 0 && current != incoming && acceptedPayloads.containsKey(digest);
        }

        void rememberPartial(long revision, String digest) {
            // A partial frame can change the revision without advancing the step.
            if (revision >= 0 && digest != null && !digest.isEmpty() && !"unavailable".equals(digest))
                acceptedPayloads.put(digest, -1);
        }

        void reset() {
            acceptedPayloads.clear();
            lastAcceptedPayloadDigest = "";
            lastAcceptedCurrentStepIndex = -1;
        }

        int size() {
            return acceptedPayloads.size();
        }

        int lastAcceptedCurrentStepIndex() {
            return lastAcceptedCurrentStepIndex;
        }
    }

    private boolean handleMessageSafely(Message message, long handlerEntryElapsedMs) {
        if (!running || message == null) return true;
        Bundle data = message.getData();
        int protocol = data == null ? -1 : data.getInt("protocolVersion", -1);
        String incomingChannelId = data == null ? "" : safe(data.getString("channelId"));
        // Registration failures arrive before HELLO and have no navigation epoch/state.
        if (message.what == MESSAGE_DIAGNOSTIC) {
            if (protocol != PROTOCOL_VERSION || channelId.isEmpty()
                    || !channelId.equals(incomingChannelId)) {
                listener.onLog("bridge_diagnostic ignored reason=protocol_or_channel"
                        + " expectedChannel=" + channelId
                        + " incomingChannel=" + diagnosticText(incomingChannelId, 120)
                        + " protocol=" + protocol + " senderUid=" + message.sendingUid);
                return true;
            }
            listener.onLog("bridge_diagnostic channelId=" + channelId
                    + " bridgeBuild=" + diagnosticText(data.getString("bridgeBuild"), 96)
                    + " stage=" + diagnosticText(data.getString("stage"), 64)
                    + " receivedElapsedMs=" + handlerEntryElapsedMs
                    + " bridgeElapsedMs=" + data.getLong("bridgeElapsedMs", -1L)
                    + " senderUid=" + message.sendingUid
                    + " detail=" + diagnosticText(data.getString("detail"), 1024));
            String stage = diagnosticText(data.getString("stage"), 64);
            if ("maneuver_capture_failed".equals(stage)) return true;
            registrationOutcome = stage;
            listener.onLog("identity_reply channelId=" + channelId + " "
                    + GMapsIdentityDiagnostics.replySender(context, message.sendingUid));
            logRegistrationIdentity("reply_" + stage);
            if ("rejected".equals(stage)) captureIdentitySystemEvidence(
                    "rejected:" + diagnosticText(data.getString("detail"), 1024));
            return true;
        }
        long bridgeElapsedMs = data == null
                ? -1L : data.getLong("bridgeElapsedMs", -1L);
        long sourceElapsedMs = data == null
                ? -1L : data.getLong("sourceElapsedMs", -1L);
        long messageSession = data == null
                ? -1L : data.getLong("sessionGeneration", -1L);
        long sequence = data == null ? -1L : data.getLong("sequence", -1L);
        long incomingProducerEpoch = data == null
                ? -1L : data.getLong("producerEpoch", -1L);
        long incomingRouteGeneration = routeGeneration(data);
        boolean routeActivePresent = data != null && data.containsKey("routeActive");
        boolean advertisedRouteActive = !routeActivePresent
                || data.getBoolean("routeActive", false);
        int advertisedCapabilities = data == null ? 0 : data.getInt("capabilities", 0);
        long timingSessionGeneration = timingSessionGenerationForTest(
                message.what, sessionGeneration);
        GMapsTimingDiagnostics.Frame timing = GMapsTimingDiagnostics.frame(
                protocol,
                incomingChannelId.isEmpty() ? channelId : incomingChannelId,
                message.what,
                timingSessionGeneration,
                messageSession,
                sequence,
                bridgeElapsedMs,
                sourceElapsedMs,
                handlerEntryElapsedMs);
        boolean accepted = acceptsProtocolMessageForTest(protocol, channelId, incomingChannelId);
        timing = timing.withProtocolValidated(SystemClock.elapsedRealtime(), accepted);
        if (!accepted) {
            listener.onLog("gmaps_timing " + timing.protocolLine(false));
            return true;
        }
        boolean routeGenerationRequired = message.what == MESSAGE_HELLO
                ? (advertisedCapabilities & CAP_ROUTE_GENERATION) != 0
                : routeGenerationCapable;
        if (routeGenerationRequired && incomingRouteGeneration < 0L) {
            listener.onLog("message ignored reason=missing-route-generation what="
                    + message.what);
            return true;
        }
        boolean producerEpochChanged = incomingProducerEpoch >= 0L && producerEpoch >= 0L
                && incomingProducerEpoch != producerEpoch;
        if (!acceptsProducerEpochForTest(
                message.what, producerEpoch, incomingProducerEpoch)) {
            listener.onLog("message ignored reason=stale-producer-epoch incoming="
                    + incomingProducerEpoch + " current=" + producerEpoch);
            return true;
        }
        switch (message.what) {
            case MESSAGE_HELLO:
                registrationOutcome = "hello_received";
                registrationHelloReceived = true;
                boolean hadActiveRoute = navigating || currentFrame != null;
                // A producer that was previously unknown may identify itself while
                // an old route is retained; treat that as a replacement. Initial
                // no-route registration remains a normal HELLO.
                producerEpochChanged = producerEpochChanged
                        || (producerEpoch < 0L && incomingProducerEpoch >= 0L
                        && hadActiveRoute);
                boolean staleHelloRoute = !producerEpochChanged && incomingRouteGeneration >= 0L
                        && producerRouteGeneration >= 0L
                        && incomingRouteGeneration < producerRouteGeneration;
                if (staleHelloRoute) {
                    listener.onLog("message ignored reason=stale-hello-route-generation incoming="
                            + incomingRouteGeneration + " current=" + producerRouteGeneration);
                }
                if (producerEpochChanged) {
                    if (hadActiveRoute && advertisedRouteActive) {
                        finishNavigation("hello-producer-replaced");
                    } else if (hadActiveRoute) {
                        finishNavigation("hello-inactive");
                    }
                    if (!hadActiveRoute) sessionGeneration++;
                    navigating = false;
                    terminalLatched = false;
                    producerRouteGeneration = -1L;
                    activeRouteGeneration = -1L;
                    terminalRouteGeneration = -1L;
                    resetSession();
                }
                if (!producerEpochChanged && !staleHelloRoute
                        && !advertisedRouteActive && hadActiveRoute) {
                    finishNavigation("hello-inactive");
                }
                if (!producerEpochChanged && !staleHelloRoute
                        && advertisedRouteActive && hadActiveRoute) {
                    // Re-registration replay must refresh the current owner without
                    // changing the route callback generation.
                    lastSequence = -1L;
                    firstStructuredFrame = false;
                }
                connected = true;
                producerEpoch = incomingProducerEpoch;
                if (!staleHelloRoute && incomingRouteGeneration >= 0L) {
                    producerRouteGeneration = incomingRouteGeneration;
                    if (!advertisedRouteActive) terminalRouteGeneration = incomingRouteGeneration;
                }
                int capabilities = data.getInt("capabilities", 0);
                heartbeatCapable = (capabilities & CAP_HEARTBEAT) != 0;
                rememberReadyCapability((capabilities & CAP_READY_EVENTS) != 0);
                generationAwareProducer = (capabilities & CAP_BITMAP_GENERATION) != 0;
                routeGenerationCapable = (capabilities & CAP_ROUTE_GENERATION) != 0;
                incidentCapable = (capabilities & CAP_INCIDENTS) != 0;
                lastHeartbeatElapsedMs = SystemClock.elapsedRealtime();
                handler.removeCallbacks(registrationRetry);
                registrationPending = false;
                synchronized (identitySystemCaptureLock) {
                    identityEvidenceEpoch++;
                    capturedIdentityFailures.clear();
                }
                String helloReason = producerEpochChanged
                        ? "hello-producer-replaced" : (staleHelloRoute
                        ? "hello-stale-route" : "hello");
                listener.onLog("gmaps_timing " + timing.protocolLine(true)
                        + " control=hello");
                if (!staleHelloRoute) {
                    listener.onRouteState(
                            OWNER_PACKAGE,
                            sessionGeneration,
                            producerEpoch,
                            incomingRouteGeneration >= 0L
                                    ? incomingRouteGeneration : producerRouteGeneration,
                            routeActivePresent ? advertisedRouteActive : navigating,
                            routeActivePresent,
                            helloReason);
                }
                if (acceptsHelloHandshakeForTest(staleHelloRoute)) {
                    listener.onHandshakeAvailable(OWNER_PACKAGE, sessionGeneration, helloReason);
                }
                if (acceptsHelloLivenessForTest(
                        producerEpochChanged, staleHelloRoute, navigating,
                        advertisedRouteActive, incomingRouteGeneration, activeRouteGeneration)) {
                    listener.onLiveness(OWNER_PACKAGE, sessionGeneration, helloReason);
                }
                return true;
            case MESSAGE_INCIDENT:
                if (!connected || !incidentCapable || expectedProducerUid < 0
                        || message.sendingUid != expectedProducerUid) {
                    listener.onLog("gmaps_incident rejected reason=identity_or_capability uid="
                            + message.sendingUid + " expected=" + expectedProducerUid);
                    return true;
                }
                handleIncident(data, incomingRouteGeneration);
                return true;
            case MESSAGE_HEARTBEAT:
                boolean staleHeartbeatRoute = incomingRouteGeneration >= 0L
                        && producerRouteGeneration >= 0L
                        && incomingRouteGeneration < producerRouteGeneration;
                connected = true;
                lastHeartbeatElapsedMs = SystemClock.elapsedRealtime();
                if (staleHeartbeatRoute) {
                    listener.onLog("heartbeat ignored reason=stale-route-generation incoming="
                            + incomingRouteGeneration + " current=" + producerRouteGeneration);
                } else if (incomingRouteGeneration >= 0L) {
                    producerRouteGeneration = Math.max(
                            producerRouteGeneration, incomingRouteGeneration);
                }
                if (!staleHeartbeatRoute && routeActivePresent
                        && !advertisedRouteActive && (navigating || currentFrame != null)) {
                    if (incomingRouteGeneration >= 0L && activeRouteGeneration >= 0L
                            && incomingRouteGeneration < activeRouteGeneration) {
                        listener.onLog("heartbeat ignored reason=stale-terminal-generation incoming="
                                + incomingRouteGeneration + " current=" + activeRouteGeneration);
                        return true;
                    }
                    finishNavigation("heartbeat-inactive");
                    if (incomingRouteGeneration >= 0L) {
                        terminalRouteGeneration = incomingRouteGeneration;
                    }
                }
                if (!staleHeartbeatRoute && routeActivePresent && !advertisedRouteActive
                        && incomingRouteGeneration >= 0L) {
                    terminalRouteGeneration = Math.max(
                            terminalRouteGeneration, incomingRouteGeneration);
                }
                if (!staleHeartbeatRoute) {
                    listener.onRouteState(
                            OWNER_PACKAGE,
                            sessionGeneration,
                            producerEpoch,
                            incomingRouteGeneration >= 0L
                                    ? incomingRouteGeneration : producerRouteGeneration,
                            routeActivePresent ? advertisedRouteActive : navigating,
                            routeActivePresent,
                            "heartbeat");
                }
                boolean exactActiveRoute = navigating && advertisedRouteActive
                        && (incomingRouteGeneration < 0L
                        || incomingRouteGeneration == activeRouteGeneration);
                if (exactActiveRoute) {
                    listener.onLiveness(OWNER_PACKAGE, sessionGeneration, "heartbeat");
                }
                return true;
            case MESSAGE_START:
                if (incomingRouteGeneration >= 0L && producerRouteGeneration >= 0L
                        && incomingRouteGeneration < producerRouteGeneration) {
                    listener.onLog("message ignored reason=stale-route-generation incoming="
                            + incomingRouteGeneration + " current=" + producerRouteGeneration);
                    return true;
                }
                if (!navigating && incomingRouteGeneration >= 0L
                        && terminalRouteGeneration >= 0L
                        && incomingRouteGeneration <= terminalRouteGeneration) {
                    listener.onLog("message ignored reason=terminal-route-generation incoming="
                            + incomingRouteGeneration + " terminal=" + terminalRouteGeneration);
                    return true;
                }
                if (incomingProducerEpoch >= 0L && producerEpoch < 0L) {
                    producerEpoch = incomingProducerEpoch;
                }
                if (!acceptsRouteGenerationForTest(
                        MESSAGE_START, activeRouteGeneration, incomingRouteGeneration, navigating)) {
                    listener.onLog("message ignored reason=stale-route-generation incoming="
                            + incomingRouteGeneration + " current=" + activeRouteGeneration);
                    return true;
                }
                if (incomingRouteGeneration >= 0L) {
                    producerRouteGeneration = Math.max(
                            producerRouteGeneration, incomingRouteGeneration);
                }
                if (navigating && (incomingRouteGeneration < 0L
                        || incomingRouteGeneration == activeRouteGeneration)) {
                    connected = true;
                    listener.onLiveness(OWNER_PACKAGE, sessionGeneration, "start-replay");
                    return true;
                }
                sessionGeneration++;
                connected = true;
                navigating = true;
                terminalLatched = false;
                activeRouteGeneration = incomingRouteGeneration >= 0L
                        ? incomingRouteGeneration : producerRouteGeneration;
                terminalRouteGeneration = -1L;
                resetSession();
                listener.onLog("gmaps_timing " + timing.protocolLine(true)
                        + " control=start");
                listener.onRouteState(
                        OWNER_PACKAGE,
                        sessionGeneration,
                        producerEpoch,
                        activeRouteGeneration,
                        true,
                        true,
                        "start");
                listener.onNavigationStarted(OWNER_PACKAGE, sessionGeneration, "start");
                listener.onLiveness(OWNER_PACKAGE, sessionGeneration, "start");
                return true;
            case MESSAGE_FRAME:
                if (!acceptsFrameRoute(data)) return true;
                handleFrame(data, timing);
                return true;
            case MESSAGE_STOP:
                if (!navigating && currentFrame == null) {
                    if (incomingRouteGeneration >= 0L
                            && (producerRouteGeneration < 0L
                            || incomingRouteGeneration >= producerRouteGeneration)) {
                        producerRouteGeneration = incomingRouteGeneration;
                        terminalRouteGeneration = Math.max(
                                terminalRouteGeneration, incomingRouteGeneration);
                    }
                    listener.onLog("message ignored reason=stop-without-active-route generation="
                            + incomingRouteGeneration);
                    return true;
                }
                if (incomingRouteGeneration >= 0L && activeRouteGeneration >= 0L
                        && incomingRouteGeneration > activeRouteGeneration) {
                    producerRouteGeneration = Math.max(
                            producerRouteGeneration, incomingRouteGeneration);
                    terminalRouteGeneration = incomingRouteGeneration;
                }
                if (!acceptsRouteGenerationForTest(
                        MESSAGE_STOP, activeRouteGeneration, incomingRouteGeneration, navigating)) {
                    listener.onLog("message ignored reason=stale-route-generation incoming="
                            + incomingRouteGeneration + " current=" + activeRouteGeneration);
                    return true;
                }
                listener.onLog("gmaps_timing " + timing.protocolLine(true)
                        + " control=stop");
                finishNavigation("stop");
                return true;
            case MESSAGE_MANEUVER_BITMAP:
                handleManeuverBitmap(data);
                return true;
            case MESSAGE_SPEED_LIMIT:
                if (!acceptsRouteGenerationForTest(
                        MESSAGE_SPEED_LIMIT, activeRouteGeneration, incomingRouteGeneration, navigating)) {
                    listener.onLog("speed limit ignored reason=stale-route-generation incoming="
                            + incomingRouteGeneration + " current=" + activeRouteGeneration);
                    return true;
                }
                handleSpeedLimit(data);
                return true;
            default:
                listener.onLog("message ignored what=" + message.what);
                return true;
        }
    }

    static boolean acceptsProtocolMessageForTest(
            int protocol, String expectedChannelId, String incomingChannelId) {
        if (protocol != PROTOCOL_VERSION) return false;
        String expected = safe(expectedChannelId);
        String incoming = safe(incomingChannelId);
        return !expected.isEmpty() && expected.equals(incoming);
    }

    static long timingSessionGenerationForTest(
            int messageWhat, long currentSessionGeneration) {
        return messageWhat == MESSAGE_START
                ? currentSessionGeneration + 1L : currentSessionGeneration;
    }

    static boolean acceptsProducerEpochForTest(
            int messageWhat, long currentEpoch, long incomingEpoch) {
        if (messageWhat != MESSAGE_HELLO) {
            return currentEpoch < 0L || incomingEpoch == currentEpoch;
        }
        if (currentEpoch < 0L) return true;
        return incomingEpoch >= currentEpoch;
    }

    static boolean acceptsHelloLivenessForTest(
            boolean producerEpochChanged, boolean staleRoute, boolean navigating,
            boolean advertisedActive, long incomingGeneration, long activeGeneration) {
        return !producerEpochChanged && !staleRoute && navigating && advertisedActive
                && (incomingGeneration < 0L || incomingGeneration == activeGeneration);
    }

    static boolean acceptsHelloHandshakeForTest(boolean staleHelloRoute) {
        return !staleHelloRoute;
    }

    static long routeGenerationForTest(Bundle data) {
        if (data == null) return -1L;
        long route = data.getLong("routeGeneration", -1L);
        return route >= 0L ? route : data.getLong("stateEpoch", -1L);
    }

    static boolean acceptsRouteGenerationForTest(
            int messageWhat, long currentGeneration, long incomingGeneration,
            boolean routeActive) {
        if (incomingGeneration < 0L) {
            return routeActive || messageWhat == MESSAGE_FRAME || messageWhat == MESSAGE_START;
        }
        if (currentGeneration < 0L) {
            return messageWhat == MESSAGE_FRAME || messageWhat == MESSAGE_START;
        }
        if (incomingGeneration < currentGeneration) return false;
        if (incomingGeneration > currentGeneration) {
            return messageWhat == MESSAGE_FRAME || messageWhat == MESSAGE_START
                    || (messageWhat == MESSAGE_STOP && routeActive);
        }
        return true;
    }

    private static long routeGeneration(Bundle data) {
        return routeGenerationForTest(data);
    }

    private boolean acceptsFrameRoute(Bundle data) {
        long incoming = routeGeneration(data);
        if (incoming >= 0L && producerRouteGeneration >= 0L
                && incoming < producerRouteGeneration) {
            listener.onLog("frame ignored reason=stale-observed-route-generation incoming="
                    + incoming + " observed=" + producerRouteGeneration);
            return false;
        }
        if (!navigating && incoming >= 0L && terminalRouteGeneration >= 0L
                && incoming <= terminalRouteGeneration) {
            listener.onLog("frame ignored reason=terminal-route-generation incoming="
                    + incoming + " terminal=" + terminalRouteGeneration);
            return false;
        }
        if (!acceptsRouteGenerationForTest(
                MESSAGE_FRAME, activeRouteGeneration, incoming, navigating)) {
            listener.onLog("frame ignored reason=stale-route-generation incoming="
                    + incoming + " current=" + activeRouteGeneration);
            return false;
        }
        if (incoming >= 0L && (activeRouteGeneration < 0L
                || incoming > activeRouteGeneration)) {
            producerRouteGeneration = Math.max(producerRouteGeneration, incoming);
            activeRouteGeneration = incoming;
            sessionGeneration++;
            navigating = true;
            terminalLatched = false;
            resetSession();
            listener.onNavigationStarted(
                    OWNER_PACKAGE, sessionGeneration, "frame-missed-start");
        } else if (!navigating) {
            sessionGeneration++;
            navigating = true;
            terminalLatched = false;
            activeRouteGeneration = incoming >= 0L ? incoming : producerRouteGeneration;
            resetSession();
            listener.onNavigationStarted(
                    OWNER_PACKAGE, sessionGeneration, "frame-missed-start");
        }
        listener.onRouteState(
                OWNER_PACKAGE,
                sessionGeneration,
                producerEpoch,
                activeRouteGeneration,
                true,
                true,
                "frame");
        return true;
    }

    private void handleFrame(Bundle data, GMapsTimingDiagnostics.Frame timing) {
        byte[] payload = data.getByteArray("payload");
        long sequence = data.getLong("sequence", -1L);
        String frameCase = safe(data.getString("case"));
        if (sequence <= lastSequence) {
            listener.onLog("frame ignored reason=stale sequence=" + sequence
                    + " last=" + lastSequence);
            return;
        }
        if (terminalLatched) {
            listener.onLog("frame ignored reason=terminal-latched sequence=" + sequence);
            return;
        }
        lastSequence = sequence;
        if (payload == null || payload.length == 0 || payload.length > MAX_FRAME_BYTES) {
            listener.onLog("frame rejected reason=size sequence=" + sequence
                    + " bytes=" + (payload == null ? 0 : payload.length));
            clearGuidance(sequence, "invalid-frame-size");
            return;
        }
        logRawFrame(sequence, frameCase, payload);
        if ("4".equals(frameCase)) {
            finishNavigation("terminal-case-4");
            return;
        }

        Map<String, Object> summary;
        long parseStartElapsedMs = SystemClock.elapsedRealtime();
        try {
            summary = GmapsWireParser.summarize(payload);
        } catch (Exception error) {
            long parseEndElapsedMs = SystemClock.elapsedRealtime();
            timing = timing.withParse(parseStartElapsedMs, parseEndElapsedMs);
            listener.onLog("gmaps_timing " + timing.protocolLine(true)
                    + " parse=failed parseDurationMs="
                    + GMapsTimingDiagnostics.duration(
                    parseStartElapsedMs, parseEndElapsedMs));
            listener.onLog("frame rejected reason=parse sequence=" + sequence
                    + " error=" + error.getClass().getSimpleName());
            clearGuidance(sequence, "invalid-frame");
            return;
        }
        long parseEndElapsedMs = SystemClock.elapsedRealtime();
        timing = timing.withParse(parseStartElapsedMs, parseEndElapsedMs);
        try {
            String shape = stringValue(summary.get("shape"));
            if ("navigation_realtime".equals(shape)) {
                Object lanes = laneState.realtime(summary);
                if (lanes != null && navigating && currentFrame != null && currentFrame.hasGuidance()) {
                    currentFrame = currentFrame.withLanes(mapLanes(lanes, true));
                    listener.onFrame(OWNER_PACKAGE, sessionGeneration, currentFrame,
                            "realtime-lanes-" + sequence, null, timing);
                }
                return;
            }
            if ("navigation_terminal".equals(shape)) {
                finishNavigation("terminal-shape");
                return;
            }
            long nextNativeRevision = longValue(summary.get("routeRevision"), -1);
            String payloadDigest = sha256(payload);
            if (routePayloadFence.fromPreviousRoute(nativeRouteRevision, nextNativeRevision, payloadDigest)) {
                listener.onLog("frame ignored reason=previous-route sequence=" + sequence);
                return;
            }
            if (nextNativeRevision >= 0 && nativeRouteRevision != nextNativeRevision) {
                if (nativeRouteRevision >= 0) {
                    currentFrame = null;
                    clearGuidance(sequence, "route-revision-changed");
                }
                incidentState.reset();
                handler.removeCallbacks(incidentExpiry);
                nativeRouteRevision = nextNativeRevision;
            }
            if (!"route_state".equals(shape)) {
                if ("route_without_state".equals(shape)) {
                    routePayloadFence.rememberPartial(nextNativeRevision, payloadDigest);
                    clearGuidance(sequence, "no-current-step:" + shape);
                } else {
                    listener.onLog("frame ignored sequence=" + sequence + " shape=" + shape);
                }
                return;
            }
            if (!Boolean.TRUE.equals(summary.get("currentStepAvailable"))) {
                routePayloadFence.rememberPartial(nextNativeRevision, payloadDigest);
                clearGuidance(sequence, "no-current-step:" + shape);
                publishGuidanceIndependentMetrics(summary, sequence, timing);
                return;
            }
            Integer stepIndex = integerValue(summary.get("currentStepIndex"));
            boolean stepIndexPresent = Boolean.TRUE.equals(summary.get("currentStepIndexPresent"));
            if (!routePayloadFence.accepts(stepIndex, stepIndexPresent, payloadDigest)) {
                listener.onLog("frame ignored reason=payload-resurrection sequence="
                        + sequence + " currentStepIndex=" + stepIndex
                        + " lastAcceptedCurrentStepIndex="
                        + routePayloadFence.lastAcceptedCurrentStepIndex()
                        + " sha256=" + payloadDigest);
                return;
            }
            boolean stepRewound = stepIndexPresent && stepIndex != null && activeCurrentStepIndex >= 0
                    && stepIndex < activeCurrentStepIndex;
            if (stepRewound) {
                // A different lower-index digest is accepted as a possible reroute or
                // multi-leg transition; clear only circle context and keep the frame.
                maneuverMap.reset();
            }
            boolean sameStep = stepIndexPresent && activeCurrentStepIndexPresent
                    && !stepRewound && currentFrame != null && currentFrame.hasGuidance()
                    && stepIndex != null
                    && stepIndex == activeCurrentStepIndex;
            boolean maneuverPresent = summary.containsKey("maneuverEnum");
            int wireValue = intValue(summary.get("maneuverEnum"), -1);
            String road = joinedLines(summary.get("cueLines"));
            if (road.isEmpty()) road = joinedLines(summary.get("longCueLines"));
            boolean roadTextPresent = summary.containsKey("cueLines")
                    || summary.containsKey("longCueLines");
            if (sameStep && !roadTextPresent) {
                road = currentFrame.getRoadText();
            }
            String cue = summary.containsKey("contentDescription")
                    ? stringValue(summary.get("contentDescription"))
                    : sameStep ? currentFrame.getCueText() : "";
            String maneuverQualifierText = summary.containsKey("maneuverQualifierText")
                    ? stringValue(summary.get("maneuverQualifierText"))
                    : sameStep ? currentManeuverQualifierText : "";
            boolean explicitManeuverChanged = sameStep && maneuverPresent
                    && wireValue != currentFrame.getRawManeuverType();
            boolean explicitTextChanged = sameStep
                    && ((roadTextPresent && !road.equals(currentFrame.getRoadText()))
                    || (summary.containsKey("contentDescription")
                    && !cue.equals(currentFrame.getCueText()))
                    || (summary.containsKey("maneuverQualifierText")
                    && !maneuverQualifierText.equals(currentManeuverQualifierText)));
            boolean sameInstruction = sameStep
                    && !explicitManeuverChanged && !explicitTextChanged;
            if (!maneuverPresent && sameInstruction
                    && GmapsWireParser.maneuverName(currentFrame.getRawManeuverType()) != null) {
                // Reuse a maneuver only while the explicit instruction identity is unchanged.
                wireValue = currentFrame.getRawManeuverType();
            }
            boolean maneuverAvailable = wireValue >= 0
                    && GmapsWireParser.maneuverName(wireValue) != null;
            GMapsDirectManeuverMap.Result mapping = null;
            if (maneuverAvailable) {
                if (!maneuverPresent && sameInstruction) {
                    // A field-omitting partial update must not mutate roundabout context.
                    mapping = new GMapsDirectManeuverMap.Result(
                            wireValue,
                            GmapsWireParser.maneuverName(wireValue),
                            currentFrame.getAmapManeuver(),
                            currentInstructionFallbackSource,
                            currentFrame.getBydManeuver(),
                            currentFrame.getAmapBroadcastManeuver(),
                            currentFrame.getRoundaboutExitNumber(),
                            currentFrame.getRoundaboutExit());
                } else {
                    mapping = maneuverMap.map(wireValue,
                            stepIndex == null ? -1 : stepIndex, stepIndexPresent);
                }
            }
            boolean mappingChanged = sameStep && mapping != null
                    && (mapping.fallbackSource != currentInstructionFallbackSource
                    || mapping.amapBroadcastManeuver
                    != currentFrame.getAmapBroadcastManeuver()
                    || mapping.roundaboutExitNumber != currentFrame.getRoundaboutExitNumber()
                    || !sameRoundaboutExit(
                    mapping.roundaboutExit, currentFrame.getRoundaboutExit()));
            if (mappingChanged) sameInstruction = false;
            long distanceValue = longValue(summary.get("distanceMeters"), -1L);
            boolean distanceAvailable = distanceValue >= 0L
                    && distanceValue <= Integer.MAX_VALUE;
            long frameAtMs = data.getLong("sourceElapsedMs", -1L);
            long seconds = data.getInt("maneuverSeconds", -1);
            long timeAtMs = data.getLong("maneuverTimeElapsedMs", -1L);
            int lightStep = stepIndexPresent && stepIndex != null ? stepIndex : -1;
            boolean lightTextChanged = (roadTextPresent && lastLightRoad != null && !road.equals(lastLightRoad))
                    || (summary.containsKey("contentDescription") && lastLightCue != null
                            && !cue.equals(lastLightCue))
                    || (summary.containsKey("maneuverQualifierText") && lastLightQualifier != null
                            && !maneuverQualifierText.equals(lastLightQualifier));
            boolean sameLightStep = lightStep >= 0 && lightStep == lastLightStepIndex
                    && lastManeuverReading != null && !lightTextChanged
                    && (!maneuverPresent || wireValue == lastLightManeuver);
            if (maneuverAvailable || sameLightStep) {
                int direction = maneuverAvailable ? lightDirection(mapping)
                        : lastManeuverReading.direction;
                long lightMeters = distanceAvailable ? distanceValue
                        : sameLightStep ? lastManeuverReading.meters : -1L;
                long distanceAt = distanceAvailable ? frameAtMs
                        : sameLightStep ? lastManeuverReading.distanceAtMs : -1L;
                boolean newTime = seconds >= 0 && timeAtMs >= 0 && timeAtMs <= frameAtMs;
                lastManeuverReading = new ManeuverTrafficLight.Reading(direction, lightMeters,
                        distanceAt, newTime ? seconds
                                : sameLightStep ? lastManeuverReading.seconds : -1L,
                        newTime ? timeAtMs
                                : sameLightStep ? lastManeuverReading.timeAtMs : -1L);
                lastLightStepIndex = lightStep;
                if (maneuverAvailable) lastLightManeuver = wireValue;
                if (roadTextPresent || !sameLightStep) lastLightRoad = roadTextPresent ? road : null;
                if (summary.containsKey("contentDescription") || !sameLightStep) {
                    lastLightCue = summary.containsKey("contentDescription") ? cue : null;
                }
                if (summary.containsKey("maneuverQualifierText") || !sameLightStep) {
                    lastLightQualifier = summary.containsKey("maneuverQualifierText")
                            ? maneuverQualifierText : null;
                }
                emitManeuverReading(sequence, lastManeuverReading);
            }
            if (maneuverAvailable && !distanceAvailable && !sameInstruction) {
                clearGuidance(sequence, "distance-unavailable");
                publishGuidanceIndependentMetrics(summary, sequence, timing);
                return;
            }
            if (!maneuverAvailable) {
                clearGuidance(sequence, sameLightStep ? "partial-maneuver" : "maneuver-unavailable");
                publishGuidanceIndependentMetrics(summary, sequence, timing);
                return;
            }
            int distance = distanceAvailable
                    ? (int) distanceValue : currentFrame.getDistanceMeters();
            boolean instructionChanged = currentFrame == null || !currentFrame.hasGuidance()
                    || (stepIndexPresent && stepIndex != null
                    && activeCurrentStepIndex >= 0
                    && stepIndex != activeCurrentStepIndex)
                    || (maneuverPresent && wireValue != currentFrame.getRawManeuverType())
                    || (roadTextPresent && !road.equals(currentFrame.getRoadText()))
                    || (summary.containsKey("contentDescription")
                    && !cue.equals(currentFrame.getCueText()))
                    || (summary.containsKey("maneuverQualifierText")
                    && !maneuverQualifierText.equals(currentManeuverQualifierText));
            if (instructionChanged) instructionStartSequence = sequence;
            frameAtMs = frameAtMs < 0L ? SystemClock.elapsedRealtime() : frameAtMs;
            DirectTbtFrame.SourceDistance sourceDistance = distanceAvailable && frameAtMs >= 0L
                    ? new DirectTbtFrame.SourceDistance((int) distanceValue, frameAtMs)
                    : sameInstruction ? currentFrame.getSourceDistance() : null;
            DirectTbtFrame.TripMetrics tripMetrics = mergeTripMetrics(
                    currentFrame == null ? DirectTbtFrame.TripMetrics.empty()
                            : currentFrame.getTripMetrics(),
                    tripMetrics(summary, System.currentTimeMillis()));
            byte[] fallbackPng = HudGraphicPayload.buildOemTurnPng(mapping.fallbackSource);
            BitmapSelection bitmapSelection = BitmapSelection.select(
                    sequence,
                    mapping.maneuverName,
                    maneuverBitmaps.get(mapping.maneuverName),
                    fallbackPng,
                    frameAtMs,
                    "matched",
                    instructionStartSequence);
            byte[] maneuverPng = bitmapSelection.selectedPng;
            currentManeuver = mapping.maneuverName;
            currentStructuredFrameAtMs = frameAtMs;
            currentFallbackPng = fallbackPng;
            currentInstructionFallbackSource = mapping.fallbackSource;
            currentManeuverQualifierText = maneuverQualifierText;
            List<DirectTbtFrame.Lane> lanes = mapLanes(laneState.route(summary), true);
            currentFrame = new DirectTbtFrame(
                    wireValue,
                    mapping.intermediate,
                    mapping.nativeManeuver,
                    distance,
                    road,
                    cue,
                    road,
                    maneuverPng,
                    null,
                    lanes,
                    DirectTbtFrame.AlertOverlay.inactive(),
                    tripMetrics).withVehicleTbt(
                    mapping.amapBroadcastManeuver, mapping.roundaboutExitNumber,
                    mapping.roundaboutExit).withSourceDistance(sourceDistance);
            currentFrame = withIncident(currentFrame);
            if (stepIndexPresent && stepIndex != null) {
                activeCurrentStepIndex = stepIndex;
            } else if (instructionChanged) {
                activeCurrentStepIndex = -1;
            }
            activeCurrentStepIndexPresent = stepIndexPresent && stepIndex != null;
            boolean firstFrame = !firstStructuredFrame;
            if (guidanceUnavailable) {
                listener.onLog("guidance restored sequence=" + sequence);
                guidanceUnavailable = false;
                lastGuidanceUnavailableReason = "";
            }
            if (!navigating) {
                navigating = true;
                listener.onNavigationStarted(OWNER_PACKAGE, sessionGeneration, "first-frame");
            }
            connected = true;
            listener.onLiveness(OWNER_PACKAGE, sessionGeneration, "frame");
            firstStructuredFrame = true;
            timing = timing.withListenerHandoff(SystemClock.elapsedRealtime(), firstFrame);
            int laneCount = summary.get("lanes") instanceof List
                    ? ((List<?>) summary.get("lanes")).size() : 0;
            if (timing.shouldLogAtHandoff(
                    HudPrefs.isDetailedDebugArtifactsEnabled(context))) {
                listener.onLog("frame sequence=" + sequence
                        + " maneuver=" + mapping.maneuverName
                        + " wire=" + wireValue
                        + " intermediate=" + mapping.intermediate
                        + " source=" + mapping.fallbackSource
                        + " native=" + mapping.nativeManeuver
                        + " distanceM=" + distance
                        + " nextStopSeconds="
                        + tripMetrics.getNextStop().getRemainingTimeSeconds()
                        + " wholeRouteSeconds="
                        + tripMetrics.getWholeRoute().getRemainingTimeSeconds()
                        + " lanesParsed=" + laneCount
                        + " lanesMapped=" + lanes.size()
                        + " bitmap=" + bitmapSelection.selected);
            }
            logBitmapSelection(bitmapSelection);
            listener.onFrame(OWNER_PACKAGE, sessionGeneration,
                    currentFrame, "frame-" + sequence, bitmapSelection, timing);
        } catch (Exception error) {
            listener.onLog("frame rejected reason=parse sequence=" + sequence
                    + " error=" + error.getClass().getSimpleName());
            clearGuidance(sequence, "invalid-frame");
        }
    }

    private void clearGuidance(long sequence, String reason) {
        laneState.reset();
        if (!"distance-unavailable".equals(reason) && !"partial-maneuver".equals(reason)) {
            resetManeuverReading();
            emitManeuverReading(sequence, null);
        }
        currentFrame = currentFrame == null ? null : currentFrame.withoutGuidance();
        currentManeuver = "";
        currentFallbackPng = new byte[0];
        currentInstructionFallbackSource = -1;
        currentManeuverQualifierText = "";
        currentStructuredFrameAtMs = 0L;
        instructionStartSequence = sequence;
        activeCurrentStepIndex = -1;
        activeCurrentStepIndexPresent = false;
        maneuverBitmaps.clear();
        maneuverMap.reset();
        boolean notifyUnavailable = !guidanceUnavailable;
        if (notifyUnavailable || !reason.equals(lastGuidanceUnavailableReason)) {
            listener.onLog("guidance unavailable reason=" + reason + " sequence=" + sequence);
        }
        guidanceUnavailable = true;
        lastGuidanceUnavailableReason = reason;
        if (notifyUnavailable) {
            listener.onGuidanceUnavailable(OWNER_PACKAGE, sessionGeneration, sequence, reason);
        }
    }

    private void publishGuidanceIndependentMetrics(Map<String, Object> summary,
            long sequence, GMapsTimingDiagnostics.Frame timing) {
        DirectTbtFrame base = currentFrame == null
                ? DirectTbtFrame.empty() : currentFrame.withoutGuidance();
        DirectTbtFrame.TripMetrics updates = tripMetrics(summary, System.currentTimeMillis());
        DirectTbtFrame.TripMetrics merged = mergeTripMetrics(base.getTripMetrics(), updates);
        if (currentFrame == null && merged.isEmpty()) return;
        currentFrame = base.withTripMetrics(merged);
        listener.onFrame(OWNER_PACKAGE, sessionGeneration, currentFrame,
                "metrics-only-" + sequence, null, timing);
    }

    static DirectTbtFrame.TripMetrics mergeTripMetrics(
            DirectTbtFrame.TripMetrics existing, DirectTbtFrame.TripMetrics updates) {
        if (existing == null) existing = DirectTbtFrame.TripMetrics.empty();
        if (updates == null) updates = DirectTbtFrame.TripMetrics.empty();
        return new DirectTbtFrame.TripMetrics(
                mergeTravelMetrics(existing.getNextStop(), updates.getNextStop()),
                mergeTravelMetrics(existing.getWholeRoute(), updates.getWholeRoute()));
    }

    private static DirectTbtFrame.TravelMetrics mergeTravelMetrics(
            DirectTbtFrame.TravelMetrics existing,
            DirectTbtFrame.TravelMetrics updates) {
        if (existing == null) existing = DirectTbtFrame.TravelMetrics.unavailable();
        if (updates == null) updates = DirectTbtFrame.TravelMetrics.unavailable();
        long arrival = updates.getArrivalTimeEpochMs() > 0L
                ? updates.getArrivalTimeEpochMs() : existing.getArrivalTimeEpochMs();
        int zoneOffset = updates.getArrivalTimeEpochMs() > 0L
                ? updates.getArrivalZoneOffsetSeconds()
                : existing.getArrivalZoneOffsetSeconds();
        long seconds = updates.getRemainingTimeSeconds() >= 0L
                ? updates.getRemainingTimeSeconds() : existing.getRemainingTimeSeconds();
        // A missing route-distance total is unknown, not permission to retain a
        // potentially incomplete total from an earlier route-state message.
        long meters = updates.getRemainingDistanceMeters();
        boolean updatesEta = updates.getArrivalTimeEpochMs() > 0L
                || updates.getRemainingTimeSeconds() >= 0L;
        boolean existingEta = existing.getArrivalTimeEpochMs() > 0L
                || existing.getRemainingTimeSeconds() >= 0L;
        long sample = updatesEta || !existingEta
                ? updates.getSampleWallTimeEpochMs() : existing.getSampleWallTimeEpochMs();
        if (sample <= 0L) sample = existing.getSampleWallTimeEpochMs();
        return new DirectTbtFrame.TravelMetrics(
                arrival, zoneOffset, seconds, meters, sample);
    }

    private void handleManeuverBitmap(Bundle data) {
        String maneuver = safe(data.getString("maneuver"));
        String viewId = safe(data.getString("viewId"));
        long incomingProducerEpoch = data.getLong("producerEpoch", -1L);
        long incomingRouteGeneration = routeGeneration(data);
        long renderGeneration = data.getLong("renderGeneration", -1L);
        long sourceSequence = data.getLong("sourceSequence", -1L);
        byte[] png = data.getByteArray("png");
        int width = data.getInt("width", 0);
        int height = data.getInt("height", 0);
        boolean generationAware = generationAwareProducer;
        boolean routeAccepted = routeGenerationCapable
                ? incomingRouteGeneration >= 0L
                    && activeRouteGeneration >= 0L
                    && incomingRouteGeneration == activeRouteGeneration
                : navigating;
        boolean generationValid = !generationAware
                || (incomingProducerEpoch >= 0L && renderGeneration > 0L);
        if (maneuver.isEmpty() || png == null || png.length == 0
                || png.length > MAX_FRAME_BYTES || width <= 0 || height <= 0
                || width > MAX_BITMAP_DIMENSION || height > MAX_BITMAP_DIMENSION
                || sourceSequence < 0L
                || !generationValid || !routeAccepted
                || !validPngBounds(png, width, height)) {
            listener.onLog("maneuver bitmap rejected maneuver=" + maneuver
                    + " producerEpoch=" + incomingProducerEpoch
                    + " routeGeneration=" + incomingRouteGeneration
                    + " renderGeneration=" + renderGeneration
                    + " sourceSequence=" + sourceSequence
                    + " width=" + width + " height=" + height
                    + " bytes=" + (png == null ? 0 : png.length));
            return;
        }
        long receivedAtMs = SystemClock.elapsedRealtime();
        long sourceAtMs = data.getLong("bridgeElapsedMs", receivedAtMs);
        ManeuverBitmap previous = maneuverBitmaps.get(maneuver);
        ManeuverBitmap candidate = new ManeuverBitmap(
                maneuver, viewId, png, width, height, sourceAtMs,
                incomingProducerEpoch, renderGeneration, incomingRouteGeneration,
                sourceSequence);
        if (!candidate.isNewerThan(previous, generationAware)) {
            if (!Arrays.equals(previous.png, png)) {
                listener.onLog("maneuver bitmap ignored reason=stale maneuver=" + maneuver
                        + " sourceElapsedMs=" + sourceAtMs
                        + " previousElapsedMs=" + previous.sourceAtMs);
            }
            return;
        }
        maneuverBitmaps.put(maneuver, candidate);
        boolean currentMatch = candidate.belongsToInstruction(
                instructionStartSequence, lastSequence)
                && candidate.matches(currentManeuver)
                && currentFrame != null;
        long frameDelayMs = currentStructuredFrameAtMs <= 0L
                ? -1L : sourceAtMs - currentStructuredFrameAtMs;
        if (AppEventLogger.routine(context, "gmaps.bitmap_rx")) listener.onLog("bitmap_rx sequence=" + lastSequence
                + " maneuver=" + maneuver
                + " viewId=" + viewId
                + " sha=" + candidate.sha
                + " producerEpoch=" + incomingProducerEpoch
                + " renderGeneration=" + renderGeneration
                + " sourceSequence=" + sourceSequence
                + " bytes=" + candidate.png.length
                + " width=" + width
                + " height=" + height
                + " currentMatch=" + currentMatch
                + " frameDelayMs=" + frameDelayMs);
        if (currentMatch) {
            currentFrame = currentFrame.withManeuverPng(candidate.png);
            BitmapSelection bitmapSelection = BitmapSelection.google(
                    lastSequence,
                    candidate,
                    currentFallbackPng,
                    currentStructuredFrameAtMs,
                    "late-match");
            logBitmapSelection(bitmapSelection);
            listener.onLiveness(OWNER_PACKAGE, sessionGeneration, "maneuver-bitmap");
            listener.onFrame(OWNER_PACKAGE, sessionGeneration,
                    currentFrame, "maneuver-bitmap", bitmapSelection, null);
        }
    }

    private void finishNavigation(String reason) {
        terminalLatched = true;
        if (!navigating && currentFrame == null) return;
        long routeGeneration = sessionGeneration;
        long callbackGeneration = ++sessionGeneration;
        navigating = false;
        if (terminalRouteGeneration < 0L) {
            terminalRouteGeneration = activeRouteGeneration;
        }
        activeRouteGeneration = -1L;
        resetSession();
        listener.onRouteState(
                OWNER_PACKAGE,
                callbackGeneration,
                producerEpoch,
                terminalRouteGeneration,
                false,
                true,
                reason);
        listener.onNavigationEnded(
                OWNER_PACKAGE, routeGeneration, callbackGeneration, reason);
    }

    private void resetSession() {
        laneState.reset();
        incidentState.reset();
        nativeRouteRevision = -1;
        handler.removeCallbacks(incidentExpiry);
        resetManeuverReading();
        lastSequence = -1L;
        currentStructuredFrameAtMs = 0L;
        currentManeuver = "";
        currentFallbackPng = new byte[0];
        currentInstructionFallbackSource = -1;
        currentManeuverQualifierText = "";
        lastBitmapDiagnosticKey = "";
        lastBitmapSelectionState = "";
        lastGuidanceUnavailableReason = "";
        guidanceUnavailable = false;
        instructionStartSequence = -1L;
        currentFrame = null;
        firstStructuredFrame = false;
        activeCurrentStepIndex = -1;
        activeCurrentStepIndexPresent = false;
        maneuverBitmaps.clear();
        maneuverMap.reset();
        routePayloadFence.reset();
    }

    private void registerReadyReceiver() {
        if (readyReceiverRegistered) return;
        try {
            IntentFilter filter = new IntentFilter(ACTION_READY);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(readyReceiver, filter, null, handler, Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(readyReceiver, filter, null, handler);
            }
            readyReceiverRegistered = true;
        } catch (RuntimeException error) {
            listener.onLog("ready receiver failed error=" + GMapsIdentityDiagnostics.error(error));
        }
    }

    private String producerInstall() {
        maneuverLightSupported = false;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(PACKAGE_NAME, 0);
            expectedProducerUid = info.applicationInfo.uid;
            maneuverLightSupported = "26.30.09.950492155".equals(info.versionName);
            return info.applicationInfo.uid + ":" + info.versionCode + ":" + info.lastUpdateTime;
        } catch (Exception error) {
            listener.onLog("ready capability lookup failed error=" + GMapsIdentityDiagnostics.error(error));
            return "";
        }
    }

    private void emitManeuverReading(long sequence, ManeuverTrafficLight.Reading reading) {
        if (maneuverLightSupported) {
            listener.onManeuverReading(OWNER_PACKAGE, sessionGeneration, sequence, reading);
        }
    }

    private void handleIncident(Bundle data, long routeGeneration) {
        String kind = safe(data.getString("incidentKind"));
        long id = data.getLong("incidentId", -1);
        String type = safe(data.getString("incidentType"));
        long meters = data.getLong("meters", -1), seconds = data.getLong("seconds", -1);
        long now = SystemClock.elapsedRealtime();
        String key = kind + ":" + id + ":" + type + ":" + data.getBoolean("routeActive", false)
                + ":" + (meters >= 0) + ":" + (seconds >= 0) + ":" + routeGeneration
                + ":" + data.getLong("nativeRouteRevision", -1);
        if ("coverage".equals(kind)) {
            listener.onLog("gmaps_incident coverage observerCalls=" + data.getLong("observerCalls", 0)
                    + " routeFreeCalls=" + data.getLong("routeFreeCalls", 0)
                    + " routeCatalogCameras=" + data.getInt("cameraCount", 0)
                    + " errorTypes=" + data.getInt("errorTypes", 0)
                    + " stages=" + safe(data.getString("incidentStages"))
                    + " routeActive=" + data.getBoolean("routeActive", false));
            return;
        }
        boolean logDecision = !key.equals(lastIncidentDiagnostic) || now - lastIncidentMetricLogMs >= 5_000L
                || HudPrefs.isDetailedDebugArtifactsEnabled(context);
        if (logDecision) {
            lastIncidentDiagnostic = key;
            lastIncidentMetricLogMs = now;
            listener.onLog("gmaps_incident kind=" + kind + " id=" + id + " type=" + type
                    + " meters=" + meters + " seconds=" + seconds
                    + " metricMs=" + data.getLong("metricElapsedMs", -1)
                    + " sourceMs=" + data.getLong("sourceElapsedMs", -1)
                    + " nativeRoute=" + data.getLong("nativeRouteRevision", -1)
                    + " route=" + routeGeneration + " routeActive=" + data.getBoolean("routeActive", false));
        }
        // Route-free camera observations stay diagnostic until their source is validated.
        if (!navigating || !data.getBoolean("routeActive", false)
                || routeGeneration < 0 || routeGeneration != activeRouteGeneration) {
            if (logDecision) listener.onLog("gmaps_incident rejected reason=inactive_or_route_generation id=" + id);
            return;
        }
        long incidentRoute = data.getLong("nativeRouteRevision", -1);
        if (nativeRouteRevision < 0 || incidentRoute != nativeRouteRevision) {
            if (logDecision) listener.onLog("gmaps_incident rejected reason=native_route_revision id=" + id
                    + " expected=" + nativeRouteRevision + " actual=" + incidentRoute);
            return;
        }
        byte[] png = data.getByteArray("incidentPng");
        String text = safe(data.getString("incidentText"));
        if (text.length() > 1024 || type.length() > 96
                || (png != null && png.length > MAX_FRAME_BYTES)) {
            listener.onLog("gmaps_incident rejected reason=size id=" + id);
            return;
        }
        if (png != null && png.length > 0 && !validPngBounds(png, 80, 80)) {
            listener.onLog("gmaps_incident rejected reason=icon-bounds id=" + id);
            return;
        }
        // An admitted native prompt snapshot can arrive after its initial start/frame was replaced.
        String acceptedKind = "update".equals(kind) && data.getBoolean("incidentActive", false)
                && !incidentState.overlay(now).isActive() ? "start" : kind;
        GMapsIncidentState.Event event = new GMapsIncidentState.Event(acceptedKind, id, type, text, png,
                nativeRouteRevision, data.getLong("incidentSequence", -1),
                data.getLong("sourceElapsedMs", -1), data.getLong("metricElapsedMs", -1), meters, seconds);
        if (!incidentState.accept(event, now)) {
            if (logDecision) listener.onLog("gmaps_incident rejected reason=event_admission id=" + id
                    + " kind=" + acceptedKind + " sequence=" + event.sequence
                    + " source=" + event.observedMs + " now=" + now);
            return;
        }
        if (logDecision) listener.onLog("gmaps_incident accepted kind=" + acceptedKind + " id=" + id);
        publishIncidentFrame("incident-" + kind);
        handler.removeCallbacks(incidentExpiry);
        long remaining = incidentState.remainingMs(now);
        if (remaining > 0) handler.postDelayed(incidentExpiry, remaining);
    }

    private DirectTbtFrame withIncident(DirectTbtFrame frame) {
        DirectTbtFrame.AlertOverlay overlay = HudPrefs.isWazeAlertsEnabled(context)
                ? incidentState.overlay(SystemClock.elapsedRealtime()) : DirectTbtFrame.AlertOverlay.inactive();
        return frame.withAlertOverlay(WazeDirectChannel.selectAlertOverlayCandidate(
                overlay, frame, frame.getSourceDistance() != null));
    }

    private void publishIncidentFrame(String reason) {
        if (!running || !navigating || currentFrame == null) return;
        currentFrame = withIncident(currentFrame);
        listener.onFrame(OWNER_PACKAGE, sessionGeneration, currentFrame, reason, null, null);
    }

    private void resetManeuverReading() {
        lastManeuverReading = null;
        lastLightStepIndex = -1;
        lastLightManeuver = -1;
        lastLightRoad = null;
        lastLightCue = null;
        lastLightQualifier = null;
    }

    private static int lightDirection(GMapsDirectManeuverMap.Result mapping) {
        if ("DESTINATION_LEFT".equals(mapping.maneuverName)) return HudCheckTrafficLight.DIRECTION_LEFT;
        if ("DESTINATION_RIGHT".equals(mapping.maneuverName)) return HudCheckTrafficLight.DIRECTION_RIGHT;
        return ManeuverTrafficLight.direction(mapping.intermediate, mapping.roundaboutExit);
    }

    private void rememberReadyCapability(boolean supported) {
        readyEvents = supported;
        if (producerInstall.isEmpty()) return;
        context.getSharedPreferences("gmaps_direct", Context.MODE_PRIVATE).edit()
                .putString("ready_events_install", supported ? producerInstall : "").apply();
    }

    private void handleReady(Intent intent) {
        if (!running || intent == null || !ACTION_READY.equals(intent.getAction())) return;
        try {
            PendingIntent identity = intent.getParcelableExtra(EXTRA_IDENTITY);
            int uid = context.getPackageManager().getApplicationInfo(PACKAGE_NAME, 0).uid;
            String creatorPackage = identity == null ? "missing" : identity.getCreatorPackage();
            int creatorUid = identity == null ? -1 : identity.getCreatorUid();
            int protocol = intent.getIntExtra(EXTRA_PROTOCOL, -1);
            if (!PACKAGE_NAME.equals(creatorPackage) || uid != creatorUid || protocol != PROTOCOL_VERSION) {
                listener.onLog("ready ignored reason=identity_or_protocol protocol=" + protocol
                        + " creatorPackage=" + creatorPackage + " creatorUid=" + creatorUid + " expectedUid=" + uid);
                return;
            }
            long epoch = intent.getLongExtra("producerEpoch", -1L);
            long sequence = intent.getLongExtra("readySequence", -1L);
            if (epoch <= 0L || sequence <= 0L || epoch < lastReadyEpoch
                    || epoch < producerEpoch || (epoch == lastReadyEpoch && sequence <= lastReadySequence)) return;
            boolean newProducer = epoch != producerEpoch && epoch != lastReadyEpoch;
            lastReadyEpoch = epoch;
            lastReadySequence = sequence;
            rememberReadyCapability(true);
            // Readiness never changes route ownership or supplies navigation data.
            boolean lostClient = safe(intent.getStringExtra("reason")).startsWith("client_lost:");
            if (connected && !newProducer && !lostClient) return;
            if (!connected && registrationPending && registrationSchedule.attempts() < 3) return;
            listener.onLog("ready received epoch=" + epoch + " reason="
                    + diagnosticText(intent.getStringExtra("reason"), 80));
            connected = false;
            beginRegistration("bridge-ready");
        } catch (RuntimeException | android.content.pm.PackageManager.NameNotFoundException error) {
            listener.onLog("ready ignored error=" + GMapsIdentityDiagnostics.error(error));
        }
    }

    private void beginRegistration(String reason) {
        handler.removeCallbacks(registrationRetry);
        if (!identityChannelId.isEmpty()) {
            listener.onLog("identity_request_end channelId=" + identityChannelId
                    + " outcome=" + registrationOutcome + " helloReceived=" + registrationHelloReceived);
        }
        channelId = "byd_hud_" + sessionGeneration + "_"
                + (++registrationNonce) + "_" + SystemClock.elapsedRealtime();
        identityChannelId = channelId;
        registrationOutcome = "creating";
        registrationHelloReceived = false;
        registrationIdentity = null;
        registrationSchedule.begin(SystemClock.elapsedRealtime());
        registerClient(reason);
    }

    private void registerClient(String reason) {
        handler.removeCallbacks(registrationRetry);
        boolean current = sendRegistration(ACTION_REGISTER, true, PROTOCOL_VERSION);
        if (current) {
            listener.onLog("registration sent reason=" + reason
                    + (registrationSchedule.attempts() < 3
                    ? " attempt=" + (registrationSchedule.attempts() + 1) : " legacy=true")
                    + " channelId=" + channelId);
        } else {
            listener.onHandshakeUnavailable(
                    OWNER_PACKAGE, sessionGeneration, "registration-failed");
        }
        long delay = registrationSchedule.afterAttempt(SystemClock.elapsedRealtime(),
                readyEvents && readyReceiverRegistered);
        registrationPending = running && !connected && delay >= 0L;
        if (registrationPending) handler.postDelayed(registrationRetry, delay);
        else if (running && !connected) listener.onLog("registration waiting_for_ready channelId=" + channelId);
    }

    private void retryRegistration() {
        registrationPending = false;
        if (!running || connected) return;
        if (!registrationHelloReceived && !"rejected".equals(registrationOutcome)) {
            captureIdentitySystemEvidence("missing_hello_or_registration_result");
        }
        registerClient(registrationSchedule.attempts() < 3 ? "bounded-retry" : "legacy-discovery");
    }

    private void checkProducerLease() {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        if (connected && heartbeatCapable
                && now - lastHeartbeatElapsedMs > PRODUCER_LEASE_MS) {
            connected = false;
            listener.onLog("producer lease expired elapsedMs="
                    + (now - lastHeartbeatElapsedMs));
            beginRegistration("producer-lease-expired");
        }
        handler.postDelayed(leaseCheck, LEASE_CHECK_MS);
    }

    private boolean sendRegistration(String action, boolean includeClient, int protocol) {
        long beforeElapsedMs = SystemClock.elapsedRealtime();
        boolean sent = false;
        String stage = "prepare";
        try {
            if (!identityEnvironmentLogged) {
                listener.onLog("identity_environment " + GMapsIdentityDiagnostics.environment(context));
                identityEnvironmentLogged = true;
            }
            Intent intent = new Intent(action);
            intent.setComponent(new ComponentName(PACKAGE_NAME, RECEIVER));
            intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            stage = "create_identity";
            PendingIntent token = identity();
            if (includeClient) registrationIdentity = token;
            if (registrationSchedule.attempts() == 0) listener.onLog("identity_snapshot channelId=" + channelId + " stage=before_send"
                    + " action=" + action + " requestCode=" + GMapsIdentityDiagnostics.REQUEST
                    + " flags=" + GMapsIdentityDiagnostics.FLAGS + " "
                    + GMapsIdentityDiagnostics.snapshot(context, token, true));
            stage = "encode_extras";
            intent.putExtra(EXTRA_IDENTITY, token);
            if (includeClient) {
                intent.putExtra(EXTRA_CHANNEL_ID, channelId);
                intent.putExtra(EXTRA_PROTOCOL, protocol);
                intent.putExtra(EXTRA_CLIENT, inbound);
                intent.putExtra(EXTRA_DIAGNOSTICS, true);
            }
            stage = "send_broadcast";
            final String sentChannel = channelId;
            context.sendOrderedBroadcast(intent, null, new BroadcastReceiver() {
                @Override public void onReceive(Context ignored, Intent received) {
                    listener.onLog("identity_broadcast_complete channelId=" + sentChannel
                            + " resultCode=" + getResultCode()
                            + " resultData=" + diagnosticText(getResultData(), 256)
                            + " receiverAdmission=not_proven_by_completion");
                }
            }, handler, 0, null, null);
            sent = true;
            if (includeClient) registrationOutcome = "sent";
            if (registrationSchedule.attempts() == 0) logRegistrationIdentity("after_send");
            return true;
        } catch (Throwable error) {
            registrationOutcome = "exception_" + stage;
            listener.onLog("registration failed action=" + action + " channelId=" + channelId
                    + " stage=" + stage + " error=" + GMapsIdentityDiagnostics.error(error));
            captureIdentitySystemEvidence(registrationOutcome + ":" + GMapsIdentityDiagnostics.error(error));
            return false;
        } finally {
            listener.onLog("gmaps_timing "
                    + GMapsTimingDiagnostics.registrationLine(
                    action, channelId, sessionGeneration, beforeElapsedMs,
                    SystemClock.elapsedRealtime(), sent));
        }
    }

    private PendingIntent identity() {
        return PendingIntent.getService(context, GMapsIdentityDiagnostics.REQUEST,
                GMapsIdentityDiagnostics.identityIntent(context), GMapsIdentityDiagnostics.FLAGS);
    }

    private void logRegistrationIdentity(String stage) {
        listener.onLog("identity_snapshot channelId=" + identityChannelId + " stage=" + stage
                + " " + GMapsIdentityDiagnostics.snapshot(context, registrationIdentity, true));
    }

    private void captureIdentitySystemEvidence(String reason) {
        IdentityEvidenceRequest requested = new IdentityEvidenceRequest(
                identityChannelId, reason, sessionGeneration, identityEvidenceEpoch);
        long now = SystemClock.elapsedRealtime();
        synchronized (identitySystemCaptureLock) {
            if (capturedIdentityFailures.contains(requested.reason)) return;
            if (activeIdentityEvidence != null && activeIdentityEvidence.epoch == requested.epoch
                    && requested.key.equals(activeIdentityEvidence.key)) return;
            for (IdentityEvidenceRequest pending : pendingIdentityEvidence) {
                if (pending.epoch == requested.epoch && requested.key.equals(pending.key)) return;
            }
            // Capture each cause once until a successful HELLO; retry nonces are not new evidence.
            Long lastForKey = identityEvidenceBackoffByKey.get(requested.key);
            if (lastForKey != null && now - lastForKey < IDENTITY_EVIDENCE_BACKOFF_MS) return;
            if (activeIdentityEvidence != null) {
                pendingIdentityEvidence.addLast(requested);
                return;
            }
            activeIdentityEvidence = requested;
        }
        startIdentityEvidenceCapture(requested);
    }

    private void deferIdentityEvidence(IdentityEvidenceRequest request) {
        LocalAdbBridge.afterForegroundAuthorization(identitySystemCaptureLock,
                () -> handler.post(() -> startIdentityEvidenceCapture(request)));
    }

    private void startIdentityEvidenceCapture(IdentityEvidenceRequest request) {
        if (request == null) return;
        if (request.epoch != identityEvidenceEpoch) {
            finishIdentityEvidenceCapture(request);
            return;
        }
        if (!LocalAdbBridge.admitsBackgroundAdbHandshake(SystemClock.elapsedRealtime())) {
            deferIdentityEvidence(request);
            return;
        }
        listener.onLog("identity_system channelId=" + request.channelId
                + " state=scheduled reason=" + request.reason);
        Thread capture = new Thread(() -> {
            boolean deferred = false;
            long started = SystemClock.elapsedRealtime();
            try {
                LocalAdbBridge.ShellResult result = LocalAdbBridge.captureGMapsIdentityEvidence(context);
                deferred = result.deferred();
                if (deferred) return;
                listener.onLog("identity_system channelId=" + request.channelId + " exit=" + result.exitCode
                        + " status=" + result.status + " error=" + GMapsIdentityDiagnostics.text(result.error, 900)
                        + " truncated=" + result.truncated + " droppedBytes=" + result.droppedBytes);
                String[] lines = result.output.split("\\r?\\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    listener.onLog("identity_system channelId=" + request.channelId + " line=" + i + " "
                            + GMapsIdentityDiagnostics.text(lines[i], 2000));
                }
                listener.onLog("identity_system channelId=" + request.channelId + " state=complete lines=" + lines.length);
            } catch (Throwable error) {
                listener.onLog("identity_system channelId=" + request.channelId + " state=failed error="
                        + GMapsIdentityDiagnostics.error(error));
            } finally {
                if (deferred) {
                    deferIdentityEvidence(request);
                } else {
                    synchronized (identitySystemCaptureLock) {
                        if (request.epoch == identityEvidenceEpoch) capturedIdentityFailures.add(request.reason);
                        rememberIdentityEvidenceSchedule(request.key, started);
                    }
                    finishIdentityEvidenceCapture(request);
                }
            }
        }, "BydHudIdentityEvidence");
        try { capture.start(); }
        catch (Throwable error) {
            listener.onLog("identity_system channelId=" + request.channelId + " state=schedule_failed error="
                    + GMapsIdentityDiagnostics.error(error));
            finishIdentityEvidenceCapture(request);
        }
    }

    private void finishIdentityEvidenceCapture(IdentityEvidenceRequest finished) {
        IdentityEvidenceRequest next = null;
        synchronized (identitySystemCaptureLock) {
            if (finished != activeIdentityEvidence) return;
            while (!pendingIdentityEvidence.isEmpty()) {
                IdentityEvidenceRequest candidate = pendingIdentityEvidence.removeFirst();
                if (candidate.epoch != identityEvidenceEpoch) continue;
                long now = SystemClock.elapsedRealtime();
                Long lastForKey = identityEvidenceBackoffByKey.get(candidate.key);
                if (lastForKey != null && now - lastForKey < IDENTITY_EVIDENCE_BACKOFF_MS) continue;
                next = candidate;
                break;
            }
            activeIdentityEvidence = next;
        }
        if (next != null) startIdentityEvidenceCapture(next);
    }

    private void rememberIdentityEvidenceSchedule(String key, long atElapsedMs) {
        identityEvidenceBackoffByKey.put(key, atElapsedMs);
        while (identityEvidenceBackoffByKey.size() > 32) {
            String oldest = identityEvidenceBackoffByKey.keySet().iterator().next();
            identityEvidenceBackoffByKey.remove(oldest);
        }
    }

    private void logRawFrame(long sequence, String frameCase, byte[] payload) {
        if (!HudPrefs.isDetailedDebugArtifactsEnabled(context)) return;
        NavCaptureStore.rawEvent(context, "gmaps_direct", PACKAGE_NAME,
                "protocol=" + PROTOCOL_VERSION + " sequence=" + sequence
                        + " case=" + frameCase
                        + " bytes=" + payload.length
                        + " sha256=" + sha256(payload)
                        + " protobufBase64="
                        + Base64.encodeToString(payload, Base64.NO_WRAP));
    }

    private static boolean validPngBounds(byte[] png, int expectedWidth, int expectedHeight) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(png, 0, png.length, options);
        return options.outWidth == expectedWidth && options.outHeight == expectedHeight
                && options.outWidth <= MAX_BITMAP_DIMENSION
                && options.outHeight <= MAX_BITMAP_DIMENSION;
    }

    private static String joinedLines(Object value) {
        if (!(value instanceof List)) return "";
        StringBuilder output = new StringBuilder();
        for (Object line : (List<?>) value) {
            String text = stringValue(line).trim();
            if (text.isEmpty()) continue;
            if (output.length() > 0) output.append(' ');
            output.append(text);
        }
        return output.toString();
    }

    private void handleSpeedLimit(Bundle data) {
        int limit = data.getInt("speedLimit", -1);
        int kph = data.getInt("speedLimitKph", -1);
        String unit = safe(data.getString("speedUnit"));
        long sourceElapsedMs = data.getLong(
                "bridgeElapsedMs", SystemClock.elapsedRealtime());
        if (limit < 0 || limit > 300 || kph < 0 || kph > 300
                || !(unit.isEmpty() || "km/h".equals(unit) || "mph".equals(unit))) {
            listener.onLog("speed limit rejected value=" + limit + " kph=" + kph
                    + " unit=" + unit);
            return;
        }
        connected = true;
        listener.onLiveness(OWNER_PACKAGE, sessionGeneration, "speed-limit");
        listener.onSpeedLimit(
                OWNER_PACKAGE, sessionGeneration, limit, kph, unit, sourceElapsedMs);
        listener.onLog("speed_limit value=" + limit + " kph=" + kph + " unit=" + unit);
    }

    static List<DirectTbtFrame.Lane> mapLanes(Object value, boolean guidanceActive) {
        if (!guidanceActive || !(value instanceof List)) return Collections.emptyList();
        List<DirectTbtFrame.Lane> mapped = new ArrayList<>();
        for (Object laneValue : (List<?>) value) {
            if (!(laneValue instanceof Map)) return Collections.emptyList();
            Map<?, ?> lane = (Map<?, ?>) laneValue;
            Object arrowsValue = lane.get("arrows");
            if (!(arrowsValue instanceof List) || ((List<?>) arrowsValue).isEmpty()) {
                return Collections.emptyList();
            }
            int fullMask = 0;
            int recommendedMask = 0;
            StringBuilder raw = new StringBuilder();
            for (Object arrowValue : (List<?>) arrowsValue) {
                if (!(arrowValue instanceof Map)) return Collections.emptyList();
                Map<?, ?> arrow = (Map<?, ?>) arrowValue;
                if (raw.length() > 0) raw.append('|');
                raw.append("shape=").append(stringValue(arrow.get("shape")))
                        .append("(").append(intValue(arrow.get("shapeEnum"), -1)).append(')')
                        .append(",side=").append(stringValue(arrow.get("side")))
                        .append("(").append(intValue(arrow.get("sideEnum"), -1)).append(')')
                        .append(",recommended=")
                        .append(Boolean.TRUE.equals(arrow.get("recommended")));
                int direction = mapLaneMask(arrow);
                if (direction == 0) return Collections.emptyList();
                fullMask |= direction;
                if (Boolean.TRUE.equals(arrow.get("recommended"))) recommendedMask |= direction;
            }
            int direction = DirectTbtFrame.Lane.instrumentCodeForMask(fullMask);
            if (direction < 0) return Collections.emptyList();
            int recommendation = DirectTbtFrame.Lane.instrumentCodeForMask(recommendedMask);
            mapped.add(new DirectTbtFrame.Lane(
                    direction, recommendation < 0 ? DirectTbtFrame.Lane.NO_RECOMMENDATION : recommendation,
                    raw.toString()));
        }
        return mapped;
    }

    private static boolean sameRoundaboutExit(RoundaboutExit left, RoundaboutExit right) {
        return left.getDirection() == right.getDirection()
                && left.getSource() == right.getSource()
                && left.getRawType() == right.getRawType()
                && Double.compare(left.getRawAngleDegrees(), right.getRawAngleDegrees()) == 0
                && left.getSourceMode().equals(right.getSourceMode());
    }

    private static int mapLaneMask(Map<?, ?> arrow) {
        int shape = intValue(arrow.get("shapeEnum"), -1);
        if (shape == 1 || shape == 2) return 1;
        if (shape < 3 || shape > 10) return 0;
        int side = intValue(arrow.get("sideEnum"), -1);
        if (side == 1) return shape >= 9 ? 8 : 2;
        if (side == 2) return shape >= 9 ? 16 : 4;
        String sideText = safe(stringValue(arrow.get("side"))).toUpperCase(Locale.US);
        if (sideText.contains("LEFT")) return shape >= 9 ? 8 : 2;
        if (sideText.contains("RIGHT")) return shape >= 9 ? 16 : 4;
        return 0;
    }

    private static int intValue(Object value, int fallback) {
        if (!(value instanceof Number)) return fallback;
        long number = ((Number) value).longValue();
        return number < Integer.MIN_VALUE || number > Integer.MAX_VALUE
                ? fallback : (int) number;
    }

    private static Integer integerValue(Object value) {
        if (!(value instanceof Number)) return null;
        long number = ((Number) value).longValue();
        return number < Integer.MIN_VALUE || number > Integer.MAX_VALUE
                ? null : (int) number;
    }

    private static long longValue(Object value, long fallback) {
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }

    static DirectTbtFrame.TripMetrics tripMetrics(
            Map<String, Object> summary, long frameWallTimeMs) {
        DirectTbtFrame.TravelMetrics nextStop = travelMetrics(
                longValue(summary.get("nextStopRemainingSeconds"), -1L),
                longValue(summary.get("nextStopRemainingDistanceMeters"), -1L),
                frameWallTimeMs);
        DirectTbtFrame.TravelMetrics wholeRoute = travelMetrics(
                longValue(summary.get("wholeRouteRemainingSeconds"), -1L),
                longValue(summary.get("wholeRouteRemainingDistanceMeters"), -1L),
                frameWallTimeMs);
        return new DirectTbtFrame.TripMetrics(nextStop, wholeRoute);
    }

    static DirectTbtFrame.TravelMetrics travelMetrics(
            long seconds, long meters, long frameWallTimeMs) {
        return new DirectTbtFrame.TravelMetrics(
                -1L, DirectTbtFrame.TravelMetrics.UNKNOWN_ZONE_OFFSET_SECONDS,
                seconds, meters, frameWallTimeMs);
    }

    private static String diagnosticText(String value, int maximum) {
        if (value == null) return "";
        return value.substring(0, Math.min(value.length(), maximum)).replace('\n', ' ').replace('\r', ' ');
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder output = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                output.append(String.format(Locale.US, "%02X", value & 0xff));
            }
            return output.toString();
        } catch (Exception ignored) {
            return "unavailable";
        }
    }

    private void logBitmapSelection(BitmapSelection selection) {
        String key = selection.diagnosticKey();
        if (key.equals(lastBitmapDiagnosticKey)) return;
        lastBitmapDiagnosticKey = key;
        String state = selection.selected + '|' + selection.currentMatch;
        boolean changed = !state.equals(lastBitmapSelectionState);
        lastBitmapSelectionState = state;
        boolean detail = AppEventLogger.routine(context, "gmaps.bitmap_selection");
        if (changed || detail) listener.onLog(selection.message());
    }

    static final class ManeuverBitmap {
        final String maneuver;
        final String viewId;
        final byte[] png;
        final int width;
        final int height;
        final long sourceAtMs;
        final long producerEpoch;
        final long renderGeneration;
        final long routeGeneration;
        final long sourceSequence;
        final String sha;

        ManeuverBitmap(String maneuver, String viewId, byte[] png,
                int width, int height, long sourceAtMs) {
            this(maneuver, viewId, png, width, height, sourceAtMs, 0L,
                    Math.max(0L, sourceAtMs), -1L, -1L);
        }

        ManeuverBitmap(String maneuver, String viewId, byte[] png,
                int width, int height, long sourceAtMs,
                long producerEpoch, long renderGeneration) {
            this(maneuver, viewId, png, width, height, sourceAtMs,
                    producerEpoch, renderGeneration, -1L, -1L);
        }

        ManeuverBitmap(String maneuver, String viewId, byte[] png,
                int width, int height, long sourceAtMs,
                long producerEpoch, long renderGeneration, long routeGeneration) {
            this(maneuver, viewId, png, width, height, sourceAtMs,
                    producerEpoch, renderGeneration, routeGeneration, -1L);
        }

        ManeuverBitmap(String maneuver, String viewId, byte[] png,
                int width, int height, long sourceAtMs,
                long producerEpoch, long renderGeneration, long routeGeneration,
                long sourceSequence) {
            this.maneuver = safe(maneuver);
            this.viewId = safe(viewId);
            this.png = png == null ? new byte[0] : png.clone();
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.sourceAtMs = sourceAtMs;
            this.producerEpoch = producerEpoch;
            this.renderGeneration = renderGeneration;
            this.routeGeneration = routeGeneration;
            this.sourceSequence = sourceSequence;
            this.sha = DirectTbtPayload.shortSha256(this.png);
        }

        boolean matches(String currentManeuver) {
            return !maneuver.isEmpty() && maneuver.equals(safe(currentManeuver));
        }

        boolean belongsToInstruction(long instructionStartSequence, long sequence) {
            return sourceSequence >= 0L && sourceSequence >= instructionStartSequence
                    && sourceSequence <= sequence;
        }

        boolean isNewerThan(ManeuverBitmap previous) {
            return previous == null
                    || producerEpoch > previous.producerEpoch
                    || (producerEpoch == previous.producerEpoch
                    && renderGeneration > previous.renderGeneration);
        }

        boolean isNewerThan(ManeuverBitmap previous, boolean generationAware) {
            if (previous == null) return true;
            if (sourceSequence >= 0L && previous.sourceSequence >= 0L
                    && sourceSequence != previous.sourceSequence) {
                return sourceSequence > previous.sourceSequence;
            }
            if (!generationAware) return sourceAtMs > previous.sourceAtMs;
            return isNewerThan(previous);
        }
    }

    static final class BitmapSelection {
        final long sequence;
        final String maneuver;
        final String selected;
        final String reason;
        final String viewId;
        final byte[] selectedPng;
        final String sha;
        final int width;
        final int height;
        final boolean currentMatch;
        final long frameDelayMs;
        final long structuredFrameAtMs;
        final String fallbackSha;

        private BitmapSelection(long sequence, String maneuver, String selected,
                String reason, String viewId, byte[] selectedPng, int width, int height,
                boolean currentMatch, long frameDelayMs, long structuredFrameAtMs,
                String fallbackSha) {
            this.sequence = sequence;
            this.maneuver = safe(maneuver);
            this.selected = safe(selected);
            this.reason = safe(reason);
            this.viewId = safe(viewId);
            this.selectedPng = selectedPng == null ? new byte[0] : selectedPng.clone();
            this.sha = DirectTbtPayload.shortSha256(this.selectedPng);
            this.width = Math.max(0, width);
            this.height = Math.max(0, height);
            this.currentMatch = currentMatch;
            this.frameDelayMs = frameDelayMs;
            this.structuredFrameAtMs = structuredFrameAtMs;
            this.fallbackSha = safe(fallbackSha);
        }

        static BitmapSelection select(long sequence, String maneuver,
                ManeuverBitmap candidate, byte[] fallbackPng,
                long structuredFrameAtMs, String googleReason,
                long instructionStartSequence) {
            if (candidate != null && candidate.matches(maneuver)
                    && candidate.belongsToInstruction(instructionStartSequence, sequence)) {
                return google(sequence, candidate, fallbackPng,
                        structuredFrameAtMs, googleReason);
            }
            return fallback(sequence, maneuver, fallbackPng, structuredFrameAtMs);
        }

        static BitmapSelection google(long sequence, ManeuverBitmap candidate,
                byte[] fallbackPng, long structuredFrameAtMs, String reason) {
            return new BitmapSelection(
                    sequence,
                    candidate.maneuver,
                    "google",
                    reason,
                    candidate.viewId,
                    candidate.png,
                    candidate.width,
                    candidate.height,
                    true,
                    structuredFrameAtMs <= 0L
                            ? -1L : candidate.sourceAtMs - structuredFrameAtMs,
                    structuredFrameAtMs,
                    DirectTbtPayload.shortSha256(fallbackPng));
        }

        private static BitmapSelection fallback(long sequence, String maneuver,
                byte[] fallbackPng, long structuredFrameAtMs) {
            return new BitmapSelection(
                    sequence,
                    maneuver,
                    "fallback",
                    "missing",
                    "",
                    fallbackPng,
                    DirectTbtPayload.pngWidth(fallbackPng),
                    DirectTbtPayload.pngHeight(fallbackPng),
                    false,
                    0L,
                    structuredFrameAtMs,
                    DirectTbtPayload.shortSha256(fallbackPng));
        }

        String diagnosticKey() {
            return maneuver + '|' + selected + '|' + viewId + '|' + sha + '|'
                    + currentMatch + '|' + fallbackSha;
        }

        String txKey(DirectTbtPayload.Prepared prepared) {
            if (prepared == null || prepared.maneuverPngBytes() == 0) return "";
            return diagnosticKey() + '|' + prepared.maneuverMode() + '|'
                    + prepared.maneuverPngSha() + '|' + prepared.nativeManeuver();
        }

        String message() {
            return "bitmap_selection sequence=" + sequence
                    + " maneuver=" + maneuver
                    + " selected=" + selected
                    + " reason=" + reason
                    + " viewId=" + viewId
                    + " sha=" + sha
                    + " bytes=" + selectedPng.length
                    + " width=" + width
                    + " height=" + height
                    + " currentMatch=" + currentMatch
                    + " frameDelayMs=" + frameDelayMs
                    + " fallbackSha=" + fallbackSha;
        }

        String txMessage(DirectTbtPayload.Prepared prepared, long sentAtMs) {
            long frameToTxMs = structuredFrameAtMs <= 0L
                    ? -1L : Math.max(0L, sentAtMs - structuredFrameAtMs);
            return "bitmap_tx sequence=" + sequence
                    + " maneuver=" + maneuver
                    + " selected=" + selected
                    + " viewId=" + viewId
                    + " pngSha=" + prepared.maneuverPngSha()
                    + " pngBytes=" + prepared.maneuverPngBytes()
                    + " width=" + prepared.maneuverPngWidth()
                    + " height=" + prepared.maneuverPngHeight()
                    + " mode=" + prepared.maneuverMode()
                    + " native=" + prepared.nativeManeuver()
                    + " distanceM=" + prepared.distanceMeters()
                    + " currentMatch=" + currentMatch
                    + " frameDelayMs=" + frameDelayMs
                    + " frameToTxMs=" + frameToTxMs
                    + " fallbackSha=" + fallbackSha;
        }
    }

    interface Listener {
        void onChannelStarted(String ownerPackage, long sessionGeneration, String reason);
        void onHandshakeAvailable(String ownerPackage, long sessionGeneration, String reason);
        void onHandshakeUnavailable(String ownerPackage, long sessionGeneration, String reason);
        void onRouteState(String ownerPackage, long sessionGeneration,
                long producerEpoch, long routeGeneration, boolean routeActive,
                boolean routeActiveKnown, String reason);
        void onNavigationStarted(String ownerPackage, long sessionGeneration, String reason);
        void onGuidanceUnavailable(
                String ownerPackage, long sessionGeneration, long sequence, String reason);
        default void onManeuverReading(String ownerPackage, long sessionGeneration,
                long sequence, ManeuverTrafficLight.Reading reading) {}
        void onFrame(String ownerPackage, long sessionGeneration,
                DirectTbtFrame frame, String reason, BitmapSelection bitmapSelection,
                GMapsTimingDiagnostics.Frame timing);
        void onSpeedLimit(String ownerPackage, long sessionGeneration,
                int displayValue, int kph, String unit, long eventElapsedMs);
        void onNavigationEnded(String ownerPackage, long routeGeneration,
                long callbackGeneration, String reason);
        void onLiveness(String ownerPackage, long sessionGeneration, String reason);
        void onLog(String message);
    }
}
