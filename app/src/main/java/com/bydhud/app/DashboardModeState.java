package com.bydhud.app;

import java.util.Arrays;

/**
 * What the HUD needs on the dashboard, what it already holds there and what BYD Extend is showing.
 * Every method returns the commands to run now, in order: 1-4 for 30011, 16-18 for AutoContainer.
 */
final class DashboardModeState {
    static final int NONE = 0, OFF = 1, TBT = 2, PARTIAL = 3, FULL = 4;
    static final int METHOD_NONE = 0, METHOD_LAUNCHER = 1, METHOD_CONTAINER = 2;
    static final int ACT = 1, WAIT = 2, ALREADY_FULL = 3, TAKEN = 4;

    private static final int PERMANENT = 2;
    private static final int RESULT_OK = 1, RESULT_UNTOUCHED = 2, RESULT_UNKNOWN = 4;
    static final int RESULT_POWER_OFF = 5;
    private static final int CONTAINER_FULL = DashboardLayoutPolicy.AUTOCONTAINER_FULL;
    private static final int CONTAINER_MINI = DashboardLayoutPolicy.AUTOCONTAINER_MINI;
    private static final int CONTAINER_RELEASE = DashboardLayoutPolicy.AUTOCONTAINER_RELEASE;
    private static final long SLEEP_MS = 1_000L;
    private static final int[] NOTHING = {};

    static final class Need {
        final int kind, method;
        /** The app or navigator behind the need; empty for a widget button without an app. */
        final String owner;

        Need(int kind, int method, String owner) {
            this.kind = kind;
            this.method = method;
            this.owner = owner == null ? "" : owner;
        }
    }

    /** The commands the vehicle accepted from the HUD. Uncertain after sleep or a failed release. */
    static final class Held {
        final int container, nativeMode;
        final boolean certain;

        Held(int container, int nativeMode, boolean certain) {
            this.container = container;
            this.nativeMode = nativeMode;
            this.certain = certain;
        }
    }

    /** What Extend is told. A projection the HUD is not sure of counts as absent. */
    static final class Snapshot {
        final long seq;
        final Need need;
        final int container, nativeMode;
        final boolean app, awaitingDecision;

        private Snapshot(DashboardModeState state) {
            seq = state.seq;
            need = state.need;
            container = state.certain ? state.container : 0;
            nativeMode = state.nativeMode;
            app = state.appVisible();
            awaitingDecision = state.awaitingDecision;
        }
    }

    static final Need EMPTY = new Need(NONE, METHOD_NONE, "");

    private long seq;
    private Need need = EMPTY;
    private boolean awaitingDecision;
    private boolean waiting;
    /** The current need ran to its last command and nothing has replaced it since. */
    private boolean applied = true;
    /** After a show or an AutoContainer release a single TBT command may draw no card. */
    private boolean cardNeedsBoth;
    private int[] series = NOTHING;
    private int position;
    private boolean followUp;
    /** The series for which the single command worker opened its connection. */
    private int[] dispatch;
    /** The series whose command is on its way to the vehicle. A show may replace the series meanwhile. */
    private int[] sent;

    private int container, nativeMode;
    private boolean certain = true;
    /** The projection was left by Extend and the HUD has not replaced it yet. */
    private boolean adopted;

    private boolean windowPresent, appHidden;
    private long sleptMs;

    private boolean showing, showHidden, showManaged;
    private long session, releasedSession;
    private int showKind, showCommand;
    /** The need was fully applied before this show and has not changed during it. */
    private boolean comparable;
    /** An own command ran during this show, so what Extend left may lie under it. */
    private boolean crossed;
    private boolean linkFresh;

    /** Rebuilds the record of an earlier process. Another boot means nothing is left of it. */
    static DashboardModeState restore(boolean sameBoot, int container, int nativeMode,
            boolean certain, boolean appHidden, long sleptMs) {
        DashboardModeState state = new DashboardModeState();
        if (!sameBoot) return state;
        state.hold(container, certain);
        state.nativeMode = nativeMode;
        state.appHidden = appHidden;
        state.sleptMs = sleptMs;
        return state;
    }

