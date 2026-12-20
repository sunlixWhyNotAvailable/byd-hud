package com.bydhud.navexport;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Objects;

/** Waze 5.25 only. Hooks run on Waze's main callbacks; native queries use its own scheduler. */
public final class WazeRouteExport {
    public static final int PAYLOAD_REVISION = 9;
    private static volatile String cameraRouteState = "unknown";
    private static volatile java.lang.reflect.Method setManeuverSeconds;
    private static boolean maneuverTimeErrorLogged;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Context context;
    private static RouteExport output;
    private static boolean active;
    private static Object manager;
    private static Object sourceRoute;
    private static Object geometry;
    private static RouteData.Maneuver[] maneuvers = new RouteData.Maneuver[0];
    private static boolean maneuversAvailable;
    private static boolean maneuversComplete;
    private static boolean routePublished;
    private static String routeId = "";
    private static long generation;
    private static boolean queryPending;
    private static long querySerial;
    private static boolean refreshItemsAfterQuery;
    private static String lastStepRefreshKey = "";
    private static Runnable queryTimeout;
    private static Runnable retryTask;
    private static final WazeManeuverRecovery recovery = new WazeManeuverRecovery();
    private static final java.util.Set<String> failedStages = new java.util.HashSet<>();
    private static int currentSegment = -1;
    private static int nextSegment = -1;
    private static int currentInstruction = -1;
    private static int nextInstruction = -1;

    private WazeRouteExport() { }

    public static synchronized void init(Context value) {
        context = value.getApplicationContext();
    }

    // The AndroidX Trip builder also runs for street, lane and distance changes.
    // Only a new native sample can supply a time, once, for the same current step.
    private static long etaAt = -1;
    private static int etaSeconds;
    private static boolean segmentReported;

    public static synchronized void currentEtaSeconds(int seconds) {
        etaSeconds = seconds;
        etaAt = seconds < 0 || (segmentReported && currentSegment == -1 && currentInstruction == 5)
                ? -1 : SystemClock.elapsedRealtime();
    }

    public static synchronized void maneuverTime(Object builder, Long seconds) {
        if (builder == null || seconds == null || seconds < 0 || etaAt < 0
                || seconds.longValue() != etaSeconds || SystemClock.elapsedRealtime() - etaAt > 5_000L) return;
        try {
            java.lang.reflect.Method setter = setManeuverSeconds;
            if (setter == null) {
                setter = builder.getClass().getMethod("setRemainingTimeSeconds", long.class);
                setManeuverSeconds = setter;
            }
            setter.invoke(builder, seconds);
            etaAt = -1;
        } catch (ReflectiveOperationException | RuntimeException error) {
            if (!maneuverTimeErrorLogged) {
                maneuverTimeErrorLogged = true;
                Log.e("BYD_WAZE_MANEUVER", "current step estimate rejected", error);
            }
        }
    }

    public static void cameraRepository(Object update) { CameraDiagnostics.repository(update); }
    public static void cameraStart(Object id) { CameraDiagnostics.lifecycle("start", id); }
    public static void cameraEnd(Object id) { CameraDiagnostics.lifecycle("end", id); }
    public static void cameraSound(Object id) { CameraDiagnostics.lifecycle("sound", id); }

    public static synchronized void route(Object owner, Object route) {
        try {
            manager = owner;
            Object previousRoute = sourceRoute;
            sourceRoute = route;
            if (route == null) {
                reset("no_source_route");
                return;
            }
            String id = (String) RouteExport.call(route, "getRouteUUID");
            Object line = RouteExport.call(route, "getGeometry");
            if (id.equals(routeId) && line.equals(geometry)) {
                if (previousRoute != null && sameRouteInstructions(previousRoute, route)) return;
                refreshRouteItems();
                return;
            }
            routeId = id;
            replaceGeometry(line);
        } catch (Exception e) {
            reset("route_unavailable");
            failed("route", e);
        }
    }

