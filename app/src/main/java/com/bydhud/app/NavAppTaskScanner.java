package com.bydhud.app;

//parses activity tasks so runtime can detect whether navigation apps are visible or backgrounded.

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

//defines the NavAppTaskScanner module boundary so related behavior stays readable inside one unit.
final class NavAppTaskScanner {
    private static final String COMMAND = "dumpsys activity activities";
    private static final int MAIN_DISPLAY_ID = 0;
    private static final int IMPORTANCE_NOT_RUNNING = Integer.MAX_VALUE;
    private static final Pattern DISPLAY_SECTION_PATTERN =
            Pattern.compile("\\s*Display #([0-9]+).*");
    private static final Pattern ROOT_TASK_PATTERN =
            Pattern.compile("\\s*(?:\\*\\s*)?RootTask id=([0-9]+).*displayId=([0-9]+).*");
    private static final Pattern ROOT_TASK_HASH_PATTERN =
            Pattern.compile("\\s*(?:\\*\\s*)?RootTask\\{[^#]*#([0-9]+).*displayId=([0-9]+).*");
    private static final Pattern TASK_HASH_PATTERN =
            Pattern.compile("\\s*(?:\\*\\s*)?Task\\{[^#]*#([0-9]+).*displayId=([0-9]+).*");
    private static final Pattern TASK_HASH_NO_DISPLAY_PATTERN =
            Pattern.compile("\\s*(?:\\*\\s*)?Task\\{[^#]*#([0-9]+).*");
    // Android 10. The same line without the asterisk repeats a task and says nothing about its visibility.
    private static final Pattern LEGACY_TASK_PATTERN =
            Pattern.compile("\\s*\\*\\s*TaskRecord\\{[^#]*#([0-9]+).*\\sStackId=([0-9]+).*");
    private static final Pattern LEGACY_HEADER_PATTERN =
            Pattern.compile("\\s*(?:Stack #[0-9]+:|Task id #[0-9]+).*");
    private static final Pattern GLOBAL_TASK_SUMMARY_PATTERN = Pattern.compile(
            "\\s*(?:topDisplayFocusedRootTask|mFocusedRootTask)\\s*=.*");
    private static final Pattern SUPERVISOR_SECTION_PATTERN =
            Pattern.compile("(?m)^\\s*Activity(?:Task|Stack)Supervisor state:");
    private static final Pattern ACTIVITY_PACKAGE_PATTERN = Pattern.compile(
            "(?m)^\\s*packageName=([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)(?=\\s|$)");
    private static final Pattern TASK_OWNER_PATTERN = Pattern.compile(
            "\\s(?:A=(?:[0-9]+:)?|I=)([a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z0-9_]+)+)(?=[/\\s}]|$)");
    private static final Pattern WAZE_SURFACE_COMPONENT = Pattern.compile(
            "(?m)^\\s*(?:realActivity=|mActivityComponent=|\\*\\s*Hist #\\d+: ActivityRecord\\{[^\\r\\n]*?\\s)"
                    + "com\\.bydhud\\.app/(?:com\\.bydhud\\.app\\.|\\.)WazeSurfaceActivity(?=[\\s}]|$)");
    private static final String BOUNDS_RECT =
            "mBounds=Rect\\((-?\\d+),\\s*(-?\\d+) - (-?\\d+),\\s*(-?\\d+)\\)";
    private static final Pattern TASK_BOUNDS_PATTERN = Pattern.compile("(?m)^[\\t ]*" + BOUNDS_RECT);
    private static final Pattern CURRENT_BOUNDS_PATTERN = Pattern.compile(
            "(?m)^[\\t ]*CurrentConfiguration=\\{[^\\r\\n]*?winConfig=\\{[\\t ]*" + BOUNDS_RECT);
    private static final Pattern FOREGROUND_SERVICE_PATTERN = Pattern.compile(
            "(?im)\\b(?:isForeground|foregroundService|foreground)\\s*=\\s*true\\b");
    private static final SimpleDateFormat TIME_FORMAT =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static NavAppTaskScanner instance;

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static synchronized NavAppTaskScanner get(Context context) {
        if (instance == null) {
            instance = new NavAppTaskScanner(context.getApplicationContext());
        }
        return instance;
    }

