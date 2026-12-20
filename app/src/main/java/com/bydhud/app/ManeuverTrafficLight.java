package com.bydhud.app;

/** Live navigation metrics and the native field's numerical/color contract. */
final class ManeuverTrafficLight {
    static final int OFF = 0;
    static final int DISTANCE = 1;
    static final int TIME = 2;
    static final int RED = 1;
    static final int YELLOW = 2;
    static final int GREEN = 4;
    static final int ALL_COLORS = RED | YELLOW | GREEN;
    static final long MAX_AGE_MS = 5_000L;

    private ManeuverTrafficLight() {}

    static boolean unboundWazeStep(NavigatorRouteData.Header header,
            NavigatorRouteStore.CurrentStep step, long now) {
        return header != null && step != null && "waze-5.25.0.1".equals(header.navigator)
                && header.sameSnapshot(step.header) && "source_indices".equals(step.association)
                && step.stepElapsedMs <= now && step.currentSegmentIndex == -1
                && Integer.valueOf(5).equals(step.currentInstruction);
    }

    static String wazeStepIdentity(long session, NavigatorRouteData.Header header,
            NavigatorRouteStore.CurrentStep step, long now) {
        if (session < 0 || header == null || step == null
                || !"waze-5.25.0.1".equals(header.navigator) || header.routeRevision <= 0
                || !header.sameSnapshot(step.header) || !"source_indices".equals(step.association)
                || Boolean.FALSE.equals(step.available) || Boolean.FALSE.equals(step.onRoute)
                || step.stepElapsedMs > now) return "";
        // Waze emits indices only when changed; freshness belongs to the readings, not this key.
        int currentSegment = Math.max(-1, step.currentSegmentIndex);
        int nextSegment = Math.max(-1, step.nextSegmentIndex);
        int currentInstruction = step.currentInstruction == null ? -1 : Math.max(-1, step.currentInstruction);
        int nextInstruction = step.nextInstruction == null ? -1 : Math.max(-1, step.nextInstruction);
        if (!(currentSegment >= 0 && currentInstruction >= 0)
                && !(nextSegment >= 0 && nextInstruction >= 0)) return "";
        return session + ":" + header.producerEpoch + ":" + header.routeRevision
                + ":" + currentSegment + ":" + nextSegment + ":" + currentInstruction + ":" + nextInstruction;
    }

    static final class Settings {
        static final Settings DEFAULT = new Settings(OFF, DISTANCE, ALL_COLORS, false,
                50, 150, 50, 5, 15, 5);
        final int mode;
        final int lastUnit;
        final int mask;
        final boolean reversed;
        final int metersFirst, metersSecond, metersTwo;
        final int secondsFirst, secondsSecond, secondsTwo;

        Settings(int mode, int lastUnit, int mask, boolean reversed,
                int metersFirst, int metersSecond, int metersTwo,
                int secondsFirst, int secondsSecond, int secondsTwo) {
            this.mode = mode;
            this.lastUnit = lastUnit;
            this.mask = mask;
            this.reversed = reversed;
            this.metersFirst = metersFirst;
            this.metersSecond = metersSecond;
            this.metersTwo = metersTwo;
            this.secondsFirst = secondsFirst;
            this.secondsSecond = secondsSecond;
            this.secondsTwo = secondsTwo;
        }

        int color(long value, int unit) {
            boolean time = unit == TIME;
            return ManeuverTrafficLight.color(value, mask, reversed,
                    time ? secondsFirst : metersFirst,
                    time ? secondsSecond : metersSecond,
                    time ? secondsTwo : metersTwo);
        }

        String encode() {
            return mode + "," + lastUnit + "," + mask + "," + (reversed ? 1 : 0)
                    + "," + metersFirst + "," + metersSecond + "," + metersTwo
                    + "," + secondsFirst + "," + secondsSecond + "," + secondsTwo;
        }

        static Settings decode(String value) {
            if (value == null || value.length() > 64) return DEFAULT;
            String[] fields = value.split(",", -1);
            if (fields.length != 10) return DEFAULT;
            int[] n = new int[10];
            try {
                for (int i = 0; i < n.length; i++) n[i] = Integer.parseInt(fields[i]);
            } catch (NumberFormatException invalid) {
                return DEFAULT;
            }
            if (n[0] < OFF || n[0] > TIME || n[1] < DISTANCE || n[1] > TIME
                    || n[2] < 1 || n[2] > ALL_COLORS || n[3] < 0 || n[3] > 1
                    || n[4] >= n[5] || n[7] >= n[8]) return DEFAULT;
            for (int i = 4; i < n.length; i++) if (n[i] < 1 || n[i] > 255) return DEFAULT;
            return new Settings(n[0], n[1], n[2], n[3] == 1,
                    n[4], n[5], n[6], n[7], n[8], n[9]);
        }
    }

    static final class Reading {
        final int direction;
        final long meters;
        final long distanceAtMs;
        final long seconds;
        final long timeAtMs;

        Reading(int direction, long meters, long distanceAtMs, long seconds, long timeAtMs) {
            this.direction = direction;
            this.meters = meters;
            this.distanceAtMs = distanceAtMs;
            this.seconds = seconds;
            this.timeAtMs = timeAtMs;
        }

