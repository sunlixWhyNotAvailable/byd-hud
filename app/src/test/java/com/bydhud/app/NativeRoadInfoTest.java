package com.bydhud.app;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.*;

public class NativeRoadInfoTest {
    private static final long NOW = Instant.parse("2026-10-14T10:00:00Z").toEpochMilli();

    @Test public void vehicleWritersRespectIndependentHudControlsAndBlankThePreviousRoad() {
        DirectTbtFrame turn = frame().withVehicleTbt(11, 3).withDistanceMeters(85);
        for (int mask = 0; mask < 16; mask++) {
            boolean icon = (mask & 1) != 0;
            boolean distance = (mask & 2) != 0;
            boolean street = (mask & 4) != 0;
            boolean cue = (mask & 8) != 0;
            DirectTbtPayload.Options options = new DirectTbtPayload.Options(
                    false, icon, false, distance, street, cue, true)
                    .withEtaOutputMode(HudPrefs.ETA_OUTPUT_OFF);
            VehicleTbtPublisher.HudFields fields = vehicle(turn, options, new EtaStreetTextGate(), 0);
            assertEquals(icon ? 11 : 0, fields.icon);
            assertEquals(icon ? 3 : 0, fields.exit);
            assertEquals(icon ? 27 : 0,
                    VehicleTbtPublisher.instrumentManeuverForAmap(fields.icon, fields.exit));
            assertEquals(distance ? 85 : 0, fields.distance);
            assertEquals(street ? "Main Street" : cue ? "Turn left" : " ", fields.road);
        }
    }

    @Test public void vehicleStreetMatchesRoadInfoAndReleasesLatestEtaAfterFirstPass() {
        DirectTbtPayload.Options prepend = options().withEtaOutputMode(HudPrefs.ETA_OUTPUT_ALTERNATIVE);
        DirectTbtPayload.Options replace = prepend.withPresentation(
                new DirectTbtPayload.Presentation(0, 0, 1, true, 0, 0, 0, 0));
        EtaStreetTextGate gate = new EtaStreetTextGate();
        String prefixed = vehicle(frame(), prepend, gate, 0).road;
        assertEquals("[10:20 | 20 min | 12.3 km] Main Street", prefixed);
        assertEquals(text(road(DirectTbtPayload.prepare(frame(), prepend, NOW).build(0)), 10), prefixed);
        String first = vehicle(frame(), replace, gate, 100).road;
        assertEquals("10:20 | 20 хв | 12,3 км", first);
        DirectTbtFrame updated = frame().withTripMetrics(new DirectTbtFrame.TripMetrics(
                new DirectTbtFrame.TravelMetrics(NOW + 1_200_000L, 0, 1140L, 12000L),
                DirectTbtFrame.TravelMetrics.unavailable()));
        assertEquals(first, vehicle(updated, replace, gate, 200).road);
        long release = gate.pendingUntilMs();
        assertTrue(release > 200);
        assertEquals("10:20 | 19 хв | 12 км", vehicle(updated, replace, gate, release).road);
        assertEquals(0L, gate.pendingUntilMs());
        assertEquals("Main Street", vehicle(updated, options(), gate, release + 1).road);
        assertEquals(" ", vehicle(frame().withTripMetrics(DirectTbtFrame.empty().getTripMetrics()),
                replace, gate, release + 2).road);
    }

    @Test public void sharedAlertReplacesTurnAndEtaTogetherThenRestoresTheRoute() {
        DirectTbtFrame turn = frame().withVehicleTbt(3, 0).withDistanceMeters(500);
        DirectTbtFrame.AlertOverlay alert = DirectTbtFrame.AlertOverlay.active(7, 90, "Accident", null);
        DirectTbtPayload.Options options = options().withEtaOutputMode(HudPrefs.ETA_OUTPUT_ALTERNATIVE);
        EtaStreetTextGate gate = new EtaStreetTextGate();
        String original = vehicle(turn, options, gate, 0).road;
        VehicleTbtPublisher.HudFields shown = vehicle(turn.withAlertOverlay(alert), options, gate, 1);
        assertEquals("Accident", shown.road);
        assertEquals(90, shown.distance);
        assertEquals(0, shown.icon);
        assertEquals(0, shown.exit);
        VehicleTbtPublisher.HudFields resumed = vehicle(turn, options, gate, 2);
        assertEquals(original, resumed.road);
        assertEquals(500, resumed.distance);
        assertEquals(3, resumed.icon);
        VehicleTbtPublisher.HudFields nearerTurn = vehicle(
                turn.withAlertOverlay(alert.withRouteFrame(true)), options, gate, 3);
        assertEquals(original, nearerTurn.road);
        assertEquals(500, nearerTurn.distance);
        assertEquals(3, nearerTurn.icon);
        DirectTbtPayload.Options separate = options.withPresentation(
                new DirectTbtPayload.Presentation(1, 1, 0, false, 0, 0, 0, 0));
        VehicleTbtPublisher.HudFields normal = vehicle(turn.withAlertOverlay(alert), separate, gate, 4);
        assertEquals("Main Street", normal.road);
        assertEquals(500, normal.distance);
        assertEquals(3, normal.icon);
    }

    private static VehicleTbtPublisher.HudFields vehicle(DirectTbtFrame frame,
            DirectTbtPayload.Options options, EtaStreetTextGate gate, long elapsedMs) {
        return new VehicleTbtPublisher.HudFields(frame, options, gate, 0, NOW, elapsedMs);
    }

