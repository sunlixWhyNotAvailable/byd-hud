package com.bydhud.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.view.Surface;

import androidx.car.app.AppInfo;
import androidx.car.app.FailureResponse;
import androidx.car.app.HandshakeInfo;
import androidx.car.app.IAppHost;
import androidx.car.app.IAppManager;
import androidx.car.app.ICarApp;
import androidx.car.app.ICarHost;
import androidx.car.app.IOnDoneCallback;
import androidx.car.app.OnDoneCallback;
import androidx.car.app.ISurfaceCallback;
import androidx.car.app.SessionInfo;
import androidx.car.app.SessionInfoIntentEncoder;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Alert;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.OnClickDelegate;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.CarText;
import androidx.car.app.model.Distance;
import androidx.car.app.model.DateTimeWithZone;
import androidx.car.app.model.Template;
import androidx.car.app.model.TemplateWrapper;
import androidx.car.app.navigation.INavigationHost;
import androidx.car.app.navigation.model.Lane;
import androidx.car.app.navigation.model.LaneDirection;
import androidx.car.app.navigation.model.Maneuver;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.car.app.navigation.model.MapController;
import androidx.car.app.navigation.model.MapWithContentTemplate;
import androidx.car.app.navigation.model.PanModeDelegate;
import androidx.car.app.navigation.model.RoutePreviewNavigationTemplate;
import androidx.car.app.navigation.model.RoutingInfo;
import androidx.car.app.navigation.model.Step;
import androidx.car.app.navigation.model.TravelEstimate;
import androidx.car.app.navigation.model.Trip;
import androidx.car.app.serialization.Bundleable;
import androidx.car.app.versioning.CarAppApiLevels;
import androidx.core.graphics.drawable.IconCompat;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct AndroidX Car App host for Waze cluster data or the optional main Surface.
 *
 * <p>The Waze direct-channel bridge was inspired by reference source material
 * shared by MaxTitan.</p>
 */
public final class WazeDirectChannel {
    enum Mode {
        CLUSTER,
        MAIN_SURFACE
    }
    static final String OWNER_PACKAGE = "com.waze";
    private static final String CAR_APP_ACTION = "androidx.car.app.CarAppService";
    private static final ComponentName WAZE_SERVICE = new ComponentName(
            "com.waze", "com.waze.car_lib.WazeCarAppService");
    private static final long REBIND_DELAY_MS = 1000L;
    private static final long BIND_CALLBACK_TIMEOUT_MS = 10000L;
    private static final long FRAME_SILENCE_MS = 5000L;
    private static final long HEALTH_PROBE_TIMEOUT_MS = 5000L;
    private static final long ALERT_TTL_MS = 5000L;
    private static final int MAX_ICON_DIMENSION_PX = 256;
    private static final Pattern ALERT_DISTANCE = Pattern.compile(
            "(\\d+[.,]?\\d*)\\s*(\\u043a\\u043c|km|mi|yd|ft|\\u043c|m)(?=$|\\s|[.,;:!?])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private final Context context;
    private final Listener listener;
    private final HandlerThread channelThread = new HandlerThread(
            "WazeDirectChannel", Process.THREAD_PRIORITY_BACKGROUND);
    private final Handler channelHandler;
    private final Map<Integer, CachedManeuverIcon> maneuverIcons = new HashMap<>();
    private final Object tripStateLock = new Object();
    private final TreeSet<Long> pendingTripControls = new TreeSet<>();
    private final TreeSet<Long> pendingTripNormalizations = new TreeSet<>();
    private final java.util.concurrent.ConcurrentSkipListMap<Long, WazeRouteTiming.Ingress>
            ingressDiagnostics = new java.util.concurrent.ConcurrentSkipListMap<>();
    private volatile WazeRouteTiming.Ingress oldestDiagnostic;
    private long drainPostedElapsedMs;
    private final RuntimeIncidentRecorder.Watch ingressWatch = new RuntimeIncidentRecorder.Watch("waze_ingress", 2_000L) {
        @Override boolean pending() { return oldestDiagnostic != null; }
        @Override long token() { WazeRouteTiming.Ingress value = oldestDiagnostic; return value == null ? -1 : value.sequence; }
        @Override long since() { WazeRouteTiming.Ingress value = oldestDiagnostic; return value == null ? -1 : value.elapsedMs; }
        @Override org.json.JSONObject details() throws Exception {
            WazeRouteTiming.Ingress value = oldestDiagnostic;
            WazeRouteTiming.Ingress blocker = value == null ? null : ingressDiagnostics.get(value.blockingSequence);
            java.util.Map.Entry<Long, WazeRouteTiming.Ingress> latest = ingressDiagnostics.lastEntry();
            return (value == null ? new org.json.JSONObject() : value.details())
                    .put("blockingIngress", blocker == null ? org.json.JSONObject.NULL : blocker.details())
                    .put("latestIngress", latest == null ? org.json.JSONObject.NULL : latest.getValue().details())
                    .put("channelThread", RuntimeIncidentRecorder.thread(channelThread))
                    .put("writers", WazeCaptureDebugWriter.healthSnapshot());
        }
    };
    private final WazeTripStateQueue<WazeStepData, DirectTbtFrame.TripMetrics>
            pendingTripState = new WazeTripStateQueue<>();
    private final WazeRouteTiming ingressQueueTiming = new WazeRouteTiming(
            "direct", "waze_trip_queue", 0L, 0L, 0L, false);
    private final Runnable tripStateDrain = this::drainTripState;
    private long navigationIngressSequence;
    private boolean tripStateDrainScheduled;

    private volatile int generation;
    private volatile int sessionGeneration;
    private volatile boolean active;
    private volatile boolean suspended;
    private volatile boolean shutdown;
    private volatile boolean handshakeAvailable;
    private volatile boolean wazeAlertsEnabled;

    private String startReason = "";
    private boolean binding;
    private boolean bound;
    private volatile WazeStartAdmission.Permit connectionPermit;
    private boolean attemptedBind;
    private boolean appStarted;
    private boolean resumed;
    private boolean navigationActive;
    private boolean acceptedRouteFrame;
    private boolean terminalRouteLatched;
    private long terminalBridgeGeneration;
    private boolean unavailableBindFailureReported;
    private String bindDeferredReason = "";
    private int routingSequence;
    private int loggedTemplateGeneration = -1, loggedRoutingGeneration = -1, loggedRoutingState = -1;
    private int loggedNextRaw = Integer.MIN_VALUE, loggedNextLanes, preservedRaw = Integer.MIN_VALUE;
    private CarText loggedNextRoad, loggedNextCue;
    private Connection connection;
    private ICarApp carApp;
    private IAppManager appManager;
    private CarHost carHost;
    private WazeRouteTiming routeTiming;
    private DirectTbtFrame navigationFrame = DirectTbtFrame.empty();
    private DirectTbtFrame.AlertOverlay alert = DirectTbtFrame.AlertOverlay.inactive();
    private Runnable rebindRunnable;
    private Runnable bindCallbackTimeout;
    private Runnable alertWatchdog;
    private int alertRevision;
    private int lastKnownRawManeuverType = -1;
    private boolean navigationDistanceKnown;
    private boolean guidanceUnavailable = true;
    private long latestGuidanceIngressSequence = -1L;
    private long latestGuidanceControlSequence = -1L;
    private String guidanceUnavailableReason = "";
    private int repeatedGuidanceUnavailableCount;
    private Runnable frameSilenceCheck;
    private Runnable healthProbeTimeout;
    private long lastDirectActivityMs;
    private boolean healthProbeInFlight;
    private int healthProbeSequence;
    private final TemplateRefreshGate templateRefreshGate = new TemplateRefreshGate();
    private Mode mode = Mode.CLUSTER;

    public WazeDirectChannel(Context context, Listener listener) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.listener = Objects.requireNonNull(listener, "listener");
        RuntimeIncidentRecorder.initialize(this.context);
        wazeAlertsEnabled = HudPrefs.isWazeAlertsEnabled(this.context);
        channelThread.start();
        channelHandler = new Handler(channelThread.getLooper());
    }

    private boolean maneuverLightSupported;
    private volatile long lightTripInputs, lightTimeInputs, lightTemplateInputs;
    private long lightDiagnosticAt;
    private String lastLightAvailability = "";

    public void start(String reason) {
        start(reason, Mode.CLUSTER);
    }

    public void start(String reason, Mode requestedMode) {
        Mode selected = requestedMode == null ? Mode.CLUSTER : requestedMode;
        runOnChannel(() -> startOnChannel(reason, selected));
    }

    /** Applies the authoritative fresh-route decision already made by the lifecycle store. */
    void openAcceptedFreshRoute(String reason, long bridgeGeneration) {
        postTripControl(-1, null, false, ingress -> {
            discardTripStateThrough(ingress.sequence);
            if (bridgeGeneration > terminalBridgeGeneration) {
                terminalBridgeGeneration = bridgeGeneration;
            }
            rearmRouteTerminal("accepted_fresh_route:" + safeText(reason));
            // A new accepted route can leave a cached listener frame even when this
            // channel already considers guidance unavailable from the prior route.
            guidanceUnavailableReason = "";
            invalidateGuidance(ingress, "accepted_fresh_route:" + safeText(reason));
        });
    }

    /** Applies a lifecycle terminal to callbacks that did not reach Waze's
     * navigation host (for example an observer-only state transition). */
    void noteRouteTerminalGeneration(String reason, long bridgeGeneration) {
        postTripControl(-1, null, false, ingress -> {
            discardTripStateThrough(ingress.sequence);
            if (bridgeGeneration > terminalBridgeGeneration) {
                terminalBridgeGeneration = bridgeGeneration;
            }
            latchRouteTerminal("lifecycle:" + safeText(reason));
        });
    }

    public void stop(String reason) {
        runOnChannel(() -> suspendOnChannel(reason));
    }

    void prepareSurfaceHandoff(String reason) {
        runOnChannel(() -> {
            if (!active || suspended || mode != Mode.MAIN_SURFACE || carHost == null) return;
            carHost.appHost.prepareSurfaceHandoff(reason);
        });
    }

    public void hardStop(String reason) {
        runOnChannel(() -> hardStopOnChannel(reason));
    }

    boolean isActive() {
        return active && !suspended;
    }

    public void shutdown(String reason) {
        runOnChannel(() -> {
            if (shutdown) return;
            shutdown = true;
            hardStopOnChannel(reason);
            channelThread.quitSafely();
        });
    }

    public boolean isHandshakeAvailable() {
        return handshakeAvailable;
    }

    int sessionGeneration() {
        return sessionGeneration;
    }

    long latestIngressSequence() {
        synchronized (tripStateLock) {
            return navigationIngressSequence;
        }
    }

    public void onWazeAlertsPreferenceChanged(boolean enabled) {
        wazeAlertsEnabled = enabled;
        runOnChannel(() -> {
            if (enabled || !alert.isActive()) return;
            clearAlert(false, "alerts_disabled");
            DirectTbtFrame frame = navigationFrame.withAlertOverlay(alert);
            int callbackGeneration = sessionGeneration;
            long guidanceSequence = latestGuidanceIngressSequence;
            callback(() -> listener.onAlertCleared(
                    OWNER_PACKAGE, callbackGeneration, frame, guidanceSequence,
                    "alerts_disabled"));
        });
    }

    private void startOnChannel(String reason, Mode requestedMode) {
        if (shutdown) {
            log("start ignored after shutdown: " + safeText(reason));
            return;
        }
        WazeStartAdmission.Permit permit = WazeStartCoordinator.beforeBind(context, false, reason);
        if ((binding || bound)
                && !WazeStartAdmission.PROCESS.isCurrent(connectionPermit)) {
            hardStopOnChannel("admission-invalidated:" + safeText(reason));
        }
        if (permit == null) {
            waitForAdmission(reason);
            return;
        }
        boolean retainCurrentPermit = active && mode == requestedMode
                && connectionPermit != null
                && connectionPermit.epoch == permit.epoch
                && WazeStartAdmission.PROCESS.isCurrent(connectionPermit);
        if (!retainCurrentPermit) connectionPermit = permit;
        if (active && mode != requestedMode) {
            switchModeOnChannel(requestedMode, reason);
            return;
        }
        mode = requestedMode;
        if (active) {
            if (suspended) {
                resumeOnChannel(reason);
                return;
            }
            log("start ignored while active: " + safeText(reason));
            return;
        }
        active = true;
        suspended = false;
        generation++;
        sessionGeneration++;
        try {
            maneuverLightSupported = "5.25.0.1".equals(
                    context.getPackageManager().getPackageInfo(OWNER_PACKAGE, 0).versionName);
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException error) {
            maneuverLightSupported = false;
            log("maneuver light Waze version unavailable: " + error);
        }
        attemptedBind = false;
        prepareRouteStart(reason);
        log("start generation=" + generation + " reason=" + startReason);
        connectWaze(generation);
    }

    private void switchModeOnChannel(Mode requestedMode, String reason) {
        int oldGeneration = generation;
        cancelRebind();
        cancelAlertWatchdog();
        cancelDirectHealth();
        setHandshakeUnavailable("mode-switch:" + safeText(reason), false);
        endNavigation("mode-switch:" + safeText(reason), false);
        pauseAndStopSession(oldGeneration, "mode-switch:" + safeText(reason));
        releaseBinding(connection);
        clearSessionState();
        mode = requestedMode;
        active = true;
        suspended = false;
        generation++;
        sessionGeneration++;
        prepareRouteStart(reason);
        log("mode switched mode=" + mode + " generation=" + generation
                + " reason=" + safeText(reason));
        connectWaze(generation);
    }

    private void resumeOnChannel(String reason) {
        suspended = false;
        sessionGeneration++;
        prepareRouteStart(reason);
        log("resume generation=" + generation + " reason=" + startReason);
        if (carApp != null && bound) {
            if (connection != null) connection.permit = connectionPermit;
            try {
                startSession(generation);
            } catch (Throwable t) {
                sessionFailure(generation, "resume_session_exception", t);
            }
        } else if (!binding && !bound) {
            connectWaze(generation);
        }
    }

    private void prepareRouteStart(String reason) {
        resetTripState();
        templateRefreshGate.reset();
        startReason = safeText(reason);
        routeTiming = null;
        if (mode == Mode.CLUSTER) {
            routeTiming = WazeRouteTiming.claimForDirect(SystemClock.elapsedRealtime());
            if (routeTiming != null) {
                routeTiming.markDirectStart(
                        SystemClock.elapsedRealtime(), sessionGeneration, reason);
                log(routeTiming.directLine("direct_start"));
            }
        }
        unavailableBindFailureReported = false;
        bindDeferredReason = "";
        routingSequence = 0;
        navigationFrame = DirectTbtFrame.empty();
        lastKnownRawManeuverType = -1;
        navigationDistanceKnown = false;
        guidanceUnavailable = true;
        guidanceUnavailableReason = "";
        repeatedGuidanceUnavailableCount = 0;
        alert = DirectTbtFrame.AlertOverlay.inactive();
        maneuverIcons.clear();
    }