    synchronized long setNeed(Need next) {
        if (next.kind == PARTIAL || next.kind == FULL) appHidden = false;
        else if (windowPresent && (next.kind == TBT || next.kind == OFF)) appHidden = true;
        boolean nothingToSend = next.method == METHOD_NONE
                || (next.kind == OFF && container != 0);
        need = nothingToSend ? EMPTY : next;
        awaitingDecision = true;
        waiting = false;
        applied = false;
        comparable = false;
        clearSeries();
        return ++seq;
    }

    /** Runs the same need again without announcing a new one. */
    synchronized int[] repeatNeed() {
        if (awaitingDecision || (need.kind == NONE && applied)) return NOTHING;
        comparable = false;
        return runOrWait();
    }

    /** The rest of a series that a newer request has stopped without changing the need. */
    synchronized int[] unfinished() {
        return series.length == 0 || blocked() ? NOTHING : followUp ? pending() : start();
    }

    /** True for the first moment of a link, when Extend repeats a show that began before it. */
    synchronized void linkFresh(boolean fresh) {
        linkFresh = fresh;
    }

    synchronized int[] onDecision(long decisionSeq, int decision, int command) {
        if (decisionSeq != seq || !awaitingDecision) return NOTHING;
        awaitingDecision = false;
        switch (decision) {
            case WAIT:
                waiting = true;
                return NOTHING;
            case ALREADY_FULL:
                if (command == CONTAINER_FULL) hold(CONTAINER_FULL, true);
                else nativeMode = command;
                return finish();
            case TAKEN:
                hold(0, true);
                return finish();
            default:
                return start();
        }
    }

    synchronized int[] onNoDecision(long decisionSeq) {
        if (decisionSeq != seq || !awaitingDecision) return NOTHING;
        awaitingDecision = false;
        return runOrWait();
    }

    /** Also resumes a hidden session. Returns the waiting need once nothing blocks it any more. */
    synchronized int[] onShown(long shownSession, int kind, boolean managed, int command) {
        if (shownSession <= releasedSession || shownSession < session) return NOTHING;
        if (!showing || shownSession != session) {
            // Under a full taken over from Extend the stock mode was never the HUD's.
            comparable = applied && need.method == METHOD_LAUNCHER && container == 0 && !linkFresh;
            crossed = false;
        }
        session = shownSession;
        showing = true;
        showHidden = false;
        showKind = kind;
        showManaged = managed;
        showCommand = command;
        if (isProjection(command) && (container == CONTAINER_MINI || !certain)) hold(0, true);
        if (blocked()) {
            if (series.length != 0 && !followUp) waiting = true;
            clearSeries();
            return NOTHING;
        }
        if (!waiting || kind != PERMANENT || managed) return NOTHING;
        cardNeedsBoth = true;
        return start();
    }

    synchronized void onHidden(long hiddenSession) {
        if (showing && hiddenSession == session) showHidden = true;
    }

    synchronized int[] onReleased(long doneSession, int initialMode, int remaining, int result) {
        // A need that waits without a show waits for exactly this, even after the time limit.
        boolean late = doneSession == releasedSession && waiting && !showing;
        if (doneSession < session || doneSession <= releasedSession && !late) return NOTHING;
        return release(doneSession, initialMode, remaining, result);
    }

    /** No RELEASED arrived in time. Does nothing while the show is still visible. */
    synchronized int[] onReleaseTimeout(long lateSession) {
        if (showing ? lateSession != session || !showHidden : !waiting) return NOTHING;
        return release(showing ? session : releasedSession, 0, 0, RESULT_UNKNOWN);
    }

    /** The link broke or Extend stopped. A new connection starts its numbers again. */
    synchronized int[] onPeerLost() {
        boolean leftBehind = showing && showCommand != 0;
        boolean lostProjection = showing && isProjection(showCommand);
        if (lostProjection) hold(showCommand, false);
        boolean resume = leftBehind || waiting || awaitingDecision;
        if (showing) cardNeedsBoth = true;
        showing = false;
        session = releasedSession = 0;
        awaitingDecision = false;
        if (!resume) return NOTHING;
        if (!leftBehind) cardNeedsBoth = true;
        return start(lostProjection);
    }

    synchronized int[] beginDispatch() {
        dispatch = series;
        return pending();
    }

    /** Asked before every command. False once a show blocks it or a newer need replaced the series. */
    synchronized boolean mayContinue(int operation) {
        if (blocked() || position >= series.length || series[position] != operation) return false;
        sent = series;
        return true;
    }

