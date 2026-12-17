package com.bydhud.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Builds complete 0x8001 road-info payloads without owning a transport. */
public final class DirectTbtPayload {
    private static final int NATIVE_BLANK_ID = 99;
    static final int SPEED_PLACEMENT_NONE = 0;
    static final int SPEED_PLACEMENT_MANEUVER = 1;
    static final int SPEED_PLACEMENT_LANES = 2;
    private static final Object OPTIONS_LOCK = new Object();
    private static Options cachedOptions;
    private static int cachedOptionsRevision = Integer.MIN_VALUE;
    private static byte[] cachedBlankS72Png;
    private static final HudExperimentalCompositor EXPERIMENTAL = new HudExperimentalCompositor();

    private DirectTbtPayload() {
    }

    static <T> RevisionedSnapshot<T> readStableSnapshot(
            IntSupplier revision, Supplier<T> values) {
        while (true) {
            int before = revision.getAsInt();
            T snapshot = values.get();
            if (before == revision.getAsInt()) {
                return new RevisionedSnapshot<>(before, snapshot);
            }
        }
    }

    static final class RevisionedSnapshot<T> {
        final int revision;
        final T values;

        RevisionedSnapshot(int revision, T values) {
            this.revision = revision;
            this.values = values;
        }
    }

    public static byte[] build(DirectTbtFrame frame, int counter, Options options) {
        return prepare(frame, options).build(counter);
    }

    public static Prepared prepare(DirectTbtFrame frame, Options options) {
        return prepare(frame, options, System.currentTimeMillis());
    }

    static Prepared prepare(DirectTbtFrame frame, Options options, long nowWallTimeMs) {
        return prepare(frame, options, true, EXPERIMENTAL, nowWallTimeMs);
    }

    static Prepared prepare(DirectTbtFrame frame, Options options, HudExperimentalCompositor compositor) {
        return prepare(frame, options, compositor, System.currentTimeMillis());
    }

    static Prepared prepare(DirectTbtFrame frame, Options options,
            HudExperimentalCompositor compositor, long nowWallTimeMs) {
        return prepare(frame, options, true, compositor, nowWallTimeMs);
    }

    /** Source-side diagnostics must never allocate/rasterize output PNGs. */
    static Prepared describe(DirectTbtFrame frame, Options options) {
        return describe(frame, options, System.currentTimeMillis());
    }

    static Prepared describe(DirectTbtFrame frame, Options options, long nowWallTimeMs) {
        return prepare(frame, options, false, null, nowWallTimeMs);
    }

    static String etaCacheKey(DirectTbtFrame frame, Options options, long nowWallTimeMs) {
        DirectTbtFrame safeFrame = frame == null ? DirectTbtFrame.empty() : frame;
        Options safeOptions = options == null ? Options.ALL : options;
        if (safeOptions.etaOutputMode == HudPrefs.ETA_OUTPUT_NATIVE) {
            NativeEtaData data = NativeEtaData.from(safeFrame, safeOptions, nowWallTimeMs);
            NativeEtaFormatter.Formatted formatted = nativeEta(data, safeOptions, nowWallTimeMs);
            return data.remainingMeters + ":" + data.remainingSeconds + ":"
                    + formatted.arrivalClock + ":" + formatted.arrivalQualifier;
        }
        HudEtaText metrics = HudEtaText.from(safeFrame, safeOptions, nowWallTimeMs);
        return etaVisible(safeFrame, safeOptions) ? metrics.cacheKey() : "";
    }

    private static Prepared prepare(DirectTbtFrame frame, Options options, boolean render,
            HudExperimentalCompositor compositor, long nowWallTimeMs) {
        return prepare(frame, options, render, compositor, nowWallTimeMs, false, true, true);
    }

    /** Diagnostic channel selection leaves the remaining RoadInfo fields unchanged. */
    static Prepared prepareDiagnostic(DirectTbtFrame frame, Options options,
            boolean maneuverBitmap, boolean nativeManeuver) {
        return prepare(frame, options, true, EXPERIMENTAL, System.currentTimeMillis(),
                true, maneuverBitmap, nativeManeuver);
    }

    /** HUD Check-only wire candidates; normal live serializers keep their production fields. */
    static Prepared prepareHudCheck(DirectTbtFrame frame, Options options,
            HudCheckState.Format format, int roadInfoCode, List<Integer> laneCodes,
            boolean maneuverBitmap, boolean nativeManeuver) {
        if (format == null) throw new IllegalArgumentException("HUD Check format is missing");
        if (roadInfoCode < 0) throw new IllegalArgumentException("HUD Check RoadInfo code is invalid");
        List<Integer> codes = laneCodes == null ? Collections.emptyList() : laneCodes;
        for (Integer code : codes) {
            if (code == null || code < 0) {
                throw new IllegalArgumentException("HUD Check lane code is invalid");
            }
        }
        return prepare(frame, options, true, EXPERIMENTAL, System.currentTimeMillis(),
                true, maneuverBitmap, nativeManeuver, format, roadInfoCode, codes);
    }

    /** Live Direct output may consume the current optional vehicle/route geometry. */
    static Prepared prepareLive(DirectTbtFrame frame, Options options,
            long nowWallTimeMs, long nowElapsedMs, HudSpatialGeometry.Result spatial,
            boolean resetSpatial) {
        return prepare(frame, options, true, EXPERIMENTAL, nowWallTimeMs,
                false, true, true, null, -1, Collections.emptyList(),
                spatial, nowElapsedMs, resetSpatial);
    }

    private static Prepared prepare(DirectTbtFrame frame, Options options, boolean render,
            HudExperimentalCompositor compositor, long nowWallTimeMs,
            boolean diagnostic, boolean maneuverBitmap, boolean nativeManeuverEnabled) {
        return prepare(frame, options, render, compositor, nowWallTimeMs, diagnostic,
                maneuverBitmap, nativeManeuverEnabled, null, -1, Collections.emptyList());
    }

    private static Prepared prepare(DirectTbtFrame frame, Options options, boolean render,
            HudExperimentalCompositor compositor, long nowWallTimeMs,
            boolean diagnostic, boolean maneuverBitmap, boolean nativeManeuverEnabled,
            HudCheckState.Format hudCheckFormat, int hudCheckRoadInfoCode,
            List<Integer> hudCheckLaneCodes) {
        return prepare(frame, options, render, compositor, nowWallTimeMs, diagnostic,
                maneuverBitmap, nativeManeuverEnabled, hudCheckFormat,
                hudCheckRoadInfoCode, hudCheckLaneCodes, null, 0L, false);
    }

