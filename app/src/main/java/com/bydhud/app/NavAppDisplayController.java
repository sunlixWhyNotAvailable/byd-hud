package com.bydhud.app;

//checks visible app state so visual capture only runs when the target app is actually on screen.

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

//defines the NavAppDisplayController module boundary so related behavior stays readable inside one unit.
final class NavAppDisplayController {
    private static final String TAG = "BydHudNavAppDisplay";
    private static final String CHANNEL = "nav_app_display";
    private static final String PREFS = "bydhud_dashboard_projection";
    private static final String KEY_ACTIVE_PACKAGE = "active_package";
    private static final String KEY_ACTIVE_MODE = "active_mode";
    private static final String KEY_TARGET_KIND = "target_kind";
    private static final String TARGET_SURFACE = "waze_surface";
    private static final String TARGET_NAVIGATOR = "navigator";
    private static final String KEY_ACTIVE_REASON = "active_reason";
    private static final String KEY_ACTIVE_UPDATED_MS = "active_updated_ms";
    private static final String KEY_PROJECTION_GENERATION = "projection_generation";
    private static final String KEY_AUTOCONTAINER_LEASE_PACKAGE =
            "autocontainer_lease_package";
    private static final String KEY_AUTOCONTAINER_LEASE_GENERATION =
            "autocontainer_lease_generation";
    private static final String KEY_WIDGET_AUTOCONTAINER_VALUE =
            "widget_autocontainer_value";
    private static final int MAIN_DISPLAY_ID = 0;
    private static final int FALLBACK_DASHBOARD_DISPLAY_ID = 2;
    static final int WIDGET_MODE_IPC_OFF = 0;
    static final int WIDGET_MODE_TBT = 1;
    static final int WIDGET_MODE_MINI = 2;
    static final int WIDGET_MODE_FULL = 3;
    private static final long DISPLAY_CONFIRM_TIMEOUT_MS = 4000L;
    private static final long PROJECTED_DISPLAY_CONFIRM_TIMEOUT_MS = 10000L;
    private static final long DISPLAY_CONFIRM_INTERVAL_MS = 250L;
    private static final long WAZE_SURFACE_HANDOFF_TIMEOUT_MS = 5000L;
    private static final String PRIMARY_DASHBOARD_DISPLAY_NAME = "fission_bg_XDJAScreenProjection";
    private static final String SHARED_DASHBOARD_DISPLAY_PREFIX =
            "shared_fission_bg_XDJAScreenProjection";
    private static final Pattern LOGICAL_DISPLAY_PATTERN =
            Pattern.compile("\\s*Display ([0-9]+):.*");
    private static final Pattern DISPLAY_NAME_PATTERN =
            Pattern.compile(".*Display(?:Info|DeviceInfo)\\{\"([^\"]+)\".*");
    private static final Pattern DISPLAY_INFO_DISPLAY_ID_PATTERN =
            Pattern.compile(".*displayId ([0-9]+).*");
    private static final Pattern DISPLAY_SECTION_PATTERN =
            Pattern.compile("\\s*Display #([0-9]+).*");
    private static final Pattern DISPLAY_ID_PATTERN =
            Pattern.compile(".*mDisplayId=([0-9]+).*");
    private static final Pattern REMOTE_DASHBOARD_DISPLAY_BEFORE = Pattern.compile(
            "(?s).*mDisplayId=([0-9]+).{0,700}remote_dashboard.*");
    private static final Pattern REMOTE_DASHBOARD_DISPLAY_AFTER = Pattern.compile(
            "(?s).*remote_dashboard.{0,700}mDisplayId=([0-9]+).*");

    //defines the Listener module boundary so related behavior stays readable inside one unit.
    interface Listener {
        //keeps this step explicit so callers can rely on one documented behavior boundary.
        void onNavAppDisplayChanged(boolean moveInProgress);
    }

    private static volatile NavAppDisplayController instance;

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static synchronized NavAppDisplayController get(Context context) {
        if (instance == null) {
            instance = new NavAppDisplayController(context.getApplicationContext());
        }
        return instance;
    }

    /** Cached observations only: no task/display probe, projection check, or AutoContainer call. */
    static JSONObject configurationSnapshot() throws Exception {
        NavAppDisplayController current = instance;
        if (current == null) {
            return new JSONObject().put("status", "unavailable")
                    .put("reason", "not_initialized");
        }
        JSONObject result;
        Map<String, NavAppDisplayState> observations;
        synchronized (current.lock) {
            result = new JSONObject().put("status", "ok").put("source", "process_memory")
                    .put("capturedElapsedMs", SystemClock.elapsedRealtime())
                    .put("coherence", "existing_state_lock")
                    .put("moveInProgress", current.moveInProgress)
                    .put("cachedDashboardOwnerPackage", current.activeDashboardPackage)
                    .put("pendingShutdownReturnPackage", current.pendingShutdownReturnPackage)
                    .put("widgetOperationGeneration", current.widgetOperationToken)
                    .put("widgetOperationActive", current.widgetOperationActive)
                    .put("widgetOperationCancelled", current.widgetOperationCancelled);
            observations = new TreeMap<>(current.states);
        }
        JSONArray placements = new JSONArray();
        for (NavAppDisplayState observation : observations.values()) {
            placements.put(new JSONObject().put("packageName", observation.packageName)
                    .put("taskId", observation.taskId).put("displayId", observation.displayId)
                    .put("visible", observation.visible)
                    .put("bounds", observation.bounds == null ? JSONObject.NULL : observation.bounds.flattenToString()));
        }
        return result.put("cachedPlacements", placements)
                .put("placementMeaning", "cached_app_observation_not_current_physical_confirmation")
                .put("placementAgeMs", new JSONObject().put("status", "unsupported")
                        .put("reason", "not_recorded"))
                .put("lastAppIssuedAutoContainer", new JSONObject().put("status", "unsupported")
                        .put("reason", "complete_command_history_not_recorded"))
                .put("autoContainerReadback", "not_queried");
    }

    static int dashboardModeForWidgetForTest(int mode) {
        return mode == WIDGET_MODE_MINI
                ? HudPrefs.DASHBOARD_MODE_PARTIAL
                : mode == WIDGET_MODE_FULL
                        ? HudPrefs.DASHBOARD_MODE_FULL
                        : HudPrefs.DASHBOARD_MODE_NONE;
    }

    static boolean isUserRequestedReturnForTest(String reason) {
        String normalized = safe(reason).toLowerCase(Locale.ROOT);
        return normalized.contains("ui-independent-dashboard-explicit")
                || normalized.contains("user-return")
                || normalized.contains("explicit-return");
    }

    static String steeringMoveReason(boolean toDashboard, String reason) {
        return (toDashboard ? "steering-key " : "steering-key user-return ") + safe(reason);
    }

    private final Context context;
    private final Object lock = new Object();
    private final Map<String, NavAppDisplayState> states = new HashMap<>();
    private boolean moveInProgress;
    private String activeDashboardPackage = "";
    private String pendingAutoContainerLeaseTransferFrom = "";
    private long pendingAutoContainerLeaseTransferGeneration;
    private String pendingShutdownReturnPackage = "";
    private String pendingShutdownReturnReason = "";
    private boolean projectionShutdownRequested;
    private long widgetOperationToken;
    private boolean widgetOperationActive;
    private boolean widgetOperationCancelled;
    private long automaticTbtToken;
    private PendingAutomaticTbt pendingAutomaticTbt;
    private Listener listener;

    private static final class PendingAutomaticTbt {
        final long token;
        final BooleanSupplier stillCurrent;
        final Consumer<String> completion;

