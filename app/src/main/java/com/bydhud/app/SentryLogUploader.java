package com.bydhud.app;

import android.content.Context;

import java.io.File;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;

import io.sentry.Attachment;
import io.sentry.Hint;
import io.sentry.SentryClient;
import io.sentry.SentryEvent;
import io.sentry.SentryLevel;
import io.sentry.SentryOptions;
import io.sentry.hints.SubmissionResult;
import io.sentry.protocol.Message;
import io.sentry.protocol.SentryId;
import io.sentry.util.HintUtils;

// Sends only an explicitly selected diagnostic archive; no automatic telemetry is enabled.
final class SentryLogUploader {
    static final long MAX_ZIP_BYTES = 39_000_000L;
    private static final long CONFIRMATION_TIMEOUT_MS = 120_000L;

    static final class Result {
        final boolean ok;
        final String eventId;
        final String detail;
        final boolean unconfirmed;

        Result(boolean ok, String eventId, String detail) {
            this(ok, eventId, detail, false);
        }

        Result(boolean ok, String eventId, String detail, boolean unconfirmed) {
            this.ok = ok;
            this.eventId = eventId == null ? "" : eventId;
            this.detail = detail == null ? "" : detail;
            this.unconfirmed = unconfirmed;
        }
    }

    static final class SubmissionResultTracker implements SubmissionResult {
        private final CountDownLatch completion = new CountDownLatch(1);
        private volatile boolean success;

        @Override
        public void setResult(boolean result) {
            success = result;
            completion.countDown();
        }

        @Override
        public boolean isSuccess() {
            return success;
        }

        boolean await() throws InterruptedException {
            return completion.await(CONFIRMATION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }
    }

    private SentryLogUploader() {
    }

    static String newUploadId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    static Result upload(Context context, File archive, List<String> days) {
        return upload(context, archive, days, "");
    }

    static Result upload(Context context, File archive, List<String> days, String uploadId) {
        return upload(context, archive,
                "BYD HUD manual navigation log upload",
                "navigation_logs",
                days == null ? "" : String.join(",", days), uploadId, null, null);
    }

    static Result upload(Context context, File archive, List<String> days, String uploadId,
            SentryLogReport report, LogMailboxSnapshot mailbox) {
        return upload(context, archive, report.getTitle(), "navigation_logs",
                days == null ? "" : String.join(",", days), uploadId, report.getComment(), mailbox);
    }

    private static Result upload(Context context, File archive, String messageText,
            String uploadType, String selectedDays, String uploadId, String userComment, LogMailboxSnapshot mailbox) {
        String validation = validate(BuildConfig.SENTRY_DSN, archive);
        if (!validation.isEmpty()) {
            LogShareZip.deleteArtifact(archive);
            return new Result(false, "", validation);
        }
        SentryClient client = null;
        String submittedEventId = "";
        try {
            SentryOptions options = buildOptions(BuildConfig.SENTRY_DSN);
            client = new SentryClient(options);

            SentryEvent event = buildManualUploadEvent(
                    messageText, uploadType, selectedDays, uploadId, userComment, mailbox);

            Hint hint = new Hint();
            // The SDK sends asynchronously; it must not retain a path deleted after a timeout.
            hint.addAttachment(new Attachment(
                    Files.readAllBytes(archive.toPath()), archive.getName(), "application/zip"));
            SubmissionResultTracker submissionResult = new SubmissionResultTracker();
            HintUtils.setTypeCheckHint(hint, submissionResult);
            SentryId eventId = client.captureEvent(event, hint);
            if (SentryId.EMPTY_ID.equals(eventId)) {
                return new Result(false, "", "Sentry did not accept the upload");
            }
            submittedEventId = eventId.toString();
            if (!submissionResult.await()) {
                return new Result(false, submittedEventId,
                        "Delivery not confirmed within " + CONFIRMATION_TIMEOUT_MS + "ms", true);
            }
            if (!submissionResult.isSuccess()) {
                return new Result(false, "", "Sentry did not deliver the upload");
            }
            return new Result(true, eventId.toString(), "uploaded");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new Result(false, submittedEventId,
                    FailureDiagnostics.format(error, uploadId, "upload-wait"), !submittedEventId.isEmpty());
        } catch (Exception error) {
            return new Result(false, submittedEventId,
                    FailureDiagnostics.format(error, uploadId, "upload"), !submittedEventId.isEmpty());
        } finally {
            try {
                if (client != null) client.close(false);
            } catch (RuntimeException cleanup) {
                android.util.Log.e("BydHudSentry", "upload transport cleanup id=" + uploadId, cleanup);
            }
            LogShareZip.deleteArtifact(archive);
        }
    }

