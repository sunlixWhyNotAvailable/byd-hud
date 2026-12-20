package com.bydhud.app;

/** An accepted native prompt, kept separate from the navigation frame sequence. */
final class GMapsIncidentState {
    static final long TTL_MS = 5_000L;
    static final class Event {
        final String kind, type, text;
        final long id, epoch, sequence, observedMs, metricMs, meters, seconds;
        final byte[] png;
        Event(String kind, long id, String type, String text, byte[] png, long epoch,
                long sequence, long observedMs, long metricMs, long meters, long seconds) {
            this.kind = kind; this.id = id; this.type = type; this.text = text;
            this.png = png == null ? new byte[0] : png.clone();
            this.epoch = epoch; this.sequence = sequence; this.observedMs = observedMs;
            this.metricMs = metricMs; this.meters = meters; this.seconds = seconds;
        }
    }
    private long epoch = -1, sequence = -1, id = -1, observedMs = -1, metricMs = -1;
    private long meters = -1;
    private String text = "";
    private byte[] png = new byte[0];

    void reset() {
        epoch = sequence = id = observedMs = metricMs = -1;
        meters = -1;
        text = "";
        png = new byte[0];
    }

    boolean accept(Event event, long now) {
        if (event == null || event.id < 0 || event.epoch < 0 || event.epoch < epoch || event.sequence <= 0
                || event.observedMs < 0 || event.observedMs > now
                || now - event.observedMs > TTL_MS
                || (event.epoch == epoch && event.sequence <= sequence)) return false;
        if (!("start".equals(event.kind) || "update".equals(event.kind)
                || "end".equals(event.kind))) return false;
        if (event.epoch != epoch) reset();
        epoch = event.epoch;
        sequence = event.sequence;
        if ("end".equals(event.kind)) {
            if (event.id == id) id = -1;
            return true;
        }
        if ("update".equals(event.kind) && event.id != id) return false;
        if (event.id != id) {
            metricMs = -1;
            meters = -1;
            png = new byte[0];
        }
        id = event.id;
        observedMs = event.observedMs;
        text = event.text == null ? "" : event.text;
        if (event.png.length > 0) png = event.png.clone();
        if (event.metricMs >= 0 && event.metricMs <= event.observedMs
                && event.metricMs >= metricMs) {
            metricMs = event.metricMs;
            meters = event.meters;
        }
        return true;
    }

    DirectTbtFrame.AlertOverlay overlay(long now) {
        if (id < 0 || observedMs > now || now - observedMs >= TTL_MS) {
            return DirectTbtFrame.AlertOverlay.inactive();
        }
        int distance = metricMs < 0 || metricMs > now || now - metricMs > TTL_MS
                || meters < 0 || meters > Integer.MAX_VALUE ? -1 : (int) meters;
        return DirectTbtFrame.AlertOverlay.active(id, distance, text, png);
    }

    long remainingMs(long now) { return id < 0 ? 0 : Math.max(0, observedMs + TTL_MS - now); }
}
