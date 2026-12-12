package com.bydhud.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** Authenticated camera observations, independent of route admission and Android services. */
final class CruiseTrafficLight {
    static final int[] SELECTORS = {
            1139867696, 1139863600, 1139867699,
            1139867702, 1139863608, 1139867705,
            1139867708, 1139863616, 1139867711
    };
    private static final int MAX_CAMERAS = 64;
    private final LinkedHashMap<String, Camera> cameras = new LinkedHashMap<>();
    private long generation = -1;
    private long sequence = -1;
    private long activationOrder;
    private long discardedThroughMs = -1;

    static final class Event {
        final String kind, id, routeState;
        final long generation, sequence, sourceMs;
        final boolean valid;
        final long meters, seconds;

        Event(String kind, String id, long generation, long sequence, long sourceMs,
                boolean valid, long meters, long seconds, String routeState) {
            this.routeState = routeState;
            this.kind = kind;
            this.id = id;
            this.generation = generation;
            this.sequence = sequence;
            this.sourceMs = sourceMs;
            this.valid = valid;
            this.meters = meters;
            this.seconds = seconds;
        }
    }

    static final class Frame {
        final int[] values;
        final List<String> ids;

        Frame(int[] values, List<String> ids) {
            this.values = values;
            this.ids = ids;
        }
    }

    private static final class Camera {
        final String id;
        long order;
        long lifecycleMs = -1;
        long endedMs = -1;
        long metricMs = -1;
        long meters = -1;
        long seconds = -1;
        boolean active;

        Camera(String id) { this.id = id; }

        long value(int unit, long now) {
            return new ManeuverTrafficLight.Reading(0, meters, metricMs, seconds, metricMs)
                    .value(unit, now);
        }
    }

    boolean accept(Event event) {
        if (event.generation < generation || event.sourceMs <= discardedThroughMs
                || event.sequence <= 0 || event.sourceMs < event.generation
                || (event.generation == generation && event.sequence <= sequence)) return false;
        if (event.generation != generation) {
            cameras.clear();
            generation = event.generation;
        }
        sequence = event.sequence;
        if ("active".equals(event.routeState)) {
            // A route notification can precede the local navigation lifecycle callback.
            discardedThroughMs = Math.max(discardedThroughMs, event.sourceMs);
            cameras.values().removeIf(c -> c.lifecycleMs <= discardedThroughMs && c.metricMs <= discardedThroughMs);
            for (Camera c : cameras.values()) {
                if (c.lifecycleMs <= discardedThroughMs) c.active = false;
                if (c.metricMs <= discardedThroughMs) c.meters = c.seconds = -1;
            }
            return true;
        }
        if ("coverage".equals(event.kind) || "sound".equals(event.kind)) return true;
        Camera camera = cameras.get(event.id);
        if (camera == null) {
            if (cameras.size() >= MAX_CAMERAS) {
                String inactive = null;
                for (Camera candidate : cameras.values()) {
                    if (!candidate.active) { inactive = candidate.id; break; }
                }
                if (inactive == null) return false;
                cameras.remove(inactive);
            }
            camera = new Camera(event.id);
            cameras.put(event.id, camera);
        }
        if ("end".equals(event.kind)) {
            camera.endedMs = Math.max(camera.endedMs, event.sourceMs);
            if (camera.metricMs <= camera.endedMs) camera.meters = camera.seconds = -1;
            if (camera.lifecycleMs <= camera.endedMs) camera.active = false;
        } else if (event.sourceMs <= camera.endedMs) {
            return false;
        } else if ("repository".equals(event.kind)) {
            if (event.sourceMs >= camera.metricMs) {
                camera.metricMs = event.sourceMs;
                camera.meters = event.valid ? event.meters : -1;
                camera.seconds = event.valid ? event.seconds : -1;
            }
        } else if (event.sourceMs >= camera.lifecycleMs) {
            camera.lifecycleMs = event.sourceMs;
            if ("start".equals(event.kind)) {
                if (!camera.active) camera.order = ++activationOrder;
                camera.active = true;
            }
        }
        return true;
    }

    boolean hasActive() {
        for (Camera camera : cameras.values()) if (camera.active) return true;
        return false;
    }

    void discardThrough(long now) {
        cameras.clear();
        discardedThroughMs = Math.max(discardedThroughMs, now);
    }

    Frame frame(ManeuverTrafficLight.Settings settings, long now) {
        int[] values = clearValues();
        List<String> ids = new ArrayList<>(3);
        if (settings.mode == ManeuverTrafficLight.OFF) return new Frame(values, ids);
        List<Camera> active = new ArrayList<>();
        for (Camera camera : cameras.values()) {
            if (camera.active && ManeuverTrafficLight.displayable(camera.value(settings.mode, now))) {
                active.add(camera);
            }
        }
        active.sort(Comparator.comparingLong((Camera camera) -> {
            long distance = camera.value(ManeuverTrafficLight.DISTANCE, now);
            return distance < 0 ? Long.MAX_VALUE : distance;
        }).thenComparingLong(camera -> camera.order));
        for (int slot = 0; slot < Math.min(3, active.size()); slot++) {
            Camera camera = active.get(slot);
            long value = camera.value(settings.mode, now);
            int color = settings.color(value, settings.mode);
            values[slot * 3] = color == ManeuverTrafficLight.RED ? 2
                    : color == ManeuverTrafficLight.YELLOW ? 4 : 3;
            values[slot * 3 + 1] = ManeuverTrafficLight.digits(value);
            values[slot * 3 + 2] = 1;
            ids.add(camera.id);
        }
        return new Frame(values, ids);
    }

    static int[] clearValues() { return new int[]{1, 0, 0, 1, 0, 0, 1, 0, 0}; }

    static boolean validValues(int[] values) {
        if (values == null || values.length != 9) return false;
        for (int slot = 0; slot < 3; slot++) {
            int offset = slot * 3;
            int state = values[offset], digits = values[offset + 1], copy = values[offset + 2];
            if (state < 1 || state > 4 || digits < 0 || digits > 255
                    || copy < 0 || copy > 1
                    || (state == 1 && (digits != 0 || copy != 0))
                    || (state != 1 && copy != 1)) return false;
        }
        return true;
    }

    static boolean isClear(int[] values) { return Arrays.equals(clearValues(), values); }
}
