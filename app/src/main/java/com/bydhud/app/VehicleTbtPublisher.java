package com.bydhud.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.TimeZone;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Publishes the normalized route frame to the dashboard TBT compatibility planes. */
final class VehicleTbtPublisher {
    static final int STATUS_IDLE = 1;
    static final int STATUS_ACTIVE = 2;
    static final int STATUS_TEARDOWN = 4;
    static final String MANUAL_OWNER = "bydhud.manual";

    private static final String TAG = "BydHudVehicleTbt";
    private static final String AMAP_ACTION = NativeEtaTransportPolicy.AMAP_ACTION;
    private static final String AMAP_PACKAGE = NativeEtaTransportPolicy.AMAP_PACKAGE_NAME;
    private static final String LEGACY_AMAP_PACKAGE =
            NativeEtaTransportPolicy.LEGACY_AMAP_PACKAGE_NAME;
    private static final int HUD_CHECK_SKIPPED = -2;
    private static final int FLAG_RECEIVER_INCLUDE_BACKGROUND = 0x01000000;
    private static final int FID_NAV_STATUS = 1_138_753_594;
    private static final int FID_SIMPLE_ICON = 1_139_806_224;
    private static final int FID_DUAL_ICON = 1_139_806_256;
    private static final int FID_DISTANCE = 1_139_806_232;
    private static final int FID_ROAD = 1_140_461_576;
    private static final int FID_NATIVE_ETA_DAYS = 1_139_810_340;
    private static final int FID_NATIVE_ETA_HOURS = 1_139_810_320;
    private static final int FID_NATIVE_ETA_MINUTES = 1_139_810_328;
    private static final int FID_NATIVE_ETA_UNDER_30 = 1_139_810_334;
    private static final int FID_NATIVE_ETA_DISTANCE = 1_139_810_344;
    private static final int FID_NATIVE_ETA_ARRIVAL_DAY = 1_139_838_992;
    private static final int FID_NATIVE_ETA_ARRIVAL_HOUR = 1_139_839_000;
    private static final int FID_NATIVE_ETA_ARRIVAL_MINUTE = 1_139_839_008;
    private static final int FID_NATIVE_ETA_ARRIVAL_SECOND = 1_139_839_016;
    private static final int CACHE_KEY_STATISTIC_DAY_PERIOD = Integer.MIN_VALUE;
    private static final int[] NATIVE_ETA_INSTRUMENT_FIDS = {
            FID_NATIVE_ETA_DAYS, FID_NATIVE_ETA_HOURS, FID_NATIVE_ETA_MINUTES,
            FID_NATIVE_ETA_UNDER_30, FID_NATIVE_ETA_DISTANCE,
            FID_NATIVE_ETA_ARRIVAL_DAY, FID_NATIVE_ETA_ARRIVAL_HOUR,
            FID_NATIVE_ETA_ARRIVAL_MINUTE, FID_NATIVE_ETA_ARRIVAL_SECOND,
            CACHE_KEY_STATISTIC_DAY_PERIOD
    };
    private static final long NATIVE_ETA_PERIOD_MS =
            NativeEtaTransportPolicy.PERIODIC_DISPATCH_INTERVAL_MS;
    private static final long DIRECT_ETA_RETRY_AFTER_FAILED_STATISTIC_MS = 3_500L;
    private final Context context;
    private final Handler ownerHandler;
    private final InstrumentProxyManager instrument;
    private final AtomicLong transactionSequence = new AtomicLong();
    private final AtomicLong nativeEtaAdmissionRevision = new AtomicLong();
    private final Map<Integer, NativeEtaFieldCache> nativeEtaFieldCache = new HashMap<>();
    private final Runnable nativeEtaTick = this::handleNativeEtaTick;
    private volatile StatusWatch statusWatch;
    private volatile String ownerPackage = "";
    private volatile long ownerGeneration = Long.MIN_VALUE;
    private volatile boolean routeActive;
    private int routeManeuverCompatibilityProfile = ManeuverCompatibilityProfile.AMAP;
    private int hudCheckManeuverCompatibilityProfile = ManeuverCompatibilityProfile.AMAP;
    private int teardownManeuverCompatibilityProfile = ManeuverCompatibilityProfile.AMAP;
    private boolean hudCheckProfileActive;
    private String lastManeuverMappingLogKey = "";
    private boolean teardownEligible;
    private volatile boolean ownerHasHudPriority;
    private volatile HudPromotion pendingPromotion;
    private long activeStatusProxy = -1L;
    private volatile String activeStatusTx;
    private volatile long routeToken;
    private String teardownOwner = "";
    private long teardownGeneration = Long.MIN_VALUE;
    private String teardownReason = "";
    private boolean hasInstrumentStatus;
    private int lastInstrumentStatus;
    private boolean hasInstrumentGuidance;
    private int lastInstrumentIcon;
    private int lastInstrumentDistance = -1;
    private String lastInstrumentRoad = "";
    private int[] lastInstrumentLaneDirections = new int[0];
    private int[] lastInstrumentLaneRecommendations = new int[0];
    private int lastInstrumentCompatibilityProfile = ManeuverCompatibilityProfile.AMAP;
    private boolean lastGuidanceHasAmapFallback;
    private boolean handoffPendingInstrumentRecovery;
    private boolean hasLastInstrumentSemantic;
    private boolean lastInstrumentNavigationFieldsIncluded = true;
    private boolean hasLastAmapSemantic;
    private String lastAmapSemanticKey = "";
    private volatile int hudCheckInstrumentResult;
    private volatile int hudCheckAmapResult;
    private volatile int hudCheckLightResult;
    private volatile int hudCheckLightIndex = -1;
    private boolean hudCheckLightOwned;
    private long hudCheckLightLastAttemptMs;
    private NativeEtaTransportPolicy.Endpoint amapEndpoint =
            NativeEtaTransportPolicy.Endpoint.UNKNOWN;
    private String amapReceiverReason = "not-resolved";
    private String amapEndpointReason = "not-resolved";
    private long amapSelectionRevision;
    private long amapSessionRevision;
    private boolean amapTransitionPending;
    private boolean amapSelectionDirty;
    private DirectTbtFrame latestNativeEtaFrame;
    private final EtaStreetTextGate streetGate = new EtaStreetTextGate();
    private long scheduledStreetRelease;
    private final Runnable releaseStreet = () -> {
        scheduledStreetRelease = 0L;
        refreshHudGuidance("eta-street-release");
    };
    private Trace latestNativeEtaTrace;
    private NativeEtaSnapshot latestNativeEta;
    private HudState latestManualState;
    private String lastNativeEtaSemanticKey = "";
    private boolean nativeEtaTickScheduled;
    private boolean nativeEtaInFlight;
    private boolean nativeEtaDispatchPending;
    private boolean nativeEtaPendingPeriodic;
    private long nativeEtaDispatchSequence;
    private long activeNativeEtaDispatchSequence;
    private String activeNativeEtaSemanticKey = "";
    private long lastNativeEtaFailureLogAtMs = Long.MIN_VALUE;
    private int nativeEtaOutputMode = HudPrefs.ETA_OUTPUT_OFF;
    private int failedStatisticDayPeriod = -1;
    private long failedStatisticDayPeriodAtMs = Long.MIN_VALUE;
    private final HudCheckDiagnostics hudCheckDiagnostics = new HudCheckDiagnostics();
    private HudCheckState latestHudCheck;
    private volatile HudCheckState hudCheckOutput;
    private boolean hudCheckTransitionPending;
    private Runnable hudCheckRecoveryListener;
    private volatile int hudCheckClusterResult;
    private String hudCheckInstrumentReason = "pending";
    private String hudCheckAmapReason = "pending";
    private String hudCheckLightReason = "pending";

    String hudCheckStatus(boolean ukrainian) {
        return hudCheckStatus(ukrainian ? "uk" : "en");
    }

    String hudCheckStatus(String language) {
        HudCheckState selected = hudCheckOutput;
        String result = selected != null && selected.usesClusterDebug()
                ? "ClusterDebug: " + checkResultText(hudCheckClusterResult, language, true)
                : "Instrument: " + checkResultText(
                hudCheckInstrumentResult, language, false)
                + " · AMap: " + checkResultText(hudCheckAmapResult, language, true);
        if (hudCheckLightIndex >= 0) {
            result += ("uk".equals(language) ? " · Світлофор: "
                    : "ru".equals(language) ? " · Светофор: " : " · Traffic light: ")
                    + checkResultText(hudCheckLightResult, language);
        }
        return result;
    }

    // Installed before beginRoute so activation cannot leak into an excluded route.
    void setHudCheckOutput(HudCheckState selected) {
        hudCheckOutput = selected;
        hudCheckInstrumentResult = HudCheckChannelPolicy.usesInstrument(selected)
                ? 0 : HUD_CHECK_SKIPPED;
        hudCheckAmapResult = HudCheckChannelPolicy.usesAmap(selected) ? 0 : HUD_CHECK_SKIPPED;
        hudCheckClusterResult = 0;
    }

    void setHudCheckRecoveryListener(Runnable listener) {
        hudCheckRecoveryListener = listener;
    }

    void setHudCheckTransitionPending(boolean pending) {
        hudCheckTransitionPending = pending;
        if (pending) {
            stopStatusWatch("hud-check");
            resetNativeEtaState("hud-check-writer-retirement");
        }
    }

    private HudCheckState selectedCheck(Trace trace) {
        if (trace == null || !MANUAL_OWNER.equals(trace.owner)) return null;
        return trace.hudCheck != null ? trace.hudCheck : hudCheckOutput;
    }

    private boolean instrumentNavigationFieldsAllowed(Trace trace) {
        HudCheckState selected = selectedCheck(trace);
        return selected != null && HudCheckChannelPolicy.isolated(selected)
                ? selected.usesInstrument() : instrumentNavigationFieldsAllowed();
    }

    private static String checkResultText(int result, String language) {
        return checkResultText(result, language, false);
    }

    private static String checkResultText(int result, String language, boolean dispatchOnly) {
        if (result == HUD_CHECK_SKIPPED) {
            return "uk".equals(language) ? "пропущено"
                    : "ru".equals(language) ? "пропущено" : "skipped";
        }
        if (result > 0) {
            if (dispatchOnly) {
                return "uk".equals(language) ? "передано"
                        : "ru".equals(language) ? "отправлено" : "dispatched";
            }
            return "uk".equals(language) ? "надіслано"
                    : "ru".equals(language) ? "отправлено" : "sent";
        }
        if (result < 0) return "uk".equals(language) ? "недоступно/помилка" : "ru".equals(language) ? "недоступно/ошибка" : "unavailable/error";
        return "uk".equals(language) ? "очікування" : "ru".equals(language) ? "ожидание" : "waiting";
    }

    private static String checkResultText(int result, boolean ukrainian) {
        if (result == HUD_CHECK_SKIPPED) return ukrainian ? "пропущено" : "skipped";
        if (result > 0) return ukrainian ? "надіслано" : "sent";
        if (result < 0) return ukrainian ? "недоступно/помилка" : "unavailable/error";
        return ukrainian ? "очікування" : "waiting";
    }

    private final java.util.function.BiPredicate<String, Long> currentDirectSession;
    private boolean directReplayBlocked;

    VehicleTbtPublisher(Context context, Handler ownerHandler,
            java.util.function.BiPredicate<String, Long> currentDirectSession) {
        this.currentDirectSession = currentDirectSession;
        this.context = context.getApplicationContext();
        this.ownerHandler = ownerHandler;
        this.instrument = InstrumentProxyManager.get(this.context);
        this.instrument.addReadyListener(() -> {
            // The Shanghai handoff publishes ready synchronously while the gate is closed.
            // Its resume callback restores both writers after release, using the latest route.
            if (!ShanghaiOutputGate.isSuspended()) this.ownerHandler.post(this::replayInstrumentState);
        });
        this.instrument.addUnavailableListener(reason -> this.ownerHandler.post(
                () -> handleInstrumentUnavailable(reason)));
    }

    private void captureRouteManeuverCompatibilityProfile(String reason) {
        routeManeuverCompatibilityProfile = ManeuverCompatibilityProfile.normalize(
                HudPrefs.maneuverCompatibilityProfile(context));
        hudCheckProfileActive = false;
        lastManeuverMappingLogKey = "";
        log("tbt_maneuver_profile profile="
                + compatibilityProfileName(routeManeuverCompatibilityProfile)
                + " owner=" + ownerPackage + " generation=" + ownerGeneration
                + " reason=" + safe(reason));
    }

    private int compatibilityProfileFor(String owner, HudState manualState) {
        if (!routeActive && ownerPackage.isEmpty() && safe(owner).equals(teardownOwner)) {
            return teardownManeuverCompatibilityProfile;
        }
        if (MANUAL_OWNER.equals(owner)
                && ((manualState != null && manualState.hudCheck != null)
                || hudCheckProfileActive)) {
            return hudCheckManeuverCompatibilityProfile;
        }
        return routeManeuverCompatibilityProfile;
    }

    private static String compatibilityProfileName(int profile) {
        return ManeuverCompatibilityProfile.normalize(profile)
                == ManeuverCompatibilityProfile.BAIDU ? "baidu" : "amap";
    }

    private void logManeuverMapping(Trace trace) {
        if (trace == null || trace.mapping == null) return;
        ManeuverCompatibilityProfile.Mapping mapping = trace.mapping;
        String key = trace.compatibilityProfile + "|" + mapping.sourceIcon + "|"
                + mapping.sourceRoundaboutExit + "|" + mapping.instrumentIcon + "|"
                + mapping.broadcastIcon + "|" + mapping.broadcastRoundaboutExit
                + "|" + mapping.supported;
        if (key.equals(lastManeuverMappingLogKey)) return;
        lastManeuverMappingLogKey = key;
        log("tbt_maneuver profile=" + compatibilityProfileName(trace.compatibilityProfile)
                + " source=" + mapping.sourceIcon + "/" + mapping.sourceRoundaboutExit
                + " instrument=" + mapping.instrumentIcon + " broadcast="
                + mapping.broadcastIcon + "/" + mapping.broadcastRoundaboutExit
                + (mapping.supported ? "" : " mapped=false"));
    }

    void beginRoute(String packageName, long generation, boolean switchDashboard) {
        beginRoute(packageName, generation, switchDashboard, false, "route-start");
    }

    void beginRoute(String packageName, long generation,
            boolean switchDashboard, boolean hasHudPriority) {
        beginRoute(packageName, generation, switchDashboard, hasHudPriority, "route-start");
    }

    void beginRoute(String packageName, long generation,
            boolean switchDashboard, boolean hasHudPriority, String reason) {
        beginRoute(packageName, generation, switchDashboard,
                hasHudPriority, reason, null);
    }

    void beginRoute(String packageName, long generation,
            boolean switchDashboard, boolean hasHudPriority,
            String reason, Runnable dashboardCompletion) {
        String owner = safe(packageName);
        if (owner.isEmpty()) return;
        if (awaitingHudClaim(owner, generation)) {
            hasHudPriority = false;
            switchDashboard = false;
        }
        if (hudCheckTransitionPending && !MANUAL_OWNER.equals(owner)) return;
        if (routeActive && MANUAL_OWNER.equals(ownerPackage) && !MANUAL_OWNER.equals(owner)) {
            log("tbt_route_start ignored manual_owner incoming=" + owner);
            return;
        }
        if (routeActive && owner.equals(ownerPackage)) {
            if (shouldIgnoreOwnerGenerationForTest(
                    routeActive, ownerPackage, ownerGeneration, owner, generation)) {
                log("tbt_route_start ignored stale_generation owner=" + owner
                        + " generation=" + generation + " current=" + ownerGeneration);
                return;
            }
            boolean generationChanged = shouldClearGuidanceForGenerationReplacementForTest(
                    routeActive, ownerPackage, ownerGeneration, owner, generation);
            instrument.setOutputDemand(true, "route:" + sourceForOwner(owner));
            boolean gainedHudPriority = changeHudPriority(hasHudPriority, generationChanged);
            if (generationChanged) {
                Trace replaced = trace(
                        ownerPackage, ownerGeneration,
                        "route-generation-replaced", null, null);
                lastGuidanceHasAmapFallback = false;
                invalidateAmapSession("route-generation-replaced");
                instrument.fenceNavigationOutput(() -> { });
                sendTerminalGuidanceClear(replaced);
                sendAmapTerminal(replaced);
                ownerGeneration = generation;
                directReplayBlocked = false;
                ++routeToken;
                hasInstrumentGuidance = false;
                resetNativeEtaState("route-generation-replaced");
                resetAmapEndpointForFreshSession("route-generation-replaced");
                resolveAmapReceiver("route-generation-replaced", false, false);
                Trace started = trace(owner, generation, reason, null, null);
                sendStatus(STATUS_ACTIVE, started);
                record(started, "lifecycle", "begin", "navigation",
                        null, 0, 0L, "");
                log("tbt_route_generation owner=" + owner + " generation=" + generation);
            }
            if (switchDashboard && gainedHudPriority) {
                dispatchDashboard(owner, generation,
                        trace(owner, generation, reason, null, null), dashboardCompletion);
            } else if (dashboardCompletion != null) {
                dashboardCompletion.run();
            }
            return;
        }
        if (routeActive && ownerHasHudPriority && !hasHudPriority) {
            log("tbt_route_start ignored lower_priority owner=" + owner
                    + " current=" + ownerPackage);
            return;
        }
        if (routeActive) {
            if (replaceDirectRoute(
                    ownerPackage, ownerGeneration, owner, generation,
                    switchDashboard, hasHudPriority, reason, null,
                    dashboardCompletion)) {
                return;
            }
            boolean replacingDirectWithManual = MANUAL_OWNER.equals(owner)
                    && !MANUAL_OWNER.equals(ownerPackage);
            endRoute(ownerPackage, ownerGeneration, "source-replaced",
                    !replacingDirectWithManual);
        }
        resetNativeEtaState("route-start");
        invalidateAmapSession("route-start");
        resetAmapEndpointForFreshSession("route-start");
        resolveAmapReceiver("route-start", false, false);
        ownerPackage = owner;
        ownerGeneration = generation;
        directReplayBlocked = false;
        routeActive = true;
        captureRouteManeuverCompatibilityProfile(reason);
        instrument.setOutputDemand(true, "route:" + sourceForOwner(owner));
        handoffPendingInstrumentRecovery = false;
        hasInstrumentGuidance = false;
        latestManualState = null;
        resetGuidanceDedup();
        teardownEligible = false;
        ownerHasHudPriority = hasHudPriority;
        ++routeToken;
        teardownOwner = "";
        teardownGeneration = Long.MIN_VALUE;
        teardownReason = "";
        Trace trace = trace(owner, generation, reason, null, null);
        sendStatus(STATUS_ACTIVE, trace);
        if (switchDashboard) {
            dispatchDashboard(owner, generation, trace, dashboardCompletion);
        } else if (dashboardCompletion != null) {
            dashboardCompletion.run();
        }
        record(trace, "lifecycle", "begin", "navigation", null, 0, 0L, "");
        log("tbt_route_start owner=" + owner + " generation=" + generation);
    }

