package com.bydhud.app;

import com.bydhud.app.HudCheckTrafficLight.Dispatches;

import android.annotation.SuppressLint;
import android.app.AppOpsManager;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Handler;
import android.content.Intent;
import android.content.ComponentName;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Shell-UID implementation of the fixed BYD Instrument navigation contract. */
final class InstrumentNavigationProxyService extends IInstrumentNavigationProxy.Stub {
    private static final String TAG = "BydHudInstrumentProxy";
    private static final int FID_NAV_STATUS = 1_138_753_594;
    private static final int FID_SIMPLE_ICON = 1_139_806_224;
    private static final int FID_DUAL_ICON = 1_139_806_256;
    private static final int FID_DISTANCE = 1_139_806_232;
    private static final int FID_ROAD = 1_140_461_576;
    private static final String CLUSTER_DEBUG_PACKAGE = "com.byd.clusterdebug";
    private static final ComponentName CLUSTER_DEBUG_RECEIVER = new ComponentName(
            CLUSTER_DEBUG_PACKAGE, "com.byd.clusterdebug.BroadcastReceiverCAN");
    private static final int FID_NATIVE_ETA_DAYS = 1_139_810_340;
    private static final int FID_NATIVE_ETA_HOURS = 1_139_810_320;
    private static final int FID_NATIVE_ETA_MINUTES = 1_139_810_328;
    private static final int FID_NATIVE_ETA_UNDER_30 = 1_139_810_334;
    private static final int FID_NATIVE_ETA_DISTANCE = 1_139_810_344;
    private static final int FID_NATIVE_ETA_ARRIVAL_DAY = 1_139_838_992;
    private static final int FID_NATIVE_ETA_ARRIVAL_HOUR = 1_139_839_000;
    private static final int FID_NATIVE_ETA_ARRIVAL_MINUTE = 1_139_839_008;
    private static final int FID_NATIVE_ETA_ARRIVAL_SECOND = 1_139_839_016;
    private static final int SETTING_LANE_DISTANCE = 1_285_554_184;
    private static final int SETTING_LANE_COUNT = 1_285_554_200;
    private static final int FID_DISTANCE_TO_TRAFFIC_LIGHT = HudCheckTrafficLight.DISTANCE_FID;
    private static final String BODYWORK_CLASS =
            "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice";
    private static final int[] SETTING_LANE_STATES = {
            1_285_554_208, 1_285_554_212, 1_285_554_216, 1_285_554_220,
            1_285_554_224, 1_285_554_228, 1_285_554_232, 1_285_554_236,
            1_285_554_260, 1_285_554_264, 1_285_554_268, 1_285_554_272
    };
    private static final String INSTRUMENT_CLASS =
            "android.hardware.bydauto.instrument.BYDAutoInstrumentDevice";
    private static final String SETTING_CLASS =
            "android.hardware.bydauto.setting.BYDAutoSettingDevice";
    private static final String EVENT_VALUE_CLASS =
            "android.hardware.bydauto.BYDAutoEventValue";
    private static final String INSTRUMENT_COMMON_PERMISSION =
            "android.permission.BYDAUTO_INSTRUMENT_COMMON";
    private static final String INSTRUMENT_GET_PERMISSION =
            "android.permission.BYDAUTO_INSTRUMENT_GET";
    private static final String INSTRUMENT_SET_PERMISSION =
            "android.permission.BYDAUTO_INSTRUMENT_SET";
    private static final String SETTING_COMMON_PERMISSION =
            "android.permission.BYDAUTO_SETTING_COMMON";
    private static final String SETTING_GET_PERMISSION =
            "android.permission.BYDAUTO_SETTING_GET";
    private static final String SETTING_SET_PERMISSION =
            "android.permission.BYDAUTO_SETTING_SET";
    private static final String BODYWORK_COMMON_PERMISSION =
            "android.permission.BYDAUTO_BODYWORK_COMMON";
    private static final String BODYWORK_GET_PERMISSION =
            "android.permission.BYDAUTO_BODYWORK_GET";
    private static final String BODYWORK_SET_PERMISSION =
            "android.permission.BYDAUTO_BODYWORK_SET";
    private static final String STATISTIC_COMMON_PERMISSION =
            "android.permission.BYDAUTO_STATISTIC_COMMON";
    private static final String STATISTIC_GET_PERMISSION =
            "android.permission.BYDAUTO_STATISTIC_GET";
    private static final String STATISTIC_SET_PERMISSION =
            "android.permission.BYDAUTO_STATISTIC_SET";
    private static final String STATISTIC_CLASS =
            "android.hardware.bydauto.statistic.BYDAutoStatisticDevice";
    private static final String STATISTIC_FEATURE_IDS_CLASS =
            "android.hardware.bydauto.BYDAutoFeatureIds$Statistic";
    private static final int VENDOR_READ_ERROR = -2_147_482_648;
    private static final int EVENT_VALUE_UNSET = -999_999_999;
    private final long generation;
    private final String nonce;
    private final int allowedUid;
    private final String launchToken;
    private final int appVersionCode;
    private final Context systemContext;
    private final Object operationLock = new Object();
    private volatile InstrumentApi instrument;
    private volatile BodyworkApi bodywork;
    private Object powerDevice;
    private Method powerLevelGetter;
    private Object layoutSettingDevice;
    private Method layoutSettingReader;
    private StatisticEtaApi statisticEta;
    private boolean statisticEtaResolved;
    private boolean statisticEtaUnavailableLogged;
    private NativeSpeedApi nativeSpeed;
    private volatile IInstrumentNavigationClient client;
    private volatile boolean connected;
    private volatile int activeCapabilities;
    private final HudCheckTrafficLight.Output trafficLightOutput = new HudCheckTrafficLight.Output();
    private final boolean[] lightGroups = new boolean[HudCheckTrafficLight.INTERSECTION_COUNT + 1];
    private boolean outputSuspended;
    private boolean laneEncodingUnsupported;
    private final Handler recoveryHandler = new Handler(Looper.getMainLooper());
    private volatile boolean recoveryEnabled;
    private volatile boolean stopped;
    private IBinder.DeathRecipient clientDeath;
    private final Runnable recoverClient = this::recoverClient;
    private final ShellRecoveryCommand.RetrySchedule recoverySchedule = new ShellRecoveryCommand.RetrySchedule();
    private long recoveryEpoch;
    private int busyAttempts;
    private String lastRequestFailure = "";
    private int requestFailures;
    // registerReceiver needs an attached ApplicationThread, which app_process lacks: poll wake instead.
    private static final long WAKE_POLL_MS = 3_000L;
    private boolean watchingWake;
    private boolean interactive;
    private long suspendedMs;
    private final Runnable wakePoll = this::pollWake;

    // Registration, wake and all retry timers run on the recovery handler.
    private void restartRecovery() {
        if (stopped || connected || !recoveryEnabled) return;
        recoveryHandler.removeCallbacks(recoverClient);
        recoveryHandler.removeCallbacks(wakePoll);
        recoveryEpoch++;
        recoverySchedule.reset();
        lastRequestFailure = "";
        requestFailures = 0;
        watchingWake = readInteractive();
        if (watchingWake) recoveryHandler.postDelayed(wakePoll, WAKE_POLL_MS);
        recoveryHandler.post(recoverClient);
    }

    private void pollWake() {
        if (stopped || connected || !recoveryEnabled) return;
        boolean wasInteractive = interactive;
        long wasSuspendedMs = suspendedMs;
        watchingWake = readInteractive();
        if (!watchingWake) return;
        // Deep sleep can start before a poll sees the screen off.
        boolean slept = suspendedMs - wasSuspendedMs >= 1_000L;
        if (interactive && (!wasInteractive || slept)) {
            logRecovery("wake_observed");
            restartRecovery();
        } else {
            recoveryHandler.postDelayed(wakePoll, WAKE_POLL_MS);
        }
    }

    private boolean readInteractive() {
        try {
            interactive = systemContext.getSystemService(android.os.PowerManager.class).isInteractive();
            suspendedMs = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
            return true;
        } catch (RuntimeException error) {
            logRecovery("wake_state_unavailable " + FailureDiagnostics.format(error, "shell-recovery", "wake-state"));
            return false;
        }
    }

    private void stopRecoveryTimer() {
        recoveryHandler.removeCallbacks(recoverClient);
        recoveryHandler.post(() -> {
            if (!stopped && !connected && recoveryEnabled) return;
            recoveryEpoch++;
            recoverySchedule.reset();
            busyAttempts = 0;
            recoveryHandler.removeCallbacks(wakePoll);
            watchingWake = false;
        });
    }
    private final ShellLogcatCapture logcatCapture = new ShellLogcatCapture();
    private final ShellRecoveryCommand recoveryCommand;
    private final Object recoveryLogLock = new Object();
    private final java.util.concurrent.atomic.AtomicBoolean recoveryDiagnosticTaken =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.Map<String, java.lang.Process> workProcesses = new java.util.concurrent.ConcurrentHashMap<>();

    InstrumentNavigationProxyService(
            Context systemContext, long generation, String nonce, int allowedUid,
            String launchToken, int appVersionCode) {
        this.generation = generation;
        this.nonce = nonce;
        this.allowedUid = allowedUid;
        this.launchToken = launchToken;
        this.appVersionCode = appVersionCode;
        recoveryCommand = new ShellRecoveryCommand(10_000L, this::logRecovery, this::collectRecoveryFailure);
        this.systemContext = systemContext;
    }

