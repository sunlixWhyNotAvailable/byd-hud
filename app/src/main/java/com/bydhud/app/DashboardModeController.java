package com.bydhud.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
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
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The only place that sends dashboard mode commands: AutoContainer 16-18 and 30011.
 * One thread runs them, and a newer request stops the series of an older one.
 * With BYD Extend attached, every new need is announced first and waits while Extend shows a camera.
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
    private static final long DECISION_LIMIT_MS = 1_000L;
    private static final long RELEASE_LIMIT_MS = 4_000L;
    // Extend repeats a show that is already on as soon as it accepts the link.
    private static final long FRESH_LINK_MS = 1_000L;
    private static final long WARM_LIMIT_MS = 20_000L;
    private static final long EXIT_RELEASE_MS = 1_500L;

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

    private final Handler events;
    private final ExtendDashboardLink link;
    /** Guards the fields below and the order of NEED messages. */
    private final Object exchange = new Object();
    private long awaitedSeq;
    private int[] decided;
    private DashboardModeState.Need toldNeed;
    private boolean toldApp;
    private long shownSession;
    private final Runnable releaseLimit = this::onReleaseLimit;
    private final Runnable freshLimit;
    private final Runnable coolDown = () -> inBackground("cool-down", this::closeWarm);
    /** LauncherMap opened during a show. Command thread only. */
    private StockNavigationLayout.Session warm;
    private volatile boolean released;

    private DashboardModeController(Context context) {
        this.context = context;
        state = load();
        freshLimit = () -> state.linkFresh(false);
        save();
        HandlerThread thread = new HandlerThread("BydHudExtendLink");
        thread.start();
        events = new Handler(thread.getLooper());
        link = new ExtendDashboardLink(context, events, new ExtendEvents());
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

    /** The HUD runtime is up. Extend connects only if it is running too. */
    void startLink() {
        released = false;
        events.post(link::start);
    }

    /** The screen is on again. Extend has forgotten what the HUD held before the sleep. */
    void onWake() {
        save();
        tell(true);
    }

    /** Runs {@code next} once the commands queued so far are done, at the latest after the limit. */
    void afterCommands(long limitMs, Runnable next) {
        Thread waiter = new Thread(() -> {
            long deadline = SystemClock.elapsedRealtime() + limitMs;
            drain(deadline);
            if (link.isAttached()) {
                // Extend may still be returning its mode before the HUD may release its own.
                while (link.isAttached() && (!released || state.waitsForExtend())
                        && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50L);
                drain(deadline);
                stopLink();
                drain(SystemClock.elapsedRealtime() + EXIT_RELEASE_MS);
            } else {
                stopLink();
            }
            next.run();
        }, "BydHudDashboardExit");
        waiter.setDaemon(true);
        waiter.start();
    }

    private void drain(long deadline) {
        try {
            commands.submit(() -> { }).get(
                    Math.max(0L, deadline - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            log("exit_wait_timeout");
        } catch (InterruptedException | ExecutionException failure) {
            log(FailureDiagnostics.format(failure, "dashboard-mode", "exit-wait"));
        }
    }

    /** Extend is told that nothing is needed any more, and a need that waited for it runs now. */
    private void stopLink() {
        FutureTask<Void> stop = new FutureTask<>(() -> {
            synchronized (exchange) {
                link.sendNeed(state.snapshot().seq, DashboardModeState.EMPTY, 0, 0, false, false);
            }
            link.stop();
            return null;
        });
        events.post(stop);
        try {
            stop.get(EXIT_RELEASE_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException | ExecutionException | TimeoutException failure) {
            log(FailureDiagnostics.format(failure, "dashboard-mode", "link-stop"));
        }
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
        tell(false);
        log("route_need_ended reason=" + safe(reason));
    }

    /** The driver moved the app here; {@link #request} with its layout follows and tells Extend both. */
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
        tell(true);
        events.post(coolDown);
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
                else tell(false);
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

    /** The stock navigator owns the dashboard now, so the HUD needs nothing there until the end. */
    void suspendForShanghai() {
        tell(false);
    }

    void resumeAfterShanghai() {
        inBackground("shanghai-finished", () -> {
            tell(false);
            String failure = execute(state.repeatNeed(), () -> true, "shanghai-finished");
            if (!failure.isEmpty()) log("shanghai_resume " + failure);
        });
    }

    private String runAutomaticTbt(String navigator, BooleanSupplier current) {
        if (HudPrefs.isUserShutdownActive(context)) return "automatic TBT cancelled: shutdown active";
        if (state.appVisible()) {
            if (!NavAppDisplayController.get(context).isDashboardAppGone()) {
                log("automatic_tbt skipped=app-visible");
                return "skipped: app visible on the dashboard";
            }
            state.onAppWindow(false, false);
        }
        DashboardModeState.Need need = state.need();
        if (need.kind == DashboardModeState.TBT && need.owner.equals(navigator)) {
            // Not a new need, so a mirror the driver has turned on since then keeps its place.
            save();
            return execute(state.repeatNeed(), current, "automatic-tbt");
        }
        return apply(() -> state.setNeed(card(navigator)), false,
                current, current, "automatic-tbt");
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
        released = true;
        state.onAppWindow(false, false);
        return state.setNeed(new DashboardModeState.Need(
                DashboardModeState.NONE, DashboardModeState.METHOD_NONE, ""));
    }

    /** {@code always} records a fact, such as a returned app, even when newer commands follow. */
    private Future<String> submit(
            LongSupplier change, boolean always, BooleanSupplier current, String reason) {
        long token = requests.incrementAndGet();
        BooleanSupplier newest = () -> token == requests.get();
        return commands.submit(() -> {
            String failure = apply(change, always, newest,
                    () -> newest.getAsBoolean() && (current == null || isCurrent(current)), reason);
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

    private String apply(LongSupplier change, boolean always,
            BooleanSupplier newest, BooleanSupplier current, String reason) {
        save();
        if (!always && !isCurrent(current)) {
            // This request stopped an older series and then changed nothing itself.
            if (isCurrent(newest)) execute(state.unfinished(), newest, reason);
            return CANCELLED;
        }
        long seq = change.getAsLong();
        save();
        return execute(seq == 0L ? state.unfinished() : decide(seq), current, reason);
    }

    /** Announces the new need. Extend answers within milliseconds; without it the HUD acts alone. */
    private int[] decide(long seq) {
        synchronized (exchange) {
            awaitedSeq = seq;
            decided = null;
            try {
                // A route may have ended since the need was set; then there is nothing to announce.
                if (!ShanghaiOutputGate.isSuspended() && state.snapshot().awaitingDecision
                        && sendNeed(true)) {
                    long deadline = SystemClock.elapsedRealtime() + DECISION_LIMIT_MS;
                    long left;
                    while (decided == null && (left = deadline - SystemClock.elapsedRealtime()) > 0L) {
                        exchange.wait(left);
                    }
                    if (decided != null) return decided;
                    log("seq=" + seq + " decision=missing");
                }
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                log(FailureDiagnostics.format(failure, "dashboard-mode", "decision-wait"));
            } finally {
                awaitedSeq = 0L;
            }
            return state.onNoDecision(seq);
        }
    }

    /** Tells Extend about a need or an app that changed without a new need of its own. */
    private void tell(boolean always) {
        synchronized (exchange) {
            DashboardModeState.Snapshot now = state.snapshot();
            // A need on its way to Extend carries everything, and the end of its series checks again.
            if (now.awaitingDecision) return;
            if (always || announced(now) != toldNeed || now.app != toldApp) sendNeed(false);
        }
    }

    private boolean sendNeed(boolean isNew) {
        DashboardModeState.Snapshot now = state.snapshot();
        DashboardModeState.Need need = announced(now);
        if (!link.sendNeed(now.seq, need, now.container, now.nativeMode, now.app, isNew)) return false;
        toldNeed = need;
        toldApp = now.app;
        log("seq=" + now.seq + " need=" + need.kind + " method=" + need.method
                + " container=" + now.container + " native=" + now.nativeMode
                + " app=" + now.app + " event=" + (isNew ? 1 : 2));
        return true;
    }

    private static DashboardModeState.Need announced(DashboardModeState.Snapshot now) {
        return ShanghaiOutputGate.isSuspended() ? DashboardModeState.EMPTY : now.need;
    }

    private boolean sendCommands(boolean begin) {
        DashboardModeState.Snapshot now = state.snapshot();
        return link.sendCommands(now.seq, now.container, now.nativeMode, begin);
    }

    private String execute(int[] operations, BooleanSupplier current, String reason) {
        try {
            return operations.length == 0 ? "" : send(current, reason);
        } finally {
            tell(false);
        }
    }

    /** Runs the current series of the state, whichever task it was started for. */
    private String send(BooleanSupplier current, String reason) {
        if (ShanghaiOutputGate.isSuspended()) {
            // The need stays pending and runs from resumeAfterShanghai.
            log("deferred=shanghai need=" + state.need().kind + " reason=" + safe(reason));
            return "";
        }
        int[] pending = state.pending();
        if (pending.length == 0) return "";
        String failure = "";
        boolean framed = false;
        try (StockNavigationLayout.Session stock = openStock()) {
            // A cold service is started first, so nothing separates the commands from each other.
            if (pending[pending.length - 1] <= DashboardModeState.FULL) {
                failure = stock.connect(current);
            }
            try {
                while (state.pending().length != 0) {
                    if (!isCurrent(current)) return CANCELLED;
                    int operation = state.nextOperation();
                    if (operation == 0) break;
                    boolean container = operation >= DashboardLayoutPolicy.AUTOCONTAINER_FULL;
                    if (!framed && (container || failure.isEmpty())) framed = sendCommands(true);
                    String error = container ? sendContainer(operation)
                            : failure.isEmpty() ? stock.send(operation, current) : failure;
                    // A failure replaces the rest of the series, at most with a single release.
                    state.onOperation(operation, error.isEmpty());
                    save();
                    log("seq=" + state.snapshot().seq + " operation=" + operation
                            + " need=" + state.need().kind
                            + " result=" + (error.isEmpty() ? "ok" : error) + " reason=" + safe(reason));
                    if (failure.isEmpty()) failure = error;
                }
            } finally {
                if (framed) sendCommands(false);
            }
        }
        return failure.isEmpty() ? "" : "layout command failed: " + failure;
    }

    /** Runs what Extend has made way for. A newer request takes over from here. */
    private void resume(int[] operations, String reason) {
        if (operations.length == 0) return;
        long seen = requests.get();
        inBackground(reason, () -> {
            DashboardModeState.Need need = state.need();
            String failure = execute(operations, () -> seen == requests.get(), reason);
            if (failure.isEmpty()) return;
            log("resume reason=" + reason + " result=" + failure);
            boolean layout = need.kind == DashboardModeState.PARTIAL || need.kind == DashboardModeState.FULL;
            if (layout && !need.owner.isEmpty() && !CANCELLED.equals(failure)) {
                NavAppDisplayController.get(context).recordLateLayoutFailure(need.owner, failure);
            }
        });
    }

    private void inBackground(String stage, Runnable task) {
        commands.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException failure) {
                log(FailureDiagnostics.format(failure, "dashboard-mode", stage));
            }
        });
    }

    /** Starts a cold LauncherMap during a show, so the return after it does not wait up to 15 s. */
    private void warmUp() {
        if (!state.returnsThroughLauncher()) return;
        long seen = requests.get();
        inBackground("warm-up", () -> {
            if (warm != null || ShanghaiOutputGate.isSuspended()) return;
            StockNavigationLayout.Session next = StockNavigationLayout.open(context);
            String failure = next.connect(() -> seen == requests.get());
            if (failure.isEmpty()) {
                warm = next;
                return;
            }
            next.close();
            log("warm_up result=" + failure);
        });
    }

    private StockNavigationLayout.Session openStock() {
        if (warm != null && warm.isStale()) closeWarm();
        StockNavigationLayout.Session ready = warm;
        warm = null;
        return ready == null ? StockNavigationLayout.open(context) : ready;
    }

    private void closeWarm() {
        if (warm != null) warm.close();
        warm = null;
    }

    private void onReleaseLimit() {
        int[] operations = state.onReleaseTimeout(shownSession);
        save();
        log("session=" + shownSession + " result=4 reason=release-missing");
        afterShow(false);
        resume(operations, "extend-release-missing");
    }

    /** RELEASED is due only while no show is visible, counted from the last event before it. */
    private void limitRelease(boolean restart) {
        if (restart || !state.awaitsRelease()) events.removeCallbacks(releaseLimit);
        if (restart && state.awaitsRelease()) events.postDelayed(releaseLimit, RELEASE_LIMIT_MS);
    }

    /** The stock navigator must not be kept or restarted once the vehicle is off. */
    private void afterShow(boolean powerOff) {
        events.removeCallbacks(coolDown);
        events.postDelayed(coolDown, powerOff ? 0L : WARM_LIMIT_MS);
    }

    private final class ExtendEvents implements ExtendDashboardLink.Listener {
        @Override public void onAttached() {
            state.linkFresh(true);
            events.removeCallbacks(freshLimit);
            events.postDelayed(freshLimit, FRESH_LINK_MS);
            tell(true);
        }

        @Override public void onDecision(long seq, int decision, int command) {
            synchronized (exchange) {
                int[] operations = state.onDecision(seq, decision, command);
                if (seq == awaitedSeq) {
                    decided = operations;
                    exchange.notifyAll();
                }
            }
            save();
            log("seq=" + seq + " decision=" + decision + " command=" + command);
            if (decision != DashboardModeState.WAIT) return;
            limitRelease(true);
            warmUp();
        }

        @Override public void onShown(long session, int kind, boolean managed, int command) {
            int[] operations = state.onShown(session, kind, managed, command);
            shownSession = Math.max(shownSession, session);
            save();
            log("session=" + session + " shown kind=" + kind + " managed=" + managed
                    + " command=" + command);
            limitRelease(false);
            events.removeCallbacks(coolDown);
            warmUp();
            resume(operations, "extend-shown");
        }

        @Override public void onHidden(long session) {
            state.onHidden(session);
            log("session=" + session + " hidden");
            limitRelease(true);
        }

        @Override public void onReleased(long session, int initialMode, int remaining, int result) {
            int[] operations = state.onReleased(session, initialMode, remaining, result);
            save();
            log("session=" + session + " released initial=" + initialMode + " remaining=" + remaining
                    + " result=" + result + " need=" + state.need().kind);
            limitRelease(false);
            afterShow(result == DashboardModeState.RESULT_POWER_OFF);
            tell(false);
            resume(operations, "extend-released");
        }

        @Override public void onLost() {
            int[] operations;
            synchronized (exchange) {
                operations = state.onPeerLost();
                toldNeed = null;
                shownSession = 0L;
                if (awaitedSeq != 0L) {
                    decided = operations;
                    operations = new int[0];
                    exchange.notifyAll();
                }
            }
            save();
            events.removeCallbacks(freshLimit);
            state.linkFresh(false);
            limitRelease(false);
            afterShow(false);
            resume(operations, "extend-lost");
        }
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

    private synchronized void save() {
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