    private static boolean sameRouteInstructions(Object left, Object right) throws Exception {
        if (left == right) return true;
        List<?> before = (List<?>) RouteExport.call(left, "getSegmentsList");
        List<?> after = (List<?>) RouteExport.call(right, "getSegmentsList");
        if (before.size() != after.size()) return false;
        for (int i = 0; i < before.size(); i++) {
            Object a = before.get(i), b = after.get(i);
            if (a == b) continue;
            // ETA/traffic updates alone do not replace the route. These are the
            // source intervals used to locate and validate its maneuvers.
            if (!Objects.equals(RouteExport.call(a, "hasLengthMeters"), RouteExport.call(b, "hasLengthMeters"))
                    || !Objects.equals(RouteExport.call(a, "getLengthMeters"), RouteExport.call(b, "getLengthMeters"))
                    || !Objects.equals(RouteExport.call(a, "getInstruction"), RouteExport.call(b, "getInstruction"))) return false;
        }
        return true;
    }

    public static synchronized void geometry(Object owner, Object line) {
        try {
            manager = owner;
            if (line == null || !line.equals(geometry)) replaceGeometry(line);
        } catch (Exception e) {
            reset("geometry_unavailable");
            failed("geometry", e);
        }
    }

    private static void replaceGeometry(Object line) throws Exception {
        if (line == null) {
            reset("geometry_unavailable");
            return;
        }
        geometry = line;
        refreshRouteItems();
    }

    private static void refreshRouteItems() throws Exception {
        maneuvers = new RouteData.Maneuver[0];
        maneuversAvailable = false;
        maneuversComplete = false;
        routePublished = false;
        generation++;
        resetRecovery();
        failedStages.clear();
        etaAt = -1;
        segmentReported = false;
        // A changed source interval table invalidates the old numeric association.
        currentSegment = nextSegment = currentInstruction = nextInstruction = -1;
        refreshItemsAfterQuery = false;
        lastStepRefreshKey = "";
        publish();
        requestItems();
    }

    public static synchronized void navigating(Object owner, boolean value, int reason) {
        cameraRouteState = value ? "active" : "inactive";
        try {
            manager = owner;
            if (active == value && (value || geometry == null)) return;
            active = value;
            if (!value) reset("navigation_stopped_" + reason);
            else {
                publish();
                requestItems();
            }
        } catch (Exception e) { failed("state", e); }
    }

    public static synchronized void currentStreet(Object update) {
        try {
            int segment = ((Number) RouteExport.call(update, "getSegmentIdx")).intValue();
            if (segment != currentSegment || !segmentReported) etaAt = -1;
            currentSegment = segment;
            segmentReported = true;
            step();
        } catch (Exception e) {
            currentSegment = -1;
            segmentReported = false;
            etaAt = -1;
            step();
            failed("current_street", e);
        }
    }

    public static synchronized void nextStreet(Object update) {
        try {
            nextSegment = ((Number) RouteExport.call(update, "getSegmentIdx")).intValue();
            step();
        } catch (Exception e) {
            nextSegment = -1;
            step();
            failed("next_street", e);
        }
    }

    public static synchronized void currentInstruction(int value) {
        if (currentInstruction != value) etaAt = -1;
        currentInstruction = value;
        step();
    }

    public static synchronized void nextInstruction(int value) {
        nextInstruction = value;
        step();
    }

    private static void step() {
        if (!active || output == null || geometry == null) return;
        Bundle data = new Bundle();
        data.putInt("currentSegmentIndex", currentSegment);
        data.putInt("nextSegmentIndex", nextSegment);
        data.putInt("currentInstruction", currentInstruction);
        data.putInt("nextInstruction", nextInstruction);
        // Preserve raw indices until their association with NavigationItem is verified on-device.
        data.putString("association", "source_indices");
        String key = currentSegment + ":" + nextSegment + ":" + currentInstruction + ":" + nextInstruction;
        output.step(key, data);
        boolean compatible = currentStepMatchesItems();
        String refreshKey = currentSegment + ":" + currentInstruction;
        if (compatible) lastStepRefreshKey = "";
        if (maneuversAvailable && currentSegment >= 0 && currentInstruction >= 0
                && !refreshKey.equals(lastStepRefreshKey) && !compatible) {
            lastStepRefreshKey = refreshKey;
            long token = generation;
            MAIN.post(() -> {
                synchronized (WazeRouteExport.class) {
                    if (token != generation || !active || !refreshKey.equals(lastStepRefreshKey)
                            || currentStepMatchesItems()) return;
                    if (queryPending) refreshItemsAfterQuery = true;
                    else { resetRecovery(); requestItems(); }
                }
            });
        }
    }