        long value(int unit, long now) {
            long time = unit == TIME ? timeAtMs : distanceAtMs;
            long value = unit == TIME ? seconds : meters;
            return time >= 0L && time <= now && now - time <= MAX_AGE_MS && value >= 0L
                    ? value : -1L;
        }
    }

    static final class WazeUpdate {
        final String step, route, indices;
        final Reading reading;

        WazeUpdate(String step, String route, String indices, Reading reading) {
            this.step = step; this.route = route; this.indices = indices; this.reading = reading;
        }
    }

    static String wazeManeuverIdentity(int type, int exit, String road, String cue) {
        if (type < 0) return "";
        String r = road == null ? "" : road;
        String c = cue == null ? "" : cue;
        return type + ":" + exit + ":" + r.length() + ":" + r + ":" + c;
    }

    /** Retains Trip time before whole-step coalescing, with ordered maneuver barriers. */
    static final class WazeMetrics {
        private long sequence = -1, barrier = -1, timeSequence = -1;
        private String step = "", route = "", indices = "";
        private Reading reading;

        boolean merge(long incomingSequence, WazeUpdate update) {
            if (update == null || update.reading == null || incomingSequence <= barrier) return false;
            Reading next = update.reading;
            boolean same = !update.step.isEmpty() && update.step.equals(step)
                    && (update.route.isEmpty() || route.isEmpty() || update.route.equals(route))
                    && (update.indices.isEmpty() || indices.isEmpty() || update.indices.equals(indices))
                    && reading != null && next.direction == reading.direction;
            if (incomingSequence > sequence) {
                if (!same) {
                    if (!step.isEmpty()) barrier = incomingSequence - 1;
                    timeSequence = -1;
                    reading = null;
                    route = "";
                    indices = "";
                }
                step = update.step;
                if (!update.route.isEmpty()) route = update.route;
                if (!update.indices.isEmpty()) indices = update.indices;
                long seconds = reading == null ? -1 : reading.seconds;
                long at = reading == null ? -1 : reading.timeAtMs;
                if (next.timeAtMs >= 0) {
                    seconds = next.seconds;
                    at = next.timeAtMs;
                    timeSequence = incomingSequence;
                }
                reading = new Reading(next.direction, next.meters, next.distanceAtMs, seconds, at);
                sequence = incomingSequence;
                return true;
            }
            if (!same) {
                barrier = Math.max(barrier, incomingSequence);
                if (reading != null && timeSequence <= incomingSequence && reading.timeAtMs >= 0) {
                    reading = new Reading(reading.direction, reading.meters, reading.distanceAtMs, -1, -1);
                    timeSequence = barrier;
                    return true;
                }
                return false;
            }
            if (next.timeAtMs < 0 || incomingSequence <= timeSequence) return false;
            reading = new Reading(reading.direction, reading.meters, reading.distanceAtMs,
                    next.seconds, next.timeAtMs);
            timeSequence = incomingSequence;
            return true;
        }

        Reading reading() { return reading; }
        long sequence() { return sequence; }

        boolean discardThrough(long through) {
            barrier = Math.max(barrier, through);
            if (timeSequence <= through && reading != null && reading.timeAtMs >= 0) {
                reading = new Reading(reading.direction, reading.meters, reading.distanceAtMs, -1, -1);
                timeSequence = -1;
                return true;
            }
            return false;
        }

        boolean restoreControl(long control, WazeUpdate update) {
            if (barrier != control) return false;
            barrier = control - 1;
            if (sequence == control && reading == null) sequence = control - 1;
            boolean changed = merge(control, update);
            barrier = Math.max(barrier, control);
            return changed;
        }

        void resetThrough(long through) {
            sequence = barrier = through;
            timeSequence = -1;
            step = route = indices = "";
            reading = null;
        }
    }

    static int direction(int intermediate, RoundaboutExit exit) {
        if (exit != null) {
            switch (exit.getDirection()) {
                case LEFT:
                    return HudCheckTrafficLight.DIRECTION_LEFT;
                case RIGHT:
                    return HudCheckTrafficLight.DIRECTION_RIGHT;
                default: break;
            }
        }
        switch (intermediate) {
            case 2: case 4: case 6: case 8: return HudCheckTrafficLight.DIRECTION_LEFT;
            case 3: case 5: case 7: case 19: return HudCheckTrafficLight.DIRECTION_RIGHT;
            default: return HudCheckTrafficLight.DIRECTION_STRAIGHT;
        }
    }

    static boolean displayable(long value) { return value >= 0 && value <= 255; }

    static int digits(long value) {
        if (!displayable(value)) throw new IllegalArgumentException("light value outside 0..255: " + value);
        return (int) value;
    }

    static int color(long value, int mask, boolean reversed, int first, int second, int two) {
        int count = Integer.bitCount(mask & ALL_COLORS);
        if (count == 0) return GREEN;
        int band = value < 0 ? count - 1
                : count == 1 ? 0
                : count == 2 ? (value < two ? 0 : 1)
                : value < first ? 0 : value < second ? 1 : 2;
        for (int step = 0; step < 3; step++) {
            int color = 1 << (reversed ? 2 - step : step);
            if ((mask & color) != 0 && band-- == 0) return color;
        }
        return GREEN;
    }

    static int nativeColor(int color) {
        if (color == RED) return HudCheckTrafficLight.STATE_RED;
        if (color == YELLOW) return HudCheckTrafficLight.STATE_YELLOW;
        return HudCheckTrafficLight.STATE_GREEN;
    }
}