    private static Prepared prepare(DirectTbtFrame frame, Options options, boolean render,
            HudExperimentalCompositor compositor, long nowWallTimeMs,
            boolean diagnostic, boolean maneuverBitmap, boolean nativeManeuverEnabled,
            HudCheckState.Format hudCheckFormat, int hudCheckRoadInfoCode,
            List<Integer> hudCheckLaneCodes, HudSpatialGeometry.Result spatial,
            long nowElapsedMs, boolean resetSpatial) {
        DirectTbtFrame safeFrame = frame == null ? DirectTbtFrame.empty() : frame;
        Options safeOptions = options == null ? Options.ALL : options;
        DirectTbtFrame.AlertOverlay separateWarning = safeOptions.presentation.separateWarning()
                ? safeFrame.getAlertOverlay() : DirectTbtFrame.AlertOverlay.inactive();
        Guidance guidance = new Guidance(safeFrame, safeOptions, nowWallTimeMs);
        DirectTbtFrame.AlertOverlay alert = guidance.alert;

        List<DirectTbtFrame.Lane> lanes = safeOptions.lanes
                ? safeFrame.getLanes() : Collections.emptyList();
        byte[] lanePng = safeOptions.lanes ? safeFrame.getLanePng() : new byte[0];
        byte[] navManeuverPng = safeFrame.getManeuverPng();
        boolean blankLaneManeuver = !diagnostic && !alert.isActive()
                && (lanePng.length > 0 || !lanes.isEmpty())
                && navManeuverPng.length == 0;
        boolean destinationManeuver = !alert.isActive()
                && safeFrame.getAmapManeuver() == 15;
        boolean roundaboutManeuver = safeFrame.getAmapManeuver() == 22
                || safeFrame.getAmapManeuver() == 25;
        boolean blankDestinationManeuver = destinationManeuver
                && navManeuverPng.length == 0;

        byte[] maneuverPng = alert.isActive()
                ? alert.getManeuverPng()
                : (blankLaneManeuver || blankDestinationManeuver
                ? safeOptions.blankS72Png.clone() : navManeuverPng);
        int nativeManeuver = alert.isActive()
                ? NATIVE_BLANK_ID
                : ((blankLaneManeuver && !roundaboutManeuver) || destinationManeuver
                ? NATIVE_BLANK_ID : safeFrame.getBydManeuver());
        if (hudCheckFormat != null) nativeManeuver = hudCheckRoadInfoCode;
        int distanceMeters = guidance.distanceMeters;
        String displayText = guidance.displayText;
        HudEtaText metrics = guidance.metrics;
        boolean hasStreetEta = guidance.hasStreetEta;

        if (!safeOptions.png || (diagnostic && !maneuverBitmap)) maneuverPng = new byte[0];
        if (!safeOptions.nativeManeuver) nativeManeuver = 0;
        int speedPlacement = speedPlacement(safeFrame, safeOptions);
        boolean maneuverSpeedApplied = false;
        if (render && speedPlacement != SPEED_PLACEMENT_NONE) {
            int speedLimit = safeFrame.getSpeedLimit().getDisplayValue();
            if (safeOptions.speedLimitMode == HudPrefs.SPEED_LIMIT_COMPOSITE) {
                boolean occupied = speedPlacement == SPEED_PLACEMENT_MANEUVER
                        ? maneuverFieldOccupied(safeFrame, safeOptions)
                        : laneFieldOccupied(safeFrame, safeOptions);
                if (occupied) {
                    byte[] composite = SpeedLimitPng.composite(
                            speedLimit,
                            speedPlacement == SPEED_PLACEMENT_MANEUVER
                                    ? maneuverPng : lanePng,
                            speedPlacement == SPEED_PLACEMENT_MANEUVER
                                    ? safeOptions.speedLimitManeuverOverlaySize
                                    : safeOptions.speedLimitLaneOverlaySize,
                            speedPlacement == SPEED_PLACEMENT_LANES);
                    if (composite != null) {
                        if (speedPlacement == SPEED_PLACEMENT_MANEUVER) {
                            maneuverPng = composite;
                            maneuverSpeedApplied = true;
                        } else {
                            lanePng = composite;
                        }
                    }
                } else {
                    byte[] speedPng = SpeedLimitPng.get(
                            speedLimit, SpeedLimitPng.STANDALONE_SIZE_PX);
                    if (speedPlacement == SPEED_PLACEMENT_MANEUVER) {
                        maneuverPng = speedPng;
                        maneuverSpeedApplied = speedPng.length > 0;
                    } else {
                        lanePng = speedPng;
                    }
                }
            } else {
                byte[] speedPng = SpeedLimitPng.get(speedLimit);
                if (speedPlacement == SPEED_PLACEMENT_MANEUVER) {
                    if (speedPng.length > 0) {
                        maneuverPng = speedPng;
                        maneuverSpeedApplied = true;
                    }
                } else if (speedPlacement == SPEED_PLACEMENT_LANES
                        && speedPng.length > 0) {
                    lanes = Collections.emptyList();
                    lanePng = speedPng;
                }
            }
        }
        String maneuverMode = maneuverSpeedApplied ? "speed_limit"
                : !safeOptions.png || (diagnostic && !maneuverBitmap) ? "disabled"
                : alert.isActive() ? "alert"
                : blankLaneManeuver || blankDestinationManeuver ? "blank_s72"
                : navManeuverPng.length > 0 ? "current" : "empty";
        HudManeuverGeometry.Selection geometry = HudManeuverGeometry.select(
                safeFrame, safeOptions.nativeManeuver, alert.isActive());
        if (blankLaneManeuver && safeOptions.nativeManeuver && !roundaboutManeuver) {
            geometry = HudManeuverGeometry.LANE_ONLY;
        }
        if (spatial != null) {
            geometry = HudManeuverGeometry.withSpatialResult(
                    geometry, spatial, nowElapsedMs, resetSpatial);
        }
        String geometryDiagnostics = spatial == null
                ? "maneuverType=" + safeFrame.getRawManeuverType()
                        + " " + safeFrame.getRoundaboutExit().diagnostics() + " " + geometry.diagnostics()
                : spatialGeometryDiagnostics(geometry, spatial);

        if (!render) {
            return new Prepared(new byte[0], maneuverMode, nativeManeuver,
                    distanceMeters, displayText, lanes.size(), 0, null,
                    -1, -1, hasStreetEta, metrics.diagnostics, geometry, geometryDiagnostics);
        }

        // Only the compositor consumes these independent regions. Instrument/AMap
        // still receive the immutable semantic frame, never this combined artwork.
        boolean calibrationMap = safeOptions.mapCalibration
                && safeOptions.mapSettings.mode == HudMapSettings.EXPERIMENTAL;
        boolean compositeLaneGeometry = safeOptions.mapSettings.mode == HudMapSettings.EXPERIMENTAL
                && lanePng.length > 0;
        boolean liveMap = safeOptions.mapSettings.mode == HudMapSettings.EXPERIMENTAL
                && !safeOptions.mapCalibration && safeOptions.mapPng.length > 0;
        boolean separateEtaEnabled = safeOptions.etaOutputMode == HudPrefs.ETA_OUTPUT_ALTERNATIVE
                && safeOptions.presentation.separateEta();
        boolean compositePrimary = separateEtaEnabled
                || safeOptions.presentation.separateWarning() || calibrationMap || liveMap;
        if (compositePrimary || compositeLaneGeometry) {
            HudEtaText separateEta = separateEtaEnabled ? metrics : HudEtaText.EMPTY;
            Presentation style = safeOptions.presentation;
            HudExperimentalCompositor.Result composed = compositor.compose(new HudExperimentalCompositor.Inputs(
                    separateEta.arrival, separateEta.compactDuration, separateEta.remainingDistance,
                    compositePrimary ? maneuverPng : new byte[0], lanePng,
                    separateWarning.getManeuverPng(),
                    separateWarning.isActive() && separateWarning.isDistanceKnown()
                            ? HudEtaText.distance(separateWarning.getDistanceMeters(), style.ukrainian) : "",
                    new HudExperimentalCompositor.Colors(style.arrivalColor, style.durationColor,
                            style.remainingColor, style.warningColor),
                    safeOptions.mapSettings, safeOptions.mapCalibration, safeOptions.mapPng));
            byte[] upper = composed.f8Png();
            byte[] lower = composed.f7Png();
            if (compositePrimary) maneuverPng = upper == null ? maneuverPng : upper;
            lanePng = lower == null ? lanePng : lower;
        }

        NativeEtaData nativeMetrics = NativeEtaData.from(safeFrame, safeOptions, nowWallTimeMs);
        NativeEtaFormatter.Formatted nativeFormatted = nativeEta(nativeMetrics, safeOptions, nowWallTimeMs);
        ByteArrayOutputStream fields = new ByteArrayOutputStream();
        if (hudCheckFormat == HudCheckState.Format.D) {
            // D fixes RoadInfo f2=2, so Prepared.build must not prepend another counter.
            writeVarintField(fields, 3, 12_345);
            writeVarintField(fields, 4, 1_200);
            writeVarintField(fields, 9, Math.max(0, distanceMeters));
            int displayTextStart = fields.size();
            writeStringField(fields, 10, displayText);
            int displayTextEnd = fields.size();
            writeVarintField(fields, 11, 60);
            writeVarintField(fields, 16, 2);
            writeStringField(fields, 26, "12 км");
            writeStringField(fields, 27, "20 мин");
            writeVarintField(fields, 28, hudCheckRoadInfoCode);
            return new Prepared(fields.toByteArray(), "native", hudCheckRoadInfoCode,
                    distanceMeters, displayText, 0, 0, new byte[0],
                    displayTextStart, displayTextEnd, hasStreetEta,
                    "HUD_CHECK format=D", HudManeuverGeometry.CLEAR,
                    "maneuverType=" + safeFrame.getRawManeuverType() + " "
                            + safeFrame.getRoundaboutExit().diagnostics()
                            + " geometry=omitted format=D", 2);
        }
        if (nativeMetrics.remainingMeters >= 0L && nativeMetrics.remainingMeters <= Integer.MAX_VALUE) {
            writeVarintField(fields, 3, nativeMetrics.remainingMeters);
        }
        if (nativeMetrics.remainingSeconds >= 0L && nativeMetrics.remainingSeconds <= Integer.MAX_VALUE) {
            writeVarintField(fields, 4, nativeMetrics.remainingSeconds);
        }
        if (!lanes.isEmpty()) writeVarintField(fields, 5, lanes.size());
        writeVarintField(fields, 6, lanePng.length > 0 || !lanes.isEmpty() ? 6 : 1);
        if (hudCheckFormat == HudCheckState.Format.C) {
            writePackedVarintsField(fields, 7, hudCheckLaneCodes);
        } else if (hudCheckFormat == null || hudCheckFormat == HudCheckState.Format.NO_PNG) {
            writeBytesField(fields, 7, lanePng);
        }
        if (hudCheckFormat == HudCheckState.Format.B || hudCheckFormat == HudCheckState.Format.C) {
            writePackedVarintField(fields, 8, hudCheckRoadInfoCode);
        } else if (hudCheckFormat == null && (!diagnostic || maneuverPng.length > 0)) {
            // Map/ETA/warning composition may still own f8 without a maneuver bitmap.
            writeBytesField(fields, 8, maneuverPng);
        } else if (hudCheckFormat == HudCheckState.Format.NO_PNG && maneuverPng.length > 0) {
            writeBytesField(fields, 8, maneuverPng);
        }
        writeVarintField(fields, 9, Math.max(0, distanceMeters));
        int displayTextStart = fields.size();
        writeStringField(fields, 10, displayText);
        int displayTextEnd = fields.size();
        int nativeLimit = safeFrame.getSpeedLimit().getKph();
        if (safeOptions.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE_HUD && nativeLimit > 0) {
            writeVarintField(fields, 11, nativeLimit);
            writeVarintField(fields, 15, nativeLimit);
        }
        writeVarintField(fields, 16, 2);
        writeStringField(fields, 26, nativeFormatted.arrivalClock);
        if (safeOptions.etaOutputMode == HudPrefs.ETA_OUTPUT_NATIVE) {
            writeStringField(fields, 27, nativeFormatted.arrivalQualifier);
        }
        if (!diagnostic || nativeManeuverEnabled || hudCheckFormat == HudCheckState.Format.A
                || hudCheckFormat == HudCheckState.Format.B
                || hudCheckFormat == HudCheckState.Format.C) {
            writeVarintField(fields, 28, Math.max(0, nativeManeuver));
        }
        if (!lanes.isEmpty()) writeStringField(fields, 29, laneText(lanes));
        geometry.writeTo(fields);
        return new Prepared(fields.toByteArray(), maneuverMode,
                diagnostic && !nativeManeuverEnabled ? 0 : nativeManeuver,
                distanceMeters, displayText, lanes.size(), lanePng.length,
                maneuverPng, displayTextStart, displayTextEnd, hasStreetEta,
                safeOptions.etaOutputMode == HudPrefs.ETA_OUTPUT_NATIVE
                        ? nativeMetrics.diagnostics : metrics.diagnostics, geometry, geometryDiagnostics);
    }

