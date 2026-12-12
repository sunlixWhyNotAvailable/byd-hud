package com.bydhud.app;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** Finalizes an orphan only after its writer is known to be gone. */
final class LogcatCaptureRecovery {
    private LogcatCaptureRecovery() { }

    static boolean sameBoot(int recorded, int current) {
        return recorded >= 0 && current >= 0 && recorded == current;
    }

    static boolean differentBoot(int recorded, int current) {
        return recorded >= 0 && current >= 0 && recorded != current;
    }

    /** Returns false when a terminal manifest outlived its capture checkpoint. */
    static boolean finishInterrupted(File directory, String captureId, JSONObject manifest,
            int recordedBoot, int currentBoot, long endedWallMs) throws IOException {
        if (captureId.isEmpty() || !captureId.equals(manifest.optString("captureId")))
            throw new IOException("Logcat checkpoint and manifest identities differ: " + directory);
        String status = manifest.optString("status");
        if ("saved".equals(status) || "interrupted".equals(status)) return false;
        String reason = differentBoot(recordedBoot, currentBoot) ? "android_boot_changed" : "capture_boot_unknown";
        File part = new File(directory, "logcat.log.part");
        File saved = new File(directory, "logcat.log");
        boolean missing = !part.isFile() && !saved.isFile();
        if (part.isFile()) {
            if (saved.exists()) throw new IOException("Both partial and saved capture exist: " + directory);
            Files.move(part.toPath(), saved.toPath());
        }
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IOException("Cannot create capture recovery directory: " + directory);
        try {
            manifest.put("status", "interrupted").put("streamComplete", false)
                    .put("knownLoss", true).put("captureBoot", recordedBoot)
                    .put("recoveredBoot", currentBoot).put("recoveryReason", reason)
                    .put("captureFilesMissing", missing).put("endedWallMs", endedWallMs)
                    .put("segments", saved.isFile() ? new JSONArray().put("logcat.log") : new JSONArray())
                    .put("bytes", saved.isFile() ? saved.length() : 0L);
            File target = new File(directory, "manifest.json");
            AtomicArtifactFile.publish(target, manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            JSONObject reopened = new JSONObject(new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
            if (!"interrupted".equals(reopened.optString("status"))
                    || reopened.optInt("captureBoot", -2) != recordedBoot
                    || reopened.optInt("recoveredBoot", -2) != currentBoot)
                throw new IOException("Interrupted capture manifest verification failed: " + target);
            return true;
        } catch (org.json.JSONException error) {
            throw new IOException("Interrupted capture manifest failed", error);
        }
    }
}
