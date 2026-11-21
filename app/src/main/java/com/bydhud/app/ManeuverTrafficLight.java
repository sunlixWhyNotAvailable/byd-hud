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

    static int digits(long value) {
        return value < 0 ? 255 : (int) Math.min(value, 255L);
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
