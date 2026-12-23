package com.bydhud.app;

//owns localhost adb transport so privileged BYD commands stay behind one authenticated bridge.

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.function.LongConsumer;

import org.json.JSONObject;

//contains the LocalAdbBridge transport boundary so external communication is isolated from app logic.
final class LocalAdbBridge {
    interface ShellLineConsumer {
        void accept(String line) throws IOException;
    }

    private static final String TAG = "BydHudAdbBridge";
    private static final String HOST = "127.0.0.1";
    private static final int PORT = 5555;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int DIAGNOSTIC_SNAPSHOT_COMMAND_TIMEOUT_MS = 5000;
    private static final int DIAGNOSTIC_SNAPSHOT_SESSION_TIMEOUT_MS = 25_000;
    private static final int SNAPSHOT_OPEN_NEW = 0;
    private static final int SNAPSHOT_OPENING = 1;
    private static final int SNAPSHOT_OPEN = 2;
    private static final int SNAPSHOT_OPEN_TIMEOUT = 3;
    private static final int SNAPSHOT_OPEN_CANCELLED = 4;
    private static final int SNAPSHOT_OPEN_FAILED = 5;
    private static final int SNAPSHOT_COMMAND_RUNNING = 0;
    private static final int SNAPSHOT_COMMAND_COMPLETE = 1;
    private static final int SNAPSHOT_COMMAND_TIMEOUT = 2;
    private static final int SNAPSHOT_COMMAND_CANCELLED = 3;
    private static final int SNAPSHOT_COMMAND_FAILED = 4;
    private static final int AUTH_PROMPT_TIMEOUT_MS = 60000;
    private static final Object AUTHORIZATION_SOCKET_LOCK = new Object();
    private static final Object PERMISSION_GRANT_LOCK = new Object();
    private static final ReentrantLock RUNTIME_CONNECTION_LOCK = new ReentrantLock();
    private static final Object KEY_PAIR_LOCK = new Object();
    //Backstop only: connect, two handshake reads and the RSA consent wait, plus a margin.
    private static final long FOREGROUND_CONSENT_HOLD_MS =
            AUTH_PROMPT_TIMEOUT_MS + CONNECT_TIMEOUT_MS + 2L * READ_TIMEOUT_MS + 10_000L;
    private static final AdbConsentGate FOREGROUND_CONSENT = new AdbConsentGate();
    private static final int BACKGROUND_DEFERRED_EXIT_CODE = -2;
    //Retain an idle transport for real command bursts; status checks never touch it.
    private static final long RUNTIME_IDLE_CLOSE_MS = 30L * 60L * 1000L;
    private static final long POST_SETTINGS_POLL_TIMEOUT_MS = 3000L;
    private static final long POST_GRANT_POLL_TIMEOUT_MS = 30000L;
    private static final long POST_GRANT_POLL_INTERVAL_MS = 250L;
    private static final long ACCESSIBILITY_SELF_BIND_WAIT_MS = 5_000L;
    private static final long ACCESSIBILITY_REBIND_STEP_DELAY_MS = 300L;
    private static final int MAX_DIAGNOSTIC_OUTPUT_BYTES = 4 * 1024 * 1024;
    private static final int DIAGNOSTIC_OUTPUT_TAIL_BYTES = 64;
    private static final int INSTRUMENT_STARTUP_DIAGNOSTIC_BYTES = 4 * 1024;
    private static final int FULL_EXPORT_IDLE_TIMEOUT_MS = 30_000;
    private static final long FULL_INVENTORY_COMMAND_TIMEOUT_MS = 60_000L;
    private static final int SHANGHAI_SNAPSHOT_MAX_BYTES = 1024 * 1024;
    private static final Pattern SHANGHAI_SESSION_TOKEN = Pattern.compile("[a-f0-9]{12}");
    private static volatile boolean permissionGrantInProgress;
    private static volatile boolean gMapsPackageQueryUnsupported;
    private static final String PREFS_NAME = "byd_hud_adb_bridge_prefs";
    private static final String KEY_AUTHORIZED_FINGERPRINT = "authorized_fingerprint";
    private static final String KEY_REJECTED_FINGERPRINT = "rejected_fingerprint";
    private static final String EXIT_MARKER = "__BYDHUD_EXIT__:";
    private static final ScheduledExecutorService ADB_DEADLINES =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "bydhud-adb-deadline");
                thread.setDaemon(true);
                return thread;
            });
    private static final Pattern MOVE_STACK_COMMAND =
            Pattern.compile("cmd activity display move-stack [0-9]{1,6} [0-9]{1,3}");
    private static final Pattern RESIZE_TASK_COMMAND = Pattern.compile(
            "cmd activity task resize [0-9]{1,6}(?: -?[0-9]{1,5}){4}");
    private static final Pattern AUTO_CONTAINER_COMMAND = Pattern.compile(
            "service call (?:auto_container|AutoContainer) 2 i32 1000 i32 (?:16|17|18) s16 '\"\"'");
    private static final Pattern DIAGNOSTIC_LOGCAT_COMMAND = Pattern.compile(
            "logcat -b all -v threadtime -T '[0-9]{2}-[0-9]{2} "
                    + "[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}' -d");
    private static final Pattern LOGCAT_STREAM_CURSOR = Pattern.compile(
            "[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}");
    private static final Pattern DIAGNOSTIC_PROC_STAT_COMMAND = Pattern.compile(
            "cat /proc/[0-9]{1,10}/stat");
    private static final Pattern VEHICLE_CONFIG_PROPERTY_COMMAND = Pattern.compile(
            "getprop (?:ro\\.(?:build\\.(?:fingerprint|display\\.id)|product\\."
                    + "(?:brand|device|manufacturer|model|name)|hardware|board\\.platform|"
                    + "build\\.version\\.(?:release|sdk))|vendor\\.ro\\.build\\.system\\."
                    + "fission_single_os|ro\\.build\\.car\\.series|debug\\.cluster\\.type)");
    private static final Pattern VEHICLE_CONFIG_READ_COMMAND = Pattern.compile(
            "cat /(?:system|vendor|product|odm)/etc/[A-Za-z0-9_./+@:-]{1,512}");
    private static final Pattern VEHICLE_CONFIG_METADATA_COMMAND = Pattern.compile(
            "(?:stat -c %s|sha256sum) /(?:system|vendor|product|odm)/"
                    + "(?:etc|lib|lib64)/[A-Za-z0-9_./+@:-]{1,512}");
    private static final Pattern VEHICLE_CONFIG_APK_METADATA_COMMAND = Pattern.compile(
            "(?:stat -c %s|sha256sum) /(?:data/app|system|vendor|product|odm)/"
                    + "[A-Za-z0-9_./+@=:~-]{1,508}\\.apk");
    private static final byte[] ADB_AUTH_PADDING = new byte[]{
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2B, 0x0E,
            0x03, 0x02, 0x1A, 0x05, 0x00, 0x04, 0x14
    };
    private static Connection runtimeConnection;
    private static long runtimeLastUsedMs;
    private static Socket pendingAuthorizationSocket;
    private static long authorizationCancellationGeneration;
    private static boolean authorizationCancellationPending;
    private static volatile String verifiedFingerprintThisProcess = "";
    private static volatile KeyPair cachedKeyPair;
    private static volatile String cachedKeyFingerprint = "";
    private static volatile long authorizationObservedAtMs;

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private LocalAdbBridge() {
    }

    //defines the AuthorizationPromptMode module boundary so related behavior stays readable inside one unit.
    enum AuthorizationPromptMode {
        AUTO_ONCE,
        FORCE,
        NEVER
    }

    //identifies one FORCE cancellation so stale callbacks cannot clear a newer request.
    static final class AuthorizationCancellation {
        final long generation;
        final boolean socketClosed;

        private AuthorizationCancellation(long generation, boolean socketClosed) {
            this.generation = generation;
            this.socketClosed = socketClosed;
        }
    }

    static final class AuthorizationSnapshot {
        final String fingerprint;
        final boolean keyAvailable;
        final boolean authorized;
        final boolean verifiedThisProcess;
        final boolean reauthorizationRequired;

        private AuthorizationSnapshot(String fingerprint, boolean keyAvailable,
                boolean authorized, boolean verifiedThisProcess, boolean reauthorizationRequired) {
            this.fingerprint = fingerprint;
            this.keyAvailable = keyAvailable;
            this.authorized = authorized;
            this.verifiedThisProcess = verifiedThisProcess;
            this.reauthorizationRequired = reauthorizationRequired;
        }

        static AuthorizationSnapshot forKey(String fingerprint, String accepted,
                String verifiedInProcess, String rejected) {
            boolean authorized = fingerprint.equals(accepted);
            return new AuthorizationSnapshot(fingerprint, true, authorized,
                    authorized && fingerprint.equals(verifiedInProcess),
                    !authorized && fingerprint.equals(rejected));
        }
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    static boolean shouldSendPublicKeyForMode(AuthorizationPromptMode mode, boolean rejected) {
        return mode == AuthorizationPromptMode.FORCE
                || (mode == AuthorizationPromptMode.AUTO_ONCE && !rejected);
    }

    //guards adb repair so auto and manual flows can authorize a fresh app key after reinstall.
    static boolean canShortCircuitReadyForCapture(
            Context context, AuthorizationPromptMode mode) {
        if (mode == AuthorizationPromptMode.NEVER) {
            return true;
        }
        return mode == AuthorizationPromptMode.AUTO_ONCE
                && isCurrentKeyVerifiedThisProcess(context);
    }

    //uses the last successful ADB handshake as evidence that AUTO_ONCE needs no new prompt.
    static boolean isCurrentKeyKnownAuthorized(Context context) {
        String fingerprint = adbKeyFingerprint(context);
        return !"unavailable".equals(fingerprint)
                && fingerprint.equals(prefs(context).getString(KEY_AUTHORIZED_FINGERPRINT, ""));
    }

    static boolean isCurrentKeyVerifiedThisProcess(Context context) {
        String fingerprint = adbKeyFingerprint(context);
        return !"unavailable".equals(fingerprint)
                && fingerprint.equals(verifiedFingerprintThisProcess)
                && isCurrentKeyKnownAuthorized(context);
    }

    //Reads or creates the app key once so UI caches can publish a coherent local status snapshot.
    static AuthorizationSnapshot authorizationSnapshot(Context context) {
        try {
            Context appContext = context.getApplicationContext();
            KeyPair keyPair = loadOrCreateKeyPair(appContext);
            String fingerprint = cachedKeyFingerprint;
            if (fingerprint.isEmpty()) {
                fingerprint = fingerprint(keyPair);
                cachedKeyFingerprint = fingerprint;
            }
            SharedPreferences saved = prefs(appContext);
            return AuthorizationSnapshot.forKey(fingerprint, saved.getString(KEY_AUTHORIZED_FINGERPRINT, ""),
                    verifiedFingerprintThisProcess, saved.getString(KEY_REJECTED_FINGERPRINT, ""));
        } catch (Exception error) {
            AppEventLogger.event(context, FailureDiagnostics.format(
                    error, "adb_authorization", "read_or_create_key"));
            return new AuthorizationSnapshot("unavailable", false, false, false, false);
        }
    }

    static boolean isPermissionGrantInProgress() {
        return permissionGrantInProgress;
    }

    /** Opens the consent window of one prompt-capable request; every token must reach its end. */
    static long beginForegroundAuthorization(long nowMs) {
        long token = FOREGROUND_CONSENT.begin(nowMs, FOREGROUND_CONSENT_HOLD_MS);
        ADB_DEADLINES.schedule(LocalAdbBridge::resumeConsentWork,
                FOREGROUND_CONSENT_HOLD_MS, TimeUnit.MILLISECONDS);
        return token;
    }

    static boolean endForegroundAuthorization(long token) {
        boolean ended = FOREGROUND_CONSENT.end(token);
        resumeConsentWork();
        return ended;
    }

    // Callbacks only enqueue work on the original owner. Registration can race with grant completion.
    static void afterForegroundAuthorization(Object owner, Runnable retry) {
        FOREGROUND_CONSENT.enqueue(owner, retry);
        resumeConsentWork();
    }

    private static void resumeConsentWork() {
        if (!FOREGROUND_CONSENT.hasPending()) return;
        for (Runnable retry : FOREGROUND_CONSENT.takeReady(android.os.SystemClock.elapsedRealtime())) {
            ADB_DEADLINES.execute(retry);
        }
    }

    //A new handshake while an RSA prompt is pending would be rejected and publish a false disconnect.
    static boolean admitsBackgroundAdbHandshake(long nowMs) {
        return FOREGROUND_CONSENT.admitsBackground(nowMs);
    }

    //This snapshot never loads/generates a key or refreshes the runtime authorization cache.
    static JSONObject configurationExportAdbState(Context context) {
        JSONObject state = new JSONObject();
        try {
            AdbKeyStore keys = new AdbKeyStore(context.getFilesDir());
            state.put("privateKeyFilePresent", keys.privateFile.toFile().isFile());
            state.put("publicKeyFilePresent", keys.publicFile.toFile().isFile());
            state.put("keyLoadedInProcess", cachedKeyPair != null);
            String cached = cachedKeyFingerprint;
            state.put("cachedKeyAuthorization", cached.isEmpty() ? JSONObject.NULL
                    : cached.equals(prefs(context).getString(KEY_AUTHORIZED_FINGERPRINT, "")));
            state.put("verifiedThisProcess", !verifiedFingerprintThisProcess.isEmpty());
            state.put("observedAtMs", authorizationObservedAtMs > 0
                    ? authorizationObservedAtMs : JSONObject.NULL);
            state.put("source", "passive app cache and file presence; not an ADB handshake");
        } catch (Exception error) {
            try { state.put("error", error.getClass().getName()); } catch (Exception ignored) { }
        }
        return state;
    }

    static ConfigurationExportSession openConfigurationExport(Context context) {
        return openConfigurationExport(context, VehicleConfigurationReadback.SESSION_TIMEOUT_MS);
    }

    private static final class ConsentDeferred extends IOException {
        ConsentDeferred() { super("ADB connection deferred while RSA consent is pending"); }
    }

    private static int awaitIsolatedAdmission(Socket socket, long deadlineNanos) throws IOException {
        return awaitIsolatedAdmission(socket, deadlineNanos, false);
    }

    private static int awaitIsolatedAdmission(Socket socket, long deadlineNanos, boolean canReschedule)
            throws IOException {
        synchronized (FOREGROUND_CONSENT) {
            boolean waitedForConsent = false;
            while (true) {
                long hold = FOREGROUND_CONSENT.remainingHoldMs(android.os.SystemClock.elapsedRealtime());
                long budget = remainingMillis(deadlineNanos);
                if (Thread.currentThread().isInterrupted()) {
                    throw new java.io.InterruptedIOException("Interrupted before ADB handshake");
                }
                // Consent may have ended after the deadline, before this waiter regained the monitor.
                if (budget == 0 && (waitedForConsent || hold > 0)) {
                    throw new SocketTimeoutException("ADB deadline expired waiting for RSA consent");
                }
                if (socket.isClosed()) throw new IOException("ADB connection cancelled before handshake");
                if (budget == 0) throw new SocketTimeoutException("ADB connection deadline exhausted");
                if (hold == 0) return (int) Math.min(CONNECT_TIMEOUT_MS, budget);
                // The Google Maps evidence queue can resume this request with its full original budget.
                if (canReschedule) throw new ConsentDeferred();
                try {
                    waitedForConsent = true;
                    FOREGROUND_CONSENT.wait(Math.min(hold, budget));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for RSA consent", interrupted);
                }
            }
        }
    }

    private static Connection openIsolatedStream(Context app, Socket socket) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS);
        awaitIsolatedAdmission(socket, deadline);
        KeyPair pair = new AdbKeyStore(app.getFilesDir()).loadExisting();
        if (!admitsBackgroundAdbHandshake(android.os.SystemClock.elapsedRealtime())) {
            awaitIsolatedAdmission(socket, deadline);
        }
        socket.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
        if (!admitsBackgroundAdbHandshake(android.os.SystemClock.elapsedRealtime())) {
            awaitIsolatedAdmission(socket, deadline);
        }
        socket.setSoTimeout(CONNECT_TIMEOUT_MS);
        OpenResult opened = Connection.openConnectedSocket(app, AuthorizationPromptMode.NEVER,
                pair, "", socket, endpointLabel(PORT), 0L, false);
        if (opened.authorizationRequired || opened.connection == null) {
            throw new IOException("existing ADB key not authorized");
        }
        socket.setSoTimeout(0);
        return opened.connection;
    }

    /** Opens one isolated, prompt-free transport for a continuous all-buffer Logcat stream. */
    static LogcatStreamSession openLogcatStream(Context context, String cursor) throws IOException {
        String safeCursor = cursor == null ? "" : cursor.trim();
        if (!LOGCAT_STREAM_CURSOR.matcher(safeCursor).matches()) {
            throw new SecurityException("Invalid Logcat stream cursor");
        }
        Context app = context.getApplicationContext();
        Socket socket = new Socket();
        try {
            return new LogcatStreamSession(socket, openIsolatedStream(app, socket), safeCursor);
        } catch (Exception error) {
            closeExportSocket(socket);
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Unable to open Logcat stream", error);
        }
    }

    /** A single-use stream whose close affects neither runtime ADB nor authorization state. */
    static final class LogcatStreamSession implements AutoCloseable {
        private final Socket socket;
        private final Connection connection;
        private final String cursor;
        private final AtomicBoolean reading = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();

        private LogcatStreamSession(Socket socket, Connection connection, String cursor) {
            this.socket = socket;
            this.connection = connection;
            this.cursor = cursor;
        }

        void readTo(OutputStream output) throws IOException {
            if (output == null) throw new IllegalArgumentException("output is required");
            if (closed.get()) throw new IOException("Logcat stream closed");
            if (!reading.compareAndSet(false, true)) {
                throw new IOException("Logcat stream already consumed");
            }
            connection.streamShell(
                    "logcat -b all -v threadtime -T '" + cursor + "'", output);
        }

        @Override public void close() {
            if (closed.compareAndSet(false, true)) closeExportSocket(socket);
        }
    }

    enum DiagnosticSnapshotCommand {
        SURFACE_FLINGER("dumpsys SurfaceFlinger"),
        DISPLAY("dumpsys display"),
        ACTIVITY_ACTIVITIES("dumpsys activity activities"),
        WINDOW_WINDOWS("dumpsys window windows");

        private final String shellCommand;

        DiagnosticSnapshotCommand(String shellCommand) {
            this.shellCommand = shellCommand;
        }
    }

    static DiagnosticSnapshotSession createDiagnosticSnapshotSession(Context context) {
        if (context == null) throw new IllegalArgumentException("context is required");
        Context app = context.getApplicationContext();
        return new DiagnosticSnapshotSession(app == null ? context : app, new Socket(),
                UUID.randomUUID().toString().replace("-", ""));
    }

    /** Owns one prompt-free socket; callers publish it before open so Stop can abort connect. */
    static final class DiagnosticSnapshotSession implements AutoCloseable {
        private final Context context;
        private final Socket socket;
        private final String markerId;
        private final AtomicInteger openState = new AtomicInteger(SNAPSHOT_OPEN_NEW);
        private final AtomicBoolean streaming = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();
        private volatile Connection connection;
        private volatile DiagnosticSnapshotCommandRun activeCommand;

        private DiagnosticSnapshotSession(Context context, Socket socket, String markerId) {
            this.context = context;
            this.socket = socket;
            this.markerId = markerId;
        }

        void open(long remainingBudgetMs) throws IOException {
            if (closed.get() || openState.get() == SNAPSHOT_OPEN_CANCELLED) {
                throw new IOException("ADB snapshot connection cancelled");
            }
            if (remainingBudgetMs <= 0) {
                close();
                throw new DiagnosticSnapshotTimeoutException("ADB snapshot deadline exhausted", null);
            }
            if (!openState.compareAndSet(SNAPSHOT_OPEN_NEW, SNAPSHOT_OPENING)) {
                if (closed.get() || openState.get() == SNAPSHOT_OPEN_CANCELLED) {
                    throw new IOException("ADB snapshot connection cancelled");
                }
                throw new IOException("ADB snapshot already opened");
            }
            long budgetMs = Math.min(remainingBudgetMs, DIAGNOSTIC_SNAPSHOT_SESSION_TIMEOUT_MS);
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
            ScheduledFuture<?> deadline = ADB_DEADLINES.schedule(
                    this::expireOpen, budgetMs, TimeUnit.MILLISECONDS);
            try {
                if (closed.get() || openState.get() != SNAPSHOT_OPENING) throw openFailure();
                if (context == null) throw new IOException("ADB snapshot context unavailable");
                awaitIsolatedAdmission(socket, deadlineNanos);
                KeyPair pair = new AdbKeyStore(context.getFilesDir()).loadExisting();
                if (closed.get() || openState.get() != SNAPSHOT_OPENING) throw openFailure();
                socket.connect(new InetSocketAddress(HOST, PORT), awaitIsolatedAdmission(socket, deadlineNanos));
                awaitIsolatedAdmission(socket, deadlineNanos);
                long authBudgetMs = remainingMillis(deadlineNanos);
                if (authBudgetMs == 0L) throw new DiagnosticSnapshotTimeoutException(
                        "ADB snapshot authentication deadline exhausted", null);
                int authTimeoutMs = (int) Math.max(1L, Math.min(Integer.MAX_VALUE, authBudgetMs));
                socket.setSoTimeout(authTimeoutMs);
                authenticate(pair);
                if (!openState.compareAndSet(SNAPSHOT_OPENING, SNAPSHOT_OPEN)) throw openFailure();
                socket.setSoTimeout(READ_TIMEOUT_MS);
            } catch (Exception error) {
                int state = openState.get();
                if (error instanceof SocketTimeoutException && state == SNAPSHOT_OPENING
                        && remainingMillis(deadlineNanos) == 0L
                        && openState.compareAndSet(SNAPSHOT_OPENING, SNAPSHOT_OPEN_TIMEOUT)) {
                    state = SNAPSHOT_OPEN_TIMEOUT;
                }
                if (state == SNAPSHOT_OPENING) {
                    openState.compareAndSet(SNAPSHOT_OPENING, SNAPSHOT_OPEN_FAILED);
                }
                closeExportSocket(socket);
                closed.set(true);
                if (state == SNAPSHOT_OPEN_TIMEOUT) throw new DiagnosticSnapshotTimeoutException(
                        "ADB snapshot connection timed out", error);
                if (state == SNAPSHOT_OPEN_CANCELLED) {
                    throw new IOException("ADB snapshot connection cancelled", error);
                }
                if (error instanceof IOException) throw (IOException) error;
                throw new IOException("Unable to open ADB diagnostic snapshot", error);
            } finally {
                deadline.cancel(false);
            }
        }

        int stream(DiagnosticSnapshotCommand command, OutputStream output) throws IOException {
            if (command == null) throw new IllegalArgumentException("snapshot command is required");
            if (output == null) throw new IllegalArgumentException("output is required");
            if (closed.get() || openState.get() != SNAPSHOT_OPEN || connection == null) {
                throw new IOException("ADB diagnostic snapshot is unavailable");
            }
            if (!streaming.compareAndSet(false, true)) {
                throw new IOException("ADB diagnostic snapshot already has an active command");
            }
            DiagnosticSnapshotCommandRun run = new DiagnosticSnapshotCommandRun();
            activeCommand = run;
            if (closed.get()) {
                run.outcome.set(SNAPSHOT_COMMAND_CANCELLED);
                activeCommand = null;
                streaming.set(false);
                throw new IOException("ADB diagnostic snapshot cancelled");
            }
            ExitMarkerOutputStream filtered = new ExitMarkerOutputStream(output,
                    ("\0BYDHUD_DIAG_EXIT_" + markerId + ":").getBytes(StandardCharsets.US_ASCII));
            ScheduledFuture<?> timeout = ADB_DEADLINES.schedule(
                    () -> expireCommand(run), DIAGNOSTIC_SNAPSHOT_COMMAND_TIMEOUT_MS,
                    TimeUnit.MILLISECONDS);
            String shellCommand = command.shellCommand
                    + "; __bydhud_diag_exit=$?; printf '\\000BYDHUD_DIAG_EXIT_"
                    + markerId + ":%d' \"$__bydhud_diag_exit\"";
            try {
                connection.streamShell(shellCommand, filtered);
                if (!run.outcome.compareAndSet(SNAPSHOT_COMMAND_RUNNING,
                        SNAPSHOT_COMMAND_COMPLETE)) throw commandFailure(run, null);
                return filtered.exitCode;
            } catch (IOException error) {
                try {
                    filtered.flushPartial();
                } catch (IOException outputError) {
                    if (outputError != error) error.addSuppressed(outputError);
                }
                if (error instanceof SocketTimeoutException && run.outcome.compareAndSet(
                        SNAPSHOT_COMMAND_RUNNING, SNAPSHOT_COMMAND_TIMEOUT)) {
                    closed.set(true);
                    closeExportSocket(socket);
                }
                if (run.outcome.compareAndSet(SNAPSHOT_COMMAND_RUNNING,
                        SNAPSHOT_COMMAND_FAILED)) {
                    closed.set(true);
                    closeExportSocket(socket);
                }
                throw commandFailure(run, error);
            } finally {
                run.outcome.compareAndSet(SNAPSHOT_COMMAND_RUNNING, SNAPSHOT_COMMAND_COMPLETE);
                timeout.cancel(false);
                if (activeCommand == run) activeCommand = null;
                streaming.set(false);
            }
        }

        private void authenticate(KeyPair pair) throws IOException {
            try {
                OpenResult opened = Connection.openConnectedSocket(context,
                        AuthorizationPromptMode.NEVER, pair, "", socket,
                        endpointLabel(PORT), 0L, false);
                if (opened.authorizationRequired || opened.connection == null) {
                    throw new IOException("existing ADB key not authorized");
                }
                connection = opened.connection;
            } catch (IOException error) {
                throw error;
            } catch (Exception error) {
                throw new IOException("Unable to authenticate existing ADB key", error);
            }
        }

        private void expireOpen() {
            if (openState.compareAndSet(SNAPSHOT_OPENING, SNAPSHOT_OPEN_TIMEOUT)) {
                closed.set(true);
                closeExportSocket(socket);
            }
        }

        private void expireCommand(DiagnosticSnapshotCommandRun run) {
            if (run.outcome.compareAndSet(SNAPSHOT_COMMAND_RUNNING, SNAPSHOT_COMMAND_TIMEOUT)) {
                closed.set(true);
                closeExportSocket(socket);
            }
        }

        private IOException openFailure() {
            int state = openState.get();
            if (state == SNAPSHOT_OPEN_TIMEOUT) return new DiagnosticSnapshotTimeoutException(
                    "ADB snapshot connection timed out", null);
            return new IOException(state == SNAPSHOT_OPEN_CANCELLED
                    ? "ADB snapshot connection cancelled" : "ADB snapshot closed while opening");
        }

        private IOException commandFailure(DiagnosticSnapshotCommandRun run, IOException cause) {
            if (run.outcome.get() == SNAPSHOT_COMMAND_TIMEOUT) {
                return new DiagnosticSnapshotTimeoutException(
                        "ADB diagnostic command exceeded 5 seconds", cause);
            }
            if (run.outcome.get() == SNAPSHOT_COMMAND_CANCELLED) {
                return new IOException("ADB diagnostic snapshot cancelled", cause);
            }
            return cause == null ? new IOException("ADB diagnostic snapshot command failed") : cause;
        }

        @Override public void close() {
            if (closed.compareAndSet(false, true)) {
                openState.compareAndSet(SNAPSHOT_OPEN_NEW, SNAPSHOT_OPEN_CANCELLED);
                openState.compareAndSet(SNAPSHOT_OPENING, SNAPSHOT_OPEN_CANCELLED);
                DiagnosticSnapshotCommandRun run = activeCommand;
                if (run != null) run.outcome.compareAndSet(
                        SNAPSHOT_COMMAND_RUNNING, SNAPSHOT_COMMAND_CANCELLED);
                closeExportSocket(socket);
            }
        }
    }

    static final class DiagnosticSnapshotTimeoutException extends IOException {
        DiagnosticSnapshotTimeoutException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class DiagnosticSnapshotCommandRun {
        final AtomicInteger outcome = new AtomicInteger(SNAPSHOT_COMMAND_RUNNING);
    }

    private static long remainingMillis(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        return remaining <= 0 ? 0 : Math.max(1L, (remaining + 999_999L) / 1_000_000L);
    }

    private static final class ExitMarkerOutputStream extends OutputStream {
        private final OutputStream output;
        private final byte[] marker;
        private final byte[] tail;
        private int tailLength;
        private boolean resolved;
        private int exitCode = -1;

        ExitMarkerOutputStream(OutputStream output, byte[] marker) {
            this.output = output;
            this.marker = marker;
            this.tail = new byte[marker.length + 3];
        }

        @Override public void write(int value) throws IOException {
            byte[] single = {(byte) value};
            write(single, 0, 1);
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (resolved) throw new IOException("ADB snapshot output already finished");
            if (length == 0) return;
            int flushLength = Math.max(0, tailLength + length - tail.length);
            int fromTail = Math.min(flushLength, tailLength);
            if (fromTail > 0) {
                output.write(tail, 0, fromTail);
                System.arraycopy(tail, fromTail, tail, 0, tailLength - fromTail);
                tailLength -= fromTail;
            }
            int fromInput = flushLength - fromTail;
            if (fromInput > 0) {
                output.write(bytes, offset, fromInput);
                offset += fromInput;
                length -= fromInput;
            }
            System.arraycopy(bytes, offset, tail, tailLength, length);
            tailLength += length;
        }

        @Override public void flush() throws IOException {
            if (resolved) {
                output.flush();
                return;
            }
            int markerStart = -1;
            for (int candidateDigits = 1; candidateDigits <= 3; candidateDigits++) {
                int candidateStart = tailLength - marker.length - candidateDigits;
                if (candidateStart >= 0 && matchesMarker(candidateStart)
                        && containsDigits(candidateStart + marker.length, candidateDigits)) {
                    markerStart = candidateStart;
                    break;
                }
            }
            if (markerStart < 0) {
                flushPartial();
                throw new IOException("ADB diagnostic command exit status missing");
            }
            int status = 0;
            for (int i = markerStart + marker.length; i < tailLength; i++) {
                int digit = tail[i] - '0';
                status = status * 10 + digit;
            }
            if (markerStart > 0) output.write(tail, 0, markerStart);
            exitCode = status;
            tailLength = 0;
            resolved = true;
            output.flush();
        }

        void flushPartial() throws IOException {
            if (tailLength > 0) output.write(tail, 0, tailLength);
            tailLength = 0;
            output.flush();
        }

        private boolean matchesMarker(int offset) {
            for (int i = 0; i < marker.length; i++) {
                if (tail[offset + i] != marker[i]) return false;
            }
            return true;
        }

        private boolean containsDigits(int offset, int length) {
            for (int i = offset; i < offset + length; i++) {
                if (tail[i] < '0' || tail[i] > '9') return false;
            }
            return true;
        }
    }

    /** Opens an isolated fixed Shanghai helper/capture stream; it never uses the runtime socket. */
    static ShanghaiStreamSession openShanghaiAdasStream(Context context, String token)
            throws IOException {
        requireShanghaiToken(token);
        String apkPath = context.getApplicationInfo().sourceDir;
        if (apkPath == null || apkPath.contains("..")
                || !apkPath.matches("/data/app/[A-Za-z0-9_./+=:~-]{1,500}/base\\.apk")) {
            throw new SecurityException("Unsupported installed APK path for Shanghai ADAS helper");
        }
        String pidFile = shanghaiPidFile(token, "adas");
        String command = "if [ -x /system/bin/app_process ]; then "
                + "/system/bin/app_process -Djava.class.path=" + apkPath
                + " /system/bin --nice-name=bydhud-sh-" + token + "-adas"
                + " com.bydhud.app.ShanghaiAdasEntryPoint & child=$!; "
                + "start=$(awk '{print $22}' /proc/$child/stat 2>/dev/null); "
                + "echo $child $start > " + pidFile + "; wait $child; code=$?; rm -f "
                + pidFile + "; exit $code; else exit 127; fi";
        return openShanghaiStream(context, command);
    }

    static ShanghaiStreamSession openShanghaiPcapStream(
            Context context, String token, String tcpdumpPath, String networkInterface)
            throws IOException {
        requireShanghaiToken(token);
        if (!("/system/bin/tcpdump".equals(tcpdumpPath)
                || "/vendor/bin/tcpdump".equals(tcpdumpPath))) {
            throw new SecurityException("Unsupported tcpdump path");
        }
        if (!("eth0".equals(networkInterface) || "any".equals(networkInterface))) {
            throw new SecurityException("Unsupported capture interface");
        }
        String pidFile = shanghaiPidFile(token, "pcap");
        String command = tcpdumpPath + " -i " + networkInterface
                + " -U -w - udp 2>/dev/null & child=$!; "
                + "start=$(awk '{print $22}' /proc/$child/stat 2>/dev/null); "
                + "echo $child $start > " + pidFile
                + "; (sleep " + ShanghaiDiagnostics.HELPER_HARD_LIMIT_SECONDS
                + "; kill -INT $child 2>/dev/null) & guard=$!; "
                + "wait $child; code=$?; kill $guard 2>/dev/null; rm -f " + pidFile
                + "; exit $code";
        return openShanghaiStream(context, command);
    }

    static ShellResult probeShanghaiPcap(Context context) throws IOException {
        return runTrustedRuntimeShellCommand(context, shanghaiPcapProbeCommand(), 16 * 1024);
    }

    static String shanghaiPcapProbeCommand() {
        // Keep early exits inside the subshell so shellWithExit can append the result.
        return "( if [ -x /system/bin/tcpdump ]; then echo /system/bin/tcpdump; "
                + "elif [ -x /vendor/bin/tcpdump ]; then echo /vendor/bin/tcpdump; "
                + "else exit 127; fi; "
                + "if ip link show eth0 >/dev/null 2>&1; then echo interface=eth0; "
                + "else echo interface=any; fi )";
    }

    static ShellResult captureShanghaiSnapshot(Context context) throws IOException {
        String command = "echo '[location]'; dumpsys location; "
                + "echo '[someip-service]'; dumpsys activity services com.ts.car.someip.service; "
                + "echo '[network-addresses]'; ip addr; echo '[network-routes]'; ip route show table all; "
                + "echo '[processes]'; ps -A";
        return runTrustedRuntimeShellCommand(context, command, SHANGHAI_SNAPSHOT_MAX_BYTES);
    }

    static ShellResult stopShanghaiStream(Context context, String token, String channel)
            throws IOException {
        return runTrustedRuntimeShellCommand(context,
                shanghaiStopCommand(token, channel), 16 * 1024, false);
    }

    static String shanghaiStopCommand(String token, String channel) {
        requireShanghaiToken(token);
        if (!("adas".equals(channel) || "pcap".equals(channel))) {
            throw new SecurityException("Unsupported Shanghai channel");
        }
        String signal = "pcap".equals(channel) ? "INT" : "TERM";
        String pidFile = shanghaiPidFile(token, channel);
        return "( if [ -r " + pidFile + " ]; then set -- $(cat " + pidFile
                + "); pid=$1; expected=$2; case $pid:$expected in *[!0-9:]*) exit 65;; esac; "
                + "current=$(awk '{print $22}' /proc/$pid/stat 2>/dev/null); "
                + "if [ -z \"$expected\" ] || [ \"$current\" != \"$expected\" ]; then exit 66; fi; "
                + "kill -" + signal + " $pid 2>/dev/null; code=$?; rm -f "
                + pidFile + "; exit $code; else exit 0; fi )";
    }

    static ShellResult readOwnMockLocationAppOp(Context context) throws IOException {
        String packageName = requireOwnPackage(context);
        int userId = android.os.Process.myUid() / 100000;
        return runTrustedRuntimeShellCommand(context,
                "appops get --user " + userId + " " + packageName + " android:mock_location",
                64 * 1024);
    }

    static ShellResult setOwnMockLocationAppOp(Context context, String mode, boolean uidScoped)
            throws IOException {
        String safeMode = mode == null ? "" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!ShanghaiMockGps.isAppOpMode(safeMode)) {
            throw new SecurityException("Unsupported mock-location app-op mode");
        }
        String packageName = requireOwnPackage(context);
        if (uidScoped && (android.os.Process.myUid() != 2000
                || !"com.android.shell".equals(packageName) || ShellWorkEntryPoint.currentJob == null)) {
            throw new SecurityException("UID mock-location app-op requires the Shanghai shell helper");
        }
        int userId = android.os.Process.myUid() / 100000;
        return runTrustedRuntimeShellCommand(context,
                "appops set " + (uidScoped ? "--uid " : "") + "--user " + userId + " " + packageName
                        + " android:mock_location " + safeMode,
                64 * 1024, false);
    }

    static ShellResult readGpsProviderState(Context context) throws IOException {
        return runTrustedRuntimeShellCommand(context, "dumpsys location gps", 512 * 1024);
    }

    private static String requireOwnPackage(Context context) {
        String packageName = context.getPackageName();
        if (packageName == null || !packageName.matches("[A-Za-z0-9_.]{1,200}")) {
            throw new SecurityException("Invalid current application package");
        }
        return packageName;
    }

    private static void requireShanghaiToken(String token) {
        if (token == null || !SHANGHAI_SESSION_TOKEN.matcher(token).matches()) {
            throw new SecurityException("Invalid Shanghai session token");
        }
    }

    private static String shanghaiPidFile(String token, String channel) {
        return "/data/local/tmp/bydhud-shanghai-" + token + "-" + channel + ".pid";
    }

    private static ShanghaiStreamSession openShanghaiStream(Context context, String command)
            throws IOException {
        if (ShellWorkEntryPoint.currentJob != null) return new ShanghaiStreamSession(
                new ProcessBuilder("/system/bin/sh", "-c", command)
                        .redirectError(ProcessBuilder.Redirect.appendTo(new File(
                                ShellWorkEntryPoint.currentJob, "diagnostic-stderr.log"))).start());
        Context app = context.getApplicationContext();
        Socket socket = new Socket();
        try {
            return new ShanghaiStreamSession(socket, openIsolatedStream(app, socket), command);
        } catch (Exception error) {
            closeExportSocket(socket);
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("Unable to open Shanghai diagnostic stream", error);
        }
    }

    static final class ShanghaiStreamSession implements AutoCloseable {
        private java.lang.Process process;
        private ShanghaiStreamSession(java.lang.Process process) {
            this.socket = null; this.connection = null; this.command = ""; this.process = process;
        }
        private final Socket socket;
        private final Connection connection;
        private final String command;
        private final AtomicBoolean reading = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();

        private ShanghaiStreamSession(Socket socket, Connection connection, String command) {
            this.socket = socket;
            this.connection = connection;
            this.command = command;
        }

        void readTo(OutputStream output) throws IOException {
            if (output == null) throw new IllegalArgumentException("output is required");
            if (closed.get()) throw new IOException("Shanghai stream closed");
            if (!reading.compareAndSet(false, true)) throw new IOException("Shanghai stream already consumed");
            if (process != null) {
                try (java.io.InputStream stream = process.getInputStream()) {
                    byte[] buffer = new byte[64 * 1024]; int read;
                    while (!closed.get() && (read = stream.read(buffer)) != -1) output.write(buffer, 0, read);
                }
                return;
            }
            connection.streamShell(command, output);
        }

        @Override public void close() {
            if (closed.compareAndSet(false, true)) {
                if (process != null) { process.destroy(); try { process.getInputStream().close(); } catch (IOException ignored) { } }
                else closeExportSocket(socket);
            }
        }
    }

    //The collector owns the overall deadline, including its pre-ADB local work.
    static ConfigurationExportSession openConfigurationExport(Context context, long remainingBudgetMs) {
        return openConfigurationExport(context, remainingBudgetMs, false);
    }

    private static ConfigurationExportSession openConfigurationExport(
            Context context, long remainingBudgetMs, boolean canReschedule) {
        long budgetMs = Math.max(0L, Math.min(remainingBudgetMs, VehicleConfigurationReadback.SESSION_TIMEOUT_MS));
        ConfigurationExportSession session = new ConfigurationExportSession(new Socket(), budgetMs, false);
        if (budgetMs == 0L) {
            session.unavailable = exportFailure("skipped", 125, "collection deadline exhausted", "");
            session.stop("session deadline");
            return session;
        }
        session.open(context.getApplicationContext(), canReschedule);
        return session;
    }

    //Full raw-file export has no aggregate deadline; each command and idle read stays bounded.
    static ConfigurationExportSession openFullConfigurationExport(Context context) {
        ConfigurationExportSession session = new ConfigurationExportSession(new Socket(), 0L, true);
        session.open(context.getApplicationContext(), false);
        return session;
    }

    //One foreground export owns one transport. No runtime locks, retries, consent or cache writes.
    static final class ConfigurationExportSession implements AutoCloseable {
        private final Socket socket;
        private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "bydhud-export-deadline");
            thread.setDaemon(true);
            return thread;
        });
        private final long deadlineNanos;
        private final boolean fullExport;
        private final AtomicBoolean busy = new AtomicBoolean();
        private final AtomicBoolean oemRead = new AtomicBoolean();
        private final AtomicReference<String> stopped = new AtomicReference<>();
        private volatile Connection connection;
        private volatile ShellResult unavailable;
        private volatile IOException keyFailure;
        private String apkPath;

        private ConfigurationExportSession(Socket socket, long budgetMs) {
            this(socket, budgetMs, false);
        }

        private ConfigurationExportSession(Socket socket, long budgetMs, boolean fullExport) {
            this.socket = socket;
            this.fullExport = fullExport;
            deadlineNanos = fullExport
                    ? Long.MAX_VALUE
                    : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
            if (!fullExport && budgetMs > 0L) {
                deadlines.schedule(() -> stop("session deadline"),
                        budgetMs, TimeUnit.MILLISECONDS);
            }
        }

        private void open(Context context, boolean canReschedule) {
            if (ShellWorkEntryPoint.currentJob != null) { apkPath = context.getApplicationInfo().sourceDir; return; }
            ScheduledFuture<?> guard = null;
            try {
                long connectDeadline = Math.min(deadlineNanos,
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS));
                guard = guard(CONNECT_TIMEOUT_MS, "connect/auth timeout");
                apkPath = context.getApplicationInfo().sourceDir;
                awaitIsolatedAdmission(socket, connectDeadline, canReschedule);
                KeyPair pair;
                try {
                    pair = new AdbKeyStore(context.getFilesDir()).loadExisting();
                } catch (IOException error) {
                    keyFailure = error;
                    Log.w(TAG, FailureDiagnostics.format(error, "configuration_export", "adb_key"));
                    String detail = error.getCause() == null ? error.getMessage()
                            : FailureDiagnostics.summary(error.getCause(), error.getMessage());
                    unavailable = exportFailure("unavailable", -1, detail, "");
                    stop("key unavailable");
                    return;
                }
                if (stopped.get() != null || Thread.currentThread().isInterrupted()) {
                    throw new IOException("export cancelled before connect");
                }
                socket.connect(new InetSocketAddress(HOST, PORT),
                        awaitIsolatedAdmission(socket, connectDeadline, canReschedule));
                socket.setSoTimeout(awaitIsolatedAdmission(socket, connectDeadline, canReschedule));
                OpenResult opened = Connection.openConnectedSocket(context,
                        AuthorizationPromptMode.NEVER, pair, "", socket, endpointLabel(PORT), 0L, false);
                if (opened.authorizationRequired) {
                    unavailable = exportFailure("denied", 126, "existing ADB key not authorized", "");
                    stop("authorization denied");
                } else {
                    connection = opened.connection;
                    socket.setSoTimeout(fullExport ? FULL_EXPORT_IDLE_TIMEOUT_MS : 0);
                }
            } catch (ConsentDeferred deferred) {
                unavailable = exportFailure("deferred", BACKGROUND_DEFERRED_EXIT_CODE, exportError(deferred), "");
                stop("RSA consent pending");
            } catch (Exception error) {
                String reason = stopped.get();
                boolean timeout = error instanceof SocketTimeoutException
                        || (reason != null && (reason.contains("timeout") || reason.contains("deadline")));
                unavailable = exportFailure(timeout ? "timeout" : "error", timeout ? 124 : -1,
                        reason == null ? exportError(error) : reason + " " + exportError(error), "");
                stop("open failed");
            } finally {
                if (guard != null) guard.cancel(false);
            }
        }

        ShellResult readMailProperty(String property) {
            if (!MailVehicle.allows(property)) throw new IllegalArgumentException("Unknown mail property");
            return execute("getprop " + property, VehicleConfigurationReadback.COMMAND_TIMEOUT_MS);
        }

        ShellResult run(String command) {
            String safe = command == null ? "" : command.trim();
            if (!VehicleConfigurationReadback.isAllowedCommand(safe)
                    && !isVehicleConfigurationCommand(safe)) {
                throw new SecurityException("Configuration export command is not read-only allowlisted");
            }
            return execute(safe, VehicleConfigurationReadback.COMMAND_TIMEOUT_MS);
        }

        ShellResult runFileCommand(String command) {
            String safe = command == null ? "" : command.trim();
            if (!VehicleConfigurationFiles.isAllowedCommand(safe)) {
                throw new SecurityException("Full configuration command is not allowlisted");
            }
            long timeout = fullExport && safe.startsWith("find ")
                    ? FULL_INVENTORY_COMMAND_TIMEOUT_MS
                    : VehicleConfigurationReadback.COMMAND_TIMEOUT_MS;
            return execute(safe, timeout);
        }

        ShellResult runFileCommandLines(String command, ShellLineConsumer consumer) {
            String safe = command == null ? "" : command.trim();
            if (!fullExport || !VehicleConfigurationFiles.isStreamingInventoryCommand(safe)
                    || consumer == null) {
                throw new SecurityException("Full configuration streaming command is not allowlisted");
            }
            return executeLines(safe, FULL_INVENTORY_COMMAND_TIMEOUT_MS, consumer);
        }

        ShellResult runDeclaredDependencyCommand(String command, String packageDeclaredPath) {
            String safe = command == null ? "" : command.trim();
            if (!fullExport || !VehicleConfigurationFiles.isAllowedCommand(safe, packageDeclaredPath)) {
                throw new SecurityException("PackageManager dependency command is not allowlisted");
            }
            return execute(safe, VehicleConfigurationReadback.COMMAND_TIMEOUT_MS);
        }

        long readFile(String path, OutputStream output, long expectedBytes,
                LongConsumer progress) throws IOException {
            return readFile(path, output, expectedBytes, progress, null);
        }

        long readFile(String path, OutputStream output, long expectedBytes,
                LongConsumer progress, String packageDeclaredPath) throws IOException {
            if (!VehicleConfigurationFiles.isAllowedExportPath(path, packageDeclaredPath)) {
                throw new SecurityException("Full configuration path is not allowlisted");
            }
            String safePath = path;
            if (!fullExport) throw new IOException("full export session required");
            if (output == null) throw new IllegalArgumentException("output is required");
            if (expectedBytes < 0L) throw new IllegalArgumentException("expectedBytes < 0");
            if (ShellWorkEntryPoint.currentJob != null) {
                long copied = 0;
                try (java.io.InputStream stream = new java.io.FileInputStream(path)) {
                    byte[] buffer = new byte[64 * 1024]; int count;
                    while (copied < expectedBytes && (count = stream.read(buffer, 0,
                            (int) Math.min(buffer.length, expectedBytes - copied))) != -1) {
                        if (stopped.get() != null || Thread.currentThread().isInterrupted())
                            throw new java.io.InterruptedIOException("Export cancelled");
                        output.write(buffer, 0, count); copied += count; progress.accept(copied);
                    }
                    if (copied != expectedBytes || stream.read() != -1) throw new IOException("Source file size changed");
                    return copied;
                }
            }
            if (unavailable != null) {
                if (keyFailure != null) throw keyFailure;
                throw new IOException(unavailable.error.isEmpty()
                        ? "configuration export transport unavailable" : unavailable.error);
            }
            if (!busy.compareAndSet(false, true)) {
                throw new IOException("export command already in progress");
            }
            try {
                if (Thread.currentThread().isInterrupted()) {
                    stop("cancelled");
                    throw new IOException("configuration file read cancelled");
                }
                if (stopped.get() != null || connection == null) {
                    throw new IOException(String.valueOf(stopped.get()));
                }
                return connection.readFile(safePath, output, expectedBytes, progress);
            } catch (AdbSyncReader.FileUnavailableException error) {
                // A completed sync FAIL or source-size mismatch affects this stream only.
                throw error;
            } catch (IOException | RuntimeException error) {
                if (stopped.get() == null) stop("transport failed");
                throw error;
            } finally {
                busy.set(false);
            }
        }

        ShellResult readOem() {
            long observedAtMs = System.currentTimeMillis();
            long startedNanos = System.nanoTime();
            return readOemUntimed().withTiming(observedAtMs,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
        }

        private ShellResult readOemUntimed() {
            if (!oemRead.compareAndSet(false, true)) {
                return exportFailure("skipped", 125, "OEM readback already requested", "");
            }
            if (unavailable != null) return unavailable;
            try {
                return execute(VehicleConfigurationReadback.launchCommand(apkPath),
                        VehicleConfigurationReadback.OEM_TIMEOUT_MS);
            } catch (SecurityException error) {
                return exportFailure("unsupported", 127, error.getMessage(), "");
            }
        }

        private ShellResult execute(String command, long timeoutMs) {
            return execute(command, timeoutMs, MAX_DIAGNOSTIC_OUTPUT_BYTES);
        }

        private ShellResult execute(String command, long timeoutMs, int maxOutputBytes) {
            long observedAtMs = System.currentTimeMillis();
            long startedNanos = System.nanoTime();
            return executeUntimed(command, timeoutMs, maxOutputBytes).withTiming(observedAtMs,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
        }

        private ShellResult executeUntimed(String command, long timeoutMs, int maxOutputBytes) {
            if (ShellWorkEntryPoint.currentJob != null) {
                if (stopped.get() != null || System.nanoTime() >= deadlineNanos)
                    return exportFailure("skipped", 125, "export stopped", "");
                try { return ShellWorkEntryPoint.command(command, maxOutputBytes,
                        Math.min(timeoutMs, fullExport ? timeoutMs : Math.max(1L,
                        TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())))); }
                catch (IOException error) { return exportFailure("error", -1, error.toString(), ""); }
            }
            if (unavailable != null) return unavailable;
            if (!busy.compareAndSet(false, true)) {
                return exportFailure("skipped", 125, "export command already in progress", "");
            }
            ScheduledFuture<?> guard = null;
            OutputAccumulator output = new OutputAccumulator(maxOutputBytes, true);
            try {
                if (System.nanoTime() >= deadlineNanos) stop("session deadline");
                if (Thread.currentThread().isInterrupted()) stop("cancelled");
                if (stopped.get() != null || connection == null) {
                    return exportFailure("skipped", 125, String.valueOf(stopped.get()), "");
                }
                guard = guard(timeoutMs, "command timeout");
                ShellCapture captured = connection.shell(command + "; echo " + EXIT_MARKER + "$?", output);
                ShellResult result = ShellResult.parse(captured.raw, captured.truncated, captured.droppedBytes);
                if (stopped.get() != null) return interruptedResult(output, null);
                return result;
            } catch (IOException | RuntimeException error) {
                ShellResult result = interruptedResult(output, error);
                stop("transport failed");
                return result;
            } finally {
                if (guard != null) guard.cancel(false);
                busy.set(false);
            }
        }

        private ShellResult executeLines(String command, long timeoutMs, ShellLineConsumer consumer) {
            long observedAtMs = System.currentTimeMillis();
            long startedNanos = System.nanoTime();
            ShellResult result;
            if (ShellWorkEntryPoint.currentJob != null) {
                if (stopped.get() != null || Thread.currentThread().isInterrupted()) {
                    result = streamedFailure("export stopped");
                } else {
                    result = executeLocalLines(command, timeoutMs, consumer);
                }
            } else if (unavailable != null) {
                result = unavailable;
            } else if (!busy.compareAndSet(false, true)) {
                result = exportFailure("skipped", 125, "export command already in progress", "");
            } else {
                ScheduledFuture<?> guard = null;
                try {
                    if (System.nanoTime() >= deadlineNanos) stop("session deadline");
                    if (Thread.currentThread().isInterrupted()) stop("cancelled");
                    if (stopped.get() != null || connection == null) {
                        result = streamedFailure(String.valueOf(stopped.get()));
                    } else {
                        guard = guard(timeoutMs, "command timeout");
                        result = connection.streamShellLines(command + "; echo " + EXIT_MARKER + "$?",
                                consumer);
                        if (stopped.get() != null) result = streamedFailure(String.valueOf(stopped.get()));
                    }
                } catch (IOException | RuntimeException error) {
                    String reason = stopped.get();
                    if (reason == null) {
                        reason = exportError(error);
                        stop("transport failed");
                    }
                    result = streamedFailure(reason);
                } finally {
                    if (guard != null) guard.cancel(false);
                    busy.set(false);
                }
            }
            return result.withTiming(observedAtMs,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos));
        }

        private ShellResult executeLocalLines(String command, long timeoutMs,
                ShellLineConsumer consumer) {
            java.lang.Process process = null;
            Thread deadline = null;
            AtomicBoolean finished = new AtomicBoolean();
            try {
                if (Thread.currentThread().isInterrupted()) return streamedFailure("export cancelled");
                process = new ProcessBuilder("/system/bin/sh", "-c", command)
                        .redirectErrorStream(true).start();
                java.lang.Process running = process;
                AtomicBoolean timedOut = new AtomicBoolean();
                Thread owner = Thread.currentThread();
                long deadlineNanos = System.nanoTime()
                        + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
                deadline = new Thread(() -> {
                    while (!finished.get()) {
                        if (owner.isInterrupted()) {
                            running.destroy();
                            return;
                        }
                        if (System.nanoTime() >= deadlineNanos) {
                            timedOut.set(true);
                            running.destroy();
                            return;
                        }
                        try { Thread.sleep(50L); }
                        catch (InterruptedException ignored) { return; }
                    }
                }, "configuration-inventory-deadline");
                deadline.setDaemon(true);
                deadline.start();
                StreamingLineOutput lines = new StreamingLineOutput(consumer, null);
                try (InputStream input = process.getInputStream()) {
                    byte[] buffer = new byte[16 * 1024];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) {
                            process.destroy();
                            return streamedFailure("export cancelled");
                        }
                        lines.write(buffer, 0, count);
                    }
                }
                if (timedOut.get()) return streamedFailure("command timeout");
                lines.finish();
                int code;
                try {
                    code = process.waitFor();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return streamedFailure("export cancelled");
                }
                return lines.result(code, false);
            } catch (IOException | RuntimeException error) {
                return streamedFailure(exportError(error));
            } finally {
                finished.set(true);
                if (deadline != null) deadline.interrupt();
                if (process != null) process.destroy();
            }
        }

        private ShellResult streamedFailure(String reason) {
            boolean timeout = reason != null && (reason.contains("timeout") || reason.contains("deadline"));
            return new ShellResult("", timeout ? 124 : -1, "", true, 0L,
                    timeout ? "timeout" : "error", reason == null ? "inventory stream failed" : reason);
        }

        private ShellResult interruptedResult(OutputAccumulator output, Exception error) {
            String reason = stopped.get();
            boolean timeout = reason != null && (reason.contains("timeout") || reason.contains("deadline"));
            try {
                ShellCapture captured = output.capture();
                return new ShellResult(captured.raw, timeout ? 124 : -1, captured.raw,
                        captured.truncated, captured.droppedBytes, timeout ? "timeout" : "error",
                        reason == null ? exportError(error) : reason);
            } catch (IOException impossible) {
                return exportFailure(timeout ? "timeout" : "error", timeout ? 124 : -1,
                        reason == null ? exportError(error) : reason, "");
            }
        }

        private ScheduledFuture<?> guard(long timeoutMs, String reason) {
            long remaining = fullExport
                    ? Long.MAX_VALUE
                    : Math.max(0L, deadlineNanos - System.nanoTime());
            long operationBudget = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            String expiry = remaining <= operationBudget ? "session deadline" : reason;
            return deadlines.schedule(() -> stop(expiry), Math.min(remaining,
                    operationBudget), TimeUnit.NANOSECONDS);
        }

        private void stop(String reason) {
            if (stopped.compareAndSet(null, reason)) {
                closeExportSocket(socket);
                deadlines.shutdownNow();
            }
        }

        @Override public void close() {
            stop("closed/cancelled");
            deadlines.shutdownNow();
        }
    }

    private static ShellResult exportFailure(String status, int code, String error, String output) {
        return new ShellResult(output, code, output, false, 0L, status, error);
    }

    private static String exportError(Exception error) {
        return error == null ? "export interrupted" : error.getClass().getName() + ": " + error.getMessage();
    }

    private static void closeExportSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) { }
        synchronized (FOREGROUND_CONSENT) { FOREGROUND_CONSENT.notifyAll(); }
    }

    //closes only the socket waiting for RSA approval so a manual retry can prompt immediately.
    static AuthorizationCancellation cancelPendingAuthorization() {
        return cancelPendingAuthorization(null);
    }

    //A delayed FORCE may replace only the generation it was admitted under.
    static AuthorizationCancellation cancelPendingAuthorization(Long expectedGeneration) {
        Socket socket;
        long generation;
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            if (expectedGeneration != null
                    && expectedGeneration != authorizationCancellationGeneration) {
                return null;
            }
            authorizationCancellationGeneration++;
            generation = authorizationCancellationGeneration;
            authorizationCancellationPending = true;
            socket = pendingAuthorizationSocket;
            pendingAuthorizationSocket = null;
        }
        if (socket != null) {
            closeQuietly(socket);
        }
        return new AuthorizationCancellation(generation, socket != null);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static String adbKeyFingerprint(Context context) {
        try {
            KeyPair keyPair = loadOrCreateKeyPair(context.getApplicationContext());
            String cached = cachedKeyFingerprint;
            return cached.isEmpty() ? fingerprint(keyPair) : cached;
        } catch (Exception e) {
            Log.w(TAG, "ADB key fingerprint unavailable", e);
            return "unavailable";
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static Result grantNavCapturePermissions(Context context) {
        return grantNavCapturePermissions(context, AuthorizationPromptMode.AUTO_ONCE);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static Result grantNavCapturePermissions(
            Context context,
            AuthorizationPromptMode authorizationPromptMode) {
        return grantNavCapturePermissions(
                context, authorizationPromptMode, authorizationCancellationGeneration());
    }

    static Result grantNavCapturePermissions(
            Context context,
            AuthorizationPromptMode authorizationPromptMode,
            long authorizationGeneration) {
        //Own the consent window before cancelling an older prompt, so its late completion cannot
        //reopen background handshakes; only this request's token is released, whatever the outcome.
        long consentToken = authorizationPromptMode == AuthorizationPromptMode.NEVER ? 0L
                : beginForegroundAuthorization(android.os.SystemClock.elapsedRealtime());
        try {
            AuthorizationCancellation forceCancellation = null;
            if (authorizationPromptMode == AuthorizationPromptMode.FORCE) {
                forceCancellation = cancelPendingAuthorization(authorizationGeneration);
                if (forceCancellation == null) {
                    return authorizationSuperseded(context, "force_start");
                }
                authorizationGeneration = forceCancellation.generation;
            }
            synchronized (PERMISSION_GRANT_LOCK) {
                permissionGrantInProgress = true;
                try {
                    if (authorizationPromptMode != AuthorizationPromptMode.NEVER
                            && !isAuthorizationGenerationCurrent(authorizationGeneration)) {
                        return authorizationSuperseded(context, "grant_lock");
                    }
                    if (forceCancellation != null
                            && !clearPendingAuthorizationCancellation(forceCancellation.generation)) {
                        return authorizationSuperseded(context, "force_release");
                    }
                    return grantNavCapturePermissionsLocked(
                            context, authorizationPromptMode, authorizationGeneration);
                } finally {
                    permissionGrantInProgress = false;
                }
            }
        } finally {
            endForegroundAuthorization(consentToken);
        }
    }

    //serializes permission repair so service and UI authorization attempts cannot overlap.
    private static Result grantNavCapturePermissionsLocked(
            Context context,
            AuthorizationPromptMode authorizationPromptMode,
            long authorizationGeneration) {
        Context appContext = context.getApplicationContext();
        String normalizedPackage = appContext.getPackageName();
        NavPermissionStatus before = NavPermissionStatus.check(appContext);
        NavRuntimePermissionStatus runtimeBefore = NavRuntimePermissionStatus.check(appContext);
        if (authorizationPromptMode == AuthorizationPromptMode.NEVER) before = runtimeBefore.settings;
        if (runtimeBefore.readyForCapture()
                && canShortCircuitReadyForCapture(appContext, authorizationPromptMode)) {
            return Result.alreadyGranted(runtimeBefore.summary());
        }
        boolean grantNotificationListener = !before.notificationListenerEnabled;
        boolean grantAccessibilityService = !before.accessibilityServiceEnabled;
        boolean grantAccessibilityMaster = !before.accessibilityMasterEnabled;
        boolean grantStorageRead = !before.storageReadEnabled;
        boolean grantStorageWrite = !before.storageWriteEnabled;
        AppEventLogger.event(appContext, "adb_bridge targets"
                + " notification=" + grantNotificationListener
                + " accessibility=" + grantAccessibilityService
                + " accessibilityMaster=" + grantAccessibilityMaster
                + " storageRead=" + grantStorageRead
                + " storageWrite=" + grantStorageWrite
                + " forceStorageAppOps="
                + (authorizationPromptMode == AuthorizationPromptMode.FORCE));

        Connection connection = null;
        String stage = "connect";
        try {
            // Only background repair may skip transport; initial/manual RSA keeps its handshake.
            if (authorizationPromptMode == AuthorizationPromptMode.NEVER && before.captureGranted()) {
                stage = "background_repair_admission";
                NavPermissionRuntimeProbe.BindingState binding = NavPermissionRuntimeProbe.BindingState.BOUND;
                if (!runtimeBefore.accessibilityServiceConnected) {
                    try {
                        binding = NavPermissionRuntimeProbe.accessibilityBindingState(appContext);
                    } catch (Exception error) {
                        Log.w(TAG, "Background Accessibility state unknown", error);
                        AppEventLogger.event(appContext, FailureDiagnostics.format(
                                error, "adb_permission_grant", "background_accessibility_probe"));
                        binding = NavPermissionRuntimeProbe.BindingState.UNKNOWN;
                    }
                }
                if (!backgroundRepairNeedsAdb(authorizationPromptMode, before.captureGranted(),
                        runtimeBefore.accessibilityServiceConnected, binding)) {
                    AppEventLogger.event(appContext, "adb_bridge background_transport skipped"
                            + " reason=no_shell_work accessibility=" + binding);
                    if (!runtimeBefore.notificationListenerConnected) {
                        NavNotificationListenerService.requestRuntimeRebind(appContext, "background-permission-repair");
                    }
                    stage = "readback_runtime_without_adb";
                    return waitForRuntimeReady(appContext, "", false);
                }
            }
            stage = "connect";
            OpenResult openResult = Connection.open(
                    appContext, authorizationPromptMode, authorizationGeneration);
            if (openResult.authorizationRequired) {
                if (openResult.authorizationPromptSent) {
                    return Result.authorizationRequired(
                            "ADB RSA prompt sent; authorization was not completed before timeout.");
                }
                return Result.authorizationRequired(
                        "ADB key is not authorized.");
            }
            connection = openResult.connection;
            if (authorizationPromptMode != AuthorizationPromptMode.NEVER
                    && !isAuthorizationGenerationCurrent(authorizationGeneration)) {
                return authorizationSuperseded(appContext, "grant_connected");
            }
            String endpointSuffix = openResult.endpointLabel.isEmpty()
                    ? ""
                    : " via " + openResult.endpointLabel;

            //A healthy runtime with a new/forced key only needs the successful handshake above.
            if (runtimeBefore.readyForCapture()
                    && authorizationPromptMode != AuthorizationPromptMode.FORCE) {
                return Result.alreadyGranted(runtimeBefore.summary() + endpointSuffix);
            }

            stage = "read_notification_listeners";
            ShellResult notification = connection.shellWithExit(
                    "settings get secure " + NavPermissionGrantPlan.NOTIFICATION_LISTENERS);
            if (!notification.success()) {
                return permissionGrantFailure(appContext, stage,
                        "settings get notification listeners failed: "
                                + notification.shortDetail());
            }
            stage = "read_accessibility_services";
            ShellResult accessibility = connection.shellWithExit(
                    "settings get secure " + NavPermissionGrantPlan.ACCESSIBILITY_SERVICES);
            if (!accessibility.success()) {
                return permissionGrantFailure(appContext, stage,
                        "settings get accessibility services failed: "
                                + accessibility.shortDetail());
            }

            stage = "build_grant_plan";
            NavPermissionGrantPlan plan = NavPermissionGrantPlan.fromCurrentSettings(
                    appContext,
                    normalizedPackage,
                    notification.output,
                    accessibility.output,
                    grantNotificationListener,
                    grantAccessibilityService,
                    grantAccessibilityMaster);
            if (!plan.isValid()) {
                return permissionGrantFailure(appContext, stage,
                        "ADB grant plan rejected: " + plan.error);
            }
            for (String command : plan.shellCommands) {
                stage = "grant_command";
                AppEventLogger.event(appContext, "adb_bridge targeted_command " + command);
                ShellResult result = connection.shellWithExit(command);
                if (!result.success()) {
                    return permissionGrantFailure(appContext, stage,
                            "ADB grant command failed: " + command
                                    + " -> " + result.shortDetail());
                }
            }
            stage = "grant_storage_permissions";
            grantStoragePermissionsBestEffort(
                    connection,
                    appContext,
                    normalizedPackage,
                    grantStorageRead,
                    grantStorageWrite,
                    authorizationPromptMode == AuthorizationPromptMode.FORCE);
            if (grantNotificationListener) {
                stage = "allow_notification_listener";
                String notificationCommand = notificationAllowListenerCommand(
                        appContext, normalizedPackage);
                if (notificationCommand.isEmpty()) {
                    return permissionGrantFailure(appContext, stage,
                            "Notification listener command plan rejected");
                }
                ShellResult notificationAllow = connection.shellWithExit(
                        notificationCommand);
                if (notificationAllow.success()) {
                    AppEventLogger.event(appContext,
                            "adb_bridge notification_allow_listener success");
                } else {
                    AppEventLogger.event(appContext,
                            "adb_bridge notification_allow_listener failed "
                                    + notificationAllow.shortDetail());
                }
            }

            if (grantNotificationListener || !runtimeBefore.notificationListenerConnected) {
                stage = "rebind_notification_listener";
                NavNotificationListenerService.requestRuntimeRebind(appContext, "adb-grant");
            }
            stage = "rebind_accessibility_service";
            Result accessibilityRebindResult = rebindAccessibilityRuntimeIfNeeded(
                    connection, appContext, normalizedPackage);
            if (accessibilityRebindResult != null) {
                return accessibilityRebindResult;
            }

            stage = "readback_permissions";
            NavPermissionStatus after = waitForSettingsGranted(appContext);
            if (!after.captureGranted()) {
                return Result.postGrantVerification(after, "endpoint=" + endpointSuffix);
            }
            stage = "readback_runtime_readiness";
            return waitForRuntimeReady(appContext, endpointSuffix, true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            AppEventLogger.event(appContext, FailureDiagnostics.format(
                    e, "adb_permission_grant", stage));
            return Result.partial("readback_runtime_without_adb".equals(stage)
                    ? "Interrupted while waiting for capture services"
                    : "ADB grant interrupted while waiting for runtime services");
        } catch (IOException e) {
            Log.w(TAG, "ADB permission grant failed at " + stage, e);
            AppEventLogger.event(appContext, FailureDiagnostics.format(
                    e, "adb_permission_grant", stage));
            String detail = FailureDiagnostics.summary(e, stage);
            if (e instanceof AdbConnectException) {
                return Result.adbUnavailable(
                        "ADB bridge could not be reached. Check that debugging is enabled. "
                                + detail);
            }
            if (connection != null) {
                return Result.failed("ADB is connected, but " + stage
                        + " failed. " + detail);
            }
            return Result.failed("ADB setup failed during " + stage + ". " + detail);
        } catch (Exception e) {
            Log.e(TAG, "ADB grant failed", e);
            AppEventLogger.event(appContext, FailureDiagnostics.format(
                    e, "adb_permission_grant", stage));
            return Result.failed(FailureDiagnostics.summary(e, stage));
        } finally {
            if (connection != null) {
                connection.close();
            }
        }
    }

    static boolean backgroundRepairNeedsAdb(AuthorizationPromptMode mode, boolean settingsGranted,
            boolean accessibilityConnected, NavPermissionRuntimeProbe.BindingState binding) {
        return mode != AuthorizationPromptMode.NEVER || !settingsGranted
                || (!accessibilityConnected && binding == NavPermissionRuntimeProbe.BindingState.NOT_BOUND);
    }

    private static Result permissionGrantFailure(Context context, String stage, String detail) {
        AppEventLogger.event(context, "adb_permission_grant stage=" + stage
                + " code=FAILED detail=" + (detail == null ? "unknown" : detail));
        return Result.failed("ADB is connected, but " + stage + " failed. "
                + (detail == null || detail.isEmpty() ? "Cause unknown." : detail));
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void grantStoragePermissionsBestEffort(
            Connection connection,
            Context appContext,
            String normalizedPackage,
            boolean grantRead,
            boolean grantWrite,
            boolean forceAppOps) throws IOException {
        for (String command : storageGrantCommands(
                normalizedPackage, grantRead, grantWrite, forceAppOps)) {
            ShellResult result = connection.shellWithExit(command);
            if (result.success()) {
                AppEventLogger.event(appContext,
                        "adb_bridge storage_grant success command=" + command);
            } else {
                AppEventLogger.event(appContext,
                        "adb_bridge storage_grant failed command=" + command
                                + " " + result.shortDetail());
            }
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static List<String> storageGrantCommands(
            String normalizedPackage,
            boolean grantRead,
            boolean grantWrite,
            boolean forceAppOps) {
        List<String> commands = new ArrayList<>();
        if (grantRead) {
            commands.add("pm grant " + normalizedPackage
                    + " android.permission.READ_EXTERNAL_STORAGE");
        }
        if (grantRead || forceAppOps) {
            commands.add("appops set " + normalizedPackage + " READ_EXTERNAL_STORAGE allow");
        }
        if (grantWrite) {
            commands.add("pm grant " + normalizedPackage
                    + " android.permission.WRITE_EXTERNAL_STORAGE");
        }
        if (grantWrite || forceAppOps) {
            commands.add("appops set " + normalizedPackage + " WRITE_EXTERNAL_STORAGE allow");
        }
        if (grantRead || grantWrite || forceAppOps) {
            commands.add("appops set " + normalizedPackage + " LEGACY_STORAGE allow");
        }
        return commands;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static ShellResult runRuntimeShellCommand(Context context, String command) throws IOException {
        return runRuntimeShellCommand(context, command, true);
    }

    /** Mutations use readback before a caller decides whether sending again is safe. */
    static ShellResult runRuntimeShellCommandOnce(Context context, String command) throws IOException {
        return runRuntimeShellCommand(context, command, false);
    }

    private static ShellResult runRuntimeShellCommand(
            Context context, String command, boolean retryTransportFailure) throws IOException {
        String safeCommand = command == null ? "" : command.trim();
        if (!isAllowedRuntimeShellCommand(safeCommand)) {
            throw new SecurityException("ADB runtime command is not allowed: " + safeCommand);
        }
        boolean outputWrite = MOVE_STACK_COMMAND.matcher(safeCommand).matches()
                || RESIZE_TASK_COMMAND.matcher(safeCommand).matches()
                || AUTO_CONTAINER_COMMAND.matcher(safeCommand).matches();
        if (outputWrite && !ShanghaiOutputGate.enterWrite()) {
            return exportFailure("skipped", 125, "Shanghai output is suspended", "");
        }
        try {
            return runTrustedRuntimeShellCommand(context, safeCommand, 0, retryTransportFailure);
        } finally {
            if (outputWrite) ShanghaiOutputGate.leaveWrite();
        }
    }

    //keeps AutoContainer values behind the same authenticated allowlist as task moves.
    static ShellResult runAutoContainer(Context context, int value) throws IOException {
        if (value != 16 && value != 17 && value != 18) {
            throw new SecurityException("Unsupported AutoContainer value: " + value);
        }
        if (!ShanghaiOutputGate.enterWrite()) {
            return exportFailure("skipped", 125, "Shanghai output is suspended", "");
        }
        try {
            ShellResult lowercase = normalizeAutoContainerResult(runRuntimeShellCommand(
                    context, autoContainerCommand("auto_container", value)));
            if (lowercase.success() || !isUnknownServiceResult(lowercase)) {
                return lowercase;
            }
            return normalizeAutoContainerResult(runRuntimeShellCommand(
                    context, autoContainerCommand("AutoContainer", value)));
        } finally {
            ShanghaiOutputGate.leaveWrite();
        }
    }

    private static String autoContainerCommand(String service, int value) {
        if (!("auto_container".equals(service) || "AutoContainer".equals(service))
                || (value != 16 && value != 17 && value != 18)) {
            throw new IllegalArgumentException("Unsupported AutoContainer request");
        }
        return "service call " + service + " 2 i32 1000 i32 " + value + " s16 '\"\"'";
    }

    private static boolean isUnknownServiceResult(ShellResult result) {
        if (result == null || result.success()) {
            return false;
        }
        String detail = result.shortDetail().toLowerCase(java.util.Locale.ROOT);
        return detail.contains("unknown service")
                || detail.contains("service not found")
                || detail.contains("can't find service")
                || detail.contains("cannot find service")
                || detail.contains("not found");
    }

    private static ShellResult normalizeAutoContainerResult(ShellResult result) {
        if (result == null || !result.success()) return result;
        if (isSuccessfulAutoContainerResponse(result.exitCode, result.output)) {
            return result;
        }
        return new ShellResult(result.output, 1, result.raw,
                result.truncated, result.droppedBytes);
    }

    static boolean isSuccessfulAutoContainerResponse(int exitCode, String output) {
        if (exitCode != 0) return false;
        String safe = output == null ? "" : output.toLowerCase(java.util.Locale.ROOT);
        return !safe.contains("exception") && !safe.contains("does not exist")
                && !safe.contains("not found") && !safe.contains("unknown service");
    }

    static ShellResult runDiagnosticShellCommand(Context context, String command)
            throws IOException {
        String safeCommand = command == null ? "" : command.trim();
        if (!isAllowedDiagnosticShellCommand(safeCommand)) {
            throw new SecurityException("ADB diagnostic command is not allowed: " + safeCommand);
        }
        return runTrustedRuntimeShellCommand(
                context, safeCommand, MAX_DIAGNOSTIC_OUTPUT_BYTES);
    }

    static ShellResult launchInstrumentProxy(
            Context context, String apkPath, long generation, String nonce,
            int appUid, String launchToken, int appVersionCode)
            throws IOException {
        String command = instrumentProxyLaunchCommand(
                apkPath, generation, nonce, appUid, launchToken, appVersionCode);
        // A transport timeout does not mean app_process failed to start. Never replay it.
        return runTrustedRuntimeShellCommand(context, command, 4096, false, true);
    }

    static ShellResult captureGMapsIdentityEvidence(Context context) {
        requireOwnPackage(context);
        String path = context.getApplicationInfo().sourceDir;
        if (path == null || path.contains("..")
                || !path.matches("/data/app/[A-Za-z0-9_./+=:~-]{1,500}/base\\.apk")) {
            throw new SecurityException("Invalid diagnostic APK path");
        }
        int user = android.os.Process.myUid() / 100000;
        String visibility = gMapsPackageQueryUnsupported
                ? "echo 'mapsCanQueryHudCapability=unsupported cached=true'"
                : "/system/bin/app_process -Djava.class.path=" + path
                + " /system/bin com.bydhud.app.GMapsIdentityDiagnostics "
                + user + "; echo visibility_exit=$?";
        String command = "echo '[visibility]'; " + visibility + "; echo '[hud-pending-intents]'; "
                + "dumpsys -t 3 activity intents com.bydhud.app; echo intents_exit=$?; "
                + "echo '[package-uids]'; cmd package list packages -U --user " + user + " com.bydhud.app; "
                + "echo hud_package_exit=$?; cmd package list packages -U --user " + user + " app.revanced.android.apps.maps; "
                + "echo maps_package_exit=$?";
        // Isolated, existing-key-only connection: this evidence must not hold up Instrument launch.
        try (ConfigurationExportSession session = openConfigurationExport(context, 10_000L, true)) {
            ShellResult result = session.execute(command, 8_000L, 32 * 1024);
            // app_process exits after each probe; retain its capability result in the HUD process.
            for (String line : result.output.split("\\r?\\n")) {
                if ("[hud-pending-intents]".equals(line)) break;
                if (GMapsIdentityDiagnostics.QUERY_UNSUPPORTED.equals(line)) {
                    gMapsPackageQueryUnsupported = true;
                    break;
                }
            }
            return result;
        }
    }

    static int instrumentProxyPid(ShellResult launchResult) {
        if (launchResult == null || !launchResult.success()) return -1;
        String output = launchResult.output == null ? "" : launchResult.output.trim();
        for (String value : output.split("\\s+")) {
            if (!value.matches("[0-9]{1,10}")) continue;
            try {
                int pid = Integer.parseInt(value);
                if (pid > 0) return pid;
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    static String instrumentProxyStartupDiagnostic(
            Context context, InstrumentProxyStore.Identity expected) throws IOException {
        if (expected == null || !expected.isValid()) return "identity=missing";
        String path = instrumentProxyStartupDiagnosticPath(expected.uid, expected.generation);
        String alive = expected.pid > 0
                ? "[ -d /proc/" + expected.pid + " ] && echo pidAlive=1 || echo pidAlive=0"
                : "echo pidAlive=unknown";
        ShellResult result = runTrustedRuntimeShellCommand(context,
                alive + "; if [ -f " + path + " ]; then tail -c "
                        + INSTRUMENT_STARTUP_DIAGNOSTIC_BYTES + " " + path
                        + "; else echo startupLog=missing; fi",
                INSTRUMENT_STARTUP_DIAGNOSTIC_BYTES + 512);
        if (!result.success() || result.truncated) {
            throw new IOException("Instrument startup diagnostic read failed: exit="
                    + result.exitCode + " truncated=" + result.truncated);
        }
        return sanitizeInstrumentProxyStartupDiagnostic(result.output);
    }

    static void clearInstrumentProxyStartupDiagnostic(
            Context context, InstrumentProxyStore.Identity expected) throws IOException {
        if (expected == null || !expected.isValid()) return;
        runTrustedRuntimeShellCommand(context, "rm -f "
                + instrumentProxyStartupDiagnosticPath(expected.uid, expected.generation) + " "
                + instrumentProxyStartupDiagnosticPath(expected.uid, expected.generation) + ".pid");
    }

    // One monotonic budget includes contention, the handshake and blocking reads. The watchdog
    // may only interrupt the socket while this stop owns the shared transport lock.
    private static final class StopBudget implements AutoCloseable {
        private final java.util.Timer timer = new java.util.Timer("bydhud-stop-deadline", true);
        private long deadlineMs;
        private Socket active;
        private java.util.TimerTask timeout;

        StopBudget(long deadlineMs) {
            this.deadlineMs = Math.min(deadlineMs, android.os.SystemClock.elapsedRealtime() + READ_TIMEOUT_MS);
        }

        void beginReadback() throws SocketTimeoutException {
            long now = android.os.SystemClock.elapsedRealtime();
            deadlineMs = now + InstrumentProxyStop.readbackBudget(deadlineMs - now);
        }

        long remaining() throws IOException {
            if (Thread.currentThread().isInterrupted())
                throw new java.io.InterruptedIOException("Instrument stop interrupted");
            long ms = deadlineMs - android.os.SystemClock.elapsedRealtime();
            if (ms <= 0L) throw new SocketTimeoutException("Instrument stop deadline elapsed");
            return ms;
        }

        void acquire() throws IOException {
            try {
                if (!RUNTIME_CONNECTION_LOCK.tryLock(remaining(), TimeUnit.MILLISECONDS))
                    throw new SocketTimeoutException("Instrument stop waiting for ADB transport");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for Instrument transport", e);
            }
        }

        synchronized void watch(Socket socket) throws IOException {
            long ms = remaining();
            active = socket;
            if (timeout != null) return;
            timeout = new java.util.TimerTask() {
                @Override public void run() {
                    synchronized (StopBudget.this) {
                        if (timeout == this && active != null) closeQuietly(active);
                    }
                }
            };
            timer.schedule(timeout, ms);
        }

        synchronized void releaseSocket() {
            if (timeout != null) timeout.cancel();
            timeout = null;
            if (active != null && active.isClosed() && runtimeConnection != null
                    && runtimeConnection.socket == active) {
                runtimeConnection = null;
                runtimeLastUsedMs = 0L;
            }
            active = null;
        }

        ShellResult read(Context context, String command) throws IOException {
            ShellResult result = runTrustedRuntimeShellCommand(context, command, 0, true, false, this);
            remaining();
            return result;
        }

        @Override public void close() {
            timer.cancel();
        }
    }

    static ShellResult stopInstrumentProxy(Context context, InstrumentProxyStore.Identity expected,
            InstrumentProxyStop stop, long deadlineMs) throws IOException {
        if (expected == null || !expected.isValid()) return new ShellResult("", 0, "");
        return stopVerifiedProxies(context, expected.processName, expected, stop, deadlineMs);
    }

    static ShellResult stopLegacyInstrumentProxy(Context context, int appUid,
            InstrumentProxyStop stop, long deadlineMs) throws IOException {
        return stopVerifiedProxies(context, InstrumentProxyContract.legacyProcessName(appUid),
                null, stop, deadlineMs);
    }

    private static ShellResult stopVerifiedProxies(Context context, String processName,
            InstrumentProxyStore.Identity expected, InstrumentProxyStop stop, long deadlineMs)
            throws IOException {
        boolean legacy = expected == null;
        try (StopBudget budget = new StopBudget(deadlineMs)) {
            if (!stop.resume(processName)) {
                ShellResult lookup = !legacy && expected.pid > 0
                        ? new ShellResult(Integer.toString(expected.pid), 0, "")
                        : budget.read(context, "pidof " + processName);
                if (confirmsPidAbsent(lookup, null)) return new ShellResult("", 0, lookup.raw);
                if (!lookup.success()) return lookup;
                if (lookup.truncated) throw new IOException("Truncated Instrument proxy PID lookup");
                for (String pid : lookup.output.trim().split("\\s+")) {
                    if (!InstrumentProxyStop.validPid(pid))
                        throw new IOException("Unexpected Instrument proxy pid: " + pid);
                    String proc = "cat /proc/" + pid + "/";
                    ShellResult status = budget.read(context, proc + "status");
                    if (status.deferred() || status.exitCode == 126) return status;
                    ShellResult cmdline = budget.read(context, proc + "cmdline");
                    if (cmdline.deferred() || cmdline.exitCode == 126) return cmdline;
                    ShellResult stat = budget.read(context, proc + "stat");
                    if (stat.deferred() || stat.exitCode == 126) return stat;
                    InstrumentProcessIdentity identity = InstrumentProcessIdentity.parse(
                            status.output, cmdline.output, stat.output);
                    if (!status.success() || !cmdline.success() || !stat.success()
                            || status.truncated || cmdline.truncated || stat.truncated
                            || !stat.output.startsWith(pid + " (") || !identity.isVerifiable()) {
                        ShellResult again = budget.read(context, "pidof " + processName);
                        if (again.deferred() || again.exitCode == 126) return again;
                        if (confirmsPidAbsent(again, pid)) continue;
                        throw new IOException("Unable to verify Instrument proxy pid=" + pid
                                + " uid=" + identity.uidSummary + " cmdline=" + identity.sanitizedCmdline()
                                + " cmdlineExit=" + cmdline.exitCode + " status=" + status.shortDetail()
                                + " stat=" + stat.shortDetail() + " pidof=" + again.shortDetail());
                    }
                    if (legacy && !identity.matchesLegacy(processName)) {
                        throw new IOException("Refusing unexpected legacy Instrument proxy pid=" + pid
                                + " uid=" + identity.uidSummary + " cmdline=" + identity.sanitizedCmdline());
                    }
                    if (!legacy && !identity.matches(expected, Integer.parseInt(pid))) {
                        AppEventLogger.event(context, "instrument_proxy cleanup_identity_not_owned pid=" + pid
                                + " uid=" + identity.uidSummary + " startTicks=" + identity.startTimeTicks
                                + " generation=" + expected.generation);
                        continue;
                    }
                    stop.verified(pid, identity.startTimeTicks);
                    AppEventLogger.event(context, "instrument_proxy cleanup_identity pid=" + pid
                            + " name=" + identity.name + " uid=" + identity.uidSummary
                            + " startTicks=" + identity.startTimeTicks
                            + (legacy ? " legacy=true" : " generation=" + expected.generation));
                }
                String command = stop.dispatchOnce();
                if (command == null) {
                    if (!legacy) return new ShellResult("", 0, lookup.raw);
                    // Every initial PID vanished during verification. A new legacy PID still
                    // prevents marking migration complete, even though there is nothing to kill.
                    budget.beginReadback();
                    return confirmInstrumentStop(context, processName, true, stop, budget);
                }
                try {
                    ShellResult killed = runTrustedRuntimeShellCommand(context, command, 0, false, false, budget);
                    if (killed.deferred()) {
                        stop.deferredBeforeDispatch();
                        return killed;
                    }
                    if (killed.exitCode == 126 && killed.raw.isEmpty()) return killed;
                    if (!killed.success()) {
                        stop.dispatchFailure = new IOException("Instrument stop " + killed.shortDetail());
                    }
                } catch (IOException error) {
                    // OPEN might have reached adbd. A second kill could hit a reused PID.
                    stop.dispatchFailure = error;
                }
                if (stop.dispatchFailure != null) {
                    AppEventLogger.event(context, "instrument_proxy stop uncertain name=" + processName
                            + " replay=false " + FailureDiagnostics.format(
                                    stop.dispatchFailure, "instrument_proxy", "kill"));
                }
            }
            try {
                budget.beginReadback();
                ShellResult result = confirmInstrumentStop(context, processName, legacy, stop, budget);
                if (result.deferred()) return result;
                if (!result.success() && stop.dispatchFailure != null)
                    throw new IOException("Instrument stop readback " + result.shortDetail());
                AppEventLogger.event(context, "instrument_proxy stop readback name=" + processName
                        + " confirmed=" + result.success() + " exit=" + result.exitCode);
                return result;
            } catch (IOException failure) {
                AppEventLogger.event(context, "instrument_proxy stop readback name=" + processName
                        + " confirmed=false " + FailureDiagnostics.format(failure, "instrument_proxy", "readback"));
                if (stop.dispatchFailure == null) throw failure;
                stop.dispatchFailure.addSuppressed(failure);
                throw stop.dispatchFailure;
            }
        }
    }

    private static ShellResult confirmInstrumentStop(Context context, String name, boolean legacy,
            InstrumentProxyStop stop, StopBudget budget) throws IOException {
        String lookupCommand = "pidof " + name;
        for (;;) {
            ShellResult lookup = budget.read(context, lookupCommand);
            if (confirmsPidAbsent(lookup, null)) return new ShellResult("", 0, lookup.raw);
            if (!lookup.success()) return lookup;
            if (lookup.truncated) throw new IOException("Truncated Instrument stop readback");
            boolean originalStillPresent = false;
            for (String pid : lookup.output.trim().split("\\s+")) {
                if (!InstrumentProxyStop.validPid(pid))
                    throw new IOException("Invalid Instrument stop readback " + lookup.shortDetail());
                if (!stop.targets(pid)) continue;
                ShellResult stat = budget.read(context, "cat /proc/" + pid + "/stat");
                if (stat.deferred() || stat.exitCode == 126) return stat;
                if (!stat.success()) {
                    // The process may have exited between pidof and /proc/stat.
                    ShellResult again = budget.read(context, lookupCommand);
                    if (again.deferred() || again.exitCode == 126) return again;
                    if (confirmsPidAbsent(again, pid)) continue;
                    throw new IOException("Instrument stop stat=" + stat.shortDetail()
                            + " pidof=" + again.shortDetail());
                }
                if (stat.truncated || !stat.output.startsWith(pid + " ("))
                    throw new IOException("Invalid Instrument stat " + stat.shortDetail());
                if (stop.sameProcess(pid, InstrumentProxyContract.processStartTimeTicks(stat.output))) {
                    originalStillPresent = true;
                }
            }
            if (!InstrumentProxyStop.mustWait(legacy, originalStillPresent))
                return new ShellResult("", 0, lookup.raw);
            try {
                Thread.sleep(Math.min(40L, budget.remaining()));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for Instrument exit", error);
            }
        }
    }

    static boolean confirmsPidAbsent(ShellResult lookup, String expectedPid) {
        if (lookup == null || lookup.truncated) return false;
        String output = lookup.output.trim();
        if (output.isEmpty()) return lookup.success() || lookup.exitCode == 1;
        if (expectedPid == null || !lookup.success()) return false;
        for (String pid : output.split("\\s+")) {
            if (!InstrumentProxyStop.validPid(pid) || pid.equals(expectedPid)) return false;
        }
        return true;
    }

    private static final class InstrumentProcessIdentity {
        final String name;
        final String uidSummary;
        final boolean shellUid;
        final String cmdline;
        final long startTimeTicks;

        private InstrumentProcessIdentity(String name, String uidSummary,
                boolean shellUid, String cmdline, long startTimeTicks) {
            this.name = name;
            this.uidSummary = uidSummary;
            this.shellUid = shellUid;
            this.cmdline = cmdline;
            this.startTimeTicks = startTimeTicks;
        }

        static InstrumentProcessIdentity parse(
                String status, String rawCmdline, String stat) {
            String safeStatus = status == null ? "" : status;
            String name = capture(safeStatus, "(?m)^Name:\\s*([^\\r\\n]+)$");
            String uid = capture(safeStatus, "(?m)^Uid:\\s*([^\\r\\n]+)$");
            boolean shellUid = uid.matches("2000(?:\\s+2000){3}");
            String cmdline = rawCmdline == null ? ""
                    : rawCmdline.replace('\0', ' ').trim().replaceAll("\\s+", " ");
            return new InstrumentProcessIdentity(name, uid, shellUid, cmdline,
                    InstrumentProxyContract.processStartTimeTicks(stat));
        }

        boolean matches(InstrumentProxyStore.Identity expected, int actualPid) {
            if (expected == null || !expected.isValid() || !shellUid) return false;
            if (expected.pid > 0 && expected.pid != actualPid) return false;
            if (!cmdline.equals(expected.processName)
                    && !cmdline.startsWith(expected.processName + " ")) return false;
            return expected.startTimeTicks <= 0L
                    || expected.startTimeTicks == startTimeTicks;
        }

        boolean isVerifiable() {
            return !uidSummary.isEmpty() && !cmdline.isEmpty() && startTimeTicks > 0L;
        }

        boolean matchesLegacy(String processName) {
            String expected = processName == null ? "" : processName.trim();
            return expected.matches("bydh[0-9]{5,10}")
                    && shellUid
                    && cmdline.equals(expected);
        }

        String sanitizedCmdline() {
            String sanitized = cmdline.replaceAll(
                    "--nonce=[0-9a-f]{32}", "--nonce=<redacted>");
            return sanitized.length() <= 180 ? sanitized : sanitized.substring(0, 180);
        }

        private static String capture(String value, String pattern) {
            java.util.regex.Matcher matcher = Pattern.compile(pattern).matcher(value);
            return matcher.find() ? matcher.group(1).trim() : "";
        }
    }

    private static String instrumentProxyLaunchCommand(
            String apkPath, long generation, String nonce, int appUid,
            String launchToken, int appVersionCode) {
        String safePath = apkPath == null ? "" : apkPath.trim();
        String safeNonce = nonce == null ? "" : nonce.trim();
        String safeToken = launchToken == null ? "" : launchToken.trim();
        if (safePath.contains("..")
                || !safePath.matches("/data/app/[A-Za-z0-9_./+=:~-]{1,500}/base\\.apk")
                || generation <= 0L
                || !safeNonce.matches("[0-9a-f]{32}")
                || appUid < 10_000
                || !InstrumentProxyContract.validLaunchToken(safeToken)
                || appVersionCode <= 0) {
            throw new SecurityException("Invalid Instrument proxy launch parameters");
        }
        String classPath = "/system/framework/services.jar:"
                + "/system/framework/dilink-services.jar:" + safePath;
        String libraryPath = "/system/lib64:/product/lib64:"
                + safePath + "!/lib/arm64-v8a";
        String processName = InstrumentProxyContract.processName(appUid, safeToken);
        String diagnosticPath = instrumentProxyStartupDiagnosticPath(appUid, generation);
        String childCommand = "/system/bin/app_process"
                + " -Djava.class.path=" + classPath
                + " -Djava.library.path=" + libraryPath
                + " /system/bin"
                + " --nice-name=" + processName
                + " com.bydhud.app.InstrumentProxyEntryPoint"
                + " --generation=" + generation
                + " --nonce=" + safeNonce
                + " --app-uid=" + appUid
                + " --launch-token=" + safeToken
                + " --version-code=" + appVersionCode;
        return supervisedInstrumentCommand(childCommand, diagnosticPath, "/system/bin/sh");
    }

    static String supervisedInstrumentCommand(String childCommand, String diagnosticPath, String shell) {
        // Only the validated production caller (or offline tests) supplies these strings.
        // Keep the log fd open: deleting a READY generation's log must not recreate it at exit.
        String script = "echo instrument_wrapper_started; " + childCommand + " </dev/null & child=$!; "
                + "echo instrument_child_started childPid=$child; echo $child > " + diagnosticPath + ".pid; "
                + "wait $child; code=$?; echo instrument_child_exit childPid=$child exitCode=$code; "
                + "if [ $code -gt 128 ] && [ $code -le 192 ]; then "
                + "echo signalCandidate=$((code - 128)) signalNotProvenByExitCodeAlone=1; fi";
        return "umask 077; rm -f " + diagnosticPath + " " + diagnosticPath + ".pid; "
                + "nohup " + shell + " -c '" + script.replace("'", "'\\''") + "'"
                + " >" + diagnosticPath + " 2>&1 </dev/null & "
                + "( attempt=0; while [ $attempt -lt 40 ]; do "
                + "if [ -s " + diagnosticPath + ".pid ]; then cat " + diagnosticPath + ".pid; exit 0; fi; "
                + "attempt=$((attempt + 1)); sleep 0.05; done; "
                + "echo instrument_child_pid_unavailable; exit 1 )";
    }

    private static String instrumentProxyStartupDiagnosticPath(int appUid, long generation) {
        if (appUid < 10_000 || generation <= 0L) {
            throw new SecurityException("Invalid Instrument diagnostic identity");
        }
        return "/data/local/tmp/bydhud-instrument-" + appUid + "-" + generation + ".log";
    }

    private static String sanitizeInstrumentProxyStartupDiagnostic(String raw) {
        String sanitized = (raw == null ? "" : raw)
                .replaceAll("--nonce=[^\\s]+", "--nonce=<redacted>")
                .replaceAll("--launch-token=[^\\s]+", "--launch-token=<redacted>")
                .replace('\0', ' ')
                .replaceAll("\\s+", " ")
                .trim();
        if (sanitized.isEmpty()) return "output=empty";
        if (sanitized.length() <= 1_600) return sanitized;
        return sanitized.substring(0, 800) + " ... "
                + sanitized.substring(sanitized.length() - 800);
    }

    private static ShellResult runTrustedRuntimeShellCommand(
            Context context, String safeCommand) throws IOException {
        return runTrustedRuntimeShellCommand(context, safeCommand, 0);
    }

    private static ShellResult runTrustedRuntimeShellCommand(
            Context context, String safeCommand, int maxOutputBytes) throws IOException {
        return runTrustedRuntimeShellCommand(context, safeCommand, maxOutputBytes, true);
    }

    private static ShellResult runTrustedRuntimeShellCommand(
            Context context, String safeCommand, int maxOutputBytes,
            boolean retryTransportFailure) throws IOException {
        return runTrustedRuntimeShellCommand(context, safeCommand, maxOutputBytes,
                retryTransportFailure, false);
    }

    private static ShellResult runTrustedRuntimeShellCommand(
            Context context, String safeCommand, int maxOutputBytes,
            boolean retryTransportFailure, boolean finishOnExitMarker) throws IOException {
        return runTrustedRuntimeShellCommand(context, safeCommand, maxOutputBytes,
                retryTransportFailure, finishOnExitMarker, null);
    }

    private static ShellResult runTrustedRuntimeShellCommand(
            Context context, String safeCommand, int maxOutputBytes,
            boolean retryTransportFailure, boolean finishOnExitMarker, StopBudget budget) throws IOException {
        if (ShellWorkEntryPoint.currentJob != null)
            return ShellWorkEntryPoint.command(safeCommand, maxOutputBytes,
                    budget == null ? 10_000L : Math.min(10_000L, budget.remaining()));
        Context appContext = context.getApplicationContext();
        if (budget == null) RUNTIME_CONNECTION_LOCK.lock();
        else budget.acquire();
        try {
            if (runtimeHandshakeDeferredLocked(appContext)) {
                return deferredRuntimeShellResult();
            }
            try {
                Connection connection = runtimeConnectionLocked(appContext, budget);
                if (connection == null) {
                    return unauthorizedRuntimeShellResult();
                }
                if (budget != null) budget.watch(connection.socket);
                ShellResult result = connection.shellWithExit(
                        safeCommand, maxOutputBytes, finishOnExitMarker);
                runtimeLastUsedMs = android.os.SystemClock.elapsedRealtime();
                return result;
            } catch (IOException e) {
                closeRuntimeConnectionLocked(appContext, "io_exception");
                //Never reopen during a pending RSA prompt; the original transport failure stands.
                if (!retryTransportFailure || runtimeHandshakeDeferredLocked(appContext)) throw e;
                try {
                    Connection connection = runtimeConnectionLocked(appContext, budget);
                    if (connection == null) {
                        return unauthorizedRuntimeShellResult();
                    }
                    if (budget != null) budget.watch(connection.socket);
                    ShellResult result = connection.shellWithExit(safeCommand, maxOutputBytes);
                    runtimeLastUsedMs = android.os.SystemClock.elapsedRealtime();
                    return result;
                } catch (IOException retry) {
                    closeRuntimeConnectionLocked(appContext, "retry_io_exception");
                    retry.addSuppressed(e);
                    throw retry;
                } catch (Exception retry) {
                    closeRuntimeConnectionLocked(appContext, "retry_exception");
                    retry.addSuppressed(e);
                    throw new IOException("ADB runtime command failed after retry: "
                            + retry.getClass().getSimpleName() + ": " + retry.getMessage(),
                            retry);
                }
            } catch (Exception e) {
                closeRuntimeConnectionLocked(appContext, "exception");
                throw new IOException("ADB runtime command failed: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage(), e);
            }
        } finally {
            if (budget != null) budget.releaseSocket();
            RUNTIME_CONNECTION_LOCK.unlock();
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static Result rebindAccessibilityRuntimeIfNeeded(
            Connection connection,
            Context appContext,
            String packageName) throws IOException, InterruptedException {
        // After wake Android may still be binding an enabled service. Removing it from the shared
        // list too early lets another app save the list without it.
        long selfBindDeadline = android.os.SystemClock.elapsedRealtime() + ACCESSIBILITY_SELF_BIND_WAIT_MS;
        while (!NavAccessibilityService.isConnectedForRuntimeCheck()
                && android.os.SystemClock.elapsedRealtime() < selfBindDeadline) {
            Thread.sleep(POST_GRANT_POLL_INTERVAL_MS);
        }
        if (NavAccessibilityService.isConnectedForRuntimeCheck()) {
            return null;
        }
        NavPermissionRuntimeProbe.BindingState bindingState =
                NavPermissionRuntimeProbe.accessibilityBindingState(appContext);
        if (bindingState == NavPermissionRuntimeProbe.BindingState.UNKNOWN) {
            AppEventLogger.event(appContext, "adb_bridge accessibility_runtime_check unknown"
                    + " source=accessibility-manager reason=empty-service-list rebind=skipped");
            return null;
        }
        if (bindingState == NavPermissionRuntimeProbe.BindingState.BOUND) {
            return null;
        }
        List<String> commands = freshAccessibilityRebindCommands(connection, appContext, packageName);
        if (commands.isEmpty()) {
            return Result.failed("Accessibility runtime rebind plan rejected");
        }
        // A connection may arrive while the system lookup and plan are being prepared.
        if (NavAccessibilityService.isConnectedForRuntimeCheck()) {
            return null;
        }
        AppEventLogger.event(appContext, "adb_bridge accessibility_runtime_rebind start"
                + " bound=false source=accessibility-manager");
        for (int step = 0; step < commands.size(); step++) {
            if (step == 1) {
                // Keep entries changed while ours was absent; a failed read must still restore ours.
                List<String> fresh = freshAccessibilityRebindCommands(connection, appContext, packageName);
                if (!fresh.isEmpty()) commands = fresh;
            }
            String command = commands.get(step);
            ShellResult result = connection.shellWithExit(command);
            if (!result.success()) {
                return Result.partial("Accessibility runtime rebind command failed: "
                        + command + " -> " + result.shortDetail());
            }
            Thread.sleep(ACCESSIBILITY_REBIND_STEP_DELAY_MS);
        }
        return null;
    }

    private static List<String> freshAccessibilityRebindCommands(
            Connection connection, Context appContext, String packageName) throws IOException {
        ShellResult services = connection.shellWithExit(
                "settings get secure " + NavPermissionGrantPlan.ACCESSIBILITY_SERVICES);
        if (!services.success()) {
            AppEventLogger.event(appContext, "adb_bridge accessibility_runtime_rebind read_failed "
                    + services.shortDetail());
            return Collections.emptyList();
        }
        return NavPermissionGrantPlan.accessibilityRuntimeRebindCommands(
                appContext, packageName, services.output);
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    private static boolean isAllowedRuntimeShellCommand(String command) {
        return "id".equals(command)
                || "pidof com.waze".equals(command)
                || "dumpsys display".equals(command)
                || "dumpsys activity activities".equals(command)
                || isVehicleConfigurationCommand(command)
                || MOVE_STACK_COMMAND.matcher(command).matches()
                || RESIZE_TASK_COMMAND.matcher(command).matches()
                || AUTO_CONTAINER_COMMAND.matcher(command).matches();
    }

    private static boolean isAllowedDiagnosticShellCommand(String command) {
        if (DIAGNOSTIC_LOGCAT_COMMAND.matcher(command).matches()
                || DIAGNOSTIC_PROC_STAT_COMMAND.matcher(command).matches()) {
            return true;
        }
        switch (command) {
            case "logcat -g -b all":
            case "dumpsys gfxinfo com.bydhud.app reset":
            case "dumpsys gfxinfo com.bydhud.app framestats":
            case "dumpsys accessibility":
            case "dumpsys activity activities":
            case "dumpsys window windows":
            case "dumpsys cpuinfo":
            case "dumpsys thermalservice":
            case "dumpsys meminfo com.bydhud.app":
            case "dumpsys package com.bydhud.app":
            case "cat /proc/loadavg":
                return true;
            default:
                return false;
        }
    }

    private static boolean isVehicleConfigurationCommand(String command) {
        if (command.contains("..")) {
            return false;
        }
        if (VEHICLE_CONFIG_PROPERTY_COMMAND.matcher(command).matches()
                || VEHICLE_CONFIG_READ_COMMAND.matcher(command).matches()
                || VEHICLE_CONFIG_METADATA_COMMAND.matcher(command).matches()
                || VEHICLE_CONFIG_APK_METADATA_COMMAND.matcher(command).matches()) {
            return true;
        }
        switch (command) {
            case "id":
            case "uname -a":
            case "service list":
            case "ps -A":
            case "ip -details link":
            case "ip addr":
            case "ip route show table all":
            case "ip rule":
            case "ip neigh":
            case "ss -a -n -p":
            case "dumpsys package com.ts.car.someip.service":
              case "dumpsys activity services com.ts.car.someip.service":
              case "dumpsys activity services com.waze":
              case "dumpsys activity services com.google.android.apps.maps":
              case "dumpsys activity services app.revanced.android.apps.maps":
            case "find /system/etc /vendor/etc /product/etc /odm/etc -type f":
            case "find /system/lib /system/lib64 /vendor/lib /vendor/lib64 "
                    + "/product/lib /product/lib64 /odm/lib /odm/lib64 -type f":
            case "pm path com.bydhud.app":
            case "pm path com.waze":
            case "pm path app.revanced.android.apps.maps":
            case "pm path com.google.android.apps.maps":
            case "pm path com.ts.car.someip.service":
            case "pm path com.byd.launchermap":
                return true;
            default:
                return false;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static Connection runtimeConnectionLocked(Context appContext, StopBudget budget) throws Exception {
        long nowMs = android.os.SystemClock.elapsedRealtime();
        if (runtimeConnection != null
                && runtimeLastUsedMs > 0
                && nowMs - runtimeLastUsedMs > RUNTIME_IDLE_CLOSE_MS) {
            closeRuntimeConnectionLocked(appContext, "idle_timeout");
        }
        if (runtimeConnection != null) {
            runtimeLog(appContext, "adb_runtime reuse");
            return runtimeConnection;
        }

        OpenResult openResult = Connection.open(appContext, AuthorizationPromptMode.NEVER,
                authorizationCancellationGeneration(), budget);
        if (openResult.authorizationRequired || openResult.connection == null) {
            WazeStartCoordinator.onAdbDisconnected();
            runtimeLog(appContext, "adb_runtime unauthorized");
            return null;
        }
        runtimeConnection = openResult.connection;
        runtimeLastUsedMs = nowMs;
        runtimeLog(appContext, "adb_runtime open_session endpoint=" + openResult.endpointLabel);
        return runtimeConnection;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void closeRuntimeConnectionLocked(Context context, String reason) {
        if (!"idle_timeout".equals(reason)) WazeStartCoordinator.onAdbDisconnected();
        if (runtimeConnection == null) {
            return;
        }
        runtimeConnection.close();
        runtimeConnection = null;
        runtimeLastUsedMs = 0L;
        runtimeLog(context, "adb_runtime close reason=" + reason);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static ShellResult unauthorizedRuntimeShellResult() {
        return new ShellResult("ADB key is not authorized.", 126, "");
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void runtimeLog(Context context, String message) {
        if (context != null) {
            AppEventLogger.event(context, message);
        }
    }

    //defines the Result module boundary so related behavior stays readable inside one unit.
    static final class Result {
        //defines the Code module boundary so related behavior stays readable inside one unit.
        enum Code {
            ALREADY_GRANTED,
            GRANTED,
            PARTIAL,
            AUTHORIZATION_REQUIRED,
            ADB_UNAVAILABLE,
            FAILED
        }

        final Code code;
        final String message;

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        private Result(Code code, String message) {
            this.code = code;
            this.message = message == null ? "" : message;
        }

        //keeps this predicate explicit so safety checks can be audited without tracing callers.
        boolean shouldRecheckPermissions() {
            return code == Code.ALREADY_GRANTED || code == Code.GRANTED || code == Code.PARTIAL;
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        static Result alreadyGranted(String message) {
            return new Result(Code.ALREADY_GRANTED, message);
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        static Result granted(String message) {
            return new Result(Code.GRANTED, message);
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        static Result partial(String message) {
            return new Result(Code.PARTIAL, message);
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        static Result authorizationRequired(String message) {
            return new Result(Code.AUTHORIZATION_REQUIRED, message);
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        static Result adbUnavailable(String message) {
            return new Result(Code.ADB_UNAVAILABLE, message);
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        static Result failed(String message) {
            return new Result(Code.FAILED, message);
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        private static Result postGrantVerification(NavPermissionStatus after, String detail) {
            String safeDetail = detail == null ? "" : detail.trim();
            if (after == null || !after.captureGranted()) {
                return Result.partial("ADB commands completed, but Android reports "
                        + (after == null ? "unknown permission state" : after.summary())
                        + (safeDetail.isEmpty() ? "" : ": " + safeDetail));
            }
            return Result.granted("ADB grant OK: " + after.summary()
                    + (safeDetail.isEmpty() ? "" : ": " + safeDetail));
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        private static Result runtimeReconnectingAfterGrant(
                NavRuntimePermissionStatus status, String endpointSuffix) {
            String safeEndpoint = endpointSuffix == null ? "" : endpointSuffix;
            String summary = status == null ? "unknown runtime state" : status.summary();
            return Result.partial("ADB grant incomplete" + safeEndpoint
                    + ": permissions granted; capture services reconnecting: " + summary);
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static Result waitForRuntimeReady(Context appContext, String endpointSuffix, boolean afterAdbGrant)
            throws InterruptedException {
        long deadline = android.os.SystemClock.elapsedRealtime() + POST_GRANT_POLL_TIMEOUT_MS;
        NavRuntimePermissionStatus last = NavRuntimePermissionStatus.check(appContext);
        while (android.os.SystemClock.elapsedRealtime() <= deadline) {
            last = NavRuntimePermissionStatus.check(appContext);
            if (last.readyForCapture()) {
                return afterAdbGrant ? Result.granted("ADB grant OK" + endpointSuffix + ": " + last.summary())
                        : Result.alreadyGranted(last.summary());
            }
            Thread.sleep(POST_GRANT_POLL_INTERVAL_MS);
        }
        return afterAdbGrant ? Result.runtimeReconnectingAfterGrant(last, endpointSuffix)
                : Result.partial(last.summary());
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static NavPermissionStatus waitForSettingsGranted(Context appContext)
            throws InterruptedException {
        long deadline = android.os.SystemClock.elapsedRealtime() + POST_SETTINGS_POLL_TIMEOUT_MS;
        NavPermissionStatus last = NavPermissionStatus.check(appContext);
        while (android.os.SystemClock.elapsedRealtime() <= deadline) {
            last = NavPermissionStatus.check(appContext);
            if (last.captureGranted()) {
                return last;
            }
            Thread.sleep(POST_GRANT_POLL_INTERVAL_MS);
        }
        return last;
    }

    //Reusing an open authorized transport never handshakes, so only a new session is deferred.
    private static boolean runtimeHandshakeDeferredLocked(Context appContext) {
        long nowMs = android.os.SystemClock.elapsedRealtime();
        boolean reusable = runtimeConnection != null
                && !(runtimeLastUsedMs > 0 && nowMs - runtimeLastUsedMs > RUNTIME_IDLE_CLOSE_MS);
        if (reusable || admitsBackgroundAdbHandshake(nowMs)) return false;
        runtimeLog(appContext, "adb_runtime handshake_deferred reason=foreground_rsa_pending");
        return true;
    }

    //No shell ran: callers retry on their own schedule and must not treat this as a disconnect.
    static ShellResult deferredRuntimeShellResult() {
        return new ShellResult(
                "ADB background work deferred while a manual RSA authorization is pending.",
                BACKGROUND_DEFERRED_EXIT_CODE, "", false, 0L, "deferred", "foreground_rsa_pending");
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String notificationAllowListenerCommand(String packageName) {
        NavPermissionGrantPlan plan = NavPermissionGrantPlan.fromCurrentSettings(
                packageName,
                "",
                "",
                false,
                false,
                false);
        return plan.isValid()
                ? "cmd notification allow_listener '" + plan.notificationService + "'"
                : "";
    }

    //uses the installed canonical notification component for the live grant path.
    private static String notificationAllowListenerCommand(
            Context context, String packageName) {
        NavPermissionGrantPlan plan = NavPermissionGrantPlan.fromCurrentSettings(
                context,
                packageName,
                "",
                "",
                false,
                false,
                false);
        return plan.isValid()
                ? "cmd notification allow_listener '" + plan.notificationService + "'"
                : "";
    }

    //defines the OpenResult module boundary so related behavior stays readable inside one unit.
    private static final class OpenResult {
        final Connection connection;
        final boolean authorizationRequired;
        final boolean authorizationPromptSent;
        final String endpointLabel;

        //opens the external boundary here so connection setup remains observable and retryable.
        private OpenResult(
                Connection connection,
                boolean authorizationRequired,
                boolean authorizationPromptSent,
                String endpointLabel) {
            this.connection = connection;
            this.authorizationRequired = authorizationRequired;
            this.authorizationPromptSent = authorizationPromptSent;
            this.endpointLabel = endpointLabel == null ? "" : endpointLabel;
        }
    }

    private static final class AdbConnectException extends IOException {
        AdbConnectException(String endpoint, IOException cause) {
            super("Unable to connect to ADB bridge at " + endpoint, cause);
        }
    }

    //defines the Connection module boundary so related behavior stays readable inside one unit.
    private static final class Connection {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final KeyPair keyPair;
        private final boolean publishAuthorization;
        private int nextLocalId = 1;

        //opens the external boundary here so connection setup remains observable and retryable.
        private Connection(Socket socket, KeyPair keyPair) throws IOException {
            this(socket, keyPair, true);
        }

        private Connection(Socket socket, KeyPair keyPair, boolean publishAuthorization) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
            this.keyPair = keyPair;
            this.publishAuthorization = publishAuthorization;
        }

        //opens the external boundary here so connection setup remains observable and retryable.
        static OpenResult open(
                Context context,
                AuthorizationPromptMode authorizationPromptMode) throws Exception {
            return open(context, authorizationPromptMode, authorizationCancellationGeneration());
        }

        static OpenResult open(
                Context context,
                AuthorizationPromptMode authorizationPromptMode,
                long cancellationGeneration) throws Exception {
            return open(context, authorizationPromptMode, cancellationGeneration, null);
        }

        private static OpenResult open(Context context, AuthorizationPromptMode authorizationPromptMode,
                long cancellationGeneration, StopBudget budget) throws Exception {
            if (authorizationPromptMode != AuthorizationPromptMode.NEVER
                    && !isAuthorizationGenerationCurrent(cancellationGeneration)) {
                AppEventLogger.event(context, "adb_bridge authorization_superseded phase=connect");
                return new OpenResult(null, true, false, endpointLabel(PORT));
            }
            KeyPair keyPair = loadOrCreateKeyPair(context);
            String keyFingerprint = fingerprint(keyPair);
            Log.i(TAG, "ADB bridge opening key=" + keyFingerprint);
            AppEventLogger.event(context, "adb_bridge open key=" + keyFingerprint);
            String endpoint = endpointLabel(PORT);
            Socket socket = new Socket();
            boolean socketConnected = false;
            try {
                if (budget != null) budget.watch(socket);
                AppEventLogger.event(context, "adb_bridge connect_attempt endpoint=" + endpoint);
                socket.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
                socketConnected = true;
                socket.setSoTimeout(READ_TIMEOUT_MS);
                AppEventLogger.event(context, "adb_bridge connected endpoint=" + endpoint);
                return openConnectedSocket(
                        context,
                        authorizationPromptMode,
                        keyPair,
                        keyFingerprint,
                        socket,
                        endpoint,
                        cancellationGeneration);
            } catch (IOException e) {
                WazeStartCoordinator.onAdbDisconnected();
                closeQuietly(socket);
                if (!socketConnected) {
                    AppEventLogger.event(context, FailureDiagnostics.format(
                            e, "adb_permission_grant", "connect_socket"));
                    throw new AdbConnectException(endpoint, e);
                }
                AppEventLogger.event(context, FailureDiagnostics.format(
                        e, "adb_permission_grant", "adb_handshake"));
                throw new IOException("ADB handshake failed on " + endpoint, e);
            }
        }

        //opens the external boundary here so connection setup remains observable and retryable.
        private static OpenResult openConnectedSocket(
                Context context,
                AuthorizationPromptMode authorizationPromptMode,
                KeyPair keyPair,
                String keyFingerprint,
                Socket socket,
                String endpoint,
                long cancellationGeneration) throws Exception {
            return openConnectedSocket(context, authorizationPromptMode, keyPair, keyFingerprint,
                    socket, endpoint, cancellationGeneration, true);
        }

        private static OpenResult openConnectedSocket(
                Context context, AuthorizationPromptMode authorizationPromptMode,
                KeyPair keyPair, String keyFingerprint, Socket socket, String endpoint,
                long cancellationGeneration, boolean publishAuthorization) throws Exception {
            Connection connection = new Connection(socket, keyPair, publishAuthorization);
            byte[] banner = nulPayload("host::");
            AdbPacket.write(
                    connection.out,
                    AdbPacket.A_CNXN,
                    AdbPacket.VERSION,
                    AdbPacket.MAX_DATA,
                    banner);
            boolean signatureSent = false;
            boolean publicKeySent = false;
            while (true) {
                AdbPacket packet;
                try {
                    packet = AdbPacket.read(connection.in);
                } catch (SocketTimeoutException e) {
                    if (publicKeySent) {
                        connection.close();
                        return new OpenResult(null, true, true, endpoint);
                    }
                    throw e;
                }
                if (packet.command == AdbPacket.A_CNXN) {
                    if (publishAuthorization) {
                        markAuthorizedFingerprint(context, keyFingerprint);
                        clearPendingAuthorization(socket);
                    }
                    return new OpenResult(connection, false, publicKeySent, endpoint);
                }
                if (packet.command != AdbPacket.A_AUTH
                        || packet.arg0 != AdbPacket.AUTH_TOKEN) {
                    connection.close();
                    throw new IOException("Unexpected ADB auth packet");
                }
                if (!signatureSent) {
                    AdbPacket.write(
                            connection.out,
                            AdbPacket.A_AUTH,
                            AdbPacket.AUTH_SIGNATURE,
                            0,
                            signAuthToken(keyPair.getPrivate(), packet.payload));
                    signatureSent = true;
                    continue;
                }
                if (!publicKeySent) {
                    boolean persistedAuthorizationRejected = publishAuthorization && keyFingerprint.equals(
                            prefs(context).getString(KEY_AUTHORIZED_FINGERPRINT, ""));
                    if (persistedAuthorizationRejected) {
                        clearAuthorizedFingerprint(context, keyFingerprint);
                    }
                    // AUTO_ONCE may itself be the first reconnect after a one-time grant.
                    // Only an explicit foreground request may proceed past this rejection.
                    if (!publishAuthorization || !shouldSendPublicKeyForMode(authorizationPromptMode,
                            persistedAuthorizationRejected || keyFingerprint.equals(
                                    prefs(context).getString(KEY_REJECTED_FINGERPRINT, "")))) {
                        connection.close();
                        return new OpenResult(null, true, false, endpoint);
                    }
                    String publicKey = AdbKeyFormatter.formatPublicKey(
                            (RSAPublicKey) keyPair.getPublic());
                    if (!trackPendingAuthorization(socket, cancellationGeneration)) {
                        AppEventLogger.event(context,
                                "adb_bridge authorization_superseded phase=public_key");
                        connection.close();
                        return new OpenResult(null, true, false, endpoint);
                    }
                    AdbPacket.write(
                            connection.out,
                            AdbPacket.A_AUTH,
                            AdbPacket.AUTH_RSAPUBLICKEY,
                            0,
                            nulPayload(publicKey));
                    publicKeySent = true;
                    Log.i(TAG, "ADB public key sent key=" + keyFingerprint);
                    AppEventLogger.event(context, "adb_bridge public_key_sent key=" + keyFingerprint);
                    socket.setSoTimeout(AUTH_PROMPT_TIMEOUT_MS);
                    continue;
                }
                connection.close();
                return new OpenResult(null, true, publicKeySent, endpoint);
            }
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        ShellResult shellWithExit(String command) throws IOException {
            return shellWithExit(command, 0);
        }

        //keeps diagnostic output bounded while retaining the shell exit marker at the tail.
        ShellResult shellWithExit(String command, int maxOutputBytes) throws IOException {
            return shellWithExit(command, maxOutputBytes, false);
        }

        ShellResult shellWithExit(String command, int maxOutputBytes,
                boolean finishOnExitMarker) throws IOException {
            String wrapped = command + "; echo " + EXIT_MARKER + "$?";
            ShellCapture capture = shell(wrapped, new OutputAccumulator(maxOutputBytes),
                    finishOnExitMarker);
            return ShellResult.parse(capture.raw, capture.truncated, capture.droppedBytes);
        }

        private ShellCapture shell(String command, OutputAccumulator output) throws IOException {
            return shell(command, output, false);
        }

        private ShellCapture shell(String command, OutputAccumulator output,
                boolean finishOnExitMarker) throws IOException {
            int localId = nextLocalId++;
            int remoteId = 0;
            AdbPacket.write(out, AdbPacket.A_OPEN, localId, 0, nulPayload("shell:" + command));
            while (true) {
                AdbPacket packet = AdbPacket.read(in);
                if (packet.arg1 != localId) {
                    handleStalePacket(packet);
                    continue;
                }
                if (packet.command == AdbPacket.A_OKAY) {
                    remoteId = packet.arg0;
                } else if (packet.command == AdbPacket.A_WRTE) {
                    if (remoteId == 0) {
                        remoteId = packet.arg0;
                    }
                    output.append(packet.payload);
                    AdbPacket.write(out, AdbPacket.A_OKAY, localId, remoteId, new byte[0]);
                    if (finishOnExitMarker) {
                        ShellCapture captured = output.capture();
                        // Require a complete line, including when ADB splits the status digits.
                        if (captured.raw.matches("(?s)(?:.*\\n)?" + EXIT_MARKER + "[0-9]{1,3}\\r?\\n")) {
                            AdbPacket.write(out, AdbPacket.A_CLSE, localId, remoteId, new byte[0]);
                            return captured;
                        }
                    }
                } else if (packet.command == AdbPacket.A_CLSE) {
                    if (remoteId == 0) {
                        remoteId = packet.arg0;
                    }
                    AdbPacket.write(out, AdbPacket.A_CLSE, localId, remoteId, new byte[0]);
                    return output.capture();
                }
            }
        }

        /** Forwards one shell stream packet-by-packet without an aggregate output buffer. */
        private void streamShell(String command, OutputStream output) throws IOException {
            int localId = nextLocalId++;
            int remoteId = 0;
            AdbPacket.write(out, AdbPacket.A_OPEN, localId, 0, nulPayload("shell:" + command));
            while (true) {
                AdbPacket packet = AdbPacket.read(in);
                if (packet.arg1 != localId) {
                    handleStalePacket(packet);
                    continue;
                }
                if (packet.command == AdbPacket.A_OKAY) {
                    remoteId = packet.arg0;
                } else if (packet.command == AdbPacket.A_WRTE) {
                    if (remoteId == 0) remoteId = packet.arg0;
                    output.write(packet.payload);
                    AdbPacket.write(out, AdbPacket.A_OKAY, localId, remoteId, new byte[0]);
                } else if (packet.command == AdbPacket.A_CLSE) {
                    if (remoteId == 0) remoteId = packet.arg0;
                    AdbPacket.write(out, AdbPacket.A_CLSE, localId, remoteId, new byte[0]);
                    output.flush();
                    return;
                } else {
                    throw new IOException("Unexpected ADB Logcat packet");
                }
            }
        }

        private ShellResult streamShellLines(String command, ShellLineConsumer consumer)
                throws IOException {
            StreamingLineOutput output = new StreamingLineOutput(consumer, EXIT_MARKER);
            streamShell(command, output);
            output.finish();
            return output.result(-1, true);
        }

        //Uses the ADB sync RECV protocol so arbitrary file bytes never pass through shell text.
        long readFile(String path, OutputStream output, long expectedBytes,
                LongConsumer progress) throws IOException {
            byte[] pathBytes = path.getBytes(StandardCharsets.UTF_8);
            if (pathBytes.length == 0 || pathBytes.length > 4096) {
                throw new IOException("ADB sync path length out of range");
            }
            int localId = nextLocalId++;
            int remoteId = 0;
            AdbPacket.write(out, AdbPacket.A_OPEN, localId, 0, nulPayload("sync:"));
            AdbSyncReader reader = new AdbSyncReader(output, expectedBytes, progress);
            boolean requestSent = false;
            while (true) {
                AdbPacket packet = AdbPacket.read(in);
                if (packet.arg1 != localId) {
                    handleStalePacket(packet);
                    continue;
                }
                if (packet.command == AdbPacket.A_OKAY) {
                    if (remoteId != 0 && remoteId != packet.arg0) {
                        throw new IOException("ADB sync remote id changed");
                    }
                    remoteId = packet.arg0;
                    if (!requestSent) {
                        AdbPacket.write(out, AdbPacket.A_WRTE, localId, remoteId,
                                syncRecvRequest(pathBytes));
                        requestSent = true;
                    }
                } else if (packet.command == AdbPacket.A_WRTE) {
                    if (remoteId == 0) remoteId = packet.arg0;
                    try {
                        reader.accept(packet.payload);
                    } catch (AdbSyncReader.FileUnavailableException sourceFailure) {
                        AdbPacket.write(out, AdbPacket.A_OKAY, localId, remoteId, new byte[0]);
                        AdbPacket.write(out, AdbPacket.A_CLSE, localId, remoteId, new byte[0]);
                        throw sourceFailure;
                    }
                    AdbPacket.write(out, AdbPacket.A_OKAY, localId, remoteId, new byte[0]);
                    if (reader.isDone()) {
                        //Sync services may hold CLSE until the client closes this stream.
                        AdbPacket.write(out, AdbPacket.A_CLSE, localId, remoteId, new byte[0]);
                        return reader.copiedBytes();
                    }
                } else if (packet.command == AdbPacket.A_CLSE) {
                    if (remoteId == 0) remoteId = packet.arg0;
                    reader.finish();
                    AdbPacket.write(out, AdbPacket.A_CLSE, localId, remoteId, new byte[0]);
                    return reader.copiedBytes();
                } else {
                    throw new IOException("Unexpected ADB sync packet");
                }
            }
        }

        private static byte[] syncRecvRequest(byte[] pathBytes) throws IOException {
            ByteArrayOutputStream request = new ByteArrayOutputStream(pathBytes.length + 8);
            request.write('R');
            request.write('E');
            request.write('C');
            request.write('V');
            writeIntLe(request, pathBytes.length);
            request.write(pathBytes);
            return request.toByteArray();
        }

        private static void writeIntLe(OutputStream output, int value) throws IOException {
            output.write(value & 0xff);
            output.write((value >>> 8) & 0xff);
            output.write((value >>> 16) & 0xff);
            output.write((value >>> 24) & 0xff);
        }

        //handles this branch here so source-specific edge cases stay out of the main flow.
        private void handleStalePacket(AdbPacket packet) throws IOException {
            if (packet.command == AdbPacket.A_WRTE) {
                AdbPacket.write(out, AdbPacket.A_OKAY, packet.arg1, packet.arg0, new byte[0]);
            } else if (packet.command == AdbPacket.A_CLSE) {
                AdbPacket.write(out, AdbPacket.A_CLSE, packet.arg1, packet.arg0, new byte[0]);
            }
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        void close() {
            if (publishAuthorization) closeQuietly(socket);
            else closeExportSocket(socket);
        }
    }

    private static final class ShellCapture {
        final String raw;
        final boolean truncated;
        final long droppedBytes;

        ShellCapture(String raw, boolean truncated, long droppedBytes) {
            this.raw = raw == null ? "" : raw;
            this.truncated = truncated;
            this.droppedBytes = Math.max(0L, droppedBytes);
        }
    }

    /** Bounded per-line parser: inventory output is consumed incrementally, never aggregated. */
    static final class StreamingLineOutput extends OutputStream {
        private static final int MAX_LINE_BYTES = 8192;
        private final ShellLineConsumer consumer;
        private final String exitMarker;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private boolean droppingLine;
        private long droppedBytes;
        private boolean exitMarkerSeen;
        private int exitCode = -1;

        StreamingLineOutput(ShellLineConsumer consumer, String exitMarker) {
            this.consumer = consumer;
            this.exitMarker = exitMarker;
        }

        @Override public void write(int value) throws IOException {
            if ((value & 0xff) == '\n') {
                emitLine();
                return;
            }
            if (droppingLine) {
                droppedBytes++;
            } else if (line.size() >= MAX_LINE_BYTES) {
                droppingLine = true;
                droppedBytes++;
            } else {
                line.write(value);
            }
        }

        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (bytes == null) throw new NullPointerException("bytes");
            if (offset < 0 || length < 0 || length > bytes.length - offset) {
                throw new IndexOutOfBoundsException();
            }
            for (int index = offset; index < offset + length; index++) write(bytes[index]);
        }

        private void emitLine() throws IOException {
            if (!droppingLine) {
                byte[] bytes = line.toByteArray();
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\r') length--;
                String value = new String(bytes, 0, length, StandardCharsets.UTF_8);
                if (!isExitMarker(value)) consumer.accept(value);
            }
            line.reset();
            droppingLine = false;
        }

        private boolean isExitMarker(String value) {
            if (exitMarker == null || !value.startsWith(exitMarker)) return false;
            String code = value.substring(exitMarker.length());
            if (!code.matches("[0-9]{1,3}")) return false;
            try {
                exitCode = Integer.parseInt(code);
                exitMarkerSeen = true;
            } catch (NumberFormatException malformed) {
                return false;
            }
            return true;
        }

        void finish() throws IOException {
            if (line.size() > 0 || droppingLine) emitLine();
        }

        ShellResult result(int localExitCode, boolean requireExitMarker) {
            int code = requireExitMarker ? (exitMarkerSeen ? exitCode : -1) : localExitCode;
            boolean markerMissing = requireExitMarker && !exitMarkerSeen;
            boolean truncated = droppedBytes > 0L || markerMissing;
            String status = code == 0 ? "success" : code == 124 || code == 137 ? "timeout"
                    : code == 126 ? "denied" : code == 127 ? "unsupported" : "error";
            String error = markerMissing ? "shell exit marker unavailable"
                    : droppedBytes > 0L ? "inventory line exceeded 8192 bytes"
                    : code == 0 ? "" : "inventory command exited with status " + code;
            return new ShellResult("", code, "", truncated, droppedBytes, status, error);
        }
    }

    private static final class OutputAccumulator {
        private static final byte[] GAP = "\n[output truncated]\n".getBytes(StandardCharsets.UTF_8);
        private final int maxBytes;
        private final int prefixLimit;
        private final int tailLimit;
        private final ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        private final ByteArrayOutputStream tail = new ByteArrayOutputStream();
        private long totalBytes;
        private final boolean separateTruncation;

        OutputAccumulator(int maxBytes) {
            this(maxBytes, false);
        }

        OutputAccumulator(int maxBytes, boolean separateTruncation) {
            this.maxBytes = Math.max(0, maxBytes);
            this.separateTruncation = separateTruncation;
            tailLimit = Math.min(DIAGNOSTIC_OUTPUT_TAIL_BYTES, this.maxBytes);
            prefixLimit = this.maxBytes == 0
                    ? 0
                    : Math.max(0, this.maxBytes - tailLimit - (separateTruncation ? GAP.length : 0));
        }

        void append(byte[] bytes) {
            if (bytes == null || bytes.length == 0) return;
            totalBytes += bytes.length;
            if (maxBytes == 0) {
                prefix.write(bytes, 0, bytes.length);
                return;
            }
            int remaining = prefixLimit - prefix.size();
            if (remaining > 0) {
                int keep = Math.min(remaining, bytes.length);
                prefix.write(bytes, 0, keep);
                if (keep == bytes.length) return;
                appendTail(bytes, keep, bytes.length - keep);
                return;
            }
            appendTail(bytes, 0, bytes.length);
        }

        private void appendTail(byte[] bytes, int offset, int length) {
            int newLength = Math.min(length, tailLimit);
            byte[] old = tail.toByteArray();
            int oldLength = Math.min(old.length, tailLimit - newLength);
            tail.reset();
            if (oldLength > 0) {
                tail.write(old, old.length - oldLength, oldLength);
            }
            if (newLength > 0) {
                tail.write(bytes, offset + length - newLength, newLength);
            }
        }

        ShellCapture capture() throws IOException {
            ByteArrayOutputStream raw = new ByteArrayOutputStream(
                    prefix.size() + tail.size());
            raw.write(prefix.toByteArray());
            long dropped = Math.max(0L, totalBytes - prefix.size() - tail.size());
            if (separateTruncation && dropped > 0) raw.write(GAP);
            raw.write(tail.toByteArray());
            if (maxBytes == 0 || dropped == 0) {
                return new ShellCapture(raw.toString("UTF-8"), false, 0L);
            }
            return new ShellCapture(raw.toString("UTF-8"), true, dropped);
        }
    }

    //defines the ShellResult module boundary so related behavior stays readable inside one unit.
    static final class ShellResult {
        final String output;
        final int exitCode;
        final String raw;
        final boolean truncated;
        final long droppedBytes;
        final String status;
        final String error;
        final long observedAtMs;
        final long durationMs;

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        private ShellResult(String output, int exitCode, String raw) {
            this(output, exitCode, raw, false, 0L);
        }

        private ShellResult(
                String output, int exitCode, String raw,
                boolean truncated, long droppedBytes) {
            this(output, exitCode, raw, truncated, droppedBytes,
                    exitCode == 0 ? "success" : exitCode == 124 || exitCode == 137 ? "timeout"
                            : exitCode == 126 ? "denied" : exitCode == 127 ? "unsupported" : "error", "");
        }

        ShellResult(String output, int exitCode, String raw,
                boolean truncated, long droppedBytes, String status, String error) {
            this(output, exitCode, raw, truncated, droppedBytes, status, error, -1L, -1L);
        }

        private ShellResult(String output, int exitCode, String raw,
                boolean truncated, long droppedBytes, String status, String error,
                long observedAtMs, long durationMs) {
            this.output = output == null ? "" : output;
            this.exitCode = exitCode;
            this.raw = raw == null ? "" : raw;
            this.truncated = truncated;
            this.droppedBytes = Math.max(0L, droppedBytes);
            this.status = status;
            this.error = error == null ? "" : error;
            this.observedAtMs = observedAtMs;
            this.durationMs = durationMs;
        }

        private ShellResult withTiming(long observedAtMs, long durationMs) {
            return new ShellResult(output, exitCode, raw, truncated, droppedBytes, status, error,
                    observedAtMs, Math.max(0L, durationMs));
        }

        boolean deferred() {
            return exitCode == BACKGROUND_DEFERRED_EXIT_CODE;
        }

        boolean success() {
            return exitCode == 0;
        }

        //keeps this step explicit so callers can rely on one documented behavior boundary.
        String shortDetail() {
            String trimmed = output.trim();
            if (trimmed.length() > 160) {
                trimmed = trimmed.substring(0, 160) + "...";
            }
            return "exit=" + exitCode + " output=" + trimmed
                    + (truncated ? " truncatedBytes=" + droppedBytes : "")
                    + (error.isEmpty() ? "" : " status=" + status + " error=" + error);
        }

        //parses source data here so downstream HUD code receives normalized navigation fields.
        static ShellResult parse(String raw) {
            return parse(raw, false, 0L);
        }

        static ShellResult parse(String raw, boolean truncated, long droppedBytes) {
            String safeRaw = raw == null ? "" : raw;
            int markerIndex = safeRaw.lastIndexOf(EXIT_MARKER);
            if (markerIndex < 0) {
                return new ShellResult(safeRaw.trim(), -1, safeRaw,
                        truncated, droppedBytes);
            }
            int codeStart = markerIndex + EXIT_MARKER.length();
            int codeEnd = codeStart;
            while (codeEnd < safeRaw.length()
                    && Character.isDigit(safeRaw.charAt(codeEnd))) {
                codeEnd++;
            }
            int exitCode = -1;
            try {
                exitCode = Integer.parseInt(safeRaw.substring(codeStart, codeEnd));
            } catch (NumberFormatException ignored) {
                exitCode = -1;
            }
            String output = safeRaw.substring(0, markerIndex).trim();
            return new ShellResult(output, exitCode, safeRaw, truncated, droppedBytes);
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static byte[] signAuthToken(PrivateKey privateKey, byte[] token) throws Exception {
        byte[] safeToken = token == null ? new byte[0] : token;
        byte[] padded = Arrays.copyOf(ADB_AUTH_PADDING, ADB_AUTH_PADDING.length + safeToken.length);
        System.arraycopy(safeToken, 0, padded, ADB_AUTH_PADDING.length, safeToken.length);
        Signature signature = Signature.getInstance("NONEwithRSA");
        signature.initSign(privateKey);
        signature.update(padded);
        return signature.sign();
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static KeyPair loadOrCreateKeyPair(Context context) throws Exception {
        KeyPair cached = cachedKeyPair;
        if (cached != null) {
            return cached;
        }
        synchronized (KEY_PAIR_LOCK) {
            cached = cachedKeyPair;
            if (cached != null) {
                return cached;
            }
            AdbKeyStore.Loaded loaded = new AdbKeyStore(context.getFilesDir()).loadOrCreate();
            String id = fingerprint(loaded.pair);
            cachedKeyFingerprint = id;
            cachedKeyPair = loaded.pair;
            Log.i(TAG, "ADB key " + loaded.action + " key=" + id);
            if (!"loaded".equals(loaded.action)) {
                AppEventLogger.event(context, "adb_bridge key_" + loaded.action + " key=" + id);
            }
            return loaded.pair;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String fingerprint(KeyPair keyPair) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] value = digest.digest(keyPair.getPublic().getEncoded());
        StringBuilder builder = new StringBuilder();
        int bytes = Math.min(8, value.length);
        for (int i = 0; i < bytes; i++) {
            if (i > 0) {
                builder.append(':');
            }
            int b = value[i] & 0xff;
            if (b < 0x10) {
                builder.append('0');
            }
            builder.append(Integer.toHexString(b));
        }
        return builder.toString();
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String endpointLabel(int port) {
        return HOST + ":" + port;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String endpointSummary() {
        return endpointLabel(PORT);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static void closeQuietly(Socket socket) {
        clearPendingAuthorization(socket);
        try {
            socket.close();
        } catch (IOException ignored) {
            //closes the diagnostic bridge defensively because this path runs during failure cleanup.
        }
    }

    //records only completed ADB handshakes, not merely displayed RSA prompts.
    private static void markAuthorizedFingerprint(Context context, String keyFingerprint) {
        authorizationObservedAtMs = System.currentTimeMillis();
        verifiedFingerprintThisProcess = keyFingerprint == null ? "" : keyFingerprint.trim();
        prefs(context).edit()
                .remove(KEY_REJECTED_FINGERPRINT)
                .putString(KEY_AUTHORIZED_FINGERPRINT,
                        verifiedFingerprintThisProcess)
                .apply();
        FOREGROUND_CONSENT.authorizationVerified();
        resumeConsentWork();
        AppEventLogger.event(context, "adb_bridge authorized key=" + keyFingerprint);
        MainActivity.requestRuntimeStatusRefresh(context, true, "adb-authorization-verified");
        WazeStartCoordinator.onAdbConnected(context);
    }

    private static void clearAuthorizedFingerprint(Context context, String keyFingerprint) {
        WazeStartCoordinator.onAdbDisconnected();
        authorizationObservedAtMs = System.currentTimeMillis();
        verifiedFingerprintThisProcess = "";
        prefs(context).edit().remove(KEY_AUTHORIZED_FINGERPRINT)
                .putString(KEY_REJECTED_FINGERPRINT, keyFingerprint).apply();
        AppEventLogger.event(context, "adb_bridge authorization_revoked key=" + keyFingerprint);
        MainActivity.requestRuntimeStatusRefresh(context, true, "adb-authorization-rejected");
    }

    //tracks only the socket blocked on RSA consent so shell sessions remain untouched.
    private static boolean trackPendingAuthorization(
            Socket socket,
            long cancellationGeneration) {
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            if (authorizationCancellationPending
                    || cancellationGeneration != authorizationCancellationGeneration) {
                return false;
            }
            pendingAuthorizationSocket = socket;
            return true;
        }
    }

    //Capture at request admission; delayed work must not adopt a later cancellation.
    static long authorizationCancellationGeneration() {
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            return authorizationCancellationGeneration;
        }
    }

    static boolean isAuthorizationGenerationCurrent(long generation) {
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            return generation == authorizationCancellationGeneration;
        }
    }

    static boolean isAuthorizationCancellationPending() {
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            return authorizationCancellationPending;
        }
    }

    static Result authorizationSuperseded(Context context, String phase) {
        AppEventLogger.event(context, "adb_bridge authorization_superseded phase=" + phase);
        return Result.authorizationRequired("ADB authorization attempt cancelled or superseded.");
    }

    //Only the owner may release a cancellation; never clear a newer request's marker.
    static boolean clearPendingAuthorizationCancellation(long generation) {
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            if (generation != authorizationCancellationGeneration) {
                return false;
            }
            authorizationCancellationPending = false;
            return true;
        }
    }

    //prevents a completed or failed authorization attempt from cancelling a later retry.
    private static void clearPendingAuthorization(Socket socket) {
        synchronized (AUTHORIZATION_SOCKET_LOCK) {
            if (pendingAuthorizationSocket == socket) {
                pendingAuthorizationSocket = null;
            }
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static byte[] nulPayload(String text) {
        byte[] value = text.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[value.length + 1];
        System.arraycopy(value, 0, payload, 0, value.length);
        return payload;
    }
}