    private final Context context;
    private final Object lock = new Object();
    private final AtomicBoolean scanInProgress = new AtomicBoolean(false);
    private Snapshot snapshot;
    private long revision;

    //initializes owned dependencies here so later runtime work can avoid repeated setup.
    private NavAppTaskScanner(Context context) {
        this.context = context.getApplicationContext();
        if (ShellRuntimeSession.mayRestore(context)) {
            try {
                String saved = ShellRuntimeSession.prefs(context).getString("apps", "");
                if (!saved.isEmpty()) snapshot = Snapshot.restore(new org.json.JSONObject(saved));
            } catch (org.json.JSONException ignored) { }
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    Snapshot currentSnapshot() {
        synchronized (lock) {
            if (snapshot != null) {
                return snapshot;
            }
        }
        Snapshot processOnly = scanProcessOnly("initial");
        synchronized (lock) {
            if (snapshot == null) {
                snapshot = processOnly;
            }
            return snapshot;
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    Snapshot forceScanIfIdle() {
        synchronized (lock) {
            if (!scanInProgress.compareAndSet(false, true)) {
                return null;
            }
        }
        boolean completed = false;
        try {
            Snapshot scanned = scanWithTasks();
            synchronized (lock) {
                snapshot = preferredSnapshot(snapshot, scanned);
                try {
                    ShellRuntimeSession.prefs(context).edit().putString("apps", snapshot.checkpoint().toString()).apply();
                } catch (org.json.JSONException ignored) { }
                revision = Math.max(revision + 1L, System.currentTimeMillis());
                scanInProgress.set(false);
                completed = true;
                return snapshot;
            }
        } finally {
            if (!completed) {
                synchronized (lock) {
                    scanInProgress.set(false);
                }
            }
        }
    }

    long revision() {
        synchronized (lock) {
            return revision;
        }
    }

    private static Snapshot preferredSnapshot(Snapshot current, Snapshot scanned) {
        if (current != null
                && current.hasAuthoritativeTaskState()
                && (scanned == null || !scanned.hasAuthoritativeTaskState())) {
            return current;
        }
        return scanned == null ? current : scanned;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private Snapshot scanWithTasks() {
        long now = System.currentTimeMillis();
        Map<String, RowBuilder> rows = collectProcessRows();
        String source = "task";
        String status = "ok";
        boolean taskOnly = false;
        try {
            LocalAdbBridge.ShellResult result =
                    LocalAdbBridge.runRuntimeShellCommand(context, COMMAND);
            if (result.success()) {
                parseTaskRows(result.output, rows);
                taskOnly = true;
            } else {
                source = "process";
                status = "adb " + result.shortDetail();
            }
        } catch (IOException | SecurityException e) {
            source = "process";
            status = e.getClass().getSimpleName();
        }
        Snapshot result = buildSnapshot(rows, now, source, status, taskOnly);
        AppEventLogger.event(context, "apps_scan source=" + result.source
                + " rows=" + result.rows.size()
                + " status=" + safe(result.status));
        return result;
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private Snapshot scanProcessOnly(String status) {
        long now = System.currentTimeMillis();
        return buildSnapshot(collectProcessRows(), now, "process", status, false);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private Map<String, RowBuilder> collectProcessRows() {
        Map<String, RowBuilder> rows = new HashMap<>();
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> processes =
                manager == null ? null : manager.getRunningAppProcesses();
        if (processes == null) {
            return rows;
        }
        for (ActivityManager.RunningAppProcessInfo process : processes) {
            String[] packages = process.pkgList == null || process.pkgList.length == 0
                    ? new String[]{process.processName}
                    : process.pkgList;
            for (String packageName : packages) {
                String normalized = normalizePackage(packageName);
                if (!isVisiblePackage(normalized)) {
                    continue;
                }
                RowBuilder row = rows.get(normalized);
                if (row == null) {
                    row = new RowBuilder(normalized);
                    rows.put(normalized, row);
                }
                if (!row.hasProcess || process.importance < row.importance) {
                    row.hasProcess = true;
                    row.processName = process.processName == null ? normalized : process.processName;
                    row.importance = process.importance;
                }
            }
        }
        return rows;
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private void parseTaskRows(String dumpsys, Map<String, RowBuilder> rows) {
        String[] lines = activityTaskLines(dumpsys);
        int currentTaskId = -1;
        int currentDisplayId = -1;
        int sectionDisplayId = -1;
        StringBuilder block = new StringBuilder();
        for (String line : lines) {
            Matcher displaySection = DISPLAY_SECTION_PATTERN.matcher(line);
            if (displaySection.matches()) {
                parseTaskBlock(currentTaskId, currentDisplayId, block, rows);
                currentTaskId = -1;
                currentDisplayId = -1;
                block.setLength(0);
                sectionDisplayId = parseInt(displaySection.group(1), -1);
            }
            if (isGlobalTaskSummary(line)) {
                parseTaskBlock(currentTaskId, currentDisplayId, block, rows);
                currentTaskId = -1;
                currentDisplayId = -1;
                sectionDisplayId = -1;
                block.setLength(0);
                continue;
            }
            int[] task = parseTaskHeader(line, sectionDisplayId);
            if (task != null) {
                parseTaskBlock(currentTaskId, currentDisplayId, block, rows);
                currentTaskId = task[0];
                currentDisplayId = task[1];
                block.setLength(0);
            }
            if (currentTaskId >= 0) {
                block.append(line).append('\n');
            }
        }
        parseTaskBlock(currentTaskId, currentDisplayId, block, rows);
    }

    static boolean shouldReplaceTaskSelection(
            boolean hasCurrent,
            boolean currentVisible,
            boolean candidateVisible) {
        return !hasCurrent || (!currentVisible && candidateVisible);
    }

    static TeardownEvidence confirmTeardown(Context context, String packageName) {
        String normalized = normalizePackage(packageName);
        if (!isSupportedTeardownPackage(normalized)) {
            return TeardownEvidence.unavailable("unsupported package");
        }
        try {
            LocalAdbBridge.ShellResult activities = LocalAdbBridge.runRuntimeShellCommand(
                    context, COMMAND);
            if (activities.deferred()) return TeardownEvidence.deferred(activities.shortDetail());
            LocalAdbBridge.ShellResult services = LocalAdbBridge.runRuntimeShellCommand(
                    context, "dumpsys activity services " + normalized);
            if (services.deferred()) {
                return TeardownEvidence.deferred("activities=" + activities.shortDetail()
                        + " services=" + services.shortDetail());
            }
            if (!activities.success() || !services.success()) {
                return TeardownEvidence.unavailable(
                        "adb unavailable activities=" + activities.shortDetail()
                                + " services=" + services.shortDetail());
            }
            NavAppTaskScanner scanner = new NavAppTaskScanner(context.getApplicationContext());
            Map<String, RowBuilder> rows = new HashMap<>();
            scanner.parseTaskRows(activities.output, rows);
            RowBuilder row = rows.get(normalized);
            boolean taskPresent = row != null && row.hasTask;
            boolean foregroundService = FOREGROUND_SERVICE_PATTERN
                    .matcher(services.output == null ? "" : services.output)
                    .find();
            return new TeardownEvidence(
                    true, false, taskPresent, foregroundService,
                    "task=" + taskPresent + " foregroundService=" + foregroundService
                            + " process=ignored");
        } catch (IOException | SecurityException error) {
            return TeardownEvidence.unavailable(error.getClass().getSimpleName());
        }
    }

    static boolean isTeardownPositiveForTest(
            boolean adbAvailable, boolean taskPresent, boolean foregroundService) {
        return adbAvailable && !taskPresent && !foregroundService;
    }

    private static boolean isSupportedTeardownPackage(String packageName) {
        return "com.waze".equals(packageName)
                || "com.google.android.apps.maps".equals(packageName)
                || "app.revanced.android.apps.maps".equals(packageName);
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private void parseTaskBlock(
            int taskId,
            int displayId,
            StringBuilder block,
            Map<String, RowBuilder> rows) {
        if (taskId < 0 || block == null || block.length() == 0) {
            return;
        }
        String value = block.toString();
        Set<String> packages = taskPackages(value);
        if (packages.isEmpty()) {
            return;
        }
        boolean visible = parseVisible(value);
        for (String packageName : packages) {
            if (!isVisiblePackage(packageName) || !isInstalledPackage(packageName)) continue;
            RowBuilder row = rows.get(packageName);
            if (row == null) {
                row = new RowBuilder(packageName);
                rows.put(packageName, row);
            }
            if (shouldReplaceTaskSelection(row.hasTask, row.visible, visible)) {
                row.hasTask = true;
                row.visible = visible;
                row.taskId = taskId;
                row.displayId = displayId;
            }
        }
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    static Set<String> taskPackages(String value) {
        Set<String> packages = new HashSet<>();
        String block = value == null ? "" : value;
        Matcher matcher = ACTIVITY_PACKAGE_PATTERN.matcher(block);
        while (matcher.find()) {
            packages.add(matcher.group(1));
        }
        // Compact dumps may omit Activity details; only the task header can identify its owner.
        if (packages.isEmpty()) {
            int newline = block.indexOf('\n');
            matcher = TASK_OWNER_PATTERN.matcher(newline < 0 ? block : block.substring(0, newline));
            if (matcher.find()) packages.add(matcher.group(1));
        }
        return packages;
    }

    static boolean matchesTransferTarget(String logicalPackage, boolean surfaceTarget, String block) {
        if (surfaceTarget) {
            return "com.waze".equals(logicalPackage) && block != null
                    && WAZE_SURFACE_COMPONENT.matcher(block).find();
        }
        return taskPackages(block).contains(logicalPackage);
    }

    static String[] activityTaskLines(String dumpsys) {
        String value = dumpsys == null ? "" : dumpsys;
        // The supervisor section repeats tasks and historical references without activity-tree scope.
        Matcher summary = SUPERVISOR_SECTION_PATTERN.matcher(value);
        if (summary.find()) value = value.substring(0, summary.start());
        String[] lines = value.split("\\r?\\n");
        return value.contains("* TaskRecord{") ? legacyTaskLines(lines) : lines;
    }

    /** Android 10 prints headers with empty bounds between two tasks; they belong to neither. */
    private static String[] legacyTaskLines(String[] lines) {
        List<String> kept = new ArrayList<>();
        boolean insideTask = false;
        for (String line : lines) {
            if (LEGACY_HEADER_PATTERN.matcher(line).matches()) {
                insideTask = false;
            } else if (DISPLAY_SECTION_PATTERN.matcher(line).matches()) {
                insideTask = false;
                kept.add(line);
            } else {
                insideTask |= LEGACY_TASK_PATTERN.matcher(line).matches();
                if (insideTask) kept.add(line);
            }
        }
        return kept.toArray(new String[0]);
    }

    /** The Android 10 stack that holds the task, or -1. Newer versions have no separate stack number. */
    static int stackId(String dumpsys, int taskId) {
        for (String line : activityTaskLines(dumpsys)) {
            Matcher task = LEGACY_TASK_PATTERN.matcher(line);
            if (task.matches() && parseInt(task.group(1), -1) == taskId) return parseInt(task.group(2), -1);
        }
        return -1;
    }

    static int[] parseTaskBounds(String block) {
        if (block == null) return null;
        Matcher bounds = TASK_BOUNDS_PATTERN.matcher(block);
        if (!bounds.find()) {
            // DiLink nests live bounds here; last-reported configurations can be stale after a move.
            bounds = CURRENT_BOUNDS_PATTERN.matcher(block);
            if (!bounds.find()) return null;
        }
        try {
            int left = Integer.parseInt(bounds.group(1));
            int top = Integer.parseInt(bounds.group(2));
            int right = Integer.parseInt(bounds.group(3));
            int bottom = Integer.parseInt(bounds.group(4));
            return right > left && bottom > top ? new int[]{left, top, right, bottom} : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    private boolean isVisiblePackage(String packageName) {
        return !packageName.isEmpty()
                && !NavAppFilter.shouldHideFromCaptureList(context, packageName);
    }

    //keeps this predicate explicit so safety checks can be audited without tracing callers.
    private boolean isInstalledPackage(String packageName) {
        try {
            context.getPackageManager().getApplicationInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    static int[] parseTaskHeader(String line, int fallbackDisplayId) {
        Matcher root = ROOT_TASK_PATTERN.matcher(line);
        if (!root.matches()) {
            root = ROOT_TASK_HASH_PATTERN.matcher(line);
        }
        if (!root.matches()) {
            root = TASK_HASH_PATTERN.matcher(line);
        }
        if (root.matches()) {
            return new int[]{
                    parseInt(root.group(1), -1),
                    parseInt(root.group(2), -1)
            };
        }
        root = TASK_HASH_NO_DISPLAY_PATTERN.matcher(line);
        if (!root.matches()) {
            root = LEGACY_TASK_PATTERN.matcher(line);
        }
        if (!root.matches()) {
            return null;
        }
        return new int[]{
                parseInt(root.group(1), -1),
                fallbackDisplayId
        };
    }

    static boolean isGlobalTaskSummary(String line) {
        return GLOBAL_TASK_SUMMARY_PATTERN.matcher(line == null ? "" : line).matches();
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static boolean parseVisible(String block) {
        String safe = block == null ? "" : block;
        if (safe.contains("visible=false") || safe.contains("isVisible=false")) {
            return false;
        }
        return safe.contains("visible=true") || safe.contains("isVisible=true") || !safe.isEmpty();
    }

    //builds this artifact here so callers do not duplicate protocol or UI construction details.
    private Snapshot buildSnapshot(
            Map<String, RowBuilder> rows,
            long scannedAtMs,
            String source,
            String status,
            boolean taskOnly) {
        List<Row> result = new ArrayList<>();
        for (RowBuilder builder : rows.values()) {
            if (!builder.hasTask && !builder.hasProcess) {
                continue;
            }
            if (taskOnly && !builder.hasTask) {
                continue;
            }
            result.add(builder.toRow());
        }
        Collections.sort(result, new Comparator<Row>() {
            @Override
            //keeps this step explicit so callers can rely on one documented behavior boundary.
            public int compare(Row left, Row right) {
                if (left.hasTask != right.hasTask) {
                    return left.hasTask ? -1 : 1;
                }
                int byDisplay = Integer.compare(left.displayId, right.displayId);
                if (byDisplay != 0) {
                    return byDisplay;
                }
                int byImportance = Integer.compare(left.importance, right.importance);
                if (byImportance != 0) {
                    return byImportance;
                }
                return left.packageName.compareToIgnoreCase(right.packageName);
            }
        });
        return new Snapshot(result, scannedAtMs, formatScanTime(scannedAtMs), source, status);
    }

    //keeps this step explicit so callers can rely on one documented behavior boundary.
    private static String formatScanTime(long timeMs) {
        synchronized (TIME_FORMAT) {
            return TIME_FORMAT.format(new Date(timeMs));
        }
    }

    //parses source data here so downstream HUD code receives normalized navigation fields.
    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String normalizePackage(String packageName) {
        return packageName == null ? "" : packageName.trim().toLowerCase(Locale.ROOT);
    }

    //normalizes values here so malformed app text cannot leak into HUD payloads.
    private static String safe(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }

    //models Snapshot data here so transport and parser layers share a stable contract.
    static final class Snapshot {
        final List<Row> rows;
        final long scannedAtMs;
        final String lastScanText;
        final String source;
        final String status;

        Snapshot(List<Row> rows, long scannedAtMs, String lastScanText, String source, String status) {
            this.rows = rows == null ? Collections.<Row>emptyList() : rows;
            this.scannedAtMs = scannedAtMs;
            this.lastScanText = lastScanText == null ? "--:--:--" : lastScanText;
            this.source = source == null ? "" : source;
            this.status = status == null ? "" : status;
        }

        boolean hasAuthoritativeTaskState() {
            return "task".equals(source) && "ok".equals(status);
        }

        org.json.JSONObject checkpoint() throws org.json.JSONException {
            org.json.JSONArray items = new org.json.JSONArray();
            for (Row row : rows) items.put(new org.json.JSONArray().put(row.packageName).put(row.processName)
                    .put(row.importance).put(row.hasProcess).put(row.hasTask).put(row.taskId).put(row.displayId).put(row.visible));
            return new org.json.JSONObject().put("rows", items).put("time", scannedAtMs)
                    .put("text", lastScanText).put("status", status);
        }

        static Snapshot restore(org.json.JSONObject saved) throws org.json.JSONException {
            List<Row> rows = new ArrayList<>();
            org.json.JSONArray items = saved.getJSONArray("rows");
            for (int i = 0; i < items.length(); i++) {
                org.json.JSONArray row = items.getJSONArray(i);
                rows.add(new Row(row.getString(0), row.getString(1), row.getInt(2), row.getBoolean(3),
                        row.getBoolean(4), row.getInt(5), row.getInt(6), row.getBoolean(7)));
            }
            // Last observation for immediate UI display, never fresh task authority.
            return new Snapshot(rows, saved.getLong("time"), saved.getString("text"), "cached", saved.getString("status"));
        }
    }

    static final class TeardownEvidence {
        final boolean adbAvailable;
        final boolean deferred;
        final boolean taskPresent;
        final boolean foregroundServicePresent;
        final String reason;

        private TeardownEvidence(boolean adbAvailable, boolean deferred, boolean taskPresent,
                boolean foregroundServicePresent, String reason) {
            this.adbAvailable = adbAvailable;
            this.deferred = deferred;
            this.taskPresent = taskPresent;
            this.foregroundServicePresent = foregroundServicePresent;
            this.reason = reason == null ? "" : reason;
        }

        static TeardownEvidence unavailable(String reason) {
            return new TeardownEvidence(false, false, true, true, reason);
        }

        static TeardownEvidence deferred(String reason) {
            return new TeardownEvidence(false, true, true, true, reason);
        }

        boolean positive() {
            return isTeardownPositiveForTest(adbAvailable, taskPresent,
                    foregroundServicePresent);
        }
    }

    //defines the Row module boundary so related behavior stays readable inside one unit.
    static final class Row {
        final String packageName;
        final String processName;
        final int importance;
        final boolean hasProcess;
        final boolean hasTask;
        final int taskId;
        final int displayId;
        final boolean visible;

        Row(
                String packageName,
                String processName,
                int importance,
                boolean hasProcess,
                boolean hasTask,
                int taskId,
                int displayId,
                boolean visible) {
            this.packageName = packageName == null ? "" : packageName;
            this.processName = processName == null ? "" : processName;
            this.importance = importance;
            this.hasProcess = hasProcess;
            this.hasTask = hasTask;
            this.taskId = taskId;
            this.displayId = displayId;
            this.visible = visible;
        }
    }

    //defines the RowBuilder module boundary so related behavior stays readable inside one unit.
    private static final class RowBuilder {
        final String packageName;
        String processName = "";
        int importance = IMPORTANCE_NOT_RUNNING;
        boolean hasProcess;
        boolean hasTask;
        int taskId = -1;
        int displayId = MAIN_DISPLAY_ID;
        boolean visible;

        RowBuilder(String packageName) {
            this.packageName = packageName;
        }

        //renders this UI section here so screen structure stays traceable during preview and car testing.
        Row toRow() {
            return new Row(
                    packageName,
                    processName.isEmpty() ? (hasTask ? "task" : "not running") : processName,
                    importance,
                    hasProcess,
                    hasTask,
                    taskId,
                    displayId,
                    visible);
        }
    }
}