    private static boolean currentStepMatchesItems() {
        if (currentSegment < 0 || currentInstruction < 0) return false;
        for (RouteData.Maneuver item : maneuvers) {
            if (item.instructionSegmentIndex >= currentSegment)
                return Integer.toString(currentInstruction).equals(item.type);
        }
        return false;
    }

    private static void reset(String reason) {
        etaAt = -1;
        segmentReported = false;
        generation++;
        resetRecovery();
        failedStages.clear();
        geometry = null;
        maneuvers = new RouteData.Maneuver[0];
        maneuversAvailable = false;
        maneuversComplete = false;
        routePublished = false;
        routeId = "";
        refreshItemsAfterQuery = false;
        lastStepRefreshKey = "";
        currentSegment = nextSegment = currentInstruction = nextInstruction = -1;
        if (output != null) output.clear(reason);
        sourceRoute = null;
    }

    private static void publish() throws Exception {
        if (!active || geometry == null || context == null) return;
        if (output == null) output = new RouteExport(context, "waze-5.25.0.1");
        if (!routePublished) {
            final Object line = geometry;
            final RouteData.Maneuver[] instructions = maneuvers;
            final boolean available = maneuversAvailable;
            output.route(routeId, () -> read(line, instructions, available));
            routePublished = true;
        }
        step();
    }

    private static void requestItems() {
        if (!active || geometry == null || queryPending || retryTask != null || manager == null) return;
        int attempt = recovery.beginAttempt();
        if (attempt == 0) return;
        final long token = generation;
        final long request = ++querySerial;
        try {
            ClassLoader loader = manager.getClass().getClassLoader();
            Class<?> callbackType = Class.forName("h.g.a.l", false, loader);
            final Object unit = Class.forName("h.ab", false, loader).getField("a").get(null);
            Object callback = Proxy.newProxyInstance(loader, new Class<?>[] {callbackType},
                    (proxy, method, args) -> {
                        if ("invoke".equals(method.getName())) {
                            Object result = args == null || args.length == 0 ? null : args[0];
                            MAIN.post(() -> acceptItems(token, request, result));
                            return unit;
                        }
                        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                        if ("equals".equals(method.getName())) return proxy == args[0];
                        return "BYD route items callback";
                    });
            queryPending = true;
            // The public wrapper schedules getNavigationItemsNTV on Waze's native task thread.
            manager.getClass().getMethod("getNavigationItems", callbackType).invoke(manager, callback);
            queryTimeout = () -> expireItems(token, request);
            MAIN.postDelayed(queryTimeout, 15_000L);
        } catch (Exception e) {
            queryPending = false;
            failed("items", e);
            finishItemsAttempt(token, true, "query_failure", maneuvers.length,
                    maneuvers.length - WazeManeuverRecovery.missingCoordinateCount(maneuvers));
        }
    }

