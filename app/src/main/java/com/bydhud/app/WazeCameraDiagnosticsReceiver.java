package com.bydhud.app;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import com.bydhud.navexport.WazeRouteExport.CameraDiagnostics;

import org.json.JSONException;
import org.json.JSONObject;

/** Route-free camera observations do not participate in navigator startup or admission. */
public final class WazeCameraDiagnosticsReceiver extends BroadcastReceiver {
    private static long generation = -1;
    private static long sequence = -1;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !CameraDiagnostics.ACTION.equals(intent.getAction())) return;
        long now = SystemClock.elapsedRealtime();
        try {
            PendingIntent identity = intent.getParcelableExtra("identity");
            if (!WazeRouteLifecycleV2Receiver.trustedIdentity(context, identity)) return;

            String event = intent.getStringExtra("event");
            String id = intent.getStringExtra("camera_id");
            String type = intent.getStringExtra("type");
            String route = intent.getStringExtra("route_state");
            long incomingGeneration = intent.getLongExtra("producer_generation", -1);
            long incomingSequence = intent.getLongExtra("sequence", -1);
            long observed = intent.getLongExtra("source_elapsed_ms", -1);
            boolean update = "repository".equals(event);
            boolean coverage = "coverage".equals(event);
            if ((!update && !coverage && !"start".equals(event) && !"end".equals(event) && !"sound".equals(event))
                    || id == null || id.length() > 170 || (coverage ? !id.isEmpty() : id.isEmpty())
                    || (coverage ? !"unknown".equals(type) : !"camera".equals(type))
                    || (!"inactive".equals(route) && !"unknown".equals(route))
                    || incomingGeneration < 0 || incomingSequence <= 0
                    || observed < incomingGeneration || observed > now
                    || !accept(incomingGeneration, incomingSequence)) return;

            boolean detailed = HudPrefs.isDetailedDebugArtifactsEnabled(context);
            if (update && !detailed && !AppEventLogger.routine(context, "waze_camera_repository")) return;
            JSONObject record = new JSONObject().put("event", event)
                    .put("type", type).put("route_state", route)
                    .put("producer_generation", incomingGeneration)
                    .put("sequence", incomingSequence).put("source_elapsed_ms", observed)
                    .put("receive_elapsed_ms", now);
            if (!coverage) record.put("camera_id", id);
            else {
                record.put("unclassified_lifecycle", Math.max(0, intent.getIntExtra("unclassified_lifecycle", 0)));
                record.put("coalescing_overflow", Math.max(0, intent.getIntExtra("coalescing_overflow", 0)));
            }
            if (update) {
                boolean validityPresent = intent.getBooleanExtra("validity_present", false);
                record.put("validity_present", validityPresent);
                if (validityPresent) record.put("valid", intent.getBooleanExtra("valid", false));
                record.put("coalesced", Math.max(0, intent.getIntExtra("coalesced", 0)));
                if (detailed) {
                    putMetric(record, intent, "distance_m");
                    putMetric(record, intent, "time_s");
                }
            }
            AppEventLogger.event(context, "waze_camera " + record);
        } catch (RuntimeException | JSONException error) {
            AppEventLogger.event(context, "waze_camera rejected "
                    + android.util.Log.getStackTraceString(error).replace('\n', ' '));
        }
    }

    private static synchronized boolean accept(long incomingGeneration, long incomingSequence) {
        if (incomingGeneration < generation
                || (incomingGeneration == generation && incomingSequence <= sequence)) return false;
        generation = incomingGeneration;
        sequence = incomingSequence;
        return true;
    }

    private static void putMetric(JSONObject record, Intent intent, String key) throws JSONException {
        boolean present = intent.hasExtra(key);
        record.put(key + "_present", present);
        if (present) record.put(key, intent.getIntExtra(key, -1));
    }
}
