package com.bydhud.navexport;

public final class WazeManeuverRecovery {
    static final int MAX_ATTEMPTS = 3;
    private static final long NO_RETRY = -1L;
    private static final long FIRST_RETRY_MS = 2_000L;
    private static final long SECOND_RETRY_MS = 5_000L;
    private static final double SAME_VERTEX_METERS = 0.5;

    private int attempts;
    private long retryAtMs = NO_RETRY;

    void reset() {
        attempts = 0;
        retryAtMs = NO_RETRY;
    }

    int beginAttempt() {
        if (attempts >= MAX_ATTEMPTS) return 0;
        retryAtMs = NO_RETRY;
        return ++attempts;
    }

    void finishAttempt(long finishedAtMs, boolean retryNeeded) {
        if (!retryNeeded || attempts >= MAX_ATTEMPTS) {
            retryAtMs = NO_RETRY;
            return;
        }
        retryAtMs = finishedAtMs + (attempts == 1 ? FIRST_RETRY_MS : SECOND_RETRY_MS);
    }

    boolean retryDue(long nowMs) {
        return retryAtMs >= 0 && nowMs >= retryAtMs;
    }

    long retryDelayMs(long nowMs) {
        return retryAtMs < 0 ? NO_RETRY : Math.max(0L, retryAtMs - nowMs);
    }

    int attempts() {
        return attempts;
    }

    static int missingCoordinateCount(RouteData.Maneuver[] maneuvers) {
        int missing = 0;
        for (RouteData.Maneuver maneuver : maneuvers) {
            if (maneuver.latitude == 0.0 && maneuver.longitude == 0.0) missing++;
        }
        return missing;
    }

    static boolean needsRetry(RouteData.Maneuver[] maneuvers) {
        return maneuvers.length == 0 || missingCoordinateCount(maneuvers) != 0;
    }

    static RouteData.Maneuver[] preserveUsefulResponse(RouteData.Maneuver[] previous,
            RouteData.Maneuver[] received) {
        if (previous.length > 0 && received.length == 0) return previous;
        int previousAvailable = previous.length - missingCoordinateCount(previous);
        int receivedAvailable = received.length - missingCoordinateCount(received);
        if (previousAvailable > 0 && needsRetry(received)
                && receivedAvailable < previousAvailable) {
            return previous;
        }
        return received;
    }

    /** NavigationItems can omit the current instruction. Recover only a unique source vertex. */
    static RouteData.Maneuver[] complete(double[] points, int[] lengths, String[] instructions,
            RouteData.Maneuver[] received) {
        if (lengths.length != instructions.length || points.length < 4 || points.length % 2 != 0)
            throw new IllegalArgumentException("Incomplete Waze route intervals/geometry");
        double[] sourceEnds = new double[lengths.length], progress = new double[points.length / 2];
        for (int i = 0; i < lengths.length; i++) {
            if (lengths[i] < 0) throw new IllegalArgumentException("Missing Waze segment length: " + i);
            sourceEnds[i] = (i == 0 ? 0 : sourceEnds[i - 1]) + lengths[i];
        }
        for (int i = 1; i < progress.length; i++) progress[i] = progress[i - 1]
                + meters(points[2*i-2], points[2*i-1], points[2*i], points[2*i+1]);
        RouteData.Maneuver[] bySegment = new RouteData.Maneuver[lengths.length];
        double[] known = new double[lengths.length];
        java.util.Arrays.fill(known, Double.NaN);
        for (RouteData.Maneuver m : received) {
            int segment = m.instructionSegmentIndex;
            if (segment < 0 || segment >= lengths.length || bySegment[segment] != null
                    || !matchesInstruction(instructions[segment], Integer.parseInt(m.type)))
                throw new IllegalArgumentException("Waze item/route instruction mismatch: " + segment);
            bySegment[segment] = m;
            int vertex = -1;
            for (int p = 0; p < progress.length; p++) {
                if (meters(m.latitude, m.longitude, points[2*p], points[2*p+1]) > 1) continue;
                if (vertex >= 0 && progress[p] - progress[vertex] > SAME_VERTEX_METERS) { vertex = -1; break; }
                if (vertex < 0) vertex = p;
            }
            if (vertex >= 0) known[segment] = progress[vertex];
        }
        java.util.List<RouteData.Maneuver> result = new java.util.ArrayList<>();
        for (int i = 0; i < lengths.length; i++) {
            if (instructions[i].equals("INSTRUCTION_NOT_SET")) continue;
            RouteData.Maneuver m = bySegment[i];
            if (m == null) {
                int type = recoverableInstruction(instructions[i]);
                double offset = 0, gap = sourceEnds[i];
                double previous = Double.NEGATIVE_INFINITY, next = Double.POSITIVE_INFINITY;
                // Calibrate rounded segment lengths against the nearest actual NavigationItem.
                for (int j = 0; j < known.length; j++) if (Double.isFinite(known[j])) {
                    if (j < i) previous = Math.max(previous, known[j]);
                    if (j > i) next = Math.min(next, known[j]);
                    double candidateGap = Math.abs(sourceEnds[j] - sourceEnds[i]);
                    if (candidateGap < gap) { gap = candidateGap; offset = known[j] - sourceEnds[j]; }
                }
                double target = sourceEnds[i] + offset;
                int vertex = -1;
                for (int p = 0; p < progress.length; p++) {
                    // Rounded lengths can include a neighboring instruction's vertex in the search window.
                    if (progress[p] - previous <= SAME_VERTEX_METERS || next - progress[p] <= SAME_VERTEX_METERS) continue;
                    if (Math.abs(progress[p] - target) > 5) continue;
                    if (vertex >= 0 && progress[p] - progress[vertex] > SAME_VERTEX_METERS)
                        throw new IllegalArgumentException("Ambiguous Waze maneuver vertex: " + i);
                    if (vertex < 0) vertex = p;
                }
                if (vertex < 0) throw new IllegalArgumentException("No ordered Waze maneuver vertex within 5m: " + i);
                m = new RouteData.Maneuver();
                m.id = "segment:" + i;
                m.instructionSegmentIndex = i;
                m.type = String.valueOf(type);
                m.vertexIndex = vertex;
                m.latitude = points[2*vertex]; m.longitude = points[2*vertex+1];
            }
            result.add(m);
        }
        // Do not mutate NativeItems shared by an already queued route snapshot.
        return result.toArray(new RouteData.Maneuver[0]);
    }