    private static synchronized void acceptItems(long token, long request, Object result) {
        if (!queryPending || request != querySerial) return;
        queryPending = false;
        if (queryTimeout != null) MAIN.removeCallbacks(queryTimeout);
        queryTimeout = null;
        try {
            if (token != generation || !active) {
                Log.i("BYD_ROUTE_EXPORT", "waze-5.25.0.1|stale_items_discarded");
                requestItems();
                return;
            }
            if (result == null) {
                finishItemsAttempt(token, true, "empty_response", maneuvers.length,
                        maneuvers.length - WazeManeuverRecovery.missingCoordinateCount(maneuvers));
                return;
            }
            RouteData.Maneuver[] received = readManeuvers(result);
            Object source = sourceRoute;
            if (source == null || !geometry.equals(RouteExport.call(source, "getGeometry"))
                    || !routeId.equals(RouteExport.call(source, "getRouteUUID")))
                throw new IllegalArgumentException("NavigationItems has no matching full source route");
            List<?> intervals = (List<?>) RouteExport.call(source, "getSegmentsList");
            int[] lengths = new int[intervals.size()];
            String[] instructions = new String[intervals.size()];
            for (int i = 0; i < intervals.size(); i++) {
                Object interval = intervals.get(i);
                lengths[i] = Boolean.TRUE.equals(RouteExport.call(interval, "hasLengthMeters"))
                        ? (int) number(interval, "getLengthMeters") : -1;
                instructions[i] = String.valueOf(RouteExport.call(
                        RouteExport.call(interval, "getInstruction"), "getInstructionCase"));
            }
            int nativeCount = received.length;
            boolean incomplete = false;
            try {
                received = WazeManeuverRecovery.complete(read(geometry, received, true).points,
                        lengths, instructions, received);
            } catch (IllegalArgumentException error) {
                // Preserve useful HUD anchors when native instruction coverage is incomplete.
                incomplete = true;
                failed("instruction_coverage", error);
            }
            Log.i("BYD_ROUTE_EXPORT", "waze-5.25.0.1|instruction_coverage|nativeItems=" + nativeCount
                    + "|exportedItems=" + received.length + "|complete=" + !incomplete + "|generation=" + token);
            int missing = WazeManeuverRecovery.missingCoordinateCount(received);
            int available = received.length - missing;
            RouteData.Maneuver[] accepted = incomplete && maneuversComplete ? maneuvers
                    : WazeManeuverRecovery.preserveUsefulResponse(maneuvers, received);
            if (accepted == received) {
                maneuversComplete = !incomplete;
            }
            boolean changed = !maneuversAvailable || !sameManeuvers(maneuvers, accepted);
            maneuvers = accepted;
            maneuversAvailable = true;
            if (changed) {
                routePublished = false;
                publish();
            }
            boolean conflict = !lastStepRefreshKey.isEmpty() && !currentStepMatchesItems();
            finishItemsAttempt(token, conflict || incomplete || WazeManeuverRecovery.needsRetry(received),
                    conflict ? "guidance_conflict" : received.length == 0 ? "empty_list" : "response",
                    received.length, available);
        } catch (Exception e) {
            failed("items", e);
            finishItemsAttempt(token, true, "response_failure", maneuvers.length,
                    maneuvers.length - WazeManeuverRecovery.missingCoordinateCount(maneuvers));
        }
    }

    private static synchronized void expireItems(long token, long request) {
        if (!queryPending || request != querySerial) return;
        queryPending = false;
        queryTimeout = null;
        try {
            if (generation != token || !active) {
                requestItems();
                return;
            }
            finishItemsAttempt(token, true, "query_timeout", maneuvers.length,
                    maneuvers.length - WazeManeuverRecovery.missingCoordinateCount(maneuvers));
        } catch (Exception e) { failed("items", e); }
    }

    private static void finishItemsAttempt(long token, boolean retryNeeded, String reason,
            int itemCount, int availableCoordinateCount) {
        if (token != generation || !active) return;
        if (refreshItemsAfterQuery) {
            refreshItemsAfterQuery = false;
            if (!currentStepMatchesItems()) {
                resetRecovery();
                requestItems();
                return;
            }
        }
        long now = SystemClock.uptimeMillis();
        recovery.finishAttempt(now, retryNeeded);
        int attempt = recovery.attempts();
        int missingCoordinateCount = Math.max(0, itemCount - availableCoordinateCount);
        Log.i("BYD_ROUTE_EXPORT", "waze-5.25.0.1|items_" + reason
                + "|attempt=" + attempt + "|retryCount=" + Math.max(0, attempt - 1)
                + "|items=" + itemCount
                + "|coordinateAvailable=" + availableCoordinateCount
                + "|coordinateMissing=" + missingCoordinateCount);
        cancelRetryTask();
        long delay = recovery.retryDelayMs(now);
        if (delay < 0 || token != generation || !active) return;
        retryTask = () -> {
            synchronized (WazeRouteExport.class) {
                if (token != generation || !active) return;
                retryTask = null;
                requestItems();
            }
        };
        MAIN.postDelayed(retryTask, delay);
    }