        PendingAutomaticTbt(
                long token, BooleanSupplier stillCurrent, Consumer<String> completion) {
            this.token = token;
            this.stillCurrent = stillCurrent;
            this.completion = completion;
        }
    }

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private NavAppDisplayController(Context context) {
        this.context = context.getApplicationContext();
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    boolean setListener(Listener listener) {
        synchronized (lock) {
            this.listener = listener;
            return moveInProgress;
        }
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    boolean isMoveInProgress() {
        synchronized (lock) {
            return moveInProgress;
        }
    }

    String activeDashboardPackage() {
        String current = confirmedDashboardPackage();
        return observedDisplay(current) == DashboardProjectionPolicy.ObservedDisplay.DASHBOARD
                ? current
                : "";
    }

    //exposes live service ownership without treating persisted recovery intent as proof.
    String confirmedDashboardPackage() {
        String current;
        synchronized (lock) {
            current = activeDashboardPackage;
        }
        return !current.isEmpty() && ClusterProjectionService.isProjectedPackageCurrent(current)
                ? current
                : "";
    }

    //exposes the exact live display id used to classify observed task state.
    int confirmedDashboardDisplayId() {
        String current = confirmedDashboardPackage();
        return current.isEmpty()
                ? NavAppDisplayState.DISPLAY_UNKNOWN
                : ClusterProjectionService.projectedDisplayIdForPackage(current);
    }

    //classifies the last real task observation without treating persisted recovery intent as proof.
    DashboardProjectionPolicy.ObservedDisplay observedDisplay(String packageName) {
        return observedDisplay(packageName, lastState(packageName));
    }

    private DashboardProjectionPolicy.ObservedDisplay observedDisplay(
            String packageName, NavAppDisplayState state) {
        String normalized = normalizePackage(packageName);
        String owner = confirmedDashboardPackage();
        int ownedDisplayId = owner.isEmpty()
                ? NavAppDisplayState.DISPLAY_UNKNOWN
                : ClusterProjectionService.projectedDisplayIdForPackage(owner);
        return DashboardProjectionPolicy.classifyObservedDisplay(
                normalized,
                state,
                owner,
                ownedDisplayId);
    }

    //persists dashboard ownership so sticky service restarts do not lose the target app.
    String persistedDashboardPackage() {
        SharedPreferences prefs = dashboardPrefs();
        return RuntimeStateEpoch.isCurrent(context, prefs, "projection_")
                ? normalizePackage(prefs.getString(KEY_ACTIVE_PACKAGE, "")) : "";
    }

    boolean usesSurfaceTarget(String packageName) {
        if (!"com.waze".equals(normalizePackage(packageName))) return false;
        return WazeSurfaceActivity.isActive()
                || NavHudLiveSender.usesWazeSurfaceTransfer(context)
                || ("com.waze".equals(persistedDashboardPackage())
                    && TARGET_SURFACE.equals(dashboardPrefs().getString(KEY_TARGET_KIND, "")));
    }

    private String targetKind(String packageName) {
        return usesSurfaceTarget(packageName) ? TARGET_SURFACE : TARGET_NAVIGATOR;
    }

    void onSurfaceTaskFinished(int taskId) {
        if (WazeSurfaceActivity.isActive() || !"com.waze".equals(persistedDashboardPackage())
                || !TARGET_SURFACE.equals(dashboardPrefs().getString(KEY_TARGET_KIND, ""))) return;
        NavAppDisplayState previous = lastState("com.waze");
        if (taskId >= 0 && previous.taskId >= 0 && previous.taskId != taskId) return;
        long generation = projectionGenerationForPackage("com.waze");
        if (Looper.myLooper() != Looper.getMainLooper()) {
            new Handler(Looper.getMainLooper()).post(() -> {
                if (generation == projectionGenerationForPackage("com.waze")) {
                    onSurfaceTaskFinished(taskId);
                }
            });
            return;
        }
        String failure = ClusterProjectionService.finishSurfaceProjection("com.waze");
        clearReturnedProjectionIntent("com.waze", generation, "surface-finished");
        remember(new NavAppDisplayState("com.waze", -1, NavAppDisplayState.DISPLAY_UNKNOWN,
                false, failure.isEmpty() ? "Surface closed" : "Surface closed; " + failure));
    }

    //persists the exact mode paired with the dashboard package for sticky recovery.
    int persistedDashboardMode() {
        SharedPreferences prefs = dashboardPrefs();
        if (!RuntimeStateEpoch.isCurrent(context, prefs, "projection_")) {
            return HudPrefs.dashboardScreenMode(context);
        }
        return HudPrefs.normalizeDashboardScreenMode(prefs.getInt(
                KEY_ACTIVE_MODE,
                HudPrefs.dashboardScreenMode(context)));
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    NavAppDisplayState lastState(String packageName) {
        String normalized = normalizePackage(packageName);
        synchronized (lock) {
            NavAppDisplayState state = states.get(normalized);
            if (state != null) {
                return state;
            }
        }
        return new NavAppDisplayState(
                normalized,
                -1,
                NavAppDisplayState.DISPLAY_UNKNOWN,
                false,
                "unknown");
    }

    NavAppDisplayState transferStateForUi(NavAppDisplayState scanned) {
        if (!usesSurfaceTarget(scanned.packageName)) return scanned;
        // The navigator scan sees Routes on the tablet, not our independently moved window.
        return new NavAppDisplayState(scanned.packageName, WazeSurfaceActivity.activeTaskId(),
                WazeSurfaceActivity.activeDisplayId(), WazeSurfaceActivity.isVisible(),
                "surface-window");
    }

    void onSurfaceWindowChanged() {
        remember(transferStateForUi(new NavAppDisplayState(
                "com.waze", -1, NavAppDisplayState.DISPLAY_UNKNOWN, false, "surface-window")));
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    NavAppDisplayState checkDisplay(String packageName, String reason) {
        String normalized = normalizePackage(packageName);
        if (normalized.isEmpty()) {
            return remember(new NavAppDisplayState(
                    "",
                    -1,
                    NavAppDisplayState.DISPLAY_UNKNOWN,
                    false,
                    "empty package"));
        }
        try {
            LocalAdbBridge.ShellResult result = runCommand(
                    normalized,
                    "dumpsys activity activities",
                    "check_display reason=" + safe(reason));
            if (!result.success()) {
                return remember(new NavAppDisplayState(
                        normalized,
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        "check failed: " + result.shortDetail()));
            }
            boolean surfaceTarget = usesSurfaceTarget(normalized);
            NavAppDisplayState parsed = parseTask(normalized, result.output, surfaceTarget);
            if (surfaceTarget && WazeSurfaceActivity.activeTaskId() >= 0) {
                parsed = parseTaskId(normalized, WazeSurfaceActivity.activeTaskId(),
                        result.output, true);
            }
            if ("com.waze".equals(normalized)) {
                NavAppDisplayState main = parseTask(normalized, result.output);
                NavAppDisplayState surface = parseTask(normalized, result.output, true);
                log(normalized, "transfer_target kind=" + targetKind(normalized)
                        + " wazeTask=" + (main == null ? -1 : main.taskId)
                        + " wazeDisplay=" + (main == null ? -1 : main.displayId)
                        + " surfaceTask=" + (surface == null ? -1 : surface.taskId)
                        + " surfaceDisplay=" + (surface == null ? -1 : surface.displayId)
                        + " reason=" + safe(reason));
            }
            if (parsed == null) {
                return remember(new NavAppDisplayState(
                        normalized,
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        surfaceTarget ? "Surface task missing" : "task missing"));
            }
            NavAppDisplayState observed = new NavAppDisplayState(
                    normalized,
                    parsed.taskId,
                    parsed.displayId,
                    parsed.visible,
                    "display=" + parsed.displayId + " task=" + parsed.taskId, parsed.bounds);
            reconcileConfirmedDashboardOwnership(
                    normalized,
                    observed,
                    persistedDashboardMode(),
                    "display-check");
            return remember(observed);
        } catch (IOException | SecurityException e) {
            return remember(new NavAppDisplayState(
                    normalized,
                    -1,
                    NavAppDisplayState.DISPLAY_UNKNOWN,
                    false,
                    "check failed: " + failureDetail(normalized, "display-check", e)));
        }
    }

    //Restores the saved dashboard app only while it is running; its window is created after this check.
    void restoreDashboardProjection(String reason) {
        String packageName = persistedDashboardPackage();
        if (packageName.isEmpty()) {
            log("", "dashboard_restore skipped package=missing reason=" + safe(reason));
            return;
        }
        int dashboardMode = persistedDashboardMode();
        long generation = projectionGenerationForPackage(packageName);
        Thread worker = new Thread(() -> {
            try {
                LocalAdbBridge.ShellResult result = runCommand(packageName,
                        "dumpsys activity activities", "dashboard_restore_check reason=" + safe(reason));
                if (HudPrefs.isUserShutdownActive(context)
                        || !packageName.equals(persistedDashboardPackage())
                        || generation != projectionGenerationForPackage(packageName)) {
                    log(packageName, "dashboard_restore skipped request changed reason=" + safe(reason));
                } else if (!result.success()) {
                    // An ADB error cannot establish absence, so the saved intent stays.
                    log(packageName, "dashboard_restore skipped check failed: " + result.shortDetail()
                            + " reason=" + safe(reason));
                } else if (!hasRestorableTask(packageName, result.output, usesSurfaceTarget(packageName))) {
                    log(packageName, "dashboard_restore dropped task missing reason=" + safe(reason));
                    clearReturnedProjectionIntent(packageName, generation, "restore-task-missing:" + safe(reason));
                } else {
                    ClusterProjectionService.startProjection(context, packageName, dashboardMode, reason);
                }
            } catch (IOException | RuntimeException error) {
                failureDetail(packageName, "dashboard-restore", error);
            }
        }, "BydHudDashboardRestore");
        worker.setDaemon(true);
        worker.start();
    }

    //The Surface window dies with this process, but a running Waze can recreate it.
    static boolean hasRestorableTask(String packageName, String dumpsys, boolean surfaceTarget) {
        return parseTask(packageName, dumpsys, false) != null
                || (surfaceTarget && parseTask(packageName, dumpsys, true) != null);
    }

    private NavAppDisplayState recoverSurfaceForMove(String packageName,
            NavAppDisplayState state, int targetDisplay, String reason,
            BooleanSupplier requestCurrent) {
        // Only a successful task inventory can establish absence; an ADB error cannot.
        if (state.taskId >= 0 || !"Surface task missing".equals(state.status)
                || !usesSurfaceTarget(packageName)
                || (requestCurrent != null && !requestCurrent.getAsBoolean())) return state;
        int display = targetDisplay >= 0 ? targetDisplay
                : ClusterProjectionService.projectedDisplayIdForPackage(packageName);
        display = Math.max(MAIN_DISPLAY_ID, display);
        boolean ready = NavHudLiveSender.get(context).ensureWazeSurfaceOnDisplayBlocking(
                display, reason, WAZE_SURFACE_HANDOFF_TIMEOUT_MS, true, requestCurrent);
        log(packageName, "surface_recovery ready=" + ready
                + " target=" + display + " task=" + WazeSurfaceActivity.activeTaskId()
                + " reason=" + safe(reason));
        if (!ready || (requestCurrent != null && !requestCurrent.getAsBoolean())) {
            return remember(new NavAppDisplayState(packageName, -1,
                    NavAppDisplayState.DISPLAY_UNKNOWN, false,
                    "Surface recovery failed or cancelled"));
        }
        return checkDisplay(packageName, "surface-recovered:" + safe(reason));
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    void moveToDashboard(String packageName, String reason) {
        moveToDashboard(
                packageName,
                HudPrefs.dashboardScreenMode(context),
                reason);
    }

    //moves to an explicit dashboard layout; the worker rechecks task state before dispatching it.
    void moveToDashboard(String packageName, int dashboardMode, String reason) {
        moveIndependentDashboardApp(packageName, true, dashboardMode, reason);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    void moveToMain(String packageName, String reason) {
        moveIndependentDashboardApp(packageName, false, reason);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    void moveIndependentDashboardApp(String packageName, boolean toDashboard, String reason) {
        moveIndependentDashboardApp(
                packageName,
                toDashboard,
                HudPrefs.dashboardScreenMode(context),
                reason);
    }

    //accepts an explicit physical target and dashboard layout instead of deriving either by toggling.
    void moveIndependentDashboardApp(
            String packageName,
            boolean toDashboard,
            int dashboardMode,
            String reason) {
        moveIndependentDashboardApp(packageName, toDashboard, dashboardMode,
                HudPrefs.dashboardFormatMethod(context, dashboardMode), reason, null);
    }

    //Resolves the UI toggle from the same fresh worker-side state used by steering.
    void requestUiToggle(String packageName, String reason) {
        final int dashboardMode = HudPrefs.dashboardScreenMode(context);
        requestFreshToggle(
                packageName,
                dashboardMode,
                HudPrefs.dashboardFormatMethod(context, dashboardMode),
                reason,
                () -> true,
                false);
    }

    //toggles a configured app only after a worker-side task/display recheck.
    void requestSteeringToggle(String packageName, String profile, String reason,
            BooleanSupplier requestCurrent) {
        if (!requestCurrent.getAsBoolean()) return;
        final int dashboardMode = SteeringTransferPolicy.resolveDashboardMode(
                profile, HudPrefs.dashboardScreenMode(context));
        requestFreshToggle(
                packageName,
                dashboardMode,
                HudPrefs.dashboardFormatMethod(context, dashboardMode),
                reason,
                requestCurrent,
                true);
    }

    private void requestFreshToggle(String packageName, int dashboardMode, int formatMethod,
            String reason, BooleanSupplier requestCurrent, boolean steering) {
        final String normalized = normalizePackage(packageName);
        final String source = steering ? "steering" : "ui";
        invalidatePendingAutomaticTbt(steering
                ? "explicit steering move" : "explicit ui move");
        //Reserve the common gate before dispatching any background work; busy keys never queue.
        if (!beginMove(normalized, source + "-toggle-precheck reason=" + safe(reason))) {
            log(normalized, source + "_transfer_ignored busy");
            return;
        }
        Thread worker = new Thread(() -> {
            boolean executingMove = false;
            try {
                if (!requestCurrent.getAsBoolean()) return;
                if (normalized.isEmpty()) {
                    reportSteeringFailure(normalized, "selected package missing");
                    return;
                }
                NavAppDisplayState current = checkDisplay(normalized, source + "-toggle-precheck");
                current = recoverSurfaceForMove(normalized, current, -1, reason, requestCurrent);
                if (!requestCurrent.getAsBoolean()) return;
                DashboardProjectionPolicy.ObservedDisplay observed = observedDisplay(normalized, current);
                if (!SteeringTransferPolicy.canToggleTask(current, observed)) {
                    String owner = confirmedDashboardPackage();
                    int ownedDisplay = owner.isEmpty()
                            ? NavAppDisplayState.DISPLAY_UNKNOWN
                            : ClusterProjectionService.projectedDisplayIdForPackage(owner);
                    log(normalized, "steering_transfer_rejected observed=" + observed
                            + " task=" + current.taskId + " display=" + current.displayId
                            + " owner=" + owner + " ownedDisplay=" + ownedDisplay);
                    reportSteeringFailure(normalized, "task/display state unknown");
                    return;
                }
                boolean toDashboard = SteeringTransferPolicy.toggleMovesToDashboard(observed);
                String moveReason = steering
                        ? steeringMoveReason(toDashboard, reason)
                        : safe(reason);
                log(normalized, (toDashboard ? "independent_dashboard_on" : "independent_dashboard_off")
                        + " mode=" + dashboardMode + " method=" + formatMethod
                        + " reason=" + moveReason);
                executingMove = true;
                moveIndependentDashboardAppBlocking(
                        normalized,
                        toDashboard,
                        dashboardMode,
                        formatMethod,
                        moveReason,
                        error -> {
                            if (error != null && !error.isEmpty()) {
                                reportSteeringFailure(normalized, error);
                            }
                        },
                        requestCurrent,
                        0L,
                        current);
            } catch (RuntimeException error) {
                reportSteeringFailure(
                        normalized, "runtime " + failureDetail(normalized, "steering-move", error));
            } finally {
                if (!executingMove) endMove(normalized);
            }
        }, steering ? "BydHudSteeringTransfer" : "BydHudUiTransfer");
        try {
            worker.setDaemon(true);
            worker.start();
        } catch (RuntimeException error) {
            endMove(normalized);
            reportSteeringFailure(normalized, "worker " + failureDetail(normalized, "steering-worker", error));
        }
    }

    private void moveIndependentDashboardApp(
            String packageName,
            boolean toDashboard,
            int dashboardMode,
            int formatMethod,
            String reason,
            Consumer<String> completion) {
        int normalizedDashboardMode = HudPrefs.normalizeDashboardScreenMode(dashboardMode);
        String normalized = normalizePackage(packageName);
        String label = toDashboard ? "independent_dashboard_on" : "independent_dashboard_off";
        long shutdownToken = isShutdownReturnReason(reason)
                ? UserRuntimeSession.PROCESS.shutdownToken() : 0L;
        if (isShutdownReturnReason(reason) && shutdownToken <= 0L) return;
        invalidatePendingAutomaticTbt("explicit display move");
        if (!beginMove(normalized, label + " mode=" + normalizedDashboardMode
                + " method=" + formatMethod + " reason=" + safe(reason),
                isShutdownReturnReason(reason) ? reason : "")) {
            log(normalized, label + " skipped already_running mode=" + normalizedDashboardMode
                    + " method=" + formatMethod + " reason=" + safe(reason));
            notifyMoveCompletion(completion, "display move busy");
            return;
        }
        Thread worker = new Thread(
                () -> moveIndependentDashboardAppBlocking(
                        normalized,
                        toDashboard,
                        normalizedDashboardMode,
                        formatMethod,
                        reason,
                        completion,
                        null,
                        shutdownToken,
                        null),
                "BydHudIndependentDashboardDisplay");
        try {
            worker.start();
        } catch (RuntimeException error) {
            endMove(normalized);
            notifyMoveCompletion(completion, "worker " + failureDetail(normalized, "move-worker", error));
        }
    }

    //runs explicit widget vehicle commands on the existing move gate, never on the UI thread.
    void requestWidgetMode(int mode, boolean applyProfile, Consumer<String> completion) {
        if (mode < WIDGET_MODE_IPC_OFF || mode > WIDGET_MODE_FULL) {
            notifyWidgetCompletionAsync(completion, "unsupported widget mode=" + mode);
            return;
        }
        invalidatePendingAutomaticTbt("explicit widget command");
        final int dashboardMode = dashboardModeForWidgetForTest(mode);
        final int formatMethod = HudPrefs.dashboardFormatMethod(context, dashboardMode);
        final long token;
        if (!beginMove("", "widget_mode_request mode=" + mode
                + " dashboardMode=" + dashboardMode + " method=" + formatMethod)) {
            notifyWidgetCompletionAsync(completion, "widget command busy");
            return;
        }
        synchronized (lock) {
            token = ++widgetOperationToken;
            widgetOperationActive = true;
            widgetOperationCancelled = false;
        }
        Thread worker = new Thread(() -> runWidgetMode(
                token, mode, dashboardMode, formatMethod, applyProfile, completion),
                "BydHudWidgetModeCommand");
        worker.setDaemon(true);
        worker.start();
    }

    //Queues only the newest route-bound automatic TBT request behind the shared layout gate.
    void requestAutomaticTbt(BooleanSupplier stillCurrent, Consumer<String> completion) {
        if (!isCurrent(stillCurrent)) {
            notifyAutomaticTbtCompletionAsync(
                    completion, "automatic TBT cancelled: route ended");
            return;
        }
        PendingAutomaticTbt previous;
        PendingAutomaticTbt request;
        boolean startNow;
        synchronized (lock) {
            request = new PendingAutomaticTbt(
                    ++automaticTbtToken, stillCurrent, completion);
            previous = pendingAutomaticTbt;
            if (moveInProgress) {
                pendingAutomaticTbt = request;
                startNow = false;
            } else {
                moveInProgress = true;
                startNow = true;
            }
        }
        if (previous != null) {
            notifyAutomaticTbtCompletionAsync(
                    previous.completion, "automatic TBT superseded by newer route");
        }
        if (startNow) {
            remember(new NavAppDisplayState(
                    "", -1, NavAppDisplayState.DISPLAY_UNKNOWN, false,
                    "automatic TBT running token=" + request.token));
            startAutomaticTbt(request);
        } else {
            log("", "automatic_tbt_queued token=" + request.token);
        }
    }

    private void startAutomaticTbt(PendingAutomaticTbt request) {
        Thread worker = new Thread(() -> runAutomaticTbt(request), "BydHudAutomaticTbt");
        worker.setDaemon(true);
        try {
            worker.start();
        } catch (RuntimeException error) {
            endMove("");
            notifyAutomaticTbtCompletion(
                    request.completion,
                    "automatic TBT worker failed: " + failureDetail("", "automatic-tbt-worker", error));
        }
    }

    private void runAutomaticTbt(PendingAutomaticTbt request) {
        String error = "";
        try {
            if (!isCurrent(request.stillCurrent)) {
                error = "automatic TBT cancelled: route ended";
            } else {
                int ownership = autoContainerOwnership();
                if (ownership != DashboardLayoutPolicy.OWNERSHIP_NONE) {
                    error = releasePersistedAutoContainerOwnership(
                            request.stillCurrent, "automatic-tbt-release");
                    if (error.isEmpty()) {
                        error = dispatchAutomaticTbt(
                                DashboardLayoutPolicy.PROTOCOL_NATIVE,
                                request.stillCurrent);
                    }
                }
                if (error.isEmpty()) {
                    error = dispatchAutomaticTbt(
                            DashboardLayoutPolicy.PROTOCOL_TBT,
                            request.stillCurrent);
                }
            }
        } catch (RuntimeException failure) {
            error = "automatic TBT failed: " + failureDetail("", "automatic-tbt", failure);
        } finally {
            endMove("");
            notifyAutomaticTbtCompletion(request.completion, error);
        }
    }

    private String dispatchAutomaticTbt(int operation, BooleanSupplier stillCurrent) {
        String failure = StockNavigationLayout.dispatch(context, operation, stillCurrent);
        return failure.isEmpty()
                ? ""
                : "automatic TBT type " + operation + " failed: " + failure;
    }

    private void invalidatePendingAutomaticTbt(String reason) {
        PendingAutomaticTbt cancelled;
        synchronized (lock) {
            cancelled = pendingAutomaticTbt;
            pendingAutomaticTbt = null;
        }
        if (cancelled != null) {
            log("", "automatic_tbt_cancelled token=" + cancelled.token
                    + " reason=" + safe(reason));
            notifyAutomaticTbtCompletionAsync(
                    cancelled.completion,
                    "automatic TBT cancelled: " + safe(reason));
        }
    }

    private void notifyAutomaticTbtCompletion(Consumer<String> completion, String error) {
        notifyMoveCompletion(completion, error);
    }

    private void notifyAutomaticTbtCompletionAsync(
            Consumer<String> completion, String error) {
        if (completion == null) return;
        Thread worker = new Thread(
                () -> notifyAutomaticTbtCompletion(completion, error),
                "BydHudAutomaticTbtCompletion");
        worker.setDaemon(true);
        worker.start();
    }

    //invalidates a queued widget operation before shutdown starts its explicit return.
    void cancelWidgetModeForShutdown() {
        synchronized (lock) {
            if (widgetOperationActive) {
                widgetOperationCancelled = true;
                log("", "widget_mode_cancelled reason=shutdown");
            }
        }
    }

    private void runWidgetMode(
            long token, int mode, int dashboardMode, int formatMethod,
            boolean applyProfile, Consumer<String> completion) {
        String error = "";
        String owner = "";
        long ownerGeneration = 0L;
        try {
            owner = confirmedDashboardPackage();
            ownerGeneration = widgetProjectionGenerationForPackage(owner);
            if (!isWidgetOperationCurrent(token)) {
                error = widgetCancellationReason();
            } else {
                int ownership = autoContainerOwnership();
                int layoutCommand = DashboardLayoutPolicy.layoutCommand(
                        dashboardMode, formatMethod);
                final String targetOwner = owner;
                error = DashboardLayoutPolicy.executeWidget(mode, layoutCommand, ownership,
                        () -> releasePersistedAutoContainerOwnership(
                                () -> isWidgetOperationCurrent(token), "widget-mode=" + mode),
                        operation -> sendWidgetProtocolOperation(token, operation,
                                mode == WIDGET_MODE_TBT ? "TBT protocol type " + operation : "IPC OFF"),
                        () -> sendWidgetDashboardLayout(targetOwner, token, mode, dashboardMode,
                                formatMethod, layoutCommand));
                if (error.isEmpty()
                        && applyProfile
                        && (mode == WIDGET_MODE_MINI || mode == WIDGET_MODE_FULL)
                        && !owner.isEmpty()) {
                    if (!isWidgetOperationCurrent(token)) {
                        error = widgetCancellationReason();
                    } else {
                        String profileFailure =
                                ClusterProjectionService.applyDashboardProfileForWidget(
                                        context,
                                        owner,
                                        dashboardMode,
                                        "widget-mode=" + mode,
                                        ownerGeneration,
                                        () -> isWidgetOperationCurrent(token));
                        if (!profileFailure.isEmpty()) {
                            error = "partial profile failure: " + profileFailure;
                        } else if (!persistWidgetDashboardMode(
                                owner, dashboardMode, ownerGeneration)) {
                            error = "partial profile failure: stale projection owner";
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            error = "widget command failed: " + failureDetail("", "widget-command", e);
        } finally {
            finishWidgetOperation(token);
            endMove("");
            notifyWidgetCompletion(completion, error);
        }
    }

    private String sendWidgetProtocolOperation(long token, int operation, String label) {
        String failure = StockNavigationLayout.dispatch(
                context, operation, () -> isWidgetOperationCurrent(token));
        return failure.isEmpty() ? "" : label + " failed: " + failure;
    }

    private int persistedWidgetAutoContainerValue() {
        SharedPreferences prefs = dashboardPrefs();
        if (!RuntimeStateEpoch.isCurrent(context, prefs, "widget_")) return 0;
        int value = prefs.getInt(KEY_WIDGET_AUTOCONTAINER_VALUE, 0);
        return value == DashboardLayoutPolicy.AUTOCONTAINER_MINI
                || value == DashboardLayoutPolicy.AUTOCONTAINER_FULL
                ? value
                : 0;
    }

    private void recordWidgetAutoContainerValue(int value) {
        SharedPreferences.Editor editor = RuntimeStateEpoch.stamp(context, dashboardPrefs().edit(), "widget_");
        if (value == DashboardLayoutPolicy.AUTOCONTAINER_MINI
                || value == DashboardLayoutPolicy.AUTOCONTAINER_FULL) {
            editor.putInt(KEY_WIDGET_AUTOCONTAINER_VALUE, value);
        } else if (value == DashboardLayoutPolicy.AUTOCONTAINER_RELEASE) {
            editor.remove(KEY_WIDGET_AUTOCONTAINER_VALUE);
        } else {
            return;
        }
        editor.apply();
    }

    private String sendWidgetDashboardLayout(
            String owner, long token, int mode, int dashboardMode,
            int formatMethod, int command) {
        if (command == DashboardLayoutPolicy.NO_LAYOUT_COMMAND) {
            return isWidgetOperationCurrent(token) ? "" : widgetCancellationReason();
        }
        if (!DashboardLayoutPolicy.isAutoContainerCommand(command)) {
            return sendWidgetProtocolOperation(token, command,
                    "dashboard mode=" + dashboardMode + " method=" + formatMethod);
        }
        if (!isWidgetOperationCurrent(token)) {
            return widgetCancellationReason();
        }
        String normalizedOwner = normalizePackage(owner);
        long leaseGeneration = projectionGenerationForPackage(normalizedOwner);
        if (!normalizedOwner.isEmpty()) {
            String leaseOwner = persistedAutoContainerLeasePackage();
            if (!leaseOwner.isEmpty() && !leaseOwner.equals(normalizedOwner)) {
                return "existing AutoContainer lease retained";
            }
        }
        try {
            LocalAdbBridge.ShellResult result = LocalAdbBridge.runAutoContainer(
                    context, command);
            if (!result.success()) {
                return "widget AutoContainer " + command + " failed: " + result.shortDetail();
            }
            recordWidgetAutoContainerValue(command);
            log(normalizedOwner, "widget_autocontainer_sent mode=" + mode
                    + " dashboardMode=" + dashboardMode + " method=" + formatMethod
                    + " value=" + command);
            // A completed side effect still needs ownership bookkeeping if Shutdown
            // cancelled the following steps while the shell command was in flight.
            if (leaseGeneration > 0L
                    && projectionGenerationForPackage(normalizedOwner) == leaseGeneration) {
                acquireAutoContainerLeaseIfSucceeded(
                        normalizedOwner,
                        command,
                        "",
                        "widget-mode");
            }
            return "";
        } catch (IOException | SecurityException e) {
            return "widget AutoContainer " + command + " failed: "
                    + failureDetail("", "widget-autocontainer:" + command, e);
        }
    }

    private boolean isWidgetOperationCurrent(long token) {
        synchronized (lock) {
            return widgetOperationActive
                    && !widgetOperationCancelled
                    && token == widgetOperationToken
                    && moveInProgress
                    && !HudPrefs.isUserShutdownActive(context);
        }
    }

    private String widgetCancellationReason() {
        return HudPrefs.isUserShutdownActive(context)
                ? "widget command cancelled: shutdown active"
                : "widget command cancelled: stale operation";
    }

    private void finishWidgetOperation(long token) {
        synchronized (lock) {
            if (widgetOperationActive && token == widgetOperationToken) {
                widgetOperationActive = false;
            }
        }
    }

    private void notifyWidgetCompletion(Consumer<String> completion, String error) {
        if (completion == null) return;
        try {
            completion.accept(error == null ? "" : error);
        } catch (RuntimeException e) {
            log("", FailureDiagnostics.format(e, "widget-command", "completion"));
        }
    }

    private void notifyWidgetCompletionAsync(Consumer<String> completion, String error) {
        if (completion == null) return;
        Thread worker = new Thread(
                () -> notifyWidgetCompletion(completion, error),
                "BydHudWidgetModeCompletion");
        worker.setDaemon(true);
        worker.start();
    }

    private boolean persistWidgetDashboardMode(
            String owner, int dashboardMode, long expectedProjectionGeneration) {
        String normalized = normalizePackage(owner);
        synchronized (lock) {
            if (normalized.isEmpty() || !normalized.equals(activeDashboardPackage)) {
                return false;
            }
        }
        if (ClusterProjectionService.projectedGenerationTokenForWidget(normalized)
                != expectedProjectionGeneration) {
            return false;
        }
        persistDashboardProjection(normalized, dashboardMode, "widget-profile");
        return true;
    }

    //Shutdown also releases an idle retained projection, after any in-flight move settles.
    void shutdownDashboardProjection(String reason) {
        DenzaTransferDiagnostics.cancelAll("shutdown " + safe(reason));
        String shutdownReason = "shutdown " + safe(reason);
        synchronized (lock) {
            projectionShutdownRequested = true;
            if (moveInProgress) {
                pendingShutdownReturnPackage = activeDashboardPackage;
                pendingShutdownReturnReason = shutdownReason;
                log(activeDashboardPackage, "dashboard_shutdown_queued reason=" + shutdownReason);
                return;
            }
        }
        returnActiveDashboardToMain(shutdownReason);
    }

    //returns the current dashboard-owned app to main before replacing or shutting down projection.
    void returnActiveDashboardToMain(String reason) {
        if (isShutdownReturnReason(reason) && !HudPrefs.isUserShutdownActive(context)) {
            synchronized (lock) { projectionShutdownRequested = false; }
            log("", "dashboard_shutdown_cancelled reason=runtime-resumed");
            return;
        }
        String active = activeDashboardPackage();
        if (active.isEmpty()) {
            active = persistedDashboardPackage();
        }
        if (active.isEmpty()) {
            active = persistedAutoContainerLeasePackage();
        }
        if (active.isEmpty()) {
            if (isShutdownReturnReason(reason)) {
                releaseRetainedProjectionAfterShutdown(reason);
                return;
            }
            log("", "dashboard_return_main_failed package=missing reason=" + safe(reason));
            return;
        }
        if (isShutdownReturnReason(reason)) {
            synchronized (lock) {
                if (moveInProgress) {
                    pendingShutdownReturnPackage = active;
                    pendingShutdownReturnReason = safe(reason);
                    log(active, "dashboard_return_main_queued reason=" + safe(reason));
                    return;
                }
            }
        }
        moveIndependentDashboardApp(active, false, reason);
    }

    private static boolean isShutdownReturnReason(String reason) {
        return safe(reason).toLowerCase(Locale.ROOT).contains("shutdown");
    }

    boolean isShutdownReturnCurrent(long shutdownToken) {
        return shutdownToken == 0L || (HudPrefs.isUserShutdownActive(context)
                && UserRuntimeSession.PROCESS.isCurrentShutdown(shutdownToken));
    }

    private void releaseRetainedProjectionAfterShutdown(String reason) {
        synchronized (lock) {
            if (!projectionShutdownRequested || moveInProgress) return;
            projectionShutdownRequested = false;
        }
        if (HudPrefs.isUserShutdownActive(context)) {
            ClusterProjectionService.releaseIdleProjectionForShutdown(context, reason);
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private void moveIndependentDashboardAppBlocking(
            String packageName,
            boolean toDashboard,
            int dashboardMode,
            int formatMethod,
            String reason,
            Consumer<String> completion,
            BooleanSupplier requestCurrent,
            long shutdownToken,
            NavAppDisplayState admittedState) {
        DenzaTransferDiagnostics.Request diagnostic = null;
        try {
        final int layoutCommand = DashboardLayoutPolicy.layoutCommand(
                dashboardMode, formatMethod);
        if (!HudPrefs.isUserShutdownActive(context) && !isShutdownReturnReason(reason)) {
            try {
                DenzaTransferDiagnostics.CaptureTarget target =
                        LogcatRecorder.diagnosticTarget(context);
                if (DenzaTransferDiagnostics.hasCaptureTarget(target)) {
                    NavAppDisplayState cachedBefore = admittedState == null
                            ? lastState(packageName) : admittedState;
                    diagnostic = DenzaTransferDiagnostics.beginTransfer(
                            context,
                            target,
                            packageName,
                            toDashboard,
                            dashboardMode,
                            formatMethod,
                            reason,
                            cachedBefore,
                            ClusterProjectionService.cachedDiagnosticSnapshot());
                }
            } catch (RuntimeException error) {
                log(packageName, FailureDiagnostics.format(error, "denza-diagnostic", "start"));
            }
        }
            if (!isShutdownReturnCurrent(shutdownToken)) return;
            if (packageName.isEmpty()) {
                remember(new NavAppDisplayState(
                        packageName,
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        "independent dashboard failed: empty package"));
                return;
            }
            final long returnIntentGeneration = projectionGenerationForPackage(packageName);
            NavAppDisplayState current = admittedState == null
                    ? checkDisplay(packageName, toDashboard
                            ? "independent-dashboard-precheck"
                            : "independent-return-precheck")
                    : admittedState;
            if (toDashboard && !isShutdownReturnReason(reason) && isShutdownReturnCurrent(shutdownToken)) {
                current = recoverSurfaceForMove(packageName, current, -1, reason, requestCurrent);
            }
            if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                remember(new NavAppDisplayState(packageName, current.taskId, current.displayId,
                        current.visible, "steering transfer blocked: request changed"));
                return;
            }
            if (current.taskId < 0) {
                if (!toDashboard && current.isConfirmedMissingTask()) {
                    BooleanSupplier stillCurrent = () -> isShutdownReturnCurrent(shutdownToken)
                            && (requestCurrent == null || requestCurrent.getAsBoolean())
                            && projectionGenerationForPackage(packageName) == returnIntentGeneration;
                    String cleanupFailure = ClusterProjectionService.finishMissingTaskProjection(packageName, stillCurrent);
                    if (!stillCurrent.getAsBoolean()) {
                        remember(new NavAppDisplayState(packageName, -1, NavAppDisplayState.DISPLAY_UNKNOWN,
                                false, "return cleanup blocked: request changed"));
                        return;
                    }
                    if (cleanupFailure.isEmpty()) {
                        clearReturnedProjectionIntent(packageName, returnIntentGeneration, "task-already-closed:" + safe(reason));
                        cleanupFailure = releaseAutoContainerLeaseIfRequested(
                                packageName, returnIntentGeneration, true, reason);
                    }
                    remember(new NavAppDisplayState(packageName, -1, NavAppDisplayState.DISPLAY_UNKNOWN,
                            false, cleanupFailure.isEmpty() ? "independent dashboard already closed"
                                    : "independent dashboard already closed; cleanup failed: " + cleanupFailure));
                    return;
                }
                remember(new NavAppDisplayState(
                        packageName,
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        "independent dashboard failed: " + current.status));
                return;
            }
            if (!SteeringTransferPolicy.canToggleTask(
                    current, observedDisplay(packageName, current))) {
                remember(new NavAppDisplayState(packageName, current.taskId, current.displayId,
                        current.visible, "independent dashboard failed: task/display state unknown"));
                return;
            }
            if (!toDashboard) {
                if (!isShutdownReturnCurrent(shutdownToken)) return;
                long returnGeneration = projectionGenerationForPackage(packageName);
                if (current.displayId != MAIN_DISPLAY_ID
                        && !isConfirmedProjectedDashboardDisplay(packageName, current)) {
                    NavAppDisplayState returned = moveTaskToDisplayBlocking(
                            packageName,
                            MAIN_DISPLAY_ID,
                            "foreign-display return-main " + safe(reason),
                            requestCurrent,
                            current);
                    boolean onMain = returned.taskId >= 0
                            && returned.displayId == MAIN_DISPLAY_ID;
                    boolean surfaceReady = !onMain || ensureWazeSurfaceOnDisplay(
                            packageName, MAIN_DISPLAY_ID, "foreign-display-return:" + safe(reason));
                    remember(new NavAppDisplayState(
                            packageName,
                            returned.taskId,
                            returned.displayId,
                            returned.visible,
                            onMain
                                    ? surfaceReady
                                            ? "foreign display returned to main"
                                            : "foreign display returned to main; surface handoff failed"
                                    : "foreign display return failed display=" + returned.displayId));
                    return;
                }
                if (current.displayId == MAIN_DISPLAY_ID
                        && !ClusterProjectionService.isProjectedPackageCurrent(packageName)) {
                    boolean surfaceReady = ensureWazeSurfaceOnDisplay(
                            packageName, MAIN_DISPLAY_ID,
                            "dashboard-already-main:" + safe(reason));
                    if (!isShutdownReturnCurrent(shutdownToken)) return;
                    synchronized (lock) {
                        if (packageName.equals(activeDashboardPackage)) {
                            activeDashboardPackage = "";
                        }
                    }
                    clearDashboardProjection("independent-dashboard-already-main:" + safe(reason));
                    String releaseFailure = releaseAutoContainerLeaseIfRequested(
                            packageName, returnGeneration, true, reason);
                    remember(new NavAppDisplayState(
                            packageName,
                            current.taskId,
                            current.displayId,
                            current.visible,
                            autoContainerStatus(surfaceReady
                                    ? "independent dashboard already on main"
                                    : "independent dashboard already on main; surface handoff failed",
                                    releaseFailure)));
                    return;
                }
                CountDownLatch returnCompleted = new CountDownLatch(1);
                AtomicReference<NavAppDisplayState> returnResult = new AtomicReference<>(current);
                AtomicBoolean returnOpen = new AtomicBoolean(true);
                ClusterProjectionService.returnToMain(
                        context,
                        packageName,
                        "independent-dashboard return-main " + safe(reason),
                        shutdownToken,
                        current,
                        () -> returnOpen.get()
                                && (requestCurrent == null || requestCurrent.getAsBoolean()),
                        state -> {
                            if (state != null) returnResult.set(state);
                            returnCompleted.countDown();
                        });
                log(packageName, "dashboard_return_main_requested package=" + packageName
                        + " reason=" + safe(reason));
                NavAppDisplayState confirmed = awaitTransferCompletion(
                        returnCompleted,
                        returnResult,
                        DISPLAY_CONFIRM_TIMEOUT_MS,
                        () -> isShutdownReturnCurrent(shutdownToken));
                returnOpen.set(false);
                if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                    remember(new NavAppDisplayState(packageName, confirmed.taskId,
                            confirmed.displayId, confirmed.visible,
                            "return completion fenced: request changed"));
                    return;
                }
                if (!isShutdownReturnCurrent(shutdownToken)) return;
                boolean onMain = confirmed.taskId >= 0
                        && confirmed.displayId == MAIN_DISPLAY_ID;
                boolean surfaceReady = !onMain || ensureWazeSurfaceOnDisplay(
                        packageName, MAIN_DISPLAY_ID, "dashboard-return:" + safe(reason));
                if (!isShutdownReturnCurrent(shutdownToken)) return;
                synchronized (lock) {
                    if (onMain
                            && packageName.equals(activeDashboardPackage)) {
                        activeDashboardPackage = "";
                    }
                }
                boolean projectionReleased = false;
                if (onMain) {
                    clearDashboardProjection("independent-dashboard-return:" + safe(reason));
                    log(packageName, "dashboard_return_clear_after_confirm package=" + packageName);
                    projectionReleased = waitForProjectionRelease(
                            packageName, "independent-return-release");
                } else {
                    log(packageName, "dashboard_return_main_failed package=" + packageName
                            + " task=" + confirmed.taskId
                            + " display=" + confirmed.displayId
                            + " reason=" + safe(reason));
                }
                if (!isShutdownReturnCurrent(shutdownToken)) return;
                String releaseFailure = releaseAutoContainerLeaseIfRequested(
                        packageName, returnGeneration, onMain, reason);
                String returnStatus = onMain
                        ? surfaceReady
                                ? projectionReleased
                                        ? "independent dashboard returned to main"
                                        : "independent dashboard returned to main; projection release pending"
                                : "independent dashboard returned to main; surface handoff failed"
                        : "independent dashboard return failed display=" + confirmed.displayId;
                remember(new NavAppDisplayState(
                        packageName,
                        confirmed.taskId,
                        confirmed.displayId,
                        confirmed.visible,
                        autoContainerStatus(returnStatus, releaseFailure)));
                return;
            }
            boolean alreadyProjected = isConfirmedProjectedDashboardDisplay(packageName, current);
            String returnedPrevious = alreadyProjected ? ""
                    : returnPreviousDashboardApp(
                            packageName, layoutCommand, reason, requestCurrent);
            if (returnedPrevious == null) {
                remember(new NavAppDisplayState(
                        packageName,
                        current.taskId,
                        current.displayId,
                        current.visible,
                        "independent dashboard blocked: previous app not on main"));
                return;
            }
            if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                if (!returnedPrevious.isEmpty()) {
                    String cancelledReason = "steering-successor-cancelled:" + safe(reason);
                    ClusterProjectionService.returnToMain(context, returnedPrevious, cancelledReason);
                    if (waitForProjectionRelease(returnedPrevious, cancelledReason)) {
                        releaseAutoContainerLeaseAfterFailedSuccessor(packageName, cancelledReason);
                    }
                }
                remember(new NavAppDisplayState(packageName, current.taskId, current.displayId,
                        current.visible, "steering transfer blocked: request changed"));
                return;
            }
            if (alreadyProjected) {
                ClusterProjectionService.startProjection(
                        context,
                        packageName,
                        dashboardMode,
                        "dashboard-existing:" + safe(reason));
                boolean surfaceReady = ensureWazeSurfaceOnDisplay(
                        packageName, current.displayId, "dashboard-existing:" + safe(reason));
                reconcileConfirmedDashboardOwnership(
                        packageName,
                        current,
                        dashboardMode,
                        "independent-dashboard-already-projected:" + safe(reason));
                String layoutFailure = applyDashboardLayout(
                        packageName, dashboardMode, formatMethod, layoutCommand,
                        requestCurrent, "existing-dashboard");
                remember(new NavAppDisplayState(
                        packageName,
                        current.taskId,
                        current.displayId,
                        current.visible,
                        autoContainerStatus(
                                !surfaceReady
                                        ? "independent dashboard projection retained; surface handoff failed"
                                        : "independent dashboard projection retained",
                                layoutFailure)));
                return;
            }
            CountDownLatch projectionCompleted = new CountDownLatch(1);
            AtomicReference<NavAppDisplayState> projectionResult = new AtomicReference<>(current);
            AtomicBoolean projectionOpen = new AtomicBoolean(true);
            ClusterProjectionService.startProjection(
                    context, packageName, dashboardMode, safe(reason), current,
                    () -> projectionOpen.get()
                            && (requestCurrent == null || requestCurrent.getAsBoolean()),
                    state -> {
                        if (state != null) projectionResult.set(state);
                        projectionCompleted.countDown();
                    });
            NavAppDisplayState confirmed = awaitTransferCompletion(
                    projectionCompleted,
                    projectionResult,
                    PROJECTED_DISPLAY_CONFIRM_TIMEOUT_MS,
                    requestCurrent == null ? () -> true : requestCurrent);
            projectionOpen.set(false);
            if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                remember(new NavAppDisplayState(packageName, confirmed.taskId,
                        confirmed.displayId, confirmed.visible,
                        "projection completion fenced: request changed"));
                return;
            }
            if (!isConfirmedProjectedDashboardDisplay(packageName, confirmed)
                    || confirmed.taskId < 0 || !confirmed.visible) {
                ClusterProjectionService.returnToMain(
                        context,
                        packageName,
                        "dashboard-confirmation-failed:" + safe(reason));
                clearDashboardProjection(
                        "dashboard-confirmation-failed:" + safe(reason));
                releaseAutoContainerLeaseAfterFailedSuccessor(
                        packageName, "dashboard-confirmation-failed:" + safe(reason));
                remember(new NavAppDisplayState(
                        packageName,
                        confirmed.taskId,
                        confirmed.displayId,
                        confirmed.visible,
                        "independent dashboard projection not confirmed"));
                return;
            }
            long confirmedOwnerToken =
                    ClusterProjectionService.projectedGenerationTokenForWidget(packageName);
            ClusterProjectionService.confirmProjectionVisible(
                    packageName, confirmed.displayId, confirmedOwnerToken);
            reconcileConfirmedDashboardOwnership(
                    packageName,
                    confirmed,
                    dashboardMode,
                    "independent-dashboard-confirmed:" + safe(reason));
            boolean surfaceReady = ensureWazeSurfaceOnDisplay(
                    packageName, confirmed.displayId, "dashboard-confirmed:" + safe(reason));
            String layoutFailure = applyDashboardLayout(
                    packageName, dashboardMode, formatMethod, layoutCommand,
                    requestCurrent, "dashboard-confirmed");
            remember(new NavAppDisplayState(
                    packageName,
                    confirmed.taskId,
                    confirmed.displayId,
                    confirmed.visible,
                    autoContainerStatus(
                            !surfaceReady
                                    ? "independent dashboard projection confirmed; surface handoff failed"
                                    : "independent dashboard projection confirmed",
                            layoutFailure)));
        } catch (RuntimeException e) {
            remember(new NavAppDisplayState(
                    packageName,
                    -1,
                    NavAppDisplayState.DISPLAY_UNKNOWN,
                    false,
                    "independent dashboard failed: "
                            + failureDetail(packageName, "independent-dashboard", e)));
        } finally {
            String completionError = completionErrorForState(packageName);
            endMove(packageName);
            notifyMoveCompletion(completion, completionError);
            DenzaTransferDiagnostics.completeTransfer(diagnostic, completionError);
        }
    }

    private String completionErrorForState(String packageName) {
        String status = lastState(packageName).status.toLowerCase(Locale.ROOT);
        return status.contains("failed") || status.contains("blocked")
                || status.contains("unknown") || status.contains("unavailable")
                || status.contains("not confirmed")
                ? lastState(packageName).status
                : "";
    }

    private void notifyMoveCompletion(Consumer<String> completion, String error) {
        if (completion == null) return;
        try {
            completion.accept(error == null ? "" : error);
        } catch (RuntimeException callbackError) {
            log("", FailureDiagnostics.format(callbackError, "display-move", "completion"));
        }
    }

    private void reportSteeringFailure(String packageName, String detail) {
        String safeDetail = safe(detail);
        log(packageName, "steering_transfer_failed detail=" + safeDetail);
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(
                context,
                HudPrefs.isUaLanguage(context)
                        ? "Не вдалося перенести застосунок"
                        : HudPrefs.isRuLanguage(context)
                                ? "Не удалось перенести приложение"
                                : "Unable to transfer app",
                Toast.LENGTH_LONG).show());
    }

    //Publishes a service-side output failure through the existing cached status listener.
    void recordProjectionOutputFailure(String packageName, String detail) {
        NavAppDisplayState current = lastState(packageName);
        remember(new NavAppDisplayState(
                current.packageName,
                current.taskId,
                current.displayId,
                current.visible,
                "projection output failed: " + safe(detail)));
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(
                context,
                HudPrefs.isUaLanguage(context)
                        ? "Не вдалося підготувати чорне тло панелі приладів"
                        : HudPrefs.isRuLanguage(context)
                                ? "Не удалось подготовить чёрный фон приборной панели"
                                : "Unable to prepare dashboard black output",
                Toast.LENGTH_LONG).show());
    }

    //sends only explicit compositor transitions; ordinary task moves stay layout-neutral.
    private String sendAutoContainerIfRequested(
            String packageName, int value, boolean requested, String reason) {
        if (!requested || value == 0) {
            return "";
        }
        if (DashboardLayoutPolicy.isAutoContainerCommand(value)) {
            String existingLease = persistedAutoContainerLeasePackage();
            String normalized = normalizePackage(packageName);
            if (!existingLease.isEmpty() && !existingLease.equals(normalized)) {
                log(normalized, "dashboard_autocontainer_skipped_existing_lease="
                        + existingLease + " reason=" + safe(reason));
                return "existing AutoContainer lease retained";
            }
        }
        try {
            LocalAdbBridge.ShellResult result = LocalAdbBridge.runAutoContainer(context, value);
            if (result.success()) {
                if (DashboardLayoutPolicy.isAutoContainerCommand(value)
                        || value == DashboardLayoutPolicy.AUTOCONTAINER_RELEASE) {
                    recordWidgetAutoContainerValue(value);
                }
                log(packageName, "dashboard_autocontainer_sent value=" + value
                        + " reason=" + safe(reason));
                return "";
            }
            String detail = result.shortDetail();
            log(packageName, "dashboard_autocontainer_failed value=" + value
                    + " reason=" + safe(reason) + " detail=" + detail);
            return "layout command failed: " + safe(detail);
        } catch (IOException | SecurityException e) {
            String detail = failureDetail(packageName, "dashboard-layout:" + value, e);
            log(packageName, "dashboard_autocontainer_rejected value=" + value
                    + " reason=" + safe(reason) + " detail=" + detail);
            return "layout command failed: " + detail;
        }
    }

    private String applyDashboardLayout(
            String packageName,
            int dashboardMode,
            int formatMethod,
            int command,
            BooleanSupplier requestCurrent,
            String reason) {
        if (!DashboardLayoutPolicy.supportsDashboardMode(dashboardMode)) return "";
        BooleanSupplier current = requestCurrent == null ? () -> true : requestCurrent;
        int ownership = autoContainerOwnership();
        log(packageName, "dashboard_layout_apply mode=" + dashboardMode
                + " method=" + formatMethod + " command=" + command
                + " reason=" + safe(reason));
        if (DashboardLayoutPolicy.shouldReleaseBeforeDashboard(command, ownership)) {
            String releaseFailure = releasePersistedAutoContainerOwnership(
                    current, reason + "-before-dashboard");
            if (!releaseFailure.isEmpty()) return releaseFailure;
        }
        if (command == DashboardLayoutPolicy.NO_LAYOUT_COMMAND) {
            return isCurrent(current) ? "" : "layout command cancelled: stale request";
        }
        if (!DashboardLayoutPolicy.isAutoContainerCommand(command)) {
            String failure = StockNavigationLayout.dispatch(
                    context, command, current);
            return failure.isEmpty() ? "" : "layout command failed: " + failure;
        }
        if (!isCurrent(current)) return "layout command cancelled: stale request";
        String failure = sendAutoContainerIfRequested(
                packageName,
                command,
                true,
                reason);
        acquireAutoContainerLeaseIfSucceeded(
                packageName, command, failure, reason);
        return failure;
    }

    private int autoContainerOwnership() {
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        return DashboardLayoutPolicy.ownershipKind(
                persistedWidgetAutoContainerValue(),
                !leasePackage.isEmpty() && leaseGeneration > 0L);
    }

    private String releasePersistedAutoContainerOwnership(
            BooleanSupplier stillCurrent, String reason) {
        if (autoContainerOwnership() == DashboardLayoutPolicy.OWNERSHIP_NONE) return "";
        if (!isCurrent(stillCurrent)) return "layout command cancelled: stale request";
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        String failure = sendAutoContainerIfRequested(
                leasePackage,
                DashboardLayoutPolicy.AUTOCONTAINER_RELEASE,
                true,
                reason);
        if (!failure.isEmpty()) return failure;
        if (!leasePackage.isEmpty() && leaseGeneration > 0L) {
            clearAutoContainerLeaseIfExact(leasePackage, leaseGeneration, reason);
        }
        return "";
    }

    private static String autoContainerStatus(String base, String failure) {
        String safeBase = base == null ? "" : base;
        return failure == null || failure.isEmpty()
                ? safeBase
                : safeBase + "; " + failure;
    }

    private void acquireAutoContainerLeaseIfSucceeded(
            String packageName, int command, String layoutFailure, String reason) {
        if (!DashboardLayoutPolicy.isAutoContainerCommand(command)
                || (layoutFailure != null && !layoutFailure.isEmpty())) return;
        long generation = projectionGenerationForPackage(packageName);
        if (generation <= 0L) return;
        String normalized = normalizePackage(packageName);
        String existingLease = persistedAutoContainerLeasePackage();
        if (!existingLease.isEmpty() && !existingLease.equals(normalized)) {
            log(normalized, "dashboard_autocontainer_lease_acquire_skipped_existing="
                    + existingLease + " generation=" + generation
                    + " reason=" + safe(reason));
            return;
        }
        RuntimeStateEpoch.stamp(context, dashboardPrefs().edit(), "lease_")
                .putString(KEY_AUTOCONTAINER_LEASE_PACKAGE, normalized)
                .putLong(KEY_AUTOCONTAINER_LEASE_GENERATION, generation)
                .apply();
        log(packageName, "dashboard_autocontainer_lease_acquired generation="
                + generation + " reason=" + safe(reason));
    }

    private String releaseAutoContainerLeaseIfRequested(
            String packageName, long generation, boolean projectionReleased, String reason) {
        if (!projectionReleased || !isUserRequestedReturnForTest(reason)) return "";
        return releaseAutoContainerLease(packageName, generation, "return-release", reason);
    }

    private String releaseAutoContainerLease(
            String packageName, long generation, String operation, String reason) {
        String normalized = normalizePackage(packageName);
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        if (!normalized.equals(leasePackage) || generation <= 0L || leaseGeneration != generation) {
            log(normalized, "dashboard_autocontainer_release_skipped leasePackage="
                    + leasePackage + " leaseGeneration=" + leaseGeneration
                    + " generation=" + generation + " reason=" + safe(reason));
            return "";
        }
        String failure = sendAutoContainerIfRequested(
                normalized, DashboardLayoutPolicy.AUTOCONTAINER_RELEASE, true, operation);
        if (failure == null || failure.isEmpty()) {
            if (clearAutoContainerLeaseIfExact(
                    normalized, generation, operation + ":" + safe(reason))) {
                log(normalized, "dashboard_autocontainer_lease_released operation="
                        + operation + " generation=" + generation + " reason=" + safe(reason));
            }
        } else {
            log(normalized, "dashboard_autocontainer_lease_retained operation="
                    + operation + " generation=" + generation + " reason=" + safe(reason));
        }
        return failure == null ? "" : failure;
    }

    private void releaseAutoContainerLeaseAfterFailedSuccessor(
            String successorPackage, String reason) {
        String previousPackage = normalizePackage(pendingAutoContainerLeaseTransferFrom);
        String successor = normalizePackage(successorPackage);
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        long pendingGeneration = pendingAutoContainerLeaseTransferGeneration;
        if (previousPackage.isEmpty() || successor.isEmpty()
                || pendingGeneration <= 0L
                || !previousPackage.equals(leasePackage)
                || leaseGeneration != pendingGeneration
                || !isDirectNavigatorReplacement(previousPackage, successor)) {
            return;
        }
        NavAppDisplayState previous = waitForMainDisplay(
                previousPackage, "failed-successor-previous-main-confirm");
        NavAppDisplayState successorState = waitForMainDisplay(
                successor, "failed-successor-successor-main-confirm");
        boolean previousOnMain = isOnMainDisplay(previous);
        boolean successorOnMain = isOnMainDisplay(successorState);
        boolean noProjectionOwner = waitForProjectionRelease(
                successor,
                "failed-successor-projection-release");
        if (!shouldReleaseAutoContainerLeaseAfterFailedSuccessorForTest(
                previousOnMain, successorOnMain, noProjectionOwner,
                previousPackage, successor,
                previousPackage, pendingGeneration,
                leasePackage, leaseGeneration)) {
            return;
        }
        releaseAutoContainerLease(
                previousPackage, pendingGeneration, "failed-successor-release", reason);
    }

    private boolean isOnMainDisplay(NavAppDisplayState state) {
        return state != null
                && state.taskId >= 0
                && state.displayId == MAIN_DISPLAY_ID;
    }

    private void clearAutoContainerLease(String reason) {
        String previous = persistedAutoContainerLeasePackage();
        dashboardPrefs().edit()
                .remove(KEY_AUTOCONTAINER_LEASE_PACKAGE)
                .remove(KEY_AUTOCONTAINER_LEASE_GENERATION)
                .apply();
        if (!previous.isEmpty()) {
            log(previous, "dashboard_autocontainer_lease_clear reason=" + safe(reason));
        }
    }

    private boolean clearAutoContainerLeaseIfExact(
            String packageName, long generation, String reason) {
        String normalized = normalizePackage(packageName);
        SharedPreferences prefs = dashboardPrefs();
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        if (!normalized.equals(leasePackage)
                || generation <= 0L
                || leaseGeneration != generation) {
            log(normalized, "dashboard_autocontainer_lease_clear_skipped"
                    + " leasePackage=" + leasePackage
                    + " leaseGeneration=" + leaseGeneration
                    + " package=" + normalized
                    + " generation=" + generation
                    + " reason=" + safe(reason));
            return false;
        }
        prefs.edit()
                .remove(KEY_AUTOCONTAINER_LEASE_PACKAGE)
                .remove(KEY_AUTOCONTAINER_LEASE_GENERATION)
                .apply();
        log(normalized, "dashboard_autocontainer_lease_clear reason=" + safe(reason));
        return true;
    }

    private String persistedAutoContainerLeasePackage() {
        SharedPreferences prefs = dashboardPrefs();
        return RuntimeStateEpoch.isCurrent(context, prefs, "lease_")
                ? normalizePackage(prefs.getString(KEY_AUTOCONTAINER_LEASE_PACKAGE, "")) : "";
    }

    private long persistedAutoContainerLeaseGeneration() {
        SharedPreferences prefs = dashboardPrefs();
        return RuntimeStateEpoch.isCurrent(context, prefs, "lease_")
                ? prefs.getLong(KEY_AUTOCONTAINER_LEASE_GENERATION, 0L) : 0L;
    }

    //Returns the retired package, empty when none was returned, or null if return failed.
    private String returnPreviousDashboardApp(
            String nextPackageName,
            int nextLayoutCommand,
            String reason,
            BooleanSupplier requestCurrent) {
        String previous = confirmedDashboardPackage();
        if (previous.isEmpty()) {
            String recoveryCandidate = persistedDashboardPackage();
            if (!recoveryCandidate.isEmpty() && !recoveryCandidate.equals(nextPackageName)) {
                checkDisplay(recoveryCandidate, "previous-dashboard-recovery-check");
                previous = confirmedDashboardPackage();
            }
        }
        if (previous.isEmpty() || previous.equals(nextPackageName)) {
            return "";
        }
        log(previous, "return_previous_dashboard_app next=" + nextPackageName
                + " reason=" + safe(reason));
        NavAppDisplayState returned = moveTaskToDisplayBlocking(
                previous,
                MAIN_DISPLAY_ID,
                "replaced-by-" + nextPackageName,
                requestCurrent);
        NavAppDisplayState confirmed = returned.displayId == MAIN_DISPLAY_ID
                ? returned
                : waitForMainDisplay(previous, "return-previous-dashboard-confirm");
        boolean onMain = confirmed.taskId >= 0
                && confirmed.displayId == MAIN_DISPLAY_ID;
        if (onMain) {
            prepareAutoContainerLeaseTransfer(
                    previous,
                    nextPackageName,
                    nextLayoutCommand);
            if (!ensureWazeSurfaceOnDisplay(
                    previous, MAIN_DISPLAY_ID,
                    "return-previous-dashboard:" + safe(reason))) {
                log(previous, "return_previous_dashboard_app surface_handoff_failed next="
                        + nextPackageName + " reason=" + safe(reason));
            }
            synchronized (lock) {
                if (previous.equals(activeDashboardPackage)) {
                    activeDashboardPackage = "";
                }
            }
            clearDashboardProjection("return-previous-dashboard:" + safe(reason));
            return previous;
        }
        log(previous, "return_previous_dashboard_app failed task=" + confirmed.taskId
                + " display=" + confirmed.displayId
                + " next=" + nextPackageName);
        return null;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    // ponytail: one projection is active, so a global move lock is enough.
    synchronized NavAppDisplayState moveTaskToDisplayBlocking(
            String packageName,
            int targetDisplay,
            String reason) {
        return moveTaskToDisplayBlocking(packageName, targetDisplay, reason, null);
    }

    synchronized NavAppDisplayState moveTaskToDisplayBlocking(
            String packageName,
            int targetDisplay,
            String reason,
            BooleanSupplier requestCurrent) {
        return moveTaskToDisplayBlocking(
                packageName, targetDisplay, reason, requestCurrent, null);
    }

    synchronized NavAppDisplayState moveTaskToDisplayBlocking(
            String packageName,
            int targetDisplay,
            String reason,
            BooleanSupplier requestCurrent,
            NavAppDisplayState admittedState) {
        String normalized = normalizePackage(packageName);
        String label = "move_to_display";
        long startedMs = SystemClock.elapsedRealtime();
        //An admitted state represents the operation owner's already completed fresh query.
        int queries = 1;
        int moves = 0;
        long preparationMs = 0L;
        long queryMs = 0L;
        long moveMs = 0L;
        long confirmationMs = 0L;
        try {
            if (normalized.isEmpty()) {
                return remember(new NavAppDisplayState(
                        normalized,
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        label + " failed: empty package"));
            }
            NavAppDisplayState current = admittedState == null
                    ? checkDisplay(normalized, reason) : admittedState;
            if (admittedState == null && !isShutdownReturnReason(reason)) {
                current = recoverSurfaceForMove(
                        normalized, current, targetDisplay, reason, requestCurrent);
            }
            if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                return remember(new NavAppDisplayState(normalized, current.taskId, current.displayId,
                        current.visible, label + " blocked: request changed"));
            }
            if (usesSurfaceTarget(normalized)) {
                // The projection service can carry an admitted observation across a recreation.
                NavAppDisplayState target = checkDisplay(normalized, "surface-move:" + safe(reason));
                if (target.taskId < 0 || (admittedState != null && target.taskId != admittedState.taskId)) {
                    return remember(new NavAppDisplayState(normalized, -1,
                            NavAppDisplayState.DISPLAY_UNKNOWN, false,
                            "Surface task missing or changed before transfer"));
                }
                return remember(moveTaskIdToDisplayBlocking(normalized, target.taskId,
                        targetDisplay, reason, requestCurrent));
            }
            if (current.taskId < 0) {
                return remember(new NavAppDisplayState(
                        normalized,
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        label + " failed: task missing"));
            }
            if (current.displayId == targetDisplay) {
                return remember(new NavAppDisplayState(
                        normalized,
                        current.taskId,
                        current.displayId,
                        current.visible,
                        label + " skipped: already on display " + targetDisplay));
            }
            if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                return remember(new NavAppDisplayState(normalized, current.taskId, current.displayId,
                        current.visible, label + " blocked: request changed before command"));
            }
            long preparationStartedMs = SystemClock.elapsedRealtime();
            String outputFailure = ClusterProjectionService.prepareOutputForTaskMove(
                    normalized,
                    current.taskId,
                    current.displayId,
                    targetDisplay,
                    requestCurrent);
            preparationMs = SystemClock.elapsedRealtime() - preparationStartedMs;
            if (!outputFailure.isEmpty()) {
                return remember(new NavAppDisplayState(
                        normalized,
                        current.taskId,
                        current.displayId,
                        current.visible,
                        label + " failed: " + outputFailure));
            }
            if (current.bounds == null) {
                NavAppDisplayState measured = checkTaskId(normalized, current.taskId, label + "-bounds");
                if (measured == null || measured.displayId != current.displayId) {
                    throw new IOException("Task changed before bounds capture");
                }
                current = measured;
            }
            android.graphics.Rect targetBounds = boundsForMove(normalized, current, targetDisplay);
            String command = "cmd activity display move-stack " + current.taskId + " " + targetDisplay;
            BooleanSupplier currentGate = taskOwnerGate(normalized, requestCurrent);
            TaskMoveSequencer.Result sequence = TaskMoveSequencer.execute(
                    current,
                    targetDisplay,
                    currentGate,
                    new TaskMoveSequencer.Io() {
                        @Override
                        public NavAppDisplayState query(String stage) {
                            return checkDisplay(normalized, label + "-" + stage);
                        }

                        @Override
                        public TaskMoveSequencer.CommandResult move(String stage) throws IOException {
                            LocalAdbBridge.ShellResult result = runMutationCommandOnce(
                                    normalized,
                                    command,
                                    label + "-" + stage + " target=" + targetDisplay
                                            + " reason=" + safe(reason));
                            return new TaskMoveSequencer.CommandResult(
                                    result.success(), result.shortDetail());
                        }
                    });
            queries = sequence.queries;
            moves = sequence.moves;
            queryMs = sequence.queryMs;
            moveMs = sequence.moveMs;
            confirmationMs = sequence.confirmationMs;
            NavAppDisplayState confirmed = sequence.state == null
                    ? new NavAppDisplayState(normalized, current.taskId,
                            NavAppDisplayState.DISPLAY_UNKNOWN, false, "confirmation missing")
                    : sequence.state;
            if (!sequence.current) {
                return remember(new NavAppDisplayState(
                        normalized,
                        confirmed.taskId,
                        confirmed.displayId,
                        confirmed.visible,
                        label + " blocked: request changed after command"));
            }
            if (!sequence.error.isEmpty()) {
                return remember(new NavAppDisplayState(
                        normalized,
                        confirmed.taskId,
                        confirmed.displayId,
                        confirmed.visible,
                        label + " failed: " + sequence.error));
            }
            if (confirmed.displayId == targetDisplay && targetBounds != null) {
                String geometryFailure = resizeTaskBounds(normalized, current, targetDisplay, targetBounds,
                        currentGate, label);
                if (!geometryFailure.isEmpty()) {
                    return remember(new NavAppDisplayState(normalized, current.taskId,
                            NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " failed: " + geometryFailure));
                }
                confirmed = checkTaskId(normalized, current.taskId, label + "-bounds-confirmed");
            }
            if (confirmed != null && confirmed.displayId == targetDisplay) {
                return remember(new NavAppDisplayState(
                        normalized,
                        confirmed.taskId,
                        confirmed.displayId,
                        confirmed.visible,
                        label + " ok from=" + current.displayId + " to=" + targetDisplay, confirmed.bounds));
            }
            return remember(new NavAppDisplayState(normalized, current.taskId,
                    confirmed == null ? NavAppDisplayState.DISPLAY_UNKNOWN : confirmed.displayId,
                    confirmed != null && confirmed.visible, label + " check failed target=" + targetDisplay));
        } catch (IOException | SecurityException e) {
            return remember(new NavAppDisplayState(
                    normalized,
                    -1,
                    NavAppDisplayState.DISPLAY_UNKNOWN,
                    false,
                    label + " failed: " + failureDetail(normalized, label, e)));
        } finally {
            log(normalized, "transfer_operation elapsedMs="
                    + (SystemClock.elapsedRealtime() - startedMs)
                    + " queries=" + queries + " moves=" + moves
                    + " preparationMs=" + preparationMs
                    + " readbackMs=" + queryMs + " moveMs=" + moveMs
                    + " confirmationMs=" + confirmationMs
                    + " target=" + targetDisplay + " reason=" + safe(reason));
        }
    }

    private boolean ensureWazeSurfaceOnDisplay(
            String logicalPackage, int targetDisplay, String reason) {
        if (!usesSurfaceTarget(logicalPackage)) return true;
        boolean ready = NavHudLiveSender.get(context).ensureWazeSurfaceOnDisplayBlocking(
                targetDisplay, reason, WAZE_SURFACE_HANDOFF_TIMEOUT_MS);
        log(logicalPackage, "waze_surface_handoff target=" + targetDisplay
                + " actual=" + WazeSurfaceActivity.activeDisplayId()
                + " task=" + WazeSurfaceActivity.activeTaskId()
                + " ready=" + ready
                + " reason=" + safe(reason));
        return ready;
    }

    synchronized NavAppDisplayState moveTaskIdToDisplayBlocking(
            String logicalPackage,
            int taskId,
            int targetDisplay,
            String reason) {
        return moveTaskIdToDisplayBlocking(
                logicalPackage, taskId, targetDisplay, reason, () -> true);
    }

    synchronized NavAppDisplayState moveTaskIdToDisplayBlocking(
            String logicalPackage,
            int taskId,
            int targetDisplay,
            String reason,
            BooleanSupplier requestCurrent) {
        String normalized = normalizePackage(logicalPackage);
        String label = "move_task_to_display";
        long startedMs = SystemClock.elapsedRealtime();
        int queries = 1;
        int moves = 0;
        boolean surfacePrepared = false;
        long queryMs = 0L;
        long moveMs = 0L;
        long confirmationMs = 0L;
        try {
            if (normalized.isEmpty() || taskId < 0) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false,
                        label + " failed: invalid target");
            }
            NavAppDisplayState current = checkTaskId(normalized, taskId, reason);
            if (current == null) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false,
                        label + " failed: task missing");
            }
            if (current.displayId == NavAppDisplayState.DISPLAY_UNKNOWN) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false,
                        label + " failed: task/display state unknown");
            }
            if (current.displayId == targetDisplay) return current;
            if (requestCurrent != null && !requestCurrent.getAsBoolean()) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " cancelled");
            }
            BooleanSupplier ownerGate = taskOwnerGate(normalized, requestCurrent);
            BooleanSupplier surfaceGate = usesSurfaceTarget(normalized)
                    ? NavHudLiveSender.get(context).prepareWazeSurfaceTaskMoveBlocking(
                            taskId, reason, WAZE_SURFACE_HANDOFF_TIMEOUT_MS)
                    : () -> true;
            if (surfaceGate == null) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " Surface unavailable");
            }
            surfacePrepared = usesSurfaceTarget(normalized);
            BooleanSupplier currentGate = () -> ownerGate.getAsBoolean() && surfaceGate.getAsBoolean();
            String outputFailure = ClusterProjectionService.prepareOutputForTaskMove(
                    normalized, taskId, current.displayId, targetDisplay, currentGate);
            if (!outputFailure.isEmpty()) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " failed: " + outputFailure);
            }
            android.graphics.Rect targetBounds = boundsForMove(normalized, current, targetDisplay);
            String command = "cmd activity display move-stack " + taskId + " " + targetDisplay;
            TaskMoveSequencer.Result sequence = TaskMoveSequencer.execute(
                    current, targetDisplay, currentGate, new TaskMoveSequencer.Io() {
                        @Override
                        public NavAppDisplayState query(String stage) throws IOException {
                            return checkTaskId(normalized, taskId, label + "-" + stage);
                        }

                        @Override
                        public TaskMoveSequencer.CommandResult move(String stage) throws IOException {
                            NavAppDisplayState live = checkTaskId(normalized, taskId, label + "-before-command");
                            if (!currentGate.getAsBoolean() || live == null
                                    || live.displayId != current.displayId) {
                                return new TaskMoveSequencer.CommandResult(false, "Surface task changed before command");
                            }
                            LocalAdbBridge.ShellResult result = runMutationCommandOnce(
                                    normalized, command, label + "-" + stage
                                            + " target=" + targetDisplay
                                            + " reason=" + safe(reason));
                            return new TaskMoveSequencer.CommandResult(
                                    result.success(), result.shortDetail());
                        }
                    });
            queries = sequence.queries + sequence.moves;
            moves = sequence.moves;
            queryMs = sequence.queryMs;
            moveMs = sequence.moveMs;
            confirmationMs = sequence.confirmationMs;
            if (!sequence.current) {
                return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " cancelled: owner changed");
            }
            if (!sequence.error.isEmpty()) {
                return new NavAppDisplayState(normalized, taskId,
                        sequence.state == null ? NavAppDisplayState.DISPLAY_UNKNOWN
                                : sequence.state.displayId,
                        sequence.state != null && sequence.state.visible,
                        label + " failed: " + sequence.error);
            }
            if (sequence.current && sequence.state != null && sequence.state.displayId == targetDisplay
                    && targetBounds != null) {
                String failure = resizeTaskBounds(normalized, current, targetDisplay, targetBounds,
                        currentGate, label);
                if (!failure.isEmpty()) return new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " failed: " + failure);
                NavAppDisplayState resized = checkTaskId(normalized, taskId, label + "-bounds-confirmed");
                return resized != null ? resized : new NavAppDisplayState(normalized, taskId,
                        NavAppDisplayState.DISPLAY_UNKNOWN, false, label + " resized task disappeared");
            }
            return sequence.state == null
                    ? new NavAppDisplayState(normalized, taskId,
                            NavAppDisplayState.DISPLAY_UNKNOWN, false,
                            label + " confirmation missing")
                    : sequence.state;
        } catch (IOException | SecurityException error) {
            return new NavAppDisplayState(normalized, taskId,
                    NavAppDisplayState.DISPLAY_UNKNOWN, false,
                    label + " failed: " + failureDetail(normalized, label, error));
        } finally {
            if (surfacePrepared) WazeSurfaceActivity.refreshSurfaceAfterMove(taskId);
            log(normalized, "transfer_target_move elapsedMs="
                    + (SystemClock.elapsedRealtime() - startedMs)
                    + " queries=" + queries + " moves=" + moves
                    + " preparationMs=0 readbackMs=" + queryMs + " moveMs=" + moveMs
                    + " confirmationMs=" + confirmationMs
                    + " task=" + taskId + " target=" + targetDisplay
                    + " reason=" + safe(reason));
        }
    }

    private BooleanSupplier taskOwnerGate(String packageName, BooleanSupplier requested) {
        long owner = ClusterProjectionService.projectedGenerationTokenForWidget(packageName);
        boolean surfaceTarget = usesSurfaceTarget(packageName);
        int surfaceTask = surfaceTarget ? WazeSurfaceActivity.activeTaskId() : -1;
        return () -> {
            int currentTask = surfaceTarget ? WazeSurfaceActivity.activeTaskId() : -1;
            return (requested == null || requested.getAsBoolean())
                    && surfaceTarget == usesSurfaceTarget(packageName)
                    && (!surfaceTarget || currentTask < 0 || surfaceTask == currentTask)
                    && (owner <= 0L || owner == ClusterProjectionService.projectedGenerationTokenForWidget(packageName));
        };
    }

    private android.graphics.Rect boundsForMove(String packageName, NavAppDisplayState before,
            int targetDisplay) throws IOException {
        android.graphics.Rect target = ClusterProjectionService.taskBounds(packageName, targetDisplay);
        String key = "task_bounds_" + packageName + "_" + before.taskId;
        int boot = android.provider.Settings.Global.getInt(context.getContentResolver(),
                android.provider.Settings.Global.BOOT_COUNT, -1);
        if (target != null) {
            if (before.bounds == null) throw new IOException("Original task bounds unavailable");
            if (before.displayId == MAIN_DISPLAY_ID) {
                try {
                    String saved = new JSONObject().put("boot", boot).put("bounds", before.bounds.flattenToString())
                            .put("sourceDisplay", before.displayId).toString();
                    if (!dashboardPrefs().edit().putString(key, saved).commit()) {
                        throw new IOException("Could not persist original task bounds");
                    }
                } catch (org.json.JSONException invalid) { throw new IOException(invalid); }
            }
            return target;
        }
        if (targetDisplay == MAIN_DISPLAY_ID) {
            try {
                JSONObject saved = new JSONObject(dashboardPrefs().getString(key, ""));
                if (boot >= 0 && saved.getInt("boot") == boot) {
                    return android.graphics.Rect.unflattenFromString(saved.getString("bounds"));
                }
            } catch (org.json.JSONException ignored) { }
        }
        return null;
    }

    private String resizeTaskBounds(String packageName, NavAppDisplayState before, int target,
            android.graphics.Rect expected, BooleanSupplier current, String reason) throws IOException {
        String result = TaskBoundsTransaction.apply(before, target, expected, current,
                new TaskBoundsTransaction.Io() {
                    @Override public NavAppDisplayState query() throws IOException {
                        return checkTaskId(packageName, before.taskId, reason + "-geometry");
                    }
                    @Override public boolean resize(android.graphics.Rect bounds) throws IOException {
                        if (!current.getAsBoolean()) return false;
                        NavAppDisplayState live = query();
                        if (live == null || live.taskId != before.taskId
                                || (live.displayId != target && live.displayId != before.displayId)) return false;
                        int resizedDisplay = live.displayId;
                        String command = "cmd activity task resize " + before.taskId + " "
                                + bounds.left + " " + bounds.top + " " + bounds.right + " " + bounds.bottom;
                        LocalAdbBridge.ShellResult resized = runMutationCommandOnce(packageName, command, reason);
                        if (!resized.success()) return false;
                        long deadline = SystemClock.elapsedRealtime() + DISPLAY_CONFIRM_TIMEOUT_MS;
                        do {
                            live = query();
                            if (live == null || live.taskId != before.taskId || live.displayId != resizedDisplay)
                                return false;
                            if (bounds.equals(live.bounds)) return current.getAsBoolean();
                            if (!current.getAsBoolean()) return false;
                            SystemClock.sleep(DISPLAY_CONFIRM_INTERVAL_MS);
                        } while (SystemClock.elapsedRealtime() < deadline);
                        return false;
                    }
                    @Override public boolean move(int display) throws IOException {
                        if (!current.getAsBoolean() || !runMutationCommandOnce(packageName,
                                "cmd activity display move-stack " + before.taskId + " " + display,
                                reason + "-geometry-rollback").success()) return false;
                        long deadline = SystemClock.elapsedRealtime() + DISPLAY_CONFIRM_TIMEOUT_MS;
                        do {
                            NavAppDisplayState live = query();
                            if (!current.getAsBoolean() || live == null || live.taskId != before.taskId) return false;
                            if (live.displayId == display) return true;
                            SystemClock.sleep(DISPLAY_CONFIRM_INTERVAL_MS);
                        } while (SystemClock.elapsedRealtime() < deadline);
                        return false;
                    }
                });
        log(packageName, "task_geometry task=" + before.taskId + " target=" + target
                + " expected=" + expected + " result=" + (result.isEmpty() ? "confirmed" : result));
        return result;
    }

    synchronized String resizeProjectedTasks(String packageName, int display, android.graphics.Rect target,
            android.graphics.Rect previous, BooleanSupplier current) {
        try {
            NavAppDisplayState task = checkDisplay(packageName, "profile-geometry");
            if (task.taskId < 0 || task.displayId != display) return "Projection task not on expected display";
            String result = resizeTaskBounds(packageName, new NavAppDisplayState(packageName, task.taskId,
                    display, task.visible, task.status, previous), display, target, current, "profile-resize");
            if (!result.isEmpty()) return result;
            return "";
        } catch (IOException error) { return "Profile task resize failed: " + error; }
    }

    private NavAppDisplayState checkTaskId(
            String logicalPackage, int taskId, String reason) throws IOException {
        LocalAdbBridge.ShellResult result = runCommand(
                logicalPackage,
                "dumpsys activity activities",
                "check_task_id reason=" + safe(reason));
        return result.success() ? parseTaskId(logicalPackage, taskId, result.output,
                usesSurfaceTarget(logicalPackage)) : null;
    }

    private static NavAppDisplayState awaitTransferCompletion(
            CountDownLatch completed,
            AtomicReference<NavAppDisplayState> result,
            long timeoutMs,
            BooleanSupplier requestCurrent) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        try {
            while (requestCurrent.getAsBoolean()) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0L || completed.await(
                        Math.min(remaining, DISPLAY_CONFIRM_INTERVAL_MS), TimeUnit.MILLISECONDS)) {
                    break;
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    //requires confirmation against the app-owned virtual display so unrelated dashboard displays do not win.
    private boolean isConfirmedProjectedDashboardDisplay(String packageName, NavAppDisplayState state) {
        if (state == null) {
            return false;
        }
        int projectedDisplayId = ClusterProjectionService.projectedDisplayIdForPackage(packageName);
        return projectedDisplayId > MAIN_DISPLAY_ID && state.displayId == projectedDisplayId;
    }

    //promotes recovery intent to live ownership only after observing the exact app-owned display.
    private boolean reconcileConfirmedDashboardOwnership(
            String packageName,
            NavAppDisplayState state,
            int dashboardMode,
            String reason) {
        if (!isConfirmedProjectedDashboardDisplay(packageName, state)) {
            return false;
        }
        String normalized = normalizePackage(packageName);
        String previousPersistedPackage = persistedDashboardPackage();
        long generation = confirmProjectionGeneration(normalized, previousPersistedPackage);
        transferAutoContainerLeaseIfReplaced(normalized, generation);
        boolean ownershipChanged;
        synchronized (lock) {
            ownershipChanged = !normalized.equals(activeDashboardPackage);
            activeDashboardPackage = normalized;
        }
        int normalizedMode = HudPrefs.normalizeDashboardScreenMode(dashboardMode);
        if (!normalized.equals(previousPersistedPackage)
                || persistedDashboardMode() != normalizedMode
                || !targetKind(normalized).equals(dashboardPrefs().getString(KEY_TARGET_KIND, ""))) {
            persistDashboardProjection(normalized, normalizedMode, reason);
        }
        if (ownershipChanged) {
            log(normalized, "dashboard_live_owner_confirmed package=" + normalized
                    + " display=" + state.displayId + " generation=" + generation
                    + " reason=" + safe(reason));
        }
        return true;
    }

    private long confirmProjectionGeneration(String packageName, String previousPersistedPackage) {
        SharedPreferences prefs = dashboardPrefs();
        long current = prefs.getLong(KEY_PROJECTION_GENERATION, 0L);
        if (packageName.equals(previousPersistedPackage) && current > 0L) {
            return current;
        }
        long next = current == Long.MAX_VALUE ? 1L : current + 1L;
        prefs.edit().putLong(KEY_PROJECTION_GENERATION, next).apply();
        return next;
    }

    long projectionGenerationForPackage(String packageName) {
        String normalized = normalizePackage(packageName);
        String persisted = persistedDashboardPackage();
        if (normalized.isEmpty()) return 0L;
        SharedPreferences prefs = dashboardPrefs();
        if (normalized.equals(persisted)) {
            return prefs.getLong(KEY_PROJECTION_GENERATION, 0L);
        }
        String leasePackage = persistedAutoContainerLeasePackage();
        return normalized.equals(leasePackage)
                ? prefs.getLong(KEY_PROJECTION_GENERATION,
                        prefs.getLong(KEY_AUTOCONTAINER_LEASE_GENERATION, 0L))
                : 0L;
    }

    private void transferAutoContainerLeaseIfReplaced(String packageName, long generation) {
        SharedPreferences prefs = dashboardPrefs();
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        if (leasePackage.isEmpty() || leaseGeneration <= 0L
                || !leasePackage.equals(pendingAutoContainerLeaseTransferFrom)
                || leaseGeneration != pendingAutoContainerLeaseTransferGeneration
                || !isDirectNavigatorReplacement(leasePackage, packageName)) {
            return;
        }
        RuntimeStateEpoch.stamp(context, prefs.edit(), "lease_")
                .putString(KEY_AUTOCONTAINER_LEASE_PACKAGE, packageName)
                .putLong(KEY_AUTOCONTAINER_LEASE_GENERATION, generation)
                .apply();
        pendingAutoContainerLeaseTransferFrom = "";
        pendingAutoContainerLeaseTransferGeneration = 0L;
        log(packageName, "dashboard_autocontainer_lease_transferred from="
                + leasePackage + " to=" + packageName
                + " generation=" + generation);
    }

    private void prepareAutoContainerLeaseTransfer(
            String previousPackage,
            String nextPackage,
            int nextLayoutCommand) {
        String leasePackage = persistedAutoContainerLeasePackage();
        long leaseGeneration = persistedAutoContainerLeaseGeneration();
        if (DashboardLayoutPolicy.shouldRetainLeaseForReplacement(
                        nextLayoutCommand, autoContainerOwnership())
                && shouldPrepareAutoContainerLeaseTransfer(
                        previousPackage, nextPackage, leasePackage, leaseGeneration)) {
            pendingAutoContainerLeaseTransferFrom = leasePackage;
            pendingAutoContainerLeaseTransferGeneration = leaseGeneration;
        }
    }

    static boolean shouldPrepareAutoContainerLeaseTransfer(
            String previousPackage, String nextPackage,
            String leasePackage, long leaseGeneration) {
        return leaseGeneration > 0L
                && previousPackage.equals(leasePackage)
                && isDirectNavigatorReplacement(previousPackage, nextPackage);
    }

    static boolean shouldReleaseAutoContainerLeaseAfterFailedSuccessorForTest(
            boolean previousOnMain, boolean successorOnMain, boolean noProjectionOwner,
            String previousPackage, String successorPackage,
            String pendingPackage, long pendingGeneration,
            String leasePackage, long leaseGeneration) {
        String previous = normalizePackage(previousPackage);
        String successor = normalizePackage(successorPackage);
        String pending = normalizePackage(pendingPackage);
        String lease = normalizePackage(leasePackage);
        return previousOnMain
                && successorOnMain
                && noProjectionOwner
                && pendingGeneration > 0L
                && pending.equals(previous)
                && lease.equals(pending)
                && leaseGeneration == pendingGeneration
                && isDirectNavigatorReplacement(previous, successor);
    }

    static boolean isDirectNavigatorReplacement(String previousPackage, String nextPackage) {
        if (previousPackage.equals(nextPackage)) return false;
        boolean previousSupported = "com.waze".equals(previousPackage)
                || GMapsDirectChannel.PACKAGE_NAME.equals(previousPackage);
        boolean nextSupported = "com.waze".equals(nextPackage)
                || GMapsDirectChannel.PACKAGE_NAME.equals(nextPackage);
        return previousSupported && nextSupported;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private NavAppDisplayState waitForMainDisplay(String packageName, String reason) {
        return waitForMainDisplay(packageName, reason, () -> true);
    }

    private NavAppDisplayState waitForMainDisplay(
            String packageName, String reason, BooleanSupplier requestCurrent) {
        NavAppDisplayState last = lastState(packageName);
        long deadline = android.os.SystemClock.elapsedRealtime() + DISPLAY_CONFIRM_TIMEOUT_MS;
        while (requestCurrent.getAsBoolean() && last.taskId >= 0
                && last.displayId != MAIN_DISPLAY_ID
                && android.os.SystemClock.elapsedRealtime() < deadline) {
            sleepDisplayConfirmInterval();
            last = lastState(packageName);
        }
        return last;
    }

    private boolean waitForProjectionRelease(String packageName, String reason) {
        long deadline = android.os.SystemClock.elapsedRealtime() + DISPLAY_CONFIRM_TIMEOUT_MS;
        while (ClusterProjectionService.hasProjectionOwner()
                && android.os.SystemClock.elapsedRealtime() < deadline) {
            sleepDisplayConfirmInterval();
        }
        boolean released = !ClusterProjectionService.hasProjectionOwner();
        log(packageName, "dashboard_projection_release_confirmed=" + released
                + " reason=" + safe(reason));
        return released;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void sleepDisplayConfirmInterval() {
        try {
            Thread.sleep(DISPLAY_CONFIRM_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private int resolveDashboardDisplay(String packageName) throws IOException {
        LocalAdbBridge.ShellResult displayDump = runCommand(
                packageName,
                "dumpsys display",
                "resolve_dashboard");
        if (displayDump.success()) {
            return parseDashboardDisplayId(displayDump.output);
        }
        return FALLBACK_DASHBOARD_DISPLAY_ID;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private LocalAdbBridge.ShellResult runCommand(
            String packageName,
            String command,
            String label) throws IOException {
        long startedMs = SystemClock.elapsedRealtime();
        LocalAdbBridge.ShellResult result =
                LocalAdbBridge.runRuntimeShellCommand(context, command);
        log(packageName, label
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - startedMs)
                + " command=\"" + NavCaptureStore.esc(command) + "\""
                + " exit=" + result.exitCode
                + " output=\"" + NavCaptureStore.esc(shortOutput(result.output)) + "\"");
        return result;
    }

    private LocalAdbBridge.ShellResult runMutationCommandOnce(
            String packageName, String command, String label) throws IOException {
        long startedMs = SystemClock.elapsedRealtime();
        LocalAdbBridge.ShellResult result =
                LocalAdbBridge.runRuntimeShellCommandOnce(context, command);
        log(packageName, label
                + " elapsedMs=" + (SystemClock.elapsedRealtime() - startedMs)
                + " command=\"" + NavCaptureStore.esc(command) + "\""
                + " exit=" + result.exitCode
                + " output=\"" + NavCaptureStore.esc(shortOutput(result.output)) + "\"");
        return result;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private boolean beginMove(String packageName, String status) {
        return beginMove(packageName, status, "");
    }

    private boolean beginMove(String packageName, String status, String shutdownReason) {
        if (!reserveMove(shutdownReason)) return false;
        remember(new NavAppDisplayState(
                packageName,
                -1,
                NavAppDisplayState.DISPLAY_UNKNOWN,
                false,
                status == null ? "move running" : status));
        return true;
    }

    //The same atomic reservation is used before either UI or steering starts background work.
    boolean reserveMove() {
        return reserveMove("");
    }

    private boolean reserveMove(String shutdownReason) {
        synchronized (lock) {
            if (moveInProgress) {
                if (!shutdownReason.isEmpty()) {
                    pendingShutdownReturnPackage = activeDashboardPackage;
                    pendingShutdownReturnReason = shutdownReason;
                }
                return false;
            }
            moveInProgress = true;
        }
        return true;
    }

    //keeps dashboard projection intent outside process memory for projection-service recovery.
    private void persistDashboardProjection(String packageName, int dashboardMode, String reason) {
        String normalized = normalizePackage(packageName);
        if (normalized.isEmpty()) {
            return;
        }
        RuntimeStateEpoch.stamp(context, dashboardPrefs().edit(), "projection_")
                .putString(KEY_ACTIVE_PACKAGE, normalized)
                .putInt(KEY_ACTIVE_MODE, HudPrefs.normalizeDashboardScreenMode(dashboardMode))
                .putString(KEY_TARGET_KIND, targetKind(normalized))
                .putString(KEY_ACTIVE_REASON, safe(reason))
                .putLong(KEY_ACTIVE_UPDATED_MS, System.currentTimeMillis())
                .apply();
        log(normalized, "dashboard_projection_persist package=" + normalized
                + " reason=" + safe(reason));
    }

    //An admitted Return can finish after resume; reconcile only its unchanged owner intent.
    void clearReturnedProjectionIntent(String packageName, long expectedGeneration, String reason) {
        synchronized (lock) {
            if (expectedGeneration <= 0L
                    || !packageName.equals(persistedDashboardPackage())
                    || projectionGenerationForPackage(packageName) != expectedGeneration) return;
            if (packageName.equals(activeDashboardPackage)) activeDashboardPackage = "";
            clearDashboardProjection("confirmed-service-return:" + safe(reason));
        }
    }

    //clears dashboard projection intent when the app is intentionally returned to main.
    private void clearDashboardProjection(String reason) {
        String previous = persistedDashboardPackage();
        dashboardPrefs()
                .edit()
                .remove(KEY_ACTIVE_PACKAGE)
                .remove(KEY_ACTIVE_MODE)
                .remove(KEY_TARGET_KIND)
                .putString(KEY_ACTIVE_REASON, safe(reason))
                .putLong(KEY_ACTIVE_UPDATED_MS, System.currentTimeMillis())
                .apply();
        if (!previous.isEmpty()) {
            log(previous, "dashboard_projection_persist_clear reason=" + safe(reason));
        }
    }

    //centralizes storage access so all dashboard ownership reads use the same preferences file.
    private SharedPreferences dashboardPrefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private void endMove(String packageName) {
        String deferredReturnReason;
        PendingAutomaticTbt automaticToStart = null;
        PendingAutomaticTbt cancelledAutomatic = null;
        pendingAutoContainerLeaseTransferFrom = "";
        pendingAutoContainerLeaseTransferGeneration = 0L;
        synchronized (lock) {
            deferredReturnReason = pendingShutdownReturnReason;
            pendingShutdownReturnPackage = "";
            pendingShutdownReturnReason = "";
            if (!deferredReturnReason.isEmpty()) {
                cancelledAutomatic = pendingAutomaticTbt;
                pendingAutomaticTbt = null;
                moveInProgress = false;
            } else if (pendingAutomaticTbt != null
                    && !HudPrefs.isUserShutdownActive(context)
                    && isCurrent(pendingAutomaticTbt.stillCurrent)) {
                automaticToStart = pendingAutomaticTbt;
                pendingAutomaticTbt = null;
                moveInProgress = true;
            } else {
                cancelledAutomatic = pendingAutomaticTbt;
                pendingAutomaticTbt = null;
                moveInProgress = false;
            }
        }
        if (cancelledAutomatic != null) {
            notifyAutomaticTbtCompletionAsync(
                    cancelledAutomatic.completion,
                    !deferredReturnReason.isEmpty()
                            ? "automatic TBT cancelled: shutdown return"
                            : "automatic TBT cancelled: route ended");
        }
        if (automaticToStart != null) {
            log(packageName, "automatic_tbt_draining token=" + automaticToStart.token);
            remember(new NavAppDisplayState(
                    "", -1, NavAppDisplayState.DISPLAY_UNKNOWN, false,
                    "automatic TBT running token=" + automaticToStart.token));
            startAutomaticTbt(automaticToStart);
            return;
        }
        log(packageName, "move idle");
        notifyStatusChanged();
        if (!deferredReturnReason.isEmpty()) {
            //The completed move may have changed the owner since shutdown was requested.
            returnActiveDashboardToMain(deferredReturnReason);
        } else {
            releaseRetainedProjectionAfterShutdown("move-complete");
        }
    }

    private long widgetProjectionGenerationForPackage(String packageName) {
        String normalized = normalizePackage(packageName);
        return normalized.isEmpty()
                ? 0L
                : ClusterProjectionService.projectedGenerationTokenForWidget(normalized);
    }

    //renders this UI section here so screen structure stays traceable during preview and car testing.
    private NavAppDisplayState remember(NavAppDisplayState state) {
        NavAppDisplayState safeState = state == null
                ? new NavAppDisplayState(
                        "",
                        -1,
                        NavAppDisplayState.DISPLAY_UNKNOWN,
                        false,
                        "unknown")
                : state;
        synchronized (lock) {
            states.put(safeState.packageName, safeState);
        }
        log(safeState.packageName,
                "state package=" + safeState.packageName
                        + " targetKind=" + targetKind(safeState.packageName)
                        + " task=" + safeState.taskId
                        + " display=" + safeState.displayId
                        + " visible=" + safeState.visible
                        + " status=" + safeState.status);
        notifyStatusChanged();
        return safeState;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private void notifyStatusChanged() {
        Listener callback;
        boolean moving;
        synchronized (lock) {
            callback = listener;
            moving = moveInProgress;
        }
        if (callback != null) {
            callback.onNavAppDisplayChanged(moving);
        }
    }

    private String failureDetail(String packageName, String operation, Throwable error) {
        log(packageName, FailureDiagnostics.format(error, operation, "display-control"));
        return error.getClass().getSimpleName() + ": " + safe(error.getMessage());
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private void log(String packageName, String line) {
        String safePackage = normalizePackage(packageName);
        String safeLine = safe(line);
        Log.i(TAG, safeLine);
        AppEventLogger.event(context, CHANNEL + " " + safeLine);
        NavCaptureStore.rawEvent(context, CHANNEL, safePackage, safeLine);
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static NavAppDisplayState parseTask(String packageName, String dumpsys) {
        return parseTask(packageName, dumpsys, false);
    }

    static NavAppDisplayState parseTask(
            String packageName, String dumpsys, boolean surfaceTarget) {
        String normalized = normalizePackage(packageName);
        if (normalized.isEmpty() || dumpsys == null || dumpsys.isEmpty()) {
            return null;
        }
        String[] lines = NavAppTaskScanner.activityTaskLines(dumpsys);
        int sectionDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
        int currentTaskId = -1;
        int currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
        NavAppDisplayState selected = null;
        StringBuilder block = new StringBuilder();
        for (String line : lines) {
            Matcher displaySection = DISPLAY_SECTION_PATTERN.matcher(line);
            if (displaySection.matches()) {
                selected = preferVisibleTask(selected, taskFromBlock(
                        normalized, currentTaskId, currentDisplayId, block, surfaceTarget));
                currentTaskId = -1;
                currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
                block.setLength(0);
                sectionDisplayId = parseInt(
                        displaySection.group(1),
                        NavAppDisplayState.DISPLAY_UNKNOWN);
            }
            if (NavAppTaskScanner.isGlobalTaskSummary(line)) {
                selected = preferVisibleTask(selected, taskFromBlock(
                        normalized, currentTaskId, currentDisplayId, block, surfaceTarget));
                currentTaskId = -1;
                currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
                sectionDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
                block.setLength(0);
                continue;
            }
            int[] header = parseTaskHeader(line, sectionDisplayId);
            if (header != null) {
                selected = preferVisibleTask(selected, taskFromBlock(
                        normalized,
                        currentTaskId,
                        currentDisplayId,
                        block, surfaceTarget));
                currentTaskId = header[0];
                currentDisplayId = header[1];
                block.setLength(0);
            }
            if (currentTaskId >= 0) {
                block.append(line).append('\n');
            }
        }
        return preferVisibleTask(
                selected,
                taskFromBlock(normalized, currentTaskId, currentDisplayId, block, surfaceTarget));
    }

    private static NavAppDisplayState parseTaskId(
            String logicalPackage, int targetTaskId, String dumpsys) {
        return parseTaskId(logicalPackage, targetTaskId, dumpsys, false);
    }

    static NavAppDisplayState parseTaskId(
            String logicalPackage, int targetTaskId, String dumpsys, boolean surfaceTarget) {
        if (targetTaskId < 0 || dumpsys == null || dumpsys.isEmpty()) return null;
        String[] lines = NavAppTaskScanner.activityTaskLines(dumpsys);
        int sectionDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
        int currentTaskId = -1;
        int currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
        StringBuilder block = new StringBuilder();
        for (String line : lines) {
            Matcher section = DISPLAY_SECTION_PATTERN.matcher(line);
            if (section.matches()) {
                if (currentTaskId == targetTaskId) {
                    return taskFromBlock(logicalPackage, targetTaskId, currentDisplayId, block, surfaceTarget);
                }
                currentTaskId = -1;
                currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
                block.setLength(0);
                sectionDisplayId = parseInt(
                        section.group(1), NavAppDisplayState.DISPLAY_UNKNOWN);
            }
            if (NavAppTaskScanner.isGlobalTaskSummary(line)) {
                if (currentTaskId == targetTaskId) {
                    return taskFromBlock(logicalPackage, targetTaskId, currentDisplayId, block, surfaceTarget);
                }
                currentTaskId = -1;
                currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
                sectionDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
                block.setLength(0);
                continue;
            }
            int[] header = parseTaskHeader(line, sectionDisplayId);
            if (header != null) {
                if (currentTaskId == targetTaskId) {
                    return taskFromBlock(logicalPackage, targetTaskId, currentDisplayId, block, surfaceTarget);
                }
                currentTaskId = header[0];
                currentDisplayId = header[1];
                block.setLength(0);
            }
            if (currentTaskId >= 0) block.append(line).append('\n');
        }
        return currentTaskId == targetTaskId
                ? taskFromBlock(logicalPackage, targetTaskId, currentDisplayId, block, surfaceTarget)
                : null;
    }

    private static NavAppDisplayState preferVisibleTask(
            NavAppDisplayState current,
            NavAppDisplayState candidate) {
        if (candidate == null) {
            return current;
        }
        return NavAppTaskScanner.shouldReplaceTaskSelection(
                current != null,
                current != null && current.visible,
                candidate.visible)
                ? candidate
                : current;
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static int[] parseTaskHeader(String line, int fallbackDisplayId) {
        return NavAppTaskScanner.parseTaskHeader(line, fallbackDisplayId);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static NavAppDisplayState taskFromBlock(
            String packageName,
            int taskId,
            int displayId,
            StringBuilder block, boolean surfaceTarget) {
        if (taskId < 0 || block == null) {
            return null;
        }
        String value = block.toString();
        if (!NavAppTaskScanner.matchesTransferTarget(packageName, surfaceTarget, value)) {
            return null;
        }
        return new NavAppDisplayState(
                packageName,
                taskId,
                displayId,
                parseVisible(value),
                "parsed", parseBounds(value));
    }

    private static android.graphics.Rect parseBounds(String block) {
        int[] bounds = NavAppTaskScanner.parseTaskBounds(block);
        return bounds == null ? null : new android.graphics.Rect(bounds[0], bounds[1], bounds[2], bounds[3]);
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static int parseDashboardDisplayId(String dumpsys) {
        String safe = dumpsys == null ? "" : dumpsys;
        int primary = findDisplayByName(safe, PRIMARY_DASHBOARD_DISPLAY_NAME, false);
        if (primary >= 0) {
            return primary;
        }
        int shared = findDisplayByName(safe, SHARED_DASHBOARD_DISPLAY_PREFIX, true);
        if (shared >= 0) {
            return shared;
        }
        Matcher before = REMOTE_DASHBOARD_DISPLAY_BEFORE.matcher(safe);
        if (before.matches()) {
            return parseInt(before.group(1), FALLBACK_DASHBOARD_DISPLAY_ID);
        }
        Matcher after = REMOTE_DASHBOARD_DISPLAY_AFTER.matcher(safe);
        if (after.matches()) {
            return parseInt(after.group(1), FALLBACK_DASHBOARD_DISPLAY_ID);
        }
        String[] lines = safe.split("\\r?\\n");
        int lastDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
        for (String line : lines) {
            Matcher display = DISPLAY_ID_PATTERN.matcher(line);
            if (display.matches()) {
                lastDisplayId = parseInt(display.group(1), NavAppDisplayState.DISPLAY_UNKNOWN);
            }
            if (line.contains("remote_dashboard") && lastDisplayId >= 0) {
                return lastDisplayId;
            }
        }
        return FALLBACK_DASHBOARD_DISPLAY_ID;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static int findDisplayByName(String dumpsys, String name, boolean prefix) {
        String[] lines = dumpsys.split("\\r?\\n");
        int currentDisplayId = NavAppDisplayState.DISPLAY_UNKNOWN;
        for (String line : lines) {
            Matcher logicalDisplay = LOGICAL_DISPLAY_PATTERN.matcher(line);
            if (logicalDisplay.matches()) {
                currentDisplayId = parseInt(
                        logicalDisplay.group(1),
                        NavAppDisplayState.DISPLAY_UNKNOWN);
            }
            Matcher displayId = DISPLAY_ID_PATTERN.matcher(line);
            if (displayId.matches()) {
                currentDisplayId = parseInt(
                        displayId.group(1),
                        currentDisplayId);
            }
            Matcher displayName = DISPLAY_NAME_PATTERN.matcher(line);
            if (!displayName.matches()) {
                continue;
            }
            String foundName = displayName.group(1);
            boolean matched = prefix ? foundName.startsWith(name) : foundName.equals(name);
            if (!matched) {
                continue;
            }
            Matcher infoDisplayId = DISPLAY_INFO_DISPLAY_ID_PATTERN.matcher(line);
            if (infoDisplayId.matches()) {
                return parseInt(infoDisplayId.group(1), currentDisplayId);
            }
            if (currentDisplayId >= 0) {
                return currentDisplayId;
            }
        }
        return NavAppDisplayState.DISPLAY_UNKNOWN;
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static boolean parseVisible(String text) {
        String value = text == null ? "" : text;
        if (value.contains("visible=false")) {
            return false;
        }
        if (value.contains("isVisible=false")) {
            return false;
        }
        return true;
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String shortOutput(String value) {
        String safe = safe(value).replace('\n', ' ').replace('\r', ' ');
        if (safe.length() > 180) {
            return safe.substring(0, 180) + "...";
        }
        return safe;
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String normalizePackage(String packageName) {
        return packageName == null ? "" : packageName.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isCurrent(BooleanSupplier current) {
        try {
            return current != null && current.getAsBoolean();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