    private void suspendOnChannel(String reason) {
        String stopReason = safeText(reason);
        if (!active || suspended) {
            setHandshakeUnavailable("suspended:" + stopReason, false);
            return;
        }

        int oldGeneration = generation;
        suspended = true;
        cancelRebind();
        cancelAlertWatchdog();
        cancelDirectHealth();
        templateRefreshGate.reset();
        setHandshakeUnavailable("suspended:" + stopReason, false);
        endNavigation("suspended:" + stopReason, false);
        pauseAndStopSession(oldGeneration, stopReason);
        bindDeferredReason = "";
        log("suspended reason=" + stopReason + " bindingRetained=" + bound);
    }

    private void hardStopOnChannel(String reason) {
        String stopReason = safeText(reason);
        templateRefreshGate.reset();
        if (!active) {
            setHandshakeUnavailable("hard-stopped:" + stopReason, false);
            return;
        }

        int oldGeneration = generation;
        active = false;
        suspended = false;
        generation++;
        sessionGeneration++;
        cancelRebind();
        cancelAlertWatchdog();
        cancelDirectHealth();
        setHandshakeUnavailable("hard-stopped:" + stopReason, false);
        endNavigation("hard-stopped:" + stopReason, false);
        pauseAndStopSession(oldGeneration, stopReason);
        releaseBinding(connection);
        clearSessionState();
        bindDeferredReason = "";
        log("hard stopped reason=" + stopReason);
    }

    private void pauseAndStopSession(int expectedGeneration, String reason) {
        ICarApp app = carApp;
        boolean pause = resumed;
        boolean stop = appStarted;
        resumed = false;
        appStarted = false;
        if (app == null || (!pause && !stop)) return;
        try {
            if (pause) app.onAppPause(new DoneCallback(expectedGeneration, "onAppPause", null));
            if (stop) app.onAppStop(new DoneCallback(expectedGeneration, "onAppStop", null));
            log("session lifecycle stopped pause=" + pause + " stop=" + stop
                    + " reason=" + safeText(reason));
        } catch (Throwable t) {
            log("lifecycle stop failed: " + t);
        }
    }

    private void connectWaze(int expectedGeneration) {
        if (!isCurrent(expectedGeneration) || suspended || binding || bound) return;

        if (!WazeStartAdmission.PROCESS.isCurrent(connectionPermit)) {
            waitForAdmission("invalidated:" + startReason);
            return;
        }
        connectionPermit = WazeStartCoordinator.beforeBind(context, attemptedBind, startReason);
        if (connectionPermit == null) {
            waitForAdmission(startReason);
            return;
        }

        if (deferBindIfNeeded(expectedGeneration)) return;

        CarHost nextHost = new CarHost(expectedGeneration);
        Connection nextConnection = new Connection(expectedGeneration);
        Intent intent = new Intent(CAR_APP_ACTION).setComponent(WAZE_SERVICE);
        SessionInfo sessionInfo = mode == Mode.MAIN_SURFACE
                ? SessionInfo.DEFAULT_SESSION_INFO
                : new SessionInfo(SessionInfo.DISPLAY_TYPE_CLUSTER, "cluster");
        SessionInfoIntentEncoder.encode(sessionInfo, intent);

        carHost = nextHost;
        connection = nextConnection;
        binding = true;
        if (routeTiming != null) {
            routeTiming.markBindRequest(SystemClock.elapsedRealtime());
            routeTiming.markBindStart(SystemClock.elapsedRealtime());
        }
        try {
            attemptedBind = true;
            bound = context.bindService(intent, nextConnection, Context.BIND_AUTO_CREATE);
            binding = bound;
            if (routeTiming != null) {
                routeTiming.markBindResult(SystemClock.elapsedRealtime(), bound);
                log(routeTiming.directLine("bind_result"));
            }
            if (bound) {
                log("bind result=true component=" + WAZE_SERVICE.flattenToShortString()
                        + " mode=" + mode);
                scheduleBindCallbackTimeout(expectedGeneration, nextConnection);
            } else {
                releaseBinding(nextConnection);
                carHost = null;
                if (deferBindIfNeeded(expectedGeneration)) return;
                reportBindUnavailable(
                        "bind result=false component=" + WAZE_SERVICE.flattenToShortString(),
                        "bind_failed");
                scheduleRebind(expectedGeneration);
            }
        } catch (Throwable t) {
            if (routeTiming != null) {
                routeTiming.markBindResult(SystemClock.elapsedRealtime(), false);
                log(routeTiming.directLine("bind_exception"));
            }
            releaseBinding(nextConnection);
            carHost = null;
            if (deferBindIfNeeded(expectedGeneration)) return;
            reportBindUnavailable("bind failed: " + t, "bind_exception");
            scheduleRebind(expectedGeneration);
        }
    }

    private boolean deferBindIfNeeded(int expectedGeneration) {
        String deferredReason = wazeBindDeferralReason();
        if (deferredReason.isEmpty()) {
            if (!bindDeferredReason.isEmpty()) {
                log("direct_bind_released previous_reason=" + bindDeferredReason);
                bindDeferredReason = "";
            }
            return false;
        }
        if (!deferredReason.equals(bindDeferredReason)) {
            bindDeferredReason = deferredReason;
            log("direct_bind_deferred reason=" + deferredReason
                    + " package_stopped=" + "package_stopped".equals(deferredReason));
        }
        scheduleRebind(expectedGeneration);
        return true;
    }