    private static void resetRecovery() {
        cancelRetryTask();
        recovery.reset();
    }

    private static void cancelRetryTask() {
        if (retryTask != null) MAIN.removeCallbacks(retryTask);
        retryTask = null;
    }

    private static RouteData read(Object geometry, RouteData.Maneuver[] maneuvers,
            boolean maneuversAvailable) throws Exception {
        List<?> positions = (List<?>) RouteExport.call(geometry, "getPositionList");
        double[] points = new double[Math.multiplyExact(positions.size(), 2)];
        for (int i = 0; i < positions.size(); i++) {
            Object point = positions.get(i);
            points[i * 2] = number(point, "getLatitude") / 1_000_000.0;
            points[i * 2 + 1] = number(point, "getLongitude") / 1_000_000.0;
        }
        return new RouteData(points, maneuvers, maneuversAvailable);
    }

    private static RouteData.Maneuver[] readManeuvers(Object items) throws Exception {
        List<?> list = (List<?>) RouteExport.call(items, "getNavigationItemList");
        RouteData.Maneuver[] maneuvers = new RouteData.Maneuver[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            RouteData.Maneuver m = new RouteData.Maneuver();
            m.ordinal = i;
            m.latitude = number(item, "getLat") / 1_000_000.0;
            m.longitude = number(item, "getLon") / 1_000_000.0;
            m.instructionSegmentIndex = (int) number(item, "getInstructionSegmentIdx");
            m.navigationSegmentIndex = (int) number(item, "getNavSegmentIdx");
            m.type = String.valueOf((int) number(item, "getInstructionValue"));
            m.id = m.instructionSegmentIndex + ":" + m.navigationSegmentIndex;
            m.sourceRotation = (int) number(item, "getRotation");
            maneuvers[i] = m;
        }
        return maneuvers;
    }

    private static boolean sameManeuvers(RouteData.Maneuver[] left,
            RouteData.Maneuver[] right) {
        if (left.length != right.length) return false;
        for (int i = 0; i < left.length; i++) {
            RouteData.Maneuver a = left[i];
            RouteData.Maneuver b = right[i];
            if (a.ordinal != b.ordinal || Double.compare(a.latitude, b.latitude) != 0
                    || Double.compare(a.longitude, b.longitude) != 0
                    || a.vertexIndex != b.vertexIndex
                    || a.instructionSegmentIndex != b.instructionSegmentIndex
                    || a.navigationSegmentIndex != b.navigationSegmentIndex
                    || !Objects.equals(a.id, b.id) || !Objects.equals(a.type, b.type)
                    || !Objects.equals(a.turnSide, b.turnSide)
                    || Double.compare(a.incomingBearing, b.incomingBearing) != 0
                    || Double.compare(a.outgoingBearing, b.outgoingBearing) != 0
                    || a.sourceRotation != b.sourceRotation
                    || a.syntheticPolyline != b.syntheticPolyline) return false;
        }
        return true;
    }

    private static double number(Object value, String getter) throws Exception {
        return ((Number) RouteExport.call(value, getter)).doubleValue();
    }

    private static void failed(String stage, Exception e) {
        if (!failedStages.add(stage)) return;
        Log.w("BYD_ROUTE_EXPORT", "waze-5.25.0.1|source_failed|stage=" + stage
                + "|type=" + e.getClass().getSimpleName(), e);
    }