    /**
     * Transfers an active direct TBT owner without exposing a terminal frame.
     * The owner/token advance happens before any successor Binder/broadcast work,
     * so callbacks from the superseded owner are fenced at the shared boundary.
     */
    boolean replaceDirectRoute(
            String currentPackage, long currentGeneration,
            String successorPackage, long successorGeneration,
            boolean switchDashboard, boolean successorHasHudPriority,
            String reason, DirectTbtFrame successorFrame,
            Runnable dashboardCompletion) {
        String current = safe(currentPackage);
        String successor = safe(successorPackage);
        if (awaitingHudClaim(successor, successorGeneration)) {
            successorHasHudPriority = false;
            switchDashboard = false;
        }
        if (hudCheckTransitionPending) return false;
        if (!routeActive || !matches(current, currentGeneration)
                || !isDirectOwner(current) || !isDirectOwner(successor)
                || current.equals(successor)) {
            return false;
        }
        stopStatusWatch("owner-replaced");
        boolean interruptedPolicyTransition = amapTransitionPending;
        if (interruptedPolicyTransition) {
            invalidateAmapSession("direct-owner-replaced");
        }
        ownerPackage = successor;
        ownerGeneration = successorGeneration;
        directReplayBlocked = false;
        ownerHasHudPriority = successorHasHudPriority;
        instrument.setOutputDemand(true, "handoff:" + sourceForOwner(successor));
        ++routeToken;
        long successorRouteToken = routeToken;
        resetNativeEtaState("direct-owner-replaced");
        teardownEligible = false;
        teardownOwner = "";
        teardownGeneration = Long.MIN_VALUE;
        teardownReason = "";
        resetGuidanceDedup();
        hasInstrumentGuidance = false;
        lastGuidanceHasAmapFallback = false;
        handoffPendingInstrumentRecovery = successorFrame == null;
        hasInstrumentStatus = true;
        lastInstrumentStatus = STATUS_ACTIVE;

        Trace successorTrace = directTrace(successorFrame, reason);
        latestNativeEtaFrame = successorFrame;
        latestNativeEtaTrace = successorFrame == null ? null : successorTrace;
        if (successorFrame != null) {
            lastGuidanceHasAmapFallback = true;
        }
        boolean policyStable = resolveAmapReceiver(
                "direct-owner-replaced", true, interruptedPolicyTransition);
        if (policyStable && routeToken == successorRouteToken) {
            sendStatus(STATUS_ACTIVE, successorTrace);
            if (successorFrame != null) {
                sendInstrumentFrame(successorTrace);
                NativeEtaSnapshot etaSnapshot = updateNativeEta(
                        successorFrame, successorTrace, reason);
                dispatchNativeEtaSnapshot(etaSnapshot, successorFrame,
                        successorTrace, reason, false, true);
            }
        }
        if (switchDashboard) {
            dispatchDashboard(successor, successorGeneration,
                    successorTrace, dashboardCompletion);
        } else if (dashboardCompletion != null) {
            dashboardCompletion.run();
        }
        record(successorTrace, "lifecycle", "replace", "navigation",
                null, 0, 0L, "direct-owner-handoff");
        log("tbt_route_replace previous=" + current
                + " successor=" + successor
                + " generation=" + successorGeneration);
        return true;
    }

    private static boolean isDirectOwner(String owner) {
        return WazeDirectChannel.OWNER_PACKAGE.equals(owner)
                || GMapsDirectChannel.OWNER_PACKAGE.equals(owner);
    }

    void publishFrame(String packageName, long generation, DirectTbtFrame frame) {
        publishFrame(packageName, generation, frame, "frame");
    }

    void publishFrame(String packageName, long generation,
            DirectTbtFrame frame, String reason) {
        if (hudCheckTransitionPending) return;
        if (frame == null) return;
        if (!matches(packageName, generation)) {
            if (!frame.hasGuidance()) return;
            if (routeActive) return;
            beginRoute(packageName, generation, false, false);
        }
        if (!routeActive || !matches(packageName, generation)) return;
        boolean sourceRestored = directReplayBlocked;
        directReplayBlocked = false;
        latestManualState = null;
        boolean hasGuidance = frame.hasGuidance();
        if (hasGuidance) handoffPendingInstrumentRecovery = false;
        Trace trace = directTrace(frame, reason);
        if (sourceRestored && hasInstrumentStatus && lastInstrumentStatus == STATUS_ACTIVE
                && !alreadyActivated(packageName)) {
            sendStatus(STATUS_ACTIVE, trace);
        }
        lastGuidanceHasAmapFallback = true;
        if (hasGuidance || trace.hudOptions != null) sendInstrumentFrame(trace);
        NativeEtaSnapshot etaSnapshot = updateNativeEta(frame, trace, reason);
        dispatchNativeEtaSnapshot(etaSnapshot, frame, trace, reason, false, true);
    }

    void clearGuidance(String packageName, long generation, String reason) {
        if (hudCheckTransitionPending) return;
        if (!routeActive || !matches(packageName, generation)) return;
        // The guidance token changes, but the same route still needs its queued activation.
        stopStatusSamples("guidance-reset");
        ++routeToken;
        startStatusWatch("guidance-reset");
        resetStreetGate();
        resetGuidanceDedup();
        resetNativeEtaCaches("guidance-unavailable:" + safe(reason));
        DirectTbtFrame frame = latestNativeEtaFrame == null
                ? DirectTbtFrame.empty() : latestNativeEtaFrame.withoutGuidance();
        Trace trace = directTrace(frame, reason);
        if (trace.hudOptions != null) {
            // A lost turn does not invalidate an independent warning or route ETA.
            sendInstrumentFrame(trace);
        } else {
            sendInstrumentGuidance(0, -1, "", LanePayload.EMPTY, trace,
                    instrumentNavigationFieldsAllowed(), true);
        }
        NativeEtaSnapshot etaSnapshot = updateNativeEta(frame, trace, reason);
        lastGuidanceHasAmapFallback = true;
        dispatchNativeEtaSnapshot(etaSnapshot, frame, trace, reason, false, true);
    }

    void publishManualFrame(String packageName, long generation,
            HudState state, String reason) {
        if (state == null || !routeActive || !matches(packageName, generation)) return;
        // Recorded frames have their own clock; refresh/reconnect must never synthesize a packet.
        if (state.hudCheck != null && state.hudCheck.isDenzaOem()) return;
        if (state.hudCheck != null && !hudCheckProfileActive) {
            hudCheckManeuverCompatibilityProfile = ManeuverCompatibilityProfile.normalize(
                    HudPrefs.maneuverCompatibilityProfile(context));
            hudCheckProfileActive = true;
            lastManeuverMappingLogKey = "";
            log("tbt_maneuver_profile profile="
                    + compatibilityProfileName(hudCheckManeuverCompatibilityProfile)
                    + " owner=" + ownerPackage + " generation=" + ownerGeneration
                    + " reason=hud-check-start");
        } else if (state.hudCheck == null) {
            hudCheckProfileActive = false;
        }
        latestHudCheck = state.hudCheck;
        latestManualState = state;
        if (state.hudCheck != null) {
            int lightIndex = state.hudCheck.isLiveCheck()
                    ? state.hudCheck.trafficLightIndex : -1;
            publishHudCheckLight(lightIndex, reason, false);
        }
        ManualMapping mapping = manualMappingForTest(
                state.turnBitmapId, state.maneuverId);
        Trace trace = trace(packageName, generation, reason, null, state);
        int distance = Math.max(0, state.distanceToIntersection);
        String road = safe(state.roadName);
        logManeuverMapping(trace);
        boolean publishBroadcast = (state.hudCheck != null && state.hudCheck.isLiveCheck())
                || mapping.amapSupported
                || trace.compatibilityProfile == ManeuverCompatibilityProfile.BAIDU;
        lastGuidanceHasAmapFallback = publishBroadcast;
        sendInstrumentGuidance(
                trace.nativeId, distance, road, trace.lanes, trace,
                instrumentNavigationFieldsAllowed(trace), true);
        if (publishBroadcast) {
            sendAmapFrame(trace.amapIcon, trace.roundaboutExit,
                    distance, road, DirectTbtFrame.TravelMetrics.unavailable(), trace, true);
        } else {
            if (state.hudCheck != null) {
                hudCheckAmapResult = -2;
                hudCheckAmapReason = "no-exact-mapping";
                recordHudCheck(trace, "AMap", HUD_CHECK_SKIPPED, hudCheckAmapReason);
            }
            record(trace, "amap_broadcast", "skip", "no_exact_mapping",
                    null, 0, 0L, "");
        }
        if (state.hudCheck != null && hudCheckLightIndex >= 0) {
            recordHudCheck(trace, "Instrument-light", hudCheckLightResult, hudCheckLightReason);
        }
    }

    void recordDeferredLifecycle(String packageName, long generation,
            String operation, String reason) {
        Trace trace = trace(packageName, generation, reason, null, null);
        record(trace, "arbitration", operation, "manual_owner",
                null, 0, 0L, "");
    }

    void publishDenzaOemFrame(String packageName, long generation, HudCheckState check,
            DenzaOemRecording.Frame frame, String reason, Runnable completion) {
        if (check == null || !check.isDenzaOem() || frame == null
                || !routeActive || !matches(packageName, generation)) {
            if (completion != null) completion.run();
            return;
        }
        latestHudCheck = check;
        HudState state = new HudState();
        state.hudCheck = check;
        state.maneuverId = frame.nativeManeuver;
        state.turnBitmapId = frame.amapManeuver;
        state.distanceToIntersection = frame.distanceMeters;
        state.roadName = frame.street;
        latestManualState = state;
        ManeuverCompatibilityProfile.Mapping mapping = new ManeuverCompatibilityProfile.Mapping(
                frame.amapBroadcastManeuver, 0, frame.nativeManeuver,
                frame.amapBroadcastManeuver, 0, true);
        Trace trace = new Trace("manual", packageName, generation,
                "tbt-" + transactionSequence.incrementAndGet(), reason,
                frame.nativeManeuver, frame.amapManeuver, frame.amapBroadcastManeuver, 0,
                frame.distanceMeters, frame.street, DirectTbtFrame.TravelMetrics.unavailable(),
                DirectTbtFrame.TravelMetrics.unavailable(), LanePayload.EMPTY,
                ManeuverCompatibilityProfile.AMAP, mapping);
        trace.routeToken = routeToken;
        trace.hudCheck = check;
        lastGuidanceHasAmapFallback = check.usesAmap();
        if (check.usesAmap()) sendAmapFrame(frame.amapBroadcastManeuver, 0,
                frame.distanceMeters, frame.street, DirectTbtFrame.TravelMetrics.unavailable(),
                trace, false);
        // Keep the source recording's semantics independent of the user's live compatibility profile.
        sendInstrumentGuidance(frame.nativeManeuver, frame.distanceMeters, frame.street,
                LanePayload.EMPTY, trace, instrumentNavigationFieldsAllowed(trace), false, completion);
    }

    private boolean restartDenzaAfterRecovery(String reason) {
        if (!MANUAL_OWNER.equals(ownerPackage) || hudCheckOutput == null
                || !hudCheckOutput.isDenzaOem()) return false;
        log("hud_check oem recovery_restart reason=" + safe(reason));
        sendStatus(STATUS_ACTIVE, trace(ownerPackage, ownerGeneration,
                "denza-recovery:" + safe(reason), null, latestManualState));
        if (hudCheckRecoveryListener != null) hudCheckRecoveryListener.run();
        return true;
    }

    private void recordClusterDebugResult(InstrumentProxyManager.Result result, Trace trace,
            int status, int icon, int distance, String road) {
        recordInstrumentResult(result, trace, status, icon, distance, road);
        if (trace == null || !isCurrentRoute(trace.owner, trace.generation, trace.routeToken)) return;
        int outcome = successfulCheckResult(result) ? 1 : -1;
        String reason = outcome > 0 ? "dispatch-only;receipt-unconfirmed"
                : result == null ? "no-result" : !result.error.isEmpty()
                        ? result.error : checkResultReason(result);
        recordHudCheck(trace, "ClusterDebug", outcome, reason);
        if (hudCheckClusterResult != outcome) {
            hudCheckClusterResult = outcome;
            MainActivity.publishSharedUiStateChange();
        }
    }

    void recordDeferredFrame(String packageName, long generation,
            DirectTbtFrame frame, String reason) {
        if (frame == null) return;
        Trace trace = trace(packageName, generation, reason, frame, null);
        record(trace, "arbitration", "cache", "manual_owner",
                null, 0, 0L, "");
    }

    void endRoute(String packageName, long generation, String reason) {
        endRoute(packageName, generation, reason, true);
    }

    void endManualRoute(String packageName, long generation, String reason) {
        endRoute(packageName, generation, reason, false);
    }

    void endManualRoute(String packageName, long generation, String reason,
            Runnable completion) {
        endRoute(packageName, generation, reason, false, completion);
    }

    private void endRoute(String packageName, long generation,
            String reason, boolean emitIdle) {
        endRoute(packageName, generation, reason, emitIdle, null);
    }

    private void endRoute(String packageName, long generation,
            String reason, boolean emitIdle, Runnable completion) {
        if (!routeActive || !matches(packageName, generation)) {
            if (completion != null) completion.run();
            return;
        }
        stopStatusWatch("route-end");
        if (MANUAL_OWNER.equals(ownerPackage)) publishHudCheckLight(-1, reason, true);
        String endedOwner = ownerPackage;
        long endedGeneration = ownerGeneration;
        Trace trace = trace(endedOwner, endedGeneration, reason, null, null);
        invalidateAmapSession("route-end:" + safe(reason));
        if (completion == null) instrument.fenceNavigationOutput(() -> { });
        ++routeToken;
        resetNativeEtaState("route-end:" + safe(reason));
        handoffPendingInstrumentRecovery = false;
        lastGuidanceHasAmapFallback = false;
        if (completion == null) {
            sendTerminalGuidanceClear(trace);
            sendAmapTerminal(trace);
        } else {
            boolean includeFields = HudCheckChannelPolicy.isolated(trace.hudCheck)
                    ? trace.hudCheck.usesInstrument()
                    : NativeEtaTransportPolicy.includesInstrumentNavigationFields(amapEndpoint);
            instrument.fenceNavigationOutput(() -> ownerHandler.post(() -> {
                sendAmapTerminal(trace);
                sendTerminalGuidanceClear(trace, includeFields, completion);
            }));
        }
        if (emitIdle) sendStatus(STATUS_IDLE, trace);
        record(trace, "lifecycle", emitIdle ? "end_idle" : "end",
                "navigation", null, 0, 0L, "");
        log("tbt_route_end owner=" + ownerPackage + " generation=" + ownerGeneration
                + " reason=" + safe(reason));
        routeActive = false;
        ownerPackage = "";
        ownerGeneration = Long.MIN_VALUE;
        ownerHasHudPriority = false;
        DashboardModeController.get(context).endRouteNeed("route-end:" + safe(reason));
        teardownEligible = true;
        teardownOwner = endedOwner;
        teardownGeneration = endedGeneration;
        teardownReason = safe(reason);
        teardownManeuverCompatibilityProfile = trace.compatibilityProfile;
        latestHudCheck = null;
        latestManualState = null;
        hudCheckProfileActive = false;
        hudCheckDiagnostics.reset();
        instrument.setOutputDemand(false, "route-end:" + safe(reason));
    }

    // One asynchronous HUD claim at a time. Frames can still feed TBT while it is pending.
    static final class HudPromotion {
        final String owner;
        final long generation;

        HudPromotion(String owner, long generation) {
            this.owner = owner;
            this.generation = generation;
        }
    }

    HudPromotion awaitHudClaim(String owner, long generation) {
        pendingPromotion = new HudPromotion(owner, generation);
        return pendingPromotion;
    }

    private boolean awaitingHudClaim(String owner, long generation) {
        HudPromotion pending = pendingPromotion;
        return pending != null && pending.generation == generation
                && pending.owner.equals(owner);
    }

    /** The navigator whose running route would switch the dashboard to TBT now, or empty. */
    String automaticTbtOwner() {
        String owner = ownerPackage;
        return routeActive && ownerHasHudPriority && !awaitingHudClaim(owner, ownerGeneration)
                && HudPrefs.isSwitchToTbtOnHudStartEnabled(context) ? owner : "";
    }