    @Test public void positionAcquisitionRequiresActiveHudGuidance() {
        HudOutputCoordinator.Source direct = HudOutputCoordinator.Source.DIRECT;
        HudOutputCoordinator.Source none = HudOutputCoordinator.Source.NONE;
        HudOutputCoordinator.Source manual = HudOutputCoordinator.Source.MANUAL;
        DirectTbtFrame guidance = frame();
        String owner = "com.waze";
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(none, direct, owner, guidance, false));
        assertEquals(owner, HudOutputCoordinator.vehiclePositionOwner(direct, direct, owner, guidance, false));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(direct, none, owner, guidance, false));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(direct, manual, owner, guidance, false));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(manual, manual, owner, guidance, false));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(direct, direct, owner, guidance.withoutGuidance(), false));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(direct, direct, owner, null, false));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(direct, direct, owner, guidance, true));
        assertEquals("", HudOutputCoordinator.vehiclePositionOwner(direct, direct, "", guidance, false));
    }

    @Test public void nativeEtaAndHudLimitUseNumericFieldsAndLeaveStreetAlone() {
        DirectTbtFrame frame = frame().withSpeedLimit(
                new DirectTbtFrame.SpeedLimit(40, 64, "mph", 1L));
        DirectTbtPayload.Options options = options().withSpeedLimitMode(HudPrefs.SPEED_LIMIT_NATIVE_HUD);
        Map<Integer, Object> fields = road(DirectTbtPayload.prepare(frame, options, NOW).build(7));
        assertEquals(12345L, fields.get(3));
        assertEquals(1200L, fields.get(4));
        assertEquals("Main Street", text(fields, 10));
        assertEquals(64L, fields.get(11));
        assertEquals(64L, fields.get(15));
        assertEquals("10:20", text(fields, 26));
        assertEquals("", text(fields, 27));
        assertEquals(0, DirectTbtPayload.speedPlacement(frame, options));
    }

    @Test public void missingNativeValuesAreNotFabricatedAsZeroOrRetainedInPayload() {
        Map<Integer, Object> fields = road(DirectTbtPayload.prepare(
                DirectTbtFrame.empty(), options().withSpeedLimitMode(HudPrefs.SPEED_LIMIT_NATIVE_HUD), NOW).build(0));
        assertFalse(fields.containsKey(3));
        assertFalse(fields.containsKey(4));
        assertFalse(fields.containsKey(11));
        assertFalse(fields.containsKey(15));
        assertEquals("", text(fields, 26));
        assertEquals("", text(fields, 27));
    }

    @Test public void nonNativeModesDoNotPublishNativeEtaOrHudSpeed() {
        for (int etaMode : new int[] {HudPrefs.ETA_OUTPUT_OFF, HudPrefs.ETA_OUTPUT_ALTERNATIVE}) {
            DirectTbtPayload.Options options = options().withEtaOutputMode(etaMode)
                    .withSpeedLimitMode(HudPrefs.SPEED_LIMIT_NATIVE);
            Map<Integer, Object> fields = road(DirectTbtPayload.prepare(frame().withSpeedLimit(
                    new DirectTbtFrame.SpeedLimit(60, 60, "km/h", 1L)), options, NOW).build(0));
            assertFalse(fields.containsKey(3));
            assertFalse(fields.containsKey(4));
            assertFalse(fields.containsKey(11));
            assertFalse(fields.containsKey(15));
            assertEquals("", text(fields, 26));
            if (etaMode == HudPrefs.ETA_OUTPUT_OFF) assertEquals("Main Street", text(fields, 10));
            else assertTrue(text(fields, 10).contains("Main Street"));
        }
    }

    @Test public void optionCopiesPreserveNativeModeAndTimeFormat() {
        DirectTbtPayload.Options original = options().withEtaConfiguration(HudPrefs.ETA_OUTPUT_NATIVE, false);
        DirectTbtPayload.Options copy = original.withSpeedLimitMode(HudPrefs.SPEED_LIMIT_NATIVE_HUD)
                .withMapSettings(HudMapSettings.defaults()).withMapCalibration(true)
                .withMapPng(new byte[] {1}).withPresentation(DirectTbtPayload.Presentation.DEFAULT);
        assertEquals(HudPrefs.ETA_OUTPUT_NATIVE, copy.etaOutputMode);
        assertFalse(copy.nativeEta24Hour);
        assertEquals(original.routeMetricsMode, copy.routeMetricsMode);
        assertNotEquals(HudOutputPreferenceSnapshot.from(original, false),
                HudOutputPreferenceSnapshot.from(original.withEtaOutputMode(HudPrefs.ETA_OUTPUT_OFF), false));
    }

    @Test public void ordinaryTurnsUseCoherentStraightContextWithoutChangingNativeIds() {
        String straight = null;
        for (int[] maneuver : new int[][] {{9, 11}, {2, 1}, {3, 2}}) {
            DirectTbtFrame frame = navigation(maneuver[0], maneuver[1]);
            DirectTbtPayload.Prepared prepared = DirectTbtPayload.prepare(frame, options(), NOW);
            Map<Integer, Object> fields = road(prepared.build(19));
            assertEquals((long) maneuver[1], fields.get(28));
            assertEquals(60L, fields.get(9));
            assertEquals(121.47832472222223, (Double) fields.get(19), 0.0);
            assertEquals(31.228410277777776, (Double) fields.get(20), 0.0);
            assertEquals(57.50603485107422, (Double) fields.get(32), 0.0);
            assertEquals("", text(fields, 31));
            if (straight == null) straight = text(fields, 30);
            else assertEquals(straight, text(fields, 30));
            assertTrue(straight.startsWith("[[121.47832416666667,"));
            DirectTbtPayload.Prepared edited = prepared.withDisplayText("Updated Street");
            assertEquals(straight, text(road(edited.build(20)), 30));
            assertEquals(prepared.geometryDiagnostics(), edited.geometryDiagnostics());
            assertEquals(prepared.geometryDiagnostics(), DirectTbtPayload.describe(frame, options(), NOW).geometryDiagnostics());
        }
    }

    @Test public void liveSpatialModesSerializeAsWholeGroupsAndKeepDiagnosticsExplicit() throws Exception {
        final long nowElapsedMs = 100_000L;
        DirectTbtFrame frame = navigation(3, 2);
        HudSpatialGeometry.Result real = realSpatialGeometry(nowElapsedMs);
        assertEquals(HudSpatialGeometry.Mode.REAL, real.mode);
        assertTrue(real.usableAt(nowElapsedMs));

        Map<Integer, Object> ordinary = road(DirectTbtPayload.prepare(frame, options(), NOW).build(0));
        DirectTbtPayload.Prepared live = DirectTbtPayload.prepareLive(
                frame, options(), NOW, nowElapsedMs, real, false);
        Map<Integer, Object> actual = road(live.build(0));
        assertEquals(HudSpatialGeometry.Mode.REAL, live.spatialMode());
        assertFalse(live.spatialReset());
        assertEquals(real.longitude, (Double) actual.get(19), 0.0);
        assertEquals(real.latitude, (Double) actual.get(20), 0.0);
        assertEquals(real.headingDegrees, (Double) actual.get(32), 0.0);
        assertEquals(real.line, text(actual, 30));
        assertEquals("", text(actual, 31));
        assertOrdinaryFieldsEqual(ordinary, actual);

        HudSpatialGeometry.Result fallback = HudSpatialGeometry.Result.fallback(
                real.header, real.stepSerial, "position_stale");
        DirectTbtPayload.Prepared schematic = DirectTbtPayload.prepareLive(
                frame, options(), NOW, nowElapsedMs, fallback, false);
        Map<Integer, Object> schematicFields = road(schematic.build(0));
        assertEquals(HudSpatialGeometry.Mode.SCHEMATIC, schematic.spatialMode());
        assertSchematicGeometry(schematicFields, 0);
        assertEquals("", text(schematicFields, 31));
        assertFieldsEqual(ordinary, schematicFields);

        DirectTbtPayload.Prepared off = DirectTbtPayload.prepareLive(
                frame, options(), NOW, nowElapsedMs, HudSpatialGeometry.Result.off(), false);
        Map<Integer, Object> offFields = road(off.build(0));
        assertEquals(HudSpatialGeometry.Mode.OFF, off.spatialMode());
        assertNoSpatialFields(offFields);
        assertOrdinaryFieldsEqual(ordinary, offFields);

        DirectTbtPayload.Prepared expired = DirectTbtPayload.prepareLive(
                frame, options(), NOW, real.validUntilElapsedMs, real, false);
        Map<Integer, Object> expiredFields = road(expired.build(0));
        assertEquals(HudSpatialGeometry.Mode.SCHEMATIC, expired.spatialMode());
        assertSchematicGeometry(expiredFields, 0);

        Map<Integer, Object> diagnostic = road(DirectTbtPayload.prepareDiagnostic(
                frame, options(), false, true).build(0));
        assertSchematicGeometry(diagnostic, 0);
        assertEquals("", text(diagnostic, 31));

        DirectTbtFrame alerted = frame.withAlertOverlay(
                DirectTbtFrame.AlertOverlay.active(7, 25, "Hazard", null));
        Map<Integer, Object> alertBaseline = road(DirectTbtPayload.prepare(
                alerted, options(), NOW).build(0));
        Map<Integer, Object> alertWithSpatial = road(DirectTbtPayload.prepareLive(
                alerted, options(), NOW, nowElapsedMs, real, false).build(0));
        assertEquals(HudSpatialGeometry.Mode.OFF, DirectTbtPayload.prepareLive(
                alerted, options(), NOW, nowElapsedMs, real, false).spatialMode());
        assertGeometryCleared(alertWithSpatial);
        assertFieldsEqual(alertBaseline, alertWithSpatial);

        DirectTbtFrame destination = navigation(15, 99);
        Map<Integer, Object> destinationBaseline = road(DirectTbtPayload.prepare(
                destination, options(), NOW).build(0));
        assertGeometryCleared(destinationBaseline); // The diagnostic/legacy path stays unchanged.
        Map<Integer, Object> destinationReal = road(DirectTbtPayload.prepareLive(
                destination, options(), NOW, nowElapsedMs, real, false).build(0));
        assertEquals(real.line, text(destinationReal, 30));
        assertEquals(real.longitude, (Double) destinationReal.get(19), 0);
        assertEquals(real.latitude, (Double) destinationReal.get(20), 0);
        assertEquals(real.headingDegrees, (Double) destinationReal.get(32), 0);
        assertOrdinaryFieldsEqual(destinationBaseline, destinationReal);
        assertEquals(99L, destinationReal.get(28));
        for (HudSpatialGeometry.Result unavailable : new HudSpatialGeometry.Result[]{fallback, real}) {
            Map<Integer, Object> destinationFallback = road(DirectTbtPayload.prepareLive(
                    destination, options(), NOW, real.validUntilElapsedMs, unavailable, false).build(0));
            assertSchematicGeometry(destinationFallback, 0);
            assertOrdinaryFieldsEqual(destinationBaseline, destinationFallback);
        }
        assertNoSpatialFields(road(DirectTbtPayload.prepareLive(destination, options(), NOW,
                nowElapsedMs, HudSpatialGeometry.Result.off(), false).build(0)));
        assertGeometryCleared(road(DirectTbtPayload.prepareLive(destination, options(), NOW,
                nowElapsedMs, real, true).build(0)));
        assertGeometryCleared(road(DirectTbtPayload.prepareLive(destination,
                new DirectTbtPayload.Options(false, false, false, true, true),
                NOW, nowElapsedMs, real, false).build(0)));
        assertGeometryCleared(road(DirectTbtPayload.prepareLive(destination.withAlertOverlay(
                DirectTbtFrame.AlertOverlay.active(7, 25, "Hazard", null)), options(),
                NOW, nowElapsedMs, real, false).build(0)));
    }

    @Test public void selectiveSpatialResetClearsWireGeometryAndKeepsOrdinaryFields() {
        final long nowElapsedMs = 100_000L;
        byte[] lanePng = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEakAAAAASUVORK5CYII=");
        DirectTbtFrame frame = new DirectTbtFrame(3, 3, 2, 60, "Main Street", "Continue", "",
                lanePng, lanePng, Collections.emptyList(), DirectTbtFrame.AlertOverlay.inactive());
        DirectTbtPayload.Options enabled = new DirectTbtPayload.Options(false, true, true, true, true);
        HudSpatialGeometry.Result off = HudSpatialGeometry.Result.off();

        DirectTbtPayload.Prepared reset = DirectTbtPayload.prepareLive(
                frame, enabled, NOW, nowElapsedMs, off, true);
        Map<Integer, Object> resetFields = road(reset.build(0));
        assertTrue(reset.spatialReset());
        assertEquals(HudSpatialGeometry.Mode.OFF, reset.spatialMode());
        assertEquals(0.0, (Double) resetFields.get(19), 0.0);
        assertEquals(0.0, (Double) resetFields.get(20), 0.0);
        assertEquals("", text(resetFields, 30));
        assertEquals("", text(resetFields, 31));
        assertEquals(0.0, (Double) resetFields.get(32), 0.0);
        assertArrayEquals(lanePng, (byte[]) resetFields.get(7));
        assertEquals(2L, resetFields.get(28));
        assertEquals(60L, resetFields.get(9));
        assertEquals("Main Street", text(resetFields, 10));
        Map<Integer, Object> ordinary = road(DirectTbtPayload.prepare(frame, enabled, NOW).build(0));
        assertOrdinaryFieldsEqual(ordinary, resetFields);
    }

    @Test public void spatialIdentityInvalidatesOnlyWhenGeometryContentChanges() {
        final long nowElapsedMs = 100_000L;
        NavigatorRouteData route = spatialTestRoute(nowElapsedMs);
        NavigatorRouteStore.CurrentStep step = spatialTestStep(route, nowElapsedMs);
        HudSpatialGeometry resolver = new HudSpatialGeometry(route);
        VehiclePosition firstPosition = new VehiclePosition(0.00005, 0.0005, nowElapsedMs,
                5f, 90f, 10f, 5f, false);
        DirectTbtFrame.SourceDistance distance = new DirectTbtFrame.SourceDistance(150, nowElapsedMs);
        HudSpatialGeometry.Result first = resolver.resolve(step, firstPosition, distance, nowElapsedMs);
        assertEquals(HudSpatialGeometry.Mode.REAL, first.mode);
        HudSpatialGeometry.Result repeated = resolver.resolve(step, firstPosition, distance, nowElapsedMs + 1);
        assertEquals(HudSpatialGeometry.Mode.REAL, repeated.mode);
        assertTrue(HudOutputCoordinator.sameSpatialResult(first, true, repeated, true));

        VehiclePosition moved = new VehiclePosition(0.00005, 0.00051, nowElapsedMs + 100,
                5f, 90f, 10f, 5f, false);
        HudSpatialGeometry.Result changed = resolver.resolve(step, moved,
                new DirectTbtFrame.SourceDistance(150, nowElapsedMs + 100), nowElapsedMs + 100);
        assertEquals(HudSpatialGeometry.Mode.REAL, changed.mode);
        assertNotEquals(first.identity, changed.identity);
        assertNotEquals(first.line, changed.line);
        assertFalse(HudOutputCoordinator.sameSpatialResult(first, true, changed, true));
        assertTrue(changed.usableAt(nowElapsedMs + 100));
        assertFalse(changed.usableAt(changed.validUntilElapsedMs));
        assertFalse(HudOutputCoordinator.sameSpatialResult(
                changed, changed.usableAt(nowElapsedMs + 100),
                changed, changed.usableAt(changed.validUntilElapsedMs)));
    }

    @Test public void circleGeometryUsesKnownDirectionAndClearsUnknownWithoutChangingCircleSemantics() {
        GMapsDirectManeuverMap mapper = new GMapsDirectManeuverMap();
        int[][] oemCodes = {{44, 15}, {42, 20}, {40, 18}, {36, 16}, {34, 19}, {32, 17}};
        String previous = "";
        for (int[] code : oemCodes) {
            GMapsDirectManeuverMap.Result mapped = mapper.map(code[0], 1);
            DirectTbtFrame frame = navigation(mapped.intermediate, mapped.nativeManeuver)
                    .withVehicleTbt(mapped.amapBroadcastManeuver, mapped.roundaboutExitNumber,
                            mapped.roundaboutExit);
            Map<Integer, Object> fields = road(DirectTbtPayload.prepare(frame, options(), NOW).build(0));
            assertEquals((long) code[1], fields.get(28));
            DirectTbtFrame previousCode = navigation(mapped.intermediate, 99)
                    .withVehicleTbt(mapped.amapBroadcastManeuver, mapped.roundaboutExitNumber,
                            mapped.roundaboutExit);
            Map<Integer, Object> baseline = road(DirectTbtPayload.prepare(previousCode, options(), NOW).build(0));
            baseline.put(28, (long) code[1]);
            assertFieldsEqual(baseline, fields);
            assertFalse(text(fields, 30).isEmpty());
            assertNotEquals(previous, text(fields, 30));
            previous = text(fields, 30);
            DirectTbtFrame laneInput = new DirectTbtFrame(-1, 0, 0, 0,
                    "", "", "", null, null,
                    Collections.singletonList(new DirectTbtFrame.Lane(1, 1, "S*")),
                    DirectTbtFrame.AlertOverlay.inactive());
            Map<Integer, Object> withLanes = road(DirectTbtPayload.prepare(frame.withLanesFrom(laneInput),
                    new DirectTbtPayload.Options(false, true, true, true, true), NOW).build(0));
            assertEquals((long) code[1], withLanes.get(28));
            assertEquals(text(fields, 30), text(withLanes, 30));
        }
        for (int[] code : new int[][] {{56, 99}, {46, 22}}) {
            GMapsDirectManeuverMap.Result mapped = mapper.map(code[0], 1);
            DirectTbtFrame circle = navigation(mapped.intermediate, mapped.nativeManeuver)
                    .withRoundaboutExit(mapped.roundaboutExit);
            Map<Integer, Object> fields = road(DirectTbtPayload.prepare(circle, options(), NOW).build(0));
            assertGeometryCleared(fields);
            assertEquals("Main Street", text(fields, 10));
            assertEquals(60L, fields.get(9));
            assertEquals((long) code[1], fields.get(28));
        }
    }

    @Test public void disableEndAndReplacingAlertClearGeometryAndNavigationRestoresIt() {
        DirectTbtFrame turn = navigation(3, 2);
        DirectTbtPayload.Options disabled = new DirectTbtPayload.Options(
                false, false, false, true, true, true, false);
        assertGeometryCleared(road(DirectTbtPayload.prepare(turn, disabled, NOW).build(0)));
        assertGeometryCleared(road(DirectTbtPayload.prepare(navigation(15, 99), options(), NOW).build(0)));
        assertGeometryCleared(road(DirectTbtPayload.buildClear()));
        DirectTbtFrame alerted = turn.withAlertOverlay(
                DirectTbtFrame.AlertOverlay.active(1, 100, "Camera", null));
        assertGeometryCleared(road(DirectTbtPayload.prepare(alerted, options(), NOW).build(0)));
        assertEquals("straight", DirectTbtPayload.prepare(
                alerted.withAlertOverlay(DirectTbtFrame.AlertOverlay.inactive()), options(), NOW).geometry().name);
        DirectTbtPayload.Options separate = options().withPresentation(new DirectTbtPayload.Presentation(
                0, HudPrefs.WAZE_ALERT_FIELD_EXPERIMENTAL, 0, false, -1, -1, -1, -1));
        assertEquals("straight", DirectTbtPayload.describe(alerted, separate, NOW).geometry().name);
    }

    @Test public void hudCheckTransitionsReachLiveInputsAndPreserveTheNativeCodeControl() throws Exception {
        HudCheckState state = new HudCheckState().selectMode(HudCheckState.Mode.EXTENDED)
                .withAutomatic(false).stepExtended(31);
        assertTrue(state.isGeometryCheck());
        assertEquals(state.distance(), state.liveFrame().getDistanceMeters());
        state = state.stepExtended(1).withAutomatic(true).toggleRun();
        String controlLine = null;
        int[] controlCodes = {99, 11, 99};
        int controlIndex = 0;
        while (state.isLivePipelineCheck()) {
            assertFalse(state.isGeometryCheck());
            assertEquals(10_000L, NavHudLiveSender.hudCheckIntervalMs(state));
            DirectTbtFrame frame = state.liveFrame();
            Map<Integer, Object> fields = road(DirectTbtPayload.prepare(frame, options(), NOW).build(0));
            assertEquals((long) frame.getBydManeuver(), fields.get(28));
            assertEquals((long) frame.getDistanceMeters(), fields.get(9));
            assertEquals(state.toHudState().maneuverId, frame.getBydManeuver());
            assertEquals(state.toHudState().distanceToIntersection, frame.getDistanceMeters());
            assertLiveScenarioGeometry(fields, state.extendedIndex);
            if (state.liveScenarioKey().startsWith("roundabout-native-")) {
                assertEquals(controlCodes[controlIndex++], frame.getBydManeuver());
                assertEquals(60L, fields.get(9));
                if (controlLine == null) controlLine = text(fields, 30);
                else assertEquals(controlLine, text(fields, 30));
            }
            state = state.tick();
        }
        assertEquals(3, controlIndex);
        assertEquals(0, state.extendedIndex);
        assertEquals(state.maneuverIndex, 0);
        assertEquals(state.distance(), state.liveFrame().getDistanceMeters());
        assertEquals(state.stop(), state.stop().tick());
        HudCheckState basic = state.selectMode(HudCheckState.Mode.BASIC)
                .step(HudCheckState.Field.MANEUVER, 8);
        assertEquals(17, basic.liveFrame().getBydManeuver());
        assertEquals(RoundaboutExit.Direction.RIGHT, basic.liveFrame().getRoundaboutExit().getDirection());
        assertEquals(2, basic.liveFrame().getRoundaboutExitNumber());
        for (boolean bitmap : new boolean[]{false, true}) {
            assertSchematicGeometry(road(HudCheckPayload.prepareLive(
                    basic.withManeuverBitmap(bitmap), new byte[0], new byte[0]).build(0)), 4);
        }

        // Persisted selections must still restore the same geometry/scenario after removing two probes.
        HudCheckState extended = basic.selectMode(HudCheckState.Mode.EXTENDED).withAutomatic(false);
        for (int index = 0; index < HudCheckState.extendedCount(); index++) {
            HudCheckState selected = extended.stepExtended(index);
            assertEquals(selected, HudCheckState.restore(selected.checkpoint()));
            org.json.JSONObject old = selected.checkpoint();
            old.remove("extendedCount");
            old.put("extended", index >= 23 ? index + 2 : index);
            assertEquals(selected, HudCheckState.restore(old));
        }
        for (int removed : new int[] {23, 24}) {
            org.json.JSONObject old = extended.checkpoint().put("extended", removed);
            old.remove("extendedCount");
            HudCheckState restored = HudCheckState.restore(old);
            assertTrue(restored.isGeometryCheck());
            assertSchematicGeometry(road(HudCheckPayload.prepareLive(
                    restored, new byte[0], new byte[0]).build(0)), 0);
        }
    }

    @Test public void checkSelectionsSurviveFormatsRunsAndCheckpointMigration() throws Exception {
        HudCheckState original = new HudCheckState().step(HudCheckState.Field.MANEUVER, 8)
                .withManeuverBitmap(true).withLaneBitmap(true);
        assertEquals(HudCheckState.Format.NO_PNG, original.format);
        assertEquals(HudCheckState.CodeTable.BYD, original.effectiveCodeTable());
        HudCheckState selected = original.selectBasicFormat(HudCheckState.Format.B)
                .selectCodeTable(HudCheckState.CodeTable.HUAWEI);
        assertFalse(selected.effectiveManeuverBitmap());
        assertFalse(selected.effectiveLaneBitmap());
        assertFalse(HudOutputCoordinator.sameHudCheckPayload(original, selected));
        assertFalse(HudOutputCoordinator.sameHudCheckPayload(selected,
                selected.selectCodeTable(HudCheckState.CodeTable.AMAP)));
        HudCheckState running = selected.toggleRun();
        assertEquals(selected.selectBasicFormat(HudCheckState.Format.D).toggleRun(),
                running.selectBasicFormat(HudCheckState.Format.D));
        assertEquals(selected.selectCodeTable(HudCheckState.CodeTable.BYD).toggleRun(),
                running.selectCodeTable(HudCheckState.CodeTable.BYD));
        assertTrue(running.selectMode(HudCheckState.Mode.EXTENDED).running);
        assertEquals(running, running.selectMode(HudCheckState.Mode.EXTENDED)
                .selectMode(HudCheckState.Mode.BASIC));
        assertFalse(running.selectMode(HudCheckState.Mode.SHANGHAI).running);
        assertSame(running, running.withManeuverBitmap(true));
        assertSame(running, running.withLaneBitmap(true));
        assertEquals(selected, running.stop());
        HudCheckState denza = selected.selectBasicFormat(HudCheckState.Format.D);
        assertEquals(HudCheckState.CodeTable.HUAWEI, denza.effectiveCodeTable());
        assertEquals(selected, denza.selectBasicFormat(HudCheckState.Format.B));
        HudCheckState restoredImages = denza.selectBasicFormat(HudCheckState.Format.NO_PNG);
        assertTrue(restoredImages.effectiveManeuverBitmap());
        assertTrue(restoredImages.effectiveLaneBitmap());
        for (HudCheckState.Format format : HudCheckState.Format.values()) {
            HudCheckState basic = selected.selectBasicFormat(format);
            assertEquals(HudCheckState.CodeTable.HUAWEI, basic.effectiveCodeTable());
            assertEquals(HudCheckState.CodeTable.BYD, original.selectBasicFormat(format).effectiveCodeTable());
            for (HudCheckState.CodeTable table : HudCheckState.CodeTable.values()) {
                HudCheckState changed = basic.selectCodeTable(table);
                assertEquals(table, changed.effectiveCodeTable());
                assertEquals(changed.toggleRun(), basic.toggleRun().selectCodeTable(table));
                assertEquals(changed, HudCheckState.restore(changed.checkpoint()));
                assertEquals(changed, changed.selectBasicFormat(HudCheckState.Format.A).selectBasicFormat(format));
            }
            HudCheckState extended = basic.selectMode(HudCheckState.Mode.EXTENDED);
            assertEquals(basic, extended.selectMode(HudCheckState.Mode.BASIC));
            assertEquals(basic.selectBasicFormat(HudCheckState.Format.A)
                    .selectMode(HudCheckState.Mode.EXTENDED),
                    extended.selectBasicFormat(HudCheckState.Format.A));
            assertEquals(extended, HudCheckState.restore(extended.checkpoint()));
        }
        for (boolean oldFormat : new boolean[]{false, true}) {
            org.json.JSONObject checkpoint = original.checkpoint();
            checkpoint.remove("format");
            checkpoint.remove("codeTable");
            checkpoint.put("legacyBasic", oldFormat);
            assertEquals(original, HudCheckState.restore(checkpoint));
        }
        HudCheckState lanes = original.step(HudCheckState.Field.LANES, 2);
        HudCheckState list = lanes.selectBasicFormat(HudCheckState.Format.C);
        assertEquals(lanes, list.selectBasicFormat(HudCheckState.Format.NO_PNG));
        for (int index = 0; index < 16; index++) {
            assertFalse(HudLaneModel.hasUnrepresentableSemanticDirections(list.toHudState()));
            list = list.step(HudCheckState.Field.LANES, 1);
        }
    }

    @Test public void streetTestChoicesSurviveStateChangesAndCheckpointMigration() throws Exception {
        HudCheckState original = new HudCheckState();
        assertFalse(original.streetTestDestination || original.streetTestGuidePoint
                || original.streetTestMapState || original.streetTestRoadClass);
        HudCheckState selected = original.withStreetTestDestination(true).withStreetTestGuidePoint(true)
                .withStreetTestMapState(true).withStreetTestRoadClass(true);
        HudCheckState edited = selected.withAutomatic(false).withManeuverBitmap(true)
                .withLaneBitmap(true).withTransliterate(true).step(HudCheckState.Field.STREET, 1)
                .selectCodeTable(HudCheckState.CodeTable.HUAWEI).toggleRun();
        for (HudCheckState.Format format : HudCheckState.Format.values()) {
            HudCheckState state = edited.selectBasicFormat(format);
            assertTrue(state.streetTestDestination && state.streetTestGuidePoint
                    && state.streetTestMapState && state.streetTestRoadClass);
            assertEquals(state, state.stop().toggleRun());
            assertEquals(state, state.selectMode(HudCheckState.Mode.EXTENDED).stepExtended(1)
                    .stepExtended(-1).selectMode(HudCheckState.Mode.BASIC));
            assertEquals(state.stop(), state.selectMode(HudCheckState.Mode.SHANGHAI)
                    .selectMode(HudCheckState.Mode.BASIC));
            assertEquals(state, HudCheckState.restore(state.checkpoint()));
        }
        org.json.JSONObject oldCheckpoint = selected.checkpoint();
        for (String key : new String[]{"streetTestDestination", "streetTestGuidePoint",
                "streetTestMapState", "streetTestRoadClass"}) oldCheckpoint.remove(key);
        assertEquals(original, HudCheckState.restore(oldCheckpoint));
        assertEquals(original, selected.withStreetTestDestination(false).withStreetTestGuidePoint(false)
                .withStreetTestMapState(false).withStreetTestRoadClass(false));
    }

    @Test public void streetTestChoicesReachWireAndRestoreEachSelectedFormat() {
        byte[] empty = new byte[0];
        for (HudCheckState.Format format : HudCheckState.Format.values()) {
            HudCheckState original = new HudCheckState().selectBasicFormat(format).toggleRun();
            Map<Integer, Object> baseline = road(HudCheckPayload.prepareLive(original, empty, empty).build(0));
            assertEquals("14:51", text(baseline, 26));
            HudCheckDiagnostics diagnostics = new HudCheckDiagnostics();
            for (int mask : new int[]{0, 1, 2, 4, 8, 15}) {
                HudCheckState selected = original.withStreetTestDestination((mask & 1) != 0)
                        .withStreetTestGuidePoint((mask & 2) != 0)
                        .withStreetTestMapState((mask & 4) != 0)
                        .withStreetTestRoadClass((mask & 8) != 0);
                Map<Integer, Object> expected = new HashMap<>(baseline);
                if ((mask & 1) != 0) expected.put(25, "121.482646,31.235493".getBytes(StandardCharsets.UTF_8));
                if ((mask & 2) != 0) expected.put(31, "121.47840472222222,31.228449722222223,0".getBytes(StandardCharsets.UTF_8));
                if ((mask & 4) != 0) expected.put(2, 2L);
                if ((mask & 8) != 0) expected.put(6, 7L);
                DirectTbtPayload.Prepared prepared = HudCheckPayload.prepareLive(selected, empty, empty);
                assertFieldsEqual(expected, road(prepared.build(0)));
                if (selected.streetTestMapState) assertEquals(2L, road(prepared.build(37)).get(2));
                assertEquals(mask == 0, HudOutputCoordinator.sameHudCheckPayload(original, selected));
                HudCheckState reset = selected.withStreetTestDestination(false).withStreetTestGuidePoint(false)
                        .withStreetTestMapState(false).withStreetTestRoadClass(false);
                assertFieldsEqual(baseline, road(HudCheckPayload.prepareLive(reset, empty, empty).build(0)));
                assertTrue(HudOutputCoordinator.sameHudCheckPayload(original, reset));

                // Checks formatter/dedup output only, without simulating transport delivery.
                String summary = diagnostics.changed(selected, "roadinfo", 0, "selection");
                assertNotNull(summary);
                assertTrue(summary.contains(" f2=" + expected.get(2)));
                assertTrue(summary.contains(" f6=" + (expected.containsKey(6) ? expected.get(6) : "omitted")));
                assertTrue(summary.contains(" f26=14:51"));
                for (int field : new int[]{25, 31}) {
                    String value = expected.containsKey(field) ? text(expected, field) : "omitted";
                    assertTrue(summary.contains(" f" + field + "=" + (value.isEmpty() ? "empty" : value)));
                }
                assertNull(diagnostics.changed(selected, "roadinfo", 0, "selection"));
                HudCheckState extended = selected.selectMode(HudCheckState.Mode.EXTENDED);
                HudCheckState extendedOriginal = original.selectMode(HudCheckState.Mode.EXTENDED);
                Map<Integer, Object> expectedExtended = new HashMap<>(expected);
                expectedExtended.put(26, "12:34".getBytes(StandardCharsets.UTF_8));
                assertFieldsEqual(expectedExtended,
                        road(HudCheckPayload.prepareLive(extended, empty, empty).build(0)));
                assertEquals(mask == 0,
                        HudOutputCoordinator.sameHudCheckPayload(extendedOriginal, extended));
            }
        }
    }

    @Test public void diagnosticFormatsEncodeOnlyTheirDeclaredFieldDifferences() {
        // Real encoders consume image bytes; Android rasterization is outside this check.
        byte[] image = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEakAAAAASUVORK5CYII=");
        for (int index = 0; index < 11; index++) {
            HudCheckState baseline = new HudCheckState().step(HudCheckState.Field.MANEUVER, index);
            Map<Integer, Object> nativeFields = road(HudCheckPayload.prepareLive(
                    baseline, new byte[0], new byte[0]).build(0));
            assertFalse(nativeFields.containsKey(8));
            assertEquals((long) baseline.liveFrame().getBydManeuver(), nativeFields.get(28));
            Map<Integer, Object> bitmapFields = road(HudCheckPayload.prepareLive(
                    baseline.withManeuverBitmap(true), new byte[0], image).build(0));
            assertEquals(nativeFields.get(28), bitmapFields.get(28));
            Map<Integer, Object> expectedBitmap = new HashMap<>(nativeFields);
            expectedBitmap.put(8, image);
            assertFieldsEqual(expectedBitmap, bitmapFields);
            for (HudCheckState.Format format : new HudCheckState.Format[]{
                    HudCheckState.Format.A, HudCheckState.Format.B, HudCheckState.Format.C}) {
                HudCheckState candidate = baseline.selectBasicFormat(format);
                // Deliberately supplied images must never leak into candidate list fields.
                Map<Integer, Object> actual = road(HudCheckPayload.prepareLive(candidate, image, image).build(0));
                Map<Integer, Object> expected = new HashMap<>(nativeFields);
                expected.remove(7);
                if (format != HudCheckState.Format.A) {
                    expected.put(8, new byte[]{(byte) baseline.liveNativeManeuver()});
                }
                if (format == HudCheckState.Format.C) expected.put(7, new byte[]{0, 0, 0, 0, 0});
                assertFieldsEqual(expected, actual);
                assertEquals(baseline.toHudState().maneuverId, candidate.toHudState().maneuverId);
                assertEquals(baseline.liveFrame().getAmapBroadcastManeuver(),
                        candidate.liveFrame().getAmapBroadcastManeuver());
            }
            HudCheckState denza = baseline.selectBasicFormat(HudCheckState.Format.D);
            DirectTbtPayload.Prepared prepared = HudCheckPayload.prepareLive(denza, image, image);
            Map<Integer, Object> alternate = road(prepared.build(7));
            assertEquals(new java.util.HashSet<>(Arrays.asList(2, 3, 4, 9, 10, 11, 16, 26, 27, 28)), alternate.keySet());
            assertEquals(2L, alternate.get(2));
            assertEquals(2L, alternate.get(16));
            assertEquals(12345L, alternate.get(3));
            assertEquals(1200L, alternate.get(4));
            assertEquals(60L, alternate.get(11));
            assertEquals("14:51", text(alternate, 26));
            assertEquals("20 мин", text(alternate, 27));
            assertEquals(nativeFields.get(9), alternate.get(9));
            assertEquals(nativeFields.get(28), alternate.get(28));
            assertEquals(text(nativeFields, 10), text(alternate, 10));
            alternate.put(10, "New Street".getBytes(StandardCharsets.UTF_8));
            assertFieldsEqual(alternate, road(prepared.withDisplayText("New Street").build(8)));
        }
        Map<Integer, Object> clear = road(DirectTbtPayload.buildClear());
        assertFalse(clear.containsKey(7));
        assertFalse(clear.containsKey(8));
        assertEquals(1L, clear.get(16));
    }

    @Test public void alternateTablesReachRoadInfoWithoutChangingCompanionCodes() {
        int[][] ids = {
                {11, 1, 2, 3, 5, 1, 7, 8, 17, 1, 2},
                {9, 2, 3, 4, 5, 6, 8, 19, 22, 65, 66},
                {8, 1, 2, 3, 4, 5, 7, 18, 47, 42, 41}
        };
        for (HudCheckState.CodeTable table : HudCheckState.CodeTable.values()) {
            for (int index = 0; index < ids[0].length; index++) {
                HudCheckState original = new HudCheckState().step(HudCheckState.Field.MANEUVER, index);
                for (HudCheckState.Format format : HudCheckState.Format.values()) {
                    HudCheckState state = original.selectBasicFormat(format).selectCodeTable(table);
                    Map<Integer, Object> fields = road(HudCheckPayload.prepareLive(
                            state, new byte[0], new byte[0]).build(0));
                    int expected = ids[table.ordinal()][index];
                    assertEquals((long) expected, fields.get(28));
                    if (format == HudCheckState.Format.B || format == HudCheckState.Format.C) {
                        assertArrayEquals(new byte[]{(byte) expected}, (byte[]) fields.get(8));
                    } else assertFalse(fields.containsKey(8));
                    Map<Integer, Object> baseline = road(HudCheckPayload.prepareLive(
                            original.selectBasicFormat(format), new byte[0], new byte[0]).build(0));
                    baseline.put(28, (long) expected);
                    if (format == HudCheckState.Format.B || format == HudCheckState.Format.C) {
                        baseline.put(8, new byte[]{(byte) expected});
                    }
                    assertFieldsEqual(baseline, fields);
                    assertEquals(original.toHudState().maneuverId, state.toHudState().maneuverId);
                    assertEquals(original.liveFrame().getAmapManeuver(), state.liveFrame().getAmapManeuver());
                    assertEquals(original.liveFrame().getAmapBroadcastManeuver(), state.liveFrame().getAmapBroadcastManeuver());
                }
            }
            HudCheckState extended = new HudCheckState().selectBasicFormat(HudCheckState.Format.B)
                    .selectCodeTable(table).selectMode(HudCheckState.Mode.EXTENDED).withAutomatic(false);
            for (int index = HudCheckLiveScenario.FIRST_EXTENDED_INDEX; index < HudCheckState.extendedCount(); index++) {
                HudCheckState state = extended.stepExtended(index);
                if (!state.liveFrame().getRoundaboutExit().hasDirection()) continue;
                int expected;
                if (state.liveScenarioKey().startsWith("roundabout-native-")) {
                    expected = state.liveScenarioKey().equals("roundabout-native-11") ? 11 : 99;
                } else {
                    RoundaboutExit.Direction direction = state.liveFrame().getRoundaboutExit().getDirection();
                    expected = table == HudCheckState.CodeTable.BYD
                            ? direction == RoundaboutExit.Direction.RIGHT ? 17 : direction == RoundaboutExit.Direction.STRAIGHT ? 19 : 16
                            : table == HudCheckState.CodeTable.AMAP
                            ? direction == RoundaboutExit.Direction.RIGHT ? 22 : direction == RoundaboutExit.Direction.STRAIGHT ? 23 : 21
                            : direction == RoundaboutExit.Direction.RIGHT ? 47 : direction == RoundaboutExit.Direction.STRAIGHT ? 48 : 49;
                }
                Map<Integer, Object> fields = road(HudCheckPayload.prepareLive(state, new byte[0], new byte[0]).build(0));
                assertEquals((long) expected, fields.get(28));
                assertArrayEquals(new byte[]{(byte) expected}, (byte[]) fields.get(8));
            }
        }
    }

    @Test public void extendedInheritsBasicPacketAndOverridesOnlySelectedStageFields() throws Exception {
        byte[] image = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEakAAAAASUVORK5CYII=");
        // Expected wire values of the existing scalar probes, independent of the encoder.
        Object[][] probes = {
                {26, "12:34"}, {3, 12345L, 4, 1200L, 27, "20 min"}, {3, 12345L}, {11, 60L},
                {12, 25L, 13, 300L, 14, 120L, 15, 40L, 21, 25L}, {17, 1L, 18, 120L}, {23, 1L},
                {24, "[{\"id\":\"diag\",\"lat\":31.2304,\"lon\":121.4737,\"name\":\"TEST\",\"type\":\"0101\"}]"},
                {25, "121.4737,31.2304"}, {19, 121.4737d, 20, 31.2304d}, {22, 12L},
                {30, "[[121.4737,31.2304,0],[121.4740,31.2307,0]]"},
                {31, "121.4740,31.2307,0"}, {32, 90.0d}, {33, 0.42d}
        };
        for (HudCheckState.Format format : HudCheckState.Format.values()) {
            for (boolean bitmap : new boolean[] {false, true}) {
                for (boolean laneBitmap : new boolean[] {false, true}) {
                    if (format != HudCheckState.Format.NO_PNG && (bitmap || laneBitmap)) continue;
                    HudCheckState basic = new HudCheckState().withAutomatic(false)
                            .step(HudCheckState.Field.MANEUVER, 1).step(HudCheckState.Field.LANES, 1)
                            .step(HudCheckState.Field.DISTANCE, 4).step(HudCheckState.Field.STREET, 1)
                            .step(HudCheckState.Field.TRAFFIC_LIGHT, 1).withTransliterate(true)
                            .withManeuverBitmap(bitmap).withLaneBitmap(laneBitmap)
                            .selectBasicFormat(format).selectCodeTable(HudCheckState.CodeTable.HUAWEI);
                    byte[] lanes = laneBitmap ? image : new byte[0];
                    byte[] maneuver = bitmap ? image : new byte[0];
                    Map<Integer, Object> baseline = road(HudCheckPayload.prepareLive(basic, lanes, maneuver).build(0));
                    HudCheckState extended = basic.selectMode(HudCheckState.Mode.EXTENDED);
                    for (int index = 0; index < HudCheckState.extendedCount(); index++) {
                        HudCheckState sample = extended.stepExtended(index);
                        assertEquals(index, sample.extendedIndex);
                        assertEquals(basic.trafficLightIndex, sample.trafficLightIndex);
                        assertEquals(basic.toHudState().laneString, sample.toHudState().laneString);
                        assertEquals(basic.toHudState().roadName, sample.toHudState().roadName);
                        Map<Integer, Object> fields = road(HudCheckPayload.prepareLive(sample, lanes, maneuver).build(0));
                        boolean packed = format == HudCheckState.Format.B || format == HudCheckState.Format.C;
                        assertEquals(bitmap || packed, fields.containsKey(8));
                        assertTrue(fields.containsKey(28));
                        if (format == HudCheckState.Format.NO_PNG) assertArrayEquals(lanes, (byte[]) fields.get(7));
                        else if (format == HudCheckState.Format.C) assertArrayEquals(new byte[]{1, 0, 4}, (byte[]) fields.get(7));
                        else assertFalse(fields.containsKey(7));
                        if (packed) assertArrayEquals(new byte[]{(byte) sample.liveNativeManeuver()}, (byte[]) fields.get(8));
                        Map<Integer, Object> expected = new HashMap<>(baseline);
                        if (index < probes.length) {
                            Object[] values = probes[index];
                            for (int entry = 0; entry < values.length; entry += 2) {
                                Object value = values[entry + 1];
                                expected.put((Integer) values[entry], value instanceof String
                                        ? ((String) value).getBytes(StandardCharsets.UTF_8) : value);
                            }
                        } else if (sample.isGeometryCheck()) {
                            assertSchematicGeometry(fields, index - 23);
                            for (int field : new int[] {19, 20, 30, 32}) {
                                expected.remove(field);
                                fields.remove(field);
                            }
                        } else if (sample.isLivePipelineCheck()) {
                            assertEquals((long) sample.liveFrame().getDistanceMeters(), fields.get(9));
                            if (fields.containsKey(28)) assertEquals((long) sample.liveNativeManeuver(), fields.get(28));
                            if (format == HudCheckState.Format.D) assertFalse(fields.containsKey(30));
                            else assertLiveScenarioGeometry(fields, index);
                            for (int field : new int[] {9, 28, 19, 20, 30, 31, 32}) {
                                expected.remove(field);
                                fields.remove(field);
                            }
                            if (packed) {
                                expected.remove(8);
                                fields.remove(8);
                            }
                        }
                        assertFieldsEqual(expected, fields);
                    }
                }
            }
        }
    }

    @Test public void comparisonTransitionsClearPreviousEncodingWithoutChangingTargetPackets() {
        HudCheckState bitmap = new HudCheckState()
                .withAutomatic(false).withManeuverBitmap(true)
                .withStreetTestDestination(true).withStreetTestGuidePoint(true)
                .withStreetTestMapState(true).withStreetTestRoadClass(true);
        HudCheckState nativeState = bitmap.withManeuverBitmap(false);
        assertFalse(HudCheckPayload.needsManeuverClear(null, nativeState));
        assertTrue(HudCheckPayload.needsManeuverClear(bitmap, nativeState));
        assertTrue(HudCheckPayload.needsManeuverClear(bitmap,
                nativeState.selectMode(HudCheckState.Mode.EXTENDED)));
        assertFalse(HudCheckPayload.needsManeuverClear(nativeState, nativeState));
        assertFalse(HudCheckPayload.needsManeuverClear(nativeState,
                nativeState.step(HudCheckState.Field.MANEUVER, 1)));
        assertFalse(HudCheckPayload.needsManeuverClear(nativeState,
                nativeState.selectMode(HudCheckState.Mode.EXTENDED).stepExtended(23)));
        assertFalse(HudCheckPayload.needsManeuverClear(bitmap,
                bitmap.selectMode(HudCheckState.Mode.EXTENDED)));
        assertFalse(HudCheckPayload.needsManeuverClear(nativeState, bitmap));
        for (HudCheckState.Format format : new HudCheckState.Format[]{HudCheckState.Format.A,
                HudCheckState.Format.D, HudCheckState.Format.B, HudCheckState.Format.C}) {
            assertFalse(HudCheckPayload.needsManeuverClear(bitmap, nativeState.selectBasicFormat(format)));
        }

        // Encoder input only: Android PNG rendering and transport acknowledgements are not simulated.
        byte[] blank = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEakAAAAASUVORK5CYII=");
        assertFalse(HudCheckPayload.needsComparisonClear(null, nativeState));
        assertFalse(HudCheckPayload.needsComparisonClear(bitmap, nativeState));
        assertTrue(HudCheckPayload.needsComparisonClear(bitmap,
                bitmap.selectMode(HudCheckState.Mode.EXTENDED)));
        for (HudCheckState.Format from : HudCheckState.Format.values()) {
            HudCheckState previous = bitmap.withLaneBitmap(true).selectBasicFormat(from).toggleRun();
            for (HudCheckState.Format to : HudCheckState.Format.values()) {
                HudCheckState next = previous.selectBasicFormat(to);
                assertTrue(next.running);
                assertEquals(from != to, HudCheckPayload.needsComparisonClear(previous, next));
                if (from == to) continue;
                Map<Integer, Object> reset = road(HudCheckPayload.buildComparisonClear(previous, blank));
                assertEquals(1L, reset.get(16));
                assertFalse(reset.containsKey(25));
                assertFalse(reset.containsKey(26));
                assertEquals("", text(reset, 31));
                assertEquals(255L, reset.get(6));
                assertArrayEquals(new byte[0], (byte[]) reset.get(7));
                if (from == HudCheckState.Format.NO_PNG) assertArrayEquals(blank, (byte[]) reset.get(8));
                else if (from == HudCheckState.Format.B || from == HudCheckState.Format.C) {
                    assertArrayEquals(new byte[0], (byte[]) reset.get(8));
                } else assertFalse(reset.containsKey(8));
                Map<Integer, Object> expectedReset = road(DirectTbtPayload.buildClear());
                reset.remove(7);
                reset.remove(8);
                assertFieldsEqual(expectedReset, reset);
                Map<Integer, Object> target = road(HudCheckPayload.prepareLive(next, blank, blank).build(0));
                assertEquals(2L, target.get(16));
                assertEquals((long) next.liveNativeManeuver(), target.get(28));
                if (to == HudCheckState.Format.A || to == HudCheckState.Format.D) {
                    assertFalse(target.containsKey(7));
                    assertFalse(target.containsKey(8));
                }
                assertFalse(HudCheckPayload.needsComparisonClear(null, next));
                assertFalse(HudCheckPayload.needsComparisonClear(next, next));
            }
        }
        HudCheckState table = nativeState.selectBasicFormat(HudCheckState.Format.B);
        assertFalse(HudCheckPayload.needsComparisonClear(table,
                table.selectCodeTable(HudCheckState.CodeTable.HUAWEI)));
        assertThrows(IllegalArgumentException.class, () -> HudCheckPayload.buildComparisonClear(bitmap, null));
        assertThrows(IllegalArgumentException.class, () -> HudCheckPayload.buildManeuverClear(
                nativeState, new byte[0], new byte[0]));
        for (HudCheckState selected : new HudCheckState[] {nativeState,
                nativeState.selectMode(HudCheckState.Mode.EXTENDED).stepExtended(23)}) {
            Map<Integer, Object> clear = road(HudCheckPayload.buildManeuverClear(selected, blank, blank));
            assertArrayEquals(blank, (byte[]) clear.remove(8));
            Map<Integer, Object> nativePacket = road(HudCheckPayload.prepareLive(
                    selected, blank, new byte[0]).build(0));
            assertFalse(nativePacket.containsKey(8));
            assertEquals((long) selected.liveFrame().getBydManeuver(), nativePacket.get(28));
            assertFieldsEqual(nativePacket, clear);
        }
    }

    @Test public void mapLiveChannelSelectionOmitsDisabledFieldsWithoutChangingTheRest() {
        byte[] image = java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jEakAAAAASUVORK5CYII=");
        DirectTbtFrame input = navigation(3, 2).withManeuverPng(image);
        for (boolean png : new boolean[] {false, true}) {
            for (boolean nativeCode : new boolean[] {false, true}) {
                DirectTbtPayload.Options options = new DirectTbtPayload.Options(
                        png, nativeCode, true, true, true);
                Map<Integer, Object> previous = road(DirectTbtPayload.prepare(input, options).build(0));
                Map<Integer, Object> selected = road(DirectTbtPayload.prepareDiagnostic(
                        input, options, png, nativeCode).build(0));
                assertEquals(png, selected.containsKey(8));
                assertEquals(nativeCode, selected.containsKey(28));
                if (png) assertArrayEquals(image, (byte[]) selected.get(8));
                if (nativeCode) assertEquals(2L, selected.get(28));
                previous.remove(8);
                previous.remove(28);
                selected.remove(8);
                selected.remove(28);
                assertFieldsEqual(previous, selected);
            }
        }
    }

    private static void assertLiveScenarioGeometry(Map<Integer, Object> fields, int extendedIndex)
            throws org.json.JSONException {
        // Approved scenario order: ordinary turns stay straight; circles use their calibrated exit shape.
        int[] shapes = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 4, 0, 0, 0, 3, 0, 4, 4, 4};
        assertSchematicGeometry(fields, shapes[extendedIndex - 32]);
    }

    private static void assertSchematicGeometry(Map<Integer, Object> fields, int shape)
            throws org.json.JSONException {
        // Independent wire checkpoints: first bend and endpoint of the approved N9 diagnostic shapes.
        double[][] checkpoints = {
                {121.47875502158523, 31.22862124811722, 121.4806928905369, 31.22957013567292},
                {121.47879425976342, 31.22835920007809, 121.48094919575908, 31.227858428249526},
                {121.47851058279107, 31.22878281861336, 121.47909620734897, 31.230625520092357},
                {121.47868608886587, 31.22820221516114, 121.47980934765235, 31.22655368249031},
                {121.4782975, 31.2287825, 121.47720333333334, 31.23044527777778},
                {121.47829886165337, 31.228116625831085, 121.47771323709547, 31.22627392435209},
                {121.47801518468103, 31.228540244366357, 121.47586024868536, 31.22904101619492},
                {121.47860531213303, 31.228150178683293, 121.47666744318136, 31.227201291127596},
                {121.47820413231142, 31.228749265761152, 121.47626626335975, 31.227800378205455}
        };
        assertEquals(121.47832472222223, (Double) fields.get(19), 1e-12);
        assertEquals(31.228410277777776, (Double) fields.get(20), 1e-12);
        assertEquals(57.50603485107422, (Double) fields.get(32), 1e-12);
        org.json.JSONArray points = new org.json.JSONArray(text(fields, 30));
        assertEquals(7, points.length());
        assertPoint(points.getJSONArray(0), 121.47832416666667, 31.228410277777776);
        assertPoint(points.getJSONArray(1), 121.47840472222222, 31.228449722222223);
        double[] expected = checkpoints[shape];
        assertPoint(points.getJSONArray(2), expected[0], expected[1]);
        assertPoint(points.getJSONArray(6), expected[2], expected[3]);
        for (int point = 0; point < points.length(); point++) {
            assertEquals(3, points.getJSONArray(point).length());
            assertEquals(0, points.getJSONArray(point).getDouble(2), 0);
        }
    }

    private static void assertPoint(org.json.JSONArray point, double longitude, double latitude)
            throws org.json.JSONException {
        assertEquals(longitude, point.getDouble(0), 1e-12);
        assertEquals(latitude, point.getDouble(1), 1e-12);
    }

    private static void assertOrdinaryFieldsEqual(Map<Integer, Object> expected,
            Map<Integer, Object> actual) {
        Map<Integer, Object> expectedOrdinary = new HashMap<>(expected);
        Map<Integer, Object> actualOrdinary = new HashMap<>(actual);
        for (int field : new int[] {19, 20, 30, 31, 32}) {
            expectedOrdinary.remove(field);
            actualOrdinary.remove(field);
        }
        assertFieldsEqual(expectedOrdinary, actualOrdinary);
    }

    private static void assertNoSpatialFields(Map<Integer, Object> fields) {
        for (int field : new int[] {19, 20, 30, 31, 32}) assertFalse(fields.containsKey(field));
    }

    private static HudSpatialGeometry.Result realSpatialGeometry(long nowElapsedMs) {
        NavigatorRouteData route = spatialTestRoute(nowElapsedMs);
        return new HudSpatialGeometry(route).resolve(spatialTestStep(route, nowElapsedMs),
                new VehiclePosition(0.00005, 0.0005, nowElapsedMs,
                        5f, 90f, 10f, 5f, false),
                new DirectTbtFrame.SourceDistance(150, nowElapsedMs), nowElapsedMs);
    }

    private static NavigatorRouteData spatialTestRoute(long nowElapsedMs) {
        NavigatorRouteData.Header header = new NavigatorRouteData.Header(
                "waze-5.25.0.1", 1, 1, "route", Math.max(0, nowElapsedMs - 1_000));
        return new NavigatorRouteData(header, true, true,
                new double[] {0, 0, 0, .001, .001, .001, .001, .002},
                new NavigatorRouteData.Maneuver[] {
                        new NavigatorRouteData.Maneuver("0", 0, 0, 0, -1, 11, 12,
                                "turn", "", Double.NaN, Double.NaN, 0, false)
                });
    }

    private static NavigatorRouteStore.CurrentStep spatialTestStep(
            NavigatorRouteData route, long nowElapsedMs) {
        return new NavigatorRouteStore.CurrentStep(route.header(), 1,
                Math.max(0, nowElapsedMs - 500), null, true, "0", 0, -1,
                "turn", "", null, null, 11, 12, 3, 4, "source_indices");
    }

    private static void assertFieldsEqual(Map<Integer, Object> expected, Map<Integer, Object> actual) {
        assertEquals(expected.keySet(), actual.keySet());
        for (int field : expected.keySet()) {
            if (expected.get(field) instanceof byte[]) {
                assertArrayEquals("field " + field, (byte[]) expected.get(field), (byte[]) actual.get(field));
            } else assertEquals("field " + field, expected.get(field), actual.get(field));
        }
    }

    private static DirectTbtFrame navigation(int amap, int nativeId) {
        return new DirectTbtFrame(amap, amap, nativeId, 60, "Main Street", "Continue", "",
                null, null, Collections.emptyList(), DirectTbtFrame.AlertOverlay.inactive());
    }

    private static void assertGeometryCleared(Map<Integer, Object> fields) {
        assertEquals("", text(fields, 30));
        assertEquals("", text(fields, 31));
        for (int field : new int[] {19, 20, 32}) assertEquals(0.0, (Double) fields.get(field), 0.0);
    }

    private static DirectTbtPayload.Options options() {
        return new DirectTbtPayload.Options(false, true, false, true, true, true,
                false, false, true, true, true, null).withEtaOutputMode(HudPrefs.ETA_OUTPUT_NATIVE);
    }

    private static DirectTbtFrame frame() {
        DirectTbtFrame.TravelMetrics next = new DirectTbtFrame.TravelMetrics(
                NOW + 1_200_000L, 0, 1200L, 12345L);
        return DirectTbtFrame.empty().withNavigationText("Main Street", "Turn left")
                .withTripMetrics(new DirectTbtFrame.TripMetrics(next,
                        DirectTbtFrame.TravelMetrics.unavailable()));
    }

    static String text(Map<Integer, Object> fields, int field) {
        return new String((byte[]) fields.get(field), StandardCharsets.UTF_8);
    }

    static Map<Integer, Object> road(byte[] packet) {
        return decode((byte[]) decode(packet).get(1));
    }

    private static Map<Integer, Object> decode(byte[] bytes) {
        Map<Integer, Object> result = new HashMap<>();
        int[] cursor = {0};
        while (cursor[0] < bytes.length) {
            long tag = varint(bytes, cursor);
            int field = (int) (tag >>> 3);
            assertFalse("Conflicting map-state fields", field == 2 && result.containsKey(2));
            if ((tag & 7) == 0) result.put(field, varint(bytes, cursor));
            else if ((tag & 7) == 1) {
                assertTrue(cursor[0] + 8 <= bytes.length);
                long bits = 0L;
                for (int i = 0; i < 8; i++) bits |= (bytes[cursor[0]++] & 255L) << (i * 8);
                result.put(field, Double.longBitsToDouble(bits));
            }
            else if ((tag & 7) == 2) {
                int length = Math.toIntExact(varint(bytes, cursor));
                assertTrue(length >= 0 && length <= bytes.length - cursor[0]);
                result.put(field, Arrays.copyOfRange(bytes, cursor[0], cursor[0] + length));
                cursor[0] += length;
            } else fail("Unsupported wire type: " + (tag & 7));
        }
        return result;
    }

    private static long varint(byte[] bytes, int[] cursor) {
        long result = 0L;
        for (int shift = 0; shift < 64; shift += 7) {
            assertTrue(cursor[0] < bytes.length);
            int value = bytes[cursor[0]++] & 0xff;
            result |= (long) (value & 0x7f) << shift;
            if ((value & 0x80) == 0) return result;
        }
        throw new AssertionError("Invalid varint");
    }
}