    /** Opt-in diagnostics. All classes stay under the existing Waze payload root. */
    public static final class CameraDiagnostics {
        public static final String ACTION = "com.bydhud.app.action.WAZE_CAMERA_DIAGNOSTICS_V1";
        private static final String TAG = "BYD_WAZE_CAMERA";
        private static final long GENERATION = SystemClock.elapsedRealtime();
        private static final int MAX_CAMERA_IDS = 64;
        private static final java.util.LinkedHashMap<String, Camera> CAMERAS =
                new java.util.LinkedHashMap<>(16, 0.75f, true);
        private static final java.util.LinkedHashSet<String> OTHER_ALERTS = new java.util.LinkedHashSet<>();
        private static final java.util.ArrayDeque<EarlyAlert> EARLY = new java.util.ArrayDeque<>();
        private static int overflow;
        private static int unclassified;
        private static long sequence;
        private static boolean flushScheduled;
        private static boolean errorLogged;

        private CameraDiagnostics() { }

        static synchronized void repository(Object update) {
            if (context == null || update == null) return;
            try {
                for (Object descriptor : (List<?>) RouteExport.call(update, "getDescriptorsList")) {
                    if (!present(descriptor, "hasAlertId") || !present(descriptor, "hasInfo")) continue;
                    Object info = RouteExport.call(descriptor, "getInfo");
                    String id = id(RouteExport.call(descriptor, "getAlertId"));
                    if (id.isEmpty()) continue;
                    if (number(info, "getTypeValue") != 10) {
                        CAMERAS.remove(id);
                        if (OTHER_ALERTS.add(id) && OTHER_ALERTS.size() > MAX_CAMERA_IDS) {
                            OTHER_ALERTS.remove(OTHER_ALERTS.iterator().next());
                        }
                        EARLY.removeIf(alert -> alert.id.equals(id));
                        continue;
                    }
                    OTHER_ALERTS.remove(id);
                    Object result = present(info, "hasValidationResult")
                            ? RouteExport.call(info, "getValidationResult") : null;
                    Camera camera = CAMERAS.get(id);
                    if (camera == null) {
                        if (CAMERAS.size() >= MAX_CAMERA_IDS) {
                            String oldest = CAMERAS.keySet().iterator().next();
                            if (CAMERAS.remove(oldest).pending != null) overflow++;
                        }
                        camera = new Camera();
                        CAMERAS.put(id, camera);
                    }
                    java.util.Iterator<EarlyAlert> early = EARLY.iterator();
                    while (early.hasNext()) {
                        EarlyAlert alert = early.next();
                        if (!alert.id.equals(id)) continue;
                        send(alert.event, id, true, alert.data);
                        early.remove();
                    }
                    camera.pending = new Bundle();
                    camera.pending.putBoolean("validity_present", result != null);
                    if (result != null) {
                        camera.pending.putBoolean("valid", present(result, "getIsValid"));
                        if (present(result, "hasDistanceMeters")) {
                            camera.pending.putInt("distance_m", (int) number(result, "getDistanceMeters"));
                        }
                        if (present(result, "hasTimeToAlertSec")) {
                            camera.pending.putInt("time_s", (int) number(result, "getTimeToAlertSec"));
                        }
                    }
                    camera.pending.putLong("source_elapsed_ms", SystemClock.elapsedRealtime());
                    camera.pending.putString("route_state", cameraRouteState);
                    camera.pending.putString("id_source", "repository");
                    camera.updates++;
                }
                if (CAMERAS.values().stream().anyMatch(camera -> camera.pending != null)) scheduleFlush();
            } catch (Exception error) {
                logError("repository", error);
            }
        }

        static synchronized void lifecycle(String event, Object value) {
            if (context == null || value == null) return;
            try {
                String id = id(value);
                if (id.isEmpty() || OTHER_ALERTS.contains(id)) return;
                Camera camera = CAMERAS.get(id);
                Bundle data = new Bundle();
                data.putLong("source_elapsed_ms", SystemClock.elapsedRealtime());
                data.putString("route_state", cameraRouteState);
                data.putString("id_source", "native");
                if (camera != null) send(event, id, true, data);
                else {
                    if (EARLY.size() == MAX_CAMERA_IDS) {
                        EARLY.removeFirst();
                        unclassified++;
                    }
                    EARLY.addLast(new EarlyAlert(id, event, data));
                    scheduleFlush();
                }
            } catch (Exception error) {
                logError(event, error);
            }
        }

