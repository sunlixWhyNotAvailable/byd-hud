package com.bydhud.app;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Owns the actual recovery command until its exit has been observed. */
final class ShellRecoveryCommand implements AutoCloseable {
    private final long timeoutMs;
    private final Consumer<String> logger;
    private final Consumer<String> failureObserver;
    private Attempt running;
    private long sequence;
    private String lastExit = "";
    private int sameExits;
    private boolean closed;

    ShellRecoveryCommand(long timeoutMs, Consumer<String> logger) {
        this(timeoutMs, logger, ignored -> { });
    }

    ShellRecoveryCommand(long timeoutMs, Consumer<String> logger, Consumer<String> failureObserver) {
        if (timeoutMs <= 0) throw new IllegalArgumentException("Invalid recovery timeout");
        this.timeoutMs = timeoutMs;
        this.logger = logger;
        this.failureObserver = failureObserver;
    }

    // Only a completed attempt can contribute to the minute-level failure streak.
    static final class RetrySchedule {
        private static final long[] DELAYS = {2_000L, 5_000L, 10_000L, 30_000L, 60_000L};
        private int step;
        private String previous = "";
        private int minuteFailures;

        void reset() {
            step = minuteFailures = 0;
            previous = "";
        }

        boolean immediate() { return step == 0; }

        /** Slows down only while a wake can still restart recovery immediately. */
        long nextDelay(String failure, boolean watchingWake) {
            if (step < DELAYS.length) return DELAYS[step++];
            if (!previous.equals(failure)) minuteFailures = 0;
            previous = failure;
            if (failure.isEmpty()) minuteFailures = 0;
            else minuteFailures++;
            return minuteFailures >= 3 && watchingWake ? 300_000L : 60_000L;
        }
    }

    boolean start(ProcessBuilder builder) throws IOException {
        return start(builder, ignored -> { });
    }

    synchronized boolean start(ProcessBuilder builder, Consumer<String> completed) throws IOException {
        if (closed || running != null) return false;
        Attempt attempt = new Attempt(++sequence, builder.start(), builder.command().toString());
        running = attempt;
        Thread monitor = new Thread(() -> monitor(attempt, completed), "shell-recovery-command");
        monitor.setDaemon(true);
        monitor.start();
        if (sameExits == 0) log(attempt, "started timeoutMs=" + timeoutMs);
        return true;
    }

    void cancel(String reason) {
        Attempt attempt;
        synchronized (this) { attempt = running; }
        if (attempt != null) terminate(attempt, reason);
    }

    @Override public void close() {
        synchronized (this) { closed = true; }
        cancel("runtime_stopped");
    }

    private void monitor(Attempt attempt, Consumer<String> completed) {
        Thread reader = new Thread(attempt::readOutput, "shell-recovery-output");
        reader.setDaemon(true);
        reader.start();
        boolean interrupted = false;
        try {
            if (!attempt.process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                terminate(attempt, "timeout");
            }
        } catch (InterruptedException error) {
            interrupted = true;
            terminate(attempt, "monitor_interrupted");
        }
        // A failed kill must retain ownership, never admit another command.
        for (;;) {
            try {
                int exitCode = attempt.process.waitFor();
                reader.join(1_000L);
                String output = attempt.output;
                String exit = "exited exitCode=" + exitCode + " reason=" + attempt.reason;
                String detail = output.isEmpty() ? exit : exit + " output=" + output;
                boolean cancelled = "client_connected".equals(attempt.reason)
                        || "runtime_stopped".equals(attempt.reason);
                boolean failed = !cancelled && (exitCode != 0 || !"completed".equals(attempt.reason));
                int repeats;
                int previousCount = 0;
                synchronized (this) {
                    if (running == attempt) running = null;
                    if (!lastExit.equals(detail)) {
                        previousCount = sameExits;
                        lastExit = detail;
                        sameExits = 0;
                    }
                    repeats = ++sameExits;
                }
                if (previousCount > 1) log(attempt, "previous_exit_count=" + previousCount);
                if (repeats == 1 || (exitCode == 0 && !failed) || repeats % 10 == 0)
                    log(attempt, (repeats == 1 ? detail : exit) + " count=" + repeats);
                if (failed && repeats == 1) {
                    try { failureObserver.accept("attempt=" + attempt.id + " " + detail + " command=" + attempt.command); }
                    catch (RuntimeException error) { log(attempt, "failure_observer_error=" + error); }
                }
                completed.accept(failed ? detail : "");
                break;
            } catch (InterruptedException error) {
                interrupted = true;
                terminate(attempt, "monitor_interrupted");
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void terminate(Attempt attempt, String reason) {
        boolean interrupted = false;
        synchronized (attempt) {
            if (!attempt.process.isAlive()) return;
            if (!"completed".equals(attempt.reason)) return;
            attempt.reason = reason;
            boolean exited = false;
            try {
                attempt.process.destroy();
                if (attempt.process.isAlive()) attempt.process.destroyForcibly();
                exited = attempt.process.waitFor(1_000L, TimeUnit.MILLISECONDS);
            }
            catch (InterruptedException error) { interrupted = true; }
            catch (RuntimeException error) {
                log(attempt, "termination_failed error=" + error.getClass().getSimpleName());
            }
            log(attempt, "termination reason=" + reason + " exited=" + exited);
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void log(Attempt attempt, String event) {
        try {
            logger.accept("attempt=" + attempt.id + " elapsedMs="
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - attempt.started) + " " + event);
        } catch (RuntimeException ignored) {
            // A diagnostic failure must not abandon a running command.
        }
    }

    private static final class Attempt {
        final long id;
        final Process process;
        final String command;
        final long started = System.nanoTime();
        volatile String reason = "completed";
        volatile String output = "output drain timed out";

        // Drain while the process runs, so a full pipe cannot block process exit.
        void readOutput() {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            boolean truncated = false;
            String error = "";
            try (java.io.InputStream input = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                for (int count; (count = input.read(buffer)) != -1;) {
                    int kept = Math.min(count, 65536 - bytes.size());
                    bytes.write(buffer, 0, kept);
                    truncated |= kept < count;
                }
            } catch (IOException failure) {
                error = " output_read_failed=" + failure;
            }
            output = new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8).trim()
                    + (truncated ? " [truncated at 65536 bytes]" : "") + error;
        }

        Attempt(long id, Process process, String command) {
            this.id = id;
            this.process = process;
            this.command = command;
        }
    }
}