    /** The command to send now, or 0. Asked before every command, so a queued task never runs an old one. */
    synchronized int nextOperation() {
        if (dispatch != series || position >= series.length) return 0;
        return mayContinue(series[position]) ? series[position] : 0;
    }

    /** What is left of the current series. */
    synchronized int[] pending() {
        return blocked() ? NOTHING : Arrays.copyOfRange(series, position, series.length);
    }

    /** Records the outcome. A returned command replaces the rest of the series. */
    synchronized int[] onOperation(int operation, boolean accepted) {
        boolean mine = (sent == null || sent == series)
                && position < series.length && series[position] == operation;
        sent = null;
        if (!accepted) {
            if (!mine) return NOTHING;
            boolean releaseOnce = adopted && operation == CONTAINER_MINI;
            adopted = false;
            dispatch = begin(releaseOnce ? new int[]{CONTAINER_RELEASE} : NOTHING);
            return dispatch;
        }
        crossed |= showing;
        if (isProjection(operation)) hold(operation, true);
        else if (operation == CONTAINER_RELEASE) {
            hold(0, true);
            cardNeedsBoth = true;
        } else {
            nativeMode = operation;
            if (operation == TBT && mine) cardNeedsBoth = false;
        }
        if (mine && ++position == series.length) {
            if (followUp) begin(NOTHING);
            else finish();
        }
        return NOTHING;
    }

    /** Sleep, dashboard off or a restart: the vehicle may have dropped every mode. */
    synchronized void onStateLost() {
        certain = container == 0;
        nativeMode = 0;
        applied = need.kind == NONE;
        comparable = false;
    }

    /** {@code totalMs} is the time the device has slept since boot, so it also covers a dead process. */
    synchronized void noticeSleep(long totalMs) {
        if (totalMs - sleptMs < SLEEP_MS) return;
        sleptMs = totalMs;
        onStateLost();
    }

    synchronized boolean appHidden() {
        return appHidden;
    }

    /** A restored window keeps the visibility it had before the HUD restarted. */
    synchronized void onAppWindow(boolean present, boolean restored) {
        windowPresent = present;
        if (present && !restored) appHidden = false;
    }

    /** False once a widget button replaced the app with TBT or nothing, even if its window stays. */
    synchronized boolean appVisible() {
        return windowPresent && !appHidden;
    }

    /**
     * The app was returned or closed. {@code routeNeed} is null without a route that wants TBT.
     * Returns 0 when the need stays as it is.
     */
    synchronized long endApp(String owner, Need routeNeed) {
        boolean visible = appVisible();
        windowPresent = false;
        if (visible && routeNeed != null) return setNeed(routeNeed);
        boolean ownsNeed = (need.kind == PARTIAL || need.kind == FULL) && need.owner.equals(owner);
        boolean leftover = need.kind == NONE && container != 0;
        return ownsNeed || leftover ? setNeed(EMPTY) : 0L;
    }

    /**
     * Drops a route's TBT without a command of its own. A card chosen by a button stays.
     * A projection the HUD was about to release for that card is still released.
     */
    synchronized boolean endRoute() {
        if (need.kind != TBT || need.owner.isEmpty()) return false;
        need = EMPTY;
        comparable = false;
        if (container == 0 || (series.length != 0 && series[position] != CONTAINER_RELEASE)) {
            awaitingDecision = false;
            waiting = false;
            finish();
        } else if (series.length != 0) {
            // Only the card is cancelled. Keep the existing release and its outstanding reply.
            int[] release = new int[]{CONTAINER_RELEASE};
            if (dispatch == series) dispatch = release;
            if (sent == series) sent = release;
            series = release;
            position = 0;
        }
        return true;
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(this);
    }

    /** RELEASED must arrive soon: the show is over, but Extend is still returning the mode. */
    synchronized boolean awaitsRelease() {
        return showing ? showHidden : waiting;
    }

    /** The current need runs only after Extend has finished. */
    synchronized boolean waitsForExtend() {
        return waiting;
    }

    /** A short show is on, and 30011 commands follow it. */
    synchronized boolean returnsThroughLauncher() {
        return blocked() && showKind != PERMANENT && need.method == METHOD_LAUNCHER;
    }

