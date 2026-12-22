package com.bydhud.app;

import com.bydhud.app.HudCheckTrafficLight.Dispatches;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.IntentFilter;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Owns the bounded startup, handoff, liveness, and restart policy for the shell helper. */
final class InstrumentProxyManager {
    private static final String TAG = "BydHudInstrumentProxy";
    private static final long START_TIMEOUT_MS = 5_000L;
    private static final long STARTUP_DEADLINE_MS = 45_000L;
    private static final long CALL_TIMEOUT_MS = 3_000L;
    private static final long SHELL_READ_TIMEOUT_MS = 3_000L;
    private static final long SHELL_CONTROL_TIMEOUT_MS = 10_000L;
    private static final long SHELL_BULK_TIMEOUT_MS = 120_000L;
    private static final int MAX_RETIRED_SHELL_CALLS = 32;
    private static final long PING_TIMEOUT_MS = 2_000L;
    private static final long RETRY_DELAY_MS = 30_000L;
    private static final long STABLE_CONNECTION_MS = 30_000L;
    private static final int SHELL_UID = 2_000;
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final Object INSTANCE_LOCK = new Object();
    @SuppressLint("StaticFieldLeak")
    private static volatile InstrumentProxyManager instance;

    private enum State {
        IDLE,
        STARTING,
        READY,
        BLOCKED
    }

    enum CapabilityMode {
        NONE,
        FID_ONLY,
        SDK_ONLY,
        FULL
    }

    private final Context context;
    private final Object lock = new Object();
    private final Object callLock = new Object();
    private final Object receiverLock = new Object();
    private final ScheduledExecutorService worker;
    private final ExecutorService shanghaiTransitions;
    private final ExecutorService shellReads = newShellCallExecutor("BydHudShellRead");
    private final ExecutorService shellControls = newShellCallExecutor("BydHudShellControl");
    private final ExecutorService shellBulk = newShellCallExecutor("BydHudShellBulk");
    private final Map<String, Future<?>> pendingShellCalls = new ConcurrentHashMap<>();
    private final Object shellRecoveryLock = new Object();
    private long shellRecoveryRevision;
    private final CopyOnWriteArrayList<Runnable> shellRecoveryListeners = new CopyOnWriteArrayList<>();
    private ExecutorService calls;
    private long callEpoch;
    private long navigationOutputGeneration;
    private final List<NavigationOutputFence> navigationOutputFences = new ArrayList<>();
    private long activeOperationId;
    private long activeOperationGeneration;
    private ResultCallback activeOperationCallback;
    private ResultCallback vehiclePowerCallback;
    private boolean activeOperationTerminal;
    private PendingGuidance pendingGuidance;
    private PendingGuidance deferredGuidance;
    private boolean guidanceScheduled;
    private boolean guidanceBarrierActive;
    private boolean terminalClearInFlight;
    private long guidanceBarrierToken;
    private int terminalClearProfile = ManeuverCompatibilityProfile.AMAP;
    private boolean terminalClearIncludeNavigationFields = true;
    private boolean terminalClearClusterDebug;
    private long terminalClearOutputGeneration;
    private final List<ResultCallback> terminalClearCallbacks = new ArrayList<>();
    private PendingTerminalGuidanceClear deferredTerminalClear;
    private PendingTrafficLight pendingTrafficLight;
    private PendingTrafficLight deferredTrafficLight;
    private boolean liveLightClearPending;
    private ResultCallback liveLightClearCallback;
    private final Dispatches lightDispatches = new Dispatches();
    private int manualLightGroups;
    private boolean trafficLightScheduled;
    private boolean trafficLightBarrierActive;
    private long trafficLightBarrierToken;
    private final List<ResultCallback> trafficLightClearCallbacks = new ArrayList<>();
    private final AtomicLong generationCounter = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong operationCounter = new AtomicLong();
    private final SecureRandom random = new SecureRandom();
    private final CopyOnWriteArrayList<Runnable> readyListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<UnavailableListener> unavailableListeners =
            new CopyOnWriteArrayList<>();
    private final InstrumentProxyReceiver handoffReceiver = new InstrumentProxyReceiver();
    private boolean handoffReceiverRegistered;
    private final IInstrumentNavigationClient client =
            new IInstrumentNavigationClient.Stub() {
                @Override
                public void onProxyConnected(long generation, Bundle result) {
                    if (!isShellCallback()) return;
                    worker.execute(() -> completeConnect(generation, result));
                }

                @Override
                public void onProxyPong(long generation, long token) {
                    if (!isShellCallback()) return;
                    worker.execute(() -> completePing(token, generation, null, true));
                }

                @Override
                public void onProxyStopping(long generation, String reason) {
                    if (!isShellCallback()) return;
                    worker.execute(() -> handleRemoteStop(generation, reason));
                }
            };

    private State state = State.IDLE;
    private IInstrumentNavigationProxy proxy;
    private IBinder proxyBinder;
    private IInstrumentNavigationProxy connectingProxy;
    private IBinder connectingBinder;
    private long generation;
    private String nonce = "";
    private String launchToken = "";
    private long connectedAtMs;
    private long startupDeadlineAtMs;
    private long nextRetryAtMs;
    private int rapidFailureCount;
    private boolean runtimeActive;
    private final OutputRetry outputRetry = new OutputRetry();
    private String startStage = "idle";
    private boolean pingInFlight;
    private long pingToken;
    private InstrumentProxyStore.Identity helperIdentity =
            InstrumentProxyStore.Identity.none();
    private boolean helperIdentityLoaded;
    private CapabilityMode capabilityMode = CapabilityMode.NONE;
    private boolean directFidCapable;
    private boolean trafficLightCapable;
    private boolean cruiseLightCapable;
    private boolean nativeSpeedCapable;
    private boolean navigationOutputReady;
    private boolean clusterDebugOutputReady;
    private boolean shanghaiSuspended;
    private boolean shanghaiHelperAcknowledged;

    static InstrumentProxyManager get(Context context) {
        synchronized (INSTANCE_LOCK) {
            if (instance == null) {
                instance = new InstrumentProxyManager(context.getApplicationContext());
            }
            return instance;
        }
    }