    boolean confirmHudClaim(HudPromotion claim) {
        if (pendingPromotion != claim) return false;
        pendingPromotion = null;
        return true;
    }

    // Revoke before asynchronous HUD clearing. TBT teardown/handoff keeps its original order.
    void releaseHudPriority(String owner, long generation, boolean retainTbt, String reason) {
        if (awaitingHudClaim(owner, generation)) pendingPromotion = null;
        if (!routeActive || !matches(owner, generation) || !ownerHasHudPriority) return;
        ownerHasHudPriority = false;
        DashboardModeController.get(context).endRouteNeed("hud-released:" + safe(reason));
        resetStreetGate();
        stopStatusWatch(reason);
        if (!retainTbt) hasInstrumentStatus = false;
    }

    void updateOwnerHudPriority(String packageName, long generation, boolean hasHudPriority) {
        updateOwnerHudPriority(packageName, generation, hasHudPriority, false);
    }

    void updateOwnerHudPriority(String packageName, long generation,
            boolean hasHudPriority, boolean switchDashboard) {
        if (matches(packageName, generation)) {
            if (hasHudPriority && awaitingHudClaim(packageName, generation)) return;
            boolean gainedHudPriority = changeHudPriority(hasHudPriority, false);
            if (switchDashboard && gainedHudPriority) {
                dispatchDashboard(ownerPackage, ownerGeneration,
                        trace(ownerPackage, ownerGeneration,
                                "hud-priority-gained", null, null), null);
            }
        }
    }

    private boolean changeHudPriority(boolean priority, boolean newGeneration) {
        boolean gained = priority && !ownerHasHudPriority;
        if (ownerHasHudPriority && !priority) {
            resetStreetGate();
            DashboardModeController.get(context).endRouteNeed("hud-priority-lost");
        }
        ownerHasHudPriority = priority;
        if (newGeneration || !priority) {
            stopStatusWatch(newGeneration ? "generation-changed" : "hud-off");
        } else if (gained && routeActive && isDirectOwner(ownerPackage)
                && !hudCheckTransitionPending) {
            // A retained observer can be promoted either through beginRoute or a live frame.
            // Restoring Instrument state is independent of the optional dashboard switch.
            sendStatus(STATUS_ACTIVE, trace(ownerPackage, ownerGeneration,
                    "hud-priority-gained", null, null));
        }
        return gained;
    }

    static boolean shouldClearGuidanceForGenerationReplacementForTest(
            boolean active, String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        return active
                && safe(currentOwner).equals(safe(incomingOwner))
                && incomingGeneration > currentGeneration;
    }

    static boolean shouldIgnoreOwnerGenerationForTest(
            boolean active, String currentOwner, long currentGeneration,
            String incomingOwner, long incomingGeneration) {
        return active
                && safe(currentOwner).equals(safe(incomingOwner))
                && incomingGeneration < currentGeneration;
    }

    void sendTeardownStatus() {
        sendTeardownStatus(null);
    }

    void sendTeardownStatus(Runnable completion) {
        if (!teardownEligible || routeActive) {
            if (completion != null) completion.run();
            return;
        }
        Trace trace = trace(teardownOwner, teardownGeneration,
                teardownReason.isEmpty() ? "teardown" : teardownReason, null, null);
        sendStatus(STATUS_TEARDOWN, trace, completion);
        record(trace, "lifecycle", "teardown", "navigation", null, 0, 0L, "");
        teardownEligible = false;
        log("tbt_status=4");
    }

    boolean isRouteActive() {
        return routeActive;
    }

    String ownerPackage() {
        return ownerPackage;
    }

    long ownerGeneration() {
        return ownerGeneration;
    }

    static int instrumentManeuverForAmap(int amapManeuver) {
        switch (amapManeuver) {
            case 2: return 1;
            case 3: return 2;
            case 4: return 3;
            case 5: return 5;
            case 6: return 7;
            case 7: return 8;
            case 8: return 9;
            case 9: return 11;
            case 10: return 45;
            case 11: return 13;
            case 12: return 24;
            case 13: return 46;
            case 14: return 47;
            case 15: return 48;
            case 16: return 49;
            case 17: return 14;
            case 18: return 23;
            case 19: return 10;
            case 20: return 12;
            case 21: return 15;
            case 22: return 18;
            case 23: return 20;
            case 24: return 22;
            case 25: return 16;
            case 26: return 17;
            case 27: return 19;
            case 28: return 21;
            default: return 0;
        }
    }

    /** Resolves the Instrument symbol from the final serialized AMap icon and exit. */
    static int instrumentManeuverForAmap(int amapIcon, int roundaboutExit) {
        if (roundaboutExit >= 1 && roundaboutExit <= 10) {
            if (amapIcon == 11) return 24 + roundaboutExit;
            if (amapIcon == 17) return 34 + roundaboutExit;
        }
        return instrumentManeuverForAmap(amapIcon);
    }

    static ManualMapping manualMappingForTest(int nativeId) {
        int instrumentId = Math.max(0, Math.min(99, nativeId));
        if (instrumentId == HudState.NATIVE_BLANK_ID) {
            return new ManualMapping(0, -1, 0, true);
        }
        if (instrumentId >= 25 && instrumentId <= 34) {
            return new ManualMapping(instrumentId, 11, instrumentId - 24, true);
        }
        if (instrumentId >= 35 && instrumentId <= 44) {
            return new ManualMapping(instrumentId, 17, instrumentId - 34, true);
        }
        int amap;
        switch (instrumentId) {
            case 1: amap = 2; break;
            case 2: amap = 3; break;
            case 3: amap = 4; break;
            case 5: amap = 5; break;
            case 7: amap = 6; break;
            case 8: amap = 7; break;
            case 9: amap = 8; break;
            case 10: amap = 19; break;
            case 11: amap = 9; break;
            case 12: amap = 20; break;
            case 13: amap = 11; break;
            case 14: amap = 17; break;
            case 15: amap = 21; break;
            case 16: amap = 25; break;
            case 17: amap = 26; break;
            case 18: amap = 22; break;
            case 19: amap = 27; break;
            case 20: amap = 23; break;
            case 21: amap = 28; break;
            case 22: amap = 24; break;
            case 23: amap = 18; break;
            case 24: amap = 12; break;
            case 45: amap = 10; break;
            case 46: amap = 13; break;
            case 47: amap = 14; break;
            case 48: amap = 15; break;
            case 49: amap = 16; break;
            default: amap = 0; break;
        }
        return new ManualMapping(instrumentId, amap, 0, amap > 0);
    }

    static ManualMapping manualMappingForTest(int sourceId, int nativeId) {
        if (sourceId == 20 && nativeId == 11) {
            return new ManualMapping(12, 20, 0, true);
        }
        return manualMappingForTest(nativeId);
    }

    static boolean shouldDispatchDashboardForTest(
            boolean routeActive, String owner, long generation,
            String currentOwner, long currentGeneration, long token,
            long currentToken) {
        return routeActive
                && token == currentToken
                && safe(owner).equals(safe(currentOwner))
                && generation == currentGeneration;
    }

    static String roadTextForTest(DirectTbtFrame frame) {
        if (frame == null) return "";
        String road = preserveText(frame.getRoadText());
        if (!road.isEmpty()) return road;
        String cue = preserveText(frame.getCueText());
        return cue.isEmpty() ? " " : cue;
    }

    private boolean matches(String packageName, long generation) {
        return safe(packageName).equals(ownerPackage) && generation == ownerGeneration;
    }

    private boolean isCurrentRoute(String packageName, long generation, long token) {
        return shouldDispatchDashboardForTest(
                routeActive, packageName, generation,
                ownerPackage, ownerGeneration, token, routeToken);
    }

    private void dispatchDashboard(
            String owner, long generation, Trace trace, Runnable completion) {
        long currentRouteToken = routeToken;
        record(trace, "dashboard_layout", "request", "type=2",
                ints(2), 0, 0L, "");
        long startedAt = System.nanoTime();
        DashboardModeController.get(context).requestAutomaticTbt(owner,
                () -> isCurrentRoute(owner, generation, currentRouteToken),
                result -> {
                    try {
                        record(trace, "dashboard_layout", "dispatch", "type=2",
                                ints(2), result.isEmpty() ? 0 : -1, elapsedMs(startedAt), result);
                        log("tbt_dashboard operation=2 result=" + safe(result));
                    } finally {
                        if (completion != null) completion.run();
                    }
                });
    }

    private void sendStatus(int status, Trace trace) {
        sendStatus(status, trace, null);
    }

    private void sendStatus(int status, Trace trace, Runnable completion) {
        sendStatus(status, trace, completion, null);
    }

    private void sendStatus(int status, Trace trace, Runnable completion, StatusWatch recovery) {
        hasInstrumentStatus = true;
        lastInstrumentStatus = status;
        if (status == STATUS_ACTIVE && awaitingHudClaim(trace.owner, trace.generation)) {
            if (completion != null) completion.run();
            return;
        }
        HudCheckState selected = selectedCheck(trace);
        if (selected != null && selected.usesClusterDebug()) {
            instrument.sendClusterDebugStatus(status, result -> ownerHandler.post(() -> {
                recordClusterDebugResult(result, trace, status, 0, -1, "");
                if (completion != null) completion.run();
            }));
            return;
        }
        if (!HudCheckChannelPolicy.usesInstrument(selected)) {
            recordHudCheck(trace, "Instrument", HUD_CHECK_SKIPPED, "channel-excluded");
            if (completion != null) completion.run();
            return;
        }
        if (!instrumentNavigationFieldsAllowed(trace)) {
            record(trace, "instrument", "skip", "navigation_status", ints(status),
                    0, 0L, amapTransitionPending
                            ? "endpoint-transition" : "new-amap-selected");
            if (completion != null) completion.run();
            return;
        }
        boolean activatingHud = status == STATUS_ACTIVE && recovery == null
                && ownerHasHudPriority && isDirectOwner(trace.owner);
        BooleanSupplier admitted = recovery == null ? null : recovery::admitted;
        if (activatingHud) {
            long proxy = instrument.navigationStatusGeneration(false);
            if (proxy < 0) {
                // hasInstrumentStatus and lastInstrumentStatus are retained for the ready callback.
                log("nav_status deferred owner=" + trace.owner + " generation=" + trace.generation
                        + " reason=proxy-not-ready trigger=" + trace.reason);
                if (completion != null) completion.run();
                return;
            }
            stopStatusWatch("active-replay");
            activeStatusProxy = proxy;
            activeStatusTx = trace.transactionId;
            admitted = () -> trace.transactionId.equals(activeStatusTx)
                    && instrument.navigationStatusGeneration(false) == proxy;
            log("nav_status activate owner=" + trace.owner + " generation=" + trace.generation
                    + " proxy=" + proxy + " reason=" + trace.reason + " tx=" + trace.transactionId);
        }
        instrument.sendNavigationStatus(status, admitted,
                result -> ownerHandler.post(() -> {
                    recordInstrumentResult(result, trace, status, 0, -1, "");
                    if (activatingHud || recovery != null) recordStatusWrite(result, trace, recovery);
                    if (completion != null) completion.run();
                }));
        log("tbt_status=" + status);
        if (activatingHud) {
            // The first read runs behind the initial write on the serial Proxy worker.
            startStatusWatch(trace.reason);
        }
    }

    void onStatusChecksAllowed(boolean allowed) {
        if (!allowed) stopStatusWatch("runtime-paused");
        else startStatusWatch("runtime-resumed");
    }

    private void startStatusWatch(String reason) {
        if (statusWatch != null || !routeActive || !ownerHasHudPriority
                || !isDirectOwner(ownerPackage) || hudCheckTransitionPending
                || !instrumentNavigationFieldsAllowed() || ShanghaiOutputGate.isSuspended()
                || !HudRuntimeService.navigationStatusChecksAllowed()) return;
        long proxy = instrument.navigationStatusGeneration(true);
        if (proxy < 0) {
            log("nav_status skip owner=" + ownerPackage + " generation=" + ownerGeneration
                    + " reason=reader-unavailable trigger=" + reason);
            return;
        }
        StatusWatch next = new StatusWatch(proxy);
        statusWatch = next;
        log(next.label + "start reason=" + reason);
        ownerHandler.post(next);
    }

    private void stopStatusWatch(String reason) {
        activeStatusTx = null;
        activeStatusProxy = -1L;
        stopStatusSamples(reason);
    }

    private void stopStatusSamples(String reason) {
        StatusWatch old = statusWatch;
        if (old == null) return;
        statusWatch = null;
        ownerHandler.removeCallbacks(old);
        log(old.label + "stop reason=" + reason + " reads=" + old.reads
                + " last=" + old.samples.previous + " repeatedErrors=" + old.repeatedErrors);
    }

    // Only observations advance the edge detector. An accepted write is not a readback.
    static final class StatusSamples {
        private Integer previous;

        boolean observe(int value) {
            boolean restore = previous != null && previous == STATUS_ACTIVE && value == STATUS_IDLE;
            previous = value;
            return restore;
        }
    }

    private final class StatusWatch implements Runnable {
        final String owner = ownerPackage;
        final long generation = ownerGeneration;
        final long token = routeToken;
        final long proxy;
        final String label;
        final StatusSamples samples = new StatusSamples();
        int reads;
        String lastError = "";
        int repeatedErrors;
        String pendingReadback = "";

        StatusWatch(long proxy) {
            this.proxy = proxy;
            label = "nav_status owner=" + owner + " generation=" + generation
                    + " proxy=" + proxy + " ";
        }

        // Also checked on the Proxy worker immediately before IPC. The watch reference
        // is revoked on demotion, endpoint changes, handoff and route termination.
        boolean admitted() {
            return statusWatch == this && isCurrentRoute(owner, generation, token)
                    && HudRuntimeService.navigationStatusChecksAllowed()
                    && !ShanghaiOutputGate.isSuspended()
                    && instrument.navigationStatusGeneration(true) == proxy;
        }

        @Override public void run() {
            if (!admitted()) {
                if (statusWatch == this) stopStatusWatch("output-unavailable");
                return;
            }
            long started = SystemClock.uptimeMillis();
            instrument.readNavigationStatus(proxy, this::admitted,
                    result -> ownerHandler.post(() -> accept(result, started)));
        }

        private void accept(InstrumentProxyManager.Result result, long started) {
            long now = SystemClock.uptimeMillis();
            boolean current = admitted();
            Integer value = result.navigationStatus;
            String error = !current ? "superseded read " + result.error
                    : result.intentionallySkipped ? "skipped " + result.skipReason
                    : !result.error.isEmpty() ? result.error
                    : value == null ? "missing navigation_status" : "";
            String detail = "proxy=" + proxy + " previous=" + samples.previous
                    + " value=" + value + " after=" + pendingReadback;
            TbtTxLog.record(context, TbtTxLog.Entry.builder()
                    .source(sourceForOwner(owner)).owner(owner).generation(generation)
                    .transactionId("tbt-" + transactionSequence.incrementAndGet())
                    .reason("sample=" + (reads + 1) + " " + detail).plane("instrument").operation("read")
                    .target(Integer.toString(FID_NAV_STATUS))
                    .result(error.isEmpty() ? 0 : -1).durationMs(now - started).error(error));
            if (!current) {
                if (statusWatch == this) stopStatusWatch("superseded-read");
                return;
            }
            reads++;
            if (!error.isEmpty()) {
                if (error.equals(lastError)) repeatedErrors++;
                else {
                    log(label + "read_failed " + detail + " repeatedErrors=" + repeatedErrors
                            + " error=" + error);
                    lastError = error;
                    repeatedErrors = 0;
                }
            } else {
                if (!lastError.isEmpty()) {
                    log(label + "read_resumed repeatedErrors=" + repeatedErrors);
                    repeatedErrors = 0;
                    lastError = "";
                }
                if (!value.equals(samples.previous) || !pendingReadback.isEmpty()) {
                    log(label + "read " + detail);
                }
                pendingReadback = "";
                if (samples.observe(value)) {
                    Trace trace = trace(owner, generation, "status-recovery", null, null);
                    pendingReadback = trace.transactionId;
                    log(label + "restore tx=" + pendingReadback + " transition=2->1 requested=2");
                    sendStatus(STATUS_ACTIVE, trace, null, this);
                }
            }
            // Never overlap reads or enqueue catch-up ticks after a slow call.
            long due = started + 3_000L;
            ownerHandler.postAtTime(this, due > now ? due : now + 3_000L);
        }
    }

    private void recordStatusWrite(InstrumentProxyManager.Result result, Trace trace, StatusWatch recovery) {
        String label = recovery != null ? recovery.label + "restore_result"
                : "nav_status activate_result owner=" + trace.owner + " generation=" + trace.generation
                        + " reason=" + trace.reason;
        StringBuilder outcome = new StringBuilder(label).append(" tx=").append(trace.transactionId);
        if (result.intentionallySkipped) outcome.append(" skip=").append(result.skipReason);
        if (!result.error.isEmpty()) outcome.append(" error=").append(result.error);
        for (InstrumentProxyContract.Operation op : result.operations) {
            outcome.append(' ').append(op.name).append('=').append(op.result);
            if (!op.error.isEmpty()) outcome.append(" error=").append(op.error);
            if (op.recoveredByFallback) outcome.append(" recoveredBySdk=true");
        }
        log(outcome.toString());
    }

    private void sendInstrumentFrame(Trace trace) {
        logManeuverMapping(trace);
        sendInstrumentGuidance(
                trace.nativeId, Math.max(0, trace.distanceMeters), trace.road, trace.lanes, trace,
                instrumentNavigationFieldsAllowed(), true);
    }

