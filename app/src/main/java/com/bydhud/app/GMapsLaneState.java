package com.bydhud.app;

import java.util.Collections;
import java.util.Map;

/** The live lane list has a route revision but no step index of its own. */
final class GMapsLaneState {
    private long revision = -1;
    private int step = -1;
    private boolean staticAvailable, enabled, liveSeen;
    private Object staticLanes = Collections.emptyList();
    private Object liveLanes = Collections.emptyList();

    void reset() {
        revision = -1;
        step = -1;
        staticAvailable = enabled = liveSeen = false;
        staticLanes = liveLanes = Collections.emptyList();
    }

    Object route(Map<String, Object> frame) {
        long nextRevision = number(frame.get("routeRevision"));
        int nextStep = (int) number(frame.get("currentStepIndex"));
        if (nextRevision != revision || nextStep != step
                || !Boolean.TRUE.equals(frame.get("currentStepIndexPresent"))) {
            reset();
        }
        revision = nextRevision;
        step = nextStep;
        staticAvailable = frame.get("lanes") instanceof java.util.List;
        staticLanes = staticAvailable ? frame.get("lanes") : Collections.emptyList();
        enabled = Boolean.TRUE.equals(frame.get("laneGuidanceActive"));
        if (Boolean.TRUE.equals(frame.get("realTimeLaneStatePresent"))) {
            realtime(frame);
        }
        if (!liveSeen && !Boolean.FALSE.equals(frame.get("laneGuidanceActive"))) {
            return staticLanes; // Older producers may only carry the step lane list.
        }
        return effective();
    }

    Object realtime(Map<String, Object> frame) {
        if (revision < 0 || number(frame.get("realTimeLaneRevision")) != revision) return null;
        liveSeen = true;
        liveLanes = frame.get("realTimeLanes");
        return effective();
    }

    private Object effective() {
        return enabled && staticAvailable && liveLanes instanceof java.util.List
                ? liveLanes : Collections.emptyList();
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : -1L;
    }
}