    private InstrumentProxyManager(Context context) {
        this.context = context;
        this.worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "BydHudInstrumentProxy");
            thread.setDaemon(true);
            return thread;
        });
        this.shanghaiTransitions = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "BydHudInstrumentShanghai");
            thread.setDaemon(true);
            return thread;
        });
        this.calls = newCallExecutor(0L);
    }

    void ensureStarted(String reason) {
        long requestGeneration;
        String requestNonce;
        String requestLaunchToken;
        IInstrumentNavigationProxy staleProxy = null;
        long staleGeneration = 0L;
        synchronized (lock) {
            if (shanghaiSuspended) {
                logStartSkip(reason, "shanghai-suspended");
                return;
            }
            if (HudPrefs.isUserShutdownActive(context) && !"owned-gps-cleanup".equals(reason)) {
                runtimeActive = false;
                outputRetry.setActive(false);
                logStartSkip(reason, "user-shutdown");
                return;
            }
            runtimeActive = true;
            long now = SystemClock.elapsedRealtime();
            if (state == State.READY && proxyBinder != null && proxyBinder.isBinderAlive()) {
                logStartSkip(reason, "already-ready");
                schedulePingLocked(proxy, generation);
                return;
            }
            if (state == State.STARTING || state == State.BLOCKED) {
                logStartSkip(reason, state == State.STARTING ? "already-starting" : "capability-blocked");
                return;
            }
            if (now < nextRetryAtMs) {
                logStartSkip(reason, "backoff");
                scheduleOutputRetryLocked();
                return;
            }
            outputRetry.cancel();
            if (state == State.READY) {
                staleProxy = proxy;
                staleGeneration = generation;
                clearProxyLocked();
            }
            state = State.STARTING;
            startStage = "requested";
            startupDeadlineAtMs = now + STARTUP_DEADLINE_MS;
            generation = Math.max(1L, generationCounter.incrementAndGet());
            nonce = newNonce();
            launchToken = newLaunchToken();
            requestGeneration = generation;
            requestNonce = nonce;
            requestLaunchToken = launchToken;
        }
        if (staleProxy != null) {
            resetCallWorker("replace-stale");
            shutdownCandidate(staleProxy, staleGeneration);
        }
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || generation != requestGeneration || !nonce.equals(requestNonce)
                    || !launchToken.equals(requestLaunchToken)) {
                return;
            }
            try {
                registerHandoffReceiver();
            } catch (RuntimeException error) {
                failStart(requestGeneration, FailureDiagnostics.format(
                        error, "shell-runtime-start", "receiver-registration"), false);
                return;
            }
            log("start requested generation=" + requestGeneration + " reason=" + safe(reason));
            worker.execute(() -> {
                launch(requestGeneration, requestNonce, requestLaunchToken, new InstrumentProxyStop());
                long remaining;
                synchronized (lock) {
                    remaining = generation == requestGeneration
                            ? Math.max(0L, startupDeadlineAtMs - SystemClock.elapsedRealtime()) : 0L;
                }
                worker.schedule(() -> handleStartTimeout(requestGeneration),
                        remaining, TimeUnit.MILLISECONDS);
            });
        }
    }

    /** Reattach to the authenticated survivor before considering a new helper launch. */
    void awaitExistingRuntime() {
        synchronized (lock) {
            if (state != State.IDLE || !ShellRuntimeSession.mayRestore(context)) return;
            InstrumentProxyStore.Identity existing = helperIdentitySnapshot();
            if (!InstrumentProxyStore.canReconnect(context, existing)) return;
            runtimeActive = true;
            generation = existing.generation;
            nonce = existing.nonce;
            launchToken = existing.token;
            state = State.STARTING;
            startStage = "reattaching";
            startupDeadlineAtMs = SystemClock.elapsedRealtime() + STARTUP_DEADLINE_MS;
            try {
                registerHandoffReceiver();
            } catch (RuntimeException error) {
                failStart(generation, FailureDiagnostics.format(
                        error, "shell-runtime-start", "reattach-receiver-registration"), false);
                return;
            }
            long expected = generation;
            log("reattach requested generation=" + generation + " pid=" + existing.pid);
            worker.schedule(() -> {
                boolean missing;
                synchronized (lock) {
                    if (state != State.STARTING || generation != expected) return;
                    missing = "reattaching".equals(startStage);
                    if (missing) { state = State.IDLE; lock.notifyAll(); }
                }
                if (missing) ensureStarted("survivor-not-found");
                else handleStartTimeout(expected);
            }, STARTUP_DEADLINE_MS, TimeUnit.MILLISECONDS);
        }
    }

    /** Reads existing references and lifecycle state without calling the helper or its Binder. */
    static JSONObject configurationSnapshot() throws Exception {
        InstrumentProxyManager current = instance;
        if (current == null) {
            return new JSONObject().put("status", "unavailable")
                    .put("reason", "not_initialized");
        }
        synchronized (current.lock) {
            long now = SystemClock.elapsedRealtime();
            return new JSONObject().put("status", "ok").put("source", "process_memory")
                    .put("capturedElapsedMs", now).put("coherence", "existing_state_lock")
                    .put("state", current.state.name()).put("generation", current.generation)
                    .put("runtimeActive", current.runtimeActive).put("startStage", current.startStage)
                    .put("proxyReferencePresent", current.proxy != null)
                    .put("binderReferencePresent", current.proxyBinder != null)
                    .put("connectingProxyReferencePresent", current.connectingProxy != null)
                    .put("connectingBinderReferencePresent", current.connectingBinder != null)
                    .put("connectedAgeMs", current.connectedAtMs > 0L
                            ? Math.max(0L, now - current.connectedAtMs) : JSONObject.NULL)
                    .put("retryDelayMs", Math.max(0L, current.nextRetryAtMs - now))
                    .put("rapidFailureCount", current.rapidFailureCount)
                    .put("pingInFlight", current.pingInFlight)
                    .put("capabilityMode", current.capabilityMode.name())
                    .put("shellRuntimeReady", current.state == State.READY && current.proxy != null)
                    .put("navigationOutputReady", current.navigationOutputReady)
                    .put("clusterDebugOutputReady", current.clusterDebugOutputReady)
                    .put("directFidCapable", current.directFidCapable)
                    .put("trafficLightCapable", current.trafficLightCapable)
                    .put("cruiseLightCapable", current.cruiseLightCapable)
                    .put("nativeSpeedCapable", current.nativeSpeedCapable)
                    .put("lastResult", new JSONObject().put("status", "unsupported")
                            .put("reason", "not_recorded"))
                    .put("binderLiveness", "not_queried");
        }
    }

    /** Called only by accepted shared output lifecycle transitions, never by each frame. */
    void setOutputDemand(boolean active, String reason) {
        synchronized (lock) {
            if (!outputRetry.setActive(active)) return;
            log("output demand=" + active + " generation=" + generation
                    + " reason=" + safe(reason));
            if (!active) {
                // Retain a healthy helper so source/manual handoffs do not recreate it.
                // Calls already queued for final clear/status can still finish.
                runtimeActive = ShellRuntimeSession.mayRestore(context);
                if (state == State.STARTING && !runtimeActive) {
                    log("start cancelled generation=" + generation
                            + " reason=no-output lastStage=" + startStage);
                    clearProxyLocked();
                    state = State.IDLE;
                    generation = generationCounter.incrementAndGet();
                    nonce = "";
                    launchToken = "";
                    unregisterHandoffReceiver();
                    lock.notifyAll();
                    worker.execute(() -> cleanupHelper("output-ended"));
                }
                return;
            }
            ensureStarted("output:" + safe(reason));
        }
    }

    /** Synchronously surrenders helper-owned output before the stock Shanghai test starts. */
    void suspendForShanghai() throws IOException, InterruptedException {
        boolean needsHelper;
        synchronized (lock) {
            needsHelper = lightDispatches.any() && (state != State.READY || proxy == null
                    || proxyBinder == null || !proxyBinder.isBinderAlive());
        }
        // Do not cancel the replacement while it is still connecting to clear a lost writer.
        if (needsHelper) awaitShellProxy("shanghai-light-cleanup");
        IInstrumentNavigationProxy current = null;
        IInstrumentNavigationProxy starting = null;
        long requestGeneration = 0L;
        boolean cancelledStart = false;
        synchronized (lock) {
            shanghaiSuspended = true;
            clusterDebugOutputReady = false;
            outputRetry.cancel();
            if (state == State.READY && proxy != null && proxyBinder != null
                    && proxyBinder.isBinderAlive()) {
                if (shanghaiHelperAcknowledged) {
                    lightDispatches.requireClean();
                    return;
                }
                current = proxy;
                requestGeneration = generation;
            } else if (state == State.STARTING) {
                cancelledStart = true;
                starting = connectingProxy;
                requestGeneration = generation;
                clearProxyLocked();
                state = State.IDLE;
                generation = generationCounter.incrementAndGet();
                nonce = "";
                launchToken = "";
                startStage = "shanghai-suspended";
                unregisterHandoffReceiver();
                lock.notifyAll();
            }
        }
        if (starting != null) shutdownCandidate(starting, requestGeneration);
        if (cancelledStart) resetCallWorker("shanghai-startup-cancelled");
        if (current == null) {
            if (!runShanghaiCleanup()) {
                throw new IOException("Instrument helper cleanup could not be confirmed");
            }
            synchronized (lock) {
                lightDispatches.requireClean();
                shanghaiHelperAcknowledged = true;
            }
            return;
        }
        awaitWorkerBarrier("suspend lifecycle");
        final IInstrumentNavigationProxy active = current;
        final long activeGeneration = requestGeneration;
        final int retired;
        synchronized (lock) {
            retired = lightDispatches.retired(activeGeneration);
        }
        Bundle result = runShanghaiTransition(() -> retired == 0
                ? active.suspendOutput(activeGeneration)
                : active.suspendOutputWithLightCleanup(activeGeneration, retired), "suspend");
        String error = InstrumentProxyContract.error(result);
        int pending = result == null ? -1 : result.getInt(InstrumentProxyContract.KEY_PENDING_LIGHT_GROUPS, -1);
        if (!error.isEmpty() || InstrumentProxyContract.intentionallySkipped(result)) {
            StringBuilder detail = new StringBuilder("stage=suspend-before-gps ").append(error)
                    .append(InstrumentProxyContract.skipReason(result));
            for (InstrumentProxyContract.Operation op : InstrumentProxyContract.operations(result)) {
                if (op.result == 0 && op.error.isEmpty()) continue;
                detail.append(" [").append(op.name).append(" code=").append(op.result)
                        .append(" cause=").append(op.error).append(']');
            }
            // A partial response names the fields now owned by the replacement. Preserve the OEM error.
            synchronized (lock) {
                if (shanghaiSuspended && proxy == active && generation == activeGeneration
                        && pending > 0 && (pending & ~Dispatches.ALL) == 0
                        && !InstrumentProxyContract.intentionallySkipped(result)) {
                    lightDispatches.transferred(activeGeneration, pending);
                }
            }
            throw new IOException(detail.toString());
        }
        synchronized (lock) {
            if (!shanghaiSuspended || proxy != active || generation != activeGeneration)
                throw new IOException("Instrument proxy changed during Shanghai handoff");
            lightDispatches.transferred(activeGeneration, pending);
            lightDispatches.requireClean();
            shanghaiHelperAcknowledged = true;
            navigationOutputReady = false;
            lock.notifyAll();
        }
    }

    /** Restores helper output after Shanghai cleanup; callers should invoke this in a finally path. */
    void resumeAfterShanghai() throws IOException, InterruptedException {
        IInstrumentNavigationProxy current;
        IBinder currentBinder;
        long currentGeneration;
        boolean navigationCapable;
        synchronized (lock) {
            current = state == State.READY ? proxy : null;
            currentBinder = state == State.READY ? proxyBinder : null;
            currentGeneration = generation;
            navigationCapable = capabilityMode != CapabilityMode.NONE;
        }
        boolean failed = false;
        boolean resumed = false;
        boolean navigationReadyPublished = false;
        boolean clusterDebugReadyPublished = false;
        try {
            if (current != null) {
                final IInstrumentNavigationProxy active = current;
                final long activeGeneration = currentGeneration;
                Bundle result = runShanghaiTransition(
                        () -> active.resumeOutput(activeGeneration), "resume");
                String error = InstrumentProxyContract.error(result);
                if (!error.isEmpty()) throw new IOException(error);
                resumed = true;
            }
        } catch (IOException | InterruptedException | RuntimeException error) {
            failed = true;
            if (current != null) handleCallFailure(currentGeneration, currentBinder, error);
            throw error;
        } finally {
            boolean restart;
            synchronized (lock) {
                shanghaiSuspended = false;
                shanghaiHelperAcknowledged = false;
                if (resumed && state == State.READY && proxy == current
                        && generation == currentGeneration && proxyBinder != null
                        && proxyBinder.isBinderAlive()) {
                    clusterDebugOutputReady = true;
                    clusterDebugReadyPublished = true;
                    if (navigationCapable) {
                        navigationOutputReady = true;
                        navigationReadyPublished = true;
                    }
                    lock.notifyAll();
                }
                restart = runtimeActive && outputRetry.isActive();
            }
            if (navigationReadyPublished || clusterDebugReadyPublished) notifyReadyListeners();
            if (restart) ensureStarted(failed
                    ? "shanghai-resume-recovery" : "shanghai-resumed");
        }
    }

    private Bundle runShanghaiTransition(ShanghaiTransition transition, String operation)
            throws IOException, InterruptedException {
        Future<Bundle> task = shanghaiTransitions.submit(transition::invoke);
        try {
            return task.get(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            task.cancel(true);
            throw new IOException("Instrument helper Shanghai " + operation + " timed out", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RemoteException) {
                throw new IOException(describe(cause), cause);
            }
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IOException(describe(cause), cause);
        }
    }

    private void awaitWorkerBarrier(String operation) throws IOException, InterruptedException {
        Future<?> barrier;
        try {
            barrier = worker.submit(() -> { });
        } catch (RejectedExecutionException error) {
            throw new IOException("Instrument helper " + operation + " unavailable", error);
        }
        try {
            barrier.get(START_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            barrier.cancel(true);
            throw new IOException("Instrument helper " + operation + " timed out", error);
        } catch (ExecutionException error) {
            throw new IOException("Instrument helper " + operation + " failed", error.getCause());
        }
    }

    private boolean runShanghaiCleanup() throws IOException, InterruptedException {
        Future<Boolean> cleanup;
        try {
            long deadline = SystemClock.elapsedRealtime() + START_TIMEOUT_MS;
            cleanup = worker.submit(() -> cleanupHelper("shanghai-suspended",
                    new InstrumentProxyStop(), deadline));
        } catch (RejectedExecutionException error) {
            throw new IOException("Instrument helper cleanup unavailable", error);
        }
        try {
            return cleanup.get(START_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            cleanup.cancel(true);
            throw new IOException("Instrument helper cleanup timed out", error);
        } catch (ExecutionException error) {
            throw new IOException("Instrument helper cleanup failed", error.getCause());
        }
    }

    private void logStartSkip(String reason, String skip) {
        log("start skipped generation=" + generation + " trigger=" + safe(reason)
                + " reason=" + skip);
    }

    void onRuntimeStopped(String reason, boolean forceShutdown) {
        synchronized (lock) {
            if (!forceShutdown && ShellRuntimeSession.mayRestore(context)) return;
            if (!shouldShutdownForRuntimeStop(outputRetry.isActive(), forceShutdown)) {
                log("runtime stop retained generation=" + generation + " reason=active-output");
                return;
            }
            shutdown(reason);
        }
    }

    static boolean shouldShutdownForRuntimeStop(boolean activeOutput, boolean forceShutdown) {
        return forceShutdown || !activeOutput;
    }

    private void scheduleOutputRetryLocked() {
        if (!runtimeActive || state != State.IDLE) return;
        long delay = Math.max(0L, nextRetryAtMs - SystemClock.elapsedRealtime());
        if (outputRetry.schedule(worker, delay, generation, requestGeneration -> {
            synchronized (lock) {
                if (!runtimeActive || !outputRetry.isActive()
                        || state != State.IDLE || generation != requestGeneration) return;
                log("retry fired generation=" + requestGeneration + " trigger=output-demand");
                ensureStarted("output-backoff-retry");
            }
        })) {
            log("retry scheduled generation=" + generation + " delayMs=" + delay
                    + " trigger=output-demand");
        }
    }

    void onAuthorizationVerified() {
        synchronized (lock) {
            if (state == State.BLOCKED) return;
            outputRetry.cancel();
            nextRetryAtMs = 0L;
            // A fresh successful ADB authorization starts a new bounded startup sequence.
            rapidFailureCount = 0;
        }
        ensureStarted("rsa-authorized");
    }

    void addReadyListener(Runnable listener) {
        if (listener == null) return;
        readyListeners.addIfAbsent(listener);
        boolean ready;
        synchronized (lock) {
            ready = state == State.READY && proxy != null
                    && (navigationOutputReady || clusterDebugOutputReady);
        }
        if (ready) listener.run();
    }

    private void notifyReadyListeners() {
        for (Runnable listener : readyListeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                log("ready listener failed " + FailureDiagnostics.format(
                        error, "shell-runtime", "ready-listener"));
            }
        }
    }

    void addUnavailableListener(UnavailableListener listener) {
        if (listener != null) unavailableListeners.addIfAbsent(listener);
    }

    long shellRecoveryRevision() {
        synchronized (shellRecoveryLock) { return shellRecoveryRevision; }
    }

    void awaitShellRecovery(long observedRevision) throws InterruptedException {
        synchronized (shellRecoveryLock) {
            while (shellRecoveryRevision == observedRevision) shellRecoveryLock.wait();
        }
    }

    void addShellRecoveryListener(Runnable listener) {
        if (listener != null) shellRecoveryListeners.addIfAbsent(listener);
    }

    private void signalShellRecovery() {
        synchronized (shellRecoveryLock) {
            shellRecoveryRevision++;
            shellRecoveryLock.notifyAll();
        }
        for (Runnable listener : shellRecoveryListeners) {
            try { listener.run(); }
            catch (RuntimeException error) {
                log(FailureDiagnostics.format(error, "shell-recovery", "listener"));
            }
        }
    }

    private final class RetainedShellCall<T> extends FutureTask<T> {
        private volatile boolean unconfirmed;
        RetainedShellCall(Callable<T> call) { super(call); }
        void markUnconfirmed() {
            unconfirmed = true;
            if (isDone()) signalShellRecovery();
        }
        @Override protected void done() {
            if (unconfirmed) signalShellRecovery();
        }
    }

    /** Invalidates queued status/guidance work and completes after prior calls drain. */
    void fenceNavigationOutput(Runnable onFenced) {
        PendingGuidance pending;
        PendingGuidance deferred;
        PendingTerminalGuidanceClear deferredTerminal;
        List<ResultCallback> cancelledTerminalCallbacks = Collections.emptyList();
        NavigationOutputFence fence = null;
        ExecutorService executor;
        synchronized (callLock) {
            navigationOutputGeneration++;
            pending = pendingGuidance;
            pendingGuidance = null;
            guidanceScheduled = false;
            deferred = deferredGuidance;
            deferredGuidance = null;
            deferredTerminal = deferredTerminalClear;
            deferredTerminalClear = null;
            if (deferredTerminal != null) {
                cancelledTerminalCallbacks = new ArrayList<>(deferredTerminal.callbacks);
            }
            executor = calls;
            if (onFenced != null) {
                fence = new NavigationOutputFence(onFenced, callEpoch);
                navigationOutputFences.add(fence);
            }
        }
        if (pending != null) {
            deliver(pending.callback,
                    Result.unavailable("superseded by navigation output policy change"));
        }
        if (deferred != null) {
            deliver(deferred.callback,
                    Result.unavailable("superseded by navigation output policy change"));
        }
        for (ResultCallback terminalCallback : cancelledTerminalCallbacks) {
            deliver(terminalCallback,
                    Result.unavailable("superseded by navigation output policy change"));
        }
        if (fence != null) {
            NavigationOutputFence requestFence = fence;
            if (!enqueueCall(executor, () -> finishNavigationOutputFence(
                    requestFence, requestFence.callEpoch))) {
                finishNavigationOutputFence(requestFence, requestFence.callEpoch);
            }
        }
    }

    private void finishNavigationOutputFence(
            NavigationOutputFence fence, long scheduledCallEpoch) {
        Runnable callback = null;
        boolean reschedule = false;
        synchronized (callLock) {
            if (!navigationOutputFences.contains(fence)) return;
            if (scheduledCallEpoch != callEpoch || fence.callEpoch != callEpoch) {
                fence.callEpoch = callEpoch;
                reschedule = true;
            } else {
                navigationOutputFences.remove(fence);
                callback = fence.callback;
            }
        }
        if (reschedule) {
            enqueueNavigationOutputFence(fence);
        } else if (callback != null) {
            callback.run();
        }
    }

    private void enqueueNavigationOutputFence(NavigationOutputFence fence) {
        ExecutorService executor;
        long scheduledCallEpoch;
        synchronized (callLock) {
            if (!navigationOutputFences.contains(fence)) return;
            executor = calls;
            scheduledCallEpoch = fence.callEpoch;
        }
        if (!enqueueCall(executor, () -> finishNavigationOutputFence(
                fence, scheduledCallEpoch))) {
            finishNavigationOutputFence(fence, scheduledCallEpoch);
        }
    }

    private long navigationOutputGenerationSnapshot() {
        synchronized (callLock) {
            return navigationOutputGeneration;
        }
    }

    private boolean isNavigationOutputGenerationCurrent(long expectedGeneration) {
        synchronized (callLock) {
            return navigationOutputGeneration == expectedGeneration;
        }
    }

    private static Bundle staleNavigationOutputResult() {
        return InstrumentProxyContract.operationResult(Collections.emptyList(), "", true,
                "superseded by navigation output policy change");
    }

    long navigationStatusGeneration(boolean requireRead) {
        synchronized (lock) {
            return state == State.READY && navigationOutputReady && !shanghaiSuspended
                    && (!requireRead || directFidCapable)
                    && proxy != null && proxyBinder != null && proxyBinder.isBinderAlive()
                    ? generation : -1L;
        }
    }

    void readNavigationStatus(long expectedGeneration, BooleanSupplier admitted,
            ResultCallback callback) {
        long outputGeneration = navigationOutputGenerationSnapshot();
        submitCall("navigation_status_read", callback, (current, currentGeneration) ->
                currentGeneration == expectedGeneration
                        && navigationStatusGeneration(true) == expectedGeneration
                        && isNavigationOutputGenerationCurrent(outputGeneration)
                        && admitted.getAsBoolean()
                        ? current.readNavigationStatus(currentGeneration)
                        : staleNavigationOutputResult());
    }

    void sendNavigationStatus(int status, ResultCallback callback) {
        sendNavigationStatus(status, null, callback);
    }

    void sendNavigationStatus(int status, BooleanSupplier admitted, ResultCallback callback) {
        if (!InstrumentProxyContract.validStatus(status)) {
            deliver(callback, Result.unavailable("invalid navigation status"));
            return;
        }
        long outputGeneration = navigationOutputGenerationSnapshot();
        submitCall("navigation_status", callback,
                (current, currentGeneration) -> isNavigationOutputGenerationCurrent(outputGeneration)
                        && (admitted == null || admitted.getAsBoolean())
                        ? current.sendNavigationStatus(currentGeneration, status)
                        : staleNavigationOutputResult());
    }

    void sendClusterDebugStatus(int status, ResultCallback callback) {
        if (!InstrumentProxyContract.validStatus(status)) {
            deliver(callback, Result.unavailable("invalid navigation status"));
            return;
        }
        long outputGeneration = navigationOutputGenerationSnapshot();
        submitCall("clusterdebug_status", callback,
                (current, currentGeneration) -> isNavigationOutputGenerationCurrent(
                        outputGeneration)
                        ? current.sendClusterDebugStatus(currentGeneration, status)
                        : staleNavigationOutputResult());
    }

    void sendNativeEta(int[] values, AtomicLong admissionRevision,
            long expectedAdmissionRevision, ResultCallback callback) {
        if (!NativeEtaTransportPolicy.validInstrumentValues(values)) {
            deliver(callback, Result.unavailable("invalid native ETA values"));
            return;
        }
        boolean ready;
        long expectedSessionGeneration;
        synchronized (lock) {
            ready = state == State.READY && proxy != null && proxyBinder != null
                    && proxyBinder.isBinderAlive() && navigationOutputReady
                    && directFidCapable;
            expectedSessionGeneration = generation;
        }
        if (!ready) {
            deliver(callback, Result.unavailable("direct FID capability unavailable"));
            return;
        }
        int[] copy = values.clone();
        submitCall("native_eta", callback, (remote, activeGeneration) -> {
            if (admissionRevision == null
                    || admissionRevision.get() != expectedAdmissionRevision) {
                return InstrumentProxyContract.operationResult(
                        Collections.emptyList(), "native ETA request superseded before dispatch");
            }
            if (activeGeneration != expectedSessionGeneration) {
                return InstrumentProxyContract.operationResult(
                        Collections.emptyList(), "native ETA Instrument session changed before dispatch");
            }
            return remote.sendNativeEta(activeGeneration,
                        copy[0], copy[1], copy[2], copy[3], copy[4],
                        copy[5], copy[6], copy[7], copy[8], copy[9]);
        });
    }

    void sendGuidance(int compatibilityProfile, int icon, int distanceMeters, String road,
            int[] laneDirections, int[] laneRecommendations, ResultCallback callback) {
        sendGuidance(compatibilityProfile, icon, distanceMeters, road,
                laneDirections, laneRecommendations, true, callback);
    }

    void sendGuidance(int compatibilityProfile, int icon, int distanceMeters, String road,
            int[] laneDirections, int[] laneRecommendations,
            boolean includeNavigationFields, ResultCallback callback) {
        queueGuidance(compatibilityProfile, icon, distanceMeters, road,
                laneDirections, laneRecommendations, includeNavigationFields,
                false, callback);
    }

    void sendClusterDebugGuidance(int icon, int distanceMeters, String road,
            ResultCallback callback) {
        if (!ClusterDebugPayload.validGuidance(icon, distanceMeters, road)) {
            deliver(callback, Result.unavailable("invalid or oversized ClusterDebug guidance"));
            return;
        }
        queueGuidance(ManeuverCompatibilityProfile.AMAP, icon, distanceMeters, road,
                new int[0], new int[0], true, true, callback);
    }

    private void queueGuidance(int compatibilityProfile, int icon, int distanceMeters,
            String road, int[] laneDirections, int[] laneRecommendations,
            boolean includeNavigationFields, boolean clusterDebug,
            ResultCallback callback) {
        if (!InstrumentProxyContract.validGuidance(compatibilityProfile,
                icon, distanceMeters, road, laneDirections, laneRecommendations)) {
            deliver(callback, Result.unavailable("invalid guidance frame"));
            return;
        }
        PendingGuidance superseded;
        ExecutorService executor = null;
        boolean deferredPath;
        long outputGeneration;
        synchronized (callLock) {
            outputGeneration = navigationOutputGeneration;
            PendingGuidance next = new PendingGuidance(
                    compatibilityProfile, icon, distanceMeters, preserveText(road),
                    laneDirections, laneRecommendations, includeNavigationFields,
                    clusterDebug, outputGeneration, callback);
            deferredPath = guidanceBarrierActive;
            if (deferredPath) {
                superseded = deferredGuidance;
                deferredGuidance = next;
            } else {
                superseded = pendingGuidance;
                pendingGuidance = next;
                if (!guidanceScheduled) {
                    guidanceScheduled = true;
                    executor = calls;
                }
            }
        }
        if (superseded != null) {
            deliver(superseded.callback, Result.unavailable(
                    deferredPath
                            ? "coalesced during terminal clear"
                            : "coalesced by newer frame"));
        }
        if (executor != null && !enqueueCall(executor, this::drainGuidance)) {
            failPendingGuidance("proxy call worker unavailable");
        }
    }

    void sendHudCheckTrafficLight(int sampleIndex, String reason) {
        sendHudCheckTrafficLight(sampleIndex, reason, null);
    }

    void sendHudCheckTrafficLight(int sampleIndex, String reason, ResultCallback callback) {
        if (!HudCheckTrafficLight.validSampleIndex(sampleIndex)) {
            deliver(callback, Result.unavailable("unknown traffic-light sample"));
            return;
        }
        if (sampleIndex == HudCheckTrafficLight.CLEAR) {
            sendTrafficLightClear(reason, callback);
            return;
        }
        enqueueTrafficLight(new PendingTrafficLight(sampleIndex, null, -1L,
                preserveText(reason), callback));
    }

    boolean sendLiveManeuverLight(int state, int direction, int digits, ResultCallback callback) {
        final long expectedGeneration;
        synchronized (lock) {
            if (!trafficLightCapabilityAvailable()) return false;
            expectedGeneration = generation;
        }
        enqueueTrafficLight(new PendingTrafficLight(0, new int[]{state, direction, digits},
                expectedGeneration, "live-maneuver", callback));
        return true;
    }

    boolean sendLiveCruiseLights(int[] values, ResultCallback callback) {
        if (!CruiseTrafficLight.validValues(values)) {
            deliver(callback, Result.unavailable("invalid cruise traffic-light frame"));
            return false;
        }
        final long expectedGeneration;
        synchronized (lock) {
            if (!cruiseLightCapabilityAvailable()) return false;
            expectedGeneration = generation;
        }
        enqueueTrafficLight(new PendingTrafficLight(0, values.clone(), expectedGeneration,
                "live-cruise", callback));
        return true;
    }

    void clearLiveManeuverLight(ResultCallback callback) {
        final boolean ready;
        synchronized (lock) {
            ready = trafficLightCapabilityAvailable() || cruiseLightCapabilityAvailable();
        }
        final ExecutorService executor;
        final long epoch;
        synchronized (callLock) {
            if (pendingTrafficLight != null && pendingTrafficLight.live != null) {
                pendingTrafficLight = null;
            }
            if (deferredTrafficLight != null && deferredTrafficLight.live != null) {
                deferredTrafficLight = null;
            }
            if (!ready) {
                deliver(callback, Result.unavailable("live maneuver traffic-light helper not ready"));
                return;
            }
            if (liveLightClearPending) {
                deliver(callback, Result.unavailable("live maneuver traffic-light clear already pending"));
                return;
            }
            executor = calls;
            epoch = callEpoch;
            if (executor == null) {
                deliver(callback, Result.unavailable("proxy call worker unavailable"));
                return;
            }
            liveLightClearPending = true;
            liveLightClearCallback = callback;
        }
        if (!enqueueCall(executor, () -> {
            synchronized (callLock) {
                if (epoch != callEpoch || !liveLightClearPending) return;
            }
            executeCall("traffic_light_clear:live-maneuver",
                    result -> finishLiveManeuverLightClear(epoch, callback, result),
                    this::clearDispatchedManeuverLight);
        })) {
            finishLiveManeuverLightClear(epoch, callback,
                    Result.unavailable("proxy call worker unavailable"));
        }
    }

    private Bundle clearDispatchedManeuverLight(IInstrumentNavigationProxy current,
            long currentGeneration) throws RemoteException {
        synchronized (lock) {
            if (!lightDispatches.anyLive()) {
                return InstrumentProxyContract.operationResult(Collections.emptyList(), "");
            }
            if (!lightDispatches.currentLive(currentGeneration)) {
                return InstrumentProxyContract.operationResult(Collections.emptyList(),
                        "cleanup of retired traffic-light ownership is unconfirmed",
                        true, "retired_live_light_generation");
            }
        }
        Bundle navigation = current.sendLiveManeuverLight(currentGeneration, 0, 0, 0);
        recordLightResult(currentGeneration, navigation, Dispatches.MANEUVER);
        Bundle cruise = current.sendLiveCruiseLights(currentGeneration, CruiseTrafficLight.clearValues());
        recordLightResult(currentGeneration, cruise, Dispatches.CRUISE);
        if (navigation == null || cruise == null) {
            return InstrumentProxyContract.operationResult(Collections.emptyList(),
                    "live traffic-light cleanup returned no result");
        }
        List<InstrumentProxyContract.Operation> operations = new ArrayList<>(InstrumentProxyContract.operations(navigation));
        operations.addAll(InstrumentProxyContract.operations(cruise));
        String error = InstrumentProxyContract.error(navigation);
        String cruiseError = InstrumentProxyContract.error(cruise);
        if (!cruiseError.isEmpty()) error += (error.isEmpty() ? "" : "; cruise: ") + cruiseError;
        boolean skipped = InstrumentProxyContract.intentionallySkipped(navigation)
                || InstrumentProxyContract.intentionallySkipped(cruise);
        return InstrumentProxyContract.operationResult(operations, error, skipped,
                skipped ? InstrumentProxyContract.skipReason(navigation) + " "
                        + InstrumentProxyContract.skipReason(cruise) : "");
    }

    private void recordLightResult(long writer, Bundle result, int clearGroups) {
        if (result == null || InstrumentProxyContract.intentionallySkipped(result)) return;
        int pending = result.getInt(InstrumentProxyContract.KEY_PENDING_LIGHT_GROUPS, -1);
        synchronized (lock) {
            if (generation != writer || shanghaiSuspended) return;
            if ((pending & ~Dispatches.ALL) == 0) {
                lightDispatches.record(writer, pending);
            } else if (clearGroups != 0 && InstrumentProxyContract.error(result).isEmpty()) {
                lightDispatches.cleared(writer, clearGroups);
            }
        }
    }

    private void finishLiveManeuverLightClear(long epoch, ResultCallback callback, Result result) {
        synchronized (callLock) {
            if (epoch != callEpoch || !liveLightClearPending) return;
            liveLightClearPending = false;
            liveLightClearCallback = null;
        }
        deliver(callback, result);
    }

    private void enqueueTrafficLight(PendingTrafficLight next) {
        if (next.live != null && !(next.live.length == 9
                ? cruiseLightCapabilityAvailable() : trafficLightCapabilityAvailable())) {
            deliver(next.callback, Result.unavailable("traffic-light capability unavailable"));
            return;
        }
        PendingTrafficLight superseded;
        ExecutorService executor = null;
        boolean deferredPath;
        synchronized (callLock) {
            if (next.live != null && liveLightClearPending) {
                deliver(next.callback, Result.unavailable("waiting for live traffic-light clear"));
                return;
            }
            deferredPath = trafficLightBarrierActive;
            if (deferredPath) {
                superseded = deferredTrafficLight;
                deferredTrafficLight = next;
            } else {
                superseded = pendingTrafficLight;
                pendingTrafficLight = next;
                if (!trafficLightScheduled) {
                    trafficLightScheduled = true;
                    executor = calls;
                }
            }
        }
        if (superseded != null) {
            deliver(superseded.callback, Result.unavailable(
                    deferredPath ? "coalesced during traffic-light clear"
                            : "coalesced by newer traffic-light sample"));
        }
        if (executor != null && !enqueueCall(executor, this::drainTrafficLight)) {
            failPendingTrafficLight("proxy call worker unavailable");
        }
    }

    private boolean trafficLightCapabilityAvailable() {
        synchronized (lock) {
            return state == State.READY && proxy != null && trafficLightCapable;
        }
    }

    private boolean cruiseLightCapabilityAvailable() {
        synchronized (lock) {
            return state == State.READY && proxy != null && cruiseLightCapable;
        }
    }

    boolean liveLightDispatched() {
        synchronized (lock) {
            return lightDispatches.currentLive(generation);
        }
    }

    boolean liveLightAvailable(boolean cruise) {
        return cruise ? cruiseLightCapabilityAvailable() : trafficLightCapabilityAvailable();
    }

    private void sendTrafficLightClear(String reason, ResultCallback callback) {
        PendingTrafficLight superseded;
        PendingTrafficLight deferredSuperseded = null;
        ExecutorService executor = null;
        long barrierToken = 0L;
        long expectedEpoch = 0L;
        synchronized (callLock) {
            superseded = pendingTrafficLight;
            pendingTrafficLight = null;
            trafficLightScheduled = false;
            if (trafficLightBarrierActive) {
                deferredSuperseded = deferredTrafficLight;
                deferredTrafficLight = null;
                if (callback != null) trafficLightClearCallbacks.add(callback);
            } else {
                trafficLightBarrierActive = true;
                barrierToken = ++trafficLightBarrierToken;
                expectedEpoch = callEpoch;
                trafficLightClearCallbacks.clear();
                if (callback != null) trafficLightClearCallbacks.add(callback);
                executor = calls;
            }
        }
        if (superseded != null) {
            deliver(superseded.callback,
                    Result.unavailable("superseded by traffic-light clear"));
        }
        if (deferredSuperseded != null) {
            deliver(deferredSuperseded.callback,
                    Result.unavailable("superseded by duplicate traffic-light clear"));
        }
        if (executor == null) return;
        final long requestToken = barrierToken;
        final long requestEpoch = expectedEpoch;
        if (!enqueueCall(executor,
                () -> executeTrafficLightClear(requestToken, requestEpoch, reason))) {
            finishTrafficLightClear(requestToken,
                    Result.unavailable("proxy call worker unavailable"));
        }
    }

    private void executeTrafficLightClear(
            long requestToken, long requestEpoch, String reason) {
        synchronized (callLock) {
            if (!trafficLightBarrierActive || requestToken != trafficLightBarrierToken
                    || requestEpoch != callEpoch) {
                return;
            }
        }
        executeCall("traffic_light_clear:" + safe(reason),
                result -> finishTrafficLightClear(requestToken, result),
                (current, currentGeneration) -> {
                    Bundle result = current.sendHudCheckTrafficLight(currentGeneration, HudCheckTrafficLight.CLEAR);
                    recordLightResult(currentGeneration, result, Dispatches.MANUAL);
                    return result;
                });
    }

    private void finishTrafficLightClear(long requestToken, Result result) {
        List<ResultCallback> callbacks;
        ExecutorService executor = null;
        PendingTrafficLight deferred;
        synchronized (callLock) {
            if (!trafficLightBarrierActive || requestToken != trafficLightBarrierToken) return;
            trafficLightBarrierActive = false;
            callbacks = new ArrayList<>(trafficLightClearCallbacks);
            trafficLightClearCallbacks.clear();
            deferred = deferredTrafficLight;
            deferredTrafficLight = null;
            if (deferred != null) {
                pendingTrafficLight = deferred;
                trafficLightScheduled = true;
                executor = calls;
            }
        }
        if (deferred != null && !enqueueCall(executor, this::drainTrafficLight)) {
            failPendingTrafficLight("proxy call worker unavailable");
        }
        for (ResultCallback clearCallback : callbacks) {
            deliver(clearCallback, result);
        }
    }

    private void drainTrafficLight() {
        PendingTrafficLight request;
        synchronized (callLock) {
            request = pendingTrafficLight;
            pendingTrafficLight = null;
            trafficLightScheduled = false;
        }
        if (request == null) return;
        executeCall("traffic_light:" + request.reason, request.callback,
                (current, currentGeneration) -> dispatchTrafficLight(current, currentGeneration, request));
    }

    private Bundle dispatchTrafficLight(IInstrumentNavigationProxy current,
            long currentGeneration, PendingTrafficLight request) throws RemoteException {
        final int previous;
        synchronized (lock) {
            if ((request.live != null && request.generation != currentGeneration)
                    || proxy != current || generation != currentGeneration || shanghaiSuspended) {
                return InstrumentProxyContract.operationResult(Collections.emptyList(),
                        "", true, "stale_live_light_generation");
            }
            int groups = request.live == null ? manualLightGroups
                    : request.live.length == 9 ? Dispatches.CRUISE : Dispatches.MANEUVER;
            previous = lightDispatches.begin(groups, currentGeneration);
        }
        Bundle result = request.live == null ? current.sendHudCheckTrafficLight(currentGeneration, request.sampleIndex)
                : request.live.length == 9 ? current.sendLiveCruiseLights(currentGeneration, request.live)
                : current.sendLiveManeuverLight(currentGeneration,
                        request.live[0], request.live[1], request.live[2]);
        if (result != null && !result.containsKey(InstrumentProxyContract.KEY_PENDING_LIGHT_GROUPS)
                && InstrumentProxyContract.operations(result).isEmpty()) {
            synchronized (lock) {
                if (generation == currentGeneration && !shanghaiSuspended)
                    lightDispatches.record(currentGeneration, previous);
            }
        } else {
            recordLightResult(currentGeneration, result, 0);
        }
        return result;
    }

    private void failPendingTrafficLight(String reason) {
        PendingTrafficLight failed;
        synchronized (callLock) {
            failed = pendingTrafficLight;
            pendingTrafficLight = null;
            trafficLightScheduled = false;
        }
        if (failed != null) deliver(failed.callback, Result.unavailable(reason));
    }

    /** Clears Instrument guidance and fences the next normal frame behind that clear. */
    void sendTerminalGuidanceClear(int compatibilityProfile, ResultCallback callback) {
        sendTerminalGuidanceClear(compatibilityProfile, true, callback);
    }

    void sendTerminalGuidanceClear(int compatibilityProfile,
            boolean includeNavigationFields, ResultCallback callback) {
        enqueueTerminalGuidanceClear(compatibilityProfile, includeNavigationFields,
                false, callback);
    }

    void sendClusterDebugTerminalGuidanceClear(ResultCallback callback) {
        enqueueTerminalGuidanceClear(ManeuverCompatibilityProfile.AMAP,
                true, true, callback);
    }

    private void enqueueTerminalGuidanceClear(int compatibilityProfile,
            boolean includeNavigationFields, boolean clusterDebug,
            ResultCallback callback) {
        if (!clusterDebug
                && !InstrumentProxyContract.validCompatibilityProfile(compatibilityProfile)) {
            deliver(callback, Result.unavailable("invalid guidance profile"));
            return;
        }
        PendingGuidance superseded;
        PendingGuidance deferredSuperseded = null;
        PendingTerminalGuidanceClear deferredTerminalSuperseded = null;
        ExecutorService executor = null;
        long barrierToken = 0L;
        long expectedEpoch = 0L;
        long outputGeneration = 0L;
        synchronized (callLock) {
            superseded = pendingGuidance;
            pendingGuidance = null;
            guidanceScheduled = false;
            if (guidanceBarrierActive) {
                // A second terminal is still the final frame.  Drop the frame
                // deferred behind the first clear instead of replaying it after
                // the joined terminal callbacks complete.
                // Keep the first clear's profile: it describes the output being retired.
                if (deferredGuidance != null) {
                    deferredSuperseded = deferredGuidance;
                    deferredGuidance = null;
                }
                if (terminalClearClusterDebug == clusterDebug
                        && terminalClearIncludeNavigationFields == includeNavigationFields
                        && terminalClearProfile == compatibilityProfile
                        && terminalClearOutputGeneration == navigationOutputGeneration) {
                    if (callback != null) terminalClearCallbacks.add(callback);
                } else {
                    if (deferredTerminalClear != null
                            && deferredTerminalClear.matches(compatibilityProfile,
                                    includeNavigationFields, clusterDebug,
                                    navigationOutputGeneration)) {
                        deferredTerminalClear.addCallback(callback);
                    } else {
                        deferredTerminalSuperseded = deferredTerminalClear;
                        deferredTerminalClear = new PendingTerminalGuidanceClear(
                                compatibilityProfile, includeNavigationFields,
                                clusterDebug, navigationOutputGeneration, callback);
                    }
                }
            } else {
                guidanceBarrierActive = true;
                terminalClearInFlight = false;
                terminalClearProfile = compatibilityProfile;
                terminalClearIncludeNavigationFields = includeNavigationFields;
                terminalClearClusterDebug = clusterDebug;
                terminalClearOutputGeneration = navigationOutputGeneration;
                barrierToken = ++guidanceBarrierToken;
                expectedEpoch = callEpoch;
                outputGeneration = navigationOutputGeneration;
                terminalClearCallbacks.clear();
                if (callback != null) terminalClearCallbacks.add(callback);
                executor = calls;
            }
        }
        if (superseded != null) {
            deliver(superseded.callback,
                    Result.unavailable("superseded by terminal clear"));
        }
        if (deferredSuperseded != null) {
            deliver(deferredSuperseded.callback,
                    Result.unavailable("superseded by duplicate terminal clear"));
        }
        if (deferredTerminalSuperseded != null) {
            deferredTerminalSuperseded.deliver(Result.unavailable(
                    "superseded by a different terminal clear policy"));
        }
        if (executor == null) return;
        final long requestToken = barrierToken;
        final long requestEpoch = expectedEpoch;
        final long requestOutputGeneration = outputGeneration;
        if (!enqueueCall(executor,
                () -> executeTerminalGuidanceClear(requestToken, requestEpoch,
                        requestOutputGeneration))) {
            finishTerminalGuidanceClear(requestToken,
                    Result.unavailable("proxy call worker unavailable"));
        }
    }

    private void executeTerminalGuidanceClear(long requestToken, long requestEpoch,
            long outputGeneration) {
        int outgoingProfile;
        boolean includeNavigationFields;
        boolean clusterDebug;
        synchronized (callLock) {
            if (!guidanceBarrierActive || requestToken != guidanceBarrierToken
                    || requestEpoch != callEpoch) {
                return;
            }
            includeNavigationFields = terminalClearIncludeNavigationFields;
            clusterDebug = terminalClearClusterDebug;
            terminalClearInFlight = true;
            outgoingProfile = terminalClearProfile;
        }
        executeCall(clusterDebug ? "terminal_clusterdebug_guidance_clear"
                        : "terminal_guidance_clear",
                result -> finishTerminalGuidanceClear(requestToken, result),
                (current, currentGeneration) -> isNavigationOutputGenerationCurrent(
                        outputGeneration)
                        ? clusterDebug
                                ? current.sendClusterDebugGuidance(currentGeneration,
                                        0, -1, "")
                                : current.sendGuidance(currentGeneration, outgoingProfile,
                                0, -1, "", new int[0], new int[0],
                                includeNavigationFields)
                        : staleNavigationOutputResult());
    }

    private void finishTerminalGuidanceClear(long requestToken, Result result) {
        List<ResultCallback> callbacks;
        ExecutorService executor = null;
        PendingGuidance deferred;
        PendingTerminalGuidanceClear nextTerminal;
        long nextBarrierToken = 0L;
        long nextOutputGeneration = 0L;
        long nextEpoch = 0L;
        synchronized (callLock) {
            if (!guidanceBarrierActive || requestToken != guidanceBarrierToken) return;
            terminalClearInFlight = false;
            callbacks = new ArrayList<>(terminalClearCallbacks);
            terminalClearCallbacks.clear();
            nextTerminal = deferredTerminalClear;
            deferredTerminalClear = null;
            if (nextTerminal != null) {
                guidanceBarrierActive = true;
                terminalClearProfile = nextTerminal.compatibilityProfile;
                terminalClearIncludeNavigationFields = nextTerminal.includeNavigationFields;
                terminalClearClusterDebug = nextTerminal.clusterDebug;
                terminalClearOutputGeneration = nextTerminal.outputGeneration;
                terminalClearCallbacks.addAll(nextTerminal.callbacks);
                nextBarrierToken = ++guidanceBarrierToken;
                nextOutputGeneration = nextTerminal.outputGeneration;
                nextEpoch = callEpoch;
                executor = calls;
                deferred = null;
            } else {
                guidanceBarrierActive = false;
                terminalClearProfile = ManeuverCompatibilityProfile.AMAP;
                terminalClearIncludeNavigationFields = true;
                terminalClearClusterDebug = false;
                terminalClearOutputGeneration = navigationOutputGeneration;
                deferred = deferredGuidance;
                deferredGuidance = null;
                if (deferred != null) {
                    pendingGuidance = deferred;
                    guidanceScheduled = true;
                    executor = calls;
                }
            }
        }
        if (nextTerminal != null) {
            long nextRequestToken = nextBarrierToken;
            long requestEpoch = nextEpoch;
            long requestOutputGeneration = nextOutputGeneration;
            if (!enqueueCall(executor, () -> executeTerminalGuidanceClear(
                    nextRequestToken, requestEpoch, requestOutputGeneration))) {
                finishTerminalGuidanceClear(nextRequestToken,
                        Result.unavailable("proxy call worker unavailable"));
            }
        } else if (deferred != null && !enqueueCall(executor, this::drainGuidance)) {
            failPendingGuidance("proxy call worker unavailable");
        }
        for (ResultCallback terminalCallback : callbacks) {
            deliver(terminalCallback, result);
        }
    }

    private void failPendingGuidance(String reason) {
        PendingGuidance failed;
        synchronized (callLock) {
            failed = pendingGuidance;
            pendingGuidance = null;
            guidanceScheduled = false;
        }
        if (failed != null) deliver(failed.callback, Result.unavailable(reason));
    }

    private void drainGuidance() {
        PendingGuidance request;
        synchronized (callLock) {
            request = pendingGuidance;
            pendingGuidance = null;
            guidanceScheduled = false;
        }
        if (request == null) return;
        executeCall(request.clusterDebug ? "clusterdebug_guidance" : "guidance",
                request.callback,
                (current, currentGeneration) -> isNavigationOutputGenerationCurrent(
                        request.outputGeneration)
                        ? request.clusterDebug
                                ? current.sendClusterDebugGuidance(currentGeneration,
                                        request.icon, request.distanceMeters, request.road)
                                : current.sendGuidance(currentGeneration,
                                request.compatibilityProfile, request.icon,
                                request.distanceMeters, request.road,
                                request.laneDirections, request.laneRecommendations,
                                request.includeNavigationFields)
                        : staleNavigationOutputResult());
    }

    private void submitCall(String operation, ResultCallback callback, RemoteCall remoteCall) {
        ExecutorService executor;
        synchronized (callLock) {
            executor = calls;
        }
        Runnable task = () -> executeCall(operation, callback, remoteCall);
        if (!enqueueCall(executor, task)) {
            deliver(callback, Result.unavailable("proxy call worker unavailable"));
        }
    }

    private boolean enqueueCall(ExecutorService preferred, Runnable task) {
        ExecutorService candidate = preferred;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                candidate.execute(task);
                return true;
            } catch (RejectedExecutionException ignored) {
                synchronized (callLock) {
                    candidate = calls;
                }
            }
        }
        return false;
    }

    private void executeCall(
            String operation, ResultCallback callback, RemoteCall remoteCall) {
        // Reading power is independent of navigation output ownership, including Shanghai.
        if ("vehicle_power".equals(operation)) {
            executeAllowedCall(operation, callback, remoteCall);
            return;
        }
        if (!ShanghaiOutputGate.enterWrite()) {
            deliver(callback, Result.unavailable("stock Shanghai test owns navigation output"));
            return;
        }
        try { executeAllowedCall(operation, callback, remoteCall); }
        finally { ShanghaiOutputGate.leaveWrite(); }
    }

    void readVehiclePower(ResultCallback callback) {
        boolean ready;
        synchronized (lock) { ready = state == State.READY && proxyBinder != null && proxyBinder.isBinderAlive(); }
        if (!ready) {
            ensureStarted("vehicle-power");
            deliver(callback, Result.unavailable("vehicle power helper not ready"));
            return;
        }
        synchronized (callLock) {
            if (vehiclePowerCallback != null) {
                deliver(callback, Result.unavailable("vehicle power read already pending"));
                return;
            }
            vehiclePowerCallback = callback;
        }
        submitCall("vehicle_power", result -> {
            synchronized (callLock) {
                if (vehiclePowerCallback != callback) return;
                vehiclePowerCallback = null;
            }
            deliver(callback, result);
        }, (remote, requestGeneration) -> {
            synchronized (callLock) {
                if (vehiclePowerCallback != callback) {
                    return InstrumentProxyContract.operationResult(Collections.emptyList(),
                            "vehicle power read cancelled before dispatch");
                }
            }
            return remote.readVehiclePower(requestGeneration);
        });
    }

    void nativeSpeedOperation(int operation, int value, BooleanSupplier current,
            Consumer<NativeSpeedLimitEngine.Result> callback) {
        if (!NativeSpeedLimitEngine.validOperation(operation, value)) {
            throw new IllegalArgumentException("invalid native speed operation");
        }
        boolean ready;
        synchronized (lock) { ready = state == State.READY && proxyBinder != null && proxyBinder.isBinderAlive(); }
        if (!ready) ensureStarted("native-speed");
        submitCall("native_speed:" + operation, result -> {
            NativeSpeedLimitEngine.Result nativeResult = result.nativeSpeed;
            long now = SystemClock.elapsedRealtime();
            callback.accept(nativeResult != null ? nativeResult
                    : new NativeSpeedLimitEngine.Result(false, 0, now, now, result.error));
        }, (remote, requestGeneration) -> {
            if (!current.getAsBoolean()) {
                return InstrumentProxyContract.operationResult(Collections.emptyList(), "cancelled before dispatch");
            }
            // A late-initializing Setting/ADAS API may recover during the same helper session.
            return remote.nativeSpeedOperation(requestGeneration, operation, value);
        });
    }

    // Called on the dashboard worker; uses the existing authenticated helper and call queue.
    Result setNaviautoLayout(int operation, BooleanSupplier current) throws InterruptedException {
        if (operation != 1 && operation != 2 && operation != 4) {
            return Result.unavailable("naviauto ordinary-meter operation unsupported: " + operation);
        }
        ensureStarted("naviauto-layout");
        long expectedGeneration;
        while (true) {
            if (!current.getAsBoolean()) return Result.unavailable("naviauto layout request cancelled");
            synchronized (lock) {
                long remaining = startupDeadlineAtMs - SystemClock.elapsedRealtime();
                if (state == State.STARTING && remaining > 0L) {
                    lock.wait(Math.min(remaining, 100L));
                    continue;
                }
                if (state != State.READY || proxy == null || proxyBinder == null
                        || !proxyBinder.isBinderAlive()) {
                    return Result.unavailable("naviauto layout helper unavailable: " + state + " stage=" + startStage);
                }
                expectedGeneration = generation;
                break;
            }
        }
        long deadline = SystemClock.elapsedRealtime() + NaviautoLayout.TIMEOUT_MS;
        long responseDeadline = deadline + NaviautoLayout.RESPONSE_TIMEOUT_MS - NaviautoLayout.TIMEOUT_MS;
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<Result> reply = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean waiting = new java.util.concurrent.atomic.AtomicBoolean(true);
        try {
            submitCall("naviauto_layout", result -> { reply.set(result); done.countDown(); },
                    (remote, requestGeneration) -> {
                        if (!waiting.get() || requestGeneration != expectedGeneration
                                || !current.getAsBoolean() || SystemClock.elapsedRealtime() >= deadline) {
                            return InstrumentProxyContract.operationResult(Collections.emptyList(),
                                    "naviauto layout cancelled before dispatch");
                        }
                        return remote.setNaviautoLayout(requestGeneration, operation, deadline);
                    });
            long remaining = responseDeadline - SystemClock.elapsedRealtime();
            if (remaining <= 0L || !done.await(remaining, TimeUnit.MILLISECONDS)) {
                return Result.unavailable("naviauto layout outcome unconfirmed after "
                        + NaviautoLayout.RESPONSE_TIMEOUT_MS + "ms");
            }
            return reply.get();
        } finally { waiting.set(false); }
    }

    private void executeAllowedCall(
            String operation, ResultCallback callback, RemoteCall remoteCall) {
        IInstrumentNavigationProxy current;
        IBinder currentBinder;
        long currentGeneration;
        boolean outputReady;
        synchronized (lock) {
            if (shanghaiSuspended && !"vehicle_power".equals(operation)) {
                deliver(callback, Result.unavailable(
                        "stock Shanghai test owns navigation output"));
                return;
            }
            current = proxy;
            currentBinder = proxyBinder;
            currentGeneration = generation;
            if (isClusterDebugOperation(operation)) {
                outputReady = clusterDebugOutputReady;
            } else if (isLiveTrafficLightOperation(operation)) {
                outputReady = state == State.READY && clusterDebugOutputReady
                        && ("traffic_light_clear:live-maneuver".equals(operation)
                            ? trafficLightCapable || cruiseLightCapable
                            : "traffic_light:live-cruise".equals(operation)
                                ? cruiseLightCapable : trafficLightCapable);
            } else if (isTrafficLightOperation(operation)) {
                outputReady = state == State.READY && clusterDebugOutputReady; // Independent of Instrument FID/SDK.
            } else {
                outputReady = navigationOutputReady || operation.startsWith("native_speed:")
                        || (("vehicle_power".equals(operation) || "naviauto_layout".equals(operation))
                            && state == State.READY);
            }
        }
        if (!outputReady) {
            deliver(callback, Result.unavailable(isClusterDebugOperation(operation)
                    ? "ClusterDebug shell output unavailable"
                    : isTrafficLightOperation(operation)
                    ? "traffic-light output capability unavailable"
                    : "navigation output capability unavailable"));
            return;
        }
        if (current == null || currentBinder == null) {
            deliver(callback, Result.unavailable("proxy unavailable"));
            return;
        }
        long operationId = operationCounter.incrementAndGet();
        long epoch;
        synchronized (callLock) {
            epoch = callEpoch;
            activeOperationId = operationId;
            activeOperationGeneration = currentGeneration;
            activeOperationCallback = callback;
            activeOperationTerminal = "terminal_guidance_clear".equals(operation)
                    || "terminal_clusterdebug_guidance_clear".equals(operation)
                    || operation.startsWith("traffic_light_clear:");
        }
        worker.schedule(
                () -> handleCallTimeout(operationId, currentGeneration,
                        currentBinder, epoch, operation),
                "naviauto_layout".equals(operation) ? NaviautoLayout.WATCHDOG_TIMEOUT_MS : CALL_TIMEOUT_MS,
                TimeUnit.MILLISECONDS);
        Result result;
        try {
            result = Result.from(remoteCall.invoke(current, currentGeneration));
        } catch (RemoteException | RuntimeException error) {
            result = Result.unavailable(operation.startsWith("navigation_status")
                    || "naviauto_layout".equals(operation)
                    ? FailureDiagnostics.format(error, operation, "IPC")
                    : "vehicle_power".equals(operation)
                    ? "vehicle_power IPC: " + Log.getStackTraceString(error)
                    : isClusterDebugOperation(operation)
                            ? describeClusterDebugFailure(operation, error)
                    : isTrafficLightOperation(operation)
                            ? FailureDiagnostics.format(error, "traffic-light", operation) : describe(error));
            handleCallFailure(currentGeneration, currentBinder, error);
        }
        boolean currentResult;
        synchronized (callLock) {
            currentResult = callEpoch == epoch && activeOperationId == operationId;
            if (currentResult) {
                activeOperationId = 0L;
                activeOperationGeneration = 0L;
                activeOperationCallback = null;
                activeOperationTerminal = false;
            }
        }
        logTrafficLightResult(operation, result);
        if (currentResult) deliver(callback, result);
    }

    private void logTrafficLightResult(String operation, Result result) {
        if (operation == null || !operation.startsWith("traffic_light")) return;
        StringBuilder detail = new StringBuilder("traffic_light_result operation=")
                .append(safe(operation)).append(" available=")
                .append(result != null && result.available).append(" error=")
                .append(result == null ? "no result" : safe(result.error));
        if (result != null) {
            detail.append(" operations=");
            for (InstrumentProxyContract.Operation item : result.operations) {
                detail.append(item.name).append(':').append(item.result);
                if (!item.error.isEmpty()) detail.append('(').append(item.error).append(')');
                detail.append(',');
            }
        }
        // The publisher emits change-only HUD-check summaries to normal events.log.
        Log.i(TAG, detail.toString());
    }

    private void handleCallTimeout(
            long operationId, long requestGeneration, IBinder requestBinder,
            long epoch, String operation) {
        synchronized (callLock) {
            if (callEpoch != epoch || activeOperationId != operationId
                    || activeOperationGeneration != requestGeneration) {
                return;
            }
        }
        log("call timeout generation=" + requestGeneration
                + " operation=" + safe(operation));
        handleBinderDeath(requestGeneration, requestBinder);
    }

    private void schedulePingLocked(
            IInstrumentNavigationProxy current, long requestGeneration) {
        if (current == null || pingInFlight) return;
        IBinder requestBinder = current.asBinder();
        pingInFlight = true;
        long token = ++pingToken;
        worker.execute(() -> {
            try {
                current.ping(requestGeneration, token);
            } catch (RemoteException | RuntimeException error) {
                completePing(token, requestGeneration, requestBinder, false);
            }
        });
        worker.schedule(() -> completePing(
                        token, requestGeneration, requestBinder, false),
                PING_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private void completePing(long token, long requestGeneration,
            IBinder requestBinder, boolean success) {
        synchronized (lock) {
            if (!pingInFlight || token != pingToken) return;
            pingInFlight = false;
            if (success) return;
        }
        log("ping failed generation=" + requestGeneration);
        handleBinderDeath(requestGeneration, requestBinder);
    }

    private void resetCallWorker(String reason) {
        ExecutorService previous;
        ResultCallback activeCallback;
        ResultCallback powerCallback;
        ResultCallback liveLightCallback;
        PendingGuidance pending;
        PendingGuidance deferred;
        PendingTrafficLight trafficPending;
        PendingTrafficLight trafficDeferred;
        List<ResultCallback> resetTerminalCallbacks = null;
        List<ResultCallback> resetTrafficLightCallbacks = null;
        List<NavigationOutputFence> navigationFences;
        boolean activeTerminal;
        boolean scheduleDeferred = false;
        ExecutorService deferredExecutor = null;
        synchronized (callLock) {
            previous = calls;
            callEpoch++;
            calls = newCallExecutor(callEpoch);
            navigationFences = new ArrayList<>(navigationOutputFences);
            for (NavigationOutputFence fence : navigationFences) {
                fence.callEpoch = callEpoch;
            }
            activeOperationId = 0L;
            activeOperationGeneration = 0L;
            activeCallback = activeOperationCallback;
            powerCallback = vehiclePowerCallback;
            vehiclePowerCallback = null;
            activeTerminal = activeOperationTerminal && activeCallback != null;
            activeOperationCallback = null;
            activeOperationTerminal = false;
            pending = pendingGuidance;
            pendingGuidance = null;
            guidanceScheduled = false;
            if (guidanceBarrierActive) {
                resetTerminalCallbacks = new ArrayList<>(terminalClearCallbacks);
                terminalClearCallbacks.clear();
                guidanceBarrierActive = false;
                terminalClearInFlight = false;
                terminalClearProfile = ManeuverCompatibilityProfile.AMAP;
                terminalClearIncludeNavigationFields = true;
                terminalClearClusterDebug = false;
                terminalClearOutputGeneration = navigationOutputGeneration;
                guidanceBarrierToken++;
                deferred = deferredGuidance;
                deferredGuidance = null;
                if (deferred != null) {
                    pendingGuidance = deferred;
                    guidanceScheduled = true;
                    deferredExecutor = calls;
                    scheduleDeferred = true;
                }
            } else {
                deferred = null;
            }
            if (deferredTerminalClear != null) {
                if (resetTerminalCallbacks == null) resetTerminalCallbacks = new ArrayList<>();
                resetTerminalCallbacks.addAll(deferredTerminalClear.callbacks);
                deferredTerminalClear = null;
            }
            trafficPending = pendingTrafficLight;
            pendingTrafficLight = null;
            trafficLightScheduled = false;
            liveLightClearPending = false;
            liveLightCallback = liveLightClearCallback;
            liveLightClearCallback = null;
            if (trafficLightBarrierActive) {
                resetTrafficLightCallbacks = new ArrayList<>(trafficLightClearCallbacks);
                trafficLightClearCallbacks.clear();
                trafficLightBarrierActive = false;
                trafficLightBarrierToken++;
                trafficDeferred = deferredTrafficLight;
                deferredTrafficLight = null;
            } else {
                trafficDeferred = null;
            }
        }
        previous.shutdownNow();
        // Generic queued work is discarded by shutdownNow even before it becomes active.
        if (powerCallback != null) {
            deliver(powerCallback, Result.unavailable("vehicle power read cancelled: " + safe(reason)));
        }
        if (liveLightCallback != null) {
            deliver(liveLightCallback, Result.unavailable("live traffic-light clear cancelled: " + safe(reason)));
        }
        if (activeCallback != null && !activeTerminal) {
            deliver(activeCallback, Result.unavailable("proxy reset: " + safe(reason)));
        }
        if (pending != null) {
            deliver(pending.callback, Result.unavailable("proxy reset: " + safe(reason)));
        }
        if (resetTerminalCallbacks != null) {
            Result reset = Result.unavailable("proxy reset: " + safe(reason));
            for (ResultCallback terminalCallback : resetTerminalCallbacks) {
                deliver(terminalCallback, reset);
            }
        }
        if (trafficPending != null) {
            deliver(trafficPending.callback, Result.unavailable(
                    "proxy reset: " + safe(reason)));
        }
        if (trafficDeferred != null) {
            deliver(trafficDeferred.callback, Result.unavailable(
                    "proxy reset: " + safe(reason)));
        }
        if (resetTrafficLightCallbacks != null) {
            Result reset = Result.unavailable("proxy reset: " + safe(reason));
            for (ResultCallback clearCallback : resetTrafficLightCallbacks) {
                deliver(clearCallback, reset);
            }
        }
        if (scheduleDeferred && !enqueueCall(deferredExecutor, this::drainGuidance)) {
            failPendingGuidance("proxy call worker unavailable");
        }
        for (NavigationOutputFence fence : navigationFences) {
            enqueueNavigationOutputFence(fence);
        }
    }

    private static ExecutorService newCallExecutor(long epoch) {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "BydHudInstrumentCall-" + epoch);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void deliver(ResultCallback callback, Result result) {
        if (callback != null) callback.onResult(result);
    }

    void acceptHandoff(long requestGeneration, String requestNonce, IBinder binder) {
        if (binder == null) return;
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || requestGeneration != generation
                    || !nonce.equals(requestNonce)) {
                log("handoff rejected generation=" + requestGeneration);
                return;
            }
            log("startup stage=handoff-received generation=" + requestGeneration);
        }
        worker.execute(() -> beginConnect(requestGeneration, requestNonce, binder));
    }

    void shutdown(String reason) {
        IInstrumentNavigationProxy current;
        long currentGeneration;
        synchronized (lock) {
            runtimeActive = false;
            outputRetry.setActive(false);
            current = proxy;
            currentGeneration = generation;
            clearProxyLocked();
            state = State.IDLE;
            generation = generationCounter.incrementAndGet();
            nonce = "";
            launchToken = "";
            nextRetryAtMs = 0L;
            rapidFailureCount = 0;
            capabilityMode = CapabilityMode.NONE;
            navigationOutputReady = false;
            startStage = "shutdown";
            // Queue cleanup before a later lifecycle request can queue its launch.
            if (current != null) shutdownCandidate(current, currentGeneration);
            worker.execute(() -> cleanupHelper("shutdown"));
            unregisterHandoffReceiver();
            lock.notifyAll();
        }
        resetCallWorker("shutdown");
        log("shutdown reason=" + safe(reason));
    }

    private void launch(long requestGeneration, String requestNonce,
            String requestLaunchToken, InstrumentProxyStop stop) {
        long deadline;
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || generation != requestGeneration || !nonce.equals(requestNonce)
                    || !launchToken.equals(requestLaunchToken)) {
                return;
            }
            deadline = startupDeadlineAtMs;
        }
        if (SystemClock.elapsedRealtime() >= deadline) {
            handleStartTimeout(requestGeneration);
            return;
        }
        // A post-dispatch continuation still owns the original cleanup. Retain its phase
        // even when RSA was cancelled so failStart cannot schedule a second stop.
        if (!stop.awaitingReadback() && !observeStartStage(requestGeneration, "authorization-started")) return;
        if (!LocalAdbBridge.isCurrentKeyKnownAuthorized(context)) {
            failStart(requestGeneration, "rsa key not authorized", false);
            return;
        }
        if (!stop.awaitingReadback() && !observeStartStage(requestGeneration, "authorization-ok")) return;
        try {
            int appUid = context.getApplicationInfo().uid;
            if (!observeStartStage(requestGeneration, "cleanup-started")) return;
            if (!InstrumentProxyStore.legacyMigrationComplete(context, appUid)) {
                if (!migrateLegacyHelperOnce(appUid, requestGeneration, stop, deadline)) return;
                stop = new InstrumentProxyStop();
            }
            InstrumentProxyStore.Identity staleIdentity = helperIdentitySnapshot();
            LocalAdbBridge.ShellResult cleanup =
                    LocalAdbBridge.stopInstrumentProxy(context, staleIdentity, stop, deadline);
            if (deferLaunch(requestGeneration, cleanup, stop)) return;
            if (!cleanup.success()) {
                failStart(requestGeneration,
                        "stale cleanup " + cleanup.shortDetail(), false);
                return;
            }
            if (!clearHelperIdentity(staleIdentity)) {
                failStart(requestGeneration,
                        "stale identity clear persistence failed", false);
                return;
            }
            if (!observeStartStage(requestGeneration, "cleanup-complete")) return;

            InstrumentProxyStore.Identity pending = InstrumentProxyStore.Identity.pending(
                    appUid, requestGeneration, requestNonce,
                    requestLaunchToken, BuildConfig.VERSION_CODE);
            if (!setHelperIdentity(pending)) {
                failStart(requestGeneration, "pending identity persistence failed", false);
                return;
            }
            if (!observeStartStage(requestGeneration, "launch-started")) return;
            LocalAdbBridge.ShellResult result;
            try {
                result = LocalAdbBridge.launchInstrumentProxy(
                        context,
                        context.getApplicationInfo().sourceDir,
                        requestGeneration,
                        requestNonce,
                        appUid,
                        requestLaunchToken,
                        BuildConfig.VERSION_CODE);
            } catch (IOException error) {
                // The child may already have handed off its Binder. Only the authenticated
                // connect result can establish readiness; preserve the pending identity.
                if (observeStartStage(requestGeneration, "launch-transport-uncertain")) {
                    log("launch transport uncertain generation=" + requestGeneration
                            + " error=" + FailureDiagnostics.format(
                                    error, "shell-runtime-start", "launch-transport")
                            + " replay=false awaiting=authenticated-handoff timeoutMs="
                            + START_TIMEOUT_MS);
                }
                return;
            }
            if (result.deferred()) {
                deferLaunch(requestGeneration, result, new InstrumentProxyStop());
                return;
            }
            if (!result.success()) {
                failStart(requestGeneration,
                        "launch exit=" + result.exitCode, result.exitCode != 126);
                return;
            }
            int launchedPid = LocalAdbBridge.instrumentProxyPid(result);
            if (launchedPid <= 0 || !setHelperIdentity(pending.withPid(launchedPid))) {
                failStart(requestGeneration, "launch pid persistence failed", true);
            } else {
                observeStartStage(requestGeneration, "launch-complete");
                log("launch confirmed generation=" + requestGeneration + " pid=" + launchedPid
                        + " exit=" + result.exitCode);
            }
        } catch (IOException | RuntimeException error) {
            failStart(requestGeneration, FailureDiagnostics.format(
                    error, "shell-runtime-start", "launch"), true);
        }
    }

    // Keep the original generation and startup deadline. launch rechecks both ownership and demand.
    private boolean deferLaunch(long requestGeneration, LocalAdbBridge.ShellResult result,
            InstrumentProxyStop stop) {
        if (!result.deferred()) return false;
        synchronized (lock) {
            if (generation != requestGeneration || state != State.STARTING) return true;
            String requestNonce = nonce;
            String requestToken = launchToken;
            log("startup deferred generation=" + generation + " stage=" + startStage);
            LocalAdbBridge.afterForegroundAuthorization(this, () ->
                    worker.execute(() -> launch(requestGeneration, requestNonce, requestToken, stop)));
        }
        return true;
    }

    private boolean observeStartStage(long requestGeneration, String stage) {
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || generation != requestGeneration) {
                return false;
            }
            startStage = stage;
            log("startup stage=" + stage + " generation=" + requestGeneration);
            return true;
        }
    }

    private boolean migrateLegacyHelperOnce(int appUid, long requestGeneration,
            InstrumentProxyStop stop, long deadline)
            throws IOException {
        LocalAdbBridge.ShellResult result =
                LocalAdbBridge.stopLegacyInstrumentProxy(context, appUid, stop, deadline);
        if (deferLaunch(requestGeneration, result, stop)) return false;
        if (!result.success()) {
            failStart(requestGeneration,
                    "legacy cleanup " + result.shortDetail(), false);
            return false;
        }
        if (!InstrumentProxyStore.markLegacyMigrationComplete(context, appUid)) {
            failStart(requestGeneration, "legacy migration persistence failed", false);
            return false;
        }
        log("legacy helper migration complete uid=" + appUid);
        return true;
    }

    private void beginConnect(long requestGeneration, String requestNonce, IBinder binder) {
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || requestGeneration != generation || !nonce.equals(requestNonce)) {
                return;
            }
        }
        if (!observeStartStage(requestGeneration, "handoff-accepted")) return;
        IInstrumentNavigationProxy candidate =
                IInstrumentNavigationProxy.Stub.asInterface(binder);
        try {
            binder.linkToDeath(() -> worker.execute(
                    () -> handleBinderDeath(requestGeneration, binder)), 0);
        } catch (RemoteException | RuntimeException error) {
            failStart(requestGeneration, FailureDiagnostics.format(
                    error, "shell-runtime-start", "link-to-death"), true);
            return;
        }
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || requestGeneration != generation || !nonce.equals(requestNonce)) {
                shutdownCandidate(candidate, requestGeneration);
                return;
            }
            connectingProxy = candidate;
            connectingBinder = binder;
        }
        try {
            if (!observeStartStage(requestGeneration, "connect-requested")) return;
            candidate.connect(requestGeneration, requestNonce, client);
        } catch (RemoteException | RuntimeException error) {
            failStart(requestGeneration, FailureDiagnostics.format(
                    error, "shell-runtime-start", "connect"), true);
        }
    }

    private void completeConnect(long requestGeneration, Bundle result) {
        IInstrumentNavigationProxy candidate;
        IBinder binder;
        String requestNonce;
        String requestLaunchToken;
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || requestGeneration != generation) {
                return;
            }
            candidate = connectingProxy;
            binder = connectingBinder;
            requestNonce = nonce;
            requestLaunchToken = launchToken;
        }
        if (!observeStartStage(requestGeneration, "connect-received")) return;
        InstrumentProxyStore.Identity pendingIdentity = helperIdentitySnapshot();
        boolean expectedIdentity = InstrumentProxyContract.hasExpectedConnectionIdentity(
                result, requestGeneration, requestNonce, SHELL_UID,
                BuildConfig.VERSION_CODE, requestLaunchToken)
                && pendingIdentity.isValid()
                && pendingIdentity.uid == context.getApplicationInfo().uid
                && pendingIdentity.generation == requestGeneration
                && pendingIdentity.nonce.equals(requestNonce)
                && pendingIdentity.token.equals(requestLaunchToken);
        if (pendingIdentity.pid > 0
                && pendingIdentity.pid != InstrumentProxyContract.proxyPid(result)) {
            expectedIdentity = false;
        }
        if (pendingIdentity.startTimeTicks > 0
                && pendingIdentity.startTimeTicks != InstrumentProxyContract.proxyStartTimeTicks(result)) {
            expectedIdentity = false;
        }
        if (candidate == null || binder == null || !expectedIdentity) {
            if (candidate != null) shutdownCandidate(candidate, requestGeneration);
            failStart(requestGeneration,
                    "handoff " + InstrumentProxyContract.error(result)
                            + " identityPid=" + InstrumentProxyContract.proxyPid(result)
                            + " identityUid=" + InstrumentProxyContract.proxyUid(result), true);
            return;
        }
        int supportedGroups = result.getInt(InstrumentProxyContract.KEY_MANUAL_LIGHT_GROUPS, -1);
        if (InstrumentProxyContract.isReady(result) && (supportedGroups & ~Dispatches.MANUAL) != 0) {
            // A surviving helper from a same-version install cannot report its outstanding groups.
            shutdownCandidate(candidate, requestGeneration);
            failStart(requestGeneration, "missing or invalid traffic-light cleanup capabilities", true);
            return;
        }
        InstrumentProxyStore.Identity connectedIdentity = pendingIdentity.connected(
                InstrumentProxyContract.proxyPid(result),
                InstrumentProxyContract.proxyStartTimeTicks(result));
        if (!setHelperIdentity(connectedIdentity)) {
            shutdownCandidate(candidate, requestGeneration);
            failStart(requestGeneration, "connected identity persistence failed", false);
            return;
        }
        CapabilityMode connectedMode = capabilityMode(
                InstrumentProxyContract.hasCapability(
                        result, InstrumentProxyContract.CAP_DIRECT_FID),
                InstrumentProxyContract.hasCapability(
                        result, InstrumentProxyContract.CAP_INSTRUMENT_SDK));
        boolean connectedTrafficLight = InstrumentProxyContract.hasCapability(
                result, InstrumentProxyContract.CAP_TRAFFIC_LIGHT);
        boolean connectedNavigationOutput =
                InstrumentProxyContract.hasUsableNavigationCapability(result);
        if (!InstrumentProxyContract.isReady(result)
                || !InstrumentProxyContract.hasUsableCapability(result)) {
            shutdownCandidate(candidate, requestGeneration);
            synchronized (lock) {
                if (generation != requestGeneration || state != State.STARTING) return;
                clearProxyLocked();
                state = State.BLOCKED;
                outputRetry.cancel();
                capabilityMode = CapabilityMode.NONE;
                navigationOutputReady = false;
                clusterDebugOutputReady = false;
                nextRetryAtMs = Long.MAX_VALUE;
                unregisterHandoffReceiver();
                worker.execute(() -> cleanupHelper("capability-blocked"));
                lock.notifyAll();
            }
            log("capability circuit open generation=" + requestGeneration
                    + " capabilities=" + InstrumentProxyContract.capabilities(result)
                    + " error=" + InstrumentProxyContract.error(result));
            return;
        }
        try {
            candidate.setRecoveryEnabled(requestGeneration, ShellRuntimeSession.mayRestore(context));
        } catch (RemoteException error) {
            failStart(requestGeneration, "recovery handshake failed", true);
            return;
        }
        synchronized (lock) {
            if (shanghaiSuspended || !runtimeActive || state != State.STARTING
                    || requestGeneration != generation) {
                shutdownCandidate(candidate, requestGeneration);
                return;
            }
            proxy = candidate;
            proxyBinder = binder;
            connectingProxy = null;
            connectingBinder = null;
            state = State.READY;
            startStage = "ready";
            outputRetry.cancel();
            helperIdentity = connectedIdentity;
            capabilityMode = connectedMode;
            navigationOutputReady = false;
            clusterDebugOutputReady = false;
            trafficLightCapable = connectedTrafficLight;
            manualLightGroups = supportedGroups;
            cruiseLightCapable = InstrumentProxyContract.hasCapability(result,
                    InstrumentProxyContract.CAP_CRUISE_LIGHT);
            nativeSpeedCapable = InstrumentProxyContract.hasCapability(result,
                    InstrumentProxyContract.CAP_NATIVE_SPEED);
            directFidCapable = InstrumentProxyContract.hasCapability(result,
                    InstrumentProxyContract.CAP_DIRECT_FID);
            connectedAtMs = SystemClock.elapsedRealtime();
            nextRetryAtMs = 0L;
            // Preserve the failure streak: a handshaken helper may still die before stability.
            unregisterHandoffReceiver();
            lock.notifyAll();
        }
        log("ready generation=" + requestGeneration
                + " pid=" + connectedIdentity.pid
                + " uid=" + connectedIdentity.uid
                + " capabilities=" + connectedMode);
        // Do not hold the manager lock across Binder. Publish navigation readiness only after
        // the output resume succeeds and this generation is still the active connection.
        boolean shouldResume = !ShanghaiOutputGate.isSuspended()
                && !new ShanghaiMockGps(context).hasPendingRecovery();
        if (shouldResume) {
            try {
                Bundle resumed = runShanghaiTransition(
                        () -> candidate.resumeOutput(requestGeneration), "recover");
                String error = InstrumentProxyContract.error(resumed);
                if (!error.isEmpty()) throw new IOException(error);
            } catch (Exception error) {
                handleCallFailure(requestGeneration, binder, error);
                return;
            }
        }
        boolean outputReady = false;
        boolean clusterDebugReady = false;
        synchronized (lock) {
            if (shouldResume && proxy == candidate && proxyBinder == binder
                    && state == State.READY && generation == requestGeneration
                    && !shanghaiSuspended && binder.isBinderAlive()) {
                clusterDebugOutputReady = true;
                clusterDebugReady = true;
                if (connectedNavigationOutput) {
                    navigationOutputReady = true;
                    outputReady = true;
                }
                lock.notifyAll();
            }
        }
        worker.execute(() -> {
            clearStartupDiagnostic(connectedIdentity);
            NavigationLogStorage.reconcileShellWrites(context, 0L);
            if (ShellRuntimeSession.mayRestore(context)) NavigatorPatchWorkerClient.restore(context);
        });
        LogcatRecorder.recoverShellCapture(context);
        if (outputReady || clusterDebugReady) notifyReadyListeners();
        signalShellRecovery();
    }

    Bundle registerWork(String id, String type, java.io.File artifact, JSONObject request,
            android.os.ParcelFileDescriptor requestFile, int offset,
            android.os.ParcelFileDescriptor[] snapshots, boolean complete, int boot) throws IOException {
        boolean cleanupOnly = "shanghai".equals(type) && "cleanup".equals(request.optString("action"));
        if (!cleanupOnly && !ShellRuntimeSession.arm(context))
            throw new IOException("Shell runtime is not armed for this operation");
        IInstrumentNavigationProxy current = awaitShellProxy(
                cleanupOnly ? "owned-gps-cleanup" : "independent-work");
        long currentGeneration;
        synchronized (lock) { currentGeneration = generation; }
        android.os.ParcelFileDescriptor requestCopy = duplicate(requestFile);
        android.os.ParcelFileDescriptor[] snapshotCopies;
        try { snapshotCopies = duplicate(snapshots); }
        catch (IOException error) {
            closeDescriptor(requestCopy);
            throw error;
        }
        Runnable closeCopies = () -> {
            closeDescriptor(requestCopy);
            closeDescriptors(snapshotCopies);
        };
        return shellCall("register:" + operationId(id), shellBulk, SHELL_BULK_TIMEOUT_MS,
                "register-work", id, () -> {
                    try {
                        current.setRecoveryEnabled(currentGeneration,
                                ShellRuntimeSession.mayRestore(context));
                        return current.registerWork(currentGeneration, id, type,
                                artifact.getCanonicalPath(), boot, requestCopy, offset,
                                snapshotCopies, complete);
                    } finally { closeCopies.run(); }
                }, closeCopies);
    }

    Bundle workState(String id) throws IOException {
        IInstrumentNavigationProxy ready;
        long readyGeneration;
        synchronized (lock) {
            ready = state == State.READY && proxyBinder != null && proxyBinder.isBinderAlive() ? proxy : null;
            readyGeneration = generation;
            if (ready != null && !shanghaiSuspended) {
                if (HudPrefs.isUserShutdownActive(context)) {
                    runtimeActive = false;
                    outputRetry.setActive(false);
                } else {
                    runtimeActive = true;
                    schedulePingLocked(ready, readyGeneration);
                }
            }
        }
        if (ready == null) {
            ready = awaitShellProxy("independent-work-state");
            synchronized (lock) {
                if (ready != proxy || state != State.READY)
                    throw new IOException("Trusted shell runtime changed before work-state read");
                readyGeneration = generation;
            }
        }
        IInstrumentNavigationProxy current = ready;
        long currentGeneration = readyGeneration;
        return shellCall("state:" + operationId(id), shellReads, SHELL_READ_TIMEOUT_MS,
                "work-state", id, () -> current.workState(currentGeneration, id), null);
    }

    Bundle retireExportArtifacts(String request, boolean acquire) throws IOException {
        IInstrumentNavigationProxy current;
        if (acquire) {
            try { current = awaitShellProxy("export-retention"); }
            catch (IOException unavailable) { throw new IOException("cleanup_transport_unavailable", unavailable); }
        }
        else synchronized (lock) { current = state == State.READY ? proxy : null; }
        long currentGeneration;
        synchronized (lock) { currentGeneration = generation; }
        if (current == null) throw new IOException("cleanup_transport_unavailable");
        Bundle reply = shellCall("retire:" + requestKey(request), shellBulk,
                SHELL_BULK_TIMEOUT_MS, "retire-export-artifacts", "", () ->
                        current.retireExportArtifacts(currentGeneration, request), null);
        if (reply == null || reply.getInt("schema", 0) != 1)
            throw new IOException("cleanup_protocol_unavailable");
        return reply;
    }

    void completeWorkSign(String id, String requestId, boolean ok, String detail) throws IOException {
        IInstrumentNavigationProxy current = awaitShellProxy("independent-work-sign");
        long currentGeneration;
        synchronized (lock) { currentGeneration = generation; }
        shellCall("sign:" + operationId(id) + ":" + operationId(requestId), shellControls,
                SHELL_CONTROL_TIMEOUT_MS, "complete-work-sign", id, () -> {
                    current.completeWorkSign(currentGeneration, id, requestId, ok, detail);
                    return null;
                }, null);
    }

    void launchWork(String id) throws IOException { launchWork(id, false); }

    void launchWork(String id, boolean cleanupOnly) throws IOException {
        if (!cleanupOnly && !ShellRuntimeSession.arm(context))
            throw new IOException("Shell runtime is not armed for this operation");
        IInstrumentNavigationProxy current = awaitShellProxy(
                cleanupOnly ? "owned-gps-cleanup" : "independent-work");
        long currentGeneration;
        synchronized (lock) { currentGeneration = generation; }
        shellCall("launch:" + operationId(id), shellControls, SHELL_CONTROL_TIMEOUT_MS,
                "launch-work", id, () -> {
                    current.setRecoveryEnabled(currentGeneration,
                            ShellRuntimeSession.mayRestore(context));
                    current.launchWork(currentGeneration, id);
                    return null;
                }, null);
    }

    private IInstrumentNavigationProxy awaitShellProxy(String reason) throws IOException {
        ensureStarted(reason);
        synchronized (lock) {
            while (state == State.STARTING) {
                long remaining = startupDeadlineAtMs - SystemClock.elapsedRealtime();
                if (remaining <= 0L) break;
                try { lock.wait(remaining); }
                catch (InterruptedException error) {
                    Thread.currentThread().interrupt(); throw new IOException("Interrupted waiting for shell runtime", error);
                }
            }
            if (state == State.READY && proxy != null && proxyBinder != null && proxyBinder.isBinderAlive())
                return proxy;
            throw new ShellWorkNotDispatchedException(reason, "unknown",
                    new IOException("Trusted shell runtime unavailable: " + state.name().toLowerCase(java.util.Locale.ROOT)
                            + " stage=" + startStage));
        }
    }

    boolean cancelWork(String id) throws IOException {
        return cancelWork(id, false);
    }

    boolean cancelWork(String id, boolean resetAnyMockGps) throws IOException {
        IInstrumentNavigationProxy current;
        try {
            if (ShellWorkClient.exportDetached(context))
                throw new java.io.InterruptedIOException("Export detached before cancellation");
            current = awaitShellProxy("independent-work-cancel");
        } catch (ShellWorkNotDispatchedException unavailable) {
            throw unavailable;
        } catch (IOException unavailable) {
            throw new ShellWorkNotDispatchedException("cancel-work", id, unavailable);
        }
        long currentGeneration;
        synchronized (lock) { currentGeneration = generation; }
        boolean cancelled = shellCall("cancel:" + operationId(id) + ":reset=" + resetAnyMockGps, shellControls,
                SHELL_CONTROL_TIMEOUT_MS, "cancel-work", id, () -> current.cancelWork(
                        currentGeneration, id, resetAnyMockGps), null);
        if (!cancelled) throw new IOException("Trusted shell worker did not confirm cancellation for operation "
                + operationId(id));
        return true;
    }

    Bundle startSystemCapture(String id, String cursor, android.os.ParcelFileDescriptor file)
            throws IOException {
        IInstrumentNavigationProxy current = awaitShellProxy("logcat-capture");
        long currentGeneration;
        synchronized (lock) { currentGeneration = generation; }
        android.os.ParcelFileDescriptor copy = duplicate(file);
        Runnable closeCopy = () -> closeDescriptor(copy);
        return shellCall("capture-start:" + operationId(id), shellControls,
                SHELL_CONTROL_TIMEOUT_MS, "start-system-capture", id, () -> {
                    try { return current.startSystemCapture(currentGeneration, id, cursor, copy); }
                    finally { closeCopy.run(); }
                }, closeCopy);
    }

    static final class RuntimeUnavailableException extends IOException {
        RuntimeUnavailableException() { super("shell runtime unavailable before capture dispatch"); }
    }

    Bundle systemCaptureState(String id, boolean stop) throws IOException {
        IInstrumentNavigationProxy current;
        long currentGeneration;
        synchronized (lock) { current = proxy; currentGeneration = generation; }
        if (current == null) throw new IOException("shell runtime unavailable before capture-state dispatch");
        return shellCall((stop ? "capture-stop:" : "capture-state:") + operationId(id),
                stop ? shellControls : shellReads,
                stop ? SHELL_CONTROL_TIMEOUT_MS : SHELL_READ_TIMEOUT_MS,
                stop ? "stop-system-capture" : "system-capture-state", id,
                () -> current.systemCaptureState(currentGeneration, id, stop), null);
    }

    static final class ShellWorkOutcomeUnknownException extends IOException {
        final String operation;
        final String operationId;
        final boolean retainedCall;

        ShellWorkOutcomeUnknownException(String operation, String id, String reason,
                boolean retainedCall, Throwable cause) {
            super("Shell " + operation + " result is unknown for operation " + operationId(id)
                    + ": " + reason
                    + "; automatic replay was not sent", cause);
            this.operation = operation;
            this.operationId = operationId(id);
            this.retainedCall = retainedCall;
        }
    }

    static final class ShellWorkNotDispatchedException extends IOException {
        ShellWorkNotDispatchedException(String operation, String id, Throwable cause) {
            super("Shell " + operation + " was not dispatched for operation " + operationId(id), cause);
        }
    }

    private <T> T shellCall(String key, ExecutorService executor, long timeoutMs,
            String operation, String id, Callable<T> call, Runnable notSubmitted) throws IOException {
        Future<T> future;
        boolean reused;
        synchronized (pendingShellCalls) {
            future = (Future<T>) pendingShellCalls.get(key);
            reused = future != null;
            if (future == null) {
                pruneCompletedShellCalls(key);
                FutureTask<T> candidate = new RetainedShellCall<>(call);
                try {
                    // Registration, proxy acquisition and checkpoint fsync may span shutdown.
                    // Only a new submission can be declined as definitely not dispatched.
                    if (ShellWorkClient.exportDetached(context)) {
                        if (notSubmitted != null) notSubmitted.run();
                        throw new ShellWorkNotDispatchedException(operation, id,
                                new java.io.InterruptedIOException("Export detached before dispatch"));
                    }
                    executor.execute(candidate);
                    future = candidate;
                    pendingShellCalls.put(key, candidate);
                } catch (RejectedExecutionException error) {
                    if (notSubmitted != null) notSubmitted.run();
                    throw new ShellWorkNotDispatchedException(operation, id, error);
                }
            }
        }
        if (reused && notSubmitted != null) notSubmitted.run();
        try {
            T result = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            pendingShellCalls.remove(key, future);
            return result;
        } catch (TimeoutException error) {
            if (future instanceof InstrumentProxyManager.RetainedShellCall)
                ((RetainedShellCall<?>) future).markUnconfirmed();
            log("shell call timeout " + FailureDiagnostics.format(error, operation, "binder-wait")
                    + " id=" + operationId(id) + " outcome=unknown replay=false");
            // Keep the Future so a same-ID retry joins this exact Binder call instead of resending it.
            throw new ShellWorkOutcomeUnknownException(operation, id,
                    "response wait exceeded " + timeoutMs + " ms; the Binder call was not cancelled",
                    true, error);
        } catch (InterruptedException error) {
            if (future instanceof InstrumentProxyManager.RetainedShellCall)
                ((RetainedShellCall<?>) future).markUnconfirmed();
            Thread.currentThread().interrupt();
            log("shell call interrupted " + FailureDiagnostics.format(error, operation, "binder-wait")
                    + " id=" + operationId(id) + " outcome=unknown replay=false");
            throw new ShellWorkOutcomeUnknownException(operation, id,
                    "waiter was interrupted; the Binder call was not cancelled", true, error);
        } catch (ExecutionException error) {
            pendingShellCalls.remove(key, future);
            Throwable cause = error.getCause() == null ? error : error.getCause();
            log("shell call failed " + FailureDiagnostics.format(cause, operation, "binder-call")
                    + " id=" + operationId(id));
            if (cause instanceof RemoteException)
                throw new ShellWorkOutcomeUnknownException(operation, id,
                        "Binder transport failed after submission; execution may have occurred", false, cause);
            if ("cancel-work".equals(operation) && cause instanceof RuntimeException)
                throw new ShellWorkOutcomeUnknownException(operation, id,
                        "the helper rejected or interrupted cancellation after dispatch; execution may have occurred",
                        false, cause);
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            throw new IOException("Shell " + operation + " failed: "
                    + FailureDiagnostics.format(cause, operation, "binder-call"), cause);
        }
    }

    private void pruneCompletedShellCalls(String keepKey) {
        if (pendingShellCalls.size() < MAX_RETIRED_SHELL_CALLS) return;
        for (Map.Entry<String, Future<?>> entry : pendingShellCalls.entrySet()) {
            if (pendingShellCalls.size() < MAX_RETIRED_SHELL_CALLS / 2) return;
            if (!entry.getKey().equals(keepKey) && entry.getValue().isDone())
                pendingShellCalls.remove(entry.getKey(), entry.getValue());
        }
    }

    private static ExecutorService newShellCallExecutor(String name) {
        return new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), runnable -> {
                    Thread thread = new Thread(runnable, name);
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    private static android.os.ParcelFileDescriptor duplicate(
            android.os.ParcelFileDescriptor descriptor) throws IOException {
        return descriptor == null ? null
                : android.os.ParcelFileDescriptor.dup(descriptor.getFileDescriptor());
    }

    private static android.os.ParcelFileDescriptor[] duplicate(
            android.os.ParcelFileDescriptor[] descriptors) throws IOException {
        if (descriptors == null) return null;
        android.os.ParcelFileDescriptor[] copies = new android.os.ParcelFileDescriptor[descriptors.length];
        try {
            for (int i = 0; i < descriptors.length; i++) copies[i] = duplicate(descriptors[i]);
            return copies;
        } catch (IOException error) {
            closeDescriptors(copies);
            throw error;
        }
    }

    private static void closeDescriptor(android.os.ParcelFileDescriptor descriptor) {
        if (descriptor != null) try { descriptor.close(); } catch (IOException ignored) { }
    }

    private static void closeDescriptors(android.os.ParcelFileDescriptor[] descriptors) {
        if (descriptors == null) return;
        for (android.os.ParcelFileDescriptor descriptor : descriptors) closeDescriptor(descriptor);
    }

    private static String operationId(String id) {
        return id != null && id.matches("[A-Za-z0-9_-]{1,120}") ? id : "unknown";
    }

    private static String requestKey(String request) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder("retire-");
            for (byte value : digest) {
                int item = value & 0xff;
                key.append(HEX[item >>> 4]).append(HEX[item & 0x0f]);
            }
            return key.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private void shutdownCandidate(
            IInstrumentNavigationProxy candidate, long requestGeneration) {
        worker.execute(() -> {
            try {
                candidate.shutdown(requestGeneration);
            } catch (RemoteException | RuntimeException ignored) {
                // Binder death and the helper handoff timeout are fallback cleanup paths.
            }
        });
    }

    private void handleStartTimeout(long requestGeneration) {
        String lastStage;
        synchronized (lock) {
            if (state != State.STARTING || generation != requestGeneration) return;
            lastStage = startStage;
        }
        failStart(requestGeneration, "handoff timeout lastStage=" + lastStage, true);
    }

    private void failStart(long requestGeneration, String error, boolean retryOnce) {
        boolean immediateRetry = false;
        String failedStage;
        synchronized (lock) {
            if (generation != requestGeneration || state != State.STARTING) return;
            failedStage = startStage;
            // No new child exists yet. Re-entering cleanup here would forget an uncertain kill.
            boolean cleaning = "cleanup-started".equals(failedStage);
            clearProxyLocked();
            state = State.IDLE;
            rapidFailureCount++;
            if (shouldRetryStart(runtimeActive, retryOnce && !cleaning, rapidFailureCount)) {
                nextRetryAtMs = 0L;
                immediateRetry = true;
            } else {
                nextRetryAtMs = SystemClock.elapsedRealtime() + RETRY_DELAY_MS;
            }
            if (!cleaning) worker.execute(() -> cleanupHelper("start-failed"));
            unregisterHandoffReceiver();
            lock.notifyAll();
        }
        log("start failed generation=" + requestGeneration + " stage=" + failedStage
                + " error=" + safe(error)
                + " immediateRetry=" + immediateRetry);
        if (immediateRetry) retryImmediately(requestGeneration, "bounded-retry");
        else synchronized (lock) {
            scheduleOutputRetryLocked();
        }
    }

    private void handleCallFailure(
            long requestGeneration, IBinder requestBinder, Throwable error) {
        log("call failed generation=" + requestGeneration + " error="
                + FailureDiagnostics.format(error, "instrument-proxy-call", "binder"));
        worker.execute(() -> handleBinderDeath(requestGeneration, requestBinder));
    }

    private void handleRemoteStop(long requestGeneration, String reason) {
        log("remote stop generation=" + requestGeneration + " reason=" + safe(reason));
        handleBinderDeath(requestGeneration, null);
    }

    private void handleBinderDeath(long requestGeneration, IBinder requestBinder) {
        boolean retry;
        boolean wasReady;
        synchronized (lock) {
            if (requestGeneration != generation
                    || state == State.BLOCKED
                    || (state == State.IDLE && proxy == null)) return;
            if (requestBinder != null
                    && requestBinder != proxyBinder
                    && requestBinder != connectingBinder) {
                return;
            }
            wasReady = state == State.READY;
            long uptime = connectedAtMs == 0L ? 0L
                    : SystemClock.elapsedRealtime() - connectedAtMs;
            rapidFailureCount = binderFailureCountAfterDisconnect(rapidFailureCount, uptime);
            clearProxyLocked();
            state = State.IDLE;
            lock.notifyAll();
            retry = shouldRetryBinder(runtimeActive, rapidFailureCount);
            nextRetryAtMs = retry ? 0L
                    : SystemClock.elapsedRealtime() + RETRY_DELAY_MS;
            worker.execute(() -> cleanupHelper("binder-death"));
        }
        resetCallWorker("binder-death");
        log("binder died generation=" + requestGeneration + " immediateRetry=" + retry);
        if (wasReady) notifyUnavailable("binder-death");
        if (retry) retryImmediately(requestGeneration, "binder-death");
        else synchronized (lock) {
            scheduleOutputRetryLocked();
        }
    }

    private void notifyUnavailable(String reason) {
        for (UnavailableListener listener : unavailableListeners) {
            try {
                listener.onUnavailable(safe(reason));
            } catch (RuntimeException error) {
                log("unavailable listener failed " + FailureDiagnostics.format(
                        error, "instrument-proxy", "unavailable-listener"));
            }
        }
    }

    private static boolean isShellCallback() {
        return Binder.getCallingUid() == SHELL_UID;
    }

    private boolean cleanupHelper(String reason) {
        return cleanupHelper(reason, new InstrumentProxyStop(), Long.MAX_VALUE);
    }

    private boolean cleanupHelper(String reason, InstrumentProxyStop stop, long deadline) {
        InstrumentProxyStore.Identity expected = helperIdentitySnapshot();
        log("cleanup started generation=" + expected.generation + " reason=" + safe(reason));
        if (stop.awaitingReadback()) {
            log("cleanup resuming readback generation=" + expected.generation);
        } else if ("start-failed".equals(reason) || "capability-blocked".equals(reason)) {
            try {
                String diagnostic = LocalAdbBridge.instrumentProxyStartupDiagnostic(
                        context, expected);
                log("startup diagnostic generation=" + expected.generation + " "
                        + diagnostic);
                clearStartupDiagnostic(expected);
            } catch (IOException error) {
                log("startup diagnostic unavailable generation=" + expected.generation
                        + " error=" + FailureDiagnostics.format(
                                error, "shell-runtime-cleanup", "startup-diagnostic"));
            }
        } else {
            clearStartupDiagnostic(expected);
        }
        try {
            LocalAdbBridge.ShellResult result =
                    LocalAdbBridge.stopInstrumentProxy(context, expected, stop, deadline);
            if (result.deferred()) {
                log("cleanup deferred reason=" + safe(reason) + " generation=" + expected.generation);
                LocalAdbBridge.afterForegroundAuthorization(worker, () -> worker.execute(() -> {
                    synchronized (lock) {
                        if (!expected.sameLaunch(helperIdentitySnapshot())
                                || (generation == expected.generation
                                && (state == State.READY || state == State.STARTING))) return;
                    }
                    if (SystemClock.elapsedRealtime() < deadline) cleanupHelper(reason, stop, deadline);
                }));
                return false;
            }
            if (!result.success()) {
                log("cleanup failed reason=" + safe(reason)
                        + " generation=" + expected.generation + " " + result.shortDetail());
                return false;
            } else {
                if (!clearHelperIdentity(expected)) {
                    log("cleanup identity clear failed reason=" + safe(reason));
                    return false;
                } else {
                    log("cleanup complete generation=" + expected.generation
                            + " reason=" + safe(reason));
                    return true;
                }
            }
        } catch (IOException error) {
            log("cleanup failed reason=" + safe(reason)
                    + " generation=" + expected.generation
                    + " error=" + FailureDiagnostics.format(error, "shell-runtime-cleanup", "stop"));
            return false;
        }
    }

    private InstrumentProxyStore.Identity helperIdentitySnapshot() {
        synchronized (lock) {
            if (!helperIdentityLoaded) {
                helperIdentity = InstrumentProxyStore.load(context);
                helperIdentityLoaded = true;
            }
            return helperIdentity;
        }
    }

    private boolean setHelperIdentity(InstrumentProxyStore.Identity identity) {
        if (!InstrumentProxyStore.save(context, identity)) return false;
        synchronized (lock) {
            helperIdentity = identity;
            helperIdentityLoaded = true;
        }
        return true;
    }

    private boolean clearHelperIdentity(InstrumentProxyStore.Identity expected) {
        if (!InstrumentProxyStore.clear(context, expected)) return false;
        synchronized (lock) {
            if (helperIdentity.sameLaunch(expected)) {
                helperIdentity = InstrumentProxyStore.Identity.none();
            }
            helperIdentityLoaded = true;
        }
        return true;
    }

    private void registerHandoffReceiver() {
        synchronized (receiverLock) {
            if (handoffReceiverRegistered) return;
            IntentFilter filter = new IntentFilter(InstrumentProxyContract.ACTION_CONNECTED);
            ContextCompat.registerReceiver(
                    context, handoffReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
            handoffReceiverRegistered = true;
        }
    }

    private void unregisterHandoffReceiver() {
        synchronized (receiverLock) {
            if (!handoffReceiverRegistered) return;
            try {
                context.unregisterReceiver(handoffReceiver);
            } catch (IllegalArgumentException ignored) {
                // A process teardown may unregister framework receivers first.
            }
            handoffReceiverRegistered = false;
        }
    }

    private void clearProxyLocked() {
        proxy = null;
        proxyBinder = null;
        connectingProxy = null;
        connectingBinder = null;
        connectedAtMs = 0L;
        pingInFlight = false;
        pingToken++;
        capabilityMode = CapabilityMode.NONE;
        navigationOutputReady = false;
        clusterDebugOutputReady = false;
        trafficLightCapable = false;
        cruiseLightCapable = false;
        directFidCapable = false;
        nativeSpeedCapable = false;
    }

    private String newNonce() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        StringBuilder value = new StringBuilder(32);
        for (byte item : bytes) {
            int unsigned = item & 0xff;
            value.append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0f]);
        }
        return value.toString();
    }

    private String newLaunchToken() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        StringBuilder value = new StringBuilder(16);
        for (byte item : bytes) {
            int unsigned = item & 0xff;
            value.append(HEX[unsigned >>> 4]).append(HEX[unsigned & 0x0f]);
        }
        return value.toString();
    }

    static CapabilityMode capabilityMode(boolean fid, boolean sdk) {
        if (fid && sdk) return CapabilityMode.FULL;
        if (fid) return CapabilityMode.FID_ONLY;
        if (sdk) return CapabilityMode.SDK_ONLY;
        return CapabilityMode.NONE;
    }

    static boolean shouldRetryStart(
            boolean runtimeActive, boolean transientFailure, int failureCount) {
        return runtimeActive && transientFailure && failureCount == 1;
    }

    static boolean shouldRetryBinder(boolean runtimeActive, int failureCount) {
        return runtimeActive && failureCount == 1;
    }

    static int binderFailureCountAfterDisconnect(int priorFailures, long connectedDurationMs) {
        return (connectedDurationMs >= STABLE_CONNECTION_MS ? 0 : priorFailures) + 1;
    }

    private void retryImmediately(long requestGeneration, String reason) {
        synchronized (lock) {
            if (!runtimeActive || generation != requestGeneration || state != State.IDLE) return;
            ensureStarted(reason);
        }
    }

    private void clearStartupDiagnostic(InstrumentProxyStore.Identity expected) {
        try {
            LocalAdbBridge.clearInstrumentProxyStartupDiagnostic(context, expected);
        } catch (IOException error) {
            log("startup diagnostic cleanup failed generation=" + expected.generation
                    + " error=" + FailureDiagnostics.format(
                            error, "shell-runtime-cleanup", "clear-startup-diagnostic"));
        }
    }

    /** One demand-owned timer; cancellation also fences work already dequeued by the executor. */
    static final class OutputRetry {
        private boolean active;
        private long token;
        private ScheduledFuture<?> task;

        synchronized boolean setActive(boolean value) {
            if (active == value) return false;
            active = value;
            if (!active) cancel();
            return true;
        }

        synchronized boolean isActive() {
            return active;
        }

        synchronized void cancel() {
            token++;
            if (task != null) task.cancel(false);
            task = null;
        }

        synchronized boolean schedule(ScheduledExecutorService worker, long delayMs,
                long generation, LongConsumer retry) {
            if (!active || task != null) return false;
            long requestToken = ++token;
            task = worker.schedule(() -> {
                synchronized (OutputRetry.this) {
                    if (!active || token != requestToken) return;
                    task = null;
                }
                retry.accept(generation);
            }, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
            return true;
        }
    }

    private void log(String message) {
        Log.i(TAG, message);
        AppEventLogger.event(context, "instrument_proxy " + message);
    }

    private static String describe(Throwable error) {
        Throwable cause = error != null && error.getCause() != null
                ? error.getCause() : error;
        if (cause == null) return "unknown";
        String message = safe(cause.getMessage());
        return cause.getClass().getSimpleName()
                + (message.isEmpty() ? "" : ": " + message);
    }

    private static boolean isClusterDebugOperation(String operation) {
        return operation != null && (operation.startsWith("clusterdebug_")
                || "terminal_clusterdebug_guidance_clear".equals(operation));
    }

    private static boolean isTrafficLightOperation(String operation) {
        return operation != null && (operation.startsWith("traffic_light:")
                || operation.startsWith("traffic_light_clear:"));
    }

    private static boolean isLiveTrafficLightOperation(String operation) {
        return "traffic_light:live-maneuver".equals(operation)
                || "traffic_light:live-cruise".equals(operation)
                || "traffic_light_clear:live-maneuver".equals(operation);
    }

    private static String describeClusterDebugFailure(String operation, Throwable error) {
        StringWriter trace = new StringWriter();
        if (error != null) error.printStackTrace(new PrintWriter(trace));
        return "stage=ipc_call;operation=" + safe(operation) + "\n"
                + (error == null ? "unknown ClusterDebug IPC failure" : trace.toString());
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }

    private static String preserveText(String value) {
        return value == null ? "" : value;
    }

    interface ResultCallback {
        void onResult(Result result);
    }

    interface UnavailableListener {
        void onUnavailable(String reason);
    }

    private interface RemoteCall {
        Bundle invoke(IInstrumentNavigationProxy proxy, long generation)
                throws RemoteException;
    }

    private interface ShanghaiTransition {
        Bundle invoke() throws RemoteException;
    }

    private static final class PendingGuidance {
        final int compatibilityProfile;
        final int icon;
        final int distanceMeters;
        final String road;
        final int[] laneDirections;
        final int[] laneRecommendations;
        final boolean includeNavigationFields;
        final boolean clusterDebug;
        final long outputGeneration;
        final ResultCallback callback;

        PendingGuidance(int compatibilityProfile, int icon, int distanceMeters,
                String road, int[] laneDirections, int[] laneRecommendations,
                boolean includeNavigationFields, boolean clusterDebug,
                long outputGeneration,
                ResultCallback callback) {
            this.compatibilityProfile = compatibilityProfile;
            this.icon = icon;
            this.distanceMeters = distanceMeters;
            this.road = road;
            this.laneDirections = laneDirections.clone();
            this.laneRecommendations = laneRecommendations.clone();
            this.includeNavigationFields = includeNavigationFields;
            this.clusterDebug = clusterDebug;
            this.outputGeneration = outputGeneration;
            this.callback = callback;
        }
    }

    private static final class NavigationOutputFence {
        final Runnable callback;
        long callEpoch;

        NavigationOutputFence(Runnable callback, long callEpoch) {
            this.callback = callback;
            this.callEpoch = callEpoch;
        }
    }

    private static final class PendingTerminalGuidanceClear {
        final int compatibilityProfile;
        final boolean includeNavigationFields;
        final boolean clusterDebug;
        final long outputGeneration;
        final List<ResultCallback> callbacks = new ArrayList<>();

        PendingTerminalGuidanceClear(int compatibilityProfile,
                boolean includeNavigationFields, boolean clusterDebug,
                long outputGeneration,
                ResultCallback callback) {
            this.compatibilityProfile = compatibilityProfile;
            this.includeNavigationFields = includeNavigationFields;
            this.clusterDebug = clusterDebug;
            this.outputGeneration = outputGeneration;
            addCallback(callback);
        }

        boolean matches(int profile, boolean includeFields, boolean useClusterDebug,
                long generation) {
            return compatibilityProfile == profile
                    && includeNavigationFields == includeFields
                    && clusterDebug == useClusterDebug
                    && outputGeneration == generation;
        }

        void addCallback(ResultCallback callback) {
            if (callback != null) callbacks.add(callback);
        }

        void deliver(Result result) {
            for (ResultCallback callback : callbacks) {
                InstrumentProxyManager.deliver(callback, result);
            }
        }
    }

    private static final class PendingTrafficLight {
        final int sampleIndex;
        final int[] live;
        final long generation;
        final String reason;
        final ResultCallback callback;

        PendingTrafficLight(int sampleIndex, int[] live, long generation,
                String reason, ResultCallback callback) {
            this.sampleIndex = sampleIndex;
            this.live = live;
            this.generation = generation;
            this.reason = reason == null ? "" : reason;
            this.callback = callback;
        }
    }

    static final class Result {
        final boolean available;
        final List<InstrumentProxyContract.Operation> operations;
        final String error;
        final boolean intentionallySkipped;
        final String skipReason;
        final String navigationDetail;
        NativeSpeedLimitEngine.Result nativeSpeed;
        Integer navigationStatus;
        int vehiclePower = -1;

        private Result(boolean available,
                List<InstrumentProxyContract.Operation> operations, String error,
                boolean intentionallySkipped, String skipReason, String navigationDetail) {
            this.available = available;
            this.operations = operations;
            this.error = safe(error);
            this.intentionallySkipped = intentionallySkipped;
            this.skipReason = safe(skipReason);
            this.navigationDetail = safe(navigationDetail);
        }

        static Result from(Bundle result) {
            String error = InstrumentProxyContract.error(result);
            List<InstrumentProxyContract.Operation> operations =
                    InstrumentProxyContract.operations(result);
            Result parsed = new Result(result != null, operations, error,
                    InstrumentProxyContract.intentionallySkipped(result),
                    InstrumentProxyContract.skipReason(result),
                    InstrumentProxyContract.navigationDetail(result));
            if (result != null && error.isEmpty()) {
                if (result.containsKey(InstrumentProxyContract.KEY_NAV_STATUS)) {
                    parsed.navigationStatus = result.getInt(InstrumentProxyContract.KEY_NAV_STATUS);
                }
                parsed.vehiclePower = result.getInt("vehicle_power", -1);
            }
            if (result != null && result.containsKey("native_started")) {
                parsed.nativeSpeed = new NativeSpeedLimitEngine.Result(error.isEmpty(),
                        result.getInt("native_raw"), result.getLong("native_started"),
                        result.getLong("native_finished"), error);
            }
            return parsed;
        }

        static Result unavailable(String error) {
            return new Result(false, Collections.emptyList(), error, false, "", "");
        }
    }
}