    private void sendTerminalGuidanceClear(Trace trace) {
        HudCheckState selected = selectedCheck(trace);
        sendTerminalGuidanceClear(trace,
                HudCheckChannelPolicy.isolated(selected) ? selected.usesInstrument()
                        : NativeEtaTransportPolicy.includesInstrumentNavigationFields(amapEndpoint));
    }

    private void sendTerminalGuidanceClear(Trace trace,
            boolean includeNavigationFields) {
        sendTerminalGuidanceClear(trace, includeNavigationFields, null);
    }

    private void sendTerminalGuidanceClear(Trace trace,
            boolean includeNavigationFields, Runnable completion) {
        HudCheckState selected = selectedCheck(trace);
        if (selected != null && selected.usesClusterDebug()) {
            instrument.sendClusterDebugTerminalGuidanceClear(result -> ownerHandler.post(() -> {
                recordClusterDebugResult(result, trace, 0, 0, -1, "");
                if (completion != null) completion.run();
            }));
            return;
        }
        if (!HudCheckChannelPolicy.usesInstrument(selected)) {
            if (completion != null) completion.run();
            return;
        }
        handoffPendingInstrumentRecovery = false;
        hasInstrumentGuidance = true;
        lastInstrumentIcon = 0;
        lastInstrumentDistance = -1;
        lastInstrumentRoad = "";
        lastInstrumentLaneDirections = new int[0];
        lastInstrumentLaneRecommendations = new int[0];
        lastInstrumentCompatibilityProfile = trace.compatibilityProfile;
        lastInstrumentNavigationFieldsIncluded = includeNavigationFields;
        instrument.sendTerminalGuidanceClear(
                trace.compatibilityProfile, includeNavigationFields,
                result -> ownerHandler.post(() -> {
                    recordInstrumentResult(result, trace, 0, 0, -1, "");
                    if (completion != null) completion.run();
                }));
    }

    private void sendInstrumentGuidance(
            int icon, int distance, String road, LanePayload lanes,
            Trace trace, boolean includeNavigationFields, boolean deduplicate) {
        sendInstrumentGuidance(icon, distance, road, lanes, trace,
                includeNavigationFields, deduplicate, null);
    }

    private void sendInstrumentGuidance(
            int icon, int distance, String road, LanePayload lanes,
            Trace trace, boolean includeNavigationFields, boolean deduplicate,
            Runnable completion) {
        HudCheckState selected = selectedCheck(trace);
        if (selected != null && selected.usesClusterDebug()) {
            instrument.sendClusterDebugGuidance(icon, distance, road,
                    result -> ownerHandler.post(() -> {
                        recordClusterDebugResult(result, trace, 0, icon, distance, road);
                        if (completion != null) completion.run();
                    }));
            return;
        }
        if (!HudCheckChannelPolicy.usesInstrument(selected)) {
            recordHudCheck(trace, "Instrument", HUD_CHECK_SKIPPED, "channel-excluded");
            if (completion != null) completion.run();
            return;
        }
        hasInstrumentGuidance = true;
        boolean extendedBaiduIcon = trace != null
                && trace.compatibilityProfile == ManeuverCompatibilityProfile.BAIDU
                && ManeuverCompatibilityProfile.isBaiduInstrumentIcon(icon);
        int nextIcon = extendedBaiduIcon ? icon : Math.max(0, Math.min(49, icon));
        int nextDistance = Math.max(-1, Math.min(2_000_000, distance));
        int nextProfile = trace == null ? ManeuverCompatibilityProfile.AMAP
                : trace.compatibilityProfile;
        String normalizedRoad = preserveText(road);
        String nextRoad = normalizedRoad.length() <= 512
                ? normalizedRoad : normalizedRoad.substring(0, 512);
        LanePayload nextLanes = lanes == null ? LanePayload.EMPTY : lanes;
        boolean sameGuidance = lastInstrumentCompatibilityProfile == nextProfile
                && lastInstrumentIcon == nextIcon
                && lastInstrumentDistance == nextDistance
                && lastInstrumentRoad.equals(nextRoad)
                && lastInstrumentNavigationFieldsIncluded == includeNavigationFields
                && Arrays.equals(lastInstrumentLaneDirections, nextLanes.directions)
                && Arrays.equals(lastInstrumentLaneRecommendations,
                        nextLanes.recommendations);
        if (deduplicate && hasLastInstrumentSemantic && sameGuidance) {
            record(trace, "instrument", "dedup", "guidance", guidanceBytes(
                    lastInstrumentIcon, lastInstrumentDistance, lastInstrumentRoad,
                    nextLanes), 0, 0L, "");
            recordHudCheck(trace, "Instrument", hudCheckInstrumentResult, hudCheckInstrumentReason);
            if (completion != null) completion.run();
            return;
        }
        lastInstrumentIcon = nextIcon;
        lastInstrumentDistance = nextDistance;
        lastInstrumentRoad = nextRoad;
        lastInstrumentLaneDirections = nextLanes.directions.clone();
        lastInstrumentLaneRecommendations = nextLanes.recommendations.clone();
        lastInstrumentCompatibilityProfile = nextProfile;
        lastInstrumentNavigationFieldsIncluded = includeNavigationFields;
        int sentIcon = lastInstrumentIcon;
        int sentDistance = lastInstrumentDistance;
        String sentRoad = lastInstrumentRoad;
        int[] sentLaneDirections = lastInstrumentLaneDirections.clone();
        int[] sentLaneRecommendations = lastInstrumentLaneRecommendations.clone();
        if (trace.hudCheck != null && !sameGuidance) {
            hudCheckInstrumentResult = includeNavigationFields ? 0 : HUD_CHECK_SKIPPED;
            hudCheckInstrumentReason = includeNavigationFields
                    ? "pending" : "navigation-fields-skipped";
            recordHudCheck(trace, "Instrument", hudCheckInstrumentResult,
                    hudCheckInstrumentReason);
        }
        if (!includeNavigationFields) {
            record(trace, "instrument", "skip", "navigation_guidance",
                    guidanceBytes(sentIcon, sentDistance, sentRoad, nextLanes),
                    0, 0L, amapTransitionPending
                            ? "endpoint-transition;lanes-preserved"
                            : "new-amap-selected;lanes-preserved");
        }
        instrument.sendGuidance(
                nextProfile, sentIcon, sentDistance, sentRoad,
                sentLaneDirections, sentLaneRecommendations, includeNavigationFields,
                result -> ownerHandler.post(() -> {
                    recordInstrumentGuidanceResult(result, trace, sentIcon, sentDistance, sentRoad,
                            sentLaneDirections, sentLaneRecommendations, includeNavigationFields);
                    if (completion != null) completion.run();
                }));
        hasLastInstrumentSemantic = true;
    }

    private boolean instrumentNavigationFieldsAllowed() {
        return !amapTransitionPending
                && NativeEtaTransportPolicy.includesInstrumentNavigationFields(amapEndpoint);
    }

    boolean permitsLiveManeuverLight() {
        return !hudCheckTransitionPending && hudCheckOutput == null;
    }

    void refreshNativeEta() {
        if (hudCheckTransitionPending) return;
        DirectTbtFrame frame = latestNativeEtaFrame;
        resetNativeEtaCaches("preference-change");
        lastNativeEtaSemanticKey = "";
        hasLastAmapSemantic = false;
        if (!routeActive || frame == null) {
            lastNativeEtaSemanticKey = "";
            return;
        }
        Trace trace = directTrace(frame, "native-eta-preference-change");
        if (trace.hudOptions != null) sendInstrumentFrame(trace);
        NativeEtaSnapshot snapshot = updateNativeEta(
                frame, trace, "preference-change");
        dispatchNativeEtaSnapshot(snapshot, frame, trace,
                "preference-change", false, true);
    }

    void onPackageChanged(String packageName) {
        if (hudCheckTransitionPending) return;
        if (!NativeEtaTransportPolicy.isAmapPackageName(packageName)) return;
        boolean selectedPackageChanged = packageName.equals(
                NativeEtaTransportPolicy.packageNameFor(amapEndpoint));
        if (!resolveAmapReceiver(
                "package-change:" + packageName, true, selectedPackageChanged)) return;
        if (!routeActive) return;
        if (selectedPackageChanged) resetAmapPolicyCaches("package-change:" + packageName);
        replayCurrentRouteState("package-change:" + packageName);
    }

    private NativeEtaSnapshot updateNativeEta(
            DirectTbtFrame frame, Trace trace, String reason) {
        if (frame == null) return null;
        DirectTbtPayload.Options options = trace.hudOptions != null
                ? trace.hudOptions : DirectTbtPayload.Options.from(context);
        nativeEtaOutputMode = options.etaOutputMode;
        latestNativeEtaFrame = frame;
        latestNativeEtaTrace = trace;
        if (options.etaOutputMode != HudPrefs.ETA_OUTPUT_NATIVE) {
            if (latestNativeEta != null || nativeEtaTickScheduled
                    || !lastNativeEtaSemanticKey.isEmpty()) {
                clearNativeEta("mode-disabled");
                latestNativeEtaFrame = frame;
                latestNativeEtaTrace = trace;
            }
            return null;
        }
        long nowWallMs = System.currentTimeMillis();
        NativeEtaData data = NativeEtaData.from(frame, options, nowWallMs);
        NativeEtaFormatter.Formatted formatted = NativeEtaFormatter.format(data,
                nowWallMs, TimeZone.getDefault(), options.nativeEta24Hour,
                java.util.Locale.getDefault());
        NativeEtaTransportPolicy.Writer writer = NativeEtaTransportPolicy.writerFor(
                options.etaOutputMode, amapEndpoint);
        String semanticKey = nativeEtaSemanticKey(
                options, data, formatted, writer, amapEndpoint);
        boolean semanticChanged = !semanticKey.equals(lastNativeEtaSemanticKey);
        if (semanticChanged) nativeEtaAdmissionRevision.incrementAndGet();
        NativeEtaSnapshot snapshot = new NativeEtaSnapshot(
                frame, trace, options, data, formatted, writer, semanticKey,
                nowWallMs, semanticChanged);
        latestNativeEtaFrame = frame;
        latestNativeEtaTrace = trace;
        latestNativeEta = snapshot;
        lastNativeEtaSemanticKey = semanticKey;
        ensureNativeEtaTick();
        if (semanticChanged) logNativeEtaSelection(snapshot, reason);
        return snapshot;
    }

    private void dispatchNativeEtaSnapshot(NativeEtaSnapshot snapshot,
            DirectTbtFrame frame, Trace trace, String reason,
            boolean periodic, boolean publishAmapGuidance) {
        if (!routeActive || frame == null || trace == null) return;
        if (amapTransitionPending) return;
        NativeEtaTransportPolicy.Writer writer = snapshot == null
                ? NativeEtaTransportPolicy.Writer.NONE : snapshot.writer;
        if (publishAmapGuidance
                || (periodic && writer == NativeEtaTransportPolicy.Writer.AMAP)) {
            sendAmapFrame(frame, trace, snapshot, !periodic);
        }
        if (snapshot == null) return;
        if (snapshot.writer == NativeEtaTransportPolicy.Writer.INSTRUMENT) {
            sendNativeEtaInstrument(snapshot, reason, periodic);
        } else if (snapshot.writer == NativeEtaTransportPolicy.Writer.UNRESOLVED
                && snapshot.semanticChanged) {
            log("native_eta mode=" + snapshot.options.etaOutputMode
                    + " writer=unresolved reason=" + safe(reason)
                    + " receiver=" + amapReceiverReason);
        }
    }

    private void sendNativeEtaInstrument(
            NativeEtaSnapshot snapshot, String reason, boolean periodic) {
        if (snapshot == null || snapshot.writer
                != NativeEtaTransportPolicy.Writer.INSTRUMENT) return;
        long nowElapsedMs = SystemClock.elapsedRealtime();
        int[] values = nativeEtaInstrumentValues(snapshot.formatted);
        int[] dispatchValues = new int[values.length];
        Arrays.fill(dispatchValues, -1);
        for (int index = 0; index < values.length; index++) {
            int value = values[index];
            if (value < 0) continue;
            int cacheKey = NATIVE_ETA_INSTRUMENT_FIDS[index];
            NativeEtaFieldCache cached = nativeEtaFieldCache.get(cacheKey);
            boolean eligible = NativeEtaTransportPolicy.shouldDispatchDirectValue(
                    cached != null, cached == null ? -1 : cached.value,
                    cached == null ? -1L : cached.lastSuccessElapsedMs,
                    value, nowElapsedMs);
            if (index == 9 && failedStatisticDayPeriod == value
                    && nowElapsedMs >= failedStatisticDayPeriodAtMs
                    && nowElapsedMs - failedStatisticDayPeriodAtMs
                    < DIRECT_ETA_RETRY_AFTER_FAILED_STATISTIC_MS) {
                continue;
            }
            if (eligible) dispatchValues[index] = value;
        }
        boolean hasValue = false;
        for (int value : dispatchValues) hasValue |= value >= 0;
        if (nativeEtaInFlight) {
            if (!snapshot.semanticKey.equals(activeNativeEtaSemanticKey)) {
                nativeEtaDispatchPending = true;
                nativeEtaPendingPeriodic |= periodic;
            }
            return;
        }
        if (!hasValue) return;

        nativeEtaInFlight = true;
        nativeEtaDispatchPending = false;
        nativeEtaPendingPeriodic = false;
        activeNativeEtaSemanticKey = snapshot.semanticKey;
        long routeRequestToken = routeToken;
        long dispatchId = ++nativeEtaDispatchSequence;
        activeNativeEtaDispatchSequence = dispatchId;
        long admissionRevision = nativeEtaAdmissionRevision.get();
        int[] sentValues = dispatchValues.clone();
        long startedAtMs = SystemClock.elapsedRealtime();
        instrument.sendNativeEta(sentValues, nativeEtaAdmissionRevision,
                admissionRevision, result -> ownerHandler.post(() -> {
            long finishedAtMs = SystemClock.elapsedRealtime();
            recordNativeEtaInstrumentResult(result, snapshot.trace,
                    sentValues, elapsedBetween(startedAtMs, finishedAtMs));
            if (dispatchId != activeNativeEtaDispatchSequence
                    || routeRequestToken != routeToken) return;
            nativeEtaInFlight = false;
            cacheSuccessfulNativeEtaFields(result, sentValues, finishedAtMs);
            rememberFailedStatisticDayPeriod(result, sentValues, finishedAtMs);
            if (!nativeEtaResultSucceeded(result)) {
                if (lastNativeEtaFailureLogAtMs == Long.MIN_VALUE
                        || finishedAtMs - lastNativeEtaFailureLogAtMs >= 3_500L) {
                    lastNativeEtaFailureLogAtMs = finishedAtMs;
                    log("native_eta mode=" + snapshot.options.etaOutputMode
                            + " writer=instrument reason=" + safe(reason)
                            + " result=" + nativeEtaResultReason(result)
                            + " values=" + nativeEtaValuesText(sentValues));
                }
            }
            if (nativeEtaDispatchPending && latestNativeEta != null) {
                boolean nextPeriodic = nativeEtaPendingPeriodic;
                nativeEtaDispatchPending = false;
                nativeEtaPendingPeriodic = false;
                sendNativeEtaInstrument(latestNativeEta,
                        nextPeriodic ? "periodic" : "semantic-change", nextPeriodic);
            }
        }));
        if (snapshot.semanticChanged || periodic) {
            record(snapshot.trace, "instrument_proxy", "dispatch", "native_eta",
                    nativeEtaInstrumentBytes(sentValues), 0, 0L,
                    "writer=instrument reason=" + safe(reason));
        }
    }

    private void recordNativeEtaInstrumentResult(
            InstrumentProxyManager.Result result, Trace trace,
            int[] values, long durationMs) {
        if (result == null || !result.available || result.operations.isEmpty()) {
            String error = result == null ? "no result"
                    : result.error.isEmpty() ? "proxy unavailable" : result.error;
            record(trace, "instrument_proxy", "invoke", "native_eta",
                    nativeEtaInstrumentBytes(values), -1, durationMs, error);
            return;
        }
        for (InstrumentProxyContract.Operation operation : result.operations) {
            String name = operation.name;
            int separator = name.indexOf(':');
            String plane = separator > 0 ? name.substring(0, separator) : "instrument_proxy";
            String target = separator > 0 ? name.substring(separator + 1) : name;
            int featureId = parseTargetInt(target, -1);
            int value = nativeEtaValueForOperation(name, values);
            byte[] arguments = featureId >= 0 && value >= 0
                    ? ints(featureId, value) : nativeEtaInstrumentBytes(values);
            record(trace, plane, plane.endsWith("fid") ? "set" : "invoke",
                    target, arguments, operation.result, operation.durationMs,
                    operation.error.isEmpty() ? result.error : operation.error);
        }
    }

    private void cacheSuccessfulNativeEtaFields(
            InstrumentProxyManager.Result result, int[] sentValues, long nowElapsedMs) {
        if (result == null || !result.available) return;
        for (InstrumentProxyContract.Operation operation : result.operations) {
            if (operation.result != 0 || !operation.error.isEmpty()) continue;
            int separator = operation.name.indexOf(':');
            if (separator <= 0) continue;
            String prefix = operation.name.substring(0, separator);
            String target = operation.name.substring(separator + 1);
            if ("instrument_fid".equals(prefix)) {
                int featureId = parseTargetInt(target, -1);
                int value = nativeEtaValueForFid(featureId, sentValues);
                if (value >= 0) nativeEtaFieldCache.put(featureId,
                        new NativeEtaFieldCache(value, nowElapsedMs));
            } else if ("statistic_eta_period".equals(prefix)) {
                int value = sentValues[9];
                if (value >= 0 && parseTargetInt(target, -1) >= 0) {
                    nativeEtaFieldCache.put(CACHE_KEY_STATISTIC_DAY_PERIOD,
                            new NativeEtaFieldCache(value, nowElapsedMs));
                    failedStatisticDayPeriod = -1;
                    failedStatisticDayPeriodAtMs = Long.MIN_VALUE;
                }
            }
        }
    }