    synchronized Need need() {
        return need;
    }

    synchronized Held held() {
        return new Held(container, nativeMode, certain);
    }

    private int[] release(long doneSession, int initialMode, int remaining, int result) {
        int command = showing ? showCommand : 0;
        boolean trusted = !crossed && sent == null;
        boolean driverChose = comparable && initialMode != 0 && initialMode != need.kind;
        showing = false;
        comparable = false;
        session = releasedSession = doneSession;
        if (result == RESULT_POWER_OFF) {
            waiting = false;
            awaitingDecision = false;
            clearSeries();
            return NOTHING;
        }
        boolean known = result == RESULT_OK || result == RESULT_UNTOUCHED;
        if (!known && isProjection(command)) hold(command, false);
        else if (remaining == CONTAINER_FULL) {
            hold(CONTAINER_FULL, trusted);
            adopted = true;
        } else if (remaining == 0 && result == RESULT_OK) hold(0, true);

        if (known && driverChose) {
            need = EMPTY;
            waiting = false;
            finish();
            return begin(remaining == FULL && initialMode != FULL
                    ? new int[]{initialMode} : NOTHING);
        }
        if (applied && result == RESULT_UNTOUCHED && remaining == 0) return NOTHING;
        cardNeedsBoth = true;
        // The decision for a newer need is still on its way and starts the series itself.
        if (awaitingDecision) return NOTHING;
        if (need.kind == FULL && trusted && (remaining == FULL || container == CONTAINER_FULL && certain)) {
            if (remaining == FULL) nativeMode = FULL;
            waiting = false;
            return finish();
        }
        int[] operations = start();
        // Extend already failed to release its own projection, so a second attempt is pointless now.
        return !known && isProjection(command) && operations.length > 0
                && operations[0] == CONTAINER_RELEASE ? skipRelease() : operations;
    }

    private int[] skipRelease() {
        if (series.length == 1) return finish();
        position = 1;
        return Arrays.copyOfRange(series, 1, series.length);
    }

    /** Commands that do not decide whether the need holds. */
    private int[] begin(int[] operations) {
        followUp = true;
        position = 0;
        series = operations;
        return operations;
    }

    private int[] runOrWait() {
        if (!blocked() && !waiting) return start();
        waiting = true;
        applied = false;
        return NOTHING;
    }

    private int[] start() {
        return start(false);
    }

    private int[] start(boolean lostProjection) {
        waiting = false;
        applied = false;
        followUp = false;
        position = 0;
        series = commands(lostProjection);
        return series.length == 0 ? finish() : series.clone();
    }

    private void clearSeries() {
        series = NOTHING;
        position = 0;
    }

    /** The current need holds. "Navigation off" is done once and then no longer needed. */
    private int[] finish() {
        applied = true;
        clearSeries();
        if (need.kind == OFF) need = EMPTY;
        return NOTHING;
    }

    private int[] commands(boolean lostProjection) {
        switch (need.kind) {
            case OFF:
                return lostProjection ? new int[]{CONTAINER_RELEASE, OFF} : new int[]{OFF};
            case TBT:
                if (container != 0) return new int[]{CONTAINER_RELEASE, OFF, TBT};
                return cardNeedsBoth || need.owner.isEmpty() ? new int[]{OFF, TBT} : new int[]{TBT};
            case PARTIAL:
            case FULL:
                if (need.method == METHOD_CONTAINER) {
                    int target = need.kind == FULL ? CONTAINER_FULL : CONTAINER_MINI;
                    return lostProjection ? new int[]{CONTAINER_RELEASE, target} : new int[]{target};
                }
                return container != 0
                        ? new int[]{CONTAINER_RELEASE, need.kind} : new int[]{need.kind};
            default:
                return container != 0 ? new int[]{CONTAINER_RELEASE} : NOTHING;
        }
    }

    private boolean blocked() {
        boolean ownsLayout = container != 0 || nativeMode == PARTIAL || nativeMode == FULL;
        return showing && (showManaged || (showKind != PERMANENT && ownsLayout));
    }

    private void hold(int value, boolean known) {
        container = value;
        certain = known;
        adopted = false;
    }

    private static boolean isProjection(int command) {
        return command == CONTAINER_FULL || command == CONTAINER_MINI;
    }
}