    static SentryOptions buildOptions(String dsn) {
        SentryOptions options = new SentryOptions();
        options.setDsn(dsn);
        options.setSampleRate(1.0);
        options.setTracesSampleRate(0.0);
        options.setProfilesSampleRate(0.0);
        options.setSendDefaultPii(false);
        options.setEnableUncaughtExceptionHandler(false);
        options.setEnableAutoSessionTracking(false);
        options.setEnableShutdownHook(false);
        options.setMaxAttachmentSize(MAX_ZIP_BYTES);
        options.setShutdownTimeoutMillis(2_000L);
        options.setFlushTimeoutMillis(2_000L);
        options.getIntegrations().clear();
        options.setBeforeSend((event, hint) ->
                "true".equals(event.getTag("bydhud_manual_upload")) ? event : null);
        return options;
    }

    static SentryEvent buildManualUploadEvent(
            String messageText, String uploadType, String selectedDays) {
        return buildManualUploadEvent(messageText, uploadType, selectedDays, "");
    }

    static SentryEvent buildManualUploadEvent(
            String messageText, String uploadType, String selectedDays, String uploadId) {
        return buildManualUploadEvent(messageText, uploadType, selectedDays, uploadId, null, null);
    }

    static SentryEvent buildManualUploadEvent(String messageText, String uploadType,
            String selectedDays, String uploadId, String userComment, LogMailboxSnapshot mailbox) {
        SentryEvent event = new SentryEvent();
        Message message = new Message();
        message.setMessage(messageText);
        event.setMessage(message);
        event.setLevel(SentryLevel.INFO);
        event.setTag("bydhud_manual_upload", "true");
        event.setTag("app_version", BuildConfig.VERSION_NAME);
        event.setTag("version_code", String.valueOf(BuildConfig.VERSION_CODE));
        event.setTag("upload_type", uploadType);
        if (selectedDays != null && !selectedDays.isEmpty()) {
            event.setTag("selected_days", selectedDays);
        }
        if (uploadId != null && !uploadId.isEmpty()) {
            event.setTag("upload_id", uploadId);
            event.setFingerprints(Collections.singletonList("manual-navigation-upload:" + uploadId));
        }
        if (userComment != null) {
            event.setExtra("user_comment", userComment);
        }
        if (mailbox != null) {
            event.setTag("mailbox_active", Boolean.toString(mailbox.getActive()));
            if (mailbox.getActive()) {
                event.setTag("mailbox_id", mailbox.getId());
                event.setExtra("mailbox_nickname", mailbox.getNickname());
            }
        }
        return event;
    }

    static String validate(String dsn, File archive) {
        if (dsn == null || !dsn.startsWith("https://")
                || dsn.contains("\n") || dsn.contains("\r")) {
            return "Sentry is not configured";
        }
        if (archive == null || !archive.isFile()) {
            return "Archive is missing";
        }
        long bytes = archive.length();
        if (bytes <= 0L || bytes >= MAX_ZIP_BYTES) {
            return "Archive must be between 1 byte and 38,999,999 bytes";
        }
        try (ZipFile zip = new ZipFile(archive)) {
            if (!zip.entries().hasMoreElements()) {
                return "Archive is empty";
            }
        } catch (Exception error) {
            return "Archive is invalid";
        }
        return "";
    }
}