    private void rememberFailedStatisticDayPeriod(
            InstrumentProxyManager.Result result, int[] sentValues, long nowElapsedMs) {
        if (sentValues.length <= 9 || sentValues[9] < 0
                || result == null || !result.available) return;
        for (InstrumentProxyContract.Operation operation : result.operations) {
            if (operation.name.startsWith("statistic_eta_period:")
                    && (operation.result != 0 || !operation.error.isEmpty())) {
                failedStatisticDayPeriod = sentValues[9];
                failedStatisticDayPeriodAtMs = nowElapsedMs;
                return;
            }
        }
    }

    private boolean nativeEtaResultSucceeded(InstrumentProxyManager.Result result) {
        if (result == null || !result.available || result.operations.isEmpty()) return false;
        boolean hasWrite = false;
        for (InstrumentProxyContract.Operation operation : result.operations) {
            if (operation.name.startsWith("instrument_fid:")
                    || operation.name.startsWith("statistic_eta_period:")) {
                hasWrite = true;
                if (operation.result != 0 || !operation.error.isEmpty()) return false;
            }
        }
        return hasWrite;
    }

    private String nativeEtaResultReason(InstrumentProxyManager.Result result) {
        if (result == null || !result.available) {
            return result == null ? "no-result" : safe(result.error);
        }
        for (InstrumentProxyContract.Operation operation : result.operations) {
            if (operation.result != 0 || !operation.error.isEmpty()) {
                return operation.name + ":" + (operation.error.isEmpty()
                        ? operation.result : operation.error);
            }
        }
        return safe(result.error);
    }

    private static int nativeEtaValueForOperation(String name, int[] values) {
        if (name != null && name.startsWith("statistic_eta_period:")) {
            return values != null && values.length > 9 ? values[9] : -1;
        }
        int separator = name == null ? -1 : name.indexOf(':');
        if (separator <= 0 || !"instrument_fid".equals(name.substring(0, separator))) {
            return -1;
        }
        return nativeEtaValueForFid(parseTargetInt(name.substring(separator + 1), -1), values);
    }

    private static int nativeEtaValueForFid(int featureId, int[] values) {
        if (values == null || values.length != NATIVE_ETA_INSTRUMENT_FIDS.length) return -1;
        for (int index = 0; index < NATIVE_ETA_INSTRUMENT_FIDS.length - 1; index++) {
            if (NATIVE_ETA_INSTRUMENT_FIDS[index] == featureId) return values[index];
        }
        return -1;
    }

    private static int[] nativeEtaInstrumentValues(NativeEtaFormatter.Formatted value) {
        return NativeEtaTransportPolicy.instrumentValues(value);
    }