    @Override
    public void connect(long requestGeneration, String requestNonce,
            IInstrumentNavigationClient requestClient) {
        enforceCaller();
        InstrumentProxyStartupLog.record(generation,
                InstrumentProxyStartupLog.Stage.CONNECT_REQUESTED,
                InstrumentProxyStartupLog.Outcome.STARTED);
        if (requestClient == null) {
            InstrumentProxyStartupLog.record(generation,
                    InstrumentProxyStartupLog.Stage.CONNECT_REJECTED,
                    InstrumentProxyStartupLog.Outcome.MISSING_CLIENT);
            return;
        }
        Bundle result;
        if (requestGeneration != generation || !nonce.equals(requestNonce)) {
            InstrumentProxyStartupLog.record(generation,
                    InstrumentProxyStartupLog.Stage.CONNECT_REJECTED,
                    InstrumentProxyStartupLog.Outcome.IDENTITY_MISMATCH);
            result = connectionResult(false, "handoff rejected");
        } else {
            try {
                synchronized (operationLock) {
                    if (stopped) return;
                    if (client != null && clientDeath != null) {
                        client.asBinder().unlinkToDeath(clientDeath, 0);
                    }
                    client = requestClient;
                    clientDeath = () -> onClientDied(requestClient);
                    requestClient.asBinder().linkToDeath(clientDeath, 0);
                }
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.OEM_INSTRUMENT,
                        InstrumentProxyStartupLog.Outcome.STARTED);
                InstrumentApi current = instrument();
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.OEM_INSTRUMENT,
                        current == null ? InstrumentProxyStartupLog.Outcome.UNAVAILABLE
                                : InstrumentProxyStartupLog.Outcome.AVAILABLE);
                int capabilities = InstrumentProxyContract.CAP_SYSTEM_CONTEXT | InstrumentProxyContract.CAP_SHELL_RUNTIME;
                Readiness fidReadiness = current == null
                        ? new Readiness(false, "Instrument API unavailable")
                        : current.probeFidReadiness();
                if (fidReadiness.ready) {
                    capabilities |= InstrumentProxyContract.CAP_DIRECT_FID;
                }
                if (current != null && current.sdkCapable()) {
                    capabilities |= InstrumentProxyContract.CAP_INSTRUMENT_SDK;
                }
                if (current != null && current.laneCapable()) {
                    capabilities |= InstrumentProxyContract.CAP_INSTRUMENT_LANES;
                }
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.OEM_BODYWORK,
                        InstrumentProxyStartupLog.Outcome.STARTED);
                BodyworkApi bodyworkApi = bodywork();
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.OEM_BODYWORK,
                        bodyworkApi == null ? InstrumentProxyStartupLog.Outcome.UNAVAILABLE
                                : InstrumentProxyStartupLog.Outcome.AVAILABLE);
                synchronized (operationLock) {
                    long identity = Binder.clearCallingIdentity();
                    try {
                        capabilities |= checkLightFeatures(bodyworkApi, fidReadiness.ready ? current : null);
                    } finally {
                        Binder.restoreCallingIdentity(identity);
                    }
                }
                activeCapabilities = capabilities;
                long nativeIdentity = Binder.clearCallingIdentity();
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.OEM_NATIVE_SPEED,
                        InstrumentProxyStartupLog.Outcome.STARTED);
                try {
                    if (nativeSpeed == null) nativeSpeed = NativeSpeedApi.open(systemContext);
                } finally {
                    Binder.restoreCallingIdentity(nativeIdentity);
                }
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.OEM_NATIVE_SPEED,
                        nativeSpeed == null
                                ? InstrumentProxyStartupLog.Outcome.UNAVAILABLE
                                : InstrumentProxyStartupLog.Outcome.AVAILABLE);
                if (nativeSpeed != null) capabilities |= InstrumentProxyContract.CAP_NATIVE_SPEED;
                activeCapabilities = capabilities;
                boolean ready = InstrumentProxyContract.hasUsableCapability(capabilities);
                if (ready) {
                    synchronized (operationLock) {
                        connected = client == requestClient && requestClient.asBinder().isBinderAlive();
                    }
                    if (connected) {
                        stopRecoveryTimer();
                        recoveryCommand.cancel("client_connected");
                        logRecovery("client_connected");
                    }
                } else {
                    InstrumentProxyStartupLog.record(generation,
                            InstrumentProxyStartupLog.Stage.CONNECT_REJECTED,
                            InstrumentProxyStartupLog.Outcome.CAPABILITIES_UNAVAILABLE);
                }
                result = connectionResult(ready, ready ? ""
                        : "Instrument capabilities unavailable: " + fidReadiness.detail);
            } catch (RemoteException error) {
                InstrumentProxyStartupLog.recordException(generation,
                        InstrumentProxyStartupLog.Stage.CONNECT_REQUESTED, error);
                result = connectionResult(
                        false, "client already dead");
            }
        }
        long identity = Binder.clearCallingIdentity();
        try {
            try {
                requestClient.onProxyConnected(generation, result);
            } catch (RemoteException ignored) {
                InstrumentProxyStartupLog.record(generation,
                        InstrumentProxyStartupLog.Stage.CALLBACK_FAILED,
                        InstrumentProxyStartupLog.Outcome.BINDER_REMOTE_EXCEPTION);
                onClientDied(requestClient);
            }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
        if (InstrumentProxyContract.isReady(result) && connected) {
            InstrumentProxyStartupLog.record(generation,
                    InstrumentProxyStartupLog.Stage.READY,
                    InstrumentProxyStartupLog.Outcome.OK);
        }
        if (!InstrumentProxyContract.isReady(result) || !connected) {
            if (!recoveryEnabled) stop("handoff rejected");
        }
    }

    private Bundle connectionResult(boolean ready, String error) {
        Bundle result = InstrumentProxyContract.connectionResult(
                ready, error, generation, nonce, Process.myPid(), Process.myUid(),
                appVersionCode, launchToken, currentProcessStartTimeTicks(),
                activeCapabilities);
        int supported = 0;
        for (int i = 0; i < lightGroups.length; i++) if (lightGroups[i]) supported |= 1 << i;
        result.putInt(InstrumentProxyContract.KEY_MANUAL_LIGHT_GROUPS, supported);
        return result;
    }

    @Override
    public void ping(long requestGeneration, long token) {
        enforceSession(requestGeneration);
        IInstrumentNavigationClient current = client;
        if (current != null) {
            long identity = Binder.clearCallingIdentity();
            try {
                try {
                    current.onProxyPong(generation, token);
                } catch (RemoteException error) {
                    onClientDied(current);
                }
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    @Override
    public Bundle readNavigationStatus(long requestGeneration) {
        enforceSession(requestGeneration);
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended) return outputSuspendedResult();
                if (!hasCapability(InstrumentProxyContract.CAP_DIRECT_FID)) {
                    return InstrumentProxyContract.operationResult(
                            Collections.emptyList(), "direct FID capability unavailable");
                }
                InstrumentApi api = instrument();
                if (api == null) throw new IllegalStateException("Instrument API unavailable");
                int status = api.readNavigationStatus();
                Bundle result = InstrumentProxyContract.operationResult(Collections.emptyList(), "");
                result.putInt(InstrumentProxyContract.KEY_NAV_STATUS, status);
                return result;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                // A failed read is not a failed navigation write or a dead Binder.
                return InstrumentProxyContract.operationResult(Collections.emptyList(),
                        FailureDiagnostics.format(failure, "navigation_status", "Instrument.get"));
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    @Override
    public Bundle sendNavigationStatus(long requestGeneration, int status) {
        enforceSession(requestGeneration);
        if (!InstrumentProxyContract.validStatus(status)) {
            throw new IllegalArgumentException("invalid navigation status");
        }
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended) return outputSuspendedResult();
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>(2);
                InstrumentApi current = instrument();
                StringBuilder navigationDetail = new StringBuilder();
                int fidIndex = -1;
                boolean statusSucceeded = false;
                if (hasCapability(InstrumentProxyContract.CAP_DIRECT_FID)) {
                    fidIndex = operations.size();
                    InstrumentProxyContract.Operation operation =
                            setFeature(FID_NAV_STATUS, status, null, true);
                    operations.add(operation);
                    statusSucceeded = succeeded(operation);
                    if (!statusSucceeded) {
                        appendNavigationDetail(navigationDetail, "status:direct-failed");
                    }
                } else {
                    appendNavigationDetail(navigationDetail, "status:direct-unavailable");
                }
                if (!statusSucceeded) {
                    if (hasCapability(InstrumentProxyContract.CAP_INSTRUMENT_SDK)) {
                        InstrumentProxyContract.Operation operation = invoke(
                                "instrument_sdk:sendAutoNaviStatus",
                                current == null ? null : current.status, status);
                        operations.add(operation);
                        statusSucceeded = succeeded(operation);
                        if (statusSucceeded && fidIndex >= 0) {
                            recoverFailedOperation(operations, fidIndex);
                            appendNavigationDetail(navigationDetail,
                                    "status:recovered-by-sdk");
                        } else if (statusSucceeded) {
                            appendNavigationDetail(navigationDetail, "status:sdk-only");
                        } else {
                            appendNavigationDetail(navigationDetail, "status:sdk-failed");
                        }
                    } else {
                        appendNavigationDetail(navigationDetail, "status:sdk-unsupported");
                    }
                }
                return finishNavigationOperations(
                        operations, statusSucceeded, navigationDetail.toString());
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    @Override
    public Bundle sendGuidance(long requestGeneration, int compatibilityProfile, int icon,
            int distanceMeters, String road,
            int[] laneDirections, int[] laneRecommendations,
            boolean includeNavigationFields) {
        enforceSession(requestGeneration);
        String roadText = road == null ? "" : road;
        if (!InstrumentProxyContract.validGuidance(compatibilityProfile,
                icon, distanceMeters, roadText, laneDirections, laneRecommendations)) {
            throw new IllegalArgumentException("invalid guidance frame");
        }
        int[] directions = laneDirections.clone();
        int[] recommendations = laneRecommendations.clone();
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended) return outputSuspendedResult();
                if (!includeNavigationFields
                        && !hasCapability(InstrumentProxyContract.CAP_INSTRUMENT_LANES)) {
                    return InstrumentProxyContract.operationResult(
                            new ArrayList<>(), "", true, "lane capability unavailable");
                }
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>(21);
                InstrumentApi current = instrument();
                boolean fieldsSucceeded = true;
                StringBuilder navigationDetail = new StringBuilder();
                if (includeNavigationFields) {
                    boolean hasDirectFid = hasCapability(InstrumentProxyContract.CAP_DIRECT_FID);
                    boolean hasSdk = hasCapability(InstrumentProxyContract.CAP_INSTRUMENT_SDK);
                    boolean simplePairSucceeded;
                    boolean roadSucceeded;
                    if (hasDirectFid) {
                        byte[] roadBytes = roadText.getBytes(StandardCharsets.UTF_16LE);
                        int simpleIconIndex = operations.size();
                        operations.add(setInt(FID_SIMPLE_ICON, icon));
                        int dualIconIndex = operations.size();
                        operations.add(setInt(FID_DUAL_ICON, icon));
                        int distanceIndex = operations.size();
                        operations.add(setInt(FID_DISTANCE, distanceMeters));
                        int roadIndex = operations.size();
                        operations.add(setBytes(FID_ROAD, roadBytes));
                        boolean simpleIconSucceeded =
                                succeeded(operations.get(simpleIconIndex));
                        boolean distanceSucceeded = succeeded(operations.get(distanceIndex));
                        simplePairSucceeded = simpleIconSucceeded && distanceSucceeded;
                        boolean dualIconSucceeded = succeeded(operations.get(dualIconIndex));
                        roadSucceeded = succeeded(operations.get(roadIndex));
                        if (!simpleIconSucceeded || !distanceSucceeded) {
                            appendNavigationDetail(navigationDetail, "simple:direct-failed");
                        }
                        if (!dualIconSucceeded) {
                            appendNavigationDetail(navigationDetail, "dual-icon:direct-failed");
                        }
                        if (!roadSucceeded) {
                            appendNavigationDetail(navigationDetail, "road:direct-failed");
                        }

                        boolean extendedIcon =
                                ManeuverCompatibilityProfile.isBaiduInstrumentIcon(icon);
                        if (!simplePairSucceeded && hasSdk) {
                            if (extendedIcon) {
                                Log.i(TAG, "guidance SDK simple fallback skipped: unsupported extended Baidu icon");
                                appendNavigationDetail(navigationDetail,
                                        "simple:sdk-skipped-extended-icon");
                            } else if (distanceMeters < 0) {
                                Log.i(TAG, "guidance SDK simple fallback skipped: negative terminal distance");
                                appendNavigationDetail(navigationDetail,
                                        "simple:sdk-skipped-negative-distance");
                            } else {
                                int sdkPairIndex = operations.size();
                                operations.add(invoke("instrument_sdk:sendSimpleGuidanceInfo",
                                        current == null ? null : current.simple,
                                        icon, distanceMeters));
                                simplePairSucceeded = succeeded(operations.get(sdkPairIndex));
                                if (simplePairSucceeded) {
                                    recoverFailedOperation(operations, simpleIconIndex);
                                    recoverFailedOperation(operations, distanceIndex);
                                    appendNavigationDetail(navigationDetail,
                                            "simple:recovered-by-sdk");
                                } else {
                                    appendNavigationDetail(navigationDetail,
                                            "simple:sdk-failed");
                                }
                            }
                        } else if (!simplePairSucceeded) {
                            appendNavigationDetail(navigationDetail,
                                    "simple:sdk-unsupported");
                        }
                        if (!roadSucceeded && hasSdk) {
                            if (roadBytes.length <= 255) {
                                int sdkRoadIndex = operations.size();
                                operations.add(invoke("instrument_sdk:sendNextPathName",
                                        current == null ? null : current.next, roadText));
                                roadSucceeded = succeeded(operations.get(sdkRoadIndex));
                                if (roadSucceeded) {
                                    recoverFailedOperation(operations, roadIndex);
                                    appendNavigationDetail(navigationDetail,
                                            "road:recovered-by-sdk");
                                } else {
                                    appendNavigationDetail(navigationDetail,
                                            "road:sdk-failed");
                                }
                            } else {
                                Log.i(TAG, "guidance SDK road fallback skipped: UTF-16LE payload exceeds 255 bytes");
                                appendNavigationDetail(navigationDetail,
                                        "road:sdk-skipped-road-length");
                            }
                        } else if (!roadSucceeded) {
                            appendNavigationDetail(navigationDetail,
                                    "road:sdk-unsupported");
                        }
                        fieldsSucceeded = simplePairSucceeded
                                && dualIconSucceeded && roadSucceeded;
                    } else if (hasSdk) {
                        appendNavigationDetail(navigationDetail, "direct-unavailable");
                        byte[] roadBytes = roadText.getBytes(StandardCharsets.UTF_16LE);
                        boolean extendedIcon =
                                ManeuverCompatibilityProfile.isBaiduInstrumentIcon(icon);
                        if (extendedIcon) {
                            simplePairSucceeded = false;
                            Log.i(TAG, "guidance SDK simple output skipped: unsupported extended Baidu icon");
                            appendNavigationDetail(navigationDetail,
                                    "simple:sdk-skipped-extended-icon");
                        } else if (distanceMeters < 0) {
                            simplePairSucceeded = false;
                            Log.i(TAG, "guidance SDK simple output skipped: negative terminal distance");
                            appendNavigationDetail(navigationDetail,
                                    "simple:sdk-skipped-negative-distance");
                        } else {
                            int sdkPairIndex = operations.size();
                            operations.add(invoke("instrument_sdk:sendSimpleGuidanceInfo",
                                    current == null ? null : current.simple,
                                    icon, distanceMeters));
                            simplePairSucceeded = succeeded(operations.get(sdkPairIndex));
                            appendNavigationDetail(navigationDetail, simplePairSucceeded
                                    ? "simple:sdk-only" : "simple:sdk-failed");
                        }
                        if (roadBytes.length <= 255) {
                            int sdkRoadIndex = operations.size();
                            operations.add(invoke("instrument_sdk:sendNextPathName",
                                    current == null ? null : current.next, roadText));
                            roadSucceeded = succeeded(operations.get(sdkRoadIndex));
                            appendNavigationDetail(navigationDetail, roadSucceeded
                                    ? "road:sdk-only" : "road:sdk-failed");
                        } else {
                            roadSucceeded = false;
                            Log.i(TAG, "guidance SDK road output skipped: UTF-16LE payload exceeds 255 bytes");
                            appendNavigationDetail(navigationDetail,
                                    "road:sdk-skipped-road-length");
                        }
                        fieldsSucceeded = simplePairSucceeded && roadSucceeded;
                    } else {
                        appendNavigationDetail(navigationDetail, "direct-unavailable");
                        appendNavigationDetail(navigationDetail, "sdk-unsupported");
                        fieldsSucceeded = false;
                    }
                }
                if (hasCapability(InstrumentProxyContract.CAP_INSTRUMENT_LANES)) {
                    int laneFirst = operations.size();
                    addLaneOperations(operations, compatibilityProfile,
                            directions, recommendations,
                            directions.length == 0 ? -1 : Math.max(0, distanceMeters));
                    boolean lanesSucceeded = succeeded(operations, laneFirst,
                            operations.size() - laneFirst);
                    fieldsSucceeded &= lanesSucceeded;
                    if (!lanesSucceeded) {
                        appendNavigationDetail(navigationDetail, "lanes:direct-failed");
                    }
                }
                return finishNavigationOperations(
                        operations, fieldsSucceeded, navigationDetail.toString());
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    @Override
    public Bundle sendClusterDebugStatus(long requestGeneration, int status) {
        enforceSession(requestGeneration);
        return dispatchClusterDebugRecords(
                java.util.Collections.singletonList(ClusterDebugPayload.navigationStatus(status)));
    }

    @Override
    public Bundle sendClusterDebugGuidance(long requestGeneration, int icon,
            int distanceMeters, String road) {
        enforceSession(requestGeneration);
        return dispatchClusterDebugRecords(
                ClusterDebugPayload.guidance(icon, distanceMeters, road));
    }

    private Bundle dispatchClusterDebugRecords(List<ClusterDebugPayload.Record> records) {
        int callerUid = Binder.getCallingUid();
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended) return outputSuspendedResult();
                List<InstrumentProxyContract.Operation> operations =
                        new ArrayList<>(records.size());
                long startedAt = SystemClock.elapsedRealtime();
                final Context shellContext;
                final String executionIdentity;
                try {
                    shellContext = checkedClusterDebugShellContext();
                    executionIdentity = describeClusterDebugIdentity(shellContext);
                } catch (Exception error) {
                    for (ClusterDebugPayload.Record record : records) {
                        operations.add(operation(clusterDebugOperationName(
                                record, systemContext, callerUid),
                                -1, startedAt,
                                "stage=identity_validation\n" + stackTrace(error)));
                    }
                    return InstrumentProxyContract.operationResult(operations,
                            "ClusterDebug identity validation failed; no broadcast was attempted",
                            false, "", "ClusterDebug dispatch not attempted; target operation data is included in each operation name");
                }

                boolean allDispatched = true;
                for (ClusterDebugPayload.Record record : records) {
                    long recordStartedAt = SystemClock.elapsedRealtime();
                    try {
                        Intent intent = new Intent(ClusterDebugPayload.ACTION)
                                .setComponent(CLUSTER_DEBUG_RECEIVER)
                                .putExtra(ClusterDebugPayload.EXTRA_NORMAL, record.normalHex);
                        shellContext.sendBroadcast(intent);
                        operations.add(operation(clusterDebugOperationName(
                                record, shellContext, callerUid),
                                0, recordStartedAt, ""));
                    } catch (RuntimeException error) {
                        allDispatched = false;
                        operations.add(operation(clusterDebugOperationName(
                                record, shellContext, callerUid),
                                -1, recordStartedAt,
                                "stage=sendBroadcast\n" + stackTrace(error)));
                    }
                }
                return InstrumentProxyContract.operationResult(operations,
                        allDispatched ? "" : "one or more ClusterDebug broadcasts failed",
                        false, "", "ClusterDebug broadcast dispatch only; receiver receipt and rendering are unverified; "
                                + executionIdentity);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    private Context checkedClusterDebugShellContext() throws Exception {
        int uid = Process.myUid();
        if (systemContext.getApplicationInfo().uid != uid
                || !"com.android.shell".equals(systemContext.getPackageName())
                || !"com.android.shell".equals(systemContext.getOpPackageName())) {
            throw new SecurityException("ClusterDebug broadcast requires a shell Context whose package and UID match the actual helper process");
        }
        AppOpsManager appOps = (AppOpsManager) systemContext.getSystemService(Context.APP_OPS_SERVICE);
        if (appOps == null) throw new SecurityException("shell AppOps identity is unavailable");
        appOps.checkPackage(uid, systemContext.getOpPackageName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            AttributionSource attributionSource = systemContext.getAttributionSource();
            String attributionTag = systemContext.getAttributionTag();
            String sourceTag = attributionSource == null
                    ? null : attributionSource.getAttributionTag();
            if (attributionSource == null || attributionSource.getUid() != uid
                    || !systemContext.getPackageName().equals(
                            attributionSource.getPackageName())
                    || (attributionTag == null ? sourceTag != null
                            : !attributionTag.equals(sourceTag))) {
                throw new SecurityException("ClusterDebug attribution source does not match the shell Context identity");
            }
        }
        String selinuxContext = currentSelinuxContext();
        if (selinuxContext == null || !selinuxContext.startsWith("u:r:shell:s0")) {
            throw new SecurityException("ClusterDebug broadcast requires shell SELinux context; actual="
                    + (selinuxContext == null ? "unknown" : selinuxContext));
        }
        ActivityInfo receiver = systemContext.getPackageManager()
                .getReceiverInfo(CLUSTER_DEBUG_RECEIVER, 0);
        if (!CLUSTER_DEBUG_PACKAGE.equals(receiver.packageName)
                || !CLUSTER_DEBUG_RECEIVER.getClassName().equals(receiver.name)
                || !receiver.enabled || receiver.applicationInfo == null
                || !CLUSTER_DEBUG_PACKAGE.equals(receiver.applicationInfo.packageName)
                || !receiver.applicationInfo.enabled || !receiver.exported) {
            throw new SecurityException("ClusterDebug receiver identity or export state changed");
        }
        if (receiver.permission != null && !receiver.permission.isEmpty()
                && systemContext.checkPermission(receiver.permission,
                        Process.myPid(), uid) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("shell process lacks the ClusterDebug receiver permission: "
                    + receiver.permission);
        }
        return systemContext;
    }

    private String describeClusterDebugIdentity(Context shellContext) throws Exception {
        String attribution = "unsupported_before_api_31";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            String tag = shellContext.getAttributionTag();
            attribution = tag == null ? "none" : tag;
        }
        ActivityInfo receiver = shellContext.getPackageManager()
                .getReceiverInfo(CLUSTER_DEBUG_RECEIVER, 0);
        String receiverPermission = receiver.permission == null
                || receiver.permission.isEmpty() ? "none" : receiver.permission;
        String receiverPermissionGrant = "none";
        if (!"none".equals(receiverPermission)) {
            receiverPermissionGrant = shellContext.checkPermission(receiver.permission,
                    Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED
                    ? "granted" : "not_granted";
        }
        return "uid=" + Process.myUid() + ";user=" + (Process.myUid() / 100_000)
                + ";package=" + shellContext.getPackageName()
                + ";opPackage=" + shellContext.getOpPackageName()
                + ";attributionTag=" + attribution
                + ";selinux=" + currentSelinuxContext()
                + ";receiver=" + receiver.packageName + "/" + receiver.name
                + ";receiverUid=" + receiver.applicationInfo.uid
                + ";receiverPermission=" + receiverPermission
                + ";receiverPermissionGrant=" + receiverPermissionGrant
                + ";appOps=checkPackage_passed";
    }

    private static String clusterDebugOperationName(
            ClusterDebugPayload.Record record, Context shellContext, int callerUid) {
        int uid = Process.myUid();
        String packageName = "unknown";
        String opPackageName = "unknown";
        if (shellContext != null) {
            try {
                packageName = shellContext.getPackageName();
            } catch (RuntimeException ignored) {
                // Keep the operation record even if diagnostic context lookup fails.
            }
            try {
                opPackageName = shellContext.getOpPackageName();
            } catch (RuntimeException ignored) {
                // Keep the operation record even if diagnostic context lookup fails.
            }
        }
        return "clusterdebug_broadcast_dispatch:" + record.name
                + "|component=" + CLUSTER_DEBUG_RECEIVER.flattenToShortString()
                + "|action=" + ClusterDebugPayload.ACTION
                + "|uid=" + uid
                + "|user=" + (uid / 100_000)
                + "|callerUid=" + callerUid
                + "|package=" + packageName
                + "|opPackage=" + opPackageName
                + "|normal=" + record.normalHex;
    }

    private static String currentSelinuxContext() throws IOException {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/attr/current"))) {
            return reader.readLine();
        }
    }

    private static String stackTrace(Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    @Override
    public Bundle sendNativeEta(long requestGeneration, int durationDays,
            int durationHours, int durationMinutes, int remainingUnder30,
            int distanceMeters, int arrivalDay, int arrivalHour,
            int arrivalMinute, int arrivalSecond, int dayPeriod) {
        enforceSession(requestGeneration);
        int[] values = {durationDays, durationHours, durationMinutes,
                remainingUnder30, distanceMeters, arrivalDay, arrivalHour,
                arrivalMinute, arrivalSecond, dayPeriod};
        if (!NativeEtaTransportPolicy.validInstrumentValues(values)) {
            throw new IllegalArgumentException("invalid native ETA values");
        }
        synchronized (operationLock) {
            if (!connected || requestGeneration != generation) {
                throw new SecurityException("inactive Instrument proxy session");
            }
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended) return outputSuspendedResult();
                if (!hasCapability(InstrumentProxyContract.CAP_DIRECT_FID)) {
                    return InstrumentProxyContract.operationResult(new ArrayList<>(),
                            "direct FID capability unavailable");
                }
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>(10);
                addNativeEtaFid(operations, FID_NATIVE_ETA_DAYS, durationDays);
                addNativeEtaFid(operations, FID_NATIVE_ETA_HOURS, durationHours);
                addNativeEtaFid(operations, FID_NATIVE_ETA_MINUTES, durationMinutes);
                addNativeEtaFid(operations, FID_NATIVE_ETA_UNDER_30, remainingUnder30);
                addNativeEtaFid(operations, FID_NATIVE_ETA_DISTANCE, distanceMeters);
                addNativeEtaFid(operations, FID_NATIVE_ETA_ARRIVAL_DAY, arrivalDay);
                addNativeEtaFid(operations, FID_NATIVE_ETA_ARRIVAL_HOUR, arrivalHour);
                addNativeEtaFid(operations, FID_NATIVE_ETA_ARRIVAL_MINUTE, arrivalMinute);
                addNativeEtaFid(operations, FID_NATIVE_ETA_ARRIVAL_SECOND, arrivalSecond);
                if (dayPeriod >= 0) operations.add(setStatisticEtaPeriod(dayPeriod));
                boolean anyFailure = false;
                boolean anySuccess = false;
                for (InstrumentProxyContract.Operation operation : operations) {
                    if (succeeded(operation)) anySuccess = true;
                    else anyFailure = true;
                }
                String error = operations.isEmpty() ? "no native ETA fields available"
                        : anyFailure && !anySuccess ? "all native ETA writes failed" : "";
                return InstrumentProxyContract.operationResult(operations, error);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    private void addNativeEtaFid(List<InstrumentProxyContract.Operation> operations,
            int featureId, int value) {
        if (value >= 0) operations.add(setInt(featureId, value));
    }

    private InstrumentProxyContract.Operation setStatisticEtaPeriod(int value) {
        long startedAt = SystemClock.elapsedRealtime();
        StatisticEtaApi current = statisticEta();
        if (current == null) {
            if (!statisticEtaUnavailableLogged) {
                statisticEtaUnavailableLogged = true;
                Log.i(TAG, "native ETA Statistic day-period unavailable: OEM feature id/API missing");
            }
            return operation("statistic_eta_period:unavailable", -1, startedAt,
                    "OEM Statistic day-period feature unavailable");
        }
        try {
            Object eventValue = current.constructor.newInstance();
            current.intField.setInt(eventValue, value);
            Object result = current.set.invoke(current.device,
                    new int[] {current.featureId}, eventValue);
            return operation("statistic_eta_period:" + current.featureId,
                    resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation("statistic_eta_period:" + current.featureId,
                    -1, startedAt, describe(error));
        }
    }

    private StatisticEtaApi statisticEta() {
        if (statisticEtaResolved) return statisticEta;
        statisticEtaResolved = true;
        statisticEta = StatisticEtaApi.open(systemContext);
        return statisticEta;
    }

    @Override
    public Bundle sendHudCheckTrafficLight(long requestGeneration, int sampleIndex) {
        enforceSession(requestGeneration);
        if (!HudCheckTrafficLight.validSampleIndex(sampleIndex)) {
            throw new IllegalArgumentException("unknown traffic-light sample");
        }
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended) return outputSuspendedResult();
                if (!connected) {
                    return InstrumentProxyContract.operationResult(new ArrayList<>(),
                            "inactive Instrument proxy session");
                }
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>(4);
                if (sampleIndex != HudCheckTrafficLight.CLEAR
                        && (!clearLiveManeuverLightIfOwned(operations) | !clearLiveCruiseLightsIfOwned(operations))) {
                    return lightResult(operations,
                            "live traffic-light ownership surrender failed before HUD Check");
                }
                boolean allSucceeded = writeManualLight(sampleIndex, operations);
                if (sampleIndex != HudCheckTrafficLight.CLEAR && !lightGroups[0]) {
                    return lightResult(operations,
                            "primary traffic-light group unavailable");
                }
                return lightResult(operations,
                        allSucceeded ? "" : "traffic-light operation failed");
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    @Override
    public Bundle sendLiveManeuverLight(long requestGeneration, int state, int direction, int digits) {
        enforceSession(requestGeneration);
        boolean clear = state == 0 && direction == 0 && digits == 0;
        if (!clear && (state < HudCheckTrafficLight.STATE_RED
                || state > HudCheckTrafficLight.STATE_YELLOW
                || (direction != HudCheckTrafficLight.DIRECTION_LEFT
                && direction != HudCheckTrafficLight.DIRECTION_RIGHT
                && direction != HudCheckTrafficLight.DIRECTION_STRAIGHT)
                || digits < 0 || digits > 255)) {
            throw new IllegalArgumentException("invalid live maneuver traffic light");
        }
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                if (outputSuspended && !clear) return outputSuspendedResult();
                if (clear && !trafficLightOutput.ownsLive(Dispatches.MANEUVER)) {
                    return InstrumentProxyContract.operationResult(new ArrayList<>(), "");
                }
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>(1);
                if (!clear && (trafficLightOutput.ownsManual() || trafficLightOutput.ownsLive(Dispatches.CRUISE))) {
                    return lightResult(operations,
                            "another writer owns the traffic-light field");
                }
                if (!connected || !hasCapability(InstrumentProxyContract.CAP_TRAFFIC_LIGHT)) {
                    return lightResult(operations,
                            "live maneuver traffic-light capability unavailable");
                }
                BodyworkApi current = bodywork();
                if (current == null || !current.trafficLightCapable()) {
                    return lightResult(operations,
                            "live maneuver Bodywork traffic light unavailable");
                }
                operations.add(setBodyworkTrafficLight(current, 0, clear
                        ? HudCheckTrafficLight.clearValues()
                        : new int[]{state, HudCheckTrafficLight.DESCRIPTION_COUNTDOWN,
                                direction, 0, digits, 0, 0}, false));
                boolean success = allOperationsSucceeded(operations);
                if (clear && success) trafficLightOutput.clearedLive(Dispatches.MANEUVER);
                return lightResult(operations,
                        success ? "" : "live maneuver traffic-light write failed");
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    private boolean clearLiveManeuverLightIfOwned(List<InstrumentProxyContract.Operation> operations) {
        if (!trafficLightOutput.ownsLive(Dispatches.MANEUVER)) return true;
        BodyworkApi current = bodywork();
        if (current == null || !current.trafficLightCapable() || !lightGroups[0]) {
            operations.add(operation("bodywork_traffic_light:clear", -1,
                    SystemClock.elapsedRealtime(), "Bodywork maneuver light unavailable during clear"));
            return false;
        }
        InstrumentProxyContract.Operation operation = setBodyworkTrafficLight(
                current, 0, HudCheckTrafficLight.clearValues(), false);
        operations.add(operation);
        if (operation.result == 0 && operation.error.isEmpty()) {
            trafficLightOutput.clearedLive(Dispatches.MANEUVER);
            return true;
        }
        Log.e(TAG, "live maneuver light cleanup result=" + operation.result
                + " error=" + operation.error);
        return false;
    }

    @Override
    public Bundle sendLiveCruiseLights(long requestGeneration, int[] values) {
        enforceSession(requestGeneration);
        if (!CruiseTrafficLight.validValues(values)) {
            throw new IllegalArgumentException("invalid live cruise traffic-light frame");
        }
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                boolean clear = CruiseTrafficLight.isClear(values);
                if (outputSuspended && !clear) return outputSuspendedResult();
                if (clear && !trafficLightOutput.ownsLive(Dispatches.CRUISE)) {
                    return InstrumentProxyContract.operationResult(new ArrayList<>(), "");
                }
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>(1);
                if (!clear && (trafficLightOutput.ownsManual() || trafficLightOutput.ownsLive(Dispatches.MANEUVER))) {
                    return lightResult(operations,
                            "another writer owns the traffic-light field");
                }
                BodyworkApi current = bodywork();
                if (!connected || !hasCapability(InstrumentProxyContract.CAP_CRUISE_LIGHT)
                        || current == null || !current.cruiseLightCapable) {
                    return lightResult(operations,
                            "live cruise Bodywork traffic light unavailable");
                }
                operations.add(setCruiseTrafficLights(current, values));
                boolean success = allOperationsSucceeded(operations);
                if (clear && success) trafficLightOutput.clearedLive(Dispatches.CRUISE);
                return lightResult(operations,
                        success ? "" : "live cruise traffic-light write failed");
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    private boolean clearLiveCruiseLightsIfOwned(List<InstrumentProxyContract.Operation> operations) {
        if (!trafficLightOutput.ownsLive(Dispatches.CRUISE)) return true;
        BodyworkApi current = bodywork();
        if (current == null || !current.cruiseLightCapable || !hasCapability(InstrumentProxyContract.CAP_CRUISE_LIGHT)) {
            operations.add(operation("bodywork_cruise_traffic_light:clear", -1,
                    SystemClock.elapsedRealtime(), "Bodywork cruise light unavailable during clear"));
            return false;
        }
        InstrumentProxyContract.Operation result = setCruiseTrafficLights(current,
                CruiseTrafficLight.clearValues());
        operations.add(result);
        if (result.result == 0 && result.error.isEmpty()) {
            trafficLightOutput.clearedLive(Dispatches.CRUISE);
            return true;
        }
        Log.e(TAG, "live cruise light cleanup result=" + result.result + " error=" + result.error);
        return false;
    }

    private Bundle lightResult(List<InstrumentProxyContract.Operation> operations, String error) {
        Bundle result = InstrumentProxyContract.operationResult(operations, error);
        result.putInt(InstrumentProxyContract.KEY_PENDING_LIGHT_GROUPS, trafficLightOutput.pending());
        return result;
    }

    @Override
    public Bundle suspendOutput(long requestGeneration) {
        return suspendOutputWithLightCleanup(requestGeneration, 0);
    }

    @Override
    public Bundle suspendOutputWithLightCleanup(long requestGeneration, int retiredGroups) {
        enforceSession(requestGeneration);
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            try {
                trafficLightOutput.inherit(retiredGroups);
                outputSuspended = true;
                List<InstrumentProxyContract.Operation> operations = new ArrayList<>();
                boolean cleared = clearLiveManeuverLightIfOwned(operations);
                describeLightCleanup(operations, 0, "maneuver");
                int start = operations.size();
                cleared &= clearLiveCruiseLightsIfOwned(operations);
                describeLightCleanup(operations, start, "cruise");
                start = operations.size();
                cleared &= writeManualLight(HudCheckTrafficLight.CLEAR, operations);
                describeLightCleanup(operations, start, "manual");
                return lightResult(operations,
                        cleared ? "" : "traffic-light output surrender failed");
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
    }

    private static void describeLightCleanup(List<InstrumentProxyContract.Operation> operations,
            int start, String mode) {
        for (int i = start; i < operations.size(); i++) {
            InstrumentProxyContract.Operation op = operations.get(i);
            if (succeeded(op)) continue;
            String device = op.name.startsWith("instrument_fid:")
                    ? "Instrument fid=0x" + Integer.toHexString(FID_DISTANCE_TO_TRAFFIC_LIGHT)
                    : "Bodywork group=" + op.name;
            operations.set(i, new InstrumentProxyContract.Operation("mode=" + mode + " device=" + device,
                    op.result, op.durationMs, op.error));
        }
    }

    @Override
    public Bundle resumeOutput(long requestGeneration) {
        enforceSession(requestGeneration);
        synchronized (operationLock) {
            outputSuspended = false;
            return InstrumentProxyContract.operationResult(new ArrayList<>(), "");
        }
    }

    @Override
    public Bundle readVehiclePower(long requestGeneration) {
        enforceSession(requestGeneration);
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            int raw = -1;
            String error = "";
            try {
                if (android.os.Process.myUid() != 2000) {
                    throw new SecurityException("vehicle power read requires shell UID");
                }
                if (powerDevice == null) {
                    Class<?> type = Class.forName(BODYWORK_CLASS);
                    powerLevelGetter = type.getMethod("getPowerLevel");
                    powerDevice = type.getMethod("getInstance", Context.class)
                            .invoke(null, new BydPermissionContext(systemContext));
                }
                raw = ((Number) powerLevelGetter.invoke(powerDevice)).intValue();
                if (raw < 0 || raw > 4) {
                    throw new IllegalStateException("invalid vehicle power level: " + raw);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                error = Log.getStackTraceString(failure);
                raw = -1;
                powerDevice = null;
                powerLevelGetter = null;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            Bundle result = InstrumentProxyContract.operationResult(new ArrayList<>(), error);
            result.putInt("vehicle_power", raw);
            return result;
        }
    }

    @Override
    public Bundle setNaviautoLayout(long requestGeneration, int requested, long deadlineElapsedMs) {
        enforceSession(requestGeneration);
        int callerUid = Binder.getCallingUid();
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            List<InstrumentProxyContract.Operation> operations = new ArrayList<>();
            int srFlag = Integer.MIN_VALUE, before = Integer.MIN_VALUE, observed = Integer.MIN_VALUE;
            String error = "";
            String stage = "admission";
            long deadline = Math.min(deadlineElapsedMs,
                    SystemClock.elapsedRealtime() + NaviautoLayout.TIMEOUT_MS);
            try {
                if (Process.myUid() != 2000) throw new SecurityException("layout requires shell UID");
                if (outputSuspended || !connected || stopped) {
                    throw new IllegalStateException("layout output suspended or inactive session");
                }
                if (requested != 1 && requested != 2 && requested != 4) {
                    throw new IllegalArgumentException("naviauto ordinary-meter operation unsupported: " + requested);
                }
                if (SystemClock.elapsedRealtime() >= deadline) throw new IllegalStateException("layout request expired");
                stage = "resolve-api";
                InstrumentApi api = instrument();
                if (api == null || api.reader == null || api.writer == null) {
                    throw new UnsupportedOperationException("Instrument layout API unavailable");
                }
                if (layoutSettingDevice == null) {
                    Class<?> type = Class.forName(SETTING_CLASS);
                    layoutSettingReader = type.getMethod("get", int[].class, Class.class);
                    layoutSettingDevice = type.getMethod("getInstance", Context.class)
                            .invoke(null, new BydPermissionContext(systemContext));
                }
                stage = "read-backend";
                long started = SystemClock.elapsedRealtime();
                srFlag = readLayoutInt(layoutSettingReader, layoutSettingDevice,
                        api.writer.intField, NaviautoLayout.READ_SR);
                operations.add(operation("layout_sr:" + srFlag, 0, started, ""));
                stage = "read-mode-before";
                started = SystemClock.elapsedRealtime();
                before = readLayoutInt(api.reader, api.device, api.writer.intField, NaviautoLayout.READ_MODE);
                operations.add(operation("layout_before:" + before, 0, started, ""));
                error = NaviautoLayout.rejection(requested, srFlag, before);
                if (error.isEmpty()) {
                    stage = "set-mode";
                    if (SystemClock.elapsedRealtime() >= deadline) throw new IllegalStateException("layout request expired before write");
                    InstrumentProxyContract.Operation write = setFeature(NaviautoLayout.SET_MODE, requested, null, true);
                    operations.add(write);
                    if (!succeeded(write)) {
                        error = "naviauto layout SET result=" + write.result + ": " + write.error;
                    } else {
                        stage = "readback";
                        started = SystemClock.elapsedRealtime();
                        do {
                            observed = readLayoutInt(api.reader, api.device, api.writer.intField, NaviautoLayout.READ_MODE);
                            if (observed == requested || !NaviautoLayout.validMode(observed)) break;
                            long remaining = deadline - SystemClock.elapsedRealtime();
                            if (remaining <= 0L) break;
                            Thread.sleep(Math.min(50L, remaining));
                        } while (SystemClock.elapsedRealtime() < deadline);
                        error = observed == requested ? "" : "naviauto layout SET accepted, readback unconfirmed: requested="
                                + requested + " observed=" + observed;
                        operations.add(operation("layout_readback:" + observed,
                                error.isEmpty() ? 0 : -1, started, error));
                    }
                }
            } catch (Exception | LinkageError failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                error = FailureDiagnostics.format(failure, "naviauto-layout", stage);
                Log.w(TAG, error);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            String detail = "requested=" + requested + " srFlag=" + srFlag + " before=" + before
                    + " observed=" + observed + " stage=" + stage + " callerUid=" + callerUid
                    + " helperUid=" + Process.myUid() + " helperUser=" + (Process.myUid() / 100000)
                    + " contextPackage=" + systemContext.getPackageName();
            Log.i(TAG, "naviauto_layout " + detail + " error=" + error);
            return InstrumentProxyContract.operationResult(operations, error, false, "", detail);
        }
    }

    private static int readLayoutInt(Method getter, Object device, Field intField, int fid)
            throws ReflectiveOperationException {
        Object event = getter.invoke(device, new int[]{fid}, Integer.TYPE);
        if (event == null) throw new IllegalStateException("layout getter returned null: " + fid);
        return intField.getInt(event);
    }

    @Override
    public Bundle nativeSpeedOperation(long requestGeneration, int operation, int value) {
        enforceSession(requestGeneration);
        if (!NativeSpeedLimitEngine.validOperation(operation, value)) {
            throw new IllegalArgumentException("invalid native speed operation");
        }
        synchronized (operationLock) {
            long identity = Binder.clearCallingIdentity();
            long startedAt = SystemClock.elapsedRealtime();
            int raw = 0;
            String error = "";
            List<InstrumentProxyContract.Operation> operations = new ArrayList<>();
            try {
                if (outputSuspended || !connected) {
                    error = "output suspended or inactive session";
                } else {
                    if (nativeSpeed == null) nativeSpeed = NativeSpeedApi.open(systemContext);
                    if (nativeSpeed == null) throw new UnsupportedOperationException("native speed API unavailable");
                    if (operation == NativeSpeedLimitEngine.READ) {
                        startedAt = SystemClock.elapsedRealtime();
                        Object event = nativeSpeed.get.invoke(nativeSpeed.adas,
                                new int[]{0x2D500020}, Integer.TYPE);
                        if (event == null) throw new UnsupportedOperationException("ADAS returned null");
                        raw = nativeSpeed.intField.getInt(event);
                        if (raw < 0) {
                            throw new UnsupportedOperationException("ADAS speed raw unsupported: " + raw);
                        }
                    } else {
                        int fid = operation == NativeSpeedLimitEngine.ROAD ? 0x4CA00050 : 0x4CA00040;
                        Object event = nativeSpeed.constructor.newInstance();
                        nativeSpeed.intField.setInt(event, value);
                        startedAt = SystemClock.elapsedRealtime();
                        Object result = nativeSpeed.set.invoke(nativeSpeed.setting, new int[]{fid}, event);
                        if (!success(result)) error = "Setting returned " + resultCode(result);
                    }
                }
            } catch (Throwable failure) {
                error = describe(failure);
                nativeSpeed = null;
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            operations.add(operation("native_speed:" + operation, error.isEmpty() ? 0 : -1, startedAt, error));
            Bundle result = InstrumentProxyContract.operationResult(operations, error);
            result.putInt("native_raw", raw);
            result.putLong("native_started", startedAt);
            result.putLong("native_finished", SystemClock.elapsedRealtime());
            return result;
        }
    }

    @Override
    public void shutdown(long requestGeneration) {
        enforceCaller();
        if (requestGeneration != generation) throw new SecurityException("stale runtime shutdown");
        stop("app shutdown");
    }

    @Override public void setRecoveryEnabled(long requestGeneration, boolean enabled) {
        enforceSession(requestGeneration);
        recoveryEnabled = enabled;
    }

    @Override public Bundle startSystemCapture(long requestGeneration, String id, String cursor,
            android.os.ParcelFileDescriptor destination) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try { return logcatCapture.start(id, cursor, destination); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public Bundle systemCaptureState(long requestGeneration, String id, boolean stop) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try { return stop ? logcatCapture.stop(id) : logcatCapture.state(); }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public Bundle registerWork(long requestGeneration, String id,
            String type, String artifactDirectory, int boot, ParcelFileDescriptor request,
            int offset, ParcelFileDescriptor[] snapshots, boolean complete) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        java.util.List<ShellWorkSnapshots.Source> sources = new java.util.ArrayList<>();
        try (ShellWorkFiles.OperationLock admission = ShellWorkFiles.lockOperation(id)) {
            Context app = shellAppContext();
            if (boot != ShellWorkEntryPoint.bootCount())
                throw new SecurityException("Shell job boot identity changed");
            if (!validWorkType(type) || id == null || !id.matches("[A-Za-z0-9_-]{1,80}"))
                throw new SecurityException("Invalid shell operation identity");
            int count = snapshots == null ? 0 : snapshots.length;
            if (count > ShellWorkSnapshots.BATCH_SIZE)
                throw new SecurityException("Shell input batch is oversized");
            File sharedRoot = ShellWorkFiles.directory(ShellWorkFiles.root(app)).getCanonicalFile();
            File artifact = ShellWorkFiles.inside(sharedRoot, artifactDirectory);
            if (!artifact.getParentFile().equals(sharedRoot)
                    || !artifact.getName().equals(type + "-" + id))
                throw new SecurityException("Invalid shell artifact location");
            org.json.JSONObject original = null;
            org.json.JSONArray declaredPaths = null;
            if (request != null) {
                if (!android.system.OsConstants.S_ISREG(android.system.Os.fstat(request.getFileDescriptor()).st_mode))
                    throw new SecurityException("Shell request must be a regular file");
                try (java.io.InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(request)) {
                    org.json.JSONObject supplied = ShellWorkFiles.readManifest(input);
                    original = supplied.getJSONObject("input");
                    declaredPaths = supplied.getJSONArray("snapshotPaths");
                }
                validateWorkInput(app, id, type, original);
            }
            File control = ShellWorkFiles.controlJob(id);
            if (new File(control, "retired.json").exists())
                throw new SecurityException("Retired operation cannot be registered again");
            File manifestFile = new File(control, "request.json");
            org.json.JSONObject manifest;
            if (manifestFile.isFile()) {
                manifest = ShellWorkFiles.readManifest(manifestFile);
                if (!id.equals(manifest.optString("id")) || !type.equals(manifest.optString("type"))
                        || allowedUid != manifest.optInt("uid", -1)
                        || appVersionCode != manifest.optInt("version", -1)
                        || !app.getApplicationInfo().sourceDir.equals(manifest.optString("apk"))
                        || boot != manifest.optInt("boot", -1)
                        || !artifact.getAbsolutePath().equals(manifest.optString("artifact"))
                        || (original != null && (!original.toString().equals(manifest.getJSONObject("input").toString())
                                || !declaredPaths.toString().equals(manifest.getJSONArray("snapshotPaths").toString()))))
                    throw new SecurityException("Operation ID is already bound to a different request");
                org.json.JSONObject state = readWorkState(control);
                String phase = state.optString("state", manifest.optString("state"));
                if (isTerminalWorkState(phase) || "RUNNING".equals(phase))
                    return registrationState(control, manifest, state);
                // A process can stop between committing the manifest and publishing its state.
                if ("REGISTERED".equals(manifest.optString("state"))) {
                    writeWorkState(control, new org.json.JSONObject().put("state", "REGISTERED")
                            .put("progress", new org.json.JSONObject().put("phase", "REGISTERED")));
                    return registrationState(control, manifest, readWorkState(control));
                }
            } else {
                if (original == null || offset != 0) throw new IOException("Shell registration request is missing");
                if (!declaredPaths.toString().equals(ShellWorkSnapshots.paths(type, original).toString()))
                    throw new SecurityException("Shell input selection changed before registration");
                if (!control.isDirectory() && !control.mkdirs()) throw new IOException("Cannot create private shell operation");
                android.system.Os.chmod(control.getPath(), 0700);
                manifest = new org.json.JSONObject().put("schema", 1).put("id", id).put("type", type)
                        .put("uid", allowedUid).put("version", appVersionCode)
                        .put("apk", app.getApplicationInfo().sourceDir).put("boot", boot)
                        .put("artifact", artifact.getAbsolutePath()).put("input", original)
                        .put("workerInput", new org.json.JSONObject(original.toString()))
                        .put("snapshotPaths", declaredPaths)
                        .put("inputFingerprints", new org.json.JSONArray()).put("nextSnapshot", 0)
                        .put("state", "REGISTERING").put("createdAt", System.currentTimeMillis());
                ShellWorkFiles.write(manifestFile, manifest);
                writeWorkState(control, new org.json.JSONObject().put("state", "REGISTERING")
                        .put("progress", new org.json.JSONObject().put("phase", "COPYING")));
            }
            if (count == 0 && !complete) return registrationState(control, manifest, readWorkState(control));
            for (ParcelFileDescriptor snapshot : snapshots == null ? new ParcelFileDescriptor[0] : snapshots) {
                if (snapshot == null) throw new SecurityException("Missing shell input descriptor");
                android.system.StructStat stat = android.system.Os.fstat(snapshot.getFileDescriptor());
                if (!android.system.OsConstants.S_ISREG(stat.st_mode) || stat.st_size < 0)
                    throw new SecurityException("Shell input must be a regular file");
                sources.add(new ShellWorkSnapshots.Source(new ParcelFileDescriptor.AutoCloseInputStream(snapshot), stat.st_size));
            }
            org.json.JSONObject cursor = ShellWorkSnapshots.append(control, manifest, offset, sources, complete);
            String stage = new File(control, "cancel").exists() ? "CANCELLED" : cursor.getString("state");
            writeWorkState(control, new org.json.JSONObject().put("state", stage)
                    .put("progress", new org.json.JSONObject().put("phase", complete ? "REGISTERED" : "COPYING")
                            .put("files", cursor.getInt("nextSnapshot"))));
            return registrationState(control, manifest, readWorkState(control));
        } catch (Exception error) {
            throw shellWorkFailure(error, "register-work",
                    "offset=" + offset + ", complete=" + complete);
        } finally {
            for (ShellWorkSnapshots.Source source : sources) try { source.input.close(); } catch (IOException ignored) { }
            if (request != null) try { request.close(); } catch (IOException ignored) { }
            closeDescriptors(snapshots);
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override public Bundle workState(long requestGeneration, String id) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try {
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,80}"))
                throw new SecurityException("Invalid shell operation ID");
            File control = ShellWorkFiles.controlJob(id);
            org.json.JSONObject request = ShellWorkFiles.readManifest(new File(control, "request.json"));
            if (!id.equals(request.optString("id")) || request.optInt("uid", -1) != allowedUid
                    || request.optInt("version", -1) != appVersionCode)
                throw new SecurityException("Trusted shell operation identity mismatch");
            org.json.JSONObject state = readWorkState(control);
            java.lang.Process worker = workProcesses.get(id);
            int currentBoot = ShellWorkEntryPoint.bootCount();
            if (!isTerminalWorkState(state.optString("state"))
                    && request.optInt("boot", -1) != currentBoot) {
                finishInterruptedWork(control, request);
                state = readWorkState(control);
            } else if ("RUNNING".equals(state.optString("state"))
                    // A launched process can still be starting before it acquires owner.lock.
                    && (worker == null ? !awaitingWorkStart(state) : !worker.isAlive())) {
                finishInterruptedWork(control, request);
                state = readWorkState(control);
            }
            return stateBundle(control, state);
        } catch (Exception error) {
            throw shellWorkFailure(error, "work-state", "read");
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public synchronized void completeWorkSign(long requestGeneration, String id,
            String requestId, boolean ok, String detail) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try {
            File control = ShellWorkFiles.controlJob(id);
            org.json.JSONObject sign = ShellWorkFiles.read(new File(control, "sign-request.json"));
            if (!requestId.equals(sign.optString("id")))
                throw new SecurityException("Signing request identity mismatch");
            File response = new File(control, "sign-response-" + requestId + ".json");
            if (response.isFile()) {
                org.json.JSONObject prior = ShellWorkFiles.read(response);
                if (!requestId.equals(prior.optString("id")) || ok != prior.optBoolean("ok"))
                    throw new SecurityException("Conflicting signing completion");
                return;
            }
            ShellWorkFiles.write(response, new org.json.JSONObject().put("id", requestId)
                    .put("ok", ok).put("detail", detail == null ? "" : detail));
        } catch (Exception error) {
            throw shellWorkFailure(error, "complete-work-sign", "persist-response");
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public void launchWork(long requestGeneration, String id) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try (ShellWorkFiles.OperationLock admission = ShellWorkFiles.lockOperation(id)) {
            Context app = shellAppContext();
            File control = ShellWorkFiles.controlJob(id);
            org.json.JSONObject request = ShellWorkFiles.readManifest(new File(control, "request.json"));
            if (!id.equals(request.optString("id")) || request.optInt("uid", -1) != allowedUid
                    || request.optInt("version", -1) != appVersionCode
                    || !request.optString("apk").equals(app.getApplicationInfo().sourceDir))
                throw new SecurityException("Shell job owner changed");
            workProcesses.entrySet().removeIf(entry -> !entry.getValue().isAlive());
            java.lang.Process existing = workProcesses.get(id);
            if (existing != null && existing.isAlive()) return;
            org.json.JSONObject state = readWorkState(control);
            String phase = state.optString("state");
            if ("UNCERTAIN".equals(phase))
                throw new IOException("Shell operation state is UNCERTAIN; worker launch was not replayed");
            if (isTerminalWorkState(phase)) return;
            if (!"REGISTERED".equals(request.optString("state")))
                throw new IOException("Shell input registration is incomplete");
            if ("RUNNING".equals(phase) || new File(control, "started.json").exists()) {
                if (!awaitingWorkStart(state))
                    finishInterruptedWork(control, request);
                return;
            }
            File artifact = ShellWorkFiles.inside(ShellWorkFiles.root(app), request.getString("artifact"));
            if (!artifact.getParentFile().equals(ShellWorkFiles.root(app).getCanonicalFile()))
                throw new SecurityException("Invalid shell artifact directory");
            writeWorkState(control, new org.json.JSONObject().put("id", id).put("state", "RUNNING")
                    .put("startupDeadlineElapsedMs", android.os.SystemClock.elapsedRealtime() + 15_000L)
                    .put("progress", new org.json.JSONObject().put("phase", "STARTING")));
            ProcessBuilder builder = new ProcessBuilder("/system/bin/app_process", "/system/bin",
                    ShellWorkEntryPoint.class.getName(), id);
            builder.environment().put("CLASSPATH", app.getApplicationInfo().sourceDir);
            builder.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(
                    new File(control, "worker.log")));
            try { workProcesses.put(id, builder.start()); }
            catch (IOException error) {
                writeWorkState(control, new org.json.JSONObject().put("id", id).put("state", "FAILED")
                        .put("result", new org.json.JSONObject().put("ok", false)
                                .put("error", "Cannot start shell worker")
                                .put("diagnostic", FailureDiagnostics.formatBounded(
                                        error, "launch-work", "app_process-start", 24 * 1024))));
                throw error;
            }
        } catch (Exception error) {
            throw shellWorkFailure(error, "launch-work", "start");
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override public boolean cancelWork(long requestGeneration, String id,
            boolean resetAnyMockGps) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try (ShellWorkFiles.OperationLock admission = ShellWorkFiles.lockOperation(id)) {
            File control = ShellWorkFiles.controlJob(id);
            org.json.JSONObject request = ShellWorkFiles.readManifest(new File(control, "request.json"));
            if (!id.equals(request.optString("id")) || request.optInt("uid", -1) != allowedUid)
                throw new SecurityException("Shell operation owner changed");
            org.json.JSONObject workState = readWorkState(control);
            String phase = workState.optString("state");
            if (isTerminalWorkState(phase)) return true;
            if ("UNCERTAIN".equals(phase))
                throw new IOException("Cancellation cannot replace an uncertain worker result: "
                        + workState.optJSONObject("result"));
            if (resetAnyMockGps) {
                org.json.JSONObject input = request.optJSONObject("input");
                if (!"RUNNING".equals(workState.optString("state"))
                        || !"shanghai".equals(request.optString("type"))
                        || input == null || "cleanup".equals(input.optString("action")))
                    throw new SecurityException("Reset-any is only valid for an active Shanghai route");
                File resetAny = new File(control, "reset-any");
                if (!resetAny.exists()) ShellWorkFiles.write(resetAny,
                        new org.json.JSONObject().put("id", id));
            }
            File cancel = new File(control, "cancel");
            if (!cancel.exists()) ShellWorkFiles.write(cancel, new org.json.JSONObject().put("id", id));
            java.lang.Process process = workProcesses.get(id);
            if (process == null || !process.isAlive()) {
                org.json.JSONObject observedState = readWorkState(control);
                String observed = observedState.optString("state");
                if (isTerminalWorkState(observed)) return true;
                if ("UNCERTAIN".equals(observed))
                    throw new IOException("Cancellation cannot replace an uncertain worker result: "
                            + observedState.optJSONObject("result"));
                if (!"RUNNING".equals(observed)) {
                    writeWorkState(control, new org.json.JSONObject().put("id", id).put("state", "CANCELLED")
                            .put("result", new org.json.JSONObject().put("ok", false).put("cancelled", true)
                                    .put("error", "Cancelled before worker launch")));
                    return true;
                }
                throw new IOException("Cancellation was requested, but the worker process is not attached; state="
                        + observed);
            }
            if ("shanghai".equals(request.optString("type"))) return true;
            process.destroyForcibly();
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IOException("Cancellation was requested, but the shell worker did not exit within 5 seconds");
            }
            // A completed worker may still be retiring copies when cancellation arrives.
            org.json.JSONObject completedState = readWorkState(control);
            String completed = completedState.optString("state");
            if (isTerminalWorkState(completed)) return true;
            if ("UNCERTAIN".equals(completed))
                throw new IOException("Cancellation cannot replace an uncertain worker result: "
                        + completedState.optJSONObject("result"));
            writeWorkState(control, new org.json.JSONObject().put("id", id).put("state", "CANCELLED")
                    .put("result", new org.json.JSONObject().put("ok", false).put("cancelled", true)
                            .put("error", "Cancelled by operation owner")));
            return true;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw shellWorkFailure(error, "cancel-work", "process-wait");
        } catch (Exception error) {
            throw shellWorkFailure(error, "cancel-work", "control");
        }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    private static IllegalStateException shellWorkFailure(Throwable failure,
            String operation, String stage) {
        Log.e(TAG, FailureDiagnostics.format(failure, operation, stage));
        return new IllegalStateException(FailureDiagnostics.formatBounded(
                failure, operation, stage, 24 * 1024), failure);
    }

    @Override public Bundle retireExportArtifacts(long requestGeneration, String requestJson) {
        enforceSession(requestGeneration);
        long identity = Binder.clearCallingIdentity();
        try {
            if (requestJson == null || requestJson.getBytes(StandardCharsets.UTF_8).length > 256 * 1024)
                throw new IOException("cleanup_batch_oversized");
            org.json.JSONArray results = ShellExportCleanup.run(shellAppContext(), allowedUid,
                    appVersionCode, new org.json.JSONObject(requestJson), workProcesses);
            Bundle reply = new Bundle();
            reply.putInt("schema", 1);
            reply.putString("results", results.toString());
            return reply;
        } catch (Exception error) {
            throw shellWorkFailure(error, "retire-export-artifacts", "cleanup");
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    private Context shellAppContext() throws Exception {
        if (Process.myUid() != 2000) throw new SecurityException("Shell runtime owner required");
        Context app = systemContext.createPackageContext("com.bydhud.app", Context.CONTEXT_IGNORE_SECURITY);
        if (app.getApplicationInfo().uid != allowedUid
                || app.getPackageManager().getPackageInfo("com.bydhud.app", 0).versionCode != appVersionCode)
            throw new SecurityException("Shell app installation changed");
        return app;
    }

    private static boolean validWorkType(String type) {
        return "patch".equals(type) || "log".equals(type) || "configuration".equals(type)
                || "upload".equals(type) || "shanghai".equals(type);
    }

    private static void validateWorkInput(Context app, String id, String type, org.json.JSONObject input)
            throws Exception {
        File shared = ShellWorkFiles.root(app).getCanonicalFile();
        File transactions = new File(shared, "transactions").getCanonicalFile();
        File cache = new File(shared, "patch-cache").getCanonicalFile();
        if ("patch".equals(type)) {
            NavigatorPatchStore.Profile profile = NavigatorPatchStore.Profile.fromId(input.optString("profile"));
            if (profile == null || !input.optString("operation").matches("[A-Za-z0-9_-]{1,100}"))
                throw new SecurityException("Invalid patch operation identity");
            int command = input.optInt("command", -1);
            if (command != NavigatorPatchWorkerClient.MSG_SCAN
                    && command != NavigatorPatchWorkerClient.MSG_PREPARE)
                throw new SecurityException("Invalid patch command");
            String source = input.optString("source");
            if (input.optBoolean("directory")) {
                File sourceSet = ShellWorkFiles.ownedPath(transactions, source);
                if (!sourceSet.isDirectory() || !isApkSetDirectory(sourceSet))
                    throw new SecurityException("Invalid nested APK-set inspection path");
            } else if (!source.isEmpty()) {
                // Source bytes arrive via a Binder file descriptor and are replaced by a shell-only copy.
                if (new File(source).isDirectory()) throw new SecurityException("Patch source must be a file");
            }
            String output = input.optString("output");
            if (!output.isEmpty()) {
                boolean installedInspection = command == NavigatorPatchWorkerClient.MSG_SCAN
                        && !input.optBoolean("directory") && source.isEmpty()
                        && input.optString("transaction").isEmpty();
                ShellWorkFiles.patchInspectionOutput(cache, profile.id, installedInspection, output);
            }
            String transaction = input.optString("transaction");
            if (command == NavigatorPatchWorkerClient.MSG_PREPARE) {
                File tx = ShellWorkFiles.ownedPath(transactions, transaction);
                if (!tx.getParentFile().equals(transactions) || !tx.getName().matches("tx-[A-Za-z0-9-]+"))
                    throw new SecurityException("Invalid patch transaction path");
            } else if (!transaction.isEmpty()) throw new SecurityException("Unexpected patch transaction path");
        } else if ("upload".equals(type)) {
            if (!input.optString("operation").matches("[A-Za-z0-9_-]{1,100}")
                    || input.optJSONArray("days") == null)
                throw new SecurityException("Invalid upload descriptor");
        } else if ("log".equals(type)) {
            if (input.optJSONArray("sources") == null || input.optJSONArray("days") == null)
                throw new SecurityException("Invalid log export descriptor");
        } else if ("shanghai".equals(type)) {
            String action = input.optString("action", "route");
            if (!"route".equals(action) && !"reset".equals(action)
                    && !"cleanup".equals(action))
                throw new SecurityException("Invalid Shanghai action");
            if ("route".equals(action) && !id.equals(input.optString("id")))
                throw new SecurityException("Shanghai route identity mismatch");
            String evidence = input.optString("evidence");
            if ("route".equals(action) && evidence.isEmpty())
                throw new SecurityException("Shanghai route evidence path is missing");
            if (!evidence.isEmpty()) {
                File external = ShellWorkFiles.externalFiles(app);
                if (external == null) throw new IOException("Shanghai evidence storage unavailable");
                int user = app.getApplicationInfo().uid / 100000;
                File publicRoot = new File("/storage/emulated/" + user + "/Documents/"
                        + NavigationLogStorage.ROOT_DIR);
                ShellWorkFiles.shanghaiEvidence(publicRoot,
                        new File(external, NavigationLogStorage.ROOT_DIR),
                        input.optString("day"), id, evidence);
            }
        }
    }

    private static Bundle registrationState(File control, org.json.JSONObject manifest, org.json.JSONObject state) throws Exception {
        Bundle bundle = new Bundle();
        bundle.putString("state", state.optString("state", manifest.optString("state")));
        bundle.putInt("next_snapshot", ShellWorkSnapshots.progress(control, manifest).getInt("nextSnapshot"));
        return bundle;
    }

    private static org.json.JSONObject readWorkState(File control) throws IOException {
        return ShellWorkFiles.read(new File(control, "state.json"));
    }

    static void writeWorkState(File control, org.json.JSONObject state) throws IOException {
        ShellWorkFiles.write(new File(control, "state.json"), state);
    }

    private static Bundle stateBundle(File control, org.json.JSONObject state) throws Exception {
        Bundle bundle = new Bundle();
        bundle.putString("state", state.optString("state", "REGISTERED"));
        bundle.putString("progress_json", state.optJSONObject("progress") == null ? "{}"
                : state.getJSONObject("progress").toString());
        bundle.putString("result_json", state.optJSONObject("result") == null ? "{}"
                : state.getJSONObject("result").toString());
        org.json.JSONObject request = ShellWorkFiles.read(new File(control, "sign-request.json"));
        String signId = request.optString("id");
        bundle.putString("sign_request_json", !signId.isEmpty()
                && !new File(control, "sign-response-" + signId + ".json").isFile()
                ? request.toString() : "{}");
        return bundle;
    }

    private static void deletePrivateTree(File target, File privateRoot) throws IOException {
        File candidate = ShellWorkFiles.ownedPath(privateRoot, target.getPath());
        File[] children = candidate.listFiles();
        if (children != null) for (File child : children) deletePrivateTree(child, privateRoot);
        if (!candidate.delete()) throw new IOException("Cannot reset private shell snapshot");
    }

    private static void finishInterruptedWork(File control, org.json.JSONObject request) throws Exception {
        try (java.io.RandomAccessFile owner = new java.io.RandomAccessFile(new File(control, "owner.lock"), "rw");
             java.nio.channels.FileLock lock = owner.getChannel().tryLock()) {
            if (lock == null || isTerminalWorkState(readWorkState(control).optString("state"))) return;
            org.json.JSONObject result = new org.json.JSONObject().put("ok", false)
                    .put("cleanupPending", "shanghai".equals(request.optString("type")))
                    .put("error", "Shell worker exited before returning a result; operation was not replayed");
            if ("shanghai".equals(request.optString("type")))
                ShellShanghaiRoute.retainCoverage(control, result);
            writeWorkState(control, new org.json.JSONObject().put("id", request.optString("id"))
                    .put("state", "INTERRUPTED")
                    .put("result", result));
        } catch (java.nio.channels.OverlappingFileLockException anotherStatusRead) {
            // Another status reader owns the interruption decision.
        }
    }

    private static boolean awaitingWorkStart(org.json.JSONObject state) {
        org.json.JSONObject progress = state.optJSONObject("progress");
        // A restarted proxy has no Process handle while the child is still initializing.
        return progress != null && "STARTING".equals(progress.optString("phase"))
                && android.os.SystemClock.elapsedRealtime() < state.optLong("startupDeadlineElapsedMs");
    }

    static boolean isTerminalWorkState(String state) {
        return "SUCCEEDED".equals(state) || "FAILED".equals(state)
                || "CANCELLED".equals(state) || "INTERRUPTED".equals(state);
    }

    private static boolean isApkSetDirectory(File directory) {
        String name = directory.getName();
        File transaction = directory.getParentFile();
        return ("patched-set".equals(name) || "source-set".equals(name)
                || "map-candidate-set".equals(name)) && transaction != null
                && transaction.getName().matches("tx-[A-Za-z0-9-]+")
                && transaction.getParentFile() != null
                && transaction.getParentFile().getName().equals("transactions")
                && new File(directory, "members").isDirectory();
    }

    private static void closeDescriptors(ParcelFileDescriptor[] descriptors) {
        if (descriptors == null) return;
        for (ParcelFileDescriptor descriptor : descriptors)
            if (descriptor != null) try { descriptor.close(); } catch (IOException ignored) { }
    }


    private static Bundle outputSuspendedResult() {
        return InstrumentProxyContract.operationResult(new ArrayList<>(),
                "stock Shanghai test owns navigation output");
    }

    private void enforceSession(long requestGeneration) {
        enforceCaller();
        if (!connected || requestGeneration != generation) {
            throw new SecurityException("inactive Instrument proxy session");
        }
    }

    private void enforceCaller() {
        if (Binder.getCallingUid() != allowedUid) {
            throw new SecurityException("unexpected Instrument proxy caller");
        }
    }

    private InstrumentProxyContract.Operation setInt(int featureId, int value) {
        return setFeature(featureId, value, null);
    }

    private InstrumentProxyContract.Operation setBytes(int featureId, byte[] bytes) {
        return setFeature(featureId, 0, bytes == null ? new byte[0] : bytes);
    }

    private void addLaneOperations(List<InstrumentProxyContract.Operation> operations,
            int compatibilityProfile, int[] directions, int[] recommendations,
            int distanceMeters) {
        boolean baidu = compatibilityProfile == ManeuverCompatibilityProfile.BAIDU;
        InstrumentLaneEncoding.Encoding encoded = InstrumentLaneEncoding.encode(
                compatibilityProfile, directions, recommendations);
        if (baidu && !encoded.issue.isEmpty()) {
            if (!laneEncodingUnsupported) {
                Log.w(TAG, "Baidu Instrument lanes cleared: " + encoded.issue);
            }
            laneEncodingUnsupported = true;
        } else {
            laneEncodingUnsupported = false;
        }

        InstrumentApi current = instrument();
        if (current != null && current.settingWriter != null) {
            operations.add(setSettingInt(SETTING_LANE_COUNT, encoded.laneCount()));
            if (!baidu) {
                for (int index = 0; index < SETTING_LANE_STATES.length; index++) {
                    operations.add(setSettingInt(SETTING_LANE_STATES[index],
                            index < directions.length ? directions[index] : 255));
                }
                operations.add(setSettingInt(SETTING_LANE_DISTANCE, distanceMeters));
            }
        }
        operations.add(setInstrumentLaneBatch(encoded.featureIds, encoded.values));
    }

    private InstrumentProxyContract.Operation setSettingInt(int featureId, int value) {
        long startedAt = SystemClock.elapsedRealtime();
        InstrumentApi current = instrument();
        DirectWriter writer = current == null ? null : current.settingWriter;
        String name = "setting_fid:" + featureId;
        if (writer == null) return operation(name, -1, startedAt, "unavailable");
        try {
            Object eventValue = writer.constructor.newInstance();
            writer.intField.setInt(eventValue, value);
            Object result = writer.set.invoke(writer.device, new int[]{featureId}, eventValue);
            return operation(name, resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation(name, -1, startedAt, describe(error));
        }
    }

    private InstrumentProxyContract.Operation setBodyworkTrafficLight(
            BodyworkApi current, int intersection, int[] values, boolean manual) {
        long startedAt = SystemClock.elapsedRealtime();
        String name = "bodywork_traffic_light:" + (intersection + 1);
        try {
            Object eventValue = current.writer.constructor.newInstance();
            current.writer.intArrayField.set(eventValue, values.clone());
            int[] selectors = HudCheckTrafficLight.selectors(intersection);
            if (manual) trafficLightOutput.dispatched(intersection);
            else trafficLightOutput.dispatchedLive(Dispatches.MANEUVER);
            Object result = current.writer.set.invoke(current.writer.device, selectors, eventValue);
            return operation(name, resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation(name, -1, startedAt,
                    FailureDiagnostics.format(error, "traffic-light", "bodywork-navigation-write"));
        }
    }

    private InstrumentProxyContract.Operation setCruiseTrafficLights(BodyworkApi current, int[] values) {
        long startedAt = SystemClock.elapsedRealtime();
        try {
            Object event = current.writer.constructor.newInstance();
            current.writer.intArrayField.set(event, values.clone());
            int[] selectors = CruiseTrafficLight.SELECTORS.clone();
            trafficLightOutput.dispatchedLive(Dispatches.CRUISE);
            Object result = current.writer.set.invoke(current.writer.device, selectors, event);
            return operation("bodywork_cruise_traffic_light", resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation("bodywork_cruise_traffic_light", -1, startedAt,
                    FailureDiagnostics.format(error, "traffic-light", "bodywork-cruise-write"));
        }
    }

    private static boolean allOperationsSucceeded(
            List<InstrumentProxyContract.Operation> operations) {
        boolean allSucceeded = !operations.isEmpty();
        for (InstrumentProxyContract.Operation operation : operations) {
            if (!succeeded(operation)) {
                allSucceeded = false;
                break;
            }
        }
        return allSucceeded;
    }

    private InstrumentProxyContract.Operation setInstrumentLaneBatch(
            int[] featureIds, int[] values) {
        long startedAt = SystemClock.elapsedRealtime();
        InstrumentApi current = instrument();
        DirectWriter writer = current == null ? null : current.writer;
        String name = "instrument_lane:sendLaneGuidanceInfo";
        if (writer == null || writer.intArrayField == null) {
            return operation(name, -1, startedAt, "unavailable");
        }
        try {
            Object eventValue = writer.constructor.newInstance();
            writer.intArrayField.set(eventValue, values);
            Object result = writer.set.invoke(writer.device, featureIds, eventValue);
            return operation(name, resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation(name, -1, startedAt, describe(error));
        }
    }

    private InstrumentProxyContract.Operation setFeature(
            int featureId, int intValue, byte[] bytes) {
        return setFeature(featureId, intValue, bytes, false);
    }

    private InstrumentProxyContract.Operation setFeature(
            int featureId, int intValue, byte[] bytes, boolean fullFailure) {
        long startedAt = SystemClock.elapsedRealtime();
        String name = "instrument_fid:" + featureId;
        InstrumentApi current = instrument();
        if (current == null || current.writer == null) {
            return operation(name, -1, startedAt, "unavailable");
        }
        try {
            Object eventValue = current.writer.constructor.newInstance();
            if (bytes == null) {
                current.writer.intField.setInt(eventValue, intValue);
            } else {
                current.writer.bytesField.set(eventValue, bytes);
            }
            trafficLightOutput.dispatchedInstrument(featureId);
            Object result = current.writer.set.invoke(
                    current.writer.device, new int[]{featureId}, eventValue);
            return operation(name, resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation(name, -1, startedAt, fullFailure
                    ? FailureDiagnostics.format(error, name, "set") : describe(error));
        }
    }

    private InstrumentProxyContract.Operation invoke(
            String name, Method method, Object... arguments) {
        long startedAt = SystemClock.elapsedRealtime();
        InstrumentApi current = instrument();
        if (current == null || current.device == null || method == null) {
            return operation(name, -1, startedAt, "unavailable");
        }
        try {
            Object result = method.invoke(current.device, arguments);
            return operation(name, resultCode(result), startedAt,
                    success(result) ? "" : "call returned failure");
        } catch (Throwable error) {
            return operation(name, -1, startedAt, "instrument_sdk:sendAutoNaviStatus".equals(name)
                    ? FailureDiagnostics.format(error, name, "invoke") : describe(error));
        }
    }

    private Bundle finishOperations(
            List<InstrumentProxyContract.Operation> operations, boolean anyPlaneSucceeded) {
        return finishOperations(operations, anyPlaneSucceeded,
                "all available Instrument planes failed");
    }

    private Bundle finishNavigationOperations(
            List<InstrumentProxyContract.Operation> operations, boolean groupsSucceeded,
            String navigationDetail) {
        return finishOperations(operations, groupsSucceeded,
                "one or more required Instrument navigation field groups failed",
                navigationDetail);
    }

    private Bundle finishOperations(List<InstrumentProxyContract.Operation> operations,
            boolean anyPlaneSucceeded, String failure) {
        return finishOperations(operations, anyPlaneSucceeded, failure, "");
    }

    private Bundle finishOperations(List<InstrumentProxyContract.Operation> operations,
            boolean anyPlaneSucceeded, String failure, String navigationDetail) {
        for (InstrumentProxyContract.Operation operation : operations) {
            if (!succeeded(operation)) {
                instrument = null;
                break;
            }
        }
        if (anyPlaneSucceeded) {
            return InstrumentProxyContract.operationResult(
                    operations, "", false, "", navigationDetail);
        }
        return InstrumentProxyContract.operationResult(
                operations, failure, false, "", navigationDetail);
    }

    private boolean hasCapability(int capability) {
        return (activeCapabilities & capability) != 0;
    }

    private static boolean succeeded(InstrumentProxyContract.Operation operation) {
        return operation != null && operation.result == 0 && operation.error.isEmpty();
    }

    private static boolean succeeded(List<InstrumentProxyContract.Operation> operations,
            int first, int count) {
        if (first < 0 || count <= 0 || first + count > operations.size()) return false;
        for (int index = first; index < first + count; index++) {
            if (!succeeded(operations.get(index))) return false;
        }
        return true;
    }

    private static void recoverFailedOperation(
            List<InstrumentProxyContract.Operation> operations, int index) {
        InstrumentProxyContract.Operation operation = operations.get(index);
        if (!succeeded(operation)) {
            operations.set(index, operation.recoveredByFallback());
        }
    }

    private static void appendNavigationDetail(StringBuilder detail, String value) {
        if (detail == null || value == null || value.isEmpty()) return;
        if (detail.length() > 0) detail.append(',');
        detail.append(value);
    }

    private static InstrumentProxyContract.Operation operation(
            String name, int result, long startedAt, String error) {
        return new InstrumentProxyContract.Operation(name, result,
                Math.max(0L, SystemClock.elapsedRealtime() - startedAt), error);
    }

    private InstrumentApi instrument() {
        InstrumentApi current = instrument;
        if (current != null) return current;
        synchronized (operationLock) {
            current = instrument;
            if (current == null) {
                current = InstrumentApi.open(systemContext);
                instrument = current;
            }
            return current;
        }
    }

    private BodyworkApi bodywork() {
        BodyworkApi current = bodywork;
        if (current != null) return current;
        synchronized (operationLock) {
            current = bodywork;
            if (current == null) {
                current = BodyworkApi.open(systemContext);
                bodywork = current;
            }
            return current;
        }
    }

    private void onClientDied(IInstrumentNavigationClient expected) {
        synchronized (operationLock) {
            if (client != expected || stopped) return;
            connected = false;
            client = null;
            clientDeath = null;
        }
        if (!recoveryEnabled) { stop("client died"); return; }
        // The shell runtime and its owned outputs survive. Only Android bindings reattach.
        Log.i(TAG, "client detached; retaining runtime generation=" + generation);
        recoveryHandler.post(this::restartRecovery);
    }

    private void recoverClient() {
        if (stopped || connected || !recoveryEnabled) return;
        long epoch = recoveryEpoch;
        boolean launched = false;
        boolean busy = false;
        try {
            // An explicit shell start also clears the OEM package-stopped state. No Activity.
            android.content.pm.ApplicationInfo owner = systemContext.getPackageManager()
                    .getApplicationInfo("com.bydhud.app", 0);
            String classPath = System.getProperty("java.class.path", "");
            if (owner.uid != allowedUid || !(classPath.equals(owner.sourceDir)
                    || classPath.endsWith(":" + owner.sourceDir))) {
                stop("owner installation changed");
                return;
            }
            ProcessBuilder command = new ProcessBuilder(
                    "/system/bin/cmd", "activity", "start-foreground-service", "--user", "current",
                    "-n", "com.bydhud.app/.HudRuntimeService", "-a",
                    "com.bydhud.app.action.RECOVER_SHELL_RUNTIME")
                    .redirectErrorStream(true);
            synchronized (operationLock) {
                if (stopped || connected || !recoveryEnabled) return;
                launched = recoveryCommand.start(command,
                        failure -> recoveryHandler.post(() -> scheduleRecovery(epoch, failure)));
                if (!launched) {
                    busy = true;
                    busyAttempts++;
                    return;
                }
            }
            Intent handoff = new Intent(InstrumentProxyContract.ACTION_CONNECTED)
                    .setComponent(new ComponentName("com.bydhud.app", "com.bydhud.app.InstrumentProxyReceiver"))
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND)
                    .putExtra("recover_runtime", true)
                    .putExtra(InstrumentProxyContract.EXTRA_GENERATION, generation)
                    .putExtra(InstrumentProxyContract.EXTRA_NONCE, nonce)
                    .putExtra(InstrumentProxyContract.EXTRA_BINDER, new InstrumentProxyBinder(asBinder()));
            if (connected || stopped || !recoveryEnabled) return;
            systemContext.sendBroadcast(handoff);
            lastRequestFailure = "";
            requestFailures = 0;
            if (recoverySchedule.immediate() || busyAttempts != 0) {
                logRecovery("handoff_requested busySkipped=" + busyAttempts);
                busyAttempts = 0;
            }
        } catch (Exception error) {
            String failure = FailureDiagnostics.format(error, "shell-recovery", "request");
            if (!failure.equals(lastRequestFailure)) {
                lastRequestFailure = failure;
                requestFailures = 1;
                logRecovery("request_failed " + failure);
                collectRecoveryFailure("request_failed " + failure);
            } else if (++requestFailures % 10 == 0) {
                logRecovery("request_failed repeated=" + requestFailures);
            }
            if (error instanceof PackageManager.NameNotFoundException) { stop("owner removed"); return; }
        } finally {
            if (!launched) scheduleRecovery(epoch, busy ? null : "");
        }
    }

    private void scheduleRecovery(long epoch, String failure) {
        synchronized (operationLock) {
            if (epoch != recoveryEpoch || stopped || connected || !recoveryEnabled) return;
            recoveryHandler.removeCallbacks(recoverClient);
            long delay = failure == null ? 2_000L : recoverySchedule.nextDelay(failure, watchingWake);
            recoveryHandler.postDelayed(recoverClient, delay);
        }
    }

    boolean isConnected() {
        return connected;
    }

    private void collectRecoveryFailure(String failure) {
        if (!recoveryDiagnosticTaken.compareAndSet(false, true)) return;
        Thread diagnostic = new Thread(() -> {
            logRecovery("first_failure_context uid=" + Process.myUid() + " pid=" + Process.myPid()
                    + " androidUser=" + (Process.myUid() / 100000) + " allowedUid=" + allowedUid
                    + " package=" + systemContext.getPackageName()
                    + " opPackage=" + systemContext.getOpPackageName() + " " + failure);
            try {
                logRecovery("proxySelinux=" + FailureDiagnostics.selinuxContextForLog(currentSelinuxContext()));
            } catch (IOException | SecurityException error) {
                logRecovery("selinux_context_failed " + stackTrace(error));
            }
            java.lang.Process process = null;
            Thread reader = null;
            try {
                process = new ProcessBuilder("/system/bin/sh", "-c",
                        "id; "
                        + "logcat -b main -b system -b events -d -t 120 -v threadtime "
                        + "ActivityManager:I ActivityTaskManager:I '*:S'; "
                        + "dumpsys activity services com.bydhud.app; dumpsys package com.bydhud.app")
                        .redirectErrorStream(true).start();
                java.lang.Process current = process;
                reader = new Thread(() -> {
                    try (java.io.InputStream input = current.getInputStream()) {
                        byte[] buffer = new byte[4096];
                        int remaining = 64 * 1024;
                        while (remaining > 0) {
                            int count = input.read(buffer, 0, Math.min(buffer.length, remaining));
                            if (count < 0) break;
                            logRecovery("context " + new String(buffer, 0, count,
                                    java.nio.charset.StandardCharsets.UTF_8));
                            remaining -= count;
                        }
                        if (remaining == 0) {
                            logRecovery("context truncated maxBytes=65536");
                            current.destroyForcibly();
                        }
                    } catch (Exception error) {
                        logRecovery("context_reader_failed " + android.util.Log.getStackTraceString(error));
                    }
                }, "shell-recovery-context-reader");
                reader.setDaemon(true);
                reader.start();
                if (!process.waitFor(3_000L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    logRecovery("context timeoutMs=3000");
                    process.destroyForcibly();
                } else logRecovery("context exitCode=" + process.exitValue());
                reader.join(500L);
            } catch (Exception error) {
                logRecovery("context_failed " + android.util.Log.getStackTraceString(error));
                if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            } finally {
                if (process != null) {
                    if (process.isAlive()) process.destroyForcibly();
                    try { process.getInputStream().close(); }
                    catch (java.io.IOException error) { logRecovery("context_close_failed " + error); }
                }
            }
        }, "shell-recovery-context");
        diagnostic.setDaemon(true);
        diagnostic.start();
    }

    private java.io.File recoveryLogFile() {
        String day = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
                .format(new java.util.Date());
        java.io.File directory = new java.io.File("/storage/emulated/" + (allowedUid / 100000)
                + "/Documents/" + NavigationLogStorage.ROOT_DIR + "/" + day + "/logs");
        try {
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new java.io.IOException("Cannot create " + directory);
            }
            java.io.File file = new java.io.File(directory, "shell-runtime-recovery-" + generation + ".log");
            // Failed diagnostic storage must not prevent the service-start command.
            try (java.io.FileOutputStream ignored = new java.io.FileOutputStream(file, true)) { }
            return file;
        } catch (java.io.IOException | RuntimeException error) {
            Log.w(TAG, "recovery journal unavailable", error);
            return null;
        }
    }

    private void logRecovery(String event) {
        String line = "shell_runtime_recovery generation=" + generation + " " + FailureDiagnostics.redact(event);
        Log.i(TAG, line);
        synchronized (recoveryLogLock) {
            try {
                java.io.File file = recoveryLogFile();
                if (file == null) return;
                String timestamp = new java.text.SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(new java.util.Date());
                try (java.io.FileOutputStream output = new java.io.FileOutputStream(file, true)) {
                    output.write((timestamp + " " + line + "\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (java.io.IOException | RuntimeException error) {
                Log.w(TAG, "recovery journal write failed", error);
            }
        }
    }

    void stopIfUnconnected() {
        if (!connected && !recoveryEnabled) stop("handoff timeout");
    }

    private static long currentProcessStartTimeTicks() {
        try (BufferedReader reader = new BufferedReader(
                new FileReader("/proc/self/stat"))) {
            return InstrumentProxyContract.processStartTimeTicks(reader.readLine());
        } catch (Exception ignored) {
            return -1L;
        }
    }

    private void stop(String reason) {
        stopped = true;
        recoveryEnabled = false;
        stopRecoveryTimer();
        recoveryCommand.close();
        Bundle capture = logcatCapture.state();
        if (capture.getBoolean("running")) logcatCapture.stop(capture.getString("id", ""));
        InstrumentProxyStartupLog.record(generation,
                InstrumentProxyStartupLog.Stage.STOP_REQUESTED,
                InstrumentProxyStartupLog.stopOutcome(reason));
        synchronized (operationLock) {
            connected = false;
            List<InstrumentProxyContract.Operation> operations = new ArrayList<>();
            clearLiveManeuverLightIfOwned(operations);
            clearLiveCruiseLightsIfOwned(operations);
            writeManualLight(HudCheckTrafficLight.CLEAR, operations);
        }
        IInstrumentNavigationClient current = client;
        client = null;
        if (current != null && current.asBinder().isBinderAlive()) {
            long identity = Binder.clearCallingIdentity();
            try {
                try {
                    current.onProxyStopping(generation, reason);
                } catch (RemoteException ignored) {
                    // The app process may already be gone.
                }
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }
        Log.i(TAG, "stopping generation=" + generation + " reason=" + reason);
        InstrumentProxyStartupLog.record(generation,
                InstrumentProxyStartupLog.Stage.STOPPED,
                InstrumentProxyStartupLog.Outcome.OK);
        // Android's main looper cannot quit; this standalone shell process has finished cleanup.
        System.exit(0);
    }

    private boolean writeManualLight(int sample, List<InstrumentProxyContract.Operation> operations) {
        boolean clear = sample == HudCheckTrafficLight.CLEAR;
        boolean full = clear || trafficLightOutput.needsSetup();
        if (clear) trafficLightOutput.initialized(false);
        boolean ok = true;
        for (int group = 0; group <= (full ? HudCheckTrafficLight.Output.DISTANCE : 0); group++) {
            if (clear ? !trafficLightOutput.needsClear(group) : !lightGroups[group]) continue;
            boolean distance = group == HudCheckTrafficLight.Output.DISTANCE;
            boolean clearingGroup = clear || (!distance && group != 0);
            InstrumentProxyContract.Operation op;
            if (!lightGroups[group]) {
                op = operation(distance ? "instrument_fid:" + FID_DISTANCE_TO_TRAFFIC_LIGHT
                                : "bodywork_traffic_light:" + (group + 1),
                        -1, SystemClock.elapsedRealtime(), "previously dispatched group now unavailable");
            } else {
                op = distance
                        ? setFeature(FID_DISTANCE_TO_TRAFFIC_LIGHT,
                                clear ? 0 : HudCheckTrafficLight.DISTANCE_METERS, null, true)
                        : setBodyworkTrafficLight(bodywork, group, clearingGroup
                                ? HudCheckTrafficLight.clearValues() : HudCheckTrafficLight.valuesForSample(sample), true);
                if (clearingGroup && succeeded(op)) trafficLightOutput.cleared(group);
            }
            operations.add(op);
            ok &= succeeded(op);
        }
        if (!clear) trafficLightOutput.initialized(ok);
        return ok;
    }

    private static boolean success(Object result) {
        if (result instanceof Number) return ((Number) result).intValue() == 0;
        if (result instanceof Boolean) return (Boolean) result;
        return false;
    }

    private static int resultCode(Object result) {
        if (result instanceof Number) return ((Number) result).intValue();
        if (result instanceof Boolean) return (Boolean) result ? 0 : -1;
        return -1;
    }

    private static String describe(Throwable error) {
        Throwable cause = error != null && error.getCause() != null
                ? error.getCause() : error;
        if (cause == null) return "unknown";
        String message = cause.getMessage() == null ? "" : cause.getMessage().trim();
        return cause.getClass().getSimpleName()
                + (message.isEmpty() ? "" : ": " + message);
    }

    private static final class InstrumentApi {
        final Object device;
        final Method status;
        final Method simple;
        final Method next;
        final Method reader;
        final DirectWriter writer;
        final DirectWriter settingWriter;

        private InstrumentApi(Object device, Method status, Method simple,
                Method next, Method reader, DirectWriter writer,
                DirectWriter settingWriter) {
            this.device = device;
            this.status = status;
            this.simple = simple;
            this.next = next;
            this.reader = reader;
            this.writer = writer;
            this.settingWriter = settingWriter;
        }

        boolean sdkCapable() {
            return device != null && status != null && simple != null && next != null;
        }

        boolean laneCapable() {
            return writer != null && writer.intArrayField != null;
        }

        int readNavigationStatus() throws ReflectiveOperationException {
            if (device == null || reader == null || writer == null) {
                throw new IllegalStateException("direct FID API unavailable");
            }
            Object value = reader.invoke(device, new int[]{FID_NAV_STATUS}, Integer.TYPE);
            int current = writer.intField.getInt(value);
            if (!validVendorRead(current)) {
                throw new IllegalStateException("navigation_status=" + current);
            }
            return current;
        }

        Readiness probeFidReadiness() {
            try {
                return new Readiness(true, "navigation_status=" + readNavigationStatus());
            } catch (Throwable error) {
                return new Readiness(false, FailureDiagnostics.format(
                        error, "navigation_status", "probeFidReadiness"));
            }
        }

        @SuppressLint("PrivateApi")
        static InstrumentApi open(Context context) {
            try {
                Class<?> instrumentClass = Class.forName(INSTRUMENT_CLASS);
                Method getInstance = instrumentClass.getMethod("getInstance", Context.class);
                Object device = getInstance.invoke(null, new BydPermissionContext(context));
                Method status = optionalMethod(
                        instrumentClass, "sendAutoNaviStatus", int.class);
                Method simple = optionalMethod(
                        instrumentClass, "sendSimpleGuidanceInfo", int.class, int.class);
                Method next = optionalMethod(
                        instrumentClass, "sendNextPathName", String.class);
                Method reader = null;
                DirectWriter writer = null;
                DirectWriter settingWriter = null;
                try {
                    Class<?> eventClass = Class.forName(EVENT_VALUE_CLASS);
                    reader = instrumentClass.getMethod("get", int[].class, Class.class);
                    Method set = instrumentClass.getMethod("set", int[].class, eventClass);
                    Constructor<?> constructor = eventClass.getConstructor();
                    Field intField = eventClass.getField("intValue");
                    Field bytesField = eventClass.getField("bufferDataValue");
                    Field intArrayField;
                    try {
                        intArrayField = eventClass.getField("intArrayValue");
                    } catch (NoSuchFieldException unavailable) {
                        intArrayField = null;
                    }
                    writer = new DirectWriter(
                            device, set, constructor, intField, bytesField, intArrayField);
                } catch (Throwable directUnavailable) {
                    Log.w(TAG, "Instrument direct FID API unavailable", directUnavailable);
                }
                if (writer != null && writer.intArrayField != null) {
                    try {
                        Class<?> eventClass = Class.forName(EVENT_VALUE_CLASS);
                        Class<?> settingClass = Class.forName(SETTING_CLASS);
                        Object settingDevice = settingClass
                                .getMethod("getInstance", Context.class)
                                .invoke(null, new BydPermissionContext(context));
                        if (settingDevice != null) {
                            settingWriter = new DirectWriter(settingDevice,
                                    settingClass.getMethod("set", int[].class, eventClass),
                                    writer.constructor, writer.intField,
                                    writer.bytesField, writer.intArrayField);
                        }
                    } catch (Throwable laneUnavailable) {
                        Log.w(TAG, "Setting lane FID API unavailable", laneUnavailable);
                    }
                }
                return new InstrumentApi(device, status, simple, next, reader,
                        writer, settingWriter);
            } catch (Throwable error) {
                Log.w(TAG, "Instrument API unavailable", error);
                return null;
            }
        }

        private static Method optionalMethod(
                Class<?> type, String name, Class<?>... parameters) {
            try {
                return type.getMethod(name, parameters);
            } catch (ReflectiveOperationException unavailable) {
                return null;
            }
        }

        private static boolean validVendorRead(int value) {
            return value != VENDOR_READ_ERROR && value != EVENT_VALUE_UNSET;
        }
    }

    private static final class Readiness {
        final boolean ready;
        final String detail;

        Readiness(boolean ready, String detail) {
            this.ready = ready;
            this.detail = detail == null ? "" : detail;
        }
    }

    private int checkLightFeatures(BodyworkApi bodywork, InstrumentApi instrument) {
        java.util.Arrays.fill(lightGroups, false);
        lightGroups[HudCheckTrafficLight.Output.DISTANCE] = instrument != null && instrument.writer != null
                && LightFeatures.read(instrument.device).supports("instrument_distance", FID_DISTANCE_TO_TRAFFIC_LIGHT);
        if (bodywork == null || !bodywork.trafficLightCapable()) return 0;
        LightFeatures body = LightFeatures.read(bodywork.device);
        for (int i = 0; i < HudCheckTrafficLight.INTERSECTION_COUNT; i++) {
            lightGroups[i] = body.supports("bodywork_traffic_light:" + (i + 1),
                    HudCheckTrafficLight.selectors(i));
        }
        int result = lightGroups[0] ? InstrumentProxyContract.CAP_TRAFFIC_LIGHT : 0;
        if (bodywork.cruiseLightCapable && body.supports("cruise", CruiseTrafficLight.SELECTORS)) {
            result |= InstrumentProxyContract.CAP_CRUISE_LIGHT;
        }
        return result;
    }

    // Use the same per-device list as AbsBYDAutoDevice.set, not just declared SDK constants.
    private static final class LightFeatures {
        final int deviceType;
        final java.util.Set<?> fields;

        LightFeatures(int deviceType, java.util.Set<?> fields) {
            this.deviceType = deviceType;
            this.fields = fields;
        }

        static LightFeatures read(Object device) {
            try {
                int type = (int) device.getClass().getMethod("getDevicetype").invoke(device);
                Object ids = Class.forName("android.hardware.bydauto.BYDAutoDeviceFeaturesMap")
                        .getMethod("getFeatureIdsFromDevice", int.class).invoke(null, type);
                if (ids instanceof java.util.Set) return new LightFeatures(type, (java.util.Set<?>) ids);
                Log.w(TAG, "traffic-light feature list unavailable device=" + type);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                Log.w(TAG, "traffic-light feature list unknown: " + device.getClass().getName(), error);
            }
            return new LightFeatures(-1, null);
        }

        boolean supports(String group, int... selectors) {
            int missing = HudCheckTrafficLight.missing(fields, selectors);
            if (missing == 0) return true;
            Log.w(TAG, "traffic-light unsupported group=" + group + " device=" + deviceType
                    + " fid=0x" + Integer.toHexString(missing));
            return false;
        }
    }

    private static final class BodyworkApi {
        final Object device;
        final DirectWriter writer;
        final boolean cruiseLightCapable;

        BodyworkApi(Object device, DirectWriter writer) {
            this.device = device;
            this.writer = writer;
            this.cruiseLightCapable = trafficLightCapable() && hasCruiseSelectors();
        }

        private static boolean hasCruiseSelectors() {
            try {
                Class<?> fields = Class.forName("android.hardware.bydauto.BYDAutoFeatureIds$Bodywork");
                java.util.Set<Integer> known = new java.util.HashSet<>();
                for (Field field : fields.getFields()) {
                    if (field.getType() == int.class && Modifier.isStatic(field.getModifiers())) {
                        known.add(field.getInt(null));
                    }
                }
                for (int selector : CruiseTrafficLight.SELECTORS) if (!known.contains(selector)) return false;
                return true;
            } catch (Throwable error) {
                Log.w(TAG, "Cruise traffic-light selectors unavailable", error);
                return false;
            }
        }

        boolean trafficLightCapable() {
            return device != null && writer != null && writer.intArrayField != null;
        }

        @SuppressLint("PrivateApi")
        static BodyworkApi open(Context context) {
            try {
                Class<?> deviceClass = Class.forName(BODYWORK_CLASS);
                Object device = deviceClass.getMethod("getInstance", Context.class)
                        .invoke(null, new BydPermissionContext(context));
                Class<?> eventClass = Class.forName(EVENT_VALUE_CLASS);
                Method set = deviceClass.getMethod("set", int[].class, eventClass);
                Constructor<?> constructor = eventClass.getConstructor();
                Field intField = eventClass.getField("intValue");
                Field bytesField = eventClass.getField("bufferDataValue");
                Field intArrayField = eventClass.getField("intArrayValue");
                return new BodyworkApi(device,
                        new DirectWriter(device, set, constructor,
                                intField, bytesField, intArrayField));
            } catch (Throwable error) {
                Log.w(TAG, "Bodywork traffic-light API unavailable", error);
                return null;
            }
        }
    }

    /** Optional OEM Statistic path used only for its typed map day-period event. */
    private static final class StatisticEtaApi {
        final Object device;
        final Method set;
        final Constructor<?> constructor;
        final Field intField;
        final int featureId;

        StatisticEtaApi(Object device, Method set, Constructor<?> constructor,
                Field intField, int featureId) {
            this.device = device;
            this.set = set;
            this.constructor = constructor;
            this.intField = intField;
            this.featureId = featureId;
        }

        static StatisticEtaApi open(Context context) {
            try {
                Class<?> featureIds = Class.forName(STATISTIC_FEATURE_IDS_CLASS);
                int featureId = featureIds.getField("STATISTICS_MAP_PERIOD_INFOR")
                        .getInt(null);
                if (featureId < 0) return null;
                Class<?> statisticClass = Class.forName(STATISTIC_CLASS);
                Object device = statisticClass.getMethod("getInstance", Context.class)
                        .invoke(null, new BydPermissionContext(context));
                Class<?> eventClass = Class.forName(EVENT_VALUE_CLASS);
                Method set = statisticClass.getMethod("set", int[].class, eventClass);
                Constructor<?> constructor = eventClass.getConstructor();
                Field intField = eventClass.getField("intValue");
                return new StatisticEtaApi(device, set, constructor, intField, featureId);
            } catch (Throwable unavailable) {
                Log.i(TAG, "native ETA Statistic day-period API unavailable: "
                        + describe(unavailable));
                return null;
            }
        }
    }

    /** Setting and ADAS are independent of Instrument's guidance/lane capabilities. */
    private static final class NativeSpeedApi {
        final Object setting, adas;
        final Method set, get;
        final Constructor<?> constructor;
        final Field intField;

        NativeSpeedApi(Object setting, Object adas, Method set, Method get,
                Constructor<?> constructor, Field intField) {
            this.setting = setting;
            this.adas = adas;
            this.set = set;
            this.get = get;
            this.constructor = constructor;
            this.intField = intField;
        }

        static NativeSpeedApi open(Context context) {
            try {
                Context allowed = new BydPermissionContext(context);
                Class<?> setting = Class.forName(SETTING_CLASS);
                Class<?> adas = Class.forName("android.hardware.bydauto.adas.BYDAutoADASDevice");
                Class<?> event = Class.forName(EVENT_VALUE_CLASS);
                Object settingDevice = setting.getMethod("getInstance", Context.class).invoke(null, allowed);
                Object adasDevice = adas.getMethod("getInstance", Context.class).invoke(null, allowed);
                if (settingDevice == null || adasDevice == null) return null;
                return new NativeSpeedApi(settingDevice, adasDevice,
                        setting.getMethod("set", int[].class, event),
                        adas.getMethod("get", int[].class, Class.class), event.getConstructor(),
                        event.getField("intValue"));
            } catch (Throwable unavailable) {
                Log.w(TAG, "native speed API unavailable", unavailable);
                return null;
            }
        }
    }

    private static final class DirectWriter {
        final Object device;
        final Method set;
        final Constructor<?> constructor;
        final Field intField;
        final Field bytesField;
        final Field intArrayField;

        DirectWriter(Object device, Method set, Constructor<?> constructor,
                Field intField, Field bytesField, Field intArrayField) {
            this.device = device;
            this.set = set;
            this.constructor = constructor;
            this.intField = intField;
            this.bytesField = bytesField;
            this.intArrayField = intArrayField;
        }
    }

    private static final class BydPermissionContext extends ContextWrapper {
        BydPermissionContext(Context base) {
            super(base);
        }

        @Override public int checkCallingOrSelfPermission(String permission) {
            return isBydPermission(permission)
                    ? PackageManager.PERMISSION_GRANTED
                    : super.checkCallingOrSelfPermission(permission);
        }

        @Override public int checkCallingPermission(String permission) {
            return isBydPermission(permission)
                    ? PackageManager.PERMISSION_GRANTED
                    : super.checkCallingPermission(permission);
        }

        @Override public int checkPermission(String permission, int pid, int uid) {
            return isBydPermission(permission)
                    ? PackageManager.PERMISSION_GRANTED
                    : super.checkPermission(permission, pid, uid);
        }

        @Override public void enforceCallingOrSelfPermission(String permission, String message) {
            if (!isBydPermission(permission)) {
                super.enforceCallingOrSelfPermission(permission, message);
            }
        }

        @Override public void enforceCallingPermission(String permission, String message) {
            if (!isBydPermission(permission)) {
                super.enforceCallingPermission(permission, message);
            }
        }

        @Override public void enforcePermission(
                String permission, int pid, int uid, String message) {
            if (!isBydPermission(permission)) {
                super.enforcePermission(permission, pid, uid, message);
            }
        }

        private static boolean isBydPermission(String permission) {
            return INSTRUMENT_COMMON_PERMISSION.equals(permission)
                    || INSTRUMENT_GET_PERMISSION.equals(permission)
                    || INSTRUMENT_SET_PERMISSION.equals(permission)
                    || SETTING_COMMON_PERMISSION.equals(permission)
                    || SETTING_GET_PERMISSION.equals(permission)
                    || SETTING_SET_PERMISSION.equals(permission)
                    || BODYWORK_COMMON_PERMISSION.equals(permission)
                    || BODYWORK_GET_PERMISSION.equals(permission)
                    || BODYWORK_SET_PERMISSION.equals(permission)
                    || STATISTIC_COMMON_PERMISSION.equals(permission)
                    || STATISTIC_GET_PERMISSION.equals(permission)
                    || STATISTIC_SET_PERMISSION.equals(permission)
                    || "android.permission.BYDAUTO_ADAS_COMMON".equals(permission)
                    || "android.permission.BYDAUTO_ADAS_GET".equals(permission);
        }
    }
}