    private String wazeBindDeferralReason() {
        PackageManager packageManager = context.getPackageManager();
        if (packageManager == null) return "package_manager_missing";
        ApplicationInfo applicationInfo;
        try {
            applicationInfo = packageManager.getApplicationInfo(WAZE_SERVICE.getPackageName(), 0);
        } catch (PackageManager.NameNotFoundException e) {
            return "package_missing";
        }
        ServiceInfo serviceInfo;
        try {
            serviceInfo = packageManager.getServiceInfo(WAZE_SERVICE, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return "service_missing";
        }
        return bindDeferralReason(
                true,
                applicationInfo.enabled,
                true,
                serviceInfo.enabled,
                (applicationInfo.flags & ApplicationInfo.FLAG_STOPPED) != 0);
    }

    static String bindDeferralReason(boolean packagePresent, boolean packageEnabled,
                                     boolean servicePresent, boolean serviceEnabled,
                                     boolean packageStopped) {
        if (!packagePresent) return "package_missing";
        if (!packageEnabled) return "package_disabled";
        if (!servicePresent) return "service_missing";
        if (!serviceEnabled) return "service_disabled";
        if (packageStopped) return "package_stopped";
        return "";
    }

    private void onConnected(int expectedGeneration, Connection source,
                             ComponentName name, IBinder binder) {
        WazeStartCoordinator.refreshRuntime(context);
        if (!isCurrent(expectedGeneration) || source != connection || suspended
                || !WazeStartAdmission.PROCESS.isCurrent(source.permit)) {
            boolean currentConnection = source == connection;
            releaseBinding(source);
            if (currentConnection) waitForAdmission("late-connection");
            return;
        }
        binding = false;
        bound = true;
        cancelBindCallbackTimeout(source);
        unavailableBindFailureReported = false;
        carApp = ICarApp.Stub.asInterface(binder);
        if (routeTiming != null) {
            routeTiming.markCarAppConnected(SystemClock.elapsedRealtime());
            log(routeTiming.directLine("car_app_connected"));
        }
        log("connected component=" + name.flattenToShortString());
        try {
            carApp.getAppInfo(new DoneCallback(
                    expectedGeneration, "getAppInfo",
                    response -> onAppInfo(expectedGeneration, response)));
        } catch (Throwable t) {
            sessionFailure(expectedGeneration, "get_app_info_exception", t);
        }
    }

    private void onAppInfo(int expectedGeneration, Bundleable response) throws Exception {
        Object value = response == null ? null : response.get();
        if (!(value instanceof AppInfo)) {
            throw new IllegalStateException("Expected AppInfo, got " + value);
        }
        AppInfo info = (AppInfo) value;
        int hostLatest = CarAppApiLevels.getLatest();
        int negotiated = Math.min(info.getLatestCarAppApiLevel(), hostLatest);
        if (negotiated < info.getMinCarAppApiLevel()) {
            throw new IllegalStateException("No shared Car App API level");
        }
        log("app info min=" + info.getMinCarAppApiLevel()
                + " latest=" + info.getLatestCarAppApiLevel()
                + " negotiated=" + negotiated);
        HandshakeInfo handshake = new HandshakeInfo(context.getPackageName(), negotiated);
        carApp.onHandshakeCompleted(Bundleable.create(handshake),
                new DoneCallback(expectedGeneration, "handshake", ignored -> {
                    createSession(expectedGeneration);
                }));
    }

    private void createSession(int expectedGeneration) throws Exception {
        ICarApp app = requireCarApp();
        app.onAppCreate(carHost, new Intent(), surfaceConfiguration(),
                new DoneCallback(expectedGeneration, "onAppCreate",
                        ignored -> startSession(expectedGeneration)));
    }

    private Configuration surfaceConfiguration() {
        int displayId = mode == Mode.MAIN_SURFACE ? WazeSurfaceActivity.activeDisplayId() : -1;
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        android.view.Display display = manager == null ? null : manager.getDisplay(displayId);
        Context displayContext = display == null ? context : context.createDisplayContext(display);
        return new Configuration(displayContext.getResources().getConfiguration());
    }

    private void startSession(int expectedGeneration) throws Exception {
        requireCarApp().onAppStart(new DoneCallback(
                expectedGeneration, "onAppStart", ignored -> {
                    appStarted = true;
                    if (suspended) {
                        pauseAndStopSession(expectedGeneration, "suspended-during-start");
                        return;
                    }
                    requireCarApp().onAppResume(new DoneCallback(
                            expectedGeneration, "onAppResume",
                            resumedValue -> onResumed(expectedGeneration)));
                }));
    }

    private void onResumed(int expectedGeneration) throws Exception {
        resumed = true;
        if (suspended) {
            pauseAndStopSession(expectedGeneration, "suspended-during-resume");
            return;
        }
        log("session resumed");
        carHost.appHost.setInvalidateCallback(() -> fetchTemplate(expectedGeneration));
        requireCarApp().getManager("app", new DoneCallback(
                expectedGeneration, "getManager:app",
                response -> onAppManager(expectedGeneration, response)));
    }

    private void onAppManager(int expectedGeneration, Bundleable response) throws Exception {
        Object value = response == null ? null : response.get();
        if (value instanceof IAppManager) {
            appManager = (IAppManager) value;
        } else if (value instanceof IBinder) {
            appManager = IAppManager.Stub.asInterface((IBinder) value);
        } else {
            throw new IllegalStateException("Unexpected app manager " + value);
        }
        if (suspended) return;
        setHandshakeAvailable("session_ready:" + startReason);
        if (routeTiming != null) {
            routeTiming.markSessionReady(SystemClock.elapsedRealtime());
            log(routeTiming.directLine("session_ready"));
        }
        fetchTemplate(expectedGeneration);
    }

    private void fetchTemplate(int expectedGeneration) {
        if (!isCurrent(expectedGeneration) || suspended || appManager == null) return;
        TemplateRefreshGate.Request request = templateRefreshGate.begin();
        if (request == null) return;
        startTemplateRequest(expectedGeneration, request);
    }

    private void startTemplateRequest(int expectedGeneration,
                                       TemplateRefreshGate.Request request) {
        WazeStartAdmission.Permit expectedPermit = connectionPermit;
        long surfaceRevision = carHost == null || !carHost.appHost.surfaceDelivered
                ? -1 : carHost.appHost.surfaceDeliveryRevision;
        long recenterRequest = carHost == null ? 0
                : carHost.appHost.panState.recenterControlsRequest();
        try {
            appManager.getTemplate(new DoneCallback(
                    expectedGeneration, "getTemplate",
                    null,
                    () -> completeTemplateRequest(
                            expectedGeneration, expectedPermit, request),
                    (response, ingress) -> {
                        onTemplate(expectedGeneration, response, ingress, surfaceRevision, recenterRequest);
                        recordTemplateResponse("getTemplate");
                    }));
        } catch (Throwable t) {
            sessionFailure(expectedGeneration, "get_template_exception", t);
            completeTemplateRequest(expectedGeneration, expectedPermit, request);
        }
    }

    private void completeTemplateRequest(int expectedGeneration,
                                         WazeStartAdmission.Permit expectedPermit,
                                         TemplateRefreshGate.Request request) {
        TemplateRefreshGate.Request followUp = templateRefreshGate.complete(request);
        if (followUp == null) return;
        if (!isCurrent(expectedGeneration) || suspended || appManager == null
                || expectedPermit != connectionPermit
                || !WazeStartAdmission.PROCESS.isCurrent(expectedPermit)) {
            templateRefreshGate.reset();
            return;
        }
        startTemplateRequest(expectedGeneration, followUp);
    }

    private void onTemplate(int expectedGeneration, Bundleable response,
            IngressStamp ingress, long surfaceRevision, long recenterRequest) throws Exception {
        ingress.diagnostic.normalizing(SystemClock.elapsedRealtime());
        try { parseTemplate(expectedGeneration, response, ingress, surfaceRevision, recenterRequest); }
        finally {
            if (ingress.diagnostic.normalizationEnd < 0) {
                ingress.diagnostic.normalized(SystemClock.elapsedRealtime());
            }
        }
    }

    private void parseTemplate(int expectedGeneration, Bundleable response,
            IngressStamp ingress, long surfaceRevision, long recenterRequest) throws Exception {
        if (suspended) return;
        Object value = response == null ? null : response.get();
        if (!(value instanceof TemplateWrapper)) {
            log("unexpected template wrapper=" + typeName(value));
            return;
        }
        Template template = ((TemplateWrapper) value).getTemplate();
        if (mode == Mode.MAIN_SURFACE && carHost != null
                && carHost.appHost.surfaceDelivered
                && surfaceRevision == carHost.appHost.surfaceDeliveryRevision) {
            carHost.appHost.updateMapControls(template, recenterRequest);
        }
        if (!(template instanceof NavigationTemplate)) {
            log("template=" + typeName(template));
            return;
        }
        NavigationTemplate.NavigationInfo info =
                ((NavigationTemplate) template).getNavigationInfo();
        if (!(info instanceof RoutingInfo)) {
            log("navigation info=" + typeName(info));
            if (info == null) {
                invalidateGuidance(ingress, "navigation_info_missing");
            }
            return;
        }
        RoutingInfo routing = (RoutingInfo) info;
        int sequence = ++routingSequence;
        if (routing.isLoading()) {
            invalidateGuidance(ingress, "routing_info_loading");
            return;
        }
        Step current = routing.getCurrentStep();
        int routingState = (current == null ? 0 : 1) | (routing.getNextStep() == null ? 0 : 2);
        boolean changed = loggedRoutingGeneration != sessionGeneration || routingState != loggedRoutingState;
        if (AppEventLogger.routine(context, "waze_routing") || changed) {
            log("routing sequence=" + sequence + " current=" + (current != null)
                    + " next=" + (routing.getNextStep() != null));
        }
        if (changed) loggedNextRaw = Integer.MIN_VALUE;
        loggedRoutingGeneration = sessionGeneration;
        loggedRoutingState = routingState;
        if (current == null) {
            invalidateGuidance(ingress, "routing_current_step_missing");
        } else {
            Distance distance = routing.getCurrentDistance();
            if (distance == null) {
                invalidateGuidance(ingress, "routing_current_distance_missing");
                return;
            }
            WazeStepData step = WazeStepData.from(current);
            ingress.diagnostic.normalized(SystemClock.elapsedRealtime());
            mergeTripUpdate(expectedGeneration, connectionPermit,
                    new WazeTripStateQueue.Update<>(ingress.sequence,
                            ingress.elapsedTimeMs, true, step, true,
                            meters(distance), true,
                            step.rawType, step.lanes.hasGuidance, false, null,
                            lightUpdate(step, meters(distance), ingress.elapsedTimeMs)));
        }
        logNextStep(routing.getNextStep(), sequence);
    }

    private void onBindingLost(int expectedGeneration, Connection source, String reason) {
        if (!isCurrent(expectedGeneration) || source != connection) return;
        boolean wasSuspended = suspended;
        log("binding lost: " + reason);
        releaseBinding(source);
        generation++;
        sessionGeneration++;
        setHandshakeUnavailable(reason, false);
        unavailableBindFailureReported = true;
        endNavigation(reason, false);
        clearSessionState();
        if (wasSuspended) {
            active = false;
            suspended = false;
            log("binding lost while suspended; rebind deferred until next route");
            return;
        }
        scheduleRebind(generation);
    }

    private void sessionFailure(int expectedGeneration, String reason, Throwable error) {
        if (!isCurrent(expectedGeneration)) return;
        log(reason + ": " + error);
        Connection source = connection;
        if (source != null) {
            onBindingLost(expectedGeneration, source, reason);
        } else {
            templateRefreshGate.reset();
            generation++;
            sessionGeneration++;
            unavailableBindFailureReported = true;
            setHandshakeUnavailable(reason, true);
            scheduleRebind(generation);
        }
    }

    private void scheduleRebind(int expectedGeneration) {
        cancelRebind();
        rebindRunnable = () -> {
            rebindRunnable = null;
            connectWaze(expectedGeneration);
        };
        channelHandler.postDelayed(rebindRunnable, REBIND_DELAY_MS);
    }

    private void scheduleBindCallbackTimeout(
            int expectedGeneration,
            Connection source) {
        cancelBindCallbackTimeout(null);
        bindCallbackTimeout = () -> {
            bindCallbackTimeout = null;
            if (!isCurrent(expectedGeneration)
                    || source != connection
                    || !binding
                    || !bound) {
                return;
            }
            onBindingLost(expectedGeneration, source, "bind_callback_timeout");
        };
        channelHandler.postDelayed(bindCallbackTimeout, BIND_CALLBACK_TIMEOUT_MS);
    }

    private void cancelBindCallbackTimeout(Connection source) {
        if (source != null && source != connection) return;
        if (bindCallbackTimeout == null) return;
        channelHandler.removeCallbacks(bindCallbackTimeout);
        bindCallbackTimeout = null;
    }

    private void reportBindUnavailable(String message, String reason) {
        if (unavailableBindFailureReported) return;
        unavailableBindFailureReported = true;
        log(message);
        setHandshakeUnavailable(reason, true);
    }

    private void cancelRebind() {
        if (rebindRunnable == null) return;
        channelHandler.removeCallbacks(rebindRunnable);
        rebindRunnable = null;
    }

    private void releaseBinding(Connection source) {
        if (source != null) {
            try {
                context.unbindService(source);
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (source == connection) {
            cancelBindCallbackTimeout(source);
            connection = null;
            binding = false;
            bound = false;
        }
    }

    private void clearSessionState() {
        lastLightAvailability = "";
        resetTripState();
        templateRefreshGate.reset();
        if (carHost != null) carHost.appHost.clearSurfaceSession("session-cleared");
        carApp = null;
        appManager = null;
        carHost = null;
        appStarted = false;
        resumed = false;
        routingSequence = 0;
        maneuverIcons.clear();
        navigationFrame = DirectTbtFrame.empty();
        lastKnownRawManeuverType = -1;
        navigationDistanceKnown = false;
        guidanceUnavailable = true;
        guidanceUnavailableReason = "";
        repeatedGuidanceUnavailableCount = 0;
        alert = DirectTbtFrame.AlertOverlay.inactive();
        alertRevision++;
        cancelAlertWatchdog();
        cancelDirectHealth();
    }

    private ICarApp requireCarApp() {
        if (carApp == null) throw new IllegalStateException("Waze binder is unavailable");
        return carApp;
    }

    private void setHandshakeAvailable(String reason) {
        if (suspended || handshakeAvailable) return;
        WazeStartAdmission.PROCESS.established(connectionPermit, false);
        handshakeAvailable = true;
        int callbackGeneration = sessionGeneration;
        callback(() -> listener.onHandshakeAvailable(
                OWNER_PACKAGE, callbackGeneration, reason));
        callback(() -> listener.onLiveness(
                OWNER_PACKAGE, callbackGeneration, "handshake:" + reason));
    }

    private void setHandshakeUnavailable(String reason, boolean force) {
        boolean changed = handshakeAvailable;
        handshakeAvailable = false;
        int callbackGeneration = sessionGeneration;
        if (changed || force) callback(() -> listener.onHandshakeUnavailable(
                OWNER_PACKAGE, callbackGeneration, reason));
    }

    private void beginNavigation(String reason) {
        if (suspended || navigationActive || terminalRouteLatched) {
            if (terminalRouteLatched) {
                log("navigation start rejected by terminal latch reason="
                        + safeText(reason));
            }
            return;
        }
        navigationActive = true;
        WazeStartAdmission.PROCESS.established(connectionPermit, true);
        maneuverIcons.clear();
        recordDirectActivity("navigation_started");
        int callbackGeneration = sessionGeneration;
        callback(() -> listener.onNavigationStarted(
                OWNER_PACKAGE, callbackGeneration, reason));
    }

    private void explicitNavigationStarted() {
        if (suspended) return;
        beginNavigation("waze_navigation_started");
    }

    private void rearmRouteTerminal(String reason) {
        acceptedRouteFrame = false;
        if (!terminalRouteLatched) return;
        terminalRouteLatched = false;
        log("route terminal latch cleared reason=" + reason);
    }

    private void latchRouteTerminal(String reason) {
        acceptedRouteFrame = false;
        if (terminalRouteLatched) return;
        terminalRouteLatched = true;
        log("route terminal latch set reason=" + reason);
    }

    private void handleNavigationEndHint(String reason, long ingressSequence) {
        // AndroidX guidance may end while the bridge keeps a replacement route active.
        if (WazeRouteLifecycleStore.isBridgeSupported(context)) {
            log("navigation end hint deferred to lifecycle bridge reason=" + safeText(reason));
            return;
        }
        discardTripStateThrough(ingressSequence);
        latchRouteTerminal(reason);
        endNavigation(reason);
    }

    private void endNavigation(String reason) {
        endNavigation(reason, true);
    }

    private void endNavigation(String reason, boolean notifyListener) {
        lastLightAvailability = "";
        if (carHost != null) carHost.appHost.finishRecenter(
                carHost.appHost.panState.pendingRecenter(), "navigation_end:" + safeText(reason));
        resetTripState();
        acceptedRouteFrame = false;
        cancelAlertWatchdog();
        cancelDirectHealth();
        alert = DirectTbtFrame.AlertOverlay.inactive();
        alertRevision++;
        navigationFrame = DirectTbtFrame.empty();
        lastKnownRawManeuverType = -1;
        navigationDistanceKnown = false;
        guidanceUnavailable = true;
        guidanceUnavailableReason = "";
        repeatedGuidanceUnavailableCount = 0;
        maneuverIcons.clear();
        if (!navigationActive) return;
        int routeGeneration = sessionGeneration;
        int callbackGeneration = notifyListener ? ++sessionGeneration : sessionGeneration;
        navigationActive = false;
        if (notifyListener) {
            callback(() -> listener.onNavigationEnded(
                    OWNER_PACKAGE, routeGeneration, callbackGeneration, reason));
        } else {
            log("navigation session cleared without route end reason=" + reason);
        }
    }

    private void invalidateGuidance(IngressStamp ingress, String reason) {
        if (ingress == null || !active || suspended || shutdown
                || ingress.sessionGeneration != sessionGeneration) return;
        discardTripStateThrough(ingress.sequence);
        if (ingress.sequence < latestGuidanceControlSequence) return;
        latestGuidanceControlSequence = ingress.sequence;
        if (ingress.sequence < latestGuidanceIngressSequence) {
            log("stale guidance invalidation ignored sequence=" + ingress.sequence
                    + " current=" + latestGuidanceIngressSequence
                    + " reason=" + safeText(reason));
            return;
        }

        loggedRoutingState = -1;
        preservedRaw = Integer.MIN_VALUE;
        boolean notifyListener = !guidanceUnavailable || guidanceUnavailableReason.isEmpty();
        String safeReason = safeText(reason);
        if (!guidanceUnavailable || guidanceUnavailableReason.isEmpty()) {
            log("guidance unavailable sequence=" + ingress.sequence
                    + " reason=" + safeReason);
            guidanceUnavailableReason = safeReason;
            repeatedGuidanceUnavailableCount = 0;
        } else if (safeReason.equals(guidanceUnavailableReason)) {
            repeatedGuidanceUnavailableCount++;
        } else {
            log("guidance remains unavailable sequence=" + ingress.sequence
                    + " reason=" + safeReason + " previous=" + guidanceUnavailableReason
                    + " repeated=" + repeatedGuidanceUnavailableCount);
            guidanceUnavailableReason = safeReason;
            repeatedGuidanceUnavailableCount = 0;
        }
        guidanceUnavailable = true;
        navigationFrame = navigationFrame.withoutGuidance();
        lastKnownRawManeuverType = -1;
        navigationDistanceKnown = false;
        maneuverIcons.clear();
        if (!"trip_current_distance_missing".equals(reason)) {
            emitManeuverReading(ingress.sequence, null);
        }
        if (notifyListener) {
            int callbackGeneration = sessionGeneration;
            callback(() -> listener.onGuidanceUnavailable(
                    OWNER_PACKAGE, callbackGeneration, ingress.sequence, safeReason));
        }
    }

    private void publishCurrentStep(
            WazeTripStateQueue.Snapshot<WazeStepData, DirectTbtFrame.TripMetrics> snapshot,
            String reason, long drainStartElapsedMs) {
        if (suspended) {
            log("route frame ignored while suspended source=" + reason);
            return;
        }
        if (terminalRouteLatched) {
            log("late route frame rejected source=" + reason);
            return;
        }
        if (!navigationActive) beginNavigation("frame_received:" + reason);
        if (snapshot.lightUpdated) {
            emitManeuverReading(snapshot.sequence, snapshot.lightReading);
        }
        DirectTbtFrame.TripMetrics selectedMetrics = snapshot.metrics == null
                ? navigationFrame.getTripMetrics() : snapshot.metrics;
        DirectTbtFrame next = frameFromStep(snapshot.step, snapshot.distanceMeters,
                selectedMetrics, snapshot.laneDisposition, snapshot.laneSource)
                .withSourceDistance(snapshot.distanceKnown && snapshot.distanceElapsedMs >= 0L
                        ? new DirectTbtFrame.SourceDistance(snapshot.distanceMeters,
                                snapshot.distanceElapsedMs) : null);
        navigationDistanceKnown = snapshot.distanceKnown;
        acceptedRouteFrame = true;
        latestGuidanceIngressSequence = Math.max(
                latestGuidanceIngressSequence, snapshot.guidanceSequence);
        if (guidanceUnavailable) {
            log("guidance restored sequence=" + snapshot.guidanceSequence
                    + (guidanceUnavailableReason.isEmpty() ? ""
                            : " after=" + guidanceUnavailableReason
                                    + " repeated=" + repeatedGuidanceUnavailableCount));
        }
        guidanceUnavailable = false;
        guidanceUnavailableReason = "";
        repeatedGuidanceUnavailableCount = 0;
        int nextRaw = snapshot.step.rawType;
        if (nextRaw >= 0) lastKnownRawManeuverType = nextRaw;
        boolean preserving = snapshot.laneDisposition == WazeTripStateQueue.LANES_PRESERVE
                && !next.hasLaneGuidance() && navigationFrame.hasLaneGuidance();
        if (!preserving) preservedRaw = Integer.MIN_VALUE;
        if (preserving) {
            next = next.withLanesFrom(navigationFrame);
            if (AppEventLogger.routine(context, "waze_lanes_preserved") || preservedRaw != next.getRawManeuverType())
                log("lanes preserved source=trip raw=" + next.getRawManeuverType());
            preservedRaw = next.getRawManeuverType();
        } else if (snapshot.laneDisposition == WazeTripStateQueue.LANES_CLEAR
                && navigationFrame.hasLaneGuidance()) {
            log("lanes cleared source=waze_ingress");
        }
        navigationFrame = next;
        recordDirectActivity("frame:" + reason);
        long renderFinishedElapsedMs = SystemClock.elapsedRealtime();
        WazeRouteTiming.Frame timing = beginTripFrameTiming(
                renderFinishedElapsedMs, reason, snapshot,
                drainStartElapsedMs, renderFinishedElapsedMs);
        emitFrame(reason, true, timing);
    }

    private DirectTbtFrame frameFromStep(
            WazeStepData step, int distanceMeters,
            DirectTbtFrame.TripMetrics tripMetrics, int laneDisposition,
            WazeStepData laneSource) {
        byte[] lanePng = new byte[0];
        List<DirectTbtFrame.Lane> lanes = Collections.emptyList();
        if (laneDisposition == WazeTripStateQueue.LANES_FROM_UPDATE
                && laneSource != null) {
            lanePng = renderIcon(laneSource.lanes.icon, "lanes");
            lanes = laneSource.lanes.mapped;
        }
        byte[] maneuverPng = renderIcon(step.maneuverIcon, "maneuver");
        if (step.rawType >= 0 && maneuverPng.length > 0) {
            maneuverIcons.put(step.rawType, new CachedManeuverIcon(step.roundaboutExit,
                    step.roundaboutExitDirection.getRawAngleDegrees(), maneuverPng));
        } else if (step.rawType >= 0) {
            CachedManeuverIcon cached = maneuverIcons.get(step.rawType);
            maneuverPng = cached == null ? new byte[0] : cached.bytesFor(step.roundaboutExit,
                    step.roundaboutExitDirection.getRawAngleDegrees());
        }

        return new DirectTbtFrame(step.rawType, step.amap, step.byd,
                distanceMeters, step.road, step.cue,
                step.road.isEmpty() ? step.cue : step.road, maneuverPng, lanePng,
                lanes, DirectTbtFrame.AlertOverlay.inactive(), tripMetrics)
                .withVehicleTbt(step.amapBroadcast, step.roundaboutExit,
                        step.roundaboutExitDirection.withSourceMode(mode.name()));
    }

    private void emitFrame(String reason) {
        emitFrame(reason, false);
    }

    private void emitFrame(String reason, boolean routeFrame) {
        emitFrame(reason, routeFrame, null);
    }

    private void emitFrame(String reason, boolean routeFrame,
            WazeRouteTiming.Frame suppliedTiming) {
        if (routeFrame) {
            alert = selectAlertOverlayCandidate(
                    alert, navigationFrame, navigationDistanceKnown);
        }
        DirectTbtFrame frame = navigationFrame.withAlertOverlay(alert);
        int callbackGeneration = sessionGeneration;
        long guidanceSequence = latestGuidanceIngressSequence;
        WazeRouteTiming.Frame timing = suppliedTiming != null ? suppliedTiming
                : routeTiming == null || !routeFrame ? null
                : routeTiming.beginFrame(SystemClock.elapsedRealtime(), reason);
        if (timing != null) timing.markListenerHandoff(SystemClock.elapsedRealtime());
        callback(() -> listener.onFrame(
                OWNER_PACKAGE, callbackGeneration, frame, guidanceSequence, reason, timing));
    }

    static boolean shouldUseRouteFrameDuringAlert(
            DirectTbtFrame routeFrame,
            boolean routeDistanceKnown,
            DirectTbtFrame.AlertOverlay alert) {
        if (routeFrame == null || alert == null || !alert.isActive()
                || !routeDistanceKnown || routeFrame.getRawManeuverType() < 0) {
            return false;
        }
        int nativeManeuver = routeFrame.getBydManeuver();
        if (nativeManeuver <= 0 || nativeManeuver == 99) return false;
        return !alert.isDistanceKnown()
                || routeFrame.getDistanceMeters() <= alert.getDistanceMeters();
    }

    static DirectTbtFrame.AlertOverlay selectAlertOverlayCandidate(
            DirectTbtFrame.AlertOverlay candidate,
            DirectTbtFrame routeFrame,
            boolean routeDistanceKnown) {
        if (candidate == null || !candidate.isActive()) {
            return candidate == null ? DirectTbtFrame.AlertOverlay.inactive() : candidate;
        }
        return candidate.withRouteFrame(
                shouldUseRouteFrameDuringAlert(routeFrame, routeDistanceKnown, candidate));
    }

    private void showAlert(Alert value) {
        if (suspended) return;
        String title = text(value.getTitle());
        String subtitle = text(value.getSubtitle());
        int distanceMeters = parseDistanceMeters(title + " " + subtitle);
        String displayText = subtitle.isEmpty() ? title : subtitle;
        byte[] icon = renderIcon(value.getIcon(), "alert");
        if (alert.isActive() && alert.getId() != value.getId()) {
            log("alert replaced oldId=" + alert.getId() + " newId=" + value.getId());
        }
        int revision = ++alertRevision;
        DirectTbtFrame.AlertOverlay next = DirectTbtFrame.AlertOverlay.active(
                value.getId(), distanceMeters, displayText, icon);
        alert = selectAlertOverlayCandidate(next, navigationFrame, navigationDistanceKnown);
        log("alert show revision=" + revision + " id=" + value.getId()
                + " distanceM=" + distanceMeters + " iconBytes=" + icon.length);
        emitFrame("alert_show");
        armAlertWatchdog(revision);
    }

    private void dismissAlert(int alertId) {
        if (!alert.isActive() || alert.getId() != alertId) {
            log("stale alert dismiss id=" + alertId
                    + " activeId=" + (alert.isActive() ? alert.getId() : -1));
            return;
        }
        clearAlert(true, "alert_dismiss");
    }

    private void clearAlert(boolean emit, String reason) {
        if (!alert.isActive()) return;
        long oldId = alert.getId();
        cancelAlertWatchdog();
        alertRevision++;
        alert = DirectTbtFrame.AlertOverlay.inactive();
        log("alert cleared id=" + oldId + " reason=" + reason);
        if (emit) emitFrame(reason);
    }

    private void armAlertWatchdog(int revision) {
        cancelAlertWatchdog();
        int expectedGeneration = generation;
        alertWatchdog = () -> {
            alertWatchdog = null;
            if (!isCurrent(expectedGeneration)
                    || !alert.isActive()
                    || alertRevision != revision) return;
            clearAlert(true, "alert_ttl_expired");
        };
        channelHandler.postDelayed(alertWatchdog, ALERT_TTL_MS);
        log("alert ttl refreshed revision=" + revision + " timeoutMs=" + ALERT_TTL_MS);
    }

    private void cancelAlertWatchdog() {
        if (alertWatchdog == null) return;
        channelHandler.removeCallbacks(alertWatchdog);
        alertWatchdog = null;
    }

    private void recordDirectActivity(String reason) {
        if (!navigationActive) return;
        boolean completedProbe = healthProbeInFlight;
        lastDirectActivityMs = SystemClock.elapsedRealtime();
        healthProbeInFlight = false;
        if (healthProbeTimeout != null) {
            channelHandler.removeCallbacks(healthProbeTimeout);
            healthProbeTimeout = null;
        }
        if (completedProbe) {
            log("health probe recovered reason=" + reason);
        }
        scheduleFrameSilenceCheck();
        int callbackGeneration = sessionGeneration;
        callback(() -> listener.onLiveness(
                OWNER_PACKAGE, callbackGeneration, reason));
    }

    private void recordTemplateResponse(String reason) {
        if (navigationActive) recordDirectActivity("template_response:" + reason);
    }

    private void scheduleFrameSilenceCheck() {
        if (!navigationActive || !active || shutdown) return;
        if (frameSilenceCheck != null) {
            channelHandler.removeCallbacks(frameSilenceCheck);
        }
        int expectedGeneration = generation;
        frameSilenceCheck = () -> {
            frameSilenceCheck = null;
            if (!isCurrent(expectedGeneration) || !navigationActive) return;
            long ageMs = SystemClock.elapsedRealtime() - lastDirectActivityMs;
            if (ageMs < FRAME_SILENCE_MS) {
                scheduleFrameSilenceCheck();
                return;
            }
            startHealthProbe(expectedGeneration, ageMs);
        };
        long delayMs = Math.max(1L,
                FRAME_SILENCE_MS - (SystemClock.elapsedRealtime() - lastDirectActivityMs));
        channelHandler.postDelayed(frameSilenceCheck, delayMs);
    }

    private void startHealthProbe(int expectedGeneration, long silenceMs) {
        if (!isCurrent(expectedGeneration) || !navigationActive || healthProbeInFlight) return;
        if (appManager == null) {
            sessionFailure(expectedGeneration, "health_probe_manager_missing",
                    new IllegalStateException("Waze app manager unavailable"));
            return;
        }
        healthProbeInFlight = true;
        int expectedProbe = ++healthProbeSequence;
        log("health probe start silenceMs=" + silenceMs + " sequence=" + expectedProbe);
        healthProbeTimeout = () -> {
            healthProbeTimeout = null;
            if (!isCurrent(expectedGeneration)
                    || !navigationActive
                    || !healthProbeInFlight
                    || healthProbeSequence != expectedProbe) return;
            sessionFailure(expectedGeneration, "health_probe_timeout",
                    new IllegalStateException("No getTemplate response in "
                            + HEALTH_PROBE_TIMEOUT_MS + "ms"));
        };
        channelHandler.postDelayed(healthProbeTimeout, HEALTH_PROBE_TIMEOUT_MS);
        fetchTemplate(expectedGeneration);
    }

    private void cancelDirectHealth() {
        if (frameSilenceCheck != null) {
            channelHandler.removeCallbacks(frameSilenceCheck);
            frameSilenceCheck = null;
        }
        if (healthProbeTimeout != null) {
            channelHandler.removeCallbacks(healthProbeTimeout);
            healthProbeTimeout = null;
        }
        lastDirectActivityMs = 0L;
        healthProbeInFlight = false;
        healthProbeSequence++;
    }

    static List<DirectTbtFrame.Lane> mapLanes(List<Lane> lanes) {
        if (lanes == null || lanes.isEmpty()) return Collections.emptyList();
        List<DirectTbtFrame.Lane> out = new ArrayList<>();
        for (Lane lane : lanes) {
            List<LaneDirection> directions = lane.getDirections();
            if (directions == null || directions.isEmpty()) return Collections.emptyList();
            int fullMask = 0;
            int selectedMask = 0;
            StringBuilder raw = new StringBuilder();
            for (LaneDirection direction : directions) {
                if (raw.length() > 0) raw.append('|');
                raw.append(direction.getShape()).append(':').append(direction.isRecommended());
                int category = laneCategory(direction.getShape());
                fullMask |= category;
                if (direction.isRecommended()) {
                    selectedMask |= category;
                }
            }
            int completeCode = DirectTbtFrame.Lane.instrumentCodeForMask(fullMask);
            // Do not shift physical lane positions by dropping an unsupported lane.
            if (completeCode < 0) return Collections.emptyList();
            int selectedCode = DirectTbtFrame.Lane.instrumentCodeForMask(selectedMask);
            int recommendationCode = selectedCode < 0
                    ? DirectTbtFrame.Lane.NO_RECOMMENDATION : selectedCode;
            out.add(new DirectTbtFrame.Lane(completeCode, recommendationCode, raw.toString()));
        }
        return out;
    }

    private void logNextStep(Step step, int sequence) {
        int raw = step == null ? -2 : step.getManeuver() == null ? -1 : step.getManeuver().getType();
        int lanes = step == null || step.getLanes() == null ? 0 : step.getLanes().size();
        CarText road = step == null ? null : step.getRoad();
        CarText cue = step == null ? null : step.getCue();
        if (!AppEventLogger.routine(context, "waze_next") && raw == loggedNextRaw && lanes == loggedNextLanes
                && java.util.Objects.equals(road, loggedNextRoad) && java.util.Objects.equals(cue, loggedNextCue)) return;
        loggedNextRaw = raw;
        loggedNextLanes = lanes;
        loggedNextRoad = road;
        loggedNextCue = cue;
        log("routing_next:" + sequence + (step == null ? " absent" : " rawType=" + raw
                + " road=" + text(road) + " cue=" + text(cue) + " lanes=" + lanes));
    }

    private byte[] renderIcon(CarIcon icon, String kind) {
        if (icon == null) return new byte[0];
        Bitmap bitmap = null;
        try {
            IconCompat compat = icon.getIcon();
            Drawable drawable = compat == null ? null : compat.loadDrawable(context);
            if (drawable == null) return new byte[0];
            int sourceWidth = drawable.getIntrinsicWidth() > 0
                    ? drawable.getIntrinsicWidth() : 80;
            int sourceHeight = drawable.getIntrinsicHeight() > 0
                    ? drawable.getIntrinsicHeight() : 80;
            float scale = Math.min(1f, MAX_ICON_DIMENSION_PX
                    / (float) Math.max(sourceWidth, sourceHeight));
            int width = Math.max(1, Math.round(sourceWidth * scale));
            int height = Math.max(1, Math.round(sourceHeight * scale));
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, width, height);
            drawable.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return new byte[0];
            byte[] bytes = out.toByteArray();
            if (AppEventLogger.routine(context, "waze.icon_rendered")) {
                log("icon rendered kind=" + kind + " bytes=" + bytes.length);
            }
            return bytes;
        } catch (Throwable t) {
            log("icon render failed kind=" + kind + ": " + t);
            return new byte[0];
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    static int parseDistanceMeters(String value) {
        Matcher matcher = ALERT_DISTANCE.matcher(safeText(value));
        if (!matcher.find()) return -1;
        try {
            double number = Double.parseDouble(matcher.group(1).replace(',', '.'));
            String unit = matcher.group(2).toLowerCase(Locale.ROOT);
            if (unit.equals("km") || unit.equals("\u043a\u043c")) number *= 1000d;
            else if (unit.equals("mi")) number *= 1609.344d;
            else if (unit.equals("yd")) number *= 0.9144d;
            else if (unit.equals("ft")) number *= 0.3048d;
            return Math.max(0, (int) Math.round(number));
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private void runOnChannel(Runnable action) {
        if (Thread.currentThread() == channelThread) action.run();
        else channelHandler.post(action);
    }

    private void postBinder(int expectedGeneration, Runnable action) {
        WazeStartAdmission.Permit expectedPermit = connectionPermit;
        channelHandler.post(() -> {
            if (isCurrent(expectedGeneration)
                    && WazeStartAdmission.PROCESS.isCurrent(expectedPermit)) action.run();
        });
    }

    private IngressStamp beginTripIngress(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit) {
        synchronized (tripStateLock) {
            if (!hasCurrentIngressIdentity(expectedGeneration, expectedPermit)) return null;
            IngressStamp ingress = new IngressStamp(++navigationIngressSequence,
                    SystemClock.elapsedRealtime(), System.currentTimeMillis(), expectedGeneration,
                    sessionGeneration, "Trip");
            pendingTripNormalizations.add(ingress.sequence);
            trackIngress(ingress);
            return ingress;
        }
    }

    private void postTripControl(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit, boolean requireCurrent,
            IngressControl action) {
        postTripControl(expectedGeneration, expectedPermit, requireCurrent, "control", action);
    }

    private void postTripControl(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit, boolean requireCurrent,
            String source, IngressControl action) {
        synchronized (tripStateLock) {
            IngressStamp ingress = new IngressStamp(++navigationIngressSequence,
                    SystemClock.elapsedRealtime(), System.currentTimeMillis(), expectedGeneration,
                    sessionGeneration, source);
            pendingTripControls.add(ingress.sequence);
            ingress.diagnostic.handlerPost = SystemClock.elapsedRealtime();
            trackIngress(ingress);
            boolean posted = channelHandler.post(() -> {
                ingress.diagnostic.actionStart = SystemClock.elapsedRealtime();
                ingress.diagnostic.stage = "control";
                try {
                    if (!requireCurrent || isCurrent(expectedGeneration)
                            && expectedPermit == connectionPermit
                            && WazeStartAdmission.PROCESS.isCurrent(expectedPermit)) {
                        action.run(ingress);
                    }
                } finally {
                    completeTripControl(ingress.sequence);
                }
            });
            if (!posted) {
                pendingTripControls.remove(ingress.sequence);
                ingressDiagnostics.remove(ingress.sequence);
                refreshOldestDiagnostic();
                scheduleTripStateDrainLocked();
            }
        }
    }

    private void completeTripControl(long sequence) {
        synchronized (tripStateLock) {
            pendingTripControls.remove(sequence);
            WazeRouteTiming.Ingress trace = ingressDiagnostics.get(sequence);
            if (trace != null && !trace.merged) ingressDiagnostics.remove(sequence);
            refreshOldestDiagnostic();
            scheduleTripStateDrainLocked();
        }
    }

    private void queueTripGuidanceUnavailable(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit, IngressStamp ingress, String reason,
            ManeuverTrafficLight.WazeUpdate light) {
        synchronized (tripStateLock) {
            if (!hasCurrentIngressIdentity(expectedGeneration, expectedPermit)
                    || suspended || ingress.sessionGeneration != sessionGeneration) return;
            pendingTripControls.add(ingress.sequence);
            ingress.diagnostic.handlerPost = SystemClock.elapsedRealtime();
            boolean posted = channelHandler.post(() -> {
                ingress.diagnostic.actionStart = SystemClock.elapsedRealtime();
                ingress.diagnostic.stage = "guidance_control";
                try {
                    if (hasCurrentIngressIdentity(expectedGeneration, expectedPermit)
                            && !suspended
                            && ingress.sessionGeneration == sessionGeneration) {
                        invalidateGuidance(ingress, reason);
                        if ("trip_current_distance_missing".equals(reason)
                                && ingress.sequence >= latestGuidanceControlSequence
                                && ingress.sequence >= latestGuidanceIngressSequence) {
                            synchronized (tripStateLock) {
                                pendingTripState.restoreControlLight(ingress.sequence, light);
                            }
                            emitManeuverReading(ingress.sequence, light == null ? null : light.reading);
                        }
                    }
                } finally {
                    completeTripControl(ingress.sequence);
                }
            });
            if (!posted) {
                pendingTripControls.remove(ingress.sequence);
                ingressDiagnostics.remove(ingress.sequence);
                refreshOldestDiagnostic();
                scheduleTripStateDrainLocked();
            }
        }
    }

    private void mergeTripUpdate(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit,
            WazeTripStateQueue.Update<WazeStepData, DirectTbtFrame.TripMetrics> update) {
        synchronized (tripStateLock) {
            if (!hasCurrentIngressIdentity(expectedGeneration, expectedPermit)) return;
            if (update.light != null) lightTemplateInputs++;
            boolean accepted = pendingTripState.merge(update);
            WazeRouteTiming.Ingress trace = ingressDiagnostics.get(update.sequence);
            if (trace != null) trace.merged = accepted;
            scheduleTripStateDrainLocked();
        }
    }

    private void finishTripIngress(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit, IngressStamp ingress,
            WazeTripStateQueue.Update<WazeStepData, DirectTbtFrame.TripMetrics> update) {
        synchronized (tripStateLock) {
            if (update != null && hasCurrentIngressIdentity(expectedGeneration, expectedPermit)) {
                ingress.diagnostic.merged = pendingTripState.merge(update);
            }
            pendingTripNormalizations.remove(ingress.sequence);
            if (!ingress.diagnostic.merged) ingressDiagnostics.remove(ingress.sequence);
            refreshOldestDiagnostic();
            scheduleTripStateDrainLocked();
        }
    }

    private void scheduleTripStateDrainLocked() {
        if (!pendingTripState.hasPending()) return;
        long newestPending = pendingTripState.newestPendingSequence();
        if (!pendingTripNormalizations.isEmpty()
                && pendingTripNormalizations.first() <= newestPending) {
            markIngressBlocked(newestPending, pendingTripNormalizations.first(), "older_normalization");
            return;
        }
        if (!pendingTripControls.isEmpty()
                && newestPending > pendingTripControls.first()) {
            markIngressBlocked(newestPending, pendingTripControls.first(), "older_control");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (!tripStateDrainScheduled) drainPostedElapsedMs = now;
        for (WazeRouteTiming.Ingress trace : ingressDiagnostics.headMap(newestPending, true).values()) {
            if (!trace.merged || "render_output".equals(trace.stage)) continue;
            if (trace.barrierRelease < 0) trace.barrierRelease = now;
            trace.drainPost = drainPostedElapsedMs;
            trace.blockingSequence = -1;
            trace.stage = "ready_queue";
        }
        if (tripStateDrainScheduled) return;
        tripStateDrainScheduled = channelHandler.post(tripStateDrain);
    }

    private void drainTripState() {
        WazeTripStateQueue.Snapshot<WazeStepData, DirectTbtFrame.TripMetrics> snapshot;
        long drainStartElapsedMs = SystemClock.elapsedRealtime();
        synchronized (tripStateLock) {
            tripStateDrainScheduled = false;
            long newestPending = pendingTripState.newestPendingSequence();
            if (!pendingTripNormalizations.isEmpty()
                    && pendingTripNormalizations.first() <= newestPending) return;
            if (!pendingTripControls.isEmpty()
                    && newestPending > pendingTripControls.first()) return;
            snapshot = pendingTripState.take();
        }
        if (snapshot == null) return;
        for (WazeRouteTiming.Ingress trace : ingressDiagnostics.headMap(snapshot.sequence, true).values()) {
            trace.stage = "render_output";
        }
        try {
            if (snapshot.stepUpdated || snapshot.laneUpdated) {
                publishCurrentStep(snapshot,
                        snapshot.stepUpdated
                                ? "waze_ingress:" + snapshot.sequence
                                : "waze_lanes:" + snapshot.sequence,
                        drainStartElapsedMs);
            } else if (snapshot.metricsUpdated) {
                if (snapshot.lightUpdated) emitManeuverReading(snapshot.sequence, snapshot.lightReading);
                navigationFrame = navigationFrame.withTripMetrics(snapshot.metrics);
                long renderFinishedElapsedMs = SystemClock.elapsedRealtime();
                WazeRouteTiming.Frame timing = beginTripFrameTiming(
                        renderFinishedElapsedMs, "trip_metrics_only", snapshot,
                        drainStartElapsedMs, renderFinishedElapsedMs);
                if (navigationActive || acceptedRouteFrame) {
                    recordDirectActivity("frame:trip_metrics_only");
                    emitFrame("trip_metrics_only", false, timing);
                } else if (snapshot.coalescedCount > 0 && timing != null) {
                    log(timing.directLine("coalesced_without_route"));
                }
            } else if (snapshot.lightUpdated) {
                emitManeuverReading(snapshot.sequence, snapshot.lightReading);
            }
        } catch (Throwable t) {
            log("trip drain failed sequence=" + snapshot.sequence + ": " + t);
        } finally {
            synchronized (tripStateLock) {
                pendingTripState.finishProcessing();
                ingressDiagnostics.headMap(snapshot.sequence, true).clear();
                refreshOldestDiagnostic();
                scheduleTripStateDrainLocked();
            }
        }
    }

    private WazeRouteTiming.Frame beginTripFrameTiming(long frameElapsedMs,
            String reason,
            WazeTripStateQueue.Snapshot<WazeStepData, DirectTbtFrame.TripMetrics> snapshot,
            long drainStartElapsedMs, long renderFinishedElapsedMs) {
        WazeRouteTiming owner = routeTiming == null ? ingressQueueTiming : routeTiming;
        WazeRouteTiming.Frame timing = owner.beginFrame(frameElapsedMs, reason);
        timing.markTripQueueIngress(snapshot.sequence, snapshot.ingressElapsedMs,
                snapshot.coalescedCount);
        timing.markIngressDetails(ingressDiagnostics.get(snapshot.sequence));
        timing.markTripDrainStart(drainStartElapsedMs);
        timing.markTripRenderEnd(renderFinishedElapsedMs);
        return timing;
    }

    private void resetTripState() {
        synchronized (tripStateLock) {
            long discardThrough = navigationIngressSequence;
            pendingTripState.resetThrough(discardThrough);
            pendingTripNormalizations.headSet(discardThrough, true).clear();
            ingressDiagnostics.headMap(discardThrough, true).clear();
            refreshOldestDiagnostic();
            tripStateDrainScheduled = false;
            channelHandler.removeCallbacks(tripStateDrain);
        }
    }

    private void discardTripStateThrough(long sequence) {
        synchronized (tripStateLock) {
            pendingTripState.discardThrough(sequence);
            pendingTripNormalizations.headSet(sequence, true).clear();
            ingressDiagnostics.headMap(sequence, true).clear();
            refreshOldestDiagnostic();
        }
    }

    private void trackIngress(IngressStamp ingress) {
        ingressDiagnostics.put(ingress.sequence, ingress.diagnostic);
        refreshOldestDiagnostic();
        RuntimeIncidentRecorder.watch(ingressWatch);
    }

    private void refreshOldestDiagnostic() {
        java.util.Map.Entry<Long, WazeRouteTiming.Ingress> first = ingressDiagnostics.firstEntry();
        oldestDiagnostic = first == null ? null : first.getValue();
        long latest = pendingTripState.newestPendingSequence();
        // Coalesced work needs the oldest deadline and selected frame timing, not a history of every arrival.
        for (WazeRouteTiming.Ingress trace : ingressDiagnostics.values()) {
            if (trace != oldestDiagnostic && trace.sequence != latest && trace.merged
                    && !pendingTripControls.contains(trace.sequence)
                    && !pendingTripNormalizations.contains(trace.sequence)
                    && !"render_output".equals(trace.stage)) ingressDiagnostics.remove(trace.sequence);
        }
    }

    private void markIngressBlocked(long through, long blocker, String stage) {
        for (WazeRouteTiming.Ingress trace : ingressDiagnostics.headMap(through, true).values()) {
            if (!trace.merged || "render_output".equals(trace.stage)) continue;
            trace.blockingSequence = blocker;
            trace.stage = stage;
            trace.barrierRelease = -1;
        }
    }

    private boolean hasCurrentIngressIdentity(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit) {
        return isCurrent(expectedGeneration) && expectedPermit == connectionPermit
                && WazeStartAdmission.PROCESS.isCurrent(expectedPermit);
    }

    /** Transport waiting must not manufacture a navigation terminal or start an idle retry. */
    private void waitForAdmission(String reason) {
        cancelRebind();
        cancelBindCallbackTimeout(null);
        if (binding) {
            releaseBinding(connection);
            clearSessionState();
        }
        if (!bound) {
            endNavigation("admission-wait", false);
            clearSessionState();
            setHandshakeUnavailable("admission-wait", false);
            active = false;
            generation++;
        }
        log("start waiting for evidence reason=" + safeText(reason));
        NavHudLiveSender.onWazeAdmissionWaiting(context, reason);
    }

    private boolean isCurrent(int expectedGeneration) {
        return active && !shutdown && generation == expectedGeneration;
    }

    private void callback(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
        }
    }

    private void log(String message) {
        callback(() -> listener.onLog(message));
    }

    private static String text(CarText value) {
        return value == null ? "" : value.toString();
    }

    private static String safeText(String value) {
        return value == null ? "" : value;
    }

    private static String typeName(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }

    static final class TemplateRefreshGate {
        private Request inFlight;
        private boolean pending;

        Request begin() {
            if (inFlight != null) {
                pending = true;
                return null;
            }
            inFlight = new Request();
            return inFlight;
        }

        Request complete(Request request) {
            if (request == null || request != inFlight) return null;
            if (!pending) {
                inFlight = null;
                return null;
            }
            pending = false;
            inFlight = new Request();
            return inFlight;
        }

        void reset() {
            inFlight = null;
            pending = false;
        }

        static final class Request {
        }
    }

    private static int meters(Distance distance) {
        if (distance == null) return 0;
        double value = distance.getDisplayDistance();
        switch (distance.getDisplayUnit()) {
            case Distance.UNIT_KILOMETERS:
            case Distance.UNIT_KILOMETERS_P1:
                return (int) Math.round(value * 1000d);
            case Distance.UNIT_MILES:
            case Distance.UNIT_MILES_P1:
                return (int) Math.round(value * 1609.344d);
            case Distance.UNIT_YARDS:
                return (int) Math.round(value * 0.9144d);
            case Distance.UNIT_FEET:
                return (int) Math.round(value * 0.3048d);
            default:
                return (int) Math.round(value);
        }
    }

    static DirectTbtFrame.TripMetrics destinationMetrics(
            List<TravelEstimate> estimates) {
        return destinationMetrics(estimates, System.currentTimeMillis());
    }

    static DirectTbtFrame.TripMetrics destinationMetrics(
            List<TravelEstimate> estimates, long sampleWallTimeMs) {
        if (estimates == null || estimates.isEmpty()) {
            return DirectTbtFrame.TripMetrics.empty();
        }
        DirectTbtFrame.TravelMetrics nextStop = travelMetrics(
                estimates.get(0), sampleWallTimeMs);
        DirectTbtFrame.TravelMetrics wholeRoute = estimates.size() > 1
                ? travelMetrics(estimates.get(estimates.size() - 1), sampleWallTimeMs)
                : DirectTbtFrame.TravelMetrics.unavailable();
        return new DirectTbtFrame.TripMetrics(nextStop, wholeRoute);
    }

    private static DirectTbtFrame.TravelMetrics travelMetrics(
            TravelEstimate estimate, long sampleWallTimeMs) {
        if (estimate == null) return DirectTbtFrame.TravelMetrics.unavailable();
        DateTimeWithZone arrival = estimate.getArrivalTimeAtDestination();
        long arrivalTimeMs = arrival == null ? -1L : arrival.getTimeSinceEpochMillis();
        int arrivalZoneOffsetSeconds = arrival == null
                ? DirectTbtFrame.TravelMetrics.UNKNOWN_ZONE_OFFSET_SECONDS
                : arrival.getZoneOffsetSeconds();
        long remainingSeconds = estimate.getRemainingTimeSeconds();
        Distance remainingDistance = estimate.getRemainingDistance();
        long remainingMeters = remainingDistance == null ? -1L : meters(remainingDistance);
        return new DirectTbtFrame.TravelMetrics(
                arrivalTimeMs, arrivalZoneOffsetSeconds,
                remainingSeconds, remainingMeters, sampleWallTimeMs);
    }

    private static final int LANE_STRAIGHT = 1;
    private static final int LANE_LEFT = 2;
    private static final int LANE_RIGHT = 4;
    private static final int LANE_U_LEFT = 8;
    private static final int LANE_U_RIGHT = 16;

    private static int laneCategory(int shape) {
        switch (shape) {
            case LaneDirection.SHAPE_NORMAL_LEFT:
            case LaneDirection.SHAPE_SHARP_LEFT:
            case LaneDirection.SHAPE_SLIGHT_LEFT:
                return LANE_LEFT;
            case LaneDirection.SHAPE_NORMAL_RIGHT:
            case LaneDirection.SHAPE_SHARP_RIGHT:
            case LaneDirection.SHAPE_SLIGHT_RIGHT:
                return LANE_RIGHT;
            case LaneDirection.SHAPE_U_TURN_LEFT:
                return LANE_U_LEFT;
            case LaneDirection.SHAPE_U_TURN_RIGHT:
                return LANE_U_RIGHT;
            case LaneDirection.SHAPE_STRAIGHT:
                return LANE_STRAIGHT;
            default:
                // Preserve the legacy consumer fallback: unknown AndroidX shapes
                // were emitted as straight Instrument lanes.
                return LANE_STRAIGHT;
        }
    }

    // Intermediate maneuver codes: 0 unknown; 2/3 normal left/right;
    // 4/5 slight or keep left/right; 6/7 sharp left/right; 8/19 U-turn left/right;
    // 9 straight/depart/name-change/unspecified-merge/ferry; 15 destination;
    // 22/25 clockwise/counter-clockwise roundabout.
    private static int mapWazeToAmap(int type) {
        switch (type) {
            case Maneuver.TYPE_TURN_NORMAL_LEFT:
            case Maneuver.TYPE_ON_RAMP_NORMAL_LEFT:
            case Maneuver.TYPE_FERRY_BOAT_LEFT:
            case Maneuver.TYPE_FERRY_TRAIN_LEFT:
                return 2;
            case Maneuver.TYPE_TURN_NORMAL_RIGHT:
            case Maneuver.TYPE_ON_RAMP_NORMAL_RIGHT:
            case Maneuver.TYPE_FERRY_BOAT_RIGHT:
            case Maneuver.TYPE_FERRY_TRAIN_RIGHT:
                return 3;
            case Maneuver.TYPE_KEEP_LEFT:
            case Maneuver.TYPE_TURN_SLIGHT_LEFT:
            case Maneuver.TYPE_ON_RAMP_SLIGHT_LEFT:
            case Maneuver.TYPE_OFF_RAMP_SLIGHT_LEFT:
            case Maneuver.TYPE_OFF_RAMP_NORMAL_LEFT:
            case Maneuver.TYPE_FORK_LEFT:
            case Maneuver.TYPE_MERGE_LEFT:
                return 4;
            case Maneuver.TYPE_KEEP_RIGHT:
            case Maneuver.TYPE_TURN_SLIGHT_RIGHT:
            case Maneuver.TYPE_ON_RAMP_SLIGHT_RIGHT:
            case Maneuver.TYPE_OFF_RAMP_SLIGHT_RIGHT:
            case Maneuver.TYPE_OFF_RAMP_NORMAL_RIGHT:
            case Maneuver.TYPE_FORK_RIGHT:
            case Maneuver.TYPE_MERGE_RIGHT:
                return 5;
            case Maneuver.TYPE_TURN_SHARP_LEFT:
            case Maneuver.TYPE_ON_RAMP_SHARP_LEFT:
                return 6;
            case Maneuver.TYPE_TURN_SHARP_RIGHT:
            case Maneuver.TYPE_ON_RAMP_SHARP_RIGHT:
                return 7;
            case Maneuver.TYPE_U_TURN_LEFT:
            case Maneuver.TYPE_ON_RAMP_U_TURN_LEFT:
                return 8;
            case Maneuver.TYPE_U_TURN_RIGHT:
            case Maneuver.TYPE_ON_RAMP_U_TURN_RIGHT:
                return 19;
            case Maneuver.TYPE_DESTINATION:
            case Maneuver.TYPE_DESTINATION_STRAIGHT:
            case Maneuver.TYPE_DESTINATION_LEFT:
            case Maneuver.TYPE_DESTINATION_RIGHT:
                return 15;
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_CW:
            case Maneuver.TYPE_ROUNDABOUT_EXIT_CW:
                return 22;
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_CCW:
            case Maneuver.TYPE_ROUNDABOUT_EXIT_CCW:
                return 25;
            case Maneuver.TYPE_DEPART:
            case Maneuver.TYPE_NAME_CHANGE:
            case Maneuver.TYPE_MERGE_SIDE_UNSPECIFIED:
            case Maneuver.TYPE_STRAIGHT:
            case Maneuver.TYPE_FERRY_BOAT:
            case Maneuver.TYPE_FERRY_TRAIN:
                return 9;
            default:
                return 0;
        }
    }

    private static int mapAmapToByd(int amap, RoundaboutExit exit) {
        switch (amap) {
            case 2:
            case 6:
                return 1;
            case 3:
            case 7:
                return 2;
            case 4:
                return 3;
            case 5:
                return 5;
            case 8:
                return 7;
            case 19:
                return 8;
            case 9:
                return 11;
            case 22:
            case 25:
                return HudManeuverMap.roundaboutToNative(amap, exit.getDirection());
            case 15:
                return 99;
            default:
                return 0;
        }
    }

    public interface Listener {
        void onHandshakeAvailable(String ownerPackage, int sessionGeneration, String reason);

        void onHandshakeUnavailable(String ownerPackage, int sessionGeneration, String reason);

        void onNavigationStarted(String ownerPackage, int sessionGeneration, String reason);

        void onFrame(String ownerPackage, int sessionGeneration,
                DirectTbtFrame frame, long guidanceSequence,
                String reason, WazeRouteTiming.Frame timing);

        void onGuidanceUnavailable(String ownerPackage, int sessionGeneration,
                long sequence, String reason);

        default void onManeuverReading(String ownerPackage, int sessionGeneration,
                long sequence, ManeuverTrafficLight.Reading reading) {}

        void onAlertCleared(String ownerPackage, int sessionGeneration,
                DirectTbtFrame frame, long guidanceSequence, String reason);

        void onNavigationEnded(String ownerPackage, int routeGeneration,
                int callbackGeneration, String reason);

        void onLiveness(String ownerPackage, int sessionGeneration, String reason);

        void onSurfaceReady(String ownerPackage, int sessionGeneration,
                long activityInstanceId, int displayId, long surfaceEpoch);

        void onSurfaceUnavailable(String ownerPackage, int sessionGeneration, String reason);

        void onLog(String message);
    }

    private final class Connection implements ServiceConnection {
        private final int expectedGeneration;
        private WazeStartAdmission.Permit permit;

        Connection(int expectedGeneration) {
            this.expectedGeneration = expectedGeneration;
            this.permit = connectionPermit;
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            runOnChannel(() -> onConnected(expectedGeneration, this, name, service));
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            runOnChannel(() -> onBindingLost(
                    expectedGeneration, this, "service_disconnected"));
        }

        @Override
        public void onBindingDied(ComponentName name) {
            runOnChannel(() -> onBindingLost(expectedGeneration, this, "binding_died"));
        }

        @Override
        public void onNullBinding(ComponentName name) {
            runOnChannel(() -> onBindingLost(expectedGeneration, this, "null_binding"));
        }
    }

    private final class CarHost extends ICarHost.Stub {
        private final int expectedGeneration;
        private final WazeStartAdmission.Permit expectedPermit;
        final NavigationHost navigationHost;
        final AppHost appHost;

        CarHost(int expectedGeneration) {
            this.expectedGeneration = expectedGeneration;
            expectedPermit = connectionPermit;
            navigationHost = new NavigationHost(expectedGeneration, expectedPermit);
            appHost = new AppHost(expectedGeneration);
            if (mode == Mode.MAIN_SURFACE) WazeSurfaceActivity.attachHostBridge(appHost);
        }

        @Override
        public int getInterfaceVersion() {
            return ICarHost.VERSION;
        }

        @Override
        public IBinder getHost(String type) {
            if (!isCurrent(expectedGeneration)) return null;
            postBinder(expectedGeneration, () -> log("get host type=" + type));
            if ("navigation".equals(type)) return navigationHost.asBinder();
            if ("app".equals(type)) return appHost.asBinder();
            return null;
        }

        @Override
        public void startCarApp(Intent intent) {
            postBinder(expectedGeneration, () -> log("start car app ignored"));
        }

        @Override
        public void finish() {
            postTripControl(expectedGeneration, expectedPermit, true, ingress -> {
                discardTripStateThrough(ingress.sequence);
                latchRouteTerminal("car_host_finish");
                endNavigation("car_host_finish");
            });
        }
    }

    private final class AppHost extends IAppHost.Stub
            implements WazeSurfaceActivity.HostBridge {
        private final int expectedGeneration;
        private Runnable invalidateCallback;
        private ISurfaceCallback surfaceCallback;
        private Surface surface;
        private int surfaceWidth;
        private int surfaceHeight;
        private int surfaceDpi;
        private long activityInstanceId;
        private int activityDisplayId = -1;
        private long activitySurfaceEpoch;
        private final Rect visibleArea = new Rect();
        private boolean surfaceDeliveryAttempted;
        private boolean surfaceDelivered;
        private boolean surfaceDeliveryPending;
        private long surfaceDeliveryRevision;
        private PanModeDelegate panModeDelegate;
        private OnClickDelegate recenterAction;
        private IconCompat recenterIcon;
        private Runnable recenterTimeout;
        private final WazeSurfacePanState panState = new WazeSurfacePanState();

        AppHost(int expectedGeneration) {
            this.expectedGeneration = expectedGeneration;
        }

        @Override
        public int getInterfaceVersion() {
            return IAppHost.VERSION;
        }

        void setInvalidateCallback(Runnable callback) {
            invalidateCallback = callback;
        }

        @Override
        public void setSurfaceCallback(ISurfaceCallback callback) {
            postBinder(expectedGeneration, () -> {
                if (surfaceCallback != callback && surfaceCallback != null) {
                    resetSurfaceDelivery("callback-replaced");
                }
                surfaceCallback = callback;
                log("surface callback present=" + (callback != null) + " mode=" + mode);
                deliverSurfaceIfReady();
            });
        }

        void clearSurfaceSession(String reason) {
            WazeSurfaceActivity.detachHostBridge(this);
            resetSurfaceDelivery(reason);
            surfaceCallback = null;
            surface = null;
            visibleArea.setEmpty();
            surfaceDeliveryAttempted = false;
            surfaceDelivered = false;
            panModeDelegate = null;
            recenterAction = null;
            recenterIcon = null;
            panState.request(false);
        }

        void prepareSurfaceHandoff(String reason) {
            resetSurfaceDelivery("display-handoff:" + safeText(reason));
            surface = null;
            visibleArea.setEmpty();
            surfaceDeliveryAttempted = false;
            surfaceDelivered = false;
            log("surface delivery reset for display handoff reason=" + safeText(reason));
        }

        @Override
        public void onSurfaceReady(Surface value, int width, int height, int dpi, Rect area,
                long instanceId, int displayId, long surfaceEpoch) {
            runOnChannel(() -> {
                if (!isCurrent(expectedGeneration) || mode != Mode.MAIN_SURFACE
                        || value == null || !value.isValid()) return;
                boolean changed = surface != value || surfaceWidth != width || surfaceHeight != height
                        || surfaceDpi != dpi || activityInstanceId != instanceId
                        || activityDisplayId != displayId || activitySurfaceEpoch != surfaceEpoch;
                if (changed) {
                    resetSurfaceDelivery("surface-geometry-changed");
                    if (carApp != null) {
                        try {
                            carApp.onConfigurationChanged(surfaceConfiguration(),
                                    new DoneCallback(expectedGeneration, "surfaceConfiguration", null));
                        } catch (Exception error) {
                            log("surface configuration failed: " + error);
                        }
                    }
                }
                surface = value;
                surfaceWidth = Math.max(1, width);
                surfaceHeight = Math.max(1, height);
                surfaceDpi = Math.max(1, dpi);
                activityInstanceId = instanceId;
                activityDisplayId = displayId;
                activitySurfaceEpoch = surfaceEpoch;
                visibleArea.set(area == null ? new Rect() : area);
                deliverSurfaceIfReady();
            });
        }

        @Override
        public void onSurfaceDestroyed(Runnable completion) {
            runOnChannel(() -> {
                surfaceDeliveryRevision++;
                surfaceDeliveryPending = false;
                notifySurfaceDestroyed("activity-surface-destroyed", completion);
                surfaceDeliveryAttempted = false;
                surface = null;
                surfaceDelivered = false;
                invalidateMapControls();
                int callbackGeneration = sessionGeneration;
                callback(() -> listener.onSurfaceUnavailable(
                        OWNER_PACKAGE, callbackGeneration, "activity-surface-destroyed"));
            });
        }

        @Override
        public void onVisibleAreaChanged(Rect area) {
            runOnChannel(() -> {
                visibleArea.set(area == null ? new Rect() : area);
                sendVisibleArea();
            });
        }

        @Override
        public void onClick(float x, float y) {
            dispatchSurfaceInput("click", callback -> callback.onClick(x, y));
        }

        @Override
        public void onScroll(float distanceX, float distanceY) {
            dispatchSurfaceInput("scroll", callback -> callback.onScroll(distanceX, distanceY), true);
        }

        @Override
        public void onFling(float velocityX, float velocityY) {
            dispatchSurfaceInput("fling", callback -> callback.onFling(velocityX, velocityY), true);
        }

        @Override
        public void onScale(float focusX, float focusY, float scaleFactor) {
            if (!Float.isFinite(scaleFactor) || scaleFactor <= 0f) return;
            dispatchSurfaceInput("scale focus=" + focusX + "," + focusY + " factor=" + scaleFactor,
                    callback -> callback.onScale(focusX, focusY, scaleFactor), true);
        }

        @Override
        public void onRecenter() {
            runOnChannel(() -> {
                if (!isCurrent(expectedGeneration) || mode != Mode.MAIN_SURFACE || !surfaceDelivered) return;
                long operation = panState.beginRecenter();
                if (operation == 0) return;
                log("surface recenter tap operation=" + operation
                        + " instance=" + activityInstanceId + " display=" + activityDisplayId
                        + " epoch=" + activitySurfaceEpoch + " pan=" + panState.isPanning());
                recenterTimeout = () -> finishRecenter(operation, "timeout");
                channelHandler.postDelayed(recenterTimeout, HEALTH_PROBE_TIMEOUT_MS);
                publishMapControls();
                if (panState.isPanning()) {
                    if (panModeDelegate == null) {
                        finishRecenter(operation, "pan_delegate_unavailable");
                        return;
                    }
                    recenterAction = null;
                    setPanMode(false);
                } else if (recenterAction != null) {
                    sendRecenter(operation);
                } else {
                    finishRecenter(operation, "action_unavailable");
                }
            });
        }

        @Override
        public void onControlsRequested() {
            runOnChannel(() -> {
                if (isCurrent(expectedGeneration) && mode == Mode.MAIN_SURFACE) publishMapControls();
            });
        }

        private void publishMapControls() {
            WazeSurfaceActivity.setRecenterControl(this, recenterIcon,
                    surfaceDelivered && !panState.recenterPending()
                            && (recenterAction != null
                            || (panState.isPanning() && panModeDelegate != null)));
        }

        private void invalidateMapControls() {
            finishRecenter(panState.pendingRecenter(), "renderer_changed");
            panState.rendererChanged();
            panModeDelegate = null;
            recenterAction = null;
            publishMapControls();
        }

        void updateMapControls(Template template, long recenterRequest) {
            // A template requested before pan exit cannot supply the centering action.
            if (panState.recenterPending() && (recenterRequest == 0
                    || recenterRequest != panState.recenterControlsRequest())) return;
            ActionStrip actions = null;
            PanModeDelegate pan = null;
            if (template instanceof NavigationTemplate) {
                NavigationTemplate navigation = (NavigationTemplate) template;
                actions = navigation.getMapActionStrip();
                pan = navigation.getPanModeDelegate();
            } else if (template instanceof MapWithContentTemplate) {
                MapController map = ((MapWithContentTemplate) template).getMapController();
                if (map != null) {
                    actions = map.getMapActionStrip();
                    pan = map.getPanModeDelegate();
                }
            } else if (template instanceof RoutePreviewNavigationTemplate) {
                RoutePreviewNavigationTemplate route = (RoutePreviewNavigationTemplate) template;
                actions = route.getMapActionStrip();
                pan = route.getPanModeDelegate();
            }
            if (pan == null && panModeDelegate != null) {
                finishRecenter(panState.pendingRecenter(), "map_controls_removed");
                panState.rendererChanged();
            }
            panModeDelegate = pan;
            recenterAction = null;
            if (actions != null) for (Action action : actions.getActions()) {
                CarIcon carIcon = action.getIcon();
                IconCompat icon = carIcon == null ? null : carIcon.getIcon();
                if (icon == null || icon.getType() != IconCompat.TYPE_RESOURCE) continue;
                try {
                    // Resolve Waze's own action by resource name, never by an APK-specific integer.
                    String resource = context.getPackageManager()
                            .getResourcesForApplication(icon.getResPackage())
                            .getResourceEntryName(icon.getResId());
                    if (resource.contains("recenter")) {
                        recenterIcon = icon;
                        if (action.isEnabled()) recenterAction = action.getOnClickDelegate();
                        break;
                    }
                } catch (Exception error) {
                    log("surface map action unavailable: " + error.getClass().getSimpleName());
                }
            }
            publishMapControls();
            reconcilePanMode();
            if (recenterRequest != 0 && recenterRequest == panState.recenterControlsRequest()) {
                log("surface recenter fresh_controls operation=" + recenterRequest
                        + " action=" + (recenterAction != null));
                if (recenterAction != null) sendRecenter(recenterRequest);
            }
        }

        private void sendRecenter(long operation) {
            OnClickDelegate action = recenterAction;
            if (action == null || !panState.sendRecenter(operation)) return;
            log("surface recenter native_click operation=" + operation);
            try {
                action.sendClick(new OnDoneCallback() {
                    @Override public void onSuccess(Bundleable result) {
                        postBinder(expectedGeneration, () -> finishRecenter(operation, "native_ack"));
                    }
                    @Override public void onFailure(Bundleable failure) {
                        postBinder(expectedGeneration, () ->
                                finishRecenter(operation, "native_rejected:" + failure));
                    }
                });
            } catch (RuntimeException error) {
                finishRecenter(operation, "native_exception:" + error);
            }
        }

        private void finishRecenter(long operation, String result) {
            if (!panState.finishRecenter(operation)) return;
            if (recenterTimeout != null) channelHandler.removeCallbacks(recenterTimeout);
            recenterTimeout = null;
            log("surface recenter operation=" + operation + " result=" + result);
            publishMapControls();
        }

        private void setPanMode(boolean enabled) {
            boolean changed = panState.isPanning() != enabled;
            panState.request(enabled);
            reconcilePanMode();
            if (changed) publishMapControls();
        }

        private void reconcilePanMode() {
            if (!surfaceDelivered || panModeDelegate == null) return;
            WazeSurfacePanState.Request request = panState.next();
            if (request == null) return;
            try {
                panModeDelegate.sendPanModeChanged(request.enabled, new OnDoneCallback() {
                    @Override public void onSuccess(Bundleable result) { complete(true); }
                    @Override public void onFailure(Bundleable failure) { complete(false); }
                    private void complete(boolean success) {
                        postBinder(expectedGeneration, () -> {
                            completePanMode(request, success);
                        });
                    }
                });
            } catch (RuntimeException error) {
                completePanMode(request, false);
                log("surface pan mode failed: " + error);
            }
        }

        private void completePanMode(WazeSurfacePanState.Request request, boolean success) {
            if (!panState.complete(request, success)) return;
            log("surface pan=" + request.enabled + " result=" + success);
            if (!request.enabled && panState.recenterPending()) {
                if (!success) {
                    finishRecenter(panState.pendingRecenter(), "pan_exit_rejected");
                } else if (panState.recenterPanExited()) {
                    recenterAction = null;
                    log("surface recenter pan_exited operation=" + panState.pendingRecenter());
                    fetchTemplate(expectedGeneration);
                }
            }
        }

        private void resetSurfaceDelivery(String reason) {
            surfaceDeliveryRevision++;
            surfaceDeliveryPending = false;
            notifySurfaceDestroyed(reason);
            surfaceDeliveryAttempted = false;
            surfaceDelivered = false;
            invalidateMapControls();
        }

        private void deliverSurfaceIfReady() {
            ISurfaceCallback surfaceCallbackValue = surfaceCallback;
            Surface value = surface;
            if (surfaceDelivered || surfaceDeliveryPending || mode != Mode.MAIN_SURFACE
                    || surfaceCallbackValue == null || value == null
                    || !value.isValid()) return;
            surfaceDeliveryAttempted = true;
            surfaceDeliveryPending = true;
            long deliveredRevision = surfaceDeliveryRevision;
            long deliveredInstanceId = activityInstanceId;
            int deliveredDisplayId = activityDisplayId;
            long deliveredSurfaceEpoch = activitySurfaceEpoch;
            try {
                surfaceCallbackValue.onSurfaceAvailable(Bundleable.create(new SurfaceContainer(
                                value, surfaceWidth, surfaceHeight, surfaceDpi)),
                        new DoneCallback(expectedGeneration, "onSurfaceAvailable", ignored -> {
                            if (surfaceCallbackValue != surfaceCallback || surface != value
                                    || deliveredRevision != surfaceDeliveryRevision
                                    || !value.isValid()
                                    || deliveredInstanceId != activityInstanceId
                                    || deliveredDisplayId != activityDisplayId
                                    || deliveredSurfaceEpoch != activitySurfaceEpoch) return;
                            surfaceDelivered = true;
                            surfaceDeliveryPending = false;
                            sendVisibleArea();
                            publishMapControls();
                            reconcilePanMode();
                            if (invalidateCallback != null) invalidateCallback.run();
                            int callbackGeneration = sessionGeneration;
                            callback(() -> listener.onSurfaceReady(
                                    OWNER_PACKAGE, callbackGeneration,
                                    deliveredInstanceId, deliveredDisplayId,
                                    deliveredSurfaceEpoch));
                            log("surface delivered width=" + surfaceWidth
                                    + " height=" + surfaceHeight + " dpi=" + surfaceDpi);
                        }, () -> {
                            if (deliveredRevision == surfaceDeliveryRevision) surfaceDeliveryPending = false;
                        }));
            } catch (Throwable error) {
                surfaceDeliveryPending = false;
                log("surface delivery failed: " + error);
                int callbackGeneration = sessionGeneration;
                callback(() -> listener.onSurfaceUnavailable(
                        OWNER_PACKAGE, callbackGeneration, "surface-delivery-failed"));
            }
        }

        private void notifySurfaceDestroyed(String reason) {
            notifySurfaceDestroyed(reason, null);
        }

        private void notifySurfaceDestroyed(String reason, Runnable completion) {
            ISurfaceCallback callback = surfaceCallback;
            if (!surfaceDeliveryAttempted || callback == null) {
                if (completion != null) completion.run();
                return;
            }
            try {
                callback.onSurfaceDestroyed(Bundleable.create(
                                new SurfaceContainer(null, 0, 0, 0)),
                        new DoneCallback(expectedGeneration, "onSurfaceDestroyed", null,
                                completion));
                log("surface destroyed notified reason=" + safeText(reason));
            } catch (Throwable error) {
                log("surface destroy notify failed: " + error);
                if (completion != null) completion.run();
            }
        }

        private void sendVisibleArea() {
            ISurfaceCallback callback = surfaceCallback;
            if (!surfaceDelivered || callback == null || visibleArea.isEmpty()) return;
            Rect area = new Rect(visibleArea);
            try {
                callback.onVisibleAreaChanged(area,
                        new DoneCallback(expectedGeneration, "onVisibleAreaChanged", null));
                callback.onStableAreaChanged(area,
                        new DoneCallback(expectedGeneration, "onStableAreaChanged", null));
            } catch (Throwable error) {
                log("surface area failed: " + error);
            }
        }

        private void dispatchSurfaceInput(String type, SurfaceInput input) {
            dispatchSurfaceInput(type, input, false);
        }

        private void dispatchSurfaceInput(String type, SurfaceInput input, boolean manualPan) {
            runOnChannel(() -> {
                ISurfaceCallback callback = surfaceCallback;
                if (!isCurrent(expectedGeneration) || mode != Mode.MAIN_SURFACE
                        || !surfaceDelivered || callback == null) return;
                try {
                    finishRecenter(panState.pendingRecenter(), "user_gesture");
                    if (manualPan) {
                        setPanMode(true);
                    }
                    input.run(callback);
                    log("surface input type=" + type);
                } catch (Throwable error) {
                    log("surface input failed type=" + type + " error=" + error);
                }
            });
        }

        @Override
        public void invalidate() {
            postBinder(expectedGeneration, () -> {
                if (AppEventLogger.routine(context, "waze.app_invalidated")) log("app invalidated");
                if (invalidateCallback != null) invalidateCallback.run();
            });
        }

        @Override
        public void showToast(CharSequence text, int duration) {
            postBinder(expectedGeneration, () ->
                    log("toast text=" + text + " duration=" + duration));
        }

        @Override
        public void showAlert(Bundleable bundle) {
            postBinder(expectedGeneration, () -> {
                try {
                    Object value = bundle == null ? null : bundle.get();
                    if (value instanceof Alert) {
                        Alert alert = (Alert) value;
                        if (wazeAlertsEnabled) WazeDirectChannel.this.showAlert(alert);
                    }
                    else log("invalid alert=" + typeName(value));
                } catch (Throwable t) {
                    log("alert parse failed: " + t);
                }
            });
        }

        @Override
        public void dismissAlert(int alertId) {
            postBinder(expectedGeneration, () -> {
                WazeDirectChannel.this.dismissAlert(alertId);
            });
        }

        @Override
        public Bundleable openMicrophone(Bundleable request) {
            postBinder(expectedGeneration, () -> log("microphone unsupported"));
            return null;
        }

        @Override
        public void sendLocation(Location location) {
            postBinder(expectedGeneration, () -> log(
                    "location provider=" + (location == null ? "null" : location.getProvider())));
        }

        private interface SurfaceInput {
            void run(ISurfaceCallback callback) throws Exception;
        }
    }

    private static int mapWazeToAmapBroadcast(int type, int mappedManeuver) {
        switch (type) {
            case Maneuver.TYPE_ROUNDABOUT_EXIT_CW:
                return 18;
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_CW:
                return 17;
            case Maneuver.TYPE_ROUNDABOUT_EXIT_CCW:
                return 12;
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE:
            case Maneuver.TYPE_ROUNDABOUT_ENTER_CCW:
                return 11;
            default:
                return mappedManeuver;
        }
    }

    private static int roundaboutExitNumber(Maneuver maneuver) {
        if (maneuver == null) return 0;
        try {
            return maneuver.getRoundaboutExitNumber();
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    static RoundaboutExit roundaboutExitDirection(Maneuver maneuver) {
        if (maneuver == null) return RoundaboutExit.unknown();
        int type = maneuver.getType();
        boolean clockwise = type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CW_WITH_ANGLE;
        boolean counterClockwise =
                type == Maneuver.TYPE_ROUNDABOUT_ENTER_AND_EXIT_CCW_WITH_ANGLE;
        if (!clockwise && !counterClockwise) return RoundaboutExit.unknown();

        int angle;
        try {
            angle = maneuver.getRoundaboutExitAngle();
        } catch (RuntimeException ignored) {
            return RoundaboutExit.of(RoundaboutExit.Direction.UNKNOWN,
                    RoundaboutExit.Source.WAZE_WITH_ANGLE, type, Double.NaN);
        }
        if (angle < 1 || angle > 360) {
            return RoundaboutExit.of(RoundaboutExit.Direction.UNKNOWN,
                    RoundaboutExit.Source.WAZE_WITH_ANGLE, type, Double.NaN);
        }

        // AndroidX reports the circulation angle, not a geometric curve. Keep exact
        // straight/U-turn values distinct and represent every other value by side;
        // this broad-side mapping cannot express the exit's precise shape.
        RoundaboutExit.Direction direction;
        if (angle == 180) {
            direction = RoundaboutExit.Direction.STRAIGHT;
        } else if (angle == 360) {
            direction = RoundaboutExit.Direction.U_TURN;
        } else if (angle < 180) {
            direction = clockwise
                    ? RoundaboutExit.Direction.LEFT : RoundaboutExit.Direction.RIGHT;
        } else {
            direction = clockwise
                    ? RoundaboutExit.Direction.RIGHT : RoundaboutExit.Direction.LEFT;
        }
        return RoundaboutExit.of(direction, RoundaboutExit.Source.WAZE_WITH_ANGLE,
                type, angle);
    }

    private void emitManeuverReading(long sequence, ManeuverTrafficLight.Reading reading) {
        if (!maneuverLightSupported || terminalRouteLatched || (reading != null && !navigationActive)) return;
        long now = SystemClock.elapsedRealtime();
        String availability = reading == null ? "cleared"
                : reading.value(ManeuverTrafficLight.TIME, now) >= 0 ? "time_available" : "time_unavailable";
        if (!availability.equals(lastLightAvailability) || now - lightDiagnosticAt >= 10_000L) {
            lastLightAvailability = availability;
            lightDiagnosticAt = now;
            log("light metrics sequence=" + sequence + " state=" + availability
                    + " trips=" + lightTripInputs + " native_times=" + lightTimeInputs
                    + " templates=" + lightTemplateInputs
                    + " time=" + (reading == null ? -1 : reading.seconds)
                    + " time_at=" + (reading == null ? -1 : reading.timeAtMs));
        }
        int session = sessionGeneration;
        callback(() -> listener.onManeuverReading(OWNER_PACKAGE, session, sequence, reading));
    }

    private ManeuverTrafficLight.WazeUpdate lightUpdate(WazeStepData step, int meters, long at) {
        NavigatorRouteStore.CurrentSnapshot route = NavigatorRouteReceiver.snapshot(OWNER_PACKAGE);
        String routeKey = route == null || route.header == null ? ""
                : route.header.producerEpoch + ":" + route.header.routeRevision;
        String indices = ManeuverTrafficLight.wazeStepIdentity(sessionGeneration,
                route == null ? null : route.header, route == null ? null : route.step, at);
        ManeuverTrafficLight.Reading reading = step.lightReading(meters, at);
        if (route != null && ManeuverTrafficLight.unboundWazeStep(route.header, route.step, at)) {
            // An explicit unavailable step invalidates cached seconds, even for older Waze.
            reading = new ManeuverTrafficLight.Reading(reading.direction, meters, at, -1, at);
        }
        return new ManeuverTrafficLight.WazeUpdate(ManeuverTrafficLight.wazeManeuverIdentity(
                step.rawType, step.roundaboutExit, step.road, step.cue), routeKey, indices,
                reading);
    }

    private void ingestTrip(int expectedGeneration,
            WazeStartAdmission.Permit expectedPermit, Bundleable bundle) {
        IngressStamp ingress = beginTripIngress(expectedGeneration, expectedPermit);
        if (ingress == null) return;
        WazeTripStateQueue.Update<WazeStepData, DirectTbtFrame.TripMetrics> update = null;
        String unavailableReason = null;
        ManeuverTrafficLight.WazeUpdate unavailableReading = null;
        ingress.diagnostic.normalizing(SystemClock.elapsedRealtime());
        try {
            Object value = bundle == null ? null : bundle.get();
            if (!(value instanceof Trip)) {
                log("invalid trip=" + typeName(value));
                return;
            }
            Trip trip = (Trip) value;
            synchronized (tripStateLock) { lightTripInputs++; }
            if (trip.isLoading()) {
                unavailableReason = "trip_loading";
            } else {
                List<TravelEstimate> destinationEstimates =
                        trip.getDestinationTravelEstimates();
                DirectTbtFrame.TripMetrics tripMetrics = destinationMetrics(
                        destinationEstimates, ingress.wallTimeMs);
                List<Step> steps = trip.getSteps();
                List<TravelEstimate> estimates = trip.getStepTravelEstimates();
                TravelEstimate estimate = estimates == null || estimates.isEmpty()
                        ? null : estimates.get(0);
                if (estimate != null && estimate.getRemainingTimeSeconds() >= 0) {
                    synchronized (tripStateLock) { lightTimeInputs++; }
                }
                WazeStepData step = steps == null || steps.isEmpty() ? null
                        : WazeStepData.from(steps.get(0),
                                estimate == null ? -1L : estimate.getRemainingTimeSeconds(),
                                estimate == null || estimate.getRemainingTimeSeconds() < 0
                                        ? -1L : ingress.elapsedTimeMs);
                Distance distance = step == null || estimate == null
                        ? null : estimate.getRemainingDistance();
                if (step != null && distance == null) {
                    unavailableReason = "trip_current_distance_missing";
                    unavailableReading = lightUpdate(step, -1, ingress.elapsedTimeMs);
                } else {
                    update = new WazeTripStateQueue.Update<>(ingress.sequence,
                            ingress.elapsedTimeMs, step != null, step, distance != null,
                            meters(distance), step != null && step.lanes.hasLaneData,
                            step == null ? -1 : step.rawType,
                            step != null && step.lanes.hasGuidance, true, tripMetrics,
                            step == null ? null : lightUpdate(step, meters(distance), ingress.elapsedTimeMs));
                    if (step == null) {
                        channelHandler.post(() -> {
                            if (hasCurrentIngressIdentity(expectedGeneration, expectedPermit)
                                    && !suspended && ingress.sessionGeneration == sessionGeneration) {
                                emitManeuverReading(ingress.sequence, null);
                            }
                        });
                    }
                }
            }
        } catch (Throwable t) {
            log("trip parse failed: " + t);
        } finally {
            ingress.diagnostic.normalized(SystemClock.elapsedRealtime());
            if (unavailableReason != null) {
                queueTripGuidanceUnavailable(expectedGeneration, expectedPermit,
                        ingress, unavailableReason, unavailableReading);
            }
            finishTripIngress(expectedGeneration, expectedPermit, ingress, update);
        }
    }

    private final class NavigationHost extends INavigationHost.Stub {
        private final int expectedGeneration;
        private final WazeStartAdmission.Permit expectedPermit;

        NavigationHost(int expectedGeneration, WazeStartAdmission.Permit expectedPermit) {
            this.expectedGeneration = expectedGeneration;
            this.expectedPermit = expectedPermit;
        }

        @Override
        public int getInterfaceVersion() {
            return INavigationHost.VERSION;
        }

        @Override
        public void setVoiceAssistantCapabilities(Bundleable capabilities) {
            postBinder(expectedGeneration, () -> log("voice assistant capabilities received"));
        }

        @Override
        public void navigationStarted() {
            postTripControl(expectedGeneration, expectedPermit, true,
                    ingress -> explicitNavigationStarted());
        }

        @Override
        public void navigationEnded() {
            postTripControl(expectedGeneration, expectedPermit, true,
                    ingress -> handleNavigationEndHint(
                            "waze_navigation_ended", ingress.sequence));
        }

        @Override
        public void updateTrip(Bundleable bundle) {
            ingestTrip(expectedGeneration, expectedPermit, bundle);
        }
    }

    private final class DoneCallback extends IOnDoneCallback.Stub {
        private final int expectedGeneration;
        private final String name;
        private final ResultHandler success;
        private final IngressResultHandler ingressSuccess;
        private final Runnable completion;
        private final int expectedSessionGeneration;
        private final WazeStartAdmission.Permit expectedPermit;

        DoneCallback(int expectedGeneration, String name, ResultHandler success) {
            this(expectedGeneration, name, success, null);
        }

        DoneCallback(int expectedGeneration, String name, ResultHandler success,
                Runnable completion) {
            this(expectedGeneration, name, success, completion, null);
        }

        DoneCallback(int expectedGeneration, String name, ResultHandler success,
                Runnable completion, IngressResultHandler ingressSuccess) {
            this.expectedGeneration = expectedGeneration;
            this.expectedSessionGeneration = sessionGeneration;
            this.expectedPermit = connectionPermit;
            this.name = name;
            this.success = success;
            this.completion = completion;
            this.ingressSuccess = ingressSuccess;
        }

        @Override
        public int getInterfaceVersion() {
            return IOnDoneCallback.VERSION;
        }

        @Override
        public void onSuccess(Bundleable response) {
            IngressControl action = ingress -> {
                if (!canRunCallback()) {
                    if (completion != null) completion.run();
                    return;
                }
                if (!"getTemplate".equals(name)) {
                    log("callback success=" + name);
                } else {
                    if (AppEventLogger.routine(context, "waze_template") || loggedTemplateGeneration != sessionGeneration)
                        log("callback success=getTemplate");
                    loggedTemplateGeneration = sessionGeneration;
                }
                try {
                    if (ingressSuccess != null) ingressSuccess.run(response, ingress);
                    else if (success != null) success.run(response);
                } catch (Throwable t) {
                    sessionFailure(expectedGeneration, "callback_handler_" + name, t);
                } finally {
                    if (completion != null) completion.run();
                }
            };
            if (ingressSuccess != null) {
                postTripControl(expectedGeneration, expectedPermit, false, "template", action);
            } else {
                postBinder(expectedGeneration, () -> action.run(null));
            }
        }

        @Override
        public void onFailure(Bundleable failure) {
            String payload;
            try {
                Object value = failure == null ? null : failure.get();
                payload = value instanceof FailureResponse
                        ? ((FailureResponse) value).getStackTrace() : String.valueOf(value);
            } catch (Throwable t) {
                payload = "failure decode error=" + t;
            }
            String finalPayload = payload;
            Runnable action = () -> {
                if (!canRunCallback()) {
                    if (completion != null) completion.run();
                    return;
                }
                try {
                    if ("getTemplate".equals(name)) loggedTemplateGeneration = -1;
                    if (success == null && ingressSuccess == null) {
                        log("callback failure=" + name + " detail=" + finalPayload);
                    } else {
                        sessionFailure(expectedGeneration, "callback_failure_" + name,
                                new IllegalStateException(finalPayload));
                    }
                } finally {
                    if (completion != null) completion.run();
                }
            };
            if (ingressSuccess != null) {
                postTripControl(expectedGeneration, expectedPermit, false, "template_failure",
                        ingress -> action.run());
            } else {
                postBinder(expectedGeneration, action);
            }
        }

        private boolean isCurrentIngressCallback() {
            return isCurrent(expectedGeneration)
                    && expectedPermit == connectionPermit
                    && WazeStartAdmission.PROCESS.isCurrent(expectedPermit)
                    && callbackMatchesSession(
                            expectedSessionGeneration, sessionGeneration, suspended);
        }

        private boolean canRunCallback() {
            return ingressSuccess == null
                    ? callbackMatchesSession(
                            expectedSessionGeneration, sessionGeneration, suspended)
                    : isCurrentIngressCallback();
        }
    }

    static boolean callbackMatchesSession(
            int expectedSessionGeneration, int currentSessionGeneration, boolean suspended) {
        return !suspended && expectedSessionGeneration == currentSessionGeneration;
    }

    private interface ResultHandler {
        void run(Bundleable result) throws Exception;
    }

    private interface IngressResultHandler {
        void run(Bundleable result, IngressStamp ingress) throws Exception;
    }

    private interface IngressControl {
        void run(IngressStamp ingress);
    }

    private static final class IngressStamp {
        final long sequence;
        final long elapsedTimeMs;
        final long wallTimeMs;
        final int sessionGeneration;
        final WazeRouteTiming.Ingress diagnostic;

        IngressStamp(long sequence, long elapsedTimeMs, long wallTimeMs, int generation,
                int sessionGeneration, String source) {
            this.sequence = sequence;
            this.elapsedTimeMs = elapsedTimeMs;
            this.wallTimeMs = wallTimeMs;
            this.sessionGeneration = sessionGeneration;
            diagnostic = new WazeRouteTiming.Ingress(sequence, elapsedTimeMs, generation, source);
        }
    }

    static final class CachedManeuverIcon {
        private final int exitNumber;
        private final double exitAngle;
        private final byte[] png;

        CachedManeuverIcon(int exitNumber, double exitAngle, byte[] png) {
            this.exitNumber = exitNumber;
            this.exitAngle = exitAngle;
            this.png = png.clone();
        }

        byte[] bytesFor(int number, double angle) {
            // One raw circle type can represent different exit angles and ordinals.
            return exitNumber == number && Double.compare(exitAngle, angle) == 0
                    ? png.clone() : new byte[0];
        }
    }

    private static final class WazeStepData {
        final int rawType;
        final int amap;
        final int byd;
        final int amapBroadcast;
        final int roundaboutExit;
        final RoundaboutExit roundaboutExitDirection;
        final String road;
        final String cue;
        final CarIcon maneuverIcon;
        final WazeLaneData lanes;
        final long timeSeconds;
        final long timeAtMs;

        private WazeStepData(int rawType, int amap, int byd, int amapBroadcast,
                int roundaboutExit, RoundaboutExit roundaboutExitDirection,
                String road, String cue, CarIcon maneuverIcon, WazeLaneData lanes,
                long timeSeconds, long timeAtMs) {
            this.rawType = rawType;
            this.amap = amap;
            this.byd = byd;
            this.amapBroadcast = amapBroadcast;
            this.roundaboutExit = roundaboutExit;
            this.roundaboutExitDirection = roundaboutExitDirection;
            this.road = road;
            this.cue = cue;
            this.maneuverIcon = maneuverIcon;
            this.lanes = lanes;
            this.timeSeconds = timeSeconds;
            this.timeAtMs = timeAtMs;
        }

        ManeuverTrafficLight.Reading lightReading(int meters, long distanceAtMs) {
            int direction = rawType == Maneuver.TYPE_DESTINATION_LEFT
                    ? HudCheckTrafficLight.DIRECTION_LEFT
                    : rawType == Maneuver.TYPE_DESTINATION_RIGHT
                            ? HudCheckTrafficLight.DIRECTION_RIGHT
                            : ManeuverTrafficLight.direction(amap, roundaboutExitDirection);
            return new ManeuverTrafficLight.Reading(direction, meters, distanceAtMs,
                    timeSeconds, timeAtMs);
        }

        static WazeStepData from(Step step) {
            return from(step, -1L, -1L);
        }

        static WazeStepData from(Step step, long timeSeconds, long timeAtMs) {
            if (step == null) return null;
            Maneuver maneuver = step.getManeuver();
            int rawType = maneuver == null ? -1 : maneuver.getType();
            int amap = maneuver == null ? 0 : mapWazeToAmap(rawType);
            RoundaboutExit exit = roundaboutExitDirection(maneuver);
            return new WazeStepData(rawType, amap,
                    amap == 15 ? 99 : mapAmapToByd(amap, exit),
                    maneuver == null ? 0 : mapWazeToAmapBroadcast(rawType, amap),
                    roundaboutExitNumber(maneuver), exit,
                    text(step.getRoad()),
                    text(step.getCue()), maneuver == null ? null : maneuver.getIcon(),
                    WazeLaneData.from(step), timeSeconds, timeAtMs);
        }
    }

    private static final class WazeLaneData {
        final CarIcon icon;
        final List<DirectTbtFrame.Lane> mapped;
        final boolean hasLaneData;
        final boolean hasGuidance;

        private WazeLaneData(CarIcon icon, List<DirectTbtFrame.Lane> mapped,
                boolean hasLaneData, boolean hasGuidance) {
            this.icon = icon;
            this.mapped = mapped;
            this.hasLaneData = hasLaneData;
            this.hasGuidance = hasGuidance;
        }

        static WazeLaneData from(Step step) {
            CarIcon icon = step.getLanesImage();
            List<Lane> sourceLanes = step.getLanes();
            List<DirectTbtFrame.Lane> mapped = mapLanes(sourceLanes);
            return new WazeLaneData(icon, mapped,
                    icon != null || sourceLanes != null && !sourceLanes.isEmpty(),
                    icon != null || !mapped.isEmpty());
        }
    }
}
