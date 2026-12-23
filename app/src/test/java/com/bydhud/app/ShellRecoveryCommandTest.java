package com.bydhud.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class ShellRecoveryCommandTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    @Test public void onlyConsecutiveMinuteFailuresExtendRecoveryUntilWakeOrChange() {
        ShellRecoveryCommand.RetrySchedule schedule = new ShellRecoveryCommand.RetrySchedule();
        for (long delay : new long[]{2000, 5000, 10000, 30000, 60000, 60000, 60000, 300000}) {
            org.junit.Assert.assertEquals(delay, schedule.nextDelay("Failed transaction (2147483646)", true));
        }
        org.junit.Assert.assertEquals(60000, schedule.nextDelay("timeout", true));
        org.junit.Assert.assertEquals(60000, schedule.nextDelay("timeout", true));
        org.junit.Assert.assertEquals(60000, schedule.nextDelay("", true));
        org.junit.Assert.assertEquals(60000, schedule.nextDelay("timeout", true));
        schedule.reset();
        assertTrue(schedule.immediate());
        org.junit.Assert.assertEquals(2000, schedule.nextDelay("timeout", true));
    }

    @Test public void unobservableWakeKeepsMinuteRecovery() {
        ShellRecoveryCommand.RetrySchedule schedule = new ShellRecoveryCommand.RetrySchedule();
        for (int attempt = 0; attempt < 4; attempt++) schedule.nextDelay("timeout", false);
        for (int attempt = 0; attempt < 6; attempt++) {
            org.junit.Assert.assertEquals(60000, schedule.nextDelay("timeout", false));
        }
        org.junit.Assert.assertEquals(300000, schedule.nextDelay("timeout", true));
    }

    @Test public void realCommandExitIsLoggedAndAdmitsTheNextCommand() throws Exception {
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        File output = files.newFile();
        ProcessBuilder javaCommand = javaVersion(output);
        try (ShellRecoveryCommand owner = new ShellRecoveryCommand(10_000L, events::add)) {
            assertTrue(owner.start(javaCommand));
            assertTrue(awaitExit(events).contains("exitCode=0 reason=completed"));
            assertTrue(new String(Files.readAllBytes(output.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).contains("version"));
            assertTrue(owner.start(javaCommand));
            assertTrue(awaitExit(events).contains("exitCode=0 reason=completed"));
        }
    }

    @Test public void timeoutReapsRealProcessAndShutdownClosesAdmission() throws Exception {
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        ShellRecoveryCommand owner = new ShellRecoveryCommand(500L, events::add);
        File rejectedOutput = new File(files.getRoot(), "must-not-run.txt");
        try {
            assertTrue(owner.start(longRunningCommand()));
            assertFalse(owner.start(javaVersion(rejectedOutput)));
            assertFalse(rejectedOutput.exists());
            assertTrue(awaitExit(events).contains("reason=timeout"));
            assertTrue(owner.start(longRunningCommand()));
            owner.close();
            assertTrue(awaitExit(events).contains("reason=runtime_stopped"));
            assertFalse(owner.start(javaVersion(rejectedOutput)));
            assertFalse(rejectedOutput.exists());
        } finally {
            owner.close();
        }
    }

    @Test public void actualCommandFailureKeepsItsExitCodeAndCommandForDiagnostics() throws Exception {
        LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<String> failures = new LinkedBlockingQueue<>();
        ProcessBuilder invalidJava = new ProcessBuilder(new File(System.getProperty("java.home"),
                "bin/" + (isWindows() ? "java.exe" : "java")).getPath(), "--bydhud-invalid-option")
                .redirectErrorStream(true);
        try (ShellRecoveryCommand owner = new ShellRecoveryCommand(10_000L, events::add, failures::add)) {
            assertTrue(owner.start(invalidJava));
            String exit = awaitExit(events);
            assertTrue(exit.contains("exited exitCode=1 reason=completed"));
            assertTrue(exit.contains("--bydhud-invalid-option"));
            String failure = failures.poll(5, TimeUnit.SECONDS);
            assertTrue(failure != null && failure.contains("exitCode=1")
                    && failure.contains("--bydhud-invalid-option"));
        }
    }

    private static String awaitExit(LinkedBlockingQueue<String> events) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            String event = events.poll(100L, TimeUnit.MILLISECONDS);
            if (event != null && event.contains("exited exitCode=")) return event;
        }
        throw new AssertionError("Real command did not exit");
    }

    private static ProcessBuilder javaVersion(File output) {
        String binary = isWindows() ? "java.exe" : "java";
        return new ProcessBuilder(new File(System.getProperty("java.home"), "bin/" + binary)
                .getPath(), "-version").redirectErrorStream(true).redirectOutput(output);
    }

    private static ProcessBuilder longRunningCommand() {
        // Exercise real OS process lifetime; no replacement Android/Binder service.
        ProcessBuilder command = isWindows()
                ? new ProcessBuilder(new File(System.getenv("SystemRoot"), "System32/ping.exe")
                        .getPath(), "-t", "127.0.0.1")
                : new ProcessBuilder("/bin/sleep", "30");
        return command.redirectErrorStream(true)
                .redirectOutput(new File(isWindows() ? "NUL" : "/dev/null"));
    }

    private static boolean isWindows() {
        return File.separatorChar == '\\';
    }
}