        private static synchronized void flushRepository() {
            flushScheduled = false;
            CAMERAS.forEach(CameraDiagnostics::flush);
            long now = SystemClock.elapsedRealtime();
            while (!EARLY.isEmpty()
                    && now - EARLY.getFirst().data.getLong("source_elapsed_ms") >= 3_000L) {
                EARLY.removeFirst();
                unclassified++;
            }
            if (unclassified > 0 || overflow > 0) {
                Bundle coverage = new Bundle();
                coverage.putLong("source_elapsed_ms", now);
                coverage.putString("route_state", "unknown");
                coverage.putInt("unclassified_lifecycle", unclassified);
                coverage.putInt("coalescing_overflow", overflow);
                send("coverage", "", false, coverage);
                unclassified = 0;
                overflow = 0;
            }
            if (!EARLY.isEmpty()) scheduleFlush();
        }

        private static void scheduleFlush() {
            if (!flushScheduled) {
                flushScheduled = MAIN.postDelayed(CameraDiagnostics::flushRepository, 1_000L);
            }
        }

        private static void flush(String id, Camera camera) {
            if (camera.pending == null) return;
            camera.pending.putInt("coalesced", camera.updates - 1);
            send("repository", id, true, camera.pending);
            camera.pending = null;
            camera.updates = 0;
        }

        private static void send(String event, String id, boolean knownCamera, Bundle data) {
            Context app = context;
            if (app == null) return;
            try {
                android.app.PendingIntent identity = android.app.PendingIntent.getBroadcast(app, 0,
                        new android.content.Intent(ACTION + ".IDENTITY").setPackage(app.getPackageName()),
                        android.app.PendingIntent.FLAG_IMMUTABLE);
                data.putParcelable("identity", identity);
                data.putString("event", event);
                data.putString("camera_id", id);
                data.putString("type", knownCamera ? "camera" : "unknown");
                data.putLong("producer_generation", GENERATION);
                data.putLong("sequence", ++sequence);
                app.sendBroadcast(new android.content.Intent(ACTION)
                        .setPackage("com.bydhud.app").putExtras(data));
            } catch (RuntimeException error) {
                logError(event, error);
            }
        }

        private static boolean present(Object model, String getter) throws Exception {
            return Boolean.TRUE.equals(RouteExport.call(model, getter));
        }

        private static String id(Object model) throws Exception {
            boolean nativeId = "com.waze.l".equals(model.getClass().getName());
            String uuid = (String) RouteExport.call(model, nativeId ? "c" : "getUuid");
            String provider = (String) RouteExport.call(model, nativeId ? "a" : "getProviderId");
            String unique = (String) RouteExport.call(model, nativeId ? "b" : "getUniqueId");
            return CameraIdentity.canonical(uuid, provider, unique);
        }

        private static void logError(String stage, Exception error) {
            if (errorLogged) return;
            errorLogged = true;
            Log.e(TAG, "camera diagnostics failed at " + stage, error);
        }

        private static final class Camera {
            Bundle pending;
            int updates;
        }

        private static final class EarlyAlert {
            final String id;
            final String event;
            final Bundle data;

            EarlyAlert(String id, String event, Bundle data) {
                this.id = id;
                this.event = event;
                this.data = data;
            }
        }
    }

    public static final class CameraIdentity {
        private CameraIdentity() { }

        public static String canonical(String uuid, String provider, String unique) {
            if (uuid != null && !uuid.isEmpty() && uuid.length() <= 160) return "uuid:" + uuid;
            if (provider == null || unique == null || unique.isEmpty()
                    || provider.length() + unique.length() > 150) return "";
            return "provider:" + provider.length() + ":" + provider + unique;
        }
    }

}
