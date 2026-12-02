package com.bydhud.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.util.UUID;

/** Identifies reusable checkpoints without making disk cleanup a startup prerequisite. */
final class RuntimeStateEpoch {
    static final String PROCESS_ID = UUID.randomUUID().toString();

    private RuntimeStateEpoch() { }

    static boolean matches(int savedBoot, String savedProcess, int currentBoot, String process) {
        if (savedBoot >= 0 && currentBoot >= 0) return savedBoot == currentBoot;
        return process != null && !process.isEmpty() && process.equals(savedProcess);
    }

    static boolean isCurrent(Context context, SharedPreferences preferences, String prefix) {
        try {
            int savedBoot = preferences.getInt(prefix + "boot_count", -1);
            int currentBoot = bootCount(context);
            boolean current = matches(savedBoot, preferences.getString(prefix + "process_id", ""),
                    currentBoot, PROCESS_ID);
            if (!current && (preferences.contains(prefix + "boot_count")
                    || preferences.contains(prefix + "process_id"))
                    && AppEventLogger.routine(context, "runtime-state-stale-" + prefix)) {
                AppEventLogger.event(context, "runtime_state checkpoint_ignored group=" + prefix
                        + " recordedBoot=" + savedBoot + " currentBoot=" + currentBoot);
            }
            return current;
        } catch (RuntimeException failure) {
            if (AppEventLogger.routine(context, "runtime-state-checkpoint-read-" + prefix)) {
                AppEventLogger.event(context, FailureDiagnostics.format(
                        failure, "runtime-state", "read-checkpoint-" + prefix));
            }
            return false;
        }
    }

    static SharedPreferences.Editor stamp(Context context, SharedPreferences.Editor editor, String prefix) {
        return editor.putInt(prefix + "boot_count", bootCount(context))
                .putString(prefix + "process_id", PROCESS_ID);
    }

    static int bootCount(Context context) {
        try {
            return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException failure) {
            if (AppEventLogger.routine(context, "runtime-state-boot-read-failed")) {
                AppEventLogger.event(context, FailureDiagnostics.format(
                        failure, "runtime-state", "read-boot-count"));
            }
            return -1;
        }
    }
}