    private static int recoverableInstruction(String instruction) {
        switch (instruction) {
            case "TURN_LEFT": return 1;
            case "TURN_RIGHT": return 2;
            case "KEEP_LEFT": return 3;
            case "KEEP_RIGHT": return 4;
            case "CONTINUE_STRAIGHT": return 5;
            case "ROUNDABOUT_ENTER": return 6;
            case "ROUNDABOUT_EXIT": return 7;
            case "ROUNDABOUT_LEFT": return 8;
            case "ROUNDABOUT_EXIT_LEFT": return 9;
            case "ROUNDABOUT_STRAIGHT": return 10;
            case "ROUNDABOUT_EXIT_STRAIGHT": return 11;
            case "ROUNDABOUT_RIGHT": return 12;
            case "ROUNDABOUT_EXIT_RIGHT": return 13;
            case "ROUNDABOUT_U": return 14;
            case "ROUNDABOUT_EXIT_U": return 15;
            case "APPROACHING_DESTINATION": return 16;
            case "EXIT_LEFT": return 17;
            case "EXIT_RIGHT": return 18;
            case "WAYPOINT_DELAY": return 19;
            case "U_TURN": return 20;
            default: throw new IllegalArgumentException("Missing Waze item needs additional instruction attributes: " + instruction);
        }
    }

    public static boolean matchesInstruction(String instruction, int type) {
        switch (instruction) {
            case "TURN_LEFT": return type == 1 || type == 22 || type == 23 || type == 27;
            case "TURN_RIGHT": return type == 2 || type == 24 || type == 25 || type == 28;
            case "KEEP_LEFT": return type == 3;
            case "KEEP_RIGHT": return type == 4;
            case "CONTINUE_STRAIGHT": return type == 5;
            case "ROUNDABOUT_ENTER": return type == 6;
            case "ROUNDABOUT_EXIT": return type == 7;
            case "ROUNDABOUT_LEFT": return type == 8;
            case "ROUNDABOUT_EXIT_LEFT": return type == 9;
            case "ROUNDABOUT_STRAIGHT": return type == 10;
            case "ROUNDABOUT_EXIT_STRAIGHT": return type == 11;
            case "ROUNDABOUT_RIGHT": return type == 12;
            case "ROUNDABOUT_EXIT_RIGHT": return type == 13;
            case "ROUNDABOUT_U": return type == 14;
            case "ROUNDABOUT_EXIT_U": return type == 15;
            case "APPROACHING_DESTINATION": return type == 16;
            case "EXIT_LEFT": return type == 17 || type == 29;
            case "EXIT_RIGHT": return type == 18 || type == 30;
            case "WAYPOINT_DELAY": return type == 19 || type == 31;
            case "U_TURN": return type == 20;
            default: return false;
        }
    }

    private static double meters(double a, double b, double c, double d) {
        double x = Math.sin(Math.toRadians(c-a)/2), y = Math.sin(Math.toRadians(d-b)/2);
        return 12_742_017.6 * Math.asin(Math.sqrt(Math.min(1,
                x*x + Math.cos(Math.toRadians(a))*Math.cos(Math.toRadians(c))*y*y)));
    }
}
