package com.bydhud.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The only place that sends dashboard mode commands: AutoContainer 16-18 and 30011.
 * One thread runs them, and a newer request stops the series of an older one.
 */
final class DashboardModeController {
    private static final String PREFS = "bydhud_dashboard_projection";
    private static final String EPOCH = "mode_";
    private static final String KEY_CONTAINER = "mode_container";
    private static final String KEY_NATIVE = "mode_native";
    private static final String KEY_CERTAIN = "mode_certain";
    private static final String KEY_APP_HIDDEN = "mode_app_hidden";
    private static final String KEY_SLEPT_MS = "mode_slept_ms";
    // Written up to 3.9.0. Read once, then removed.
    private static final String OLD_CONTAINER = "widget_autocontainer_value";
    private static final String OLD_LEASE_PACKAGE = "autocontainer_lease_package";
    private static final String OLD_LEASE_GENERATION = "autocontainer_lease_generation";
    // Covers the ADB read timeout of an AutoContainer command.
    private static final long MOVE_WAIT_MS = 6_000L;
    private static final String CANCELLED = "layout command cancelled: stale request";

    private static volatile DashboardModeController instance;

    static synchronized DashboardModeController get(Context context) {
        if (instance == null) instance = new DashboardModeController(context.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final DashboardModeState state;
    private final AtomicLong requests = new AtomicLong();
    private final ExecutorService commands = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "BydHudDashboardMode");
        thread.setDaemon(true);
        return thread;
    });
    private final List<Runnable> automaticAfterRestore = new ArrayList<>();
    private int restores;
    private long restoreStart;
    private int clusterDisplayId = Display.DEFAULT_DISPLAY;
    private boolean clusterOff;

    private DashboardModeController(Context context) {
        this.context = context;
        state = load();
        save();
        watchClusterDisplay();
    }

    /** Worker threads only. Empty when done or deferred, otherwise the failure. */
    String request(DashboardModeState.Need need, BooleanSupplier current, String reason) {
        return await(submit(() -> state.setNeed(need), false, current, reason), reason);
    }

    /** Like {@link #request}, but a cold LauncherMap does not keep the move and the buttons busy. */
    String requestForMove(DashboardModeState.Need need, BooleanSupplier current, String reason) {
        return awaitMove(submit(() -> state.setNeed(need), false, current, reason),
                need.owner, reason);
    }

    /** Worker threads only. The app left the dashboard, so a running route may take it back. */
    String endOwnerNeed(String packageName, String reason) {
        return awaitMove(submit(() -> endOwner(packageName), true, null, reason), packageName, reason);
    }

    void endOwnerNeedAsync(String packageName, String reason) {
        submit(() -> endOwner(packageName), true, null, reason);
    }

    /** The HUD is closing without an app on the dashboard. */
    void releaseForExitAsync(String reason) {
        submit(this::releaseEverything, true, null, reason);
    }

    /** Runs {@code next} once the commands queued so far are done, at the latest after the limit. */
    void afterCommands(long limitMs, Runnable next) {
        Future<?> queued = commands.submit(() -> { });
        Thread waiter = new Thread(() -> {
            try {
                queued.get(limitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException late) {
                log("exit_wait_timeout ms=" + limitMs);
            } catch (InterruptedException | ExecutionException failure) {
                log(FailureDiagnostics.format(failure, "dashboard-mode", "exit-wait"));
            }
            next.run();
        }, "BydHudDashboardExit");
        waiter.setDaemon(true);
        waiter.start();
    }

    /** A route wants the TBT card. An app the driver can see on the dashboard keeps its place. */
    void requestAutomaticTbt(String navigator, BooleanSupplier routeCurrent, Consumer<String> completion) {
        long seen = requests.get();
        BooleanSupplier current = () -> seen == requests.get() && isCurrent(routeCurrent);
        Runnable task = () -> {
            String result;
            try {
                result = runAutomaticTbt(navigator, current);
            } catch (RuntimeException failure) {
                result = "automatic TBT failed: "
                        + FailureDiagnostics.format(failure, "dashboard-mode", "automatic-tbt");
            }
            try {
                completion.accept(result);
            } catch (RuntimeException failure) {
                log(FailureDiagnostics.format(failure, "dashboard-mode", "automatic-tbt-completion"));
            }
        };
        synchronized (automaticAfterRestore) {
            if (restores > 0) {
                automaticAfterRestore.add(task);
                log("automatic_tbt deferred=restore");
                return;
            }
        }
        commands.execute(task);
    }

    /** The route ended or lost the HUD. Sends nothing. */
    void endRouteNeed(String reason) {
        if (!state.endRoute()) return;
        save();
        log("route_need_ended reason=" + safe(reason));
    }

    /** The driver moved the app here; {@link #request} with its layout follows. */
    void onAppShown() {
        state.onAppWindow(true, false);
        save();
    }

    /** The projection vanished with its display. The driver did not return the app. */
    void onProjectionLost(String reason) {
        state.onAppWindow(false, false);
        loseState(reason);
    }

    /** Sleep, dashboard off or a restart: the vehicle may have dropped every mode. */
    void loseState(String reason) {
        state.onStateLost();
        save();
        log("state_doubtful reason=" + safe(reason));
    }

    /** Automatic TBT waits until {@link #finishRestore} tells whether the app came back. */
    void beginRestore() {
        synchronized (automaticAfterRestore) {
            if (restores++ == 0) restoreStart = requests.get();
        }
    }

    /** Worker threads only. {@code need} is null when the app did not come back. */
    String finishRestore(DashboardModeState.Need need, BooleanSupplier current, String reason) {
        boolean untouched;
        synchronized (automaticAfterRestore) {
            untouched = requests.get() == restoreStart;
        }
        String failure = "";
        try {
            if (need != null) {
                state.onAppWindow(true, true);
                save();
                // A button pressed meanwhile, or before the restart, outranks the saved layout.
                if (untouched && state.appVisible()) failure = request(need, current, reason);
            }
        } finally {
            endRestore();
        }
        return failure;
    }

    void endRestore() {
        synchronized (automaticAfterRestore) {
            if (--restores > 0) return;
            automaticAfterRestore.forEach(commands::execute);
            automaticAfterRestore.clear();
        }
    }

    /** The stock navigator owned the dashboard during the Shanghai test. */
    void resumeAfterShanghai() {
        commands.execute(() -> {
            String failure = execute(state.repeatNeed(), () -> true, "shanghai-finished");
            if (!failure.isEmpty()) log("shanghai_resume " + failure);
        });
    }

    private String runAutomaticTbt(String navigator, BooleanSupplier current) {
        if (HudPrefs.isUserShutdownActive(context)) return "automatic TBT cancelled: shutdown active";
        if (state.appVisible() && !NavAppDisplayController.get(context).isDashboardAppGone()) {
            log("automatic_tbt skipped=app-visible");
            return "skipped: app visible on the dashboard";
        }
        return apply(() -> state.setNeed(card(navigator)), false, current, "automatic-tbt");
    }

    private static DashboardModeState.Need card(String navigator) {
        return new DashboardModeState.Need(
                DashboardModeState.TBT, DashboardModeState.METHOD_LAUNCHER, navigator);
    }

    private long endOwner(String packageName) {
        if (HudPrefs.isUserShutdownActive(context)) return releaseEverything();
        String navigator = NavHudLiveSender.automaticTbtOwner();
        long seq = state.endApp(packageName, navigator.isEmpty() ? null : card(navigator));
        // The route may have ended between the two calls; endRouteNeed had nothing to drop then.
        if (!navigator.isEmpty() && NavHudLiveSender.automaticTbtOwner().isEmpty()) state.endRoute();
        return seq;
    }

    private long releaseEverything() {
        state.onAppWindow(false, false);
        return state.setNeed(new DashboardModeState.Need(
                DashboardModeState.NONE, DashboardModeState.METHOD_NONE, ""));
    }

    /** {@code always} records a fact, such as a returned app, even when newer commands follow. */
    private Future<String> submit(
            LongSupplier change, boolean always, BooleanSupplier current, String reason) {
        long token = requests.incrementAndGet();
        BooleanSupplier newest = () -> token == requests.get()
                && (current == null || isCurrent(current));
        return commands.submit(() -> {
            String failure = apply(change, always, newest, reason);
            if (!failure.isEmpty()) log("request reason=" + safe(reason) + " result=" + failure);
            // The app itself did leave. A TBT card that failed to follow must not look like a failed return.
            return always && state.held().container == 0 ? "" : failure;
        });
    }

    private String await(Future<String> result, String reason) {
        try {
            return result.get();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            log(FailureDiagnostics.format(failure, "dashboard-mode", reason));
            return "layout command outcome unknown: interrupted";
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            log(FailureDiagnostics.format(cause, "dashboard-mode", reason));
            return "layout command failed: " + describe(cause);
        }
    }

    private String awaitMove(Future<String> result, String packageName, String reason) {
        try {
            result.get(MOVE_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException slow) {
            log("continues_after_move reason=" + safe(reason));
            commands.execute(() -> {
                String failure = await(result, reason);
                if (!failure.isEmpty()) {
                    NavAppDisplayController.get(context).recordLateLayoutFailure(packageName, failure);
                }
            });
            return "";
        } catch (InterruptedException | ExecutionException failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        return await(result, reason);
    }

    private String apply(
            LongSupplier change, boolean always, BooleanSupplier current, String reason) {
        if (!always && !isCurrent(current)) return CANCELLED;
        state.noticeSleep(sleptMs());
        long seq = change.getAsLong();
        save();
        return seq == 0L ? "" : execute(state.onNoDecision(seq), current, reason);
    }

    private String execute(int[] operations, BooleanSupplier current, String reason) {
        if (operations.length == 0) return "";
        if (ShanghaiOutputGate.isSuspended()) {
            // The need stays pending and runs from resumeAfterShanghai.
            log("deferred=shanghai need=" + state.need().kind + " reason=" + safe(reason));
            return "";
        }
        String failure = "";
        try (StockNavigationLayout.Session stock = StockNavigationLayout.open(context)) {
            // A cold service is started first, so nothing separates the commands from each other.
            if (operations[operations.length - 1] <= DashboardModeState.FULL) {
                failure = stock.connect(current);
            }
            int[] series = operations;
            for (int index = 0; index < series.length; ) {
                int operation = series[index++];
                if (!isCurrent(current)) return CANCELLED;
                if (!state.mayContinue(operation)) break;
                String error = operation >= DashboardLayoutPolicy.AUTOCONTAINER_FULL
                        ? sendContainer(operation)
                        : failure.isEmpty() ? stock.send(operation, current) : failure;
                int[] followUp = state.onOperation(operation, error.isEmpty());
                save();
                log("operation=" + operation + " need=" + state.need().kind
                        + " result=" + (error.isEmpty() ? "ok" : error) + " reason=" + safe(reason));
                if (error.isEmpty()) continue;
                if (failure.isEmpty()) failure = error;
                series = followUp;
                index = 0;
            }
        }
        return failure.isEmpty() ? "" : "layout command failed: " + failure;
    }

    private String sendContainer(int operation) {
        try {
            LocalAdbBridge.ShellResult result = LocalAdbBridge.runAutoContainer(context, operation);
            return result.success() ? "" : "AutoContainer " + operation + ": " + result.shortDetail();
        } catch (IOException | SecurityException failure) {
            log(FailureDiagnostics.format(failure, "dashboard-mode", "auto-container:" + operation));
            return "AutoContainer " + operation + ": " + describe(failure);
        }
    }

    private DashboardModeState load() {
        SharedPreferences prefs = prefs();
        int old = prefs.getInt(OLD_CONTAINER, 0);
        boolean lease = !prefs.getString(OLD_LEASE_PACKAGE, "").isEmpty();
        if (old != 0 || lease) {
            boolean sameBoot = RuntimeStateEpoch.isCurrent(context, prefs, old != 0 ? "widget_" : "lease_");
            prefs.edit().remove(OLD_CONTAINER).remove(OLD_LEASE_PACKAGE)
                    .remove(OLD_LEASE_GENERATION).apply();
            return DashboardModeState.restore(sameBoot,
                    old != 0 ? old : DashboardLayoutPolicy.AUTOCONTAINER_MINI, 0, false, false, sleptMs());
        }
        DashboardModeState restored = DashboardModeState.restore(
                prefs.contains(KEY_CONTAINER) && RuntimeStateEpoch.isCurrent(context, prefs, EPOCH),
                prefs.getInt(KEY_CONTAINER, 0), prefs.getInt(KEY_NATIVE, 0),
                prefs.getBoolean(KEY_CERTAIN, false), prefs.getBoolean(KEY_APP_HIDDEN, false),
                prefs.getLong(KEY_SLEPT_MS, 0L));
        restored.noticeSleep(sleptMs());
        return restored;
    }

    private void save() {
        // A sleep nobody noticed yet must not be saved as if the record were still certain.
        state.noticeSleep(sleptMs());
        DashboardModeState.Held held = state.held();
        RuntimeStateEpoch.stamp(context, prefs().edit(), EPOCH)
                .putInt(KEY_CONTAINER, held.container)
                .putInt(KEY_NATIVE, held.nativeMode)
                .putBoolean(KEY_CERTAIN, held.certain)
                .putBoolean(KEY_APP_HIDDEN, state.appHidden())
                .putLong(KEY_SLEPT_MS, sleptMs())
                .apply();
    }

    private void watchClusterDisplay() {
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        if (manager == null) return;
        noteClusterDisplay(manager);
        manager.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) { noteClusterDisplay(manager); }
            @Override public void onDisplayRemoved(int id) {
                if (id != clusterDisplayId || id == Display.DEFAULT_DISPLAY) return;
                loseState("cluster-display-removed");
                noteClusterDisplay(manager);
            }
            @Override public void onDisplayChanged(int id) {
                if (id != clusterDisplayId || id == Display.DEFAULT_DISPLAY) return;
                Display display = manager.getDisplay(id);
                boolean off = display != null && display.getState() == Display.STATE_OFF;
                if (off && !clusterOff) loseState("cluster-display-off");
                clusterOff = off;
            }
        }, new Handler(Looper.getMainLooper()));
    }

    private void noteClusterDisplay(DisplayManager manager) {
        Display cluster = ClusterProjectionService.chooseClusterDisplay(manager.getDisplays());
        clusterDisplayId = cluster == null ? Display.DEFAULT_DISPLAY : cluster.getDisplayId();
    }

    /** Grows only while the device sleeps, also when the HUD process is not running. */
    private static long sleptMs() {
        return SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private void log(String line) {
        AppEventLogger.event(context, "dashboard_mode " + line);
    }

    private static boolean isCurrent(BooleanSupplier current) {
        try {
            return current.getAsBoolean();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static String describe(Throwable failure) {
        return failure.getClass().getSimpleName() + ": " + safe(failure.getMessage());
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