    private static String spatialGeometryDiagnostics(HudManeuverGeometry.Selection geometry,
            HudSpatialGeometry.Result spatial) {
        NavigatorRouteData.Header header = spatial.header;
        String mode = geometry.spatialReset ? "reset"
                : geometry.spatialMode == null ? "suppressed"
                : geometry.spatialMode.name().toLowerCase(Locale.ROOT);
        String source = header == null ? "none" : header.navigator;
        String route = header == null ? "none"
                : header.producerEpoch + ":" + header.routeRevision;
        String origin = spatial.origin == null ? "unavailable"
                : spatial.origin.name().toLowerCase(Locale.ROOT);
        String heading = spatial.headingOrigin == null ? "none"
                : spatial.headingOrigin.name().toLowerCase(Locale.ROOT);
        return "spatial=" + mode + " reason=" + geometry.spatialReason
                + " source=" + source + " route=" + route + " step=" + spatial.stepSerial
                + " origin=" + origin + " heading=" + heading;
    }

    private static void writePackedVarintsField(ByteArrayOutputStream out, int field,
            List<Integer> values) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        for (int value : values) writeVarint(packed, value);
        writeBytesField(out, field, packed.toByteArray());
    }

    private static void writePackedVarintField(ByteArrayOutputStream out, int field, int value) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        writeVarint(packed, value);
        writeBytesField(out, field, packed.toByteArray());
    }

    private static NativeEtaFormatter.Formatted nativeEta(
            NativeEtaData data, Options options, long nowWallTimeMs) {
        return NativeEtaFormatter.format(data, nowWallTimeMs, TimeZone.getDefault(),
                options.nativeEta24Hour, Locale.getDefault());
    }

    private static boolean etaVisible(DirectTbtFrame frame, Options options) {
        return options.etaOutputMode == HudPrefs.ETA_OUTPUT_ALTERNATIVE
                && (options.presentation.separateEta() || !sharedAlert(frame, options));
    }

    public static byte[] buildClear() {
        return buildClear(null, null);
    }

    static byte[] buildClear(byte[] laneClear, byte[] maneuverClear) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        writeVarintField(inner, 2, 2);
        writeVarintField(inner, 6, 255);
        writeVarintField(inner, 16, 1);
        if (laneClear != null) writeBytesField(inner, 7, laneClear);
        if (maneuverClear != null) writeBytesField(inner, 8, maneuverClear);
        HudManeuverGeometry.CLEAR.writeTo(inner);
        return wrap(inner.toByteArray());
    }

    private static byte[] loadBlankS72(Context context) {
        Bitmap bitmap = BitmapFactory.decodeResource(
                context.getResources(), R.drawable.global_image_hud_sou72_day);
        if (bitmap == null) {
            throw new IllegalStateException("Unable to load S72 blank maneuver drawable");
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                throw new IllegalStateException("Unable to encode S72 blank maneuver drawable");
            }
            return out.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private static String laneText(List<DirectTbtFrame.Lane> lanes) {
        StringBuilder out = new StringBuilder();
        for (DirectTbtFrame.Lane lane : lanes) {
            int code = lane.getAmapCode();
            out.append(code).append(',')
                    .append(lane.getAmapRecommendationCode())
                    .append('|');
        }
        return out.toString();
    }

    /** Live text and distance shared by RoadInfo and the vehicle guidance writers. */
    static final class Guidance {
        final DirectTbtFrame.AlertOverlay alert;
        final HudEtaText metrics;
        final String displayText;
        final int distanceMeters;
        final boolean hasStreetEta;
        final boolean showTurn;

        Guidance(DirectTbtFrame frame, Options options, long nowWallTimeMs) {
            alert = sharedAlert(frame, options)
                    ? frame.getAlertOverlay() : DirectTbtFrame.AlertOverlay.inactive();
            showTurn = options.nativeManeuver && !alert.isActive();
            int meters = alert.isActive() ? alert.getDistanceMeters() : frame.getDistanceMeters();
            distanceMeters = options.distance
                    ? HudDisplayPolicy.displayDistanceMeters(meters, options.clampSmallDistance) : 0;
            String text = "";
            if (alert.isActive()) {
                if (options.street) text = alert.getDisplayText();
            } else if (options.street && nonBlank(frame.getRoadText())) {
                text = frame.getRoadText();
            } else if (options.textDirection && nonBlank(frame.getCueText())) {
                text = frame.getCueText();
            }
            metrics = HudEtaText.from(frame, options, nowWallTimeMs);
            boolean streetEta = options.etaOutputMode == HudPrefs.ETA_OUTPUT_ALTERNATIVE
                    && !alert.isActive() && !options.presentation.separateEta();
            hasStreetEta = streetEta && !metrics.joined().isEmpty();
            displayText = streetEta ? metrics.street(text, options.presentation.streetFormat == 1)
                    : text;
        }
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.trim().isEmpty();
    }

    static boolean sharedAlert(DirectTbtFrame frame, Options options) {
        return frame.getAlertOverlay().isActive()
                && !frame.getAlertOverlay().useRouteFrame()
                && !options.presentation.separateWarning();
    }

    static int speedPlacement(DirectTbtFrame frame, Options options) {
        if (frame == null || options == null || !frame.getSpeedLimit().isActive()
                || options.speedLimitMode == HudPrefs.SPEED_LIMIT_OFF
                || options.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE
                || options.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE_HUD) {
            return SPEED_PLACEMENT_NONE;
        }
        if (options.speedLimitMode == HudPrefs.SPEED_LIMIT_MANEUVER) {
            return sharedAlert(frame, options)
                    ? SPEED_PLACEMENT_NONE : SPEED_PLACEMENT_MANEUVER;
        }
        if (options.speedLimitMode == HudPrefs.SPEED_LIMIT_LANES) {
            return SPEED_PLACEMENT_LANES;
        }
        boolean maneuverOccupied = maneuverFieldOccupied(frame, options);
        boolean lanesOccupied = laneFieldOccupied(frame, options);
        if (options.speedLimitMode == HudPrefs.SPEED_LIMIT_COMPOSITE) {
            int selector = options.speedLimitCompositePlacement;
            if (selector == HudPrefs.SPEED_LIMIT_COMPOSITE_LANES_ONLY) {
                return SPEED_PLACEMENT_LANES;
            }
            if (selector == HudPrefs.SPEED_LIMIT_COMPOSITE_FREE_OR_MANEUVER
                    || selector == HudPrefs.SPEED_LIMIT_COMPOSITE_FREE_OR_LANES) {
                if (maneuverOccupied != lanesOccupied) {
                    return maneuverOccupied
                            ? SPEED_PLACEMENT_LANES : SPEED_PLACEMENT_MANEUVER;
                }
                return selector == HudPrefs.SPEED_LIMIT_COMPOSITE_FREE_OR_LANES
                        ? SPEED_PLACEMENT_LANES : SPEED_PLACEMENT_MANEUVER;
            }
            return SPEED_PLACEMENT_MANEUVER;
        }
        if (!maneuverOccupied) return SPEED_PLACEMENT_MANEUVER;
        if (!lanesOccupied) return SPEED_PLACEMENT_LANES;
        if (options.speedLimitFreeFallback == HudPrefs.SPEED_LIMIT_FALLBACK_MANEUVER) {
            return SPEED_PLACEMENT_MANEUVER;
        }
        if (options.speedLimitFreeFallback == HudPrefs.SPEED_LIMIT_FALLBACK_LANES) {
            return SPEED_PLACEMENT_LANES;
        }
        return SPEED_PLACEMENT_NONE;
    }

    static boolean speedOverlaysOccupiedField(DirectTbtFrame frame, Options options) {
        if (options != null && options.speedLimitMode == HudPrefs.SPEED_LIMIT_COMPOSITE) {
            return false;
        }
        int placement = speedPlacement(frame, options);
        return placement == SPEED_PLACEMENT_MANEUVER
                ? maneuverFieldOccupied(frame, options)
                : placement == SPEED_PLACEMENT_LANES && laneFieldOccupied(frame, options);
    }

    private static boolean maneuverFieldOccupied(DirectTbtFrame frame, Options options) {
        if (!options.png) return false;
        return sharedAlert(frame, options) ? frame.getAlertOverlay().getManeuverPng().length > 0
                : frame.getManeuverPng().length > 0;
    }

    private static boolean laneFieldOccupied(DirectTbtFrame frame, Options options) {
        return options.lanes
                && (frame.getLanePng().length > 0 || !frame.getLanes().isEmpty());
    }

    static String shortSha256(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder output = new StringBuilder(12);
            for (int index = 0; index < 6; index++) {
                output.append(String.format(Locale.US, "%02X", digest[index] & 0xff));
            }
            return output.toString();
        } catch (Exception ignored) {
            return "unavailable";
        }
    }

    static int pngWidth(byte[] png) {
        return pngDimension(png, 16);
    }

    static int pngHeight(byte[] png) {
        return pngDimension(png, 20);
    }

    private static int pngDimension(byte[] png, int offset) {
        if (png == null || png.length < 24
                || png[0] != (byte) 0x89 || png[1] != 0x50
                || png[2] != 0x4e || png[3] != 0x47
                || png[12] != 0x49 || png[13] != 0x48
                || png[14] != 0x44 || png[15] != 0x52) {
            return 0;
        }
        long value = ((long) (png[offset] & 0xff) << 24)
                | ((long) (png[offset + 1] & 0xff) << 16)
                | ((long) (png[offset + 2] & 0xff) << 8)
                | (png[offset + 3] & 0xffL);
        return value > Integer.MAX_VALUE ? 0 : (int) value;
    }

    private static byte[] wrap(byte[] inner) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x0a);
        writeVarint(out, inner.length);
        out.write(inner, 0, inner.length);
        return out.toByteArray();
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, long value) {
        writeVarint(out, ((long) field) << 3);
        writeVarint(out, value);
    }

    private static void writeStringField(ByteArrayOutputStream out, int field, String value) {
        writeBytesField(out, field,
                (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytesField(ByteArrayOutputStream out, int field, byte[] value) {
        byte[] bytes = value == null ? new byte[0] : value;
        writeVarint(out, (((long) field) << 3) | 2L);
        writeVarint(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long remaining = value;
        while (true) {
            int bits = (int) (remaining & 0x7fL);
            remaining >>>= 7;
            if (remaining == 0) {
                out.write(bits);
                return;
            }
            out.write(bits | 0x80);
        }
    }

    private static int varintSize(long value) {
        int size = 1;
        long remaining = value;
        while ((remaining >>>= 7) != 0) size++;
        return size;
    }

    private static int writeVarint(byte[] out, int offset, long value) {
        long remaining = value;
        int next = offset;
        while (true) {
            int bits = (int) (remaining & 0x7fL);
            remaining >>>= 7;
            out[next++] = (byte) (remaining == 0 ? bits : bits | 0x80);
            if (remaining == 0) return next;
        }
    }

    /** Static frame body reused by the 20 Hz sender; each tick allocates only its final payload. */
    public static final class Prepared {
        private final byte[] fields;
        private final String maneuverMode;
        private final int nativeManeuver;
        private final int distanceMeters;
        private final String displayText;
        private final int laneCount;
        private final int lanePngBytes;
        private final int maneuverPngBytes;
        private final String maneuverPngSha;
        private final int maneuverPngWidth;
        private final int maneuverPngHeight;
        private final int displayTextStart;
        private final int displayTextEnd;
        private final boolean hasStreetEta;
        private final String etaDiagnostics;
        private final HudManeuverGeometry.Selection geometry;
        private final String geometryDiagnostics;
        private final int fixedCounter;

        private Prepared(byte[] fields, String maneuverMode, int nativeManeuver,
                         int distanceMeters, String displayText, int laneCount,
                         int lanePngBytes, byte[] maneuverPng,
                         int displayTextStart, int displayTextEnd, boolean hasStreetEta,
                         String etaDiagnostics, HudManeuverGeometry.Selection geometry,
                         String geometryDiagnostics) {
            this(fields, maneuverMode, nativeManeuver, distanceMeters, displayText,
                    laneCount, lanePngBytes, maneuverPng, displayTextStart, displayTextEnd,
                    hasStreetEta, etaDiagnostics, geometry, geometryDiagnostics, -1);
        }

        private Prepared(byte[] fields, String maneuverMode, int nativeManeuver,
                         int distanceMeters, String displayText, int laneCount,
                         int lanePngBytes, byte[] maneuverPng,
                         int displayTextStart, int displayTextEnd, boolean hasStreetEta,
                         String etaDiagnostics, HudManeuverGeometry.Selection geometry,
                         String geometryDiagnostics, int fixedCounter) {
            this(fields, maneuverMode, nativeManeuver, distanceMeters, displayText,
                    laneCount, lanePngBytes, maneuverPng == null ? 0 : maneuverPng.length,
                    shortSha256(maneuverPng), pngWidth(maneuverPng), pngHeight(maneuverPng),
                    displayTextStart, displayTextEnd, hasStreetEta,
                    etaDiagnostics, geometry, geometryDiagnostics, fixedCounter);
        }

        private Prepared(byte[] fields, String maneuverMode, int nativeManeuver,
                         int distanceMeters, String displayText, int laneCount,
                         int lanePngBytes, int maneuverPngBytes, String maneuverPngSha,
                         int maneuverPngWidth, int maneuverPngHeight,
                         int displayTextStart, int displayTextEnd, boolean hasStreetEta,
                         String etaDiagnostics, HudManeuverGeometry.Selection geometry,
                         String geometryDiagnostics) {
            this(fields, maneuverMode, nativeManeuver, distanceMeters, displayText,
                    laneCount, lanePngBytes, maneuverPngBytes, maneuverPngSha,
                    maneuverPngWidth, maneuverPngHeight, displayTextStart, displayTextEnd,
                    hasStreetEta, etaDiagnostics, geometry, geometryDiagnostics, -1);
        }

        private Prepared(byte[] fields, String maneuverMode, int nativeManeuver,
                         int distanceMeters, String displayText, int laneCount,
                         int lanePngBytes, int maneuverPngBytes, String maneuverPngSha,
                         int maneuverPngWidth, int maneuverPngHeight,
                         int displayTextStart, int displayTextEnd, boolean hasStreetEta,
                         String etaDiagnostics, HudManeuverGeometry.Selection geometry,
                         String geometryDiagnostics, int fixedCounter) {
            this.fields = fields == null ? new byte[0] : fields;
            this.maneuverMode = maneuverMode == null ? "empty" : maneuverMode;
            this.nativeManeuver = nativeManeuver;
            this.distanceMeters = distanceMeters;
            this.displayText = displayText == null ? "" : displayText;
            this.laneCount = laneCount;
            this.lanePngBytes = lanePngBytes;
            this.maneuverPngBytes = maneuverPngBytes;
            this.maneuverPngSha = maneuverPngSha;
            this.maneuverPngWidth = maneuverPngWidth;
            this.maneuverPngHeight = maneuverPngHeight;
            this.displayTextStart = displayTextStart;
            this.displayTextEnd = displayTextEnd;
            this.hasStreetEta = hasStreetEta;
            this.etaDiagnostics = etaDiagnostics == null ? "" : etaDiagnostics;
            this.geometry = geometry;
            this.geometryDiagnostics = geometryDiagnostics;
            this.fixedCounter = fixedCounter;
        }

        public String maneuverMode() {
            return maneuverMode;
        }

        public int nativeManeuver() {
            return nativeManeuver;
        }

        public int distanceMeters() {
            return distanceMeters;
        }

        public String displayText() {
            return displayText;
        }

        public int laneCount() {
            return laneCount;
        }

        public int lanePngBytes() {
            return lanePngBytes;
        }

        public int maneuverPngBytes() {
            return maneuverPngBytes;
        }

        public String maneuverPngSha() {
            return maneuverPngSha;
        }

        public int maneuverPngWidth() {
            return maneuverPngWidth;
        }

        public int maneuverPngHeight() {
            return maneuverPngHeight;
        }

        public boolean hasStreetEta() {
            return hasStreetEta;
        }

        String etaDiagnostics() {
            return etaDiagnostics;
        }

        HudManeuverGeometry.Selection geometry() { return geometry; }

        String geometryDiagnostics() { return geometryDiagnostics; }

        HudSpatialGeometry.Mode spatialMode() { return geometry.spatialMode; }

        boolean spatialReset() { return geometry.spatialReset; }

        Prepared withFixedCounter(int value) {
            return fixedCounter == value ? this : new Prepared(fields, maneuverMode,
                    nativeManeuver, distanceMeters, displayText, laneCount, lanePngBytes,
                    maneuverPngBytes, maneuverPngSha, maneuverPngWidth, maneuverPngHeight,
                    displayTextStart, displayTextEnd, hasStreetEta, etaDiagnostics, geometry,
                    geometryDiagnostics, value);
        }

        /** Reset old probes, preserve Basic output, then apply only the selected stage fields. */
        Prepared withHudCheckBaseline(byte[] baseline, byte[] overrides) {
            return withHudCheckBaseline(baseline, overrides, null);
        }

        Prepared withHudCheckBaseline(byte[] baseline, byte[] overrides,
                String hudCheckGeometryDiagnostics) {
            byte[] combined = new byte[baseline.length + fields.length + overrides.length];
            System.arraycopy(baseline, 0, combined, 0, baseline.length);
            System.arraycopy(fields, 0, combined, baseline.length, fields.length);
            System.arraycopy(overrides, 0, combined, baseline.length + fields.length, overrides.length);
            return new Prepared(combined, maneuverMode, nativeManeuver, distanceMeters,
                    displayText, laneCount, lanePngBytes, maneuverPngBytes, maneuverPngSha,
                    maneuverPngWidth, maneuverPngHeight,
                    displayTextStart < 0 ? -1 : displayTextStart + baseline.length,
                    displayTextEnd < 0 ? -1 : displayTextEnd + baseline.length,
                    hasStreetEta, etaDiagnostics, geometry,
                    hudCheckGeometryDiagnostics == null
                            ? geometryDiagnostics : hudCheckGeometryDiagnostics,
                    fixedCounter);
        }

        /** Replaces only serialized F10 while retaining all prepared PNG work and metadata. */
        public Prepared withDisplayText(String value) {
            String safeValue = value == null ? "" : value;
            if (displayText.equals(safeValue)) return this;
            if (displayTextStart < 0 || displayTextEnd < displayTextStart) {
                throw new IllegalStateException("Prepared payload has no serialized F10 field");
            }
            ByteArrayOutputStream replacement = new ByteArrayOutputStream();
            writeStringField(replacement, 10, safeValue);
            byte[] textField = replacement.toByteArray();
            byte[] updated = new byte[fields.length - (displayTextEnd - displayTextStart)
                    + textField.length];
            System.arraycopy(fields, 0, updated, 0, displayTextStart);
            System.arraycopy(textField, 0, updated, displayTextStart, textField.length);
            System.arraycopy(fields, displayTextEnd, updated, displayTextStart + textField.length,
                    fields.length - displayTextEnd);
            return new Prepared(updated, maneuverMode, nativeManeuver, distanceMeters,
                    safeValue, laneCount, lanePngBytes, maneuverPngBytes, maneuverPngSha,
                    maneuverPngWidth, maneuverPngHeight, displayTextStart,
                    displayTextStart + textField.length, hasStreetEta,
                    etaDiagnostics, geometry, geometryDiagnostics, fixedCounter);
        }

        public byte[] build(int counter) {
            long safeCounter = fixedCounter >= 0 ? fixedCounter : (counter & 0xffL);
            int counterBytes = 1 + varintSize(safeCounter);
            int innerLength = counterBytes + fields.length;
            byte[] payload = new byte[1 + varintSize(innerLength) + innerLength];
            int offset = 0;
            payload[offset++] = 0x0a;
            offset = writeVarint(payload, offset, innerLength);
            payload[offset++] = 0x10;
            offset = writeVarint(payload, offset, safeCounter);
            System.arraycopy(fields, 0, payload, offset, fields.length);
            return payload;
        }
    }

    /** Independent switches for each optional cluster output. */
    static final class Presentation {
        static final Presentation DEFAULT = new Presentation(0, 0, 0, false,
                0xffffffff, 0xffffffff, 0xffffffff, 0xffffff00);
        final int etaField;
        final int warningField;
        final int streetFormat;
        final boolean ukrainian;
        final int arrivalColor;
        final int durationColor;
        final int remainingColor;
        final int warningColor;
        final boolean waitForFullText;

        Presentation(int etaField, int warningField, int streetFormat, boolean ukrainian,
                int arrivalColor, int durationColor, int remainingColor, int warningColor) {
            this(etaField, warningField, streetFormat, ukrainian, arrivalColor,
                    durationColor, remainingColor, warningColor, true);
        }

        Presentation(int etaField, int warningField, int streetFormat, boolean ukrainian,
                int arrivalColor, int durationColor, int remainingColor, int warningColor,
                boolean waitForFullText) {
            this.etaField = etaField;
            this.warningField = warningField;
            this.streetFormat = streetFormat;
            this.ukrainian = ukrainian;
            this.arrivalColor = arrivalColor | 0xff000000;
            this.durationColor = durationColor | 0xff000000;
            this.remainingColor = remainingColor | 0xff000000;
            this.warningColor = warningColor | 0xff000000;
            this.waitForFullText = waitForFullText;
        }

        boolean separateEta() { return etaField == HudPrefs.ETA_OUTPUT_FIELD_EXPERIMENTAL; }
        boolean separateWarning() { return warningField == HudPrefs.WAZE_ALERT_FIELD_EXPERIMENTAL; }

        String diagnostics() {
            return "etaField=" + etaField + " warningField=" + warningField
                    + " etaStreetFormat=" + streetFormat + " etaLanguage=" + (ukrainian ? "uk" : "en")
                    + " etaWaitForFullText=" + (waitForFullText ? 1 : 0)
                    + String.format(Locale.US, " etaColors=%08X/%08X/%08X warningColor=%08X",
                    arrivalColor, durationColor, remainingColor, warningColor);
        }
    }

    public static final class Options {
        public static final Options ALL = new Options(
                true, true, true, true, true, true, false,
                false, false, false, false, null);

        public final boolean png;
        public final boolean nativeManeuver;
        public final boolean lanes;
        public final boolean distance;
        public final boolean street;
        public final boolean textDirection;
        public final boolean clampSmallDistance;
        public final int etaOutputMode;
        public final boolean nativeEta24Hour;
        public final int routeMetricsMode;
        public final boolean wholeRouteMetrics;
        public final boolean showEta;
        public final boolean showRemainingTime;
        public final boolean showRemainingDistance;
        public final int speedLimitMode;
        public final int speedLimitFreeFallback;
        public final int speedLimitOverlaySeconds;
        public final int speedLimitCompositePlacement;
        public final int speedLimitManeuverOverlaySize;
        public final int speedLimitLaneOverlaySize;
        public final HudMapSettings mapSettings;
        public final boolean mapCalibration;
        final Presentation presentation;
        private final byte[] blankS72Png;
        private final byte[] mapPng;

        public Options(boolean png, boolean nativeManeuver, boolean lanes,
                       boolean distance, boolean street) {
            this(png, nativeManeuver, lanes, distance, street, street, false, null);
        }

        public Options(boolean png, boolean nativeManeuver, boolean lanes,
                       boolean distance, boolean street, boolean textDirection) {
            this(png, nativeManeuver, lanes, distance, street, textDirection, false, null);
        }

        Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, false, false, false, false, null);
        }

        Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, byte[] blankS72Png) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, false, false, false, false, blankS72Png);
        }

        Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, boolean wholeRouteMetrics,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, byte[] blankS72Png) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, wholeRouteMetrics
                            ? HudPrefs.ROUTE_METRICS_WHOLE_ROUTE
                            : HudPrefs.ROUTE_METRICS_NEXT_STOP,
                    showEta, showRemainingTime, showRemainingDistance,
                    HudPrefs.SPEED_LIMIT_OFF, HudPrefs.SPEED_LIMIT_FALLBACK_OFF,
                    5, blankS72Png);
        }

        Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, int routeMetricsMode,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, int speedLimitMode,
                int speedLimitFreeFallback, int speedLimitOverlaySeconds,
                byte[] blankS72Png) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds,
                    HudPrefs.SPEED_LIMIT_COMPOSITE_MANEUVER_ONLY, 64, 36,
                    blankS72Png);
        }

        Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, int routeMetricsMode,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, int speedLimitMode,
                int speedLimitFreeFallback, int speedLimitOverlaySeconds,
                int speedLimitCompositePlacement,
                int speedLimitManeuverOverlaySize,
                int speedLimitLaneOverlaySize,
                byte[] blankS72Png) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize,
                    blankS72Png, Presentation.DEFAULT);
        }

        private Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, int routeMetricsMode,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, int speedLimitMode,
                int speedLimitFreeFallback, int speedLimitOverlaySeconds,
                int speedLimitCompositePlacement, int speedLimitManeuverOverlaySize,
                int speedLimitLaneOverlaySize, byte[] blankS72Png, Presentation presentation) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, HudMapSettings.defaults(), false);
        }

        private Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, int routeMetricsMode,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, int speedLimitMode,
                int speedLimitFreeFallback, int speedLimitOverlaySeconds,
                int speedLimitCompositePlacement, int speedLimitManeuverOverlaySize,
                int speedLimitLaneOverlaySize, byte[] blankS72Png, Presentation presentation,
                HudMapSettings mapSettings, boolean mapCalibration) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, mapSettings, mapCalibration, null);
        }

        private Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, int routeMetricsMode,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, int speedLimitMode,
                int speedLimitFreeFallback, int speedLimitOverlaySeconds,
                int speedLimitCompositePlacement, int speedLimitManeuverOverlaySize,
                int speedLimitLaneOverlaySize, byte[] blankS72Png, Presentation presentation,
                HudMapSettings mapSettings, boolean mapCalibration, byte[] mapPng) {
            this(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, mapSettings, mapCalibration, mapPng,
                    routeMetricsMode == HudPrefs.ROUTE_METRICS_OFF
                            ? HudPrefs.ETA_OUTPUT_OFF : HudPrefs.ETA_OUTPUT_ALTERNATIVE, true);
        }

        private Options(boolean png, boolean nativeManeuver, boolean lanes,
                boolean distance, boolean street, boolean textDirection,
                boolean clampSmallDistance, int routeMetricsMode,
                boolean showEta, boolean showRemainingTime,
                boolean showRemainingDistance, int speedLimitMode,
                int speedLimitFreeFallback, int speedLimitOverlaySeconds,
                int speedLimitCompositePlacement, int speedLimitManeuverOverlaySize,
                int speedLimitLaneOverlaySize, byte[] blankS72Png, Presentation presentation,
                HudMapSettings mapSettings, boolean mapCalibration, byte[] mapPng,
                int etaOutputMode, boolean nativeEta24Hour) {
            this.etaOutputMode = etaOutputMode;
            this.nativeEta24Hour = nativeEta24Hour;
            this.png = png;
            this.nativeManeuver = nativeManeuver;
            this.lanes = lanes;
            this.distance = distance;
            this.street = street;
            this.textDirection = textDirection;
            this.clampSmallDistance = clampSmallDistance;
            this.routeMetricsMode = routeMetricsMode;
            this.wholeRouteMetrics = routeMetricsMode == HudPrefs.ROUTE_METRICS_WHOLE_ROUTE;
            this.showEta = showEta;
            this.showRemainingTime = showRemainingTime;
            this.showRemainingDistance = showRemainingDistance;
            this.speedLimitMode = speedLimitMode;
            this.speedLimitFreeFallback = speedLimitFreeFallback;
            this.speedLimitOverlaySeconds = speedLimitOverlaySeconds;
            this.speedLimitCompositePlacement = speedLimitCompositePlacement;
            this.speedLimitManeuverOverlaySize = speedLimitManeuverOverlaySize;
            this.speedLimitLaneOverlaySize = speedLimitLaneOverlaySize;
            this.mapSettings = mapSettings == null ? HudMapSettings.defaults() : mapSettings;
            this.mapCalibration = mapCalibration;
            this.blankS72Png = blankS72Png == null ? new byte[0] : blankS72Png.clone();
            this.mapPng = mapPng == null ? new byte[0] : mapPng.clone();
            this.presentation = presentation;
        }

        Options withPresentation(Presentation value) {
            return new Options(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png, value,
                    mapSettings, mapCalibration, mapPng, etaOutputMode, nativeEta24Hour);
        }

        Options withSpeedLimitMode(int mode) {
            if (speedLimitMode == mode) return this;
            return new Options(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, mode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, mapSettings, mapCalibration, mapPng, etaOutputMode, nativeEta24Hour);
        }

        public Options withMapSettings(HudMapSettings value) {
            HudMapSettings settings = value == null ? HudMapSettings.defaults() : value;
            if (mapSettings.equals(settings)) return this;
            return new Options(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, settings, mapCalibration, mapPng, etaOutputMode, nativeEta24Hour);
        }

        public Options withMapCalibration(boolean enabled) {
            if (mapCalibration == enabled) return this;
            return new Options(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, mapSettings, enabled, mapPng, etaOutputMode, nativeEta24Hour);
        }

        /** Returns a new option snapshot with independent live map image content. */
        public Options withMapPng(byte[] value) {
            return new Options(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, mapSettings, mapCalibration, value, etaOutputMode, nativeEta24Hour);
        }

        Options withEtaOutputMode(int mode) {
            return withEtaConfiguration(mode, nativeEta24Hour);
        }

        Options withEtaConfiguration(int mode, boolean use24Hour) {
            if (etaOutputMode == mode && nativeEta24Hour == use24Hour) return this;
            return new Options(png, nativeManeuver, lanes, distance, street, textDirection,
                    clampSmallDistance, routeMetricsMode, showEta, showRemainingTime,
                    showRemainingDistance, speedLimitMode, speedLimitFreeFallback,
                    speedLimitOverlaySeconds, speedLimitCompositePlacement,
                    speedLimitManeuverOverlaySize, speedLimitLaneOverlaySize, blankS72Png,
                    presentation, mapSettings, mapCalibration, mapPng, mode, use24Hour);
        }

        public static Options from(Context context) {
            Context safeContext = Objects.requireNonNull(context, "context");
            boolean use24Hour = android.text.format.DateFormat.is24HourFormat(safeContext);
            byte[] blankS72Png;
            synchronized (OPTIONS_LOCK) {
                int revision = HudPrefs.outputOptionsRevision();
                if (cachedOptions != null && cachedOptionsRevision == revision
                        && cachedOptions.nativeEta24Hour == use24Hour
                        && revision == HudPrefs.outputOptionsRevision()) {
                    return cachedOptions;
                }
                if (cachedBlankS72Png == null) cachedBlankS72Png = loadBlankS72(safeContext);
                blankS72Png = cachedBlankS72Png;
            }
            while (true) {
                RevisionedSnapshot<Options> snapshot = readStableSnapshot(
                        HudPrefs::outputOptionsRevision,
                        () -> new Options(
                                HudPrefs.isPngOutputEnabled(safeContext),
                                HudPrefs.isNativeOutputEnabled(safeContext),
                                HudPrefs.isLaneOutputEnabled(safeContext),
                                HudPrefs.isDistanceOutputEnabled(safeContext),
                                HudPrefs.isStreetOutputEnabled(safeContext),
                                HudPrefs.isTextDirectionOutputEnabled(safeContext),
                                HudPrefs.isSmallDistanceClampEnabled(safeContext),
                                HudPrefs.routeMetricsMode(safeContext),
                                HudPrefs.isEtaOutputEnabled(safeContext),
                                HudPrefs.isRemainingTimeOutputEnabled(safeContext),
                                HudPrefs.isRemainingDistanceOutputEnabled(safeContext),
                                HudPrefs.speedLimitMode(safeContext),
                                HudPrefs.speedLimitFreeFallback(safeContext),
                                HudPrefs.speedLimitOverlaySeconds(safeContext),
                                HudPrefs.speedLimitCompositePlacement(safeContext),
                                HudPrefs.speedLimitManeuverOverlaySize(safeContext),
                                HudPrefs.speedLimitLaneOverlaySize(safeContext),
                                blankS72Png).withPresentation(new Presentation(
                                HudPrefs.etaOutputField(safeContext),
                                HudPrefs.wazeAlertField(safeContext),
                                HudPrefs.getEtaStreetFormat(safeContext),
                                HudPrefs.isUaLanguage(safeContext),
                                HudPrefs.getEtaArrivalColor(safeContext),
                                HudPrefs.getEtaDurationColor(safeContext),
                                HudPrefs.getEtaRemainingDistanceColor(safeContext),
                                HudPrefs.getWazeWarningDistanceColor(safeContext),
                                HudPrefs.isEtaWaitForFullTextEnabled(safeContext)))
                                .withMapSettings(HudPrefs.mapSettings(safeContext))
                                .withEtaConfiguration(HudPrefs.etaOutputMode(safeContext), use24Hour));
                synchronized (OPTIONS_LOCK) {
                    if (snapshot.revision != HudPrefs.outputOptionsRevision()) continue;
                    if (cachedOptions != null
                            && cachedOptionsRevision == snapshot.revision
                            && cachedOptions.nativeEta24Hour == use24Hour) {
                        return cachedOptions;
                    }
                    cachedOptions = snapshot.values;
                    cachedOptionsRevision = snapshot.revision;
                    return cachedOptions;
                }
            }
        }
    }
}