    private static byte[] nativeEtaInstrumentBytes(int[] values) {
        int[] safeValues = values == null ? new int[0] : values;
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * safeValues.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int value : safeValues) buffer.putInt(value);
        return buffer.array();
    }

    private static byte[] nativeEtaAmapBytes(
            int distance, int seconds, String durationText, String arrivalText) {
        byte[] duration = preserveText(durationText).getBytes(StandardCharsets.UTF_8);
        byte[] arrival = preserveText(arrivalText).getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * 4
                        + duration.length + arrival.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        return buffer.putInt(distance).putInt(seconds)
                .putInt(duration.length).put(duration)
                .putInt(arrival.length).put(arrival).array();
    }

    private static byte[] appendBytes(byte[] left, byte[] right) {
        byte[] first = left == null ? new byte[0] : left;
        byte[] second = right == null ? new byte[0] : right;
        ByteBuffer buffer = ByteBuffer.allocate(first.length + second.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        return buffer.put(first).put(second).array();
    }

    private static String amapString(String value) {
        return value == null ? "-1" : value;
    }

    private static long elapsedBetween(long startMs, long finishMs) {
        return finishMs >= startMs ? finishMs - startMs : 0L;
    }

    private static int parseTargetInt(String value, int fallback) {
        try { return Integer.parseInt(value); }
        catch (RuntimeException ignored) { return fallback; }
    }

    private static String nativeEtaValuesText(int[] values) {
        if (values == null) return "";
        return "days=" + values[0] + " hours=" + values[1]
                + " minutes=" + values[2] + " under30=" + values[3]
                + " distanceM=" + values[4] + " arrivalDay=" + values[5]
                + " arrivalHour=" + values[6] + " arrivalMinute=" + values[7]
                + " arrivalSecond=" + values[8] + " dayPeriod=" + values[9];
    }

    private static String nativeEtaSemanticKey(
            DirectTbtPayload.Options options, NativeEtaData data,
            NativeEtaFormatter.Formatted formatted,
            NativeEtaTransportPolicy.Writer writer,
            NativeEtaTransportPolicy.Endpoint endpoint) {
        return options.etaOutputMode + "|" + options.routeMetricsMode + "|"
                + options.wholeRouteMetrics + "|" + options.showEta + "|"
                + options.showRemainingTime + "|" + options.showRemainingDistance + "|"
                + options.nativeEta24Hour + "|" + java.util.Locale.getDefault() + "|"
                + endpoint + "|" + writer + "|" + data.remainingSeconds + "|"
                + data.remainingMeters + "|"
                + formatted.arrivalClock + "|" + formatted.arrivalQualifier + "|"
                + formatted.routeRemainTimeAuto + "|" + formatted.etaText + "|"
                + formatted.durationDays + "|" + formatted.durationHours + "|"
                + formatted.durationMinutes + "|" + formatted.remainingUnder30 + "|"
                + formatted.distanceMeters + "|" + formatted.arrivalDay + "|"
                + formatted.arrivalHour + "|" + formatted.arrivalMinute + "|"
                + formatted.arrivalSecond + "|" + formatted.dayPeriod;
    }

    private void logNativeEtaSelection(NativeEtaSnapshot snapshot, String reason) {
        log("native_eta mode=" + snapshot.options.etaOutputMode
                + " writer=" + snapshot.writer
                + " scope=" + snapshot.options.routeMetricsMode
                + " preferWhole=" + snapshot.options.wholeRouteMetrics
                + " showEta=" + snapshot.options.showEta
                + " showTime=" + snapshot.options.showRemainingTime
                + " showDistance=" + snapshot.options.showRemainingDistance
                + " reason=" + safe(reason)
                + " endpoint=" + amapEndpoint
                + " package=" + NativeEtaTransportPolicy.packageNameFor(amapEndpoint)
                + " receiver=" + amapReceiverReason
                + " metrics=" + snapshot.data.diagnostics
                + " arrival=" + snapshot.formatted.arrivalClock
                + " qualifier=" + snapshot.formatted.arrivalQualifier
                + " duration=" + snapshot.formatted.routeRemainTimeAuto
                + " etaText=" + snapshot.formatted.etaText
                + " remainingSeconds=" + snapshot.data.remainingSeconds
                + " distanceMeters=" + snapshot.formatted.distanceMeters
                + " dayPeriod=" + snapshot.formatted.dayPeriod);
    }

    private void ensureNativeEtaTick() {
        if (nativeEtaTickScheduled || !routeActive || amapTransitionPending) return;
        nativeEtaTickScheduled = true;
        ownerHandler.postDelayed(nativeEtaTick, NATIVE_ETA_PERIOD_MS);
    }

    private void handleNativeEtaTick() {
        nativeEtaTickScheduled = false;
        if (!routeActive || latestNativeEtaFrame == null) return;
        DirectTbtFrame frame = latestNativeEtaFrame;
        Trace trace = directTrace(frame, "native-eta-periodic");
        NativeEtaSnapshot snapshot = updateNativeEta(
                frame, trace, "periodic");
        dispatchNativeEtaSnapshot(snapshot, frame, trace,
                "periodic", true, false);
    }

    private void resetNativeEtaCaches(String reason) {
        nativeEtaAdmissionRevision.incrementAndGet();
        nativeEtaFieldCache.clear();
        failedStatisticDayPeriod = -1;
        failedStatisticDayPeriodAtMs = Long.MIN_VALUE;
        nativeEtaDispatchSequence++;
        activeNativeEtaDispatchSequence = nativeEtaDispatchSequence;
        nativeEtaInFlight = false;
        nativeEtaDispatchPending = false;
        nativeEtaPendingPeriodic = false;
        activeNativeEtaSemanticKey = "";
        if (!safe(reason).isEmpty()) {
            log("native_eta cache_reset reason=" + safe(reason));
        }
    }

    private void resetNativeEtaState(String reason) {
        resetStreetGate();
        clearNativeEta(reason);
    }

    private void clearNativeEta(String reason) {
        ownerHandler.removeCallbacks(nativeEtaTick);
        nativeEtaTickScheduled = false;
        resetNativeEtaCaches(reason);
        latestNativeEtaFrame = null;
        latestNativeEtaTrace = null;
        latestNativeEta = null;
        lastNativeEtaSemanticKey = "";
    }

    private void invalidateAmapSession(String reason) {
        boolean wasPending = amapTransitionPending;
        ++amapSessionRevision;
        ++amapSelectionRevision;
        amapTransitionPending = false;
        amapSelectionDirty = false;
        if (wasPending) {
            log("amap_endpoint transition_cancel session=" + amapSessionRevision
                    + " reason=" + safe(reason) + " selected=" + amapEndpoint);
        }
    }

    private void resetAmapEndpointForFreshSession(String trigger) {
        amapEndpoint = NativeEtaTransportPolicy.Endpoint.UNKNOWN;
        amapEndpointReason = "fresh-session-unresolved";
        amapReceiverReason = "endpoint=UNKNOWN;fresh-session-unresolved";
        log("amap_endpoint session_reset selected=" + amapEndpoint
                + " reason=" + amapEndpointReason + " trigger=" + safe(trigger));
    }

    private boolean isCurrentAmapTransition(long selectionRevision,
            long sessionRevision, String sessionOwner, long sessionGeneration) {
        return amapTransitionPending
                && selectionRevision == amapSelectionRevision
                && sessionRevision == amapSessionRevision
                && routeActive && matches(sessionOwner, sessionGeneration);
    }

    private boolean resolveAmapReceiver(String trigger, boolean allowTransition,
            boolean forceRetirement) {
        AmapReceiverResolution probed = resolveAmapReceiver(context);
        NativeEtaTransportPolicy.Endpoint next = probed.endpoint;
        String reason = probed.reason;
        if (next == NativeEtaTransportPolicy.Endpoint.UNKNOWN
                && amapEndpoint != NativeEtaTransportPolicy.Endpoint.UNKNOWN) {
            next = amapEndpoint;
            reason = "query-unknown-retained:" + reason;
        }
        if (MANUAL_OWNER.equals(ownerPackage) && HudCheckChannelPolicy.isolated(hudCheckOutput)) {
            // Explicit diagnostics do not perform the automatic Instrument/AMap handoff.
            applyAmapEndpoint(next, reason, trigger);
            return true;
        }
        if (amapTransitionPending) {
            amapSelectionDirty = true;
            log("amap_endpoint refresh_deferred selected=" + amapEndpoint
                    + " probed=" + probed.endpoint + " reason=" + reason
                    + " trigger=" + safe(trigger));
            return false;
        }
        boolean changed = next != amapEndpoint;
        if (routeActive && allowTransition && (changed || forceRetirement)) {
            beginAmapEndpointTransition(next, reason, trigger);
            return false;
        }
        applyAmapEndpoint(next, reason, trigger);
        return true;
    }

    private void beginAmapEndpointTransition(
            NativeEtaTransportPolicy.Endpoint next, String reason, String trigger) {
        stopStatusWatch("endpoint-transition");
        amapTransitionPending = true;
        amapSelectionDirty = false;
        long revision = ++amapSelectionRevision;
        long sessionRevision = amapSessionRevision;
        String sessionOwner = ownerPackage;
        long sessionGeneration = ownerGeneration;
        ownerHandler.removeCallbacks(nativeEtaTick);
        nativeEtaTickScheduled = false;
        resetNativeEtaCaches("endpoint-transition-start:" + trigger);
        NativeEtaTransportPolicy.Endpoint previous = amapEndpoint;
        String previousPackage = NativeEtaTransportPolicy.packageNameFor(previous);
        boolean includePreviousNavigation =
                NativeEtaTransportPolicy.includesInstrumentNavigationFields(previous);
        Trace transition = trace(ownerPackage, ownerGeneration,
                "amap-endpoint-transition:" + trigger, latestNativeEtaFrame,
                latestManualState);
        log("amap_endpoint transition_start revision=" + revision
                + " from=" + previous + " to=" + next
                + " reason=" + safe(reason) + " trigger=" + safe(trigger));
        instrument.fenceNavigationOutput(() -> ownerHandler.post(() -> {
            if (!isCurrentAmapTransition(revision, sessionRevision,
                    sessionOwner, sessionGeneration)) return;
            if (!previousPackage.isEmpty()) {
                sendAmapTerminal(transition, previousPackage);
            }
            Runnable afterRetirement = () -> {
                if (!isCurrentAmapTransition(revision, sessionRevision,
                        sessionOwner, sessionGeneration)) return;
                amapTransitionPending = false;
                if (amapSelectionDirty) {
                    amapSelectionDirty = false;
                    if (!resolveAmapReceiver("transition-recheck", true, false)) return;
                } else {
                    applyAmapEndpoint(next, reason, "transition:" + trigger);
                }
                resetAmapPolicyCaches("endpoint-transition:" + trigger);
                replayCurrentRouteState("amap-policy-replay:" + trigger);
                log("amap_endpoint transition_complete revision=" + revision
                        + " selected=" + amapEndpoint + " package="
                        + NativeEtaTransportPolicy.packageNameFor(amapEndpoint)
                        + " reason=" + amapEndpointReason);
            };
            Runnable clearGuidance = () -> instrument.sendTerminalGuidanceClear(
                    transition.compatibilityProfile, includePreviousNavigation, result ->
                            ownerHandler.post(() -> {
                        if (!isCurrentAmapTransition(revision, sessionRevision,
                                sessionOwner, sessionGeneration)) return;
                        recordInstrumentResult(result, transition, 0, 0, -1, "");
                        log("amap_endpoint transition_guidance_clear revision=" + revision
                                + " outcome=" + checkResultReason(result));
                        afterRetirement.run();
                    }));
            if (includePreviousNavigation) {
                instrument.sendNavigationStatus(STATUS_IDLE, result -> ownerHandler.post(() -> {
                    if (!isCurrentAmapTransition(revision, sessionRevision,
                            sessionOwner, sessionGeneration)) return;
                    recordInstrumentResult(result, transition, STATUS_IDLE, 0, -1, "");
                    log("amap_endpoint transition_status_clear revision=" + revision
                            + " outcome=" + checkResultReason(result));
                    clearGuidance.run();
                }));
            } else {
                clearGuidance.run();
            }
        }));
    }

    private void resetAmapPolicyCaches(String reason) {
        resetNativeEtaCaches(reason);
        lastNativeEtaSemanticKey = "";
        resetGuidanceDedup();
        hasLastInstrumentSemantic = false;
        hasLastAmapSemantic = false;
    }

    void invalidateDirectReplay(String owner, String reason) {
        if (!routeActive || !isDirectOwner(owner) || !ownerPackage.equals(owner)) return;
        ++routeToken;
        directReplayBlocked = true;
        stopStatusWatch(reason);
        invalidateAmapSession(reason);
        dropReplacedGuidance(owner, reason);
        log("tbt_replay_invalidated owner=" + owner + " generation=" + ownerGeneration + " reason=" + reason);
    }

    // A current cluster route keeps its activation while its first frame replaces the lost Surface.
    void dropReplacedGuidance(String owner, String reason) {
        if (!routeActive || !isDirectOwner(owner) || !ownerPackage.equals(owner)) return;
        resetNativeEtaState(reason);
        resetGuidanceDedup();
        hasInstrumentGuidance = false;
        lastGuidanceHasAmapFallback = false;
    }

    private boolean canReplayRoute() {
        return routeActive && !ShanghaiOutputGate.isSuspended()
                && (!isDirectOwner(ownerPackage) || (!directReplayBlocked
                        && currentDirectSession.test(ownerPackage, ownerGeneration)));
    }

    private void replayCurrentRouteState(String reason) {
        if (hudCheckTransitionPending) return;
        if (!canReplayRoute() || amapTransitionPending) return;
        if (restartDenzaAfterRecovery(reason)) return;
        if (hasInstrumentStatus && (latestManualState != null || latestNativeEtaFrame != null)) {
            sendStatus(lastInstrumentStatus,
                    trace(ownerPackage, ownerGeneration, reason,
                            latestNativeEtaFrame, latestManualState));
        }
        if (MANUAL_OWNER.equals(ownerPackage) && latestManualState != null) {
            publishManualFrame(ownerPackage, ownerGeneration, latestManualState, reason);
        } else if (latestNativeEtaFrame != null) {
            publishFrame(ownerPackage, ownerGeneration, latestNativeEtaFrame, reason);
        } else {
            replayInstrumentStateSelected();
        }
    }

    private void applyAmapEndpoint(NativeEtaTransportPolicy.Endpoint endpoint,
            String reason, String trigger) {
        amapEndpoint = endpoint;
        amapEndpointReason = safe(reason);
        amapReceiverReason = "endpoint=" + endpoint + ";" + amapEndpointReason;
        log("amap_endpoint selected=" + endpoint
                + " package=" + NativeEtaTransportPolicy.packageNameFor(endpoint)
                + " instrumentNavigation="
                + NativeEtaTransportPolicy.includesInstrumentNavigationFields(endpoint)
                + " nativeEta=" + NativeEtaTransportPolicy.writerFor(
                        nativeEtaOutputMode, endpoint)
                + " reason=" + amapEndpointReason + " trigger=" + safe(trigger));
    }

    private static AmapReceiverResolution resolveAmapReceiver(Context context) {
        AmapPackageResolution current = resolveAmapPackage(context, AMAP_PACKAGE);
        if (current.state == NativeEtaTransportPolicy.ReceiverState.AVAILABLE) {
            return new AmapReceiverResolution(NativeEtaTransportPolicy.Endpoint.NEW,
                    "new-" + current.reason);
        }
        if (current.state == NativeEtaTransportPolicy.ReceiverState.UNKNOWN) {
            return new AmapReceiverResolution(NativeEtaTransportPolicy.Endpoint.UNKNOWN,
                    "new-" + current.reason);
        }
        AmapPackageResolution legacy = resolveAmapPackage(context, LEGACY_AMAP_PACKAGE);
        NativeEtaTransportPolicy.Endpoint endpoint = NativeEtaTransportPolicy.endpointFor(
                current.state, legacy.state);
        String reason = endpoint == NativeEtaTransportPolicy.Endpoint.LEGACY
                ? "legacy-" + legacy.reason
                : endpoint == NativeEtaTransportPolicy.Endpoint.NONE
                        ? "new-" + current.reason + ";legacy-" + legacy.reason
                        : "legacy-" + legacy.reason;
        return new AmapReceiverResolution(endpoint, reason);
    }

    private static AmapPackageResolution resolveAmapPackage(
            Context context, String packageName) {
        try {
            ApplicationInfo applicationInfo = context.getPackageManager()
                    .getApplicationInfo(packageName, 0);
            if (applicationInfo == null) {
                return new AmapPackageResolution(
                        NativeEtaTransportPolicy.ReceiverState.UNKNOWN,
                        "application-info-null");
            }
            return new AmapPackageResolution(
                    applicationInfo.enabled
                            ? NativeEtaTransportPolicy.ReceiverState.AVAILABLE
                            : NativeEtaTransportPolicy.ReceiverState.UNAVAILABLE,
                    applicationInfo.enabled ? "package-enabled" : "package-disabled");
        } catch (PackageManager.NameNotFoundException absent) {
            return new AmapPackageResolution(
                    NativeEtaTransportPolicy.ReceiverState.UNAVAILABLE,
                    "package-absent");
        } catch (RuntimeException uncertain) {
            return new AmapPackageResolution(
                    NativeEtaTransportPolicy.ReceiverState.UNKNOWN,
                    "query-" + uncertain.getClass().getSimpleName());
        }
    }

    private void sendAmapFrame(DirectTbtFrame frame, Trace trace,
            NativeEtaSnapshot etaSnapshot, boolean deduplicate) {
        boolean hasGuidance = frame.hasGuidance() || trace.hudOptions != null;
        sendAmapFrame(trace.amapIcon, trace.roundaboutExit,
                hasGuidance ? trace.distanceMeters : -1,
                hasGuidance ? trace.road : "",
                selectMetrics(frame), trace, deduplicate, etaSnapshot);
    }

    private void sendAmapFrame(int amapIcon, int roundaboutExit, int distance,
            String road, DirectTbtFrame.TravelMetrics metrics, Trace trace) {
        sendAmapFrame(amapIcon, roundaboutExit, distance, road, metrics, trace, false);
    }

    private void sendAmapFrame(int amapIcon, int roundaboutExit, int distance,
            String road, DirectTbtFrame.TravelMetrics metrics, Trace trace,
            boolean deduplicate) {
        sendAmapFrame(amapIcon, roundaboutExit, distance, road,
                metrics, trace, deduplicate, null);
    }

    private void sendAmapFrame(int amapIcon, int roundaboutExit, int distance,
            String road, DirectTbtFrame.TravelMetrics metrics, Trace trace,
            boolean deduplicate, NativeEtaSnapshot etaSnapshot) {
        if (!HudCheckChannelPolicy.usesAmap(selectedCheck(trace))) {
            recordHudCheck(trace, "AMap", HUD_CHECK_SKIPPED, "channel-excluded");
            return;
        }
        String recipientPackage = NativeEtaTransportPolicy.packageNameFor(amapEndpoint);
        if (amapTransitionPending || recipientPackage.isEmpty()) {
            skipAmapFrame(trace, amapTransitionPending
                    ? "endpoint-transition" : "endpoint-" + amapEndpoint);
            return;
        }
        boolean amapOwnsNativeEta = etaSnapshot != null
                && etaSnapshot.writer == NativeEtaTransportPolicy.Writer.AMAP;
        int routeDistance = amapOwnsNativeEta
                ? etaSnapshot.formatted.distanceMeters : -1;
        int routeTime = amapOwnsNativeEta
                ? toInt(etaSnapshot.data.remainingSeconds, -1) : -1;
        String durationText = amapOwnsNativeEta
                ? amapString(etaSnapshot.formatted.routeRemainTimeAuto) : "-1";
        String arrivalText = amapOwnsNativeEta
                ? amapString(etaSnapshot.formatted.etaText) : "-1";
        String nextRoad = preserveText(road);
        int publishedIcon = trace == null ? amapIcon : trace.amapIcon;
        int publishedRoundaboutExit = trace == null
                ? roundaboutExit : trace.roundaboutExit;
        String semanticKey = amapSemanticKey(publishedIcon, publishedRoundaboutExit, distance,
                nextRoad, new DirectTbtFrame.TravelMetrics(
                        -1L, DirectTbtFrame.TravelMetrics.UNKNOWN_ZONE_OFFSET_SECONDS,
                        routeTime, routeDistance))
                + "|maneuverProfile:" + (trace == null
                        ? ManeuverCompatibilityProfile.AMAP : trace.compatibilityProfile)
                + "|endpoint:" + amapEndpoint
                + "|instrumentNavigation:" + NativeEtaTransportPolicy
                        .includesInstrumentNavigationFields(amapEndpoint)
                + "|etaMode:" + nativeEtaOutputMode
                + "|etaStrings:" + durationText + "|" + arrivalText
                + (etaSnapshot == null ? "" : "|native:" + etaSnapshot.semanticKey
                        + "|writer:" + etaSnapshot.writer);
        if (deduplicate && hasLastAmapSemantic && semanticKey.equals(lastAmapSemanticKey)) {
            record(trace, "amap_broadcast", "dedup", "guidance", new byte[0], 0, 0L, "");
            recordHudCheck(trace, "AMap", hudCheckAmapResult, hudCheckAmapReason);
            return;
        }
        Intent intent = new Intent(AMAP_ACTION);
        intent.setPackage(recipientPackage);
        addStockAmapFlags(intent);
        intent.putExtra("KEY_TYPE", 10001);
        intent.putExtra("TYPE", 0);
        intent.putExtra("EXTRA_STATE", 0);
        intent.putExtra("EXTRA_IS_FOREGROUND", 0);
        intent.putExtra("IS_BYD_MAP", true);
        intent.putExtra("IS_BYD_BAIDU_MAP", trace != null
                && trace.compatibilityProfile == ManeuverCompatibilityProfile.BAIDU);
        intent.putExtra("NEW_ICON", publishedIcon);
        intent.putExtra("ROUNG_ABOUT_NUM", publishedRoundaboutExit);
        intent.putExtra("SEG_REMAIN_DIS", distance);
        intent.putExtra("NEXT_ROAD_NAME", nextRoad);
        intent.putExtra("ROUTE_REMAIN_DIS", routeDistance);
        intent.putExtra("ROUTE_REMAIN_TIME", routeTime);
        intent.putExtra("ROUTE_REMAIN_TIME_AUTO", durationText);
        intent.putExtra("ETA_TEXT", arrivalText);
        byte[] arguments = amapBytes(10001, publishedIcon, publishedRoundaboutExit, distance,
                nextRoad, routeDistance, routeTime);
        arguments = appendBytes(arguments, nativeEtaAmapBytes(
                routeDistance, routeTime, durationText, arrivalText));
        if (sendAmap(intent, "frame", trace, arguments)) {
            hasLastAmapSemantic = true;
            lastAmapSemanticKey = semanticKey;
        }
    }

    private void sendAmapTerminal(Trace trace) {
        String recipientPackage = NativeEtaTransportPolicy.packageNameFor(amapEndpoint);
        if (recipientPackage.isEmpty()) {
            record(trace, "amap_broadcast", "skip", "endpoint-" + amapEndpoint,
                    null, 0, 0L, "reason=" + amapEndpointReason);
            return;
        }
        sendAmapTerminal(trace, recipientPackage);
    }

    private void sendAmapTerminal(Trace trace, String recipientPackage) {
        handoffPendingInstrumentRecovery = false;
        Intent intent = new Intent(AMAP_ACTION);
        intent.setPackage(recipientPackage);
        addStockAmapFlags(intent);
        intent.putExtra("KEY_TYPE", 10019);
        intent.putExtra("EXTRA_STATE", 9);
        intent.putExtra("EXTRA_IS_FOREGROUND", 1);
        intent.putExtra("IS_BYD_MAP", true);
        intent.putExtra("IS_BYD_BAIDU_MAP", trace != null
                && trace.compatibilityProfile == ManeuverCompatibilityProfile.BAIDU);
        intent.putExtra("NEW_ICON", -1);
        intent.putExtra("SEG_REMAIN_DIS", -1);
        intent.putExtra("NEXT_ROAD_NAME", "");
        intent.putExtra("ROUTE_REMAIN_DIS", -1);
        intent.putExtra("ROUTE_REMAIN_TIME", -1);
        sendAmap(intent, "terminal", trace,
                amapBytes(10019, -1, 0, -1, "", -1, -1));
        resetGuidanceDedup();
    }

    private void skipAmapFrame(Trace trace, String reason) {
        hudCheckAmapResult = -2;
        hudCheckAmapReason = safe(reason);
        recordHudCheck(trace, "AMap", hudCheckAmapResult, hudCheckAmapReason);
        if (trace != null && MANUAL_OWNER.equals(trace.owner)) {
            MainActivity.publishSharedUiStateChange();
        }
        record(trace, "amap_broadcast", "skip", reason, null, 0, 0L,
                "endpoint=" + amapEndpoint + " selection=" + amapEndpointReason);
    }

    @SuppressLint("WrongConstant")
    private static void addStockAmapFlags(Intent intent) {
        // Hidden platform flag used by the stock LauncherMap broadcast contract.
        intent.addFlags(FLAG_RECEIVER_INCLUDE_BACKGROUND);
    }

    private static DirectTbtFrame.TravelMetrics selectMetrics(DirectTbtFrame frame) {
        DirectTbtFrame.TravelMetrics whole = frame.getTripMetrics().getWholeRoute();
        DirectTbtFrame.TravelMetrics next = frame.getTripMetrics().getNextStop();
        long arrival = whole.getArrivalTimeEpochMs() > 0L
                ? whole.getArrivalTimeEpochMs() : next.getArrivalTimeEpochMs();
        int zoneOffset = whole.getArrivalTimeEpochMs() > 0L
                ? whole.getArrivalZoneOffsetSeconds() : next.getArrivalZoneOffsetSeconds();
        long remainingTime = whole.getRemainingTimeSeconds() >= 0L
                ? whole.getRemainingTimeSeconds() : next.getRemainingTimeSeconds();
        long remainingDistance = whole.getRemainingDistanceMeters() >= 0L
                ? whole.getRemainingDistanceMeters() : next.getRemainingDistanceMeters();
        return new DirectTbtFrame.TravelMetrics(
                arrival, zoneOffset, remainingTime, remainingDistance);
    }

    private static String amapSemanticKey(int icon, int exit, int distance,
            String road, DirectTbtFrame.TravelMetrics metrics) {
        return icon + "|" + exit + "|" + distance + "|" + preserveText(road)
                + "|" + metrics.getRemainingDistanceMeters()
                + "|" + metrics.getRemainingTimeSeconds();
    }

    private void resetGuidanceDedup() {
        hasLastInstrumentSemantic = false;
        hasLastAmapSemantic = false;
        lastAmapSemanticKey = "";
        hudCheckInstrumentResult = 0;
        hudCheckAmapResult = 0;
        hudCheckInstrumentReason = "pending";
        hudCheckAmapReason = "pending";
    }

    private void publishHudCheckLight(int index, String reason, boolean force) {
        if (index >= 0 && (HudCheckChannelPolicy.isolated(hudCheckOutput)
                || (hudCheckOutput != null && hudCheckOutput.isDenzaOem()))) return;
        if (index < 0 && !hudCheckLightOwned) return;
        long now = SystemClock.elapsedRealtime();
        if (!force && index == hudCheckLightIndex
                && now - hudCheckLightLastAttemptMs < 1000L) return;
        if (index != hudCheckLightIndex) {
            hudCheckLightResult = 0;
            hudCheckLightReason = "pending";
        }
        hudCheckLightIndex = index;
        hudCheckLightLastAttemptMs = now;
        if (index >= 0) hudCheckLightOwned = true;
        long token = routeToken;
        HudCheckState sample = latestHudCheck;
        instrument.sendHudCheckTrafficLight(index, reason, result -> ownerHandler.post(() -> {
            boolean alreadyClear = index < 0 && result != null && result.available && !result.intentionallySkipped
                    && result.error.isEmpty() && result.operations.isEmpty();
            int outcome = alreadyClear || successfulCheckResult(result) ? 1 : -1;
            String outcomeReason = checkResultReason(result);
            if (routeActive && token == routeToken && sample != null) {
                recordHudCheck(sample, "Instrument-light", outcome, outcomeReason);
            }
            if (index != hudCheckLightIndex || (index >= 0 && token != routeToken)) return;
            hudCheckLightReason = outcomeReason;
            if (index < 0 && outcome > 0) hudCheckLightOwned = false;
            if (hudCheckLightResult != outcome) {
                hudCheckLightResult = outcome;
                MainActivity.publishSharedUiStateChange();
            }
        }));
    }

    private static boolean successfulCheckResult(InstrumentProxyManager.Result result) {
        if (result == null || !result.available || !result.error.isEmpty()
                || result.operations.isEmpty() || result.intentionallySkipped) return false;
        for (InstrumentProxyContract.Operation operation : result.operations) {
            if (operation.recoveredByFallback) continue;
            if (operation.result != 0 || !operation.error.isEmpty()) return false;
        }
        return true;
    }

    private static int toInt(long value, int fallback) {
        if (value < 0L) return fallback;
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    void resumeAfterShanghai() {
        resetAmapPolicyCaches("shanghai-resume");
        if (!resolveAmapReceiver("shanghai-resume", true, false)) return;
        replayCurrentRouteState("shanghai-resume");
    }

    private void replayNativeEtaInstrument(String reason) {
        NativeEtaSnapshot snapshot = latestNativeEta;
        if (!routeActive || snapshot == null
                || snapshot.writer != NativeEtaTransportPolicy.Writer.INSTRUMENT) return;
        resetNativeEtaCaches(reason);
        sendNativeEtaInstrument(snapshot, reason, false);
    }

    private void replayInstrumentState() {
        if (hudCheckTransitionPending) return;
        if (!resolveAmapReceiver("proxy-ready", true, false)) return;
        replayInstrumentStateSelected();
    }

    private boolean alreadyActivated(String owner) {
        return ownerHasHudPriority && isDirectOwner(owner)
                && lastInstrumentStatus == STATUS_ACTIVE && activeStatusProxy >= 0
                && activeStatusProxy == instrument.navigationStatusGeneration(false);
    }

    private void replayInstrumentStateSelected() {
        if (hudCheckTransitionPending) return;
        if (hudCheckLightOwned && hudCheckLightIndex < 0) {
            publishHudCheckLight(-1, "hud-check-ready-clear", true);
        }
        if (!canReplayRoute()) return;
        if (MANUAL_OWNER.equals(ownerPackage) && HudCheckChannelPolicy.isolated(hudCheckOutput)
                && !hudCheckOutput.usesInstrument() && !hudCheckOutput.usesClusterDebug()) return;
        if (restartDenzaAfterRecovery("proxy-ready")) return;
        if (MANUAL_OWNER.equals(ownerPackage) && HudCheckChannelPolicy.isolated(hudCheckOutput)) {
            resetGuidanceDedup();
            sendStatus(STATUS_ACTIVE, trace(ownerPackage, ownerGeneration,
                    "proxy-ready-replay", null, latestManualState));
            if (latestManualState != null) publishManualFrame(ownerPackage, ownerGeneration,
                    latestManualState, "proxy-ready-replay");
            return;
        }
        if (!hasInstrumentStatus && !hasInstrumentGuidance) {
            replayNativeEtaInstrument("proxy-ready");
            return;
        }
        String owner = ownerPackage.isEmpty() ? teardownOwner : ownerPackage;
        long generation = ownerGeneration == Long.MIN_VALUE
                ? teardownGeneration : ownerGeneration;
        String source = sourceForOwner(owner);
        Trace trace = new Trace(source, safe(owner), generation,
                "tbt-" + transactionSequence.incrementAndGet(),
                "proxy-ready-replay", lastInstrumentIcon, 0, 0, 0,
                lastInstrumentDistance, lastInstrumentRoad,
                DirectTbtFrame.TravelMetrics.unavailable(),
                DirectTbtFrame.TravelMetrics.unavailable(),
                new LanePayload(lastInstrumentLaneDirections,
                        lastInstrumentLaneRecommendations),
                hasInstrumentGuidance ? lastInstrumentCompatibilityProfile
                        : compatibilityProfileFor(owner, null),
                new ManeuverCompatibilityProfile.Mapping(0, 0,
                        lastInstrumentIcon, 0, 0, true));
        trace.routeToken = routeToken;
        trace.hudCheck = latestHudCheck;
        // A start or promotion may have queued status after the handshake but before
        // this callback. Still replay guidance, without sending a second activation.
        if (hasInstrumentStatus && !alreadyActivated(owner)) {
            sendStatus(lastInstrumentStatus, trace);
        }
        if (hasInstrumentGuidance) {
            int icon = lastInstrumentIcon;
            int distance = lastInstrumentDistance;
            String road = lastInstrumentRoad;
            int[] laneDirections = lastInstrumentLaneDirections.clone();
            int[] laneRecommendations = lastInstrumentLaneRecommendations.clone();
            sendInstrumentGuidance(icon, distance, road,
                    new LanePayload(laneDirections, laneRecommendations), trace,
                    instrumentNavigationFieldsAllowed(), false);
        }
        if (routeActive && MANUAL_OWNER.equals(ownerPackage) && hudCheckLightIndex >= 0) {
            publishHudCheckLight(hudCheckLightIndex, "hud-check-ready-replay", true);
        }
        log("tbt_proxy_replay status="
                + (hasInstrumentStatus ? lastInstrumentStatus : -1)
                + " icon=" + (hasInstrumentGuidance ? lastInstrumentIcon : -1));
        replayNativeEtaInstrument("proxy-ready");
    }

    private void handleInstrumentUnavailable(String reason) {
        stopStatusWatch("proxy-unavailable");
        resetNativeEtaCaches("proxy-unavailable:" + safe(reason));
        if (MANUAL_OWNER.equals(ownerPackage) && HudCheckChannelPolicy.isolated(hudCheckOutput)) {
            if (hudCheckOutput.usesClusterDebug()) {
                hudCheckClusterResult = -1;
                recordHudCheck(hudCheckOutput, "ClusterDebug", -1, reason);
            } else if (hudCheckOutput.usesInstrument()) {
                hudCheckInstrumentResult = -1;
                hudCheckInstrumentReason = reason;
                recordHudCheck(hudCheckOutput, "Instrument", -1, reason);
            }
            MainActivity.publishSharedUiStateChange();
            return;
        }
        if (routeActive && MANUAL_OWNER.equals(ownerPackage)) {
            boolean changed = hudCheckInstrumentResult != -1
                    || (hudCheckLightIndex >= 0 && hudCheckLightResult != -1);
            hudCheckInstrumentResult = -1;
            hudCheckInstrumentReason = "proxy-unavailable";
            recordHudCheck(latestHudCheck, "Instrument", -1, hudCheckInstrumentReason);
            if (hudCheckLightIndex >= 0) {
                hudCheckLightResult = -1;
                hudCheckLightReason = "proxy-unavailable";
                recordHudCheck(latestHudCheck, "Instrument-light", -1, hudCheckLightReason);
            }
            if (changed) MainActivity.publishSharedUiStateChange();
        }
        if (!hasInstrumentStatus && !hasInstrumentGuidance) return;
        String owner = ownerPackage.isEmpty() ? teardownOwner : ownerPackage;
        long generation = ownerGeneration == Long.MIN_VALUE
                ? teardownGeneration : ownerGeneration;
        Trace trace = new Trace(sourceForOwner(owner), safe(owner), generation,
                "tbt-" + transactionSequence.incrementAndGet(),
                "proxy-unavailable:" + safe(reason), lastInstrumentIcon, 0, 0, 0,
                lastInstrumentDistance, lastInstrumentRoad,
                DirectTbtFrame.TravelMetrics.unavailable(),
                DirectTbtFrame.TravelMetrics.unavailable(), LanePayload.EMPTY,
                hasInstrumentGuidance ? lastInstrumentCompatibilityProfile
                        : compatibilityProfileFor(owner, null),
                new ManeuverCompatibilityProfile.Mapping(0, 0,
                        lastInstrumentIcon, 0, 0, true));
        trace.routeToken = routeToken;
        if (shouldPreserveAmapFallbackForTest(
                routeActive, lastGuidanceHasAmapFallback)
                || handoffPendingInstrumentRecovery) {
            record(trace, "instrument_proxy", "unavailable", "preserve_amap_fallback",
                    null, -1, 0L, safe(reason));
            log("tbt_proxy_unavailable preserve_amap_fallback reason=" + safe(reason));
            return;
        }
        sendAmapTerminal(trace);
        record(trace, "instrument_proxy", "unavailable", "fallback_terminal",
                null, -1, 0L, safe(reason));
        log("tbt_proxy_unavailable fallback_terminal reason=" + safe(reason));
    }

    static boolean shouldPreserveAmapFallbackForTest(
            boolean activeRoute, boolean exactAmapFramePublished) {
        return activeRoute && exactAmapFramePublished;
    }

    private void recordInstrumentResult(
            InstrumentProxyManager.Result result, Trace trace,
            int status, int icon, int distance, String road) {
        if (trace == null) return;
        if (result != null && !result.navigationDetail.isEmpty()) {
            record(trace, "instrument_proxy", "navigation_detail", "route_fields",
                    result.navigationDetail.getBytes(StandardCharsets.UTF_8),
                    result.error.isEmpty() ? 0 : -1, 0L, result.error);
        }
        if (result != null && result.intentionallySkipped) {
            record(trace, "instrument_proxy", "skip",
                    status > 0 ? "navigation_status" : "guidance",
                    status > 0 ? ints(status)
                            : guidanceBytes(icon, distance, road, trace.lanes),
                    0, 0L, safe(result.skipReason));
            return;
        }
        if (result == null || !result.available || result.operations.isEmpty()) {
            String error = result == null ? "no result"
                    : result.error.isEmpty() ? "proxy unavailable" : result.error;
            record(trace, "instrument_proxy", "invoke",
                    status > 0 ? "navigation_status" : "guidance",
                    status > 0 ? ints(status)
                            : guidanceBytes(icon, distance, road, trace.lanes),
                    -1, 0L, error);
            return;
        }
        for (InstrumentProxyContract.Operation operation : result.operations) {
            String name = operation.name;
            int separator = name.indexOf(':');
            String plane = separator > 0 ? name.substring(0, separator) : "instrument_proxy";
            String target = separator > 0 ? name.substring(separator + 1) : name;
            byte[] arguments = instrumentArguments(
                    plane, target, status, icon, distance, road, trace.lanes);
            String error = operation.error.isEmpty() ? result.error : operation.error;
            record(trace, plane, "instrument_fid".equals(plane) ? "set" : "invoke",
                    target, arguments, operation.result, operation.durationMs, error);
        }
    }

    private void recordInstrumentGuidanceResult(
            InstrumentProxyManager.Result result, Trace trace,
            int icon, int distance, String road,
            int[] laneDirections, int[] laneRecommendations,
            boolean includeNavigationFields) {
        recordInstrumentResult(result, trace, 0, icon, distance, road);
        if (trace == null || !matches(trace.owner, trace.generation)
                || trace.routeToken != routeToken) return;
        boolean latestGuidance = lastInstrumentIcon == icon
                && lastInstrumentCompatibilityProfile == trace.compatibilityProfile
                && lastInstrumentDistance == distance
                && lastInstrumentRoad.equals(road)
                && lastInstrumentNavigationFieldsIncluded
                        == includeNavigationFields
                && Arrays.equals(lastInstrumentLaneDirections, laneDirections)
                && Arrays.equals(lastInstrumentLaneRecommendations, laneRecommendations);
        boolean lanesSucceeded = laneOperationsSucceededForTest(
                result == null ? null : result.operations);
        int outcome = includeNavigationFields
                ? successfulCheckResult(result) ? 1
                        : result != null && result.available && result.intentionallySkipped
                                ? HUD_CHECK_SKIPPED : -1
                : result == null || !result.available || !lanesSucceeded
                        ? -1 : HUD_CHECK_SKIPPED;
        String outcomeReason = includeNavigationFields
                ? result != null && result.available && result.intentionallySkipped
                        ? "skipped:" + safe(result.skipReason)
                        : checkResultReason(result)
                : outcome == HUD_CHECK_SKIPPED
                        ? "navigation-fields-skipped;"
                                + (result != null && result.intentionallySkipped
                                        ? safe(result.skipReason) : "lanes-preserved")
                        : checkResultReason(result);
        recordHudCheck(trace, "Instrument", outcome, outcomeReason);
        if (MANUAL_OWNER.equals(trace.owner) && latestGuidance) {
            boolean changed = hudCheckInstrumentResult != outcome
                    || !outcomeReason.equals(hudCheckInstrumentReason);
            hudCheckInstrumentReason = outcomeReason;
            if (changed) {
                hudCheckInstrumentResult = outcome;
                MainActivity.publishSharedUiStateChange();
            }
        }
        if (!lanesSucceeded && latestGuidance) {
            hasLastInstrumentSemantic = false;
        }
    }

    private static String checkResultReason(InstrumentProxyManager.Result result) {
        if (result == null || !result.available) return "proxy-unavailable";
        if (result.intentionallySkipped) {
            return "skipped:" + safe(result.skipReason);
        }
        if (successfulCheckResult(result)) {
            for (InstrumentProxyContract.Operation operation : result.operations) {
                if (operation.recoveredByFallback) return "sdk-recovered";
            }
            return "sent";
        }
        return "invoke-failed";
    }

    private void recordHudCheck(Trace trace, String plane, int result, String reason) {
        if (trace == null || !isCurrentRoute(trace.owner, trace.generation, trace.routeToken)) return;
        recordHudCheck(trace.hudCheck, plane, result, reason);
    }

    private void recordHudCheck(HudCheckState sample, String plane, int result, String reason) {
        String line = hudCheckDiagnostics.changed(
                sample, plane, result, reason, amapEndpoint, amapEndpointReason);
        if (line != null) log(line);
    }

    static boolean laneOperationsSucceededForTest(
            List<InstrumentProxyContract.Operation> operations) {
        if (operations == null) return true;
        for (InstrumentProxyContract.Operation operation : operations) {
            if (operation == null) continue;
            if (!operation.name.startsWith("setting_fid:")
                    && !operation.name.startsWith("instrument_lane:")) {
                continue;
            }
            if (operation.result != 0 || !operation.error.isEmpty()) return false;
        }
        return true;
    }

    private static byte[] instrumentArguments(
            String plane, String target, int status,
            int icon, int distance, String road, LanePayload lanes) {
        if ("instrument_fid".equals(plane)) {
            int featureId;
            try {
                featureId = Integer.parseInt(target);
            } catch (NumberFormatException ignored) {
                return new byte[0];
            }
            if (featureId == FID_NAV_STATUS) return ints(featureId, status);
            if (featureId == FID_SIMPLE_ICON || featureId == FID_DUAL_ICON) {
                return ints(featureId, icon);
            }
            if (featureId == FID_DISTANCE) return ints(featureId, distance);
            if (featureId == FID_ROAD) {
                return withInt(featureId, preserveText(road).getBytes(StandardCharsets.UTF_16LE));
            }
            return ints(featureId);
        }
        if ("sendAutoNaviStatus".equals(target)) return ints(status);
        if ("sendSimpleGuidanceInfo".equals(target)) return ints(icon, distance);
        if ("sendNextPathName".equals(target)) {
            return preserveText(road).getBytes(StandardCharsets.UTF_8);
        }
        if ("sendLaneGuidanceInfo".equals(target)) {
            return laneBytes(lanes, distance);
        }
        return new byte[0];
    }

    private static byte[] guidanceBytes(int icon, int distance, String road) {
        byte[] text = preserveText(road).getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * 3 + text.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        return buffer.putInt(icon).putInt(distance).putInt(text.length).put(text).array();
    }

    private static byte[] guidanceBytes(
            int icon, int distance, String road, LanePayload lanes) {
        byte[] guidance = guidanceBytes(icon, distance, road);
        byte[] lane = laneBytes(lanes, distance);
        ByteBuffer buffer = ByteBuffer.allocate(guidance.length + lane.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        return buffer.put(guidance).put(lane).array();
    }

    private static byte[] laneBytes(LanePayload lanes, int distance) {
        LanePayload selected = lanes == null ? LanePayload.EMPTY : lanes;
        int count = selected.directions.length;
        ByteBuffer buffer = ByteBuffer.allocate((count * 2 + 2) * Integer.BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(count).putInt(count == 0 ? -1 : Math.max(0, distance));
        for (int value : selected.directions) buffer.putInt(value);
        for (int value : selected.recommendations) buffer.putInt(value);
        return buffer.array();
    }

    private boolean sendAmap(Intent intent, String operation, Trace trace, byte[] arguments) {
        if (!HudCheckChannelPolicy.usesAmap(selectedCheck(trace))) {
            recordHudCheck(trace, "AMap", HUD_CHECK_SKIPPED, "channel-excluded");
            return false;
        }
        if (!ShanghaiOutputGate.enterWrite()) return false;
        try { return sendAmapWhenAllowed(intent, operation, trace, arguments); }
        finally { ShanghaiOutputGate.leaveWrite(); }
    }

    private boolean sendAmapWhenAllowed(Intent intent, String operation, Trace trace, byte[] arguments) {
        long startedAt = System.nanoTime();
        String target = trace.hudCheck == null ? AMAP_ACTION
                : AMAP_ACTION + " package=" + intent.getPackage();
        try {
            context.sendBroadcast(intent);
            if ("frame".equals(operation)) {
                hudCheckAmapReason = "dispatch-only";
                recordHudCheck(trace, "AMap", 1, hudCheckAmapReason);
            }
            if (MANUAL_OWNER.equals(trace.owner) && "frame".equals(operation)
                    && hudCheckAmapResult != 1) {
                hudCheckAmapResult = 1;
                MainActivity.publishSharedUiStateChange();
            }
            record(trace, "amap_broadcast", operation, target,
                    arguments, 0, elapsedMs(startedAt), "");
            return true;
        } catch (RuntimeException error) {
            if ("frame".equals(operation)) {
                hudCheckAmapReason = "broadcast-failed";
                recordHudCheck(trace, "AMap", -1, hudCheckAmapReason);
            }
            if (MANUAL_OWNER.equals(trace.owner) && "frame".equals(operation)
                    && hudCheckAmapResult != -1) {
                hudCheckAmapResult = -1;
                MainActivity.publishSharedUiStateChange();
            }
            record(trace, "amap_broadcast", operation, target,
                    arguments, -1, elapsedMs(startedAt), trace.hudCheck == null
                            ? describe(error) : Log.getStackTraceString(error));
            Log.w(TAG, "TBT AMap broadcast failed: " + operation, error);
            return false;
        }
    }

    void clearWazeAlert(long generation) {
        if (!matches(WazeDirectChannel.OWNER_PACKAGE, generation)
                || latestNativeEtaFrame == null || !latestNativeEtaFrame.getAlertOverlay().isActive()) return;
        latestNativeEtaFrame = latestNativeEtaFrame.withAlertOverlay(
                DirectTbtFrame.AlertOverlay.inactive());
        refreshHudGuidance("alerts-disabled");
    }

    void refreshHudGuidance(String reason) {
        if (routeActive && ownerHasHudPriority && isDirectOwner(ownerPackage)
                && !hudCheckTransitionPending && latestNativeEtaFrame != null
                && !ShanghaiOutputGate.isSuspended()) {
            publishFrame(ownerPackage, ownerGeneration, latestNativeEtaFrame, reason);
        }
    }

    void restoreRetainedGuidance(String owner, long generation) {
        if (routeActive && !ownerHasHudPriority && matches(owner, generation)
                && isDirectOwner(owner) && latestNativeEtaFrame != null
                && !ShanghaiOutputGate.isSuspended()) {
            if (latestNativeEtaFrame.hasGuidance()) {
                publishFrame(owner, generation, latestNativeEtaFrame, "hud-off-retained");
            } else {
                // No turn to restore. Explicitly retire any HUD-only warning or ETA text.
                Trace clear = trace(owner, generation, "hud-off-retained", null, null);
                sendInstrumentGuidance(0, 0, " ", LanePayload.EMPTY, clear,
                        instrumentNavigationFieldsAllowed(), true);
                sendAmapFrame(0, 0, 0, " ", selectMetrics(latestNativeEtaFrame),
                        clear, true, latestNativeEta);
            }
        }
    }

    private void resetStreetGate() {
        streetGate.reset();
        if (scheduledStreetRelease != 0L) ownerHandler.removeCallbacks(releaseStreet);
        scheduledStreetRelease = 0L;
    }

    // Keep the unmodified frame for TBT-only restoration, preference changes and replay.
    private Trace directTrace(DirectTbtFrame frame, String reason) {
        if (!ownerHasHudPriority || !isDirectOwner(ownerPackage) || frame == null) {
            return trace(ownerPackage, ownerGeneration, reason, frame, null);
        }
        DirectTbtPayload.Options options = DirectTbtPayload.Options.from(context);
        long now = SystemClock.elapsedRealtime();
        HudFields fields = new HudFields(frame, options, streetGate,
                HudPrefs.transliterationMode(context), System.currentTimeMillis(), now);
        long deadline = streetGate.pendingUntilMs();
        if (deadline != scheduledStreetRelease) {
            if (scheduledStreetRelease != 0L) ownerHandler.removeCallbacks(releaseStreet);
            scheduledStreetRelease = deadline;
            if (deadline != 0L) ownerHandler.postDelayed(releaseStreet, Math.max(0L, deadline - now));
        }
        Trace trace = trace(ownerPackage, ownerGeneration, reason, frame, null, fields);
        trace.hudOptions = options;
        return trace;
    }

    static final class HudFields {
        final int icon;
        final int exit;
        final int distance;
        final String road;

        HudFields(DirectTbtFrame frame, DirectTbtPayload.Options options,
                EtaStreetTextGate gate, int transliteration, long wallTimeMs, long elapsedMs) {
            DirectTbtPayload.Guidance guidance = new DirectTbtPayload.Guidance(frame, options, wallTimeMs);
            icon = guidance.showTurn ? frame.getAmapBroadcastManeuver() : 0;
            exit = guidance.showTurn ? frame.getRoundaboutExitNumber() : 0;
            distance = frame.hasGuidance() || guidance.alert.isActive() ? guidance.distanceMeters : 0;
            boolean wait = guidance.hasStreetEta && options.presentation.waitForFullText;
            String text = gate.select(guidance.displayText, frame.getRoadText(),
                    wait ? HudOutputCoordinator.etaStreetContext(options, transliteration) : "",
                    wait, elapsedMs);
            // AMap treats an empty extra as "no update". Use the existing blank road convention.
            road = text.isEmpty() ? " " : text;
            gate.onSent(text, elapsedMs);
        }
    }

    private Trace trace(String owner, long generation, String reason,
            DirectTbtFrame frame, HudState manualState) {
        return trace(owner, generation, reason, frame, manualState, null);
    }

    private Trace trace(String owner, long generation, String reason,
            DirectTbtFrame frame, HudState manualState, HudFields hud) {
        String source = sourceForOwner(owner);
        boolean liveCheck = manualState != null && manualState.hudCheck != null
                && manualState.hudCheck.isLiveCheck();
        if (liveCheck) frame = manualState.hudCheck.liveFrame();
        ManualMapping manualMapping = manualState == null || liveCheck ? null
                : manualMappingForTest(
                        manualState.turnBitmapId, manualState.maneuverId);
        int intermediateAmapIcon = manualMapping != null
                ? manualMapping.amapManeuver
                : frame == null ? 0 : frame.getAmapManeuver();
        int sourceAmapIcon = hud != null ? hud.icon : manualMapping != null
                ? manualMapping.amapManeuver
                : frame == null ? 0 : frame.getAmapBroadcastManeuver();
        int sourceRoundaboutExit = hud != null ? hud.exit : manualMapping != null
                ? manualMapping.roundaboutExit
                : frame == null ? 0 : frame.getRoundaboutExitNumber();
        int legacyInstrumentIcon = manualMapping != null ? manualMapping.instrumentId
                : instrumentManeuverForAmap(sourceAmapIcon, sourceRoundaboutExit);
        int profile = compatibilityProfileFor(owner, manualState);
        ManeuverCompatibilityProfile.Mapping mapping = ManeuverCompatibilityProfile.map(
                profile, sourceAmapIcon, sourceRoundaboutExit, legacyInstrumentIcon);
        int nativeId = mapping.instrumentIcon;
        int amapIcon = mapping.broadcastIcon;
        int roundaboutExit = mapping.broadcastRoundaboutExit;
        int distance = hud != null ? hud.distance
                : manualState != null ? manualState.distanceToIntersection
                : frame == null ? -1 : frame.getDistanceMeters();
        String road = hud != null ? hud.road
                : manualState != null ? safe(manualState.roadName)
                : frame == null ? "" : roadTextForTest(frame);
        DirectTbtFrame.TravelMetrics route = frame == null
                ? DirectTbtFrame.TravelMetrics.unavailable()
                : frame.getTripMetrics().getWholeRoute();
        DirectTbtFrame.TravelMetrics next = frame == null
                ? DirectTbtFrame.TravelMetrics.unavailable()
                : frame.getTripMetrics().getNextStop();
        LanePayload lanes = LanePayload.EMPTY;
        if (shouldPublishLanes(HudPrefs.isLaneOutputEnabled(context), manualState)) {
            lanes = manualState == null
                    ? lanePayloadForTest(frame == null ? null : frame.getLanes(), profile)
                    : lanePayloadForTest(manualState, profile);
        }
        Trace trace = new Trace(source, safe(owner), generation,
                "tbt-" + transactionSequence.incrementAndGet(), safe(reason),
                nativeId, intermediateAmapIcon, amapIcon, roundaboutExit,
                distance, preserveText(road), route, next, lanes, profile, mapping);
        trace.routeToken = routeToken;
        trace.hudCheck = manualState != null ? manualState.hudCheck
                : MANUAL_OWNER.equals(owner) ? hudCheckOutput : null;
        return trace;
    }

    static boolean shouldPublishLanes(boolean enabled, HudState manualState) {
        return enabled || (manualState != null && manualState.hudCheck != null);
    }

    private static String sourceForOwner(String owner) {
        return MANUAL_OWNER.equals(owner) ? "manual"
                : WazeDirectChannel.OWNER_PACKAGE.equals(owner) ? "waze_direct"
                : GMapsDirectChannel.OWNER_PACKAGE.equals(owner) ? "gmaps_direct"
                : "vehicle_tbt";
    }

    private void record(Trace trace, String plane, String operation, String target,
            byte[] argumentBytes, int result, long durationMs, String error) {
        if (trace == null) return;
        boolean detailed = TbtTxLog.record(context, TbtTxLog.Entry.builder()
                .source(trace.source)
                .owner(trace.owner)
                .generation(trace.generation)
                .transactionId(trace.transactionId)
                .reason(trace.reason)
                .plane(plane)
                .operation(operation)
                .target(target)
                .nativeId(trace.nativeId)
                .intermediateAmapIcon(trace.intermediateAmapIcon)
                .amapIcon(trace.amapIcon)
                .roundaboutExit(trace.roundaboutExit)
                .distanceMeters((long) trace.distanceMeters)
                .road(trace.road)
                .routeEtaMs(trace.route.getArrivalTimeEpochMs())
                .routeDurationSeconds(trace.route.getRemainingTimeSeconds())
                .routeDistanceMeters(trace.route.getRemainingDistanceMeters())
                .nextStopEtaMs(trace.next.getArrivalTimeEpochMs())
                .nextStopDurationSeconds(trace.next.getRemainingTimeSeconds())
                .nextStopDistanceMeters(trace.next.getRemainingDistanceMeters())
                .argumentBytes(argumentBytes)
                .result(result)
                .durationMs(durationMs)
                .error(error));
        if (trace.hudCheck != null && (!detailed || result < 0 || !safe(error).isEmpty())) {
            log("hud_check_tx generation=" + trace.generation + " tx=" + trace.transactionId
                    + " selected=" + trace.hudCheck.channel
                    + " addSomeIp=" + trace.hudCheck.effectiveAddSomeIp()
                    + " oem=" + trace.hudCheck.isDenzaOem()
                    + " plane=" + plane + " operation=" + operation + " target=" + target
                    + " native=" + trace.nativeId + " amap=" + trace.amapIcon
                    + " distanceM=" + trace.distanceMeters + " road=" + trace.road
                    + " reason=" + trace.reason + " result=" + result + " durationMs=" + durationMs
                    + (safe(error).isEmpty() ? "" : " error=" + error));
        }
    }

    private static byte[] ints(int... values) {
        ByteBuffer buffer = ByteBuffer.allocate(values.length * Integer.BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int value : values) buffer.putInt(value);
        return buffer.array();
    }

    private static byte[] withInt(int value, byte[] bytes) {
        byte[] safeBytes = bytes == null ? new byte[0] : bytes;
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES + safeBytes.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        return buffer.putInt(value).put(safeBytes).array();
    }

    private static byte[] amapBytes(int keyType, int icon, int exit, int distance,
            String road, int remainingDistance, int remainingTime) {
        byte[] text = preserveText(road).getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * 7 + text.length)
                .order(ByteOrder.LITTLE_ENDIAN);
        return buffer.putInt(keyType).putInt(icon).putInt(exit).putInt(distance)
                .putInt(remainingDistance).putInt(remainingTime).putInt(text.length)
                .put(text).array();
    }

    private static long elapsedMs(long startedAtNanos) {
        return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
    }

    private static String describe(Throwable error) {
        if (error == null) return "";
        Throwable cause = error.getCause() == null ? error : error.getCause();
        String message = safe(cause.getMessage());
        return cause.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
    }

    private void log(String line) {
        Log.i(TAG, line);
        AppEventLogger.event(context, "vehicle_tbt " + line);
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String preserveText(String value) {
        return value == null ? "" : value;
    }

    static LanePayload lanePayloadForTest(List<DirectTbtFrame.Lane> lanes) {
        if (lanes == null || lanes.isEmpty()) return LanePayload.EMPTY;
        int[] directions = new int[Math.min(HudLaneModel.MAX_LANES, lanes.size())];
        int[] recommendations = new int[directions.length];
        int count = 0;
        for (DirectTbtFrame.Lane lane : lanes) {
            if (lane == null || count >= directions.length) continue;
            int direction = Math.max(0, Math.min(254, lane.getAmapCode()));
            directions[count] = direction;
            recommendations[count] = lane.getAmapRecommendationCode();
            count++;
        }
        return count == 0 ? LanePayload.EMPTY : new LanePayload(
                Arrays.copyOf(directions, count), Arrays.copyOf(recommendations, count));
    }

    static LanePayload lanePayloadForTest(
            List<DirectTbtFrame.Lane> lanes, int compatibilityProfile) {
        if (ManeuverCompatibilityProfile.normalize(compatibilityProfile)
                != ManeuverCompatibilityProfile.BAIDU) {
            return lanePayloadForTest(lanes);
        }
        if (lanes == null || lanes.isEmpty()) return LanePayload.EMPTY;
        int count = Math.min(HudLaneModel.MAX_LANES, lanes.size());
        int[] directions = new int[count];
        int[] recommendations = new int[count];
        for (int index = 0; index < count; index++) {
            int sourceIndex = index < 4 || lanes.size() <= HudLaneModel.MAX_LANES
                    ? index : lanes.size() - (HudLaneModel.MAX_LANES - index);
            DirectTbtFrame.Lane lane = lanes.get(sourceIndex);
            if (lane == null) return LanePayload.EMPTY;
            int direction = lane.getAmapCode();
            int recommendation = lane.getAmapRecommendationCode();
            if (direction < 0 || direction >= 255
                    || (recommendation != DirectTbtFrame.Lane.NO_RECOMMENDATION
                    && (recommendation < 0 || recommendation >= 255))) {
                return LanePayload.EMPTY;
            }
            directions[index] = direction;
            recommendations[index] = recommendation;
        }
        return new LanePayload(directions, recommendations);
    }

    static LanePayload lanePayloadForTest(HudState state) {
        return lanePayloadForTest(state, ManeuverCompatibilityProfile.AMAP);
    }

    static LanePayload lanePayloadForTest(HudState state, int compatibilityProfile) {
        if (state == null || (!state.includeLaneBitmap && state.hudCheck == null)) {
            return LanePayload.EMPTY;
        }
        HudLaneModel.LaneSpec[] lanes = HudLaneModel.parse(state, compatibilityProfile);
        int[] directions = new int[lanes.length];
        int[] recommendations = new int[lanes.length];
        for (int index = 0; index < lanes.length; index++) {
            int direction = lanes[index].instrumentCode();
            if (direction < 0) return LanePayload.EMPTY;
            direction = Math.max(0, Math.min(254, direction));
            directions[index] = direction;
            recommendations[index] = lanes[index].recommendationCode();
        }
        return lanes.length == 0
                ? LanePayload.EMPTY : new LanePayload(directions, recommendations);
    }

    private static final class NativeEtaSnapshot {
        final DirectTbtFrame frame;
        final Trace trace;
        final DirectTbtPayload.Options options;
        final NativeEtaData data;
        final NativeEtaFormatter.Formatted formatted;
        final NativeEtaTransportPolicy.Writer writer;
        final String semanticKey;
        final long createdAtWallMs;
        final boolean semanticChanged;

        NativeEtaSnapshot(DirectTbtFrame frame, Trace trace,
                DirectTbtPayload.Options options, NativeEtaData data,
                NativeEtaFormatter.Formatted formatted,
                NativeEtaTransportPolicy.Writer writer, String semanticKey,
                long createdAtWallMs, boolean semanticChanged) {
            this.frame = frame;
            this.trace = trace;
            this.options = options;
            this.data = data;
            this.formatted = formatted;
            this.writer = writer;
            this.semanticKey = semanticKey;
            this.createdAtWallMs = createdAtWallMs;
            this.semanticChanged = semanticChanged;
        }
    }

    private static final class NativeEtaFieldCache {
        final int value;
        final long lastSuccessElapsedMs;

        NativeEtaFieldCache(int value, long lastSuccessElapsedMs) {
            this.value = value;
            this.lastSuccessElapsedMs = lastSuccessElapsedMs;
        }
    }

    private static final class AmapReceiverResolution {
        final NativeEtaTransportPolicy.Endpoint endpoint;
        final String reason;

        AmapReceiverResolution(NativeEtaTransportPolicy.Endpoint endpoint, String reason) {
            this.endpoint = endpoint;
            this.reason = safe(reason);
        }
    }

    private static final class AmapPackageResolution {
        final NativeEtaTransportPolicy.ReceiverState state;
        final String reason;

        AmapPackageResolution(NativeEtaTransportPolicy.ReceiverState state,
                String reason) {
            this.state = state;
            this.reason = safe(reason);
        }
    }

    static final class LanePayload {
        static final LanePayload EMPTY = new LanePayload(new int[0], new int[0]);
        final int[] directions;
        final int[] recommendations;

        LanePayload(int[] directions, int[] recommendations) {
            this.directions = directions == null ? new int[0] : directions.clone();
            this.recommendations = recommendations == null
                    ? new int[0] : recommendations.clone();
        }
    }

    static final class ManualMapping {
        final int instrumentId;
        final int amapManeuver;
        final int roundaboutExit;
        final boolean amapSupported;

        ManualMapping(int instrumentId, int amapManeuver,
                int roundaboutExit, boolean amapSupported) {
            this.instrumentId = instrumentId;
            this.amapManeuver = amapManeuver;
            this.roundaboutExit = roundaboutExit;
            this.amapSupported = amapSupported;
        }
    }

    private static final class Trace {
        DirectTbtPayload.Options hudOptions;
        final String source;
        final String owner;
        final long generation;
        final String transactionId;
        final String reason;
        final int nativeId;
        final int intermediateAmapIcon;
        final int amapIcon;
        final int roundaboutExit;
        final int distanceMeters;
        final String road;
        final DirectTbtFrame.TravelMetrics route;
        final DirectTbtFrame.TravelMetrics next;
        final LanePayload lanes;
        final int compatibilityProfile;
        final ManeuverCompatibilityProfile.Mapping mapping;
        long routeToken = Long.MIN_VALUE;
        HudCheckState hudCheck;

        Trace(String source, String owner, long generation, String transactionId,
                String reason, int nativeId, int amapIcon, int roundaboutExit,
                int distanceMeters, String road,
                DirectTbtFrame.TravelMetrics route,
                DirectTbtFrame.TravelMetrics next) {
            this(source, owner, generation, transactionId, reason, nativeId, 0,
                    amapIcon, roundaboutExit, distanceMeters, road, route, next,
                    LanePayload.EMPTY);
        }

        Trace(String source, String owner, long generation, String transactionId,
                String reason, int nativeId, int amapIcon, int roundaboutExit,
                int distanceMeters, String road,
                DirectTbtFrame.TravelMetrics route,
                DirectTbtFrame.TravelMetrics next, LanePayload lanes) {
            this(source, owner, generation, transactionId, reason, nativeId, 0,
                    amapIcon, roundaboutExit, distanceMeters, road, route, next, lanes);
        }

        Trace(String source, String owner, long generation, String transactionId,
                String reason, int nativeId, int intermediateAmapIcon, int amapIcon,
                int roundaboutExit, int distanceMeters, String road,
                DirectTbtFrame.TravelMetrics route,
                DirectTbtFrame.TravelMetrics next) {
            this(source, owner, generation, transactionId, reason, nativeId,
                    intermediateAmapIcon, amapIcon, roundaboutExit, distanceMeters,
                    road, route, next, LanePayload.EMPTY);
        }

        Trace(String source, String owner, long generation, String transactionId,
                String reason, int nativeId, int intermediateAmapIcon, int amapIcon,
                int roundaboutExit, int distanceMeters, String road,
                DirectTbtFrame.TravelMetrics route,
                DirectTbtFrame.TravelMetrics next, LanePayload lanes) {
            this(source, owner, generation, transactionId, reason, nativeId,
                    intermediateAmapIcon, amapIcon, roundaboutExit, distanceMeters,
                    road, route, next, lanes, ManeuverCompatibilityProfile.AMAP,
                    new ManeuverCompatibilityProfile.Mapping(amapIcon, roundaboutExit,
                            nativeId, amapIcon, roundaboutExit, true));
        }

        Trace(String source, String owner, long generation, String transactionId,
                String reason, int nativeId, int intermediateAmapIcon, int amapIcon,
                int roundaboutExit, int distanceMeters, String road,
                DirectTbtFrame.TravelMetrics route,
                DirectTbtFrame.TravelMetrics next, LanePayload lanes,
                int compatibilityProfile,
                ManeuverCompatibilityProfile.Mapping mapping) {
            this.source = source;
            this.owner = owner;
            this.generation = generation;
            this.transactionId = transactionId;
            this.reason = reason;
            this.nativeId = nativeId;
            this.intermediateAmapIcon = intermediateAmapIcon;
            this.amapIcon = amapIcon;
            this.roundaboutExit = roundaboutExit;
            this.distanceMeters = distanceMeters;
            this.road = road;
            this.route = route;
            this.next = next;
            this.lanes = lanes == null ? LanePayload.EMPTY : lanes;
            this.compatibilityProfile = ManeuverCompatibilityProfile.normalize(
                    compatibilityProfile);
            this.mapping = mapping;
        }
    }

}
