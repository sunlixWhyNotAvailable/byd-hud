package com.bydhud.app

//builds the runtime UI so operators can control capture, permissions, logs, and updates in one place.

import android.os.SystemClock
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import android.graphics.BitmapFactory
import android.view.MotionEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

//anchors BydHudRuntimeCompose UI orchestration so controls and diagnostics are wired from one place.
object BydHudRuntimeCompose {
    @JvmStatic
    //keeps update I/O here so network, file, and installer failures are handled in one path.
    fun install(activity: MainActivity) {
        val uiSession = RuntimeUiSession.PROCESS.getOrCreate {
            if (HudPrefs.takeOptionsIntroForCurrentVersion(activity)) {
                RuntimeTab.Options.name
            } else {
                RuntimeTab.Apps.name
            }
        }
        activity.setContent {
            RuntimeApp(activity, uiSession)
        }
    }
}

//defines class UI/state support so Compose code can keep rendering intent explicit.
internal enum class RuntimeTab {
    Options,
    Apps,
    Storage,
    Patch,
    HudCheck
}

internal enum class Language {
    Ua,
    En,
    Ru;

    val code: String get() = when (this) { Ua -> "uk"; En -> "en"; Ru -> "ru" }

    fun <T> choose(ukrainian: T, english: T, russian: T): T = when (this) {
        Ua -> ukrainian
        En -> english
        Ru -> russian
    }

    companion object {
        fun fromCode(code: String): Language = when (code.lowercase()) {
            "uk", "ua" -> Ua
            "ru" -> Ru
            else -> En
        }
    }
}

//models UpdateCheckState data here so transport and parser layers share a stable contract.
internal sealed class UpdateCheckState {
    //defines Checking UI/state support so Compose code can keep rendering intent explicit.
    data object Checking : UpdateCheckState()
    //defines Latest UI/state support so Compose code can keep rendering intent explicit.
    data object Latest : UpdateCheckState()
    //defines Available UI/state support so Compose code can keep rendering intent explicit.
    data class Available(val info: AppUpdateManager.UpdateInfo) : UpdateCheckState()
    data class Ready(val info: AppUpdateManager.UpdateInfo, val installerError: Boolean) : UpdateCheckState()
    //defines Downloading UI/state support so Compose code can keep rendering intent explicit.
    data class Downloading(val info: AppUpdateManager.UpdateInfo, val progress: String,
        val cancellable: Boolean = false, val cancelling: Boolean = false,
        val cancellationFailed: Boolean = false) : UpdateCheckState()
    //defines Error UI/state support so Compose code can keep rendering intent explicit.
    data class Error(val message: String) : UpdateCheckState()
}

internal fun updateCheckStateFor(
    snapshot: AppUpdateManager.Snapshot,
    operation: AppUpdateOperationSnapshot?
): UpdateCheckState {
    val checked = (snapshot.result as? AppUpdateManager.CheckResult.Available)?.info
    if (operation != null) {
        val operationInfo = checked?.takeIf { it.version == operation.update.version } ?: operation.update
        val operationState = when (operation.phase) {
            AppUpdateOperationPhase.DOWNLOADING,
            AppUpdateOperationPhase.PREPARING -> UpdateCheckState.Downloading(operationInfo, operation.progress, cancellable = true)
            AppUpdateOperationPhase.CANCELLING -> UpdateCheckState.Downloading(operationInfo, operation.progress, cancelling = true)
            AppUpdateOperationPhase.CANCEL_FAILED -> UpdateCheckState.Downloading(operationInfo, operation.progress,
                cancellable = true, cancellationFailed = true)
            AppUpdateOperationPhase.CANCELLED -> (checked ?: operationInfo.takeIf { it.downloadUrl.isNotBlank() })
                ?.let { UpdateCheckState.Available(it) }
            AppUpdateOperationPhase.INSTALLING -> UpdateCheckState.Downloading(operationInfo, operation.progress)
            AppUpdateOperationPhase.READY -> {
                val newer = checked?.takeIf { it.version != operation.update.version }
                if (newer != null) UpdateCheckState.Available(newer)
                else UpdateCheckState.Ready(operationInfo, installerError = operation.error != null)
            }
            AppUpdateOperationPhase.FAILED -> UpdateCheckState.Error(operation.error ?: "Update failed")
        }
        if (operationState != null) return operationState
    }
    if (snapshot.checking) return UpdateCheckState.Checking
    return when (val result = snapshot.result) {
        AppUpdateManager.CheckResult.UpToDate -> UpdateCheckState.Latest
        is AppUpdateManager.CheckResult.Available -> UpdateCheckState.Available(result.info)
        is AppUpdateManager.CheckResult.Error -> UpdateCheckState.Error(result.message)
        null -> UpdateCheckState.Checking
    }
}

private enum class StorageShareDestination {
    Sentry,
    Android
}

private const val SENTRY_NAV_UPLOAD_COOLDOWN_MS = 30_000L

//defines Palette UI/state support so Compose code can keep rendering intent explicit.
internal data class Palette(
    val dark: Boolean,
    val background: Color,
    val surface: Color,
    val panel: Color,
    val panelAlt: Color,
    val field: Color,
    val border: Color,
    val borderStrong: Color,
    val text: Color,
    val muted: Color,
    val active: Color,
    val accent: Color,
    val green: Color,
    val greenSoft: Color,
    val yellow: Color,
    val yellowSoft: Color,
    val red: Color,
    val redSoft: Color,
    val disabled: Color
)

//defines Copy UI/state support so Compose code can keep rendering intent explicit.
internal data class Copy(
    val language: Language,
    val title: String,
    val subtitle: String,
    val main: String,
    val apps: String,
    val hudCheck: String,
    val hudRunning: String,
    val hudIdle: String,
    val hudFailed: String,
    val adbOk: String,
    val adbNotGranted: String,
    val adbChecking: String,
    val permissionsOk: String,
    val permissionsMissing: String,
    val ukr: String,
    val eng: String,
    val ru: String,
    val dark: String,
    val light: String,
    val mainHint: String,
    val permissionsRuntime: String,
    val adbPermissions: String,
    val adbHint: String,
    val grantAdb: String,
    val backgroundApps: String,
    val backgroundHint: String,
    val disableBgApps: String,
    val setupDialogTitle: String,
    val setupDialogText: String,
    val setupDialogInstruction: String,
    val setupDialogPrimary: String,
    val setupDialogDismiss: String,
    val bootRuntime: String,
    val bootRuntimeHint: String,
    val saveScreenshotsLogs: String,
    val saveScreenshotsLogsHint: String,
    val checkForUpdates: String,
    val checkForUpdatesHint: String,
    val checkForUpdatesButton: String,
    val betaTesting: String,
    val betaTestingHint: String,
    val shutdown: String,
    val shutdownHint: String,
    val updateTitle: String,
    val updateCurrentVersion: String,
    val updateAvailableVersion: String,
    val updateChecking: String,
    val updateLatest: String,
    val updateDownloading: String,
    val updateInstallerError: String,
    val updateHistoryIncomplete: String,
    val updateClose: String,
    val updateAction: String,
    val basicNavigationOutput: String,
    val extraNavigationOptions: String,
    val dashboardWindowSize: String,
    val logs: String,
    val notice: String,
    val wazeDirectNotice: String,
    val wazeSupportedVersions: String,
    val pngOutput: String,
    val pngHint: String,
    val nativeOutput: String,
    val nativeHint: String,
    val laneOutput: String,
    val laneHint: String,
    val distanceOutput: String,
    val distanceHint: String,
    val streetOutput: String,
    val streetHint: String,
    val textTransliteration: String,
    val textTransliterationHint: String,
    val textDirectionOutput: String,
    val textDirectionOutputHint: String,
    val showWazeAlerts: String,
    val showWazeAlertsHint: String,
    val tbtWithoutHudOutput: String,
    val tbtWithoutHudOutputHint: String,
    val switchToTbtOnHudStart: String,
    val switchToTbtOnHudStartHint: String,
    val showWholeRouteMetrics: String,
    val showWholeRouteMetricsHint: String,
    val showEta: String,
    val showEtaHint: String,
    val showRemainingTime: String,
    val showRemainingTimeHint: String,
    val showRemainingDistance: String,
    val showRemainingDistanceHint: String,
    val dashboardScreenMode: String,
    val dashboardScreenModeHint: String,
    val dashboardWidth: String,
    val dashboardWidthHint: String,
    val dashboardHeight: String,
    val dashboardHeightHint: String,
    val dashboardOffset: String,
    val dashboardOffsetHint: String,
    val dashboardScale: String,
    val dashboardScaleHint: String,
    val smallDistanceClamp: String,
    val smallDistanceHint: String,
    val appsHint: String,
    val lastScan: String,
    val refreshApps: String,
    val supportedApps: String,
    val allApps: String,
    val installed: String,
    val notInstalled: String,
    val running: String,
    val notRunning: String,
    val supported: String,
    val dashboardUnavailable: String,
    val logCandidate: String,
    val navigatorAssetsNotice: String,
    val navigatorAssetDownload: String,
    val navigatorAssetInstall: String,
    val navigatorAssetInstalled: String,
    val navigatorAssetStock: String,
    val navigatorAssetPatched: String,
    val navigatorAssetError: String,
    val navigatorAssetRetry: String,
    val navigatorAssetRestore: String,
    val navigatorAssetInstalling: String,
    val navigatorAssetVerifying: String,
    val navigatorAssetConfirmTitle: String,
    val navigatorAssetConfirmText: String,
    val navigatorAssetConfirmOk: String,
    val navigatorAssetConfirmCancel: String,
    val navigatorAssetErrorTitle: String,
    val navigatorAssetErrorNavigator: String,
    val navigatorAssetErrorVersion: String,
    val navigatorAssetErrorNetwork: String,
    val navigatorAssetErrorStorage: String,
    val navigatorAssetErrorMissingFile: String,
    val navigatorAssetErrorInvalidApk: String,
    val navigatorAssetErrorIntegrity: String,
    val navigatorAssetErrorSystem: String,
    val wazeFeatures: String,
    val customSurface: String,
    val customSurfaceHint: String,
    val hud: String,
    val log: String,
    val sendDashboard: String,
    val sendMain: String,
    val startAppFirst: String,
    val noBackgroundApps: String,
    val startLogcat: String,
    val stopLogcat: String,
    val shareConfiguration: String,
    val storage: String,
    val storageHint: String,
    val storageSettings: String,
    val navLogsFolderLimit: String,
    val navLogsFolderLimitHint: String,
    val storageLimitGb: String,
    val currentNavLogsSize: String,
    val navigationLogsFolder: String,
    val privateStorageLocation: String,
    val publicStorageLocation: String,
    val bothStorageLocations: String,
    val shareSelected: String,
    val sortByDate: String,
    val sortByName: String,
    val deleteSelected: String,
    val activeToday: String,
    val sessions: String,
    val created: String,
    val folderSelected: String,
    val folderNotSelected: String,
    val storageNoDayFolders: String,
    val storageCalculating: String,
    val storageSessionsShort: String,
    val storageDeleteTitle: String,
    val storageDeleteSelected: String,
    val storageDeleteQuestion: String,
    val storageDeleteCannotStop: String,
    val storageDeleteYes: String,
    val storageDeleteNo: String,
    val storageDeletingFolder: String,
    val storageDeleteStep: String,
    val patch: String,
    val patchTab: String,
    val patchHint: String,
    val patchWarning: String,
    val patchWarningText: String,
    val patchRiskWarning: String,
    val availableNavigators: String,
    val noSupportedNavigators: String,
    val appVersion: String,
    val patchNotChecked: String,
    val patchDirectChannel: String,
    val patchMap: String,
    val patchWazeAlerts: String,
    val patchClearSelection: String,
    val patchSelectFile: String,
    val patchSelectFileTitle: String,
    val patchSelectFileText: String,
    val patchUnsupportedFileText: String,
    val patchSelectionErrorText: String,
    val patchPatchable: String,
    val patchPatched: String,
    val patchFailed: String,
    val patchUnsupported: String,
    val patchPartialMap: String,
    val patchSource: String,
    val patchInstalledSource: String,
    val patchProgress: String,
    val patchRecovery: String,
    val patchRestore: String,
    val checkPatch: String,
    val applyPatch: String,
    val patchConfirmTitle: String,
    val patchConfirmText: String,
    val patchConfirmOk: String,
    val patchConfirmCancel: String,
    val hudCheckHint: String,
    val basicOutput: String,
    val basicOutputHint: String,
    val extendedOutput: String,
    val extendedOutputHint: String,
    val checkManeuvers: String,
    val checkManeuversHint: String,
    val checkLanes: String,
    val checkLanesHint: String,
    val distanceMeters: String,
    val checkDistanceHint: String,
    val streetText: String,
    val checkStreetHint: String,
    val checkTransliteration: String,
    val checkTrafficLight: String,
    val checkTrafficLightHint: String,
    val stockImage: String,
    val bitmapImage: String,
    val hudCheckRunning: String,
    val hudCheckStopped: String,
    val hudCheckStart: String,
    val hudCheckStop: String,
    val checkBaseline: String,
    val currentField: String,
    val checkAutomatic: String,
    val checkManualCycle: String,
    val checkManualCycleHint: String,
    val checkCycle: String,
    val checkExtendedNotice: String,
    val previous: String,
    val next: String,
) {
    // Keep new text outside the constructor: copy$default is near DEX's 255-register limit.
    val vehiclePosition: String
        get() = when (language) {
            Language.Ua -> "Використовувати позицію автомобіля та геометрію маршруту"
            Language.Ru -> "Использовать положение автомобиля и геометрию маршрута"
            Language.En -> "Use vehicle position and route geometry"
        }

    val vehiclePositionHint: String
        get() = when (language) {
            Language.Ua -> "Використовує місцезнаходження та напрямок руху автомобіля для прив’язки стрілки HUD до маршруту.\nДля HUD із підтримкою відображення руху автомобіля.\nДоступ до геопозиції «Завжди» працює без запуску застосунку, «Під час використання» або разовий — лише після ручного відкриття BYD HUD."
            Language.Ru -> "Использует местоположение и направление движения автомобиля для привязки стрелки HUD к маршруту.\nДля HUD с поддержкой отображения движения автомобиля.\nДоступ к геопозиции «Всегда» работает без запуска приложения, «Во время использования» или разовый — только после ручного открытия BYD HUD."
            Language.En -> "Uses the vehicle’s location and direction of travel to align the HUD arrow with the route.\nFor HUDs that support displaying vehicle movement.\n“Always” location access works without launching the app; “While using the app” or one-time access works only after you open BYD HUD manually."
        }
}

private data class ShareCopy(
    val shareLogsTitle: String,
    val shareLogsSelection: String,
    val shareLogsArchiveHint: String,
    val shareLogsSensitiveWarning: String,
    val shareLogsSentryNotice: String,
    val shareToSentry: String,
    val commentTitle: String,
    val commentPlaceholder: String,
    val commentOk: String,
    val shareToAnotherApp: String,
    val cancel: String,
    val waitingForWrites: String,
    val copying: String,
    val archiving: String,
    val uploadTitle: String,
    val preparing: String,
    val uploading: String,
    val success: String,
    val failure: String,
    val reportId: String,
    val close: String,
    val configurationTitle: String,
    val configurationWarning: String,
    val configurationUploadTitle: String,
    val configurationSuccess: String,
    val configurationFailure: String
)

private data class OperationCardSpec(
    val key: String,
    val title: String,
    val phase: String,
    val detail: String,
    val startedAt: Long,
    val startedAtElapsedMs: Long = 0L,
    val endedAtElapsedMs: Long = 0L,
    val busy: Boolean,
    val stopEnabled: Boolean,
    val closeEnabled: Boolean,
    val details: String = "",
    val primaryActionText: String = "",
    val secondaryActionText: String = "",
    val stopActionText: String = "",
    val configuration: ConfigurationExportSnapshot? = null,
    val progressPercent: Int? = null,
    val failed: Boolean,
    val success: Boolean,
    val onStop: () -> Unit,
    val onPrimary: () -> Unit = {},
    val onSecondary: () -> Unit = {},
    val onClose: () -> Unit
)

//defines PressFeedback UI/state support so Compose code can keep rendering intent explicit.
private data class PressFeedback(
    val interactionSource: MutableInteractionSource,
    val pressed: Boolean,
    val modifier: Modifier
)

//guards stalled switch actions so controls never stay blocked indefinitely.
private const val SWITCH_PENDING_TIMEOUT_MS = 2_000L

private const val FOREGROUND_UI_REFRESH_REQUEST_MS = 30_000L

private const val PROJECT_REPOSITORY_URL = "https://github.com/sunlixWhyNotAvailable/byd-hud"

//tracks switch transition intent so success can complete and failure can roll back.
private data class SwitchPendingState(
    val from: Boolean,
    val target: Boolean,
    val startedAtMs: Long
)

//shares the nested switch trigger with row-style switch controls without duplicating switch logic.
internal data class SwitchExternalControl(
    val trigger: () -> Unit,
    val pending: Boolean
)

private const val VISUAL_PRESS_HOLD_MS = 90L

/** Keeps a completed press visible without delaying the action callback. */
internal class PressFeedbackTracker(
    private val releaseHoldMillis: Long
) {
    private val activePresses = mutableSetOf<Any>()
    private var releaseGeneration = 0L

    var visualPressed: Boolean = false
        private set

    fun press(token: Any) {
        if (!activePresses.add(token)) return
        releaseGeneration++
        visualPressed = true
    }

    fun release(token: Any): Long? = finish(token)

    fun cancel(token: Any): Long? = finish(token)

    fun clearIfCurrent(generation: Long): Boolean {
        if (generation != releaseGeneration) return false
        visualPressed = false
        return true
    }

    fun reset() {
        activePresses.clear()
        releaseGeneration++
        visualPressed = false
    }

    private fun finish(token: Any): Long? {
        if (!activePresses.remove(token)) return null
        if (activePresses.isNotEmpty()) return null
        val generation = ++releaseGeneration
        if (releaseHoldMillis <= 0L) {
            visualPressed = false
            return null
        }
        visualPressed = true
        return generation
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun rememberPressFeedback(
    enabled: Boolean = true,
    releaseHoldMillis: Long = 0L
): PressFeedback {
    val interactionSource = remember { MutableInteractionSource() }
    val tracker = remember(releaseHoldMillis) { PressFeedbackTracker(releaseHoldMillis) }
    var visualPressed by remember(releaseHoldMillis) { mutableStateOf(false) }
    LaunchedEffect(interactionSource, tracker) {
        tracker.reset()
        visualPressed = false
        interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    tracker.press(interaction)
                    visualPressed = tracker.visualPressed
                }
                is PressInteraction.Release -> {
                    val generation = tracker.release(interaction.press)
                    visualPressed = tracker.visualPressed
                    if (generation != null) {
                        launch {
                            delay(releaseHoldMillis)
                            if (tracker.clearIfCurrent(generation)) {
                                visualPressed = false
                            }
                        }
                    }
                }
                is PressInteraction.Cancel -> {
                    val generation = tracker.cancel(interaction.press)
                    visualPressed = tracker.visualPressed
                    if (generation != null) {
                        launch {
                            delay(releaseHoldMillis)
                            if (tracker.clearIfCurrent(generation)) {
                                visualPressed = false
                            }
                        }
                    }
                }
            }
        }
    }
    val visiblePressed = visualPressed && (releaseHoldMillis > 0L || enabled)
    val scale by animateFloatAsState(
        targetValue = if (visiblePressed) 0.97f else 1.0f,
        label = "pressScale"
    )
    return PressFeedback(
        interactionSource = interactionSource,
        pressed = visiblePressed,
        modifier = Modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    )
}

//adds a short color response so a tap is visible even when the next action is slow.
private fun pressBackground(base: Color, palette: Palette, pressed: Boolean): Color {
    return if (pressed) palette.accent.copy(alpha = if (palette.dark) 0.24f else 0.14f) else base
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun ModalInputBlocker() {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {}
            )
            .clearAndSetSemantics {}
    )
}

internal enum class OptionsSectionKey(val id: String) {
    RuntimePermissions("runtime-permissions"),
    BasicNavigation("basic-navigation"),
    Alerts("alerts"),
    RouteEta("route-eta"),
    ManeuverTrafficLight("maneuver-traffic-light"),
    SpeedLimit("speed-limit"),
    MapDisplay("map-display"),
    WazeFeatures("waze-features"),
    ExtraNavigation("extra-navigation"),
    DashboardWindowProfile("dashboard-window-profile"),
    DashboardWidget("dashboard-widget"),
    DashboardMove("dashboard-move")
}

private val runtimeViewportKeys = listOf(
    "apps", "storage", "storage-days", "patch", "hud-check", "options-categories"
) + OptionsSectionKey.entries.map { "options:${it.id}" }

// Compose-owned state is recreated from data; it is never kept in the process holder.
private class SessionViewportState(val initial: RuntimeUiSession.Viewport) {
    val listState = LazyListState(initial.index, initial.offset)
    var restored by mutableStateOf(initial == RuntimeUiSession.Viewport.TOP)

    fun position(): RuntimeUiSession.Viewport? =
        if (restored && listState.layoutInfo.visibleItemsInfo.isNotEmpty()) {
            RuntimeUiSession.Viewport(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        } else null
}

private enum class HudHelpControlKind { Switch, Dropdown, Integer, Color }

private data class HudHelpRequest(
    val topic: HudHelpTopicId,
    val title: String,
    val kind: HudHelpControlKind,
    val checked: Boolean = false,
    val selectedIndex: Int = 0,
    val options: List<String> = emptyList(),
    val disabledOptions: Set<Int> = emptySet(),
    val value: Int = 0,
    val etaMask: Int = 0,
    val etaStreet: Boolean = true,
    val etaOutputMode: Int = HudPrefs.ETA_OUTPUT_OFF,
    val presentation: HudPresentationPreview = HudPresentationPreview(),
    val colorSlot: HudTextColorSlot? = null,
    val warningFieldIndex: Int = 0,
    val compositeFieldIndex: Int = 0,
    val freeFieldOverlapIndex: Int = 0
)

private data class SteeringTransferDraft(
    val id: String? = null,
    val keyCode: Int = SteeringTransferPreferences.NO_KEY_CODE,
    val pressMode: String = SteeringTransferPreferences.PRESS_SINGLE,
    val packageName: String = SteeringTransferPreferences.EMPTY_PACKAGE,
    val windowProfile: String = SteeringTransferPreferences.PROFILE_SELECTED
)

@Composable
private fun rememberSessionViewport(
    session: RuntimeUiSession.Session,
    viewportKey: String,
    contentReady: Boolean
): SessionViewportState {
    val viewport = remember(session, viewportKey) { SessionViewportState(session.viewport(viewportKey)) }
    LaunchedEffect(viewport, contentReady) {
        if (contentReady && !viewport.restored) {
            // Cold placeholders must not clamp and overwrite a saved nonzero position.
            snapshotFlow { viewport.listState.layoutInfo.totalItemsCount }.first { it > 0 }
            viewport.listState.scrollToItem(viewport.initial.index, viewport.initial.offset)
            viewport.restored = true
        }
    }
    return viewport
}

private data class MapProfileEditorDraft(
    val originalSource: HudMapProfile.Source?,
    val original: HudMapProfile?,
    val draft: HudMapProfile
) {
    val canSave: Boolean get() = originalSource == null || original != draft
}

private data class DecodedMapProfileFrame(
    val session: Long,
    val revision: Long,
    val source: HudMapProfile.Source,
    val image: ImageBitmap
)

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun RuntimeApp(activity: MainActivity, uiSession: RuntimeUiSession.Session) {
    var snapshot by remember { mutableStateOf(activity.composeSnapshot()) }
    var selectedTab by remember(uiSession) { mutableStateOf(RuntimeTab.valueOf(uiSession.selectedTab())) }
    var selectedOptionsSectionKey by remember(uiSession) { mutableStateOf(uiSession.selectedOptionsSection()) }
    fun viewportContentReady(viewportKey: String): Boolean = when (viewportKey) {
        "apps" -> snapshot.appScanCacheAvailable || !snapshot.appScanInProgress
        "storage", "storage-days" -> snapshot.storageCacheAvailable || !snapshot.storageCalculating
        else -> true
    }
    val viewportStates = runtimeViewportKeys.associateWith { viewportKey ->
        key(viewportKey) { rememberSessionViewport(uiSession, viewportKey, viewportContentReady(viewportKey)) }
    }
    val appsScrollState = viewportStates.getValue("apps").listState
    val storageScrollState = viewportStates.getValue("storage").listState
    val storageDayScrollState = viewportStates.getValue("storage-days").listState
    val patchScrollState = viewportStates.getValue("patch").listState
    val hudCheckScrollState = viewportStates.getValue("hud-check").listState
    val optionsCategoryScrollState = viewportStates.getValue("options-categories").listState
    val optionsSectionScrollStates = viewportStates.filterKeys { it.startsWith("options:") }
        .mapKeys { it.key.removePrefix("options:") }.mapValues { it.value.listState }
    var storageLimitDraft by remember(snapshot.storageLimitGb) {
        mutableIntStateOf(snapshot.storageLimitGb)
    }
    var previousTab by remember(uiSession) { mutableStateOf(selectedTab) }
    var storageSortOldestFirst by rememberSaveable { mutableStateOf(false) }
    var selectedStorageDays by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var storageSelectionRevision by rememberSaveable { mutableIntStateOf(0) }
    var handledStorageShareLaunchId by remember { mutableStateOf(0L) }
    var handledSentryOperationIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var handledStorageSaveOperationIds by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var pendingStorageDeleteDays by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var storageDeleteQueue by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var storageDeleteBusy by remember { mutableStateOf(false) }
    var storageDeleteCurrentDay by remember { mutableStateOf("") }
    var storageDeleteStep by remember { mutableStateOf(0) }
    var storageDeleteTotal by remember { mutableStateOf(0) }
    var storageShareDays by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var storageShareBusy by remember { mutableStateOf(false) }
    var storageShareSummaryVisible by rememberSaveable { mutableStateOf(false) }
    var storageShareSummaryDayCount by rememberSaveable { mutableIntStateOf(0) }
    var storageShareSummaryFileCount by rememberSaveable { mutableIntStateOf(0) }
    var storageShareSummaryBytes by rememberSaveable { mutableLongStateOf(0L) }
    var sentryCommentVisible by rememberSaveable { mutableStateOf(false) }
    var sentryCommentDraft by rememberSaveable { mutableStateOf("") }
    var sentryCommentSubmitting by remember { mutableStateOf(false) }
    var sentryUploadCooldownUntilMs by rememberSaveable { mutableStateOf(0L) }
    var sentryUploadCooldownRemaining by remember { mutableIntStateOf(0) }
    val storageLogShares by StorageLogShareWorkflow.snapshots.collectAsState()
    val configurationExport by VehicleConfigurationExport.snapshot.collectAsState()
    val storageLogSharePreparationBusy = storageLogShares.any {
        storageLogSharePreparationBusy(it.phase)
    }
    val configurationShareBusy = configurationExport?.let { configurationExportBusy(it.phase) } ?: false
    var configurationShareVisible by rememberSaveable { mutableStateOf(false) }
    var configurationStartFailed by remember { mutableStateOf(false) }
    var logcatBusy by remember { mutableStateOf(false) }
    var liveHudStatus by remember { mutableStateOf(snapshot.hudStatus) }
    var showSetupDialog by rememberSaveable { mutableStateOf(activity.composeShouldShowBackgroundReminder()) }
    var showAdbReminder by remember { mutableStateOf(activity.composeShowAdbReminder()) }
    var autoUpdateCheckEnabled by rememberSaveable { mutableStateOf(AppUpdateManager.isAutoCheckEnabled(activity)) }
    var betaChannelEnabled by rememberSaveable { mutableStateOf(AppUpdateManager.isBetaChannelEnabled(activity)) }
    var updateHintEnabled by rememberSaveable { mutableStateOf(UpdateHintManager.isEnabled(activity)) }
    var updateHintAppearance by remember { mutableStateOf(UpdateHintManager.appearance(activity)) }
    var showUpdateHintSettings by rememberSaveable { mutableStateOf(false) }
    val updateSnapshot by AppUpdateManager.snapshot.collectAsState()
    val updatePresentationAllowed by AppUpdateManager.presentationAllowed.collectAsState()
    val updateOperation by AppUpdateManager.operationSnapshot.collectAsState()
    val pendingHintRouteResultId by UpdateHintManager.pendingRouteResultId.collectAsState()
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showSupportDialog by rememberSaveable { mutableStateOf(false) }
    val updateState = updateCheckStateFor(updateSnapshot, updateOperation)
    var pendingPatchProfile by rememberSaveable { mutableStateOf("") }
    var pendingPatchDestructive by rememberSaveable { mutableStateOf(false) }
    var pendingPatchFileConfirmProfile by rememberSaveable { mutableStateOf("") }
    var pendingPatchFilePickerProfile by rememberSaveable { mutableStateOf("") }
    var patchSourceError by rememberSaveable { mutableStateOf("") }
    var patchActionPendingProfiles by remember { mutableStateOf(emptySet<String>()) }
    var pendingNavigatorAssetId by rememberSaveable { mutableStateOf("") }
    var navigatorAssetErrorId by rememberSaveable { mutableStateOf("") }
    var navigatorAssetActionPending by remember { mutableStateOf(false) }
    var appInForeground by remember { mutableStateOf(false) }
    var mapProfileEditor by remember(uiSession) { mutableStateOf<MapProfileEditorDraft?>(null) }
    var mapProfileDeleteTarget by remember { mutableStateOf<HudMapProfile.Source?>(null) }
    var mapProfileSaving by remember { mutableStateOf(false) }
    var mapProfileDeleting by remember { mutableStateOf(false) }
    var mapProfileError by remember { mutableStateOf("") }
    var mapProfileShowRequested by remember { mutableStateOf(false) }
    var activeMapProfileSession by remember { mutableLongStateOf(0L) }
    var decodedMapProfileFrame by remember(uiSession) {
        mutableStateOf<DecodedMapProfileFrame?>(null)
    }
    val updateScope = rememberCoroutineScope()
    val latestSelectedTab by rememberUpdatedState(selectedTab)
    val palette = remember(snapshot.darkTheme) {
        if (snapshot.darkTheme) darkPalette() else lightPalette()
    }
    val language = remember(snapshot.uiLanguage) { Language.fromCode(snapshot.uiLanguage) }
    val copy = remember(language) { runtimeCopy(language) }
    var guideEntry by remember { mutableStateOf<GuideEntry?>(null) }
    val guideOpen = guideEntry != null
    val shareCopy = remember(copy.language) { shareCopy(copy.language) }
    val blockingUiFlow = when {
        guideOpen -> "quick-guide"
        showSupportDialog -> "support"
        showSetupDialog -> "setup"
        showAdbReminder -> "adb-reauthorization"
        storageShareSummaryVisible || sentryCommentVisible -> "storage-share-consent"
        showUpdateHintSettings -> "update-hint-settings"
        showUpdateDialog -> "update"
        pendingStorageDeleteDays.isNotEmpty() || storageDeleteBusy -> "storage-delete"
        configurationShareVisible -> "configuration-share"
        pendingNavigatorAssetId.isNotEmpty() || navigatorAssetErrorId.isNotEmpty()
            || navigatorAssetActionPending -> "navigator-asset"
        pendingPatchFileConfirmProfile.isNotEmpty() || patchSourceError.isNotEmpty()
            || pendingPatchProfile.isNotEmpty() -> "patch"
        else -> ""
    }
    val guideEnabled = blockingUiFlow.isEmpty() && !snapshot.hudCheck.running && !snapshot.shanghai.isBusy()
        && !snapshot.mapProfileCalibration.running && !mapProfileShowRequested && snapshot.mapLive?.running != true
    val latestGuideEnabled by rememberUpdatedState(guideEnabled)

    fun captureUiSession() {
        uiSession.select(selectedTab.name, selectedOptionsSectionKey)
        viewportStates.forEach { (viewportKey, viewport) ->
            uiSession.recordViewport(viewportKey, viewport.position())
        }
    }
    val latestCaptureUiSession by rememberUpdatedState(::captureUiSession)

    //keeps this HUD step isolated so cluster payload behavior stays predictable.
    fun refresh() {
        val refreshed = activity.composeSnapshot()
        showAdbReminder = activity.composeShowAdbReminder()
        if (snapshot != refreshed) snapshot = refreshed
        if (liveHudStatus != refreshed.hudStatus) liveHudStatus = refreshed.hudStatus
    }

    fun requestTabStateRefresh(tab: RuntimeTab, reason: String) {
        when (tab) {
            RuntimeTab.Apps -> activity.composeRequestRuntimeUiStateRefresh(false, reason)
            RuntimeTab.Storage -> activity.composeRequestStorageRefresh(false)
            RuntimeTab.Patch -> activity.composeRequestPatchUiStateRefresh(reason)
            RuntimeTab.Options,
            RuntimeTab.HudCheck -> Unit
        }
    }

    //keeps this HUD step isolated so cluster payload behavior stays predictable.
    fun runAction(action: () -> Unit) {
        action()
        refresh()
    }

    fun openMapProfileEditor(source: HudMapProfile.Source) {
        val original = snapshot.mapProfiles[source]
        mapProfileError = ""
        mapProfileShowRequested = false
        mapProfileEditor = MapProfileEditorDraft(
            originalSource = original?.source,
            original = original,
            draft = original ?: HudMapProfile.defaults(source)
        )
    }

    fun closeMapProfileEditor() {
        activity.composeStopMapProfile("editor-close")
        mapProfileShowRequested = false
        mapProfileEditor = null
        mapProfileError = ""
        refresh()
    }

    fun changeMapProfileDraft(profile: HudMapProfile) {
        val editor = mapProfileEditor ?: return
        mapProfileEditor = editor.copy(draft = profile)
        if (snapshot.mapProfileCalibration.running || mapProfileShowRequested) {
            activity.composeUpdateMapProfile(profile)
        }
    }

    fun saveMapProfile() {
        val editor = mapProfileEditor ?: return
        if (mapProfileSaving || !editor.canSave) return
        mapProfileSaving = true
        mapProfileError = ""
        updateScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    activity.composeSaveMapProfile(editor.originalSource, editor.draft)
                }
            } catch (error: Exception) {
                AppEventLogger.event(activity, FailureDiagnostics.format(
                    error, "map_profile", "save_ui"))
                false
            }
            mapProfileSaving = false
            val currentEditor = mapProfileEditor
            if (currentEditor != null
                && currentEditor.originalSource == editor.originalSource
                && currentEditor.draft == editor.draft) {
                if (saved) {
                    mapProfileEditor = currentEditor.copy(
                        originalSource = currentEditor.draft.source,
                        original = currentEditor.draft
                    )
                } else {
                    mapProfileError = language.choose(
                        "Не вдалося зберегти профіль мапи.",
                        "Could not save the map profile.",
                        "Не удалось сохранить профиль карты.")
                }
            }
            refresh()
        }
    }

    fun deleteMapProfile(source: HudMapProfile.Source) {
        if (mapProfileDeleting) return
        mapProfileDeleting = true
        updateScope.launch {
            val deleted = try {
                withContext(Dispatchers.IO) { activity.composeDeleteMapProfile(source) }
            } catch (error: Exception) {
                AppEventLogger.event(activity, FailureDiagnostics.format(
                    error, "map_profile", "delete_ui"))
                false
            }
            mapProfileDeleting = false
            mapProfileDeleteTarget = null
            if (!deleted) {
                mapProfileError = language.choose(
                    "Не вдалося видалити профіль мапи.",
                    "Could not delete the map profile.",
                    "Не удалось удалить профиль карты.")
            } else {
                mapProfileError = ""
            }
            refresh()
        }
    }

    LaunchedEffect(
        snapshot.mapProfileCalibration.running,
        snapshot.mapProfileCalibration.session,
        snapshot.mapProfileCalibration.reason,
        activeMapProfileSession
    ) {
        val calibration = snapshot.mapProfileCalibration
        if (calibration.running) {
            activeMapProfileSession = calibration.session
            mapProfileShowRequested = true
        } else if (activeMapProfileSession != 0L) {
            activeMapProfileSession = 0L
            mapProfileShowRequested = false
        } else if (mapProfileShowRequested && calibration.reason != "stopped") {
            mapProfileShowRequested = false
        }
    }

    LaunchedEffect(
        snapshot.mapProfileCalibration.running,
        snapshot.mapProfileCalibration.session,
        snapshot.mapProfileCalibration.frameReady,
        snapshot.mapProfileCalibration.frameRevision
    ) {
        val calibration = snapshot.mapProfileCalibration
        if (!calibration.running) {
            decodedMapProfileFrame = null
            return@LaunchedEffect
        }
        if (!calibration.frameReady || calibration.frameRevision < 0L) return@LaunchedEffect
        val session = calibration.session
        val revision = calibration.frameRevision
        val source = calibration.draft?.source ?: return@LaunchedEffect
        val png = calibration.png()
        if (png.isEmpty()) return@LaunchedEffect
        val decoded = withContext(Dispatchers.Default) {
            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return@withContext null
            if (bitmap.width != 300 || bitmap.height != 180) {
                bitmap.recycle()
                null
            } else {
                bitmap.asImageBitmap()
            }
        }
        if (decoded != null) {
            decodedMapProfileFrame = DecodedMapProfileFrame(session, revision, source, decoded)
        }
    }

    fun startNavigatorAssetDownload(assetId: String) {
        if (navigatorAssetActionPending) return
        navigatorAssetActionPending = true
        updateScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    activity.composeStartNavigatorAssetDownload(assetId)
                }
            } catch (error: Exception) {
                AppEventLogger.event(activity, FailureDiagnostics.format(
                    error, "navigator_asset", "download_admission"))
                activity.composeAppendStatus(language.choose(
                    "Не вдалося розпочати завантаження ресурсу навігатора.",
                    "Could not start the navigator asset download.",
                    "Не удалось начать загрузку ресурса навигатора.") + " " + error.toString())
            } finally {
                navigatorAssetActionPending = false
                refresh()
            }
        }
    }

    fun installNavigatorAsset(assetId: String) {
        if (navigatorAssetActionPending) return
        if (!activity.composeCanInstallNavigatorApks()) {
            activity.composeOpenNavigatorInstallPermission()
            return
        }
        navigatorAssetActionPending = true
        updateScope.launch {
            try {
                val destructive = withContext(Dispatchers.IO) {
                    activity.composeNavigatorAssetRequiresDestructiveConfirm(assetId)
                }
                if (destructive) {
                    pendingNavigatorAssetId = assetId
                } else {
                    withContext(Dispatchers.IO) {
                        activity.composeInstallNavigatorAsset(assetId, false)
                    }
                }
            } catch (error: Exception) {
                AppEventLogger.event(activity, FailureDiagnostics.format(
                    error, "navigator_asset", "install_admission"))
                activity.composeAppendStatus(language.choose(
                    "Не вдалося перевірити можливість встановлення ресурсу навігатора.",
                    "Could not check whether the navigator asset can be installed.",
                    "Не удалось проверить возможность установки ресурса навигатора.")
                        + " " + error.toString())
            } finally {
                navigatorAssetActionPending = false
                refresh()
            }
        }
    }

    fun restoreNavigatorAsset(assetId: String) {
        if (navigatorAssetActionPending) return
        if (!activity.composeCanInstallNavigatorApks()) {
            activity.composeOpenNavigatorInstallPermission()
            return
        }
        navigatorAssetActionPending = true
        updateScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    activity.composeRestoreNavigatorAsset(assetId)
                }
            } catch (error: Exception) {
                AppEventLogger.event(activity, FailureDiagnostics.format(
                    error, "navigator_asset", "restore"))
                activity.composeAppendStatus(language.choose(
                    "Не вдалося відновити ресурс навігатора.",
                    "Could not restore the navigator asset.",
                    "Не удалось восстановить ресурс навигатора.") + " " + error.toString())
            } finally {
                navigatorAssetActionPending = false
                refresh()
            }
        }
    }

    val apkPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val profileId = pendingPatchFilePickerProfile
        pendingPatchFilePickerProfile = ""
        if (uri == null) {
            patchActionPendingProfiles = patchActionPendingProfiles - profileId
            return@rememberLauncherForActivityResult
        }
        if (profileId.isEmpty()) return@rememberLauncherForActivityResult
        updateScope.launch {
            try {
                val displayName = withContext(Dispatchers.IO) {
                    activity.composePatchSourceDisplayName(uri)
                }
                patchActionPendingProfiles = patchActionPendingProfiles + profileId
                withContext(Dispatchers.IO) {
                    activity.composeSelectPatchSource(profileId, uri, displayName)
                }
            } catch (error: Exception) {
                val message = error.message.orEmpty()
                patchSourceError = if (message.startsWith("Unsupported source format")) {
                    copy.patchUnsupportedFileText
                } else {
                    message.ifEmpty { copy.patchSelectionErrorText }
                }
            } finally {
                patchActionPendingProfiles = patchActionPendingProfiles - profileId
            }
            refresh()
        }
    }

    //runs storage deletion as folder steps so the UI can stay responsive without a pre-scan.
    fun beginStorageDelete(days: List<String>) {
        if (days.isEmpty() || storageDeleteBusy || storageShareBusy || storageLogSharePreparationBusy) {
            return
        }
        if (!activity.composeTryStartBlockingUiFlow("storage-delete")) {
            return
        }
        pendingStorageDeleteDays = emptyList()
        storageDeleteQueue = days
        storageDeleteCurrentDay = days.first()
        storageDeleteStep = 1
        storageDeleteTotal = days.size
        storageDeleteBusy = true
    }

    fun beginStorageShare(days: List<String>) {
        if (days.isEmpty() || storageDeleteBusy || storageShareBusy || storageLogSharePreparationBusy ||
            configurationShareBusy) {
            return
        }
        storageShareDays = days
        storageShareBusy = true
        updateScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    activity.composeDescribeStorageShareDays(days)
                }
                if (summary.ok) {
                    storageShareSummaryDayCount = summary.dayCount
                    storageShareSummaryFileCount = summary.fileCount
                    storageShareSummaryBytes = summary.sourceBytes
                    storageShareSummaryVisible = true
                } else {
                    storageShareDays = emptyList()
                    activity.composeAppendStatus("Storage share failed: ${summary.detail}")
                }
            } catch (error: Exception) {
                storageShareDays = emptyList()
                storageShareSummaryVisible = false
                activity.composeAppendStatus(
                    "Storage share failed: ${error.message ?: error.javaClass.simpleName}"
                )
            } finally {
                storageShareBusy = false
            }
        }
    }

    fun startStorageExport(destination: ArchiveExportDestination, report: SentryLogReport? = null) {
        if (activity.composeBeginStorageShare(
                storageShareDays.toList(),
                destination,
                storageShareSummaryFileCount,
                storageShareSummaryBytes,
                report,
                storageSelectionRevision
            )) {
            storageShareSummaryVisible = false
            storageShareDays = emptyList()
        } else {
            activity.composeAppendStatus("Storage share already running")
        }
    }

    fun runLogcatAction(start: Boolean) {
        if (logcatBusy) return
        logcatBusy = true
        updateScope.launch {
            withContext(Dispatchers.IO) {
                if (start) activity.composeStartLogcat() else activity.composeStopLogcat()
            }
            logcatBusy = false
            refresh()
        }
    }

    fun beginConfigurationExport(saveAs: Boolean) {
        if (configurationShareBusy) return
        if (activity.composeBeginConfigurationExport(saveAs)) {
            configurationShareVisible = false
            configurationStartFailed = false
        } else {
            configurationStartFailed = true
        }
    }

    LaunchedEffect(sentryUploadCooldownUntilMs) {
        val deadline = sentryUploadCooldownUntilMs
        if (deadline <= 0L) {
            sentryUploadCooldownRemaining = 0
            return@LaunchedEffect
        }
        while (true) {
            val remainingMs = deadline - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) break
            sentryUploadCooldownRemaining = ((remainingMs + 999L) / 1000L)
                .toInt()
                .coerceIn(1, 30)
            delay(minOf(1000L, remainingMs))
        }
        sentryUploadCooldownRemaining = 0
        sentryUploadCooldownUntilMs = 0L
    }

    LaunchedEffect(blockingUiFlow) {
        activity.composeReportMainUiState(blockingUiFlow)
    }

    LaunchedEffect(activity, updateSnapshot.dialogRequested, updateSnapshot.manual,
        updatePresentationAllowed, appInForeground, showSetupDialog, guideOpen) {
        if (guideOpen || !updateSnapshot.dialogRequested || !appInForeground || showSetupDialog ||
            !updateSnapshot.manual && !updatePresentationAllowed) {
            showUpdateDialog = false
            return@LaunchedEffect
        }
        while (!activity.composeTryStartBlockingUiFlow("update")) {
            delay(250L)
        }
        showUpdateDialog = true
    }

    LaunchedEffect(language, palette.dark) {
        UpdateHintManager.setPresentation(language.code, palette.dark)
    }

    LaunchedEffect(pendingHintRouteResultId, appInForeground, guideOpen) {
        val resultId = pendingHintRouteResultId ?: return@LaunchedEffect
        if (guideOpen || !appInForeground) return@LaunchedEffect
        selectedTab = RuntimeTab.Options
        selectedOptionsSectionKey = OptionsSectionKey.RuntimePermissions.id
        optionsCategoryScrollState.scrollToItem(0)
        optionsSectionScrollStates.getValue(OptionsSectionKey.RuntimePermissions.id).scrollToItem(0)
        UpdateHintManager.consumeRouteRequest(resultId)
    }

    LaunchedEffect(uiSession) {
        snapshotFlow {
            (selectedTab to selectedOptionsSectionKey) to viewportStates.mapValues { it.value.position() }
        }.collect { latestCaptureUiSession() }
    }

    LaunchedEffect(selectedTab) {
        if (previousTab == RuntimeTab.HudCheck && selectedTab != RuntimeTab.HudCheck) {
            runAction { activity.composeHudCheckStop("tab-change") }
        }
        previousTab = selectedTab
        val reason = "tab-${selectedTab.name.lowercase(Locale.ROOT)}"
        requestTabStateRefresh(selectedTab, reason)
    }

    LaunchedEffect(selectedTab, selectedOptionsSectionKey, snapshot.mapSettings.mode) {
        val profileEditorVisible = selectedTab == RuntimeTab.Options
                && selectedOptionsSectionKey == "map-display"
                && snapshot.mapSettings.mode != HudMapSettings.OFF
        if (!profileEditorVisible) {
            if (snapshot.mapProfileCalibration.running || mapProfileShowRequested) {
                activity.composeStopMapProfile("map-profile-exit")
            }
            mapProfileShowRequested = false
            mapProfileDeleteTarget = null
            if (mapProfileEditor != null) {
                mapProfileEditor = null
                mapProfileError = ""
            }
        }
    }

    LaunchedEffect(snapshot.shareLaunchId, snapshot.shareLaunchDays) {
        val launchId = snapshot.shareLaunchId
        if (launchId <= handledStorageShareLaunchId || launchId == 0L) {
            return@LaunchedEffect
        }
        val sharedDays = snapshot.shareLaunchDays.toSet()
        if (sharedDays.isNotEmpty()) {
            selectedStorageDays = selectedStorageDays.filterNot { it in sharedDays }
        }
        handledStorageShareLaunchId = launchId
        activity.composeAcknowledgeShareLaunch(launchId)
    }

    LaunchedEffect(storageLogShares, storageSelectionRevision) {
        storageLogShares.forEach { operation ->
            if (operation.destination == ArchiveExportDestination.SAVE_AS &&
                operation.phase == StorageLogSharePhase.SAVE_RESULT &&
                operation.saveSucceeded == true &&
                operation.operationId !in handledStorageSaveOperationIds
            ) {
                handledStorageSaveOperationIds = handledStorageSaveOperationIds + operation.operationId
                if (operation.selectionRevision == storageSelectionRevision) {
                    val savedDays = operation.selectedDays.toSet()
                    if (savedDays.isNotEmpty()) {
                        selectedStorageDays = selectedStorageDays.filterNot { it in savedDays }
                        storageSelectionRevision += 1
                    }
                }
            }
            if (operation.operationId in handledSentryOperationIds) return@forEach
            if (!operation.toDeveloper) return@forEach
            if (operation.phase != StorageLogSharePhase.SENT && operation.phase != StorageLogSharePhase.READY) {
                return@forEach
            }
            handledSentryOperationIds = handledSentryOperationIds + operation.operationId
            if (operation.selectionRevision == storageSelectionRevision) {
                val completedDays = operation.selectedDays.toSet()
                if (completedDays.isNotEmpty()) {
                    selectedStorageDays = selectedStorageDays.filterNot { it in completedDays }
                    storageSelectionRevision += 1
                }
            }
        }
    }

    DisposableEffect(activity) {
        activity.composeSetSnapshotInvalidationListener { refresh() }
        appInForeground = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val observer = LifecycleEventObserver { _, event ->
            //guard auto-check so background launches do not show update UI over a hidden app.
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    appInForeground = true
                    when (latestSelectedTab) {
                        RuntimeTab.Storage -> activity.composeRequestStorageRefresh(false)
                        RuntimeTab.Patch -> activity.composeRequestPatchUiStateRefresh(
                            false,
                            "activity-resume-patch"
                        )
                        RuntimeTab.Apps,
                        RuntimeTab.Options,
                        RuntimeTab.HudCheck -> Unit
                    }
                }
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                Lifecycle.Event.ON_DESTROY -> {
                    latestCaptureUiSession()
                    appInForeground = false
                }
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose {
            latestCaptureUiSession()
            activity.lifecycle.removeObserver(observer)
            activity.composeSetSnapshotInvalidationListener(null)
        }
    }

    LaunchedEffect(appInForeground) {
        if (!appInForeground) {
            return@LaunchedEffect
        }
        var invitationPending = HudRuntimeUpgradeGuard.guideInvitationPending(activity)
        var lastBackgroundRequestAt = SystemClock.elapsedRealtime()
        while (true) {
            delay(1000L)
            if (invitationPending && latestGuideEnabled && activity.composeTryStartGuideInvitation()) {
                invitationPending = false
                guideEntry = GuideEntry.Invitation
            }
            val assetStateChanging = snapshot.navigatorAssets.any {
                    it.state == NavigatorAssetManager.DOWNLOADING
                            || it.state == NavigatorAssetManager.VERIFYING
                            || it.state == NavigatorAssetManager.INSTALL_REQUESTED
                            || it.state == NavigatorAssetManager.UNINSTALL_REQUESTED
            }
            val patchWasBusy = snapshot.patchOperations.any { it.busy }
            val now = SystemClock.elapsedRealtime()
            if (now - lastBackgroundRequestAt >= FOREGROUND_UI_REFRESH_REQUEST_MS) {
                activity.composeRequestRuntimeUiStateRefresh(false, "foreground-periodic")
                lastBackgroundRequestAt = now
            }
            if (assetStateChanging || patchWasBusy) {
                activity.composeRequestNavigatorAssetUiStateRefresh("foreground-asset-periodic")
            }
            val deliveryStatus = activity.composeHudDeliveryStatus()
            if (liveHudStatus != deliveryStatus) {
                liveHudStatus = deliveryStatus
            }
        }
    }

    LaunchedEffect(storageDeleteBusy, storageDeleteQueue) {
        if (!storageDeleteBusy) {
            return@LaunchedEffect
        }
        if (storageDeleteQueue.isEmpty()) {
            storageDeleteBusy = false
            storageDeleteQueue = emptyList()
            storageDeleteCurrentDay = ""
            storageDeleteStep = 0
            storageDeleteTotal = 0
            selectedStorageDays = emptyList()
            storageSelectionRevision += 1
            refresh()
            return@LaunchedEffect
        }
        val results = withContext(Dispatchers.IO + NonCancellable) {
            activity.composeDeleteStorageDays(storageDeleteQueue) { day, step, total ->
                activity.runOnUiThread {
                    storageDeleteCurrentDay = day
                    storageDeleteStep = step
                    storageDeleteTotal = total
                }
            }
        }
        results.forEach { result ->
            activity.composeAppendStatus("Storage delete ${result.day}: ${result.message}")
        }
        storageDeleteBusy = false
        storageDeleteQueue = emptyList()
        storageDeleteCurrentDay = ""
        storageDeleteStep = 0
        storageDeleteTotal = 0
        selectedStorageDays = emptyList()
        storageSelectionRevision += 1
        refresh()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 18.dp, vertical = 12.dp)
        ) {
            Header(
                copy = copy,
                palette = palette,
                snapshot = snapshot,
                hudStatus = liveHudStatus,
                onLanguage = { selected -> runAction { activity.composeSetUiLanguage(selected.code) } },
                onTheme = { dark -> runAction { activity.composeSetDarkTheme(dark) } },
                onSupportClick = { showSupportDialog = true },
                guideEnabled = guideEnabled,
                onGuideClick = {
                    if (activity.composeTryStartBlockingUiFlow("quick-guide")) guideEntry = GuideEntry.Picker
                }
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(top = 10.dp)
            ) {
                when (selectedTab) {
                    RuntimeTab.Options -> OptionsTab(
                        copy = copy,
                        palette = palette,
                        snapshot = snapshot,
                        activity = activity,
                        runAction = ::runAction,
                        selectedSectionKey = selectedOptionsSectionKey,
                        onSelectedSectionKeyChange = { selectedOptionsSectionKey = it },
                        categoryScrollState = optionsCategoryScrollState,
                        sectionScrollStates = optionsSectionScrollStates,
                        autoUpdateCheckEnabled = autoUpdateCheckEnabled,
                        onAutoUpdateCheckChange = { enabled ->
                            autoUpdateCheckEnabled = enabled
                            AppUpdateManager.setAutoCheckEnabled(activity, enabled)
                        },
                        betaChannelEnabled = betaChannelEnabled,
                        onBetaChannelChange = { enabled ->
                            betaChannelEnabled = enabled
                            AppUpdateManager.setBetaChannelEnabled(activity, enabled)
                        },
                        onManualUpdateCheck = { AppUpdateManager.requestManualCheck(activity) },
                        updateHintEnabled = updateHintEnabled,
                        onUpdateHintChange = { enabled ->
                            updateHintEnabled = enabled
                            UpdateHintManager.setEnabled(activity, enabled)
                        },
                        onUpdateHintSettings = {
                            if (activity.composeTryStartBlockingUiFlow("update-hint-settings")) {
                                showUpdateHintSettings = true
                            }
                        },
                        onDisableBgApps = {
                            if (activity.composeTryStartBlockingUiFlow("setup")) {
                                showSetupDialog = true
                            }
                        },
                        onShutdownClick = { runAction { activity.composeShutdownAndExit() } },
                        dashboardWidget = snapshot.dashboardWidgetState,
                        widgetOverlayPermission = snapshot.dashboardWidgetOverlayPermission,
                        onDashboardWidgetChange = { value ->
                            runAction { activity.composeSetDashboardWidgetState(value) }
                        },
                        onWidgetPermissionRequest = {
                            runAction { activity.composeRequestDashboardWidgetPermission() }
                        },
                        onOpenMapProfile = ::openMapProfileEditor,
                        onDeleteMapProfile = { source -> mapProfileDeleteTarget = source }
                    )
                    RuntimeTab.Apps -> AppsTab(
                        copy = copy,
                        palette = palette,
                        scrollState = appsScrollState,
                        snapshot = snapshot,
                        activity = activity,
                        runAction = ::runAction,
                        onDownloadAsset = ::startNavigatorAssetDownload,
                        onInstallAsset = ::installNavigatorAsset,
                        onRestoreAsset = ::restoreNavigatorAsset,
                        onShowAssetError = { navigatorAssetErrorId = it }
                    )
                    RuntimeTab.Storage -> StorageTab(
                        copy = copy,
                        palette = palette,
                        scrollState = storageScrollState,
                        dayScrollState = storageDayScrollState,
                        snapshot = snapshot,
                        configurationShareBusy = configurationShareBusy || storageLogSharePreparationBusy,
                        logcatBusy = logcatBusy,
                        logcatLocked = snapshot.shanghai.isBusy(),
                        onStartLogcat = { runLogcatAction(true) },
                        onStopLogcat = { runLogcatAction(false) },
                        onShareConfiguration = {
                            if (!configurationShareBusy && !storageLogSharePreparationBusy
                                && activity.composeTryStartBlockingUiFlow("configuration-share")) {
                                configurationStartFailed = false
                                configurationShareVisible = true
                            }
                        },
                        sortOldestFirst = storageSortOldestFirst,
                        selectedDays = selectedStorageDays,
                        storageActionBusy = storageDeleteBusy || storageShareBusy || storageLogSharePreparationBusy,
                        storageSortBusy = storageDeleteBusy,
                        storageLimitDraft = storageLimitDraft,
                        onStorageLimitDraftChange = { storageLimitDraft = it },
                        onStorageLimitGb = { value -> runAction { activity.composeSetStorageLimitGb(value) } },
                        onSortOldestFirst = { storageSortOldestFirst = it },
                        onToggleDay = { day ->
                            selectedStorageDays = if (selectedStorageDays.contains(day)) {
                                selectedStorageDays - day
                            } else {
                                selectedStorageDays + day
                            }
                            storageSelectionRevision += 1
                        },
                        onDeleteSelected = { deletableSelectedDays ->
                            if (activity.composeTryStartBlockingUiFlow("storage-delete")) {
                                pendingStorageDeleteDays = deletableSelectedDays
                            }
                        },
                        onShareSelected = ::beginStorageShare
                    )
                    RuntimeTab.Patch -> PatchTab(
                        copy = copy,
                        palette = palette,
                        scrollState = patchScrollState,
                        snapshot = snapshot,
                        actionPendingProfiles = patchActionPendingProfiles,
                        onSelectFile = { profileId ->
                            if (!patchActionPendingProfiles.contains(profileId)) {
                                pendingPatchFileConfirmProfile = profileId
                            }
                        },
                        onClear = { profileId ->
                            runAction { activity.composeClearPatchSource(profileId) }
                        },
                        onCheck = { profileId ->
                            if (!patchActionPendingProfiles.contains(profileId)) {
                                patchActionPendingProfiles = patchActionPendingProfiles + profileId
                                updateScope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            activity.composeCheckNavigatorPatch(profileId)
                                        }
                                    } catch (error: Exception) {
                                        activity.composeAppendStatus("Patch check failed: ${error.message}")
                                    } finally {
                                        patchActionPendingProfiles =
                                            patchActionPendingProfiles - profileId
                                    }
                                    refresh()
                                }
                            }
                        },
                        onPatch = { profileId ->
                            if (!activity.composeCanInstallNavigatorApks()) {
                                activity.composeOpenNavigatorInstallPermission()
                            } else {
                                pendingPatchProfile = profileId
                                pendingPatchDestructive =
                                    activity.composeNavigatorPatchIsDestructive(profileId)
                            }
                        },
                        onRestore = { profileId ->
                            if (!activity.composeCanInstallNavigatorApks()) {
                                activity.composeOpenNavigatorInstallPermission()
                            } else if (!patchActionPendingProfiles.contains(profileId)) {
                                patchActionPendingProfiles = patchActionPendingProfiles + profileId
                                updateScope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            activity.composeRestoreNavigator(profileId)
                                        }
                                    } catch (error: Exception) {
                                        activity.composeAppendStatus("Restore failed: ${error.message}")
                                    } finally {
                                        patchActionPendingProfiles =
                                            patchActionPendingProfiles - profileId
                                    }
                                    refresh()
                                }
                            }
                        }
                    )
                    RuntimeTab.HudCheck -> HudCheckTab(
                        copy = copy,
                        palette = palette,
                        scrollState = hudCheckScrollState,
                        snapshot = snapshot,
                        activity = activity,
                        runAction = ::runAction
                    )
                }
            }

            BottomTabs(copy, palette, selectedTab) { selectedTab = it }
        }

        OperationProgressStack(
            copy = copy,
            shareCopy = shareCopy,
            palette = palette,
            patchOperations = snapshot.patchOperations,
            storageLogShares = storageLogShares,
            configurationExport = configurationExport,
            onCancelShare = { id -> activity.composeCancelStorageShare(id) },
            onCloseShare = { id -> activity.composeDismissStorageShare(id) },
            onCancelConfiguration = { activity.composeCancelConfigurationExport() },
            onCloseConfiguration = { activity.composeDismissConfigurationExport() },
            onShareConfiguration = { activity.composeShareConfigurationExport() },
            onSaveConfiguration = { id -> activity.composeSaveConfigurationExport(id) },
            onCancelPatch = { profileId ->
                updateScope.launch {
                    withContext(Dispatchers.IO) {
                        activity.composeCancelNavigatorPatch(profileId)
                    }
                    refresh()
                }
            },
            onDismissPatch = { profileId ->
                updateScope.launch {
                    withContext(Dispatchers.IO) {
                        activity.composeDismissNavigatorPatch(profileId)
                    }
                    refresh()
                }
            }
        )

        if (showSupportDialog) {
            SupportDialog(language, palette) { showSupportDialog = false }
        }
        if (showSetupDialog && !showSupportDialog) {
            SetupReminderOverlay(
                copy = copy,
                palette = palette,
                onSupport = { showSupportDialog = true },
                onPrimary = {
                    showSetupDialog = false
                    runAction { activity.composeOpenBackgroundSettingsFromReminder() }
                },
                onDismiss = {
                    showSetupDialog = false
                    runAction { activity.composeDismissBackgroundReminder() }
                }
            )
        }

        if (showAdbReminder && blockingUiFlow == "adb-reauthorization") {
            AdbReminderOverlay(language, palette) {
                runAction { activity.composeConfirmAdbReminder() }
            }
        }
        if (showUpdateDialog) {
            UpdateCheckOverlay(
                copy = copy,
                palette = palette,
                language = copy.language,
                state = updateState,
                onCancel = { updateOperation?.let { AppUpdateManager.cancelUpdate(it.id) } },
                onUpdate = {
                    val offered = when (val state = updateState) {
                        is UpdateCheckState.Available -> state.info
                        is UpdateCheckState.Ready -> state.info
                        else -> null
                    }
                    val operation = updateOperation
                    if (operation?.phase == AppUpdateOperationPhase.READY &&
                        offered?.version == operation.update.version
                    ) {
                        AppUpdateManager.retryReadyInstall()
                    } else if (offered != null) {
                        UpdateHintManager.onInstallStarted(updateSnapshot.resultId)
                        AppUpdateManager.startDownload(activity, offered)
                    }
                },
                onClose = {
                    AppUpdateManager.dismissResult()
                    showUpdateDialog = false
                }
            )
        }


        if (showUpdateHintSettings) {
            UpdateHintSettingsDialog(
                copy = copy,
                palette = palette,
                appearance = updateHintAppearance,
                onAppearanceChange = { changed ->
                    updateHintAppearance = changed.normalized()
                    UpdateHintManager.setAppearance(activity, updateHintAppearance)
                },
                onClose = { showUpdateHintSettings = false }
            )
        }

        if (pendingPatchProfile.isNotEmpty()) {
            val row = snapshot.patchRows.firstOrNull { it.profileId == pendingPatchProfile }
            PatchConfirmOverlay(
                copy = copy,
                palette = palette,
                navigator = row?.label ?: pendingPatchProfile,
                destructive = pendingPatchDestructive,
                onConfirm = {
                    if (!patchActionPendingProfiles.contains(pendingPatchProfile)) {
                        val profileId = pendingPatchProfile
                        val destructiveApproved = pendingPatchDestructive
                        pendingPatchProfile = ""
                        patchActionPendingProfiles = patchActionPendingProfiles + profileId
                        updateScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    activity.composeApplyNavigatorPatch(
                                        profileId,
                                        destructiveApproved
                                    )
                                }
                            } catch (error: Exception) {
                                activity.composeAppendStatus("Patch failed: ${error.message}")
                            } finally {
                                patchActionPendingProfiles =
                                    patchActionPendingProfiles - profileId
                            }
                            refresh()
                        }
                    }
                },
                onDismiss = { pendingPatchProfile = "" }
            )
        }

        if (pendingNavigatorAssetId.isNotEmpty()) {
            val asset = snapshot.navigatorAssets.firstOrNull { it.id == pendingNavigatorAssetId }
            if (asset != null) {
                NavigatorAssetConfirmOverlay(
                    copy = copy,
                    palette = palette,
                    asset = asset,
                    onConfirm = {
                        if (!navigatorAssetActionPending) {
                            val assetId = pendingNavigatorAssetId
                            pendingNavigatorAssetId = ""
                            navigatorAssetActionPending = true
                            updateScope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        activity.composeInstallNavigatorAsset(assetId, true)
                                    }
                                } catch (error: Exception) {
                                    activity.composeAppendStatus(
                                        "Navigator install failed: ${error.message}"
                                    )
                                } finally {
                                    navigatorAssetActionPending = false
                                }
                                refresh()
                            }
                        }
                    },
                    onDismiss = { pendingNavigatorAssetId = "" }
                )
            }
        }

        if (navigatorAssetErrorId.isNotEmpty()) {
            val asset = snapshot.navigatorAssets.firstOrNull { it.id == navigatorAssetErrorId }
            if (asset != null) {
                NavigatorAssetErrorOverlay(
                    copy = copy,
                    palette = palette,
                    asset = asset,
                    onClose = { navigatorAssetErrorId = "" }
                )
            }
        }

        if (pendingPatchFileConfirmProfile.isNotEmpty()) {
            PatchFileSelectionOverlay(
                copy = copy,
                palette = palette,
                onConfirm = {
                    val profileId = pendingPatchFileConfirmProfile
                    pendingPatchFileConfirmProfile = ""
                    pendingPatchFilePickerProfile = profileId
                    apkPicker.launch(arrayOf(
                        "application/vnd.android.package-archive",
                        "application/zip",
                        "application/octet-stream"
                    ))
                },
                onDismiss = { pendingPatchFileConfirmProfile = "" }
            )
        }

        if (patchSourceError.isNotEmpty()) {
            PatchFileErrorOverlay(
                copy = copy,
                palette = palette,
                message = patchSourceError,
                onClose = { patchSourceError = "" }
            )
        }

        if (pendingStorageDeleteDays.isNotEmpty()) {
            StorageDeleteConfirmOverlay(
                copy = copy,
                palette = palette,
                folderCount = pendingStorageDeleteDays.size,
                onConfirm = { beginStorageDelete(pendingStorageDeleteDays) },
                onDismiss = { pendingStorageDeleteDays = emptyList() }
            )
        }

        if (storageShareSummaryVisible && !sentryCommentVisible) {
            val sentryCooldownActive = sentryUploadCooldownUntilMs > SystemClock.elapsedRealtime()
            val sentryButtonRemaining = if (sentryCooldownActive) {
                sentryUploadCooldownRemaining.coerceAtLeast(1)
            } else {
                0
            }
            StorageShareDestinationOverlay(
                copy = copy,
                shareCopy = shareCopy,
                palette = palette,
                dayCount = storageShareSummaryDayCount,
                fileCount = storageShareSummaryFileCount,
                sourceBytes = storageShareSummaryBytes,
                onSentry = {
                    sentryCommentDraft = ""
                    sentryCommentVisible = true
                },
                sentryButtonText = if (sentryButtonRemaining > 0) {
                    sentryButtonRemaining.toString()
                } else {
                    shareCopy.shareToSentry
                },
                sentryButtonEnabled = sentryButtonRemaining == 0,
                onAnotherApp = {
                    startStorageExport(ArchiveExportDestination.SHARE)
                },
                onSaveAs = { startStorageExport(ArchiveExportDestination.SAVE_AS) },
                onCancel = {
                    storageShareSummaryVisible = false
                    storageShareDays = emptyList()
                }
            )
        }

        if (sentryCommentVisible) {
            SentryCommentDialog(
                copy = shareCopy,
                palette = palette,
                comment = sentryCommentDraft,
                onCommentChange = { sentryCommentDraft = it },
                onDismiss = { sentryCommentVisible = false },
                okEnabled = !sentryCommentSubmitting,
                onOk = {
                    if (!sentryCommentSubmitting) {
                        sentryCommentSubmitting = true
                        val now = SystemClock.elapsedRealtime()
                        if (sentryUploadCooldownUntilMs <= now) {
                            val report = SentryLogReport.create(
                                sentryCommentDraft,
                                BuildConfig.VERSION_NAME,
                                SimpleDateFormat(
                                    "dd.MM.yyyy HH:mm",
                                    Locale.getDefault()
                                ).format(Date()),
                                language.choose("Логи", "Logs", "Логи")
                            )
                            if (activity.composeBeginStorageShare(
                                    storageShareDays.toList(),
                                    ArchiveExportDestination.DEVELOPER,
                                    storageShareSummaryFileCount,
                                    storageShareSummaryBytes,
                                    report,
                                    storageSelectionRevision
                                )) {
                                sentryUploadCooldownUntilMs = now + SENTRY_NAV_UPLOAD_COOLDOWN_MS
                                sentryUploadCooldownRemaining = 30
                                sentryCommentVisible = false
                                storageShareSummaryVisible = false
                                storageShareDays = emptyList()
                                sentryCommentDraft = ""
                            } else {
                                activity.composeAppendStatus("Storage share already running")
                            }
                        }
                        sentryCommentSubmitting = false
                    }
                }
            )
        }

        storageLogShares.lastOrNull {
            it.phase == StorageLogSharePhase.OVERSIZED && !it.dismissed
        }?.let { oversized ->
            SentryArchiveLimitDialog(
                language = copy.language,
                palette = palette,
                archiveBytes = oversized.archiveBytes,
                onCancel = { activity.composeCancelStorageShare(oversized.operationId) },
                onAnotherApp = { activity.composeShareOversizedStorageArchive(oversized.operationId) }
            )
        }

        if (configurationShareVisible) {
            ConfigurationShareDestinationOverlay(
                copy = shareCopy,
                palette = palette,
                startError = if (!configurationStartFailed) "" else copy.language.choose(
                    "Інша операція ще триває. Зачекайте й повторіть спробу",
                    "Another operation is still running. Wait and try again",
                    "Другая операция ещё выполняется. Подождите и повторите попытку"),
                language = copy.language,
                onShare = { beginConfigurationExport(saveAs = false) },
                onSaveAs = { beginConfigurationExport(saveAs = true) },
                onCancel = { configurationShareVisible = false }
            )
        }

        if (storageDeleteBusy) {
            StorageDeleteOverlay(
                copy = copy,
                palette = palette,
                folderName = storageDeleteCurrentDay,
                step = storageDeleteStep.coerceAtLeast(1),
                total = storageDeleteTotal.coerceAtLeast(1)
            )
        }

        mapProfileEditor?.let { editor ->
            val sourceOptions = (snapshot.installedMapProfileSources +
                listOfNotNull(editor.originalSource, editor.draft.source))
                .distinct()
                .sortedBy { it.ordinal }
            MapProfileEditorDialog(
                editor = editor,
                sourceOptions = sourceOptions,
                occupiedSources = snapshot.mapProfiles.keys -
                    listOfNotNull(editor.originalSource).toSet(),
                calibration = snapshot.mapProfileCalibration,
                decodedFrame = decodedMapProfileFrame,
                installedSources = snapshot.installedMapProfileSources,
                mapMode = snapshot.mapSettings.mode,
                shanghaiBusy = snapshot.shanghai.isBusy(),
                showRequested = mapProfileShowRequested,
                saving = mapProfileSaving,
                error = mapProfileError,
                language = language,
                palette = palette,
                onDraftChange = ::changeMapProfileDraft,
                onShow = {
                    if (!mapProfileShowRequested && !snapshot.mapProfileCalibration.running) {
                        mapProfileShowRequested = true
                        activity.composeStartMapProfile(editor.draft)
                        refresh()
                    }
                },
                onHide = {
                    mapProfileShowRequested = false
                    activity.composeStopMapProfile("editor-hide")
                    refresh()
                },
                onSave = ::saveMapProfile,
                onClose = ::closeMapProfileEditor
            )
        }
        mapProfileDeleteTarget?.let { source ->
            TransferProfileDeleteConfirmDialog(
                summary = mapProfileSourceTitle(source, language),
                language = language,
                palette = palette,
                onNo = { mapProfileDeleteTarget = null },
                onYes = { deleteMapProfile(source) }
            )
        }
        guideEntry?.let { entry ->
            GuideHost(copy, palette, entry, onClose = { guideEntry = null }) { step ->
                GuideScreen(step, copy, palette, activity)
            }
        }
    }
}

@Composable
private fun GuideScreen(step: GuideStep, copy: Copy, palette: Palette, activity: MainActivity) {
    val data = remember(step) { guideSnapshot(copy.language, palette.dark, step) }
    val list = remember {
        // Keep the examples above the guide controls, even on a short screen.
        val first = when {
            step.target == "log-days" || step.target == "log-actions" -> 2
            step.target.startsWith("toggle-") || step.target.startsWith("transfer-") -> 3
            else -> 0
        }
        LazyListState(first)
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp)) {
        Header(copy, palette, data, data.hudStatus, {}, {}, {}, true, {})
        Box(Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp)) {
            when (step.tab) {
                RuntimeTab.Options -> OptionsTab(
                    copy, palette, data, activity, runAction = {}, selectedSectionKey = requireNotNull(step.section),
                    onSelectedSectionKeyChange = {}, categoryScrollState = remember { LazyListState() },
                    sectionScrollStates = mapOf(step.section to list),
                    autoUpdateCheckEnabled = true, onAutoUpdateCheckChange = {},
                    betaChannelEnabled = false, onBetaChannelChange = {}, onManualUpdateCheck = {},
                    updateHintEnabled = true, onUpdateHintChange = {}, onUpdateHintSettings = {},
                    onDisableBgApps = {}, onShutdownClick = {}, dashboardWidget = data.dashboardWidgetState,
                    widgetOverlayPermission = true, onDashboardWidgetChange = {}, onWidgetPermissionRequest = {},
                    onOpenMapProfile = {}, onDeleteMapProfile = {}
                )
                RuntimeTab.Apps -> AppsTab(copy, palette, list, data, activity, {}, {}, {}, {}, {})
                RuntimeTab.Storage -> StorageTab(
                    copy, palette, list, remember { LazyListState() }, data,
                    configurationShareBusy = false, logcatBusy = false, logcatLocked = false,
                    onStartLogcat = {}, onStopLogcat = {}, onShareConfiguration = {}, sortOldestFirst = false,
                    selectedDays = listOf(data.storageDays.first().name), storageActionBusy = false,
                    storageSortBusy = false, storageLimitDraft = data.storageLimitGb,
                    onStorageLimitDraftChange = {}, onStorageLimitGb = {}, onSortOldestFirst = {},
                    onToggleDay = {}, onDeleteSelected = {}, onShareSelected = {}
                )
                RuntimeTab.Patch -> PatchTab(copy, palette, list, data, emptySet(), {}, {}, {}, {}, {})
                RuntimeTab.HudCheck -> HudCheckTab(copy, palette, list, data, activity, runAction = {})
            }
        }
        BottomTabs(copy, palette, step.tab) {}
    }
}

internal fun runtimeCopy(language: Language) = when (language) {
    Language.Ua -> uaCopy()
    Language.En -> enCopy()
    Language.Ru -> ruCopy()
}

@Composable
internal fun HeaderAction(
    label: String,
    p: Palette,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    val tint = if (enabled) p.guideAccent else p.muted.copy(alpha = 0.65f)
    val shape = RoundedCornerShape(7.dp)
    val link = icon == null
    Row(modifier.clip(shape)
        .then(if (link) Modifier else Modifier.border(1.dp, if (enabled) p.borderStrong else p.border, shape))
        .background(if (press.pressed) p.active else Color.Transparent)
        .then(press.modifier)
        .clickable(enabled = enabled, role = Role.Button, interactionSource = press.interactionSource,
            indication = null, onClick = onClick)
        .padding(horizontal = if (link) 6.dp else 10.dp, vertical = if (link) 7.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            fontStyle = if (link) FontStyle.Italic else FontStyle.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = tint)
    }
}

@Composable
private fun Header(
    copy: Copy,
    palette: Palette,
    snapshot: MainActivity.ComposeSnapshot,
    hudStatus: String,
    onLanguage: (Language) -> Unit,
    onTheme: (Boolean) -> Unit,
    onSupportClick: () -> Unit,
    guideEnabled: Boolean,
    onGuideClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .background(palette.panel)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(id = R.drawable.hud_top_bar_icon),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(10.dp))
        )
        Spacer(Modifier.width(14.dp))
        BoxWithConstraints(Modifier.weight(1f).padding(end = 8.dp)) {
            val stacked = maxWidth < 810.dp || !snapshot.adbAuthorized || !snapshot.settingsPermissionsGranted
            val statuses: @Composable () -> Unit = {
                Row(Modifier.guideAnchor("status"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HudStatusPill(hudStatus, copy, palette)
                    // ADB reflects persisted authorization evidence; Permissions reflects current grants.
                    Pill(
                        when {
                            !snapshot.adbAuthorizationStatusAvailable -> copy.adbChecking
                            snapshot.adbAuthorized -> copy.adbOk
                            else -> copy.adbNotGranted
                        },
                        when {
                            !snapshot.adbAuthorizationStatusAvailable -> palette.muted
                            snapshot.adbAuthorized -> palette.green
                            else -> palette.red
                        },
                        when {
                            !snapshot.adbAuthorizationStatusAvailable -> palette.panelAlt
                            snapshot.adbAuthorized -> palette.greenSoft
                            else -> palette.redSoft
                        })
                    Pill(if (snapshot.settingsPermissionsGranted) copy.permissionsOk else copy.permissionsMissing,
                        if (snapshot.settingsPermissionsGranted) palette.green else palette.red,
                        if (snapshot.settingsPermissionsGranted) palette.greenSoft else palette.redSoft)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(copy.title, color = palette.text, fontWeight = FontWeight.Bold, fontSize = 23.sp)
                        HeaderAction(copy.language.choose("Проєкт і підтримка", "Project and support", "Проект и поддержка"),
                            palette, modifier = Modifier.guideAnchor("support"), onClick = onSupportClick)
                    }
                    Text(copy.subtitle, color = palette.muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MailControlButton(copy.language, palette)
                        GuideHeaderButton(copy.language, palette, guideEnabled, onGuideClick)
                        if (!stacked) statuses()
                    }
                    if (stacked) statuses()
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Segmented(copy.ukr, copy.eng, copy.language == Language.Ua, palette, itemWidth = 48.dp,
                onLeft = { onLanguage(Language.Ua) },
                onRight = { onLanguage(Language.En) },
                third = copy.ru,
                thirdActive = copy.language == Language.Ru,
                onThird = { onLanguage(Language.Ru) })
            Segmented(copy.dark, copy.light, snapshot.darkTheme, palette,
                onLeft = { onTheme(true) },
                onRight = { onTheme(false) })
        }
    }
}

private const val SUPPORT_JAR_URL = "https://send.monobank.ua/jar/bKFV15i9e"
private const val SUPPORT_JAR_CARD = "4874 1000 3354 3078"
private const val SUPPORT_PAYPAL_EMAIL = "opriva1@gmail.com"

@Composable
private fun SupportDialog(language: Language, palette: Palette, onClose: () -> Unit) {
    val context = LocalContext.current
    var paypalSelected by rememberSaveable { mutableStateOf(false) }
    val description = language.choose(
        "BYD HUD — безкоштовний проєкт із відкритим вихідним кодом. Ви можете добровільно підтримати його розробку та вдосконалення.",
        "BYD HUD is a free, open-source project. You can voluntarily support its development and improvement.",
        "BYD HUD — бесплатный проект с открытым исходным кодом. Вы можете добровольно поддержать его разработку и улучшение.")
    val cardLabel = language.choose("Номер картки Банки", "Jar card number", "Номер карты Банки")
    val emailLabel = language.choose("Email для переказу через PayPal", "Email for PayPal transfers", "Email для перевода через PayPal")
    val shareLabel = language.choose("Поділитися", "Share", "Поделиться")
    val supportTitle = language.choose("Підтримати BYD HUD", "Support BYD HUD", "Поддержать BYD HUD")
    fun actionFailure(stage: String, error: RuntimeException, unavailable: Boolean = false) {
        AppEventLogger.event(context, FailureDiagnostics.format(error, "support", stage))
        val message = if (unavailable) language.choose("Немає застосунку для цієї дії",
            "No app can handle this action", "Нет приложения для этого действия")
        else language.choose("Не вдалося виконати дію", "Could not complete this action", "Не удалось выполнить действие")
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
    fun copyText(label: String, value: String, confirmation: String) {
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(label, value))
            Toast.makeText(context, confirmation, Toast.LENGTH_SHORT).show()
        } catch (error: RuntimeException) {
            actionFailure("clipboard", error)
        }
    }
    fun openIntent(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (error: ActivityNotFoundException) {
            actionFailure("open", error, unavailable = true)
        } catch (error: RuntimeException) {
            actionFailure("open", error)
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.width(820.dp).fillMaxHeight(0.9f).clip(RoundedCornerShape(8.dp))
            .background(palette.surface).border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
            .padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(language.choose("Проєкт і підтримка", "Project and support", "Проект и поддержка"),
                    modifier = Modifier.weight(1f),
                    color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Row(Modifier.width(280.dp).selectableGroup().clip(RoundedCornerShape(7.dp))
                    .background(palette.panelAlt).border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                    .padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    listOf("monobank", "PayPal").forEachIndexed { index, label ->
                        val selected = paypalSelected == (index == 1)
                        val press = rememberPressFeedback(releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
                        Box(Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(5.dp))
                            .background(pressBackground(if (selected) palette.active else Color.Transparent, palette, press.pressed))
                            .then(press.modifier)
                            .selectable(selected = selected, role = Role.Tab,
                                interactionSource = press.interactionSource, indication = null,
                                onClick = { paypalSelected = index == 1 }), contentAlignment = Alignment.Center) {
                            Text(label, color = if (selected) palette.text else palette.muted,
                                fontSize = 16.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                        }
                    }
                }
            }
            Text(description, color = palette.text, fontSize = 15.sp)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.clip(RoundedCornerShape(4.dp))
                    .clickable(role = Role.Button) { openIntent(Intent(Intent.ACTION_VIEW, Uri.parse(PROJECT_REPOSITORY_URL))) }
                    .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(R.drawable.ic_options_open_in_new), contentDescription = null,
                        tint = palette.accent, modifier = Modifier.size(18.dp))
                    Text(language.choose("Вихідний код на GitHub", "Source code on GitHub", "Исходный код на GitHub"),
                        color = palette.accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
                Row(Modifier.clip(RoundedCornerShape(7.dp)).background(palette.field)
                        .border(1.dp, palette.border, RoundedCornerShape(7.dp))
                        .clickable(role = Role.Button, onClickLabel = language.choose("Копіювати посилання на репозиторій",
                            "Copy repository link", "Копировать ссылку на репозиторий")) {
                            copyText("BYD HUD", PROJECT_REPOSITORY_URL,
                                language.choose("Посилання скопійовано", "Link copied", "Ссылка скопирована"))
                        }.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val linkColor = palette.yellow
                    Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null,
                        tint = linkColor, modifier = Modifier.size(18.dp))
                    Text(PROJECT_REPOSITORY_URL, color = linkColor, fontSize = 14.sp)
                }
            }
            if (paypalSelected) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
                    Text(language.choose(
                        "У PayPal виберіть «Надіслати», вставте цю адресу як одержувача та вкажіть суму переказу.",
                        "In PayPal, choose Send, paste this email as the recipient and enter the amount.",
                        "В PayPal выберите «Отправить», вставьте этот адрес как получателя и укажите сумму перевода."),
                        color = palette.muted, fontSize = 16.sp)
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp)).background(palette.field)
                        .border(1.dp, palette.border, RoundedCornerShape(7.dp))
                        .clickable(role = Role.Button, onClickLabel = language.choose("Копіювати email", "Copy email", "Копировать email")) {
                            copyText(emailLabel, SUPPORT_PAYPAL_EMAIL,
                                language.choose("Email скопійовано", "Email copied", "Email скопирован"))
                        }.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(emailLabel, color = palette.muted, fontSize = 14.sp)
                        Text(SUPPORT_PAYPAL_EMAIL, color = palette.text, fontFamily = FontFamily.Monospace,
                            fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                        Text(language.choose("Натисніть, щоб скопіювати", "Tap to copy", "Нажмите, чтобы скопировать"),
                            color = palette.accent, fontSize = 14.sp)
                    }
                }
            } else Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(22.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.mono_support_qr),
                    contentDescription = language.choose("QR-код Банки для поповнення",
                        "Scan to support via monobank", "QR-код Банки для пополнения"),
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.weight(0.42f).fillMaxHeight())
                Column(Modifier.weight(0.58f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(supportTitle, color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Text(language.choose("Відскануйте QR-код телефоном або відкрийте посилання на Банку.",
                        "Scan the QR code with your phone or open the Jar link.",
                        "Отсканируйте QR-код телефоном или откройте ссылку на Банку."),
                        color = palette.muted, fontSize = 14.sp)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(SUPPORT_JAR_URL, color = palette.accent, fontSize = 15.sp,
                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(4.dp))
                                .clickable(role = Role.Button) { openIntent(Intent(Intent.ACTION_VIEW, Uri.parse(SUPPORT_JAR_URL))) }
                                .padding(vertical = 8.dp))
                        Text(language.choose("Копіювати", "Copy", "Копировать"),
                            color = palette.accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(4.dp))
                                .clickable(role = Role.Button, onClickLabel = language.choose("Копіювати посилання",
                                    "Copy link", "Копировать ссылку")) {
                                    copyText(supportTitle, SUPPORT_JAR_URL, language.choose("Посилання скопійовано",
                                        "Link copied", "Ссылка скопирована"))
                                }.padding(horizontal = 6.dp, vertical = 10.dp))
                    }
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(7.dp)).background(palette.field)
                        .border(1.dp, palette.border, RoundedCornerShape(7.dp))
                        .clickable(role = Role.Button, onClickLabel = language.choose("Копіювати номер картки",
                            "Copy card number", "Копировать номер карты")) {
                            copyText(cardLabel, SUPPORT_JAR_CARD, language.choose("Номер картки скопійовано",
                                "Card number copied", "Номер карты скопирован"))
                        }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(cardLabel, color = palette.muted, fontSize = 13.sp)
                        Text(SUPPORT_JAR_CARD, color = palette.text, fontFamily = FontFamily.Monospace,
                            fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                        Text(language.choose("Натисніть, щоб скопіювати", "Tap to copy", "Нажмите, чтобы скопировать"),
                            color = palette.accent, fontSize = 12.sp)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                ShareIconLabelButton(shareLabel, palette, enabled = true, primary = true,
                    width = 170.dp, onClick = {
                        val paymentDetails = if (paypalSelected) "$emailLabel: $SUPPORT_PAYPAL_EMAIL"
                            else "$SUPPORT_JAR_URL\n\n$cardLabel: $SUPPORT_JAR_CARD"
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, supportTitle)
                            putExtra(Intent.EXTRA_TEXT, "BYD HUD\n\n$description\n\n$PROJECT_REPOSITORY_URL\n\n$paymentDetails")
                        }
                        openIntent(Intent.createChooser(intent, shareLabel))
                    })
                Spacer(Modifier.width(10.dp))
                HudButton(language.choose("Закрити", "Close", "Закрыть"), palette, primary = false,
                    width = 138.dp, highlightOnPress = false, onClick = onClose)
            }
        }
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun OptionsTab(
    copy: Copy,
    palette: Palette,
    snapshot: MainActivity.ComposeSnapshot,
    activity: MainActivity,
    runAction: (() -> Unit) -> Unit,
    selectedSectionKey: String,
    onSelectedSectionKeyChange: (String) -> Unit,
    categoryScrollState: LazyListState,
    sectionScrollStates: Map<String, LazyListState>,
    autoUpdateCheckEnabled: Boolean,
    onAutoUpdateCheckChange: (Boolean) -> Unit,
    betaChannelEnabled: Boolean,
    onBetaChannelChange: (Boolean) -> Unit,
    onManualUpdateCheck: () -> Unit,
    updateHintEnabled: Boolean,
    onUpdateHintChange: (Boolean) -> Unit,
    onUpdateHintSettings: () -> Unit,
    onDisableBgApps: () -> Unit,
    onShutdownClick: () -> Unit,
    dashboardWidget: DashboardWidgetState,
    widgetOverlayPermission: Boolean,
    onDashboardWidgetChange: (DashboardWidgetState) -> Unit,
    onWidgetPermissionRequest: () -> Unit,
    onOpenMapProfile: (HudMapProfile.Source) -> Unit,
    onDeleteMapProfile: (HudMapProfile.Source) -> Unit
) {
    val language = copy.language
    var widgetColorTarget by remember { mutableStateOf<Boolean?>(null) }
    var showSteeringButtonCapture by remember { mutableStateOf(false) }
    var steeringCaptureLearningRevision by remember { mutableStateOf(0L) }
    var transferDraft by remember { mutableStateOf<SteeringTransferDraft?>(null) }
    var transferDeleteTarget by remember { mutableStateOf<SteeringTransferProfile?>(null) }
    var hudHelpRequest by remember { mutableStateOf<HudHelpRequest?>(null) }
    var hudColorTarget by remember { mutableStateOf<HudTextColorSlot?>(null) }
    val steeringLearningRevision = NavAccessibilityService.keyLearningRevision()
    val steeringPressModes = language.choose(
        listOf("Одиночне", "Утримання", "Подвійне"), listOf("Single", "Hold", "Double"),
        listOf("Одиночное", "Удержание", "Двойное"))
    val steeringWindowProfiles = language.choose(
        listOf("Поточний профіль", "Тільки частковий", "Тільки повний"),
        listOf("Current profile", "Partial only", "Full only"),
        listOf("Текущий профиль", "Только частичный", "Только полный"))
    val etaOutputFields = language.choose(listOf("Вулиці", "Експериментальне"),
        listOf("Street", "Experimental"), listOf("Улица", "Экспериментальное"))
    val wazeAlertFields = language.choose(listOf("Маневру", "Експериментальне"),
        listOf("Maneuver", "Experimental"), listOf("Манёвр", "Экспериментальное"))
    fun pressModeIndex(mode: String): Int = when (mode) {
        SteeringTransferPreferences.PRESS_HOLD -> 1
        SteeringTransferPreferences.PRESS_DOUBLE -> 2
        else -> 0
    }
    fun windowProfileIndex(profile: String): Int = when (profile) {
        SteeringTransferPreferences.PROFILE_PARTIAL -> 1
        SteeringTransferPreferences.PROFILE_FULL -> 2
        else -> 0
    }
    fun profileSummary(profile: SteeringTransferProfile): String {
        val app = InstalledTransferAppCatalog.selectionOrFallback(
            snapshot.steeringTransferApps, profile.packageName).label()
        return listOf(
            steeringButtonLabel(profile.keyCode, language),
            steeringPressModes[pressModeIndex(profile.pressMode)],
            app,
            steeringWindowProfiles[windowProfileIndex(profile.windowProfile)]
        ).joinToString(" · ")
    }
    val etaMask = (if (snapshot.etaOutputEnabled) 1 else 0) or
        (if (snapshot.remainingTimeOutputEnabled) 2 else 0) or
        (if (snapshot.remainingDistanceOutputEnabled) 4 else 0)
    val hudPresentation = remember(
        snapshot.etaStreetFormat,
        snapshot.etaWaitForFullTextEnabled,
        snapshot.etaArrivalColor,
        snapshot.etaDurationColor,
        snapshot.etaRemainingDistanceColor,
        snapshot.wazeWarningDistanceColor
    ) {
        HudPresentationPreview(
            streetFormat = EtaStreetFormat.entries[
                snapshot.etaStreetFormat.coerceIn(0, EtaStreetFormat.entries.lastIndex)
            ],
            waitForFullText = snapshot.etaWaitForFullTextEnabled,
            arrivalColor = snapshot.etaArrivalColor,
            durationColor = snapshot.etaDurationColor,
            remainingColor = snapshot.etaRemainingDistanceColor,
            warningColor = snapshot.wazeWarningDistanceColor
        )
    }
    fun switchHelp(topic: HudHelpTopicId, title: String, checked: Boolean) = HudHelpRequest(
        topic, title, HudHelpControlKind.Switch, checked = checked,
        presentation = hudPresentation,
        etaMask = etaMask, etaStreet = snapshot.etaOutputField == HudPrefs.ETA_OUTPUT_FIELD_STREET,
        etaOutputMode = snapshot.etaOutputMode,
        warningFieldIndex = snapshot.wazeAlertField,
        compositeFieldIndex = snapshot.speedLimitCompositePlacement,
        freeFieldOverlapIndex = snapshot.speedLimitFreeFallback
    )
    fun dropdownHelp(topic: HudHelpTopicId, title: String, selected: Int,
        options: List<String>, disabledOptions: Set<Int> = emptySet()) = HudHelpRequest(
        topic, title, HudHelpControlKind.Dropdown, selectedIndex = selected,
        options = options, disabledOptions = disabledOptions,
        presentation = hudPresentation, etaMask = etaMask,
        etaStreet = snapshot.etaOutputField == HudPrefs.ETA_OUTPUT_FIELD_STREET,
        etaOutputMode = snapshot.etaOutputMode,
        warningFieldIndex = snapshot.wazeAlertField,
        compositeFieldIndex = snapshot.speedLimitCompositePlacement,
        freeFieldOverlapIndex = snapshot.speedLimitFreeFallback
    )
    fun integerHelp(topic: HudHelpTopicId, title: String, value: Int) = HudHelpRequest(
        topic, title, HudHelpControlKind.Integer, value = value,
        presentation = hudPresentation, etaMask = etaMask,
        etaStreet = snapshot.etaOutputField == HudPrefs.ETA_OUTPUT_FIELD_STREET,
        etaOutputMode = snapshot.etaOutputMode,
        warningFieldIndex = snapshot.wazeAlertField,
        compositeFieldIndex = snapshot.speedLimitCompositePlacement,
        freeFieldOverlapIndex = snapshot.speedLimitFreeFallback
    )
    fun colorHelp(slot: HudTextColorSlot) = HudHelpRequest(
        HudHelpTopicId.TextColor, localizedColorTitle(slot, language), HudHelpControlKind.Color,
        presentation = hudPresentation, colorSlot = slot, etaMask = etaMask,
        etaStreet = false, etaOutputMode = snapshot.etaOutputMode
    )
    LaunchedEffect(
        showSteeringButtonCapture,
        snapshot.steeringButtonLearning,
        steeringLearningRevision,
        snapshot.steeringCapturedKeyCode
    ) {
        if (showSteeringButtonCapture
            && !snapshot.steeringButtonLearning
            && steeringLearningRevision > steeringCaptureLearningRevision
        ) {
            if (snapshot.steeringCapturedKeyCode >= 0) {
                transferDraft = transferDraft?.copy(keyCode = snapshot.steeringCapturedKeyCode)
            }
            showSteeringButtonCapture = false
        }
    }
    DisposableEffect(showSteeringButtonCapture) {
        val wasVisible = showSteeringButtonCapture
        onDispose {
            if (wasVisible) {
                activity.composeCancelSteeringButtonLearning()
            }
        }
    }
    val etaOutputModes = language.choose(
        listOf("Вимкнено", "Штатний", "Альтернативний"),
        listOf("Off", "Native", "Alternative"),
        listOf("Выкл.", "Штатный", "Альтернативный"))
    val routeMetricScopeModes = language.choose(
        listOf("До зупинки", "Весь маршрут"),
        listOf("Next stop", "Entire route"),
        listOf("До остановки", "Весь маршрут"))
    val textTransliterationModes = language.choose(listOf("Вимкнено", "Українська", "Універсальна"),
        listOf("Off", "Ukrainian", "Universal"), listOf("Выкл.", "Украинская", "Универсальная"))
    val speedLimitModes = language.choose(
        listOf("Вимкнено", "Штатний/HUD", "Штатний/ADAS", "У полі з маневром", "У полі зі смугами", "У вільному полі", "Композитний"),
        listOf("Off", "Native/HUD", "Native/ADAS", "In maneuver field", "In lane field", "In a free field", "Composite"),
        listOf("Выкл.", "Штатный/HUD", "Штатный/ADAS", "В поле манёвра", "В поле полос", "В свободном поле", "Композитный"))
    val speedLimitModeIndex = HudPrefs.speedLimitModeUiIndex(snapshot.speedLimitMode)
    val speedLimitFallbackModes = language.choose(listOf("Вимкнено", "У полі з маневром", "У полі зі смугами"),
        listOf("Off", "In maneuver field", "In lane field"), listOf("Выкл.", "В поле манёвра", "В поле полос"))
    val nativeSpeedLimitFallbackTitle = language.choose(
        "Запасний режим виводу обмеження швидкості",
        "Fallback speed limit output mode",
        "Запасной режим вывода ограничения скорости")
    val nativeSpeedLimitFallbackModes = language.choose(
        listOf("Вимкнено", "У полі з маневром", "У полі зі смугами", "У вільному полі", "Композитний"),
        listOf("Off", "In maneuver field", "In lane field", "In a free field", "Composite"),
        listOf("Выкл.", "В поле манёвра", "В поле полос", "В свободном поле", "Композитный"))
    val nativeSpeedLimitFallbackHint = language.choose(
        "Якщо штатне поле не підтримується або тимчасово не оновлюється, показувати знак вибраним запасним способом",
        "If the native field is unsupported or temporarily stops updating, show the sign using the selected fallback method",
        "Если штатное поле не поддерживается или временно не обновляется, показывать знак выбранным запасным способом")
    val speedLimitCompositePlacementModes = language.choose(
        listOf("Тільки маневру", "Тільки смуг", "Вільне або маневру", "Вільне або смуг"),
        listOf("Maneuver only", "Lanes only", "Free or maneuver", "Free or lanes"),
        listOf("Только манёвр", "Только полосы", "Свободное или манёвр", "Свободное или полосы"))
    val dashboardScreenModes = language.choose(listOf("Немає", "Частковий", "Повний"),
        listOf("None", "Partial", "Full"), listOf("Нет", "Частичный", "Полный"))
    val etaOutputModeTitle = language.choose("Режим виводу ЕТА", "ETA output mode", "Режим вывода ETA")
    val etaOutputModeHint = language.choose(
        "Оберіть штатні поля автомобіля або власне оформлення ЕТА.",
        "Choose the vehicle's native fields or custom ETA presentation.",
        "Выберите штатные поля автомобиля или собственное оформление ETA.")
    val routeMetricsTitle = language.choose("Режим показу ЕТА (час/дистанція)",
        "ETA display mode (time/distance)", "Режим показа ETA (время/расстояние)")
    val routeMetricsHint = language.choose(
        "«До зупинки» показує значення до наступної проміжної або кінцевої точки; «Весь маршрут» — до кінцевої точки. Якщо окремий показник маршруту відсутній, використовується доступне значення до зупинки.",
        "Next stop uses the next intermediate or final stop; entire route uses the final destination. A missing route metric falls back to the available next-stop value.",
        "До остановки — следующая промежуточная или конечная точка; весь маршрут — конечная точка. Если отдельный показатель маршрута отсутствует, используется доступное значение до остановки.")
    val speedLimitModeHint = language.choose("Показувати поточне обмеження швидкості у вибраному полі HUD.",
        "Show the current speed limit in the selected HUD field.", "Показывать текущее ограничение скорости в выбранном поле HUD.")
    val freeFallbackHint = language.choose("Визначає, чи можна тимчасово перекрити зайняте поле, коли вільного поля немає.",
        "Choose whether to temporarily replace an occupied field when no field is free.", "Можно ли временно заменить занятое поле, когда свободного поля нет.")
    val overlaySecondsHint = language.choose("Кількість секунд показу обмеження поверх активного маневру або смуг. Ціле число від 1 до 10.",
        "Seconds to show the speed limit over an active maneuver or lane output. Whole numbers from 1 to 10.", "Сколько секунд показывать ограничение поверх активного манёвра или полос. Целое число от 1 до 10.")
    val compositePlacementHint = language.choose("Визначає поле для композитного знаку та пріоритет, коли одне з полів вільне.",
        "Choose the composite sign field and its priority when one field is free.", "Поле композитного знака и его приоритет, когда одно из полей свободно.")
    val compositeManeuverSizeHint = language.choose("Розмір композитного знаку у пікселях для зображення маневру. Дозволено ціле число від 1 до 103.",
        "Composite sign size in pixels for the maneuver image. Whole numbers from 1 to 103 only.", "Размер композитного знака в пикселях для изображения манёвра. Целое число от 1 до 103.")
    val compositeLaneSizeHint = language.choose("Розмір композитного знаку у пікселях для зображення смуг. Дозволено ціле число від 1 до 36.",
        "Composite sign size in pixels for the lane image. Whole numbers from 1 to 36 only.", "Размер композитного знака в пикселях для изображения полос. Целое число от 1 до 36.")
    val nativeSpeedLimitFallbackEnabled = snapshot.speedLimitMode == HudPrefs.SPEED_LIMIT_NATIVE
    val etaOutputEnabled = snapshot.etaOutputMode != HudPrefs.ETA_OUTPUT_OFF
    val alternativeEtaEnabled = snapshot.etaOutputMode == HudPrefs.ETA_OUTPUT_ALTERNATIVE
    val routeMetricsScopeIndex = if (snapshot.routeMetricsMode == HudPrefs.ROUTE_METRICS_WHOLE_ROUTE) 1 else 0
    val effectiveSpeedLimitBitmapMode = HudPrefs.effectiveSpeedLimitBitmapMode(
        snapshot.speedLimitMode, snapshot.nativeSpeedLimitFallbackMode)
    val freeFallbackEnabled = effectiveSpeedLimitBitmapMode == HudPrefs.SPEED_LIMIT_FREE
    val compositeEnabled = effectiveSpeedLimitBitmapMode == HudPrefs.SPEED_LIMIT_COMPOSITE
    val overlaySecondsEnabled = effectiveSpeedLimitBitmapMode == HudPrefs.SPEED_LIMIT_MANEUVER
            || effectiveSpeedLimitBitmapMode == HudPrefs.SPEED_LIMIT_LANES
            || (freeFallbackEnabled && snapshot.speedLimitFreeFallback != HudPrefs.SPEED_LIMIT_FALLBACK_OFF)
    val transferConflict = transferDraft?.let { draft ->
        SteeringTransferPreferences.findConflict(
            snapshot.steeringTransferProfiles,
            SteeringTransferProfile(
                draft.id ?: "draft", draft.keyCode, draft.pressMode,
                draft.packageName, draft.windowProfile
            ),
            draft.id ?: ""
        )
    }

    val maneuverLight = rememberManeuverTrafficLightUi()
    val cruiseLight = rememberManeuverTrafficLightUi(cruise = true)
    val sections = buildOptionsSections {
        optionsSection(OptionsSectionKey.RuntimePermissions, copy.permissionsRuntime, R.drawable.ic_options_build) {
            row("adb-permissions") {
                SettingRow(copy.adbPermissions, copy.adbHint, palette) {
                    HudButton(copy.grantAdb, palette, primary = true, width = 190.dp) {
                        runAction { activity.composeGrantAdb() }
                    }
                }
            }
            row("background-apps") {
                SettingRow(copy.backgroundApps, copy.backgroundHint, palette) {
                    HudButton(copy.disableBgApps, palette, width = 190.dp, onClick = onDisableBgApps)
                }
            }
            row("boot-runtime") {
                SwitchRow(copy.bootRuntime, copy.bootRuntimeHint, snapshot.bootEnabled, palette) {
                    runAction { activity.composeSetBootEnabled(it) }
                }
            }
            row("diagnostic-artifacts") {
                SwitchRow(
                    copy.saveScreenshotsLogs,
                    copy.saveScreenshotsLogsHint,
                    snapshot.detailedDebugArtifactsEnabled,
                    palette
                ) {
                    runAction { activity.composeSetDetailedDebugArtifactsEnabled(it) }
                }
            }
            row("check-for-updates") {
                UpdateCheckLine(
                    title = copy.checkForUpdates,
                    hint = copy.checkForUpdatesHint,
                    buttonText = copy.checkForUpdatesButton,
                    checked = autoUpdateCheckEnabled,
                    onCheckedChange = onAutoUpdateCheckChange,
                    onCheckClick = onManualUpdateCheck,
                    palette = palette
                )
            }
            row("update-hint-widget") {
                ActionRow(
                    language.choose(
                        "Віджет-підказка нової версії",
                        "New version hint widget",
                        "Виджет-подсказка новой версии"
                    ),
                    language.choose(
                        "Показувати підказку на 10 секунд, коли перевірка виявить оновлення",
                        "Show a hint for 10 seconds when a check finds an update",
                        "Показывать подсказку на 10 секунд, когда проверка найдёт обновление"
                    ),
                    palette
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        HudIconButton(
                            icon = R.drawable.ic_options_settings,
                            contentDescription = language.choose(
                                "Налаштування віджету-підказки",
                                "Update hint widget settings",
                                "Настройки виджета-подсказки"
                            ),
                            palette = palette,
                            tint = palette.accent,
                            modifier = Modifier.size(42.dp),
                            onClick = onUpdateHintSettings
                        )
                        HudSwitch(updateHintEnabled, onUpdateHintChange, palette)
                    }
                }
            }
            if (updateHintEnabled && !widgetOverlayPermission) {
                row("update-hint-overlay-permission") {
                    SettingRow(
                        language.choose("Показ поверх інших застосунків", "Display over other apps", "Показ поверх других приложений"),
                        language.choose("Потрібен для віджета-підказки", "Required for the update hint widget", "Нужен для виджета-подсказки"),
                        palette
                    ) {
                        HudButton(
                            language.choose("Надати дозвіл", "Grant permission", "Разрешить"),
                            palette, primary = true, width = 190.dp, onClick = onWidgetPermissionRequest
                        )
                    }
                }
            }
            row("beta-testing") {
                SwitchRow(copy.betaTesting, copy.betaTestingHint, betaChannelEnabled, palette, onChecked = onBetaChannelChange)
            }
            row("shutdown") {
                SettingRow(copy.shutdown, copy.shutdownHint, palette) {
                    HudIconButton(
                        icon = R.drawable.ic_shutdown,
                        contentDescription = copy.shutdown,
                        palette = palette,
                        tint = palette.red,
                        onClick = onShutdownClick
                    )
                }
            }
        }
        optionsSection(OptionsSectionKey.BasicNavigation, copy.basicNavigationOutput, R.drawable.ic_options_navigation) {
            row("png-output") {
                SwitchRow(copy.pngOutput, copy.pngHint, snapshot.pngOutputEnabled, palette,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.BasicPng, copy.pngOutput, snapshot.pngOutputEnabled) }) {
                    runAction { activity.composeSetPngOutputEnabled(it) }
                }
            }
            row("native-output") {
                SwitchRow(copy.nativeOutput, copy.nativeHint, snapshot.nativeOutputEnabled, palette,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.BasicNative, copy.nativeOutput, snapshot.nativeOutputEnabled) }) {
                    runAction { activity.composeSetNativeOutputEnabled(it) }
                }
            }
            row("maneuver-profile") {
                SettingRow(
                    language.choose(
                        "Профіль сумісності маневрів",
                        "Maneuver compatibility profile",
                        "Профиль совместимости манёвров"
                    ),
                    language.choose(
                        "Якщо штатна стрілка зависає або показує неправильний напрямок, спробуйте Baidu замість AMap.\nЗміна діятиме з наступного запуску виводу або тесту HUD.",
                        "If the car's native arrow gets stuck or points the wrong way, try Baidu instead of AMap.\nThe change takes effect the next time you start output or a HUD test.",
                        "Если штатная стрелка зависает или показывает неверное направление, попробуйте Baidu вместо AMap.\nИзменение применится при следующем запуске вывода или теста HUD."
                    ),
                    palette
                ) {
                    Segmented(
                        "AMap",
                        "Baidu",
                        snapshot.maneuverCompatibilityProfile == ManeuverCompatibilityProfile.AMAP,
                        palette,
                        onLeft = {
                            runAction {
                                activity.composeSetManeuverCompatibilityProfile(
                                    ManeuverCompatibilityProfile.AMAP
                                )
                            }
                        },
                        onRight = {
                            runAction {
                                activity.composeSetManeuverCompatibilityProfile(
                                    ManeuverCompatibilityProfile.BAIDU
                                )
                            }
                        },
                        itemWidth = 90.dp
                    )
                }
            }
            row("lane-output") {
                SwitchRow(copy.laneOutput, copy.laneHint, snapshot.laneOutputEnabled, palette,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.BasicLanes, copy.laneOutput, snapshot.laneOutputEnabled) }) {
                    runAction { activity.composeSetLaneOutputEnabled(it) }
                }
            }
            row("street-output") {
                SwitchRow(copy.streetOutput, copy.streetHint, snapshot.streetOutputEnabled, palette,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.BasicStreet, copy.streetOutput, snapshot.streetOutputEnabled) }) {
                    runAction { activity.composeSetStreetOutputEnabled(it) }
                }
            }
            row("text-transliteration") {
                SettingRow(copy.textTransliteration, copy.textTransliterationHint, palette,
                    onHelp = { hudHelpRequest = dropdownHelp(HudHelpTopicId.BasicTransliteration, copy.textTransliteration, snapshot.transliterationMode, textTransliterationModes) }) {
                    HudDropdown(
                        selectedIndex = snapshot.transliterationMode,
                        options = textTransliterationModes,
                        palette = palette,
                        width = 190.dp,
                        onSelected = { mode -> runAction { activity.composeSetTransliterationMode(mode) } }
                    )
                }
            }
            row("distance-output") {
                SwitchRow(copy.distanceOutput, copy.distanceHint, snapshot.distanceOutputEnabled, palette,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.BasicDistance, copy.distanceOutput, snapshot.distanceOutputEnabled) }) {
                    runAction { activity.composeSetDistanceOutputEnabled(it) }
                }
            }
            row("small-distance-clamp") {
                SwitchRow(
                    copy.smallDistanceClamp,
                    copy.smallDistanceHint,
                    snapshot.smallDistanceClampEnabled,
                    palette,
                    enabled = snapshot.distanceOutputEnabled,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.SmallDistanceClamp, copy.smallDistanceClamp, snapshot.smallDistanceClampEnabled) }
                ) { runAction { activity.composeSetSmallDistanceClamp(it) } }
            }
            row("vehicle-position") {
                SwitchRow(
                    copy.vehiclePosition,
                    copy.vehiclePositionHint,
                    snapshot.vehiclePositionEnabled,
                    palette
                ) { enabled ->
                    runAction { activity.composeSetVehiclePositionEnabled(enabled) }
                }
            }
        }
        optionsSection(OptionsSectionKey.Alerts, language.choose("Попередження", "Alerts", "Предупреждения"), R.drawable.ic_options_alerts) {
            row("waze-alerts") {
                SwitchRow(copy.showWazeAlerts, copy.showWazeAlertsHint, snapshot.wazeAlertsEnabled, palette,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.WazeAlerts, copy.showWazeAlerts, snapshot.wazeAlertsEnabled) }) {
                    runAction { activity.composeSetWazeAlertsEnabled(it) }
                }
            }
            row("waze-alert-field") {
                val title = language.choose("Поле виводу попереджень", "Alert output field", "Поле вывода предупреждений")
                SettingRow(
                    title,
                    language.choose("У полі маневру або окремо ліворуч від смуг.",
                        "In the maneuver field or separately to the left of the lanes.",
                        "В поле манёвра или отдельно слева от полос."),
                    palette,
                    enabled = snapshot.wazeAlertsEnabled,
                    onHelp = { hudHelpRequest = dropdownHelp(HudHelpTopicId.WazeAlertField, title, snapshot.wazeAlertField, wazeAlertFields) }
                ) {
                    HudDropdown(
                        selectedIndex = snapshot.wazeAlertField,
                        options = wazeAlertFields,
                        palette = palette,
                        width = 190.dp,
                        enabled = snapshot.wazeAlertsEnabled,
                        onSelected = { field -> runAction { activity.composeSetWazeAlertField(field) } }
                    )
                }
            }
            row("waze-warning-distance-color") {
                WidgetColorLine(
                    localizedColorTitle(HudTextColorSlot.Warning, language),
                    hudPresentation.warningColor,
                    palette,
                    snapshot.wazeAlertsEnabled
                            && snapshot.wazeAlertField == HudPrefs.WAZE_ALERT_FIELD_EXPERIMENTAL,
                    onHelp = { hudHelpRequest = colorHelp(HudTextColorSlot.Warning) }
                ) { hudColorTarget = HudTextColorSlot.Warning }
            }
        }
        optionsSection(OptionsSectionKey.RouteEta, language.choose("ЕТА маршруту", "Route ETA", "ETA маршрута"), R.drawable.ic_options_schedule) {
            row("eta-output-mode") {
                SettingRow(etaOutputModeTitle, etaOutputModeHint, palette,
                    onHelp = { hudHelpRequest = dropdownHelp(
                        HudHelpTopicId.EtaOutputMode, etaOutputModeTitle,
                        snapshot.etaOutputMode, etaOutputModes) }) {
                    HudDropdown(
                        selectedIndex = snapshot.etaOutputMode,
                        options = etaOutputModes,
                        palette = palette,
                        width = 190.dp,
                        onSelected = { mode -> runAction { activity.composeSetEtaOutputMode(mode) } }
                    )
                }
            }
            row("route-metrics-mode") {
                SettingRow(routeMetricsTitle, routeMetricsHint, palette,
                    enabled = etaOutputEnabled,
                    onHelp = { hudHelpRequest = dropdownHelp(
                        HudHelpTopicId.EtaMode, routeMetricsTitle,
                        routeMetricsScopeIndex, routeMetricScopeModes) }) {
                    Segmented(
                        routeMetricScopeModes[0], routeMetricScopeModes[1],
                        routeMetricsScopeIndex == 0, palette,
                        onLeft = { runAction { activity.composeSetRouteMetricsMode(HudPrefs.ROUTE_METRICS_NEXT_STOP) } },
                        onRight = { runAction { activity.composeSetRouteMetricsMode(HudPrefs.ROUTE_METRICS_WHOLE_ROUTE) } },
                        itemWidth = 120.dp,
                        enabled = etaOutputEnabled
                    )
                }
            }
            row("eta-output-field") {
                val title = language.choose("Поле виводу ЕТА", "ETA output field", "Поле вывода ETA")
                SettingRow(
                    title,
                    language.choose("У вулиці або в окремому блоці праворуч.",
                        "In the street text or a separate block on the right.",
                        "В тексте улицы или в отдельном блоке справа."),
                    palette,
                    enabled = alternativeEtaEnabled,
                    onHelp = { hudHelpRequest = dropdownHelp(HudHelpTopicId.EtaOutputField, title, snapshot.etaOutputField, etaOutputFields) }
                ) {
                    HudDropdown(
                        selectedIndex = snapshot.etaOutputField,
                        options = etaOutputFields,
                        palette = palette,
                        width = 190.dp,
                        enabled = alternativeEtaEnabled,
                        onSelected = { field -> runAction { activity.composeSetEtaOutputField(field) } }
                    )
                }
            }
            val etaStreetEnabled = alternativeEtaEnabled
                    && snapshot.etaOutputField == HudPrefs.ETA_OUTPUT_FIELD_STREET
            val etaColorsEnabled = alternativeEtaEnabled
                    && snapshot.etaOutputField == HudPrefs.ETA_OUTPUT_FIELD_EXPERIMENTAL
            val etaStreetFormats = when (language) {
                Language.Ua -> listOf("Приставити", "Замінити")
                Language.En -> listOf("Prepend", "Replace")
                Language.Ru -> listOf("Добавить", "Заменить")
            }
            val etaStreetFormatTitle = language.choose("Формат ЕТА у полі вулиці",
                "ETA format in street field", "Формат ETA в поле улицы")
            val etaWaitTitle = language.choose("Дочікуватись повного показу тексту вулиці",
                "Wait for the full street text to display", "Дождаться полного показа текста улицы")
            val etaWaitHint = language.choose(
                "Оновлювати ЕТА після повного проходження тексту або зміни вулиці",
                "Update ETA after the text finishes scrolling or the street changes",
                "Обновлять ETA после завершения прокрутки текста или смены улицы")
            row("eta-street-format") {
                SettingRow(
                    etaStreetFormatTitle,
                    language.choose("Додати ЕТА перед вулицею або показувати лише вибрані складові ЕТА",
                        "Prepend ETA to the street or show only the selected ETA values",
                        "Добавить ETA перед улицей или показывать только выбранные значения ETA"),
                    palette,
                    enabled = etaStreetEnabled,
                    onHelp = {
                        hudHelpRequest = dropdownHelp(
                            HudHelpTopicId.EtaStreetFormat,
                            etaStreetFormatTitle,
                            hudPresentation.streetFormat.ordinal,
                            etaStreetFormats
                        )
                    }
                ) {
                    HudDropdown(
                        selectedIndex = hudPresentation.streetFormat.ordinal,
                        options = etaStreetFormats,
                        palette = palette,
                        width = 190.dp,
                        enabled = etaStreetEnabled,
                        onSelected = { format ->
                            runAction { activity.composeSetEtaStreetFormat(format) }
                        }
                    )
                }
            }
            row("eta-wait-full-text") {
                SwitchRow(
                    etaWaitTitle,
                    etaWaitHint,
                    hudPresentation.waitForFullText,
                    palette,
                    enabled = hudPresentation.waitApplies(etaStreetEnabled)
                ) { enabled ->
                    runAction {
                        activity.composeSetEtaWaitForFullTextEnabled(enabled)
                    }
                }
            }
            row("eta-output") {
                SwitchRow(copy.showEta, copy.showEtaHint, snapshot.etaOutputEnabled, palette,
                    enabled = etaOutputEnabled,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.EtaOutput, copy.showEta, snapshot.etaOutputEnabled) }) {
                    runAction { activity.composeSetEtaOutputEnabled(it) }
                }
            }
            row("eta-arrival-color") {
                WidgetColorLine(
                    localizedColorTitle(HudTextColorSlot.Arrival, language),
                    hudPresentation.arrivalColor,
                    palette,
                    etaColorsEnabled && snapshot.etaOutputEnabled,
                    onHelp = { hudHelpRequest = colorHelp(HudTextColorSlot.Arrival) }
                ) { hudColorTarget = HudTextColorSlot.Arrival }
            }
            row("remaining-time-output") {
                SwitchRow(copy.showRemainingTime, copy.showRemainingTimeHint, snapshot.remainingTimeOutputEnabled, palette,
                    enabled = etaOutputEnabled,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.RemainingTime, copy.showRemainingTime, snapshot.remainingTimeOutputEnabled) }) {
                    runAction { activity.composeSetRemainingTimeOutputEnabled(it) }
                }
            }
            row("eta-duration-color") {
                WidgetColorLine(
                    localizedColorTitle(HudTextColorSlot.Duration, language),
                    hudPresentation.durationColor,
                    palette,
                    etaColorsEnabled && snapshot.remainingTimeOutputEnabled,
                    onHelp = { hudHelpRequest = colorHelp(HudTextColorSlot.Duration) }
                ) { hudColorTarget = HudTextColorSlot.Duration }
            }
            row("remaining-distance-output") {
                SwitchRow(copy.showRemainingDistance, copy.showRemainingDistanceHint, snapshot.remainingDistanceOutputEnabled, palette,
                    enabled = etaOutputEnabled,
                    onHelp = { hudHelpRequest = switchHelp(HudHelpTopicId.RemainingDistance, copy.showRemainingDistance, snapshot.remainingDistanceOutputEnabled) }) {
                    runAction { activity.composeSetRemainingDistanceOutputEnabled(it) }
                }
            }
            row("eta-remaining-color") {
                WidgetColorLine(
                    localizedColorTitle(HudTextColorSlot.Remaining, language),
                    hudPresentation.remainingColor,
                    palette,
                    etaColorsEnabled && snapshot.remainingDistanceOutputEnabled,
                    onHelp = { hudHelpRequest = colorHelp(HudTextColorSlot.Remaining) }
                ) { hudColorTarget = HudTextColorSlot.Remaining }
            }
        }
        optionsSection(OptionsSectionKey.ManeuverTrafficLight,
            language.choose("Поле світлофору", "Traffic-light field", "Поле светофора"),
            R.drawable.ic_options_traffic_light) {
            maneuverLight.rowKeys().forEach { rowKey ->
                row("maneuver-traffic-light-$rowKey") {
                    maneuverLight.RowContent(rowKey, language, palette)
                }
            }
            cruiseLight.rowKeys().forEach { rowKey ->
                row("cruise-traffic-light-$rowKey") {
                    cruiseLight.RowContent(rowKey, language, palette)
                }
            }
            row("maneuver-traffic-light-note") { TrafficLightValueNote(language, palette) }
        }
        optionsSection(OptionsSectionKey.SpeedLimit, language.choose("Обмеження швидкості", "Speed limit", "Ограничение скорости"), R.drawable.ic_options_speed) {
            row("speed-limit-mode") {
                val title = language.choose("Режим виводу обмеження швидкості", "Speed limit output mode", "Режим вывода ограничения скорости")
                SettingRow(title, speedLimitModeHint, palette,
                    onHelp = { hudHelpRequest = dropdownHelp(HudHelpTopicId.SpeedLimitMode, title, speedLimitModeIndex, speedLimitModes) }) {
                    HudDropdown(
                        selectedIndex = speedLimitModeIndex,
                        options = speedLimitModes,
                        palette = palette,
                        width = 190.dp,
                        onSelected = { index -> runAction {
                            activity.composeSetSpeedLimitMode(HudPrefs.speedLimitModeFromUiIndex(index))
                        } }
                    )
                }
            }
            row("speed-limit-native-delay") {
                SwitchRow(
                    language.choose(
                        "Затримка зміни обмеження швидкості у режимі «Штатний/ADAS»",
                        "Speed limit change delay in Native/ADAS mode",
                        "Задержка изменения ограничения скорости в режиме «Штатный/ADAS»"),
                    language.choose(
                        "Додає 5 секунд очікування після зчитування знака перед зміною обмеження швидкості в ADAS, щоб уникати швидких перемикань.",
                        "Adds a 5-second wait after reading a sign before changing the ADAS speed limit, to avoid rapid changes.",
                        "Добавляет 5 секунд ожидания после считывания знака перед изменением ограничения скорости в ADAS, чтобы избежать быстрых переключений."),
                    snapshot.nativeSpeedLimitDelayEnabled,
                    palette,
                    enabled = nativeSpeedLimitFallbackEnabled,
                    onChecked = { enabled -> runAction {
                        activity.composeSetNativeSpeedLimitDelayEnabled(enabled)
                    } }
                )
            }
            row("speed-limit-native-fallback-mode") {
                SettingRow(
                    nativeSpeedLimitFallbackTitle,
                    nativeSpeedLimitFallbackHint,
                    palette,
                    enabled = nativeSpeedLimitFallbackEnabled,
                    onHelp = { hudHelpRequest = dropdownHelp(
                        HudHelpTopicId.SpeedLimitNativeFallbackMode,
                        nativeSpeedLimitFallbackTitle,
                        snapshot.nativeSpeedLimitFallbackMode,
                        nativeSpeedLimitFallbackModes) }
                ) {
                    HudDropdown(
                        selectedIndex = snapshot.nativeSpeedLimitFallbackMode,
                        options = nativeSpeedLimitFallbackModes,
                        palette = palette,
                        width = 190.dp,
                        enabled = nativeSpeedLimitFallbackEnabled,
                        onSelected = { mode -> runAction {
                            activity.composeSetNativeSpeedLimitFallbackMode(mode)
                        } }
                    )
                }
            }
            row("speed-limit-fallback") {
                SettingRow(
                    language.choose("Накладання у режимі «У вільному полі»", "Overlay in \"In a free field\" mode", "Наложение в режиме «В свободном поле»"),
                    freeFallbackHint,
                    palette,
                    enabled = freeFallbackEnabled,
                    onHelp = { hudHelpRequest = dropdownHelp(HudHelpTopicId.SpeedLimitFallback,
                        language.choose("Накладання у режимі «У вільному полі»", "Overlay in \"In a free field\" mode", "Наложение в режиме «В свободном поле»"),
                        snapshot.speedLimitFreeFallback, speedLimitFallbackModes) }
                ) {
                    HudDropdown(
                        selectedIndex = snapshot.speedLimitFreeFallback,
                        options = speedLimitFallbackModes,
                        palette = palette,
                        width = 190.dp,
                        enabled = freeFallbackEnabled,
                        onSelected = { mode -> runAction { activity.composeSetSpeedLimitFreeFallback(mode) } }
                    )
                }
            }
            row("speed-limit-overlay-seconds") {
                SettingRow(
                    language.choose("Час показу при накладанні", "Display time when overlapping", "Время показа при наложении"),
                    overlaySecondsHint,
                    palette,
                    enabled = overlaySecondsEnabled
                ) {
                    HudIntegerStepper(
                        value = snapshot.speedLimitOverlaySeconds,
                        palette = palette,
                        enabled = overlaySecondsEnabled,
                        onValueChange = { seconds -> runAction { activity.composeSetSpeedLimitOverlaySeconds(seconds) } }
                    )
                }
            }
            row("speed-limit-composite-placement") {
                SettingRow(
                    language.choose("Поле для виводу у композитному режимі", "Composite output field", "Поле вывода в композитном режиме"),
                    compositePlacementHint,
                    palette,
                    enabled = compositeEnabled,
                    onHelp = { hudHelpRequest = dropdownHelp(HudHelpTopicId.SpeedLimitCompositeField,
                        language.choose("Поле для виводу у композитному режимі", "Composite output field", "Поле вывода в композитном режиме"),
                        snapshot.speedLimitCompositePlacement, speedLimitCompositePlacementModes) }
                ) {
                    HudDropdown(
                        selectedIndex = snapshot.speedLimitCompositePlacement,
                        options = speedLimitCompositePlacementModes,
                        palette = palette,
                        width = 190.dp,
                        enabled = compositeEnabled,
                        onSelected = { placement -> runAction { activity.composeSetSpeedLimitCompositePlacement(placement) } }
                    )
                }
            }
            row("speed-limit-maneuver-size") {
                SettingRow(
                    language.choose("Розмір знаку у полі маневру", "Sign size in maneuver field", "Размер знака в поле манёвра"),
                    compositeManeuverSizeHint,
                    palette,
                    enabled = compositeEnabled,
                    onHelp = { hudHelpRequest = integerHelp(HudHelpTopicId.SpeedLimitCompositeManeuverSize,
                        language.choose("Розмір знаку у полі маневру", "Sign size in maneuver field", "Размер знака в поле манёвра"),
                        snapshot.speedLimitManeuverOverlaySize) }
                ) {
                    HudIntegerStepper(
                        value = snapshot.speedLimitManeuverOverlaySize,
                        palette = palette,
                        enabled = compositeEnabled,
                        maxValue = 103,
                        fallbackValue = 64,
                        onValueChange = { size -> runAction { activity.composeSetSpeedLimitManeuverOverlaySize(size) } }
                    )
                }
            }
            row("speed-limit-lane-size") {
                SettingRow(
                    language.choose("Розмір знаку у полі для смуг", "Sign size in lane field", "Размер знака в поле полос"),
                    compositeLaneSizeHint,
                    palette,
                    enabled = compositeEnabled,
                    onHelp = { hudHelpRequest = integerHelp(HudHelpTopicId.SpeedLimitCompositeLaneSize,
                        language.choose("Розмір знаку у полі для смуг", "Sign size in lane field", "Размер знака в поле полос"),
                        snapshot.speedLimitLaneOverlaySize) }
                ) {
                    HudIntegerStepper(
                        value = snapshot.speedLimitLaneOverlaySize,
                        palette = palette,
                        enabled = compositeEnabled,
                        maxValue = 36,
                        fallbackValue = 36,
                        onValueChange = { size -> runAction { activity.composeSetSpeedLimitLaneOverlaySize(size) } }
                    )
                }
            }
        }
        optionsSection(OptionsSectionKey.MapDisplay, language.choose("Показ мапи", "Map display", "Показ карты"), R.drawable.ic_options_map) {
            val mapSettings = snapshot.mapSettings
            val mapTopic = HudHelpCatalog.topic(HudHelpTopicId.MapOutputMode)
            val mapModes = mapTopic.frames.map { it.label(language) }
            val mapEditorEnabled = mapSettings.mode == HudMapSettings.EXPERIMENTAL
            val mapProfilesEnabled = mapSettings.mode != HudMapSettings.OFF
            val nextMapProfileSource = snapshot.installedMapProfileSources
                .asSequence()
                .sortedBy { it.ordinal }
                .firstOrNull { it !in snapshot.mapProfiles }
            val mapProfileRunning = snapshot.mapProfileCalibration.running
            val mapLiveSessionRunning = snapshot.mapLive?.running == true
            val mapLiveRunning = mapLiveSessionRunning && !mapProfileRunning
            val shanghaiBusy = snapshot.shanghai.isBusy()
            row("map-output-mode") {
                SettingRow(
                    mapTopic.title(language),
                    language.choose("Виберіть спосіб показу мапи на HUD", "Choose how to display the map on the HUD", "Выберите способ показа карты на HUD"),
                    palette,
                    onHelp = { hudHelpRequest = dropdownHelp(
                        HudHelpTopicId.MapOutputMode, mapTopic.title(language), mapSettings.mode, mapModes) }
                ) {
                    HudDropdown(
                        selectedIndex = mapSettings.mode,
                        options = mapModes,
                        palette = palette,
                        width = 210.dp,
                        onSelected = { mode -> runAction { activity.composeSetMapMode(mode) } }
                    )
                }
            }
            row("map-update-rate") {
                SettingRow(
                    language.choose("Частота оновлення мапи", "Map update rate", "Частота обновления карты"),
                    language.choose("Більша частота оновлення створює більше навантаження на систему", "A higher update rate increases system load", "Более высокая частота обновления увеличивает нагрузку на систему"),
                    palette,
                    enabled = mapProfilesEnabled
                ) {
                    Segmented(
                        left = language.choose("1 Гц", "1 Hz", "1 Гц"),
                        right = language.choose("5 Гц", "5 Hz", "5 Гц"),
                        leftActive = mapSettings.updateRateHz == 1,
                        palette = palette,
                        onLeft = { runAction { activity.composeSetMapUpdateRate(1) } },
                        onRight = { runAction { activity.composeSetMapUpdateRate(5) } },
                        itemWidth = 90.dp,
                        enabled = mapProfilesEnabled
                    )
                }
            }
            row("map-source-profiles") {
                val title = language.choose("Профілі мапи", "Map profiles", "Профили карты")
                SettingRow(
                    title,
                    language.choose(
                        "Окреме кадрування картинки для кожного навігатора та режиму",
                        "Image framing for each navigator and mode",
                        "Отдельное кадрирование картинки для каждого навигатора и режима"),
                    palette,
                    enabled = mapProfilesEnabled
                ) {
                    MapProfileAddButton(
                        label = language.choose("Додати профіль", "Add profile", "Добавить профиль"),
                        palette = palette,
                        enabled = mapProfilesEnabled && nextMapProfileSource != null,
                        onClick = { nextMapProfileSource?.let(onOpenMapProfile) }
                    )
                }
            }
            if (snapshot.mapProfiles.isEmpty()) {
                row("map-profiles-empty") {
                    Text(
                        language.choose(
                            "Збережених профілів ще немає",
                            "No saved profiles yet",
                            "Сохранённых профилей пока нет"),
                        color = if (mapProfilesEnabled) palette.muted else palette.muted.copy(alpha = 0.62f),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
            snapshot.mapProfiles.values.sortedBy { it.source.ordinal }.forEach { profile ->
                row("map-profile-${profile.source.name.lowercase(Locale.ROOT)}") {
                    val installed = profile.source in snapshot.installedMapProfileSources
                    val status = if (installed) "" else language.choose(
                        " · Не встановлено", " · Not installed", " · Не установлено")
                    TransferProfileRow(
                        summary = "${mapProfileSourceTitle(profile.source, language)} · X ${profile.x}% · Y ${profile.y}% · ${profile.scale}%$status",
                        language = language,
                        palette = palette,
                        enabled = mapProfilesEnabled,
                        onEdit = { onOpenMapProfile(profile.source) },
                        onDelete = { onDeleteMapProfile(profile.source) }
                    )
                }
            }
            row("map-layout-preset") {
                SettingRow(
                    language.choose("Розташування мапи", "Map layout", "Расположение карты"),
                    language.choose(
                        "Готове розташування або власні налаштування мапи та смуг",
                        "A preset or your own map and lane settings",
                        "Готовое расположение или свои настройки карты и полос"),
                    palette,
                    enabled = mapEditorEnabled
                ) {
                    HudDropdown(
                        selectedIndex = mapSettings.preset,
                        options = listOf(
                            language.choose("Власний", "Custom", "Свой"),
                            language.choose("Більша праворуч", "Larger on the right", "Больше справа")),
                        palette = palette,
                        width = 220.dp,
                        enabled = mapEditorEnabled,
                        onSelected = { preset -> runAction { activity.composeSetMapPreset(preset) } }
                    )
                }
            }
            row("map-layout-defaults") {
                SettingRow(
                    language.choose("Типова композиція", "Default composition", "Типовая композиция"),
                    language.choose(
                        "Відновлює розташування й масштаб мапи та смуг",
                        "Restores map and lane positions and scales",
                        "Восстанавливает расположение и масштаб карты и полос"),
                    palette,
                    enabled = mapEditorEnabled
                ) {
                    HudButton(
                        language.choose("Відновити типові", "Restore defaults", "Восстановить типовые"),
                        palette,
                        width = 220.dp,
                        enabled = mapEditorEnabled && mapSettings != mapSettings.withDefaultGeometry(),
                        onClick = { runAction { activity.composeRestoreMapLayoutDefaults() } }
                    )
                }
            }
            row("map-live-display") {
                Column(Modifier.fillMaxWidth()) {
                    SettingRow(
                        language.choose("Живий показ", "Live display", "Живой показ"),
                        language.choose(
                            "Зміни мапи та смуг видно одразу під час тесту",
                            "Map and lane changes appear immediately during the test",
                            "Изменения карты и полос видны сразу во время теста"),
                        palette,
                        enabled = mapEditorEnabled
                    ) {
                        Pill(
                            if (mapLiveRunning) copy.hudCheckRunning else copy.hudCheckStopped,
                            if (mapLiveRunning) palette.green else palette.muted,
                            if (mapLiveRunning) palette.greenSoft else palette.disabled
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        HudButton(
                            language.choose("Почати тест", "Start test", "Начать тест"),
                            palette,
                            primary = true,
                            enabled = mapEditorEnabled && !mapLiveSessionRunning
                                && !mapProfileRunning && !shanghaiBusy,
                            width = 0.dp,
                            modifier = Modifier.weight(1f),
                            onClick = { runAction { activity.composeStartMapLive() } }
                        )
                        HudButton(
                            language.choose("Зупинити тест", "Stop test", "Остановить тест"),
                            palette,
                            enabled = mapLiveRunning,
                            width = 0.dp,
                            modifier = Modifier.weight(1f),
                            onClick = { runAction { activity.composeStopMapLive() } }
                        )
                    }
                    if (shanghaiBusy) {
                        Text(
                            language.choose(
                                "Спочатку завершіть тест у Шанхаї.",
                                "Finish the Shanghai test first.",
                                "Сначала завершите тест в Шанхае."),
                            color = palette.muted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
                        )
                    } else {
                        Text(
                            language.choose(
                                "Вивід використовує ваші налаштування HUD. Маневр і попередження у спільному полі чергуються кожні 5 с.",
                                "Output follows your HUD settings. A maneuver and warning sharing one field alternate every 5 s.",
                                "Вывод использует ваши настройки HUD. Манёвр и предупреждение в общем поле чередуются каждые 5 с."),
                            color = palette.muted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            }
            val geometry = mapSettings.geometry()
            row("map-layout-map-x") {
                MapGeometryRow(
                    title = language.choose("Мапа: вліво / вправо", "Map: left / right", "Карта: влево / вправо"),
                    hint = language.choose("− — вліво, + — вправо", "− moves left, + moves right", "− — влево, + — вправо"),
                    value = geometry.mapX, minimum = -250, maximum = 250, palette = palette,
                    enabled = mapEditorEnabled, showTicks = false,
                    onValueChange = { value -> runAction {
                        activity.composeSetMapValue(HudMapSettings.CONTROL_MAP_X, value)
                    } }
                )
            }
            row("map-layout-map-y") {
                MapGeometryRow(
                    title = language.choose("Мапа: вгору / вниз", "Map: up / down", "Карта: вверх / вниз"),
                    hint = language.choose("− — вгору, + — вниз", "− moves up, + moves down", "− — вверх, + — вниз"),
                    value = geometry.mapY, minimum = -60, maximum = 60, palette = palette,
                    enabled = mapEditorEnabled, showTicks = true,
                    onValueChange = { value -> runAction {
                        activity.composeSetMapValue(HudMapSettings.CONTROL_MAP_Y, value)
                    } }
                )
            }
            row("map-layout-map-scale") {
                MapGeometryRow(
                    title = language.choose("Масштаб мапи", "Map scale", "Масштаб карты"),
                    hint = language.choose("− — менше, + — більше", "− makes smaller, + makes larger", "− — меньше, + — больше"),
                    value = geometry.mapScale, minimum = 40, maximum = 150, suffix = "%", palette = palette,
                    enabled = mapEditorEnabled, showTicks = true,
                    onValueChange = { value -> runAction {
                        activity.composeSetMapValue(HudMapSettings.CONTROL_MAP_SCALE, value)
                    } }
                )
            }
            row("map-layout-lane-x") {
                MapGeometryRow(
                    title = language.choose("Смуги: вліво / вправо", "Lanes: left / right", "Полосы: влево / вправо"),
                    hint = language.choose("− — вліво, + — вправо; у межах рядка смуг", "− moves left, + moves right; within the lane row", "− — влево, + — вправо; в пределах строки полос"),
                    value = geometry.laneX, minimum = -50, maximum = 50, palette = palette,
                    enabled = mapEditorEnabled, showTicks = true,
                    onValueChange = { value -> runAction {
                        activity.composeSetMapValue(HudMapSettings.CONTROL_LANE_X, value)
                    } }
                )
            }
            row("map-layout-lane-y") {
                MapGeometryRow(
                    title = language.choose("Смуги: вгору / вниз", "Lanes: up / down", "Полосы: вверх / вниз"),
                    hint = language.choose("− — вгору, + — вниз; у межах рядка смуг", "− moves up, + moves down; within the lane row", "− — вверх, + — вниз; в пределах строки полос"),
                    value = geometry.laneY, minimum = -50, maximum = 50, palette = palette,
                    enabled = mapEditorEnabled, showTicks = true,
                    onValueChange = { value -> runAction {
                        activity.composeSetMapValue(HudMapSettings.CONTROL_LANE_Y, value)
                    } }
                )
            }
            row("map-layout-lane-scale") {
                MapGeometryRow(
                    title = language.choose("Масштаб смуг", "Lane scale", "Масштаб полос"),
                    hint = language.choose("− — менше, + — більше", "− makes smaller, + makes larger", "− — меньше, + — больше"),
                    value = geometry.laneScale, minimum = 40, maximum = 100, suffix = "%", palette = palette,
                    enabled = mapEditorEnabled, showTicks = true,
                    onValueChange = { value -> runAction {
                        activity.composeSetMapValue(HudMapSettings.CONTROL_LANE_SCALE, value)
                    } }
                )
            }
        }
        optionsSection(OptionsSectionKey.WazeFeatures, copy.wazeFeatures, R.drawable.waze_app_icon) {
            row("waze-custom-surface") {
                SwitchRow(copy.customSurface, copy.customSurfaceHint, snapshot.wazeCustomSurfaceEnabled, palette) {
                    runAction { activity.composeSetWazeCustomSurfaceEnabled(it) }
                }
            }
        }
        optionsSection(OptionsSectionKey.ExtraNavigation, copy.extraNavigationOptions, R.drawable.ic_options_settings) {
            row("tbt-without-hud") {
                SwitchRow(copy.tbtWithoutHudOutput, copy.tbtWithoutHudOutputHint, snapshot.tbtWithoutHudOutputEnabled, palette) {
                    runAction { activity.composeSetTbtWithoutHudOutputEnabled(it) }
                }
            }
            row("switch-to-tbt-on-hud-start") {
                SwitchRow(copy.switchToTbtOnHudStart, copy.switchToTbtOnHudStartHint, snapshot.switchToTbtOnHudStartEnabled, palette) {
                    runAction { activity.composeSetSwitchToTbtOnHudStartEnabled(it) }
                }
            }
            row("text-direction") {
                SwitchRow(copy.textDirectionOutput, copy.textDirectionOutputHint, snapshot.textDirectionOutputEnabled, palette) {
                    runAction { activity.composeSetTextDirectionOutputEnabled(it) }
                }
            }
        }
        optionsSection(OptionsSectionKey.DashboardWindowProfile, copy.dashboardWindowSize, R.drawable.ic_options_directions_car) {
            row("dashboard-screen-mode") {
                SettingRow(copy.dashboardScreenMode, copy.dashboardScreenModeHint, palette) {
                    HudDropdown(
                        selectedIndex = snapshot.dashboardScreenMode,
                        options = dashboardScreenModes,
                        palette = palette,
                        width = 190.dp,
                        onSelected = { mode -> runAction { activity.composeSetDashboardScreenMode(mode) } }
                    )
                }
            }
            row("dashboard-keep-black-background") {
                SwitchRow(
                    language.choose(
                        "Залишати чорне тло при поверненні на планшет",
                        "Keep black background when returning to the tablet",
                        "Оставлять чёрный фон при возврате на планшет"),
                    language.choose(
                        "Після повернення застосунку на планшет залишає чорне тло в області його вікна на приборці.",
                        "Keeps a black background in the app's dashboard window area after returning the app to the tablet.",
                        "После возврата приложения на планшет оставляет чёрный фон в области его окна на приборке."),
                    snapshot.dashboardKeepBlackBackground,
                    palette
                ) { enabled ->
                    runAction { activity.composeSetDashboardKeepBlackBackgroundEnabled(enabled) }
                }
            }
            if (snapshot.dashboardScreenMode != HudPrefs.DASHBOARD_MODE_NONE) {
                row("dashboard-format-method") {
                    ActionRow(
                        language.choose("Спосіб встановлення формату екрану", "Screen format method", "Способ установки формата экрана"),
                        if (snapshot.dashboardFormatMethod == HudPrefs.DASHBOARD_FORMAT_NO_SWITCHING) language.choose(
                            "Переносить застосунок у вибрану область приборки, не змінюючи її штатний режим.",
                            "Moves the app to the selected dashboard area without changing the dashboard's native mode.",
                            "Переносит приложение в выбранную область приборки, не меняя её штатный режим."
                        ) else language.choose(
                            "Бажаний режим - штатний. Якщо штатний не працює - використовуйте альтернативний",
                            "Preferred mode: Native. If Native does not work, use Alternative.",
                            "Предпочтительный режим — штатный. Если он не работает, используйте альтернативный."),
                        palette
                    ) {
                        Segmented(
                            left = language.choose("Штатний", "Native", "Штатный"),
                            right = language.choose("Альтернативний", "Alternative", "Альтернативный"),
                            leftActive = snapshot.dashboardFormatMethod == HudPrefs.DASHBOARD_FORMAT_NATIVE,
                            palette = palette,
                            onLeft = {
                                runAction {
                                    activity.composeSetDashboardFormatMethod(
                                        snapshot.dashboardScreenMode,
                                        HudPrefs.DASHBOARD_FORMAT_NATIVE
                                    )
                                }
                            },
                            onRight = {
                                runAction {
                                    activity.composeSetDashboardFormatMethod(
                                        snapshot.dashboardScreenMode,
                                        HudPrefs.DASHBOARD_FORMAT_ALTERNATIVE
                                    )
                                }
                            },
                            itemWidth = 150.dp,
                            third = if (snapshot.dashboardScreenMode == HudPrefs.DASHBOARD_MODE_PARTIAL)
                                language.choose("Без перемикання", "No switching", "Без переключения") else null,
                            thirdActive = snapshot.dashboardScreenMode == HudPrefs.DASHBOARD_MODE_PARTIAL
                                && snapshot.dashboardFormatMethod == HudPrefs.DASHBOARD_FORMAT_NO_SWITCHING,
                            onThird = {
                                runAction {
                                    activity.composeSetDashboardFormatMethod(
                                        snapshot.dashboardScreenMode,
                                        HudPrefs.DASHBOARD_FORMAT_NO_SWITCHING
                                    )
                                }
                            }
                        )
                    }
                }
                row("dashboard-width") {
                    DashboardPercentRow(copy.dashboardWidth, copy.dashboardWidthHint,
                        snapshot.dashboardWidthPercent,
                        DashboardProjectionPolicy.MIN_WIDTH_PERCENT,
                        DashboardProjectionPolicy.MAX_WIDTH_PERCENT, palette) {
                        runAction {
                            activity.composeSetDashboardWidthPercent(
                                snapshot.dashboardScreenMode, it)
                        }
                    }
                }
                row("dashboard-height") {
                    DashboardPercentRow(copy.dashboardHeight, copy.dashboardHeightHint,
                        snapshot.dashboardHeightPercent,
                        DashboardProjectionPolicy.MIN_HEIGHT_PERCENT,
                        DashboardProjectionPolicy.MAX_HEIGHT_PERCENT, palette) {
                        runAction {
                            activity.composeSetDashboardHeightPercent(
                                snapshot.dashboardScreenMode, it)
                        }
                    }
                }
                row("dashboard-offset") {
                    DashboardPercentRow(copy.dashboardOffset, copy.dashboardOffsetHint,
                        snapshot.dashboardOffsetPercent,
                        DashboardProjectionPolicy.MIN_OFFSET_PERCENT,
                        DashboardProjectionPolicy.MAX_OFFSET_PERCENT, palette) {
                        runAction {
                            activity.composeSetDashboardOffsetPercent(
                                snapshot.dashboardScreenMode, it)
                        }
                    }
                }
                row("dashboard-scale") {
                    DashboardPercentRow(copy.dashboardScale, copy.dashboardScaleHint,
                        snapshot.dashboardScalePercent,
                        DashboardProjectionPolicy.MIN_SCALE_PERCENT,
                        DashboardProjectionPolicy.MAX_SCALE_PERCENT, palette) {
                        runAction {
                            activity.composeSetDashboardScalePercent(
                                snapshot.dashboardScreenMode, it)
                        }
                    }
                }
            }
        }
        optionsSection(
            OptionsSectionKey.DashboardWidget,
            language.choose("Віджет приборки", "Dashboard widget", "Виджет приборки"),
            R.drawable.ic_options_widgets,
            preview = { DashboardWidgetSample(dashboardWidget, copy.language, palette) }
        ) {
            row("widget-shape") {
                SettingRow(
                    language.choose("Віджет зміни приборки", "Dashboard switch widget", "Виджет переключения приборки"),
                    language.choose("Оберіть форму, щоб увімкнути віджет", "Choose a shape to enable the widget", "Выберите форму, чтобы включить виджет"),
                    palette
                ) {
                    HudDropdown(
                        selectedIndex = dashboardWidget.shape.ordinal,
                        options = when (language) {
                            Language.Ua -> listOf("Викл.", "Квадрат", "Коло")
                            Language.En -> listOf("Off", "Square", "Circle")
                            Language.Ru -> listOf("Выкл.", "Квадрат", "Круг")
                        },
                        palette = palette,
                        width = 190.dp,
                        optionIcons = listOf(null, 1, 2),
                        onSelected = { index ->
                            onDashboardWidgetChange(
                                dashboardWidget.selectShape(DashboardWidgetShape.entries[index]).normalized()
                            )
                        }
                    )
                }
            }
            row("widget-auto-collapse") {
                SwitchRow(
                    language.choose("Автоматично згортати віджет після зміни режиму", "Automatically collapse the widget after a mode change", "Автоматически сворачивать виджет после смены режима"),
                    "",
                    dashboardWidget.autoCollapse,
                    palette,
                    enabled = dashboardWidget.enabled
                ) {
                    onDashboardWidgetChange(dashboardWidget.copy(autoCollapse = it))
                }
            }
            row("widget-auto-collapse-inactivity") {
                SwitchRow(
                    language.choose("Автоматично згортати віджет через 5 секунд неактивності", "Automatically collapse the widget after 5 seconds of inactivity", "Автоматически сворачивать виджет через 5 секунд бездействия"),
                    "",
                    dashboardWidget.autoCollapseAfterInactivity,
                    palette,
                    enabled = dashboardWidget.enabled
                ) {
                    onDashboardWidgetChange(dashboardWidget.copy(autoCollapseAfterInactivity = it))
                }
            }
            row("widget-apply-window-profile") {
                SwitchRow(
                    language.choose("Застосовувати профіль вікна приборки", "Apply dashboard window profile", "Применять профиль окна приборки"),
                    "",
                    dashboardWidget.applyWindowProfile,
                    palette,
                    enabled = dashboardWidget.enabled
                ) {
                    onDashboardWidgetChange(dashboardWidget.copy(applyWindowProfile = it))
                }
            }
            if (dashboardWidget.enabled && !widgetOverlayPermission) {
                row("widget-overlay-permission") {
                    SettingRow(
                        language.choose("Показ поверх інших застосунків", "Display over other apps", "Показ поверх других приложений"),
                        language.choose("Потрібен для віджета на робочому столі", "Required to show the widget on the home screen", "Нужен для виджета на рабочем столе"),
                        palette
                    ) {
                        HudButton(
                            language.choose("Надати дозвіл", "Grant permission", "Разрешить"),
                            palette,
                            primary = true,
                            width = 190.dp,
                            onClick = onWidgetPermissionRequest
                        )
                    }
                }
            }
            row("widget-size") {
                WidgetNumberLine(
                    language.choose("Розмір", "Size", "Размер"),
                    "24–160 dp",
                    dashboardWidget.sizeDp,
                    DashboardWidgetState.SIZE_RANGE,
                    "dp",
                    palette,
                    dashboardWidget.enabled,
                    showTicks = false
                ) { value -> onDashboardWidgetChange(dashboardWidget.resize(value)) }
            }
            row("widget-opening-direction") {
                SettingRow(
                    language.choose("Напрямок розкриття віджету", "Widget opening direction", "Направление раскрытия виджета"),
                    "",
                    palette,
                    enabled = dashboardWidget.enabled
                ) {
                    HudDropdown(
                        selectedIndex = dashboardWidget.openingDirectionIndex,
                        options = when (language) {
                            Language.Ua -> listOf("Вгору", "Вправо", "Вниз", "Вліво")
                            Language.En -> listOf("Up", "Right", "Down", "Left")
                            Language.Ru -> listOf("Вверх", "Вправо", "Вниз", "Влево")
                        },
                        palette = palette,
                        width = 190.dp,
                        enabled = dashboardWidget.enabled,
                        onSelected = { index -> onDashboardWidgetChange(dashboardWidget.selectOpeningDirection(index)) }
                    )
                }
            }
            row("widget-corner-radius") {
                WidgetNumberLine(
                    language.choose("Заокруглення кутів", "Corner rounding", "Скругление углов"),
                    language.choose("Доступне тільки для квадратного віджета", "Available only for the square widget", "Доступно только для квадратного виджета"),
                    dashboardWidget.cornerRadiusDp,
                    dashboardWidget.cornerRadiusRange,
                    "dp",
                    palette,
                    dashboardWidget.enabled && dashboardWidget.shape == DashboardWidgetShape.Square
                ) { value -> onDashboardWidgetChange(dashboardWidget.selectCornerRadius(value)) }
            }
            row("widget-transparency") {
                WidgetNumberLine(
                    language.choose("Прозорість", "Transparency", "Прозрачность"),
                    language.choose("0% — видимий, 100% — невидимий", "0% visible, 100% invisible", "0% — видимый, 100% — невидимый"),
                    dashboardWidget.transparency,
                    0..100,
                    "%",
                    palette,
                    dashboardWidget.enabled
                ) { value -> onDashboardWidgetChange(dashboardWidget.copy(transparency = value).normalized()) }
            }
            row("widget-color") {
                WidgetColorLine(language.choose("Колір", "Color", "Цвет"), dashboardWidget.fillArgb, palette, dashboardWidget.enabled) {
                    widgetColorTarget = false
                }
            }
            row("widget-border-size") {
                WidgetNumberLine(
                    language.choose("Розмір рамки", "Border width", "Размер рамки"),
                    language.choose("0 — прибрати рамку", "0 removes the border", "0 — убрать рамку"),
                    dashboardWidget.borderDp,
                    DashboardWidgetState.BORDER_RANGE,
                    "dp",
                    palette,
                    dashboardWidget.enabled
                ) { value -> onDashboardWidgetChange(dashboardWidget.copy(borderDp = value).normalized()) }
            }
            row("widget-border-color") {
                WidgetColorLine(language.choose("Колір рамки", "Border color", "Цвет рамки"), dashboardWidget.borderArgb, palette, dashboardWidget.enabled) {
                    widgetColorTarget = true
                }
            }
        }
        optionsSection(OptionsSectionKey.DashboardMove, language.choose("Налаштування перенесення на приборку", "Dashboard transfer settings", "Настройки переноса на приборку"), R.drawable.ic_options_open_in_new) {
            row("move-create-profile") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HudButton(
                        language.choose("+ Створити профіль", "+ Create profile", "+ Создать профиль"),
                        palette,
                        primary = true,
                        width = 210.dp
                    ) { transferDraft = SteeringTransferDraft() }
                }
            }
            snapshot.steeringTransferProfiles.forEach { profile ->
                row("move-profile-${profile.id}") {
                    TransferProfileRow(
                        summary = profileSummary(profile),
                        language = language,
                        palette = palette,
                        onEdit = {
                            transferDraft = SteeringTransferDraft(
                                profile.id, profile.keyCode, profile.pressMode,
                                profile.packageName, profile.windowProfile
                            )
                        },
                        onDelete = { transferDeleteTarget = profile }
                    )
                }
            }
        }
    }
    SidebarOptionsSurface(
        title = copy.main,
        hint = copy.mainHint,
        categoriesLabel = language.choose("Категорії", "Categories", "Категории"),
        sections = sections,
        palette = palette,
        selectedKey = selectedSectionKey,
        onSelectedKeyChange = onSelectedSectionKeyChange,
        categoryScrollState = categoryScrollState,
        sectionScrollStates = sectionScrollStates
    )
    if (LocalGuideFocus.current != null) return
    widgetColorTarget?.let { border ->
        WidgetColorPicker(
            initialArgb = if (border) dashboardWidget.borderArgb else dashboardWidget.fillArgb,
            title = if (border) {
                language.choose("Колір рамки", "Border color", "Цвет рамки")
            } else {
                language.choose("Колір віджета", "Widget color", "Цвет виджета")
            },
            copy = copy,
            palette = palette,
            onDismiss = { widgetColorTarget = null },
            onSelect = { color ->
                onDashboardWidgetChange(
                    if (border) dashboardWidget.copy(borderArgb = color).normalized()
                    else dashboardWidget.copy(fillArgb = color).normalized()
                )
                widgetColorTarget = null
            }
        )
    }
    hudColorTarget?.let { slot ->
        WidgetColorPicker(
            initialArgb = hudPresentation.color(slot),
            title = localizedColorTitle(slot, language),
            copy = copy,
            palette = palette,
            onDismiss = { hudColorTarget = null },
            onSelect = { color ->
                runAction {
                    when (slot) {
                        HudTextColorSlot.Arrival -> activity.composeSetEtaArrivalColor(color)
                        HudTextColorSlot.Duration -> activity.composeSetEtaDurationColor(color)
                        HudTextColorSlot.Remaining -> activity.composeSetEtaRemainingDistanceColor(color)
                        HudTextColorSlot.Warning -> activity.composeSetWazeWarningDistanceColor(color)
                    }
                }
                hudColorTarget = null
            }
        )
    }
    transferDraft?.let { draft ->
        TransferProfileEditorDialog(
            draft = draft,
            apps = snapshot.steeringTransferApps,
            pressModes = steeringPressModes,
            windowProfiles = steeringWindowProfiles,
            conflictSummary = transferConflict?.let(::profileSummary),
            language = language,
            palette = palette,
            onDraftChange = { transferDraft = it },
            onSelectButton = {
                if (activity.composeBeginSteeringButtonLearning()) {
                    steeringCaptureLearningRevision = NavAccessibilityService.keyLearningRevision()
                    showSteeringButtonCapture = true
                }
            },
            onDismiss = {
                activity.composeCancelSteeringButtonLearning()
                showSteeringButtonCapture = false
                transferDraft = null
            },
            onSave = {
                if (activity.composeSaveSteeringTransferProfile(
                        draft.id ?: "", draft.keyCode, draft.pressMode,
                        draft.packageName, draft.windowProfile)) {
                    transferDraft = null
                }
            },
            onDelete = draft.id?.let {
                { transferDeleteTarget = snapshot.steeringTransferProfiles.firstOrNull { profile -> profile.id == it } }
            }
        )
    }
    if (showSteeringButtonCapture) {
        SteeringButtonCaptureDialog(
            language = language,
            palette = palette,
            onDismiss = { showSteeringButtonCapture = false }
        )
    }
    transferDeleteTarget?.let { profile ->
        TransferProfileDeleteConfirmDialog(
            summary = profileSummary(profile),
            language = language,
            palette = palette,
            onNo = { transferDeleteTarget = null },
            onYes = {
                activity.composeDeleteSteeringTransferProfile(profile.id)
                if (transferDraft?.id == profile.id) transferDraft = null
                transferDeleteTarget = null
            }
        )
    }
    hudHelpRequest?.let { request ->
        HudHelpOverlay(request, copy.language, palette) { hudHelpRequest = null }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WidgetNumberLine(
    title: String,
    hint: String,
    value: Int,
    range: IntRange,
    unit: String,
    palette: Palette,
    enabled: Boolean,
    showTicks: Boolean = true,
    onChange: (Int) -> Unit
) {
    val safeValue = value.coerceIn(range)
    val sliderInteraction = remember { MutableInteractionSource() }
    val defaultSliderColors = SliderDefaults.colors(
        thumbColor = if (palette.dark) Color(0xFFD9ECFF) else Color.White,
        activeTrackColor = palette.accent,
        inactiveTrackColor = palette.disabled,
        disabledThumbColor = palette.muted.copy(alpha = 0.72f),
        disabledActiveTrackColor = palette.borderStrong,
        disabledInactiveTrackColor = palette.disabled.copy(alpha = 0.72f),
        activeTickColor = palette.accent,
        inactiveTickColor = palette.disabled,
        disabledActiveTickColor = palette.borderStrong,
        disabledInactiveTickColor = palette.disabled.copy(alpha = 0.72f)
    )
    val sliderColors = if (showTicks) defaultSliderColors else defaultSliderColors.copy(
        activeTickColor = Color.Transparent,
        inactiveTickColor = Color.Transparent,
        disabledActiveTickColor = Color.Transparent,
        disabledInactiveTickColor = Color.Transparent
    )
    Column {
        ActionRow(title, hint, palette, enabled = enabled) {
            Row(Modifier.width(190.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                HudIntegerStepper(
                    value = safeValue,
                    palette = palette,
                    enabled = enabled,
                    minValue = range.first,
                    maxValue = range.last,
                    fallbackValue = safeValue,
                    onValueChange = onChange
                )
                Text(unit, color = palette.muted, fontSize = 13.sp, modifier = Modifier.width(30.dp), textAlign = TextAlign.End)
            }
        }
        Slider(
            value = safeValue.toFloat(),
            onValueChange = { onChange(it.roundToInt().coerceIn(range)) },
            enabled = enabled,
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
            colors = sliderColors,
            interactionSource = sliderInteraction,
            thumb = {
                SliderDefaults.Thumb(
                    interactionSource = sliderInteraction,
                    colors = sliderColors,
                    enabled = enabled,
                    thumbSize = DpSize(4.dp, 28.dp)
                )
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(48.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MapNumberLine(
    title: String,
    hint: String,
    value: Float,
    range: IntRange,
    unit: String,
    palette: Palette,
    enabled: Boolean,
    showTicks: Boolean = true,
    onChange: (Float) -> Unit
) {
    val safeValue = value.coerceIn(range.first.toFloat(), range.last.toFloat())
    val sliderInteraction = remember { MutableInteractionSource() }
    val defaultSliderColors = SliderDefaults.colors(
        thumbColor = if (palette.dark) Color(0xFFD9ECFF) else Color.White,
        activeTrackColor = palette.accent,
        inactiveTrackColor = palette.disabled,
        disabledThumbColor = palette.muted.copy(alpha = 0.72f),
        disabledActiveTrackColor = palette.borderStrong,
        disabledInactiveTrackColor = palette.disabled.copy(alpha = 0.72f),
        activeTickColor = palette.accent,
        inactiveTickColor = palette.disabled,
        disabledActiveTickColor = palette.borderStrong,
        disabledInactiveTickColor = palette.disabled.copy(alpha = 0.72f)
    )
    val sliderColors = if (showTicks) defaultSliderColors else defaultSliderColors.copy(
        activeTickColor = Color.Transparent,
        inactiveTickColor = Color.Transparent,
        disabledActiveTickColor = Color.Transparent,
        disabledInactiveTickColor = Color.Transparent
    )
    Column {
        ActionRow(title, hint, palette, enabled = enabled) {
            Row(Modifier.width(290.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                HudMapNumberStepper(
                    value = safeValue,
                    palette = palette,
                    enabled = enabled,
                    minValue = range.first,
                    maxValue = range.last,
                    fallbackValue = safeValue,
                    onValueChange = onChange
                )
                Text(unit, color = palette.muted, fontSize = 13.sp, modifier = Modifier.width(30.dp), textAlign = TextAlign.End)
            }
        }
        Slider(
            value = safeValue.toFloat(),
            onValueChange = { onChange((it * 10f).roundToInt() / 10f) },
            enabled = enabled,
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = 0,
            colors = sliderColors,
            interactionSource = sliderInteraction,
            track = { measuredState ->
                SliderDefaults.Track(
                    sliderState = measuredState,
                    colors = sliderColors,
                    enabled = enabled,
                    modifier = Modifier.drawWithContent {
                        drawContent()
                        // Decorative integer ticks do not quantize the fractional value.
                        if (showTicks) {
                            val radius = size.height / 2f
                            val span = range.last - range.first
                            val thumb = radius + (size.width - 2 * radius) *
                                (safeValue - range.first) / span
                            for (tick in 0..span) {
                                val x = radius + (size.width - 2 * radius) * tick / span
                                if (kotlin.math.abs(x - thumb) > 8.dp.toPx()) {
                                    drawCircle(palette.muted.copy(alpha = if (enabled) 0.8f else 0.4f),
                                        1.dp.toPx(), Offset(x, size.height / 2f))
                                }
                            }
                        }
                    }
                )
            },
            thumb = {
                SliderDefaults.Thumb(
                    interactionSource = sliderInteraction,
                    colors = sliderColors,
                    enabled = enabled,
                    thumbSize = DpSize(4.dp, 28.dp)
                )
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(48.dp)
        )
    }
}

private fun mapNumberText(value: Float): String =
    java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString()

@Composable
private fun HudMapNumberStepper(
    value: Float, palette: Palette, enabled: Boolean, minValue: Int, maxValue: Int,
    fallbackValue: Float, onValueChange: (Float) -> Unit
) {
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var editing by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf(mapNumberText(value)) }
    LaunchedEffect(value, editing) {
        val typed = text.replace(',', '.').toFloatOrNull()?.let { (it * 10f).roundToInt() / 10f }
        if (!editing || typed != value) text = mapNumberText(value)
    }
    fun commit() {
        val number = text.replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }
        val bounded = (number ?: fallbackValue).coerceIn(minValue.toFloat(), maxValue.toFloat())
        val rounded = (bounded * 10f).roundToInt() / 10f
        text = mapNumberText(rounded)
        onValueChange(rounded)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        HudButton("--", palette, width = 48.dp, enabled = enabled && value > minValue) {
            onValueChange((((value * 10f).roundToInt() - 10) / 10f).coerceAtLeast(minValue.toFloat()))
        }
        HudButton("−", palette, width = 38.dp, enabled = enabled && value > minValue) {
            onValueChange(((value * 10f).roundToInt() - 1) / 10f)
        }
        BasicTextField(
            value = text,
            onValueChange = { candidate ->
                if (candidate.length <= 9 && candidate.matches(Regex("[+-]?[0-9]*([.,][0-9]?)?"))) {
                    text = candidate
                    candidate.replace(',', '.').toFloatOrNull()?.takeIf {
                        it.isFinite() && it >= minValue && it <= maxValue
                    }?.let { onValueChange((it * 10f).roundToInt() / 10f) }
                }
            },
            enabled = enabled, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = {
                commit()
                editing = false
                focusManager.clearFocus()
                keyboard?.hide()
            }),
            textStyle = TextStyle(color = if (enabled) palette.text else palette.muted,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
            modifier = Modifier.width(70.dp).onFocusChanged {
                if (editing && !it.isFocused) commit()
                editing = it.isFocused
            },
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(7.dp))
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                    .background(if (enabled) palette.field else palette.panelAlt),
                    contentAlignment = Alignment.Center) { field() }
            }
        )
        HudButton("+", palette, width = 38.dp, enabled = enabled && value < maxValue) {
            onValueChange(((value * 10f).roundToInt() + 1) / 10f)
        }
        HudButton("++", palette, width = 48.dp, enabled = enabled && value < maxValue) {
            onValueChange((((value * 10f).roundToInt() + 10) / 10f).coerceAtMost(maxValue.toFloat()))
        }
    }
}

@Composable
private fun WidgetColorLine(
    title: String,
    argb: Int,
    palette: Palette,
    enabled: Boolean,
    onHelp: (() -> Unit)? = null,
    rowFill: Color = Color.Transparent,
    verticalPadding: Dp = 12.dp,
    onPick: () -> Unit
) {
    ActionRow(title, "", palette, verticalPadding = verticalPadding, enabled = enabled, onHelp = onHelp, rowFill = rowFill) {
        Row(Modifier.width(106.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.width(52.dp).height(44.dp).clip(RoundedCornerShape(7.dp))
                    .background(palette.field).border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp)),
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.size(28.dp).background(Color(argb), RoundedCornerShape(4.dp)).border(1.dp, palette.borderStrong, RoundedCornerShape(4.dp)))
            }
            HudIconButton(R.drawable.ic_palette, title, palette, palette.accent, enabled = enabled, modifier = Modifier.size(44.dp), onClick = onPick)
        }
    }
}

@Composable
private fun UpdateHintSettingsDialog(
    copy: Copy,
    palette: Palette,
    appearance: UpdateHintAppearance,
    onAppearanceChange: (UpdateHintAppearance) -> Unit,
    onClose: () -> Unit
) {
    val language = copy.language
    var choosingColor by remember { mutableStateOf(false) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(18.dp), contentAlignment = Alignment.Center) {
            Column(
                Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)).background(palette.surface)
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp)).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    language.choose(
                        "Налаштування віджету-підказки",
                        "Update hint widget settings",
                        "Настройки виджета-подсказки"
                    ),
                    color = palette.text,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Column(Modifier.weight(0.4f).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        WidgetNumberLine(
                            language.choose("Прозорість", "Transparency", "Прозрачность"),
                            language.choose(
                                "0% — видимий, 100% — невидимий",
                                "0% visible, 100% invisible",
                                "0% — видимый, 100% — невидимый"
                            ),
                            appearance.transparencyPercent,
                            UpdateHintAppearance.TRANSPARENCY_RANGE,
                            "%", palette, true, showTicks = false
                        ) { onAppearanceChange(appearance.copy(transparencyPercent = it)) }
                        WidgetNumberLine(
                            language.choose("Заокруглення країв", "Corner rounding", "Скругление краёв"),
                            "", appearance.cornerRadiusDp, UpdateHintAppearance.CORNER_RANGE,
                            "dp", palette, true
                        ) { onAppearanceChange(appearance.copy(cornerRadiusDp = it)) }
                        WidgetNumberLine(
                            language.choose("Ширина рамки", "Border width", "Ширина рамки"),
                            language.choose("0 — прибрати рамку", "0 removes the border", "0 — убрать рамку"),
                            appearance.borderWidthDp, UpdateHintAppearance.BORDER_RANGE,
                            "dp", palette, true
                        ) { onAppearanceChange(appearance.copy(borderWidthDp = it)) }
                        WidgetColorLine(
                            language.choose("Колір рамки", "Border color", "Цвет рамки"),
                            appearance.borderArgb, palette, true
                        ) { choosingColor = true }
                        WidgetNumberLine(
                            language.choose("Розмір віджету", "Widget size", "Размер виджета"),
                            "", appearance.sizePercent, UpdateHintAppearance.SIZE_RANGE,
                            "%", palette, true, showTicks = false
                        ) { onAppearanceChange(appearance.copy(sizePercent = it)) }
                    }
                    Column(Modifier.weight(0.6f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            language.choose("Передпоказ · 1:1", "Preview · 1:1", "Предпросмотр · 1:1"),
                            color = palette.text,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        UpdateHintSettingsSample(language, palette, appearance, Modifier.weight(1f).fillMaxWidth())
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    HudButton(
                        language.choose("Закрити", "Close", "Закрыть"),
                        palette,
                        width = 160.dp,
                        onClick = onClose
                    )
                }
            }
        }
    }
    if (choosingColor) {
        WidgetColorPicker(
            appearance.borderArgb,
            language.choose("Колір рамки", "Border color", "Цвет рамки"),
            copy,
            palette,
            onDismiss = { choosingColor = false },
            onSelect = {
                onAppearanceChange(appearance.copy(borderArgb = it))
                choosingColor = false
            }
        )
    }
}

@Composable
private fun UpdateHintSettingsSample(
    language: Language,
    palette: Palette,
    appearance: UpdateHintAppearance,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val width = with(LocalDensity.current) {
        UpdateHintCardView.preferredWidthPx(context, appearance).toDp()
    }
    Box(
        modifier.clip(RoundedCornerShape(8.dp)).background(palette.background)
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
    ) {
        Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).verticalScroll(rememberScrollState())) {
            AndroidView(
                factory = { UpdateHintCardView(it) },
                update = { card ->
                    card.bind(BuildConfig.VERSION_NAME, language.code, palette.dark, appearance)
                    card.alpha = appearance.alpha
                },
                modifier = Modifier.padding(18.dp).width(width)
            )
        }
    }
}

@Composable
private fun WidgetColorPicker(
    initialArgb: Int,
    title: String,
    copy: Copy,
    palette: Palette,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit
) {
    val language = copy.language
    var draft by remember(initialArgb) { mutableIntStateOf(initialArgb or 0xFF000000.toInt()) }
    var hexDraft by remember(initialArgb) { mutableStateOf(String.format(Locale.ROOT, "%06X", initialArgb and 0xFFFFFF)) }
    fun updateDraftColor(value: Int) {
        draft = value or 0xFF000000.toInt()
        hexDraft = String.format(Locale.ROOT, "%06X", draft and 0xFFFFFF)
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.width(560.dp).heightIn(max = 600.dp).clip(RoundedCornerShape(8.dp))
                .background(palette.surface).border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(48.dp).background(Color(draft), RoundedCornerShape(7.dp)).border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp)))
                BasicTextField(
                    value = hexDraft,
                    onValueChange = { raw ->
                        val cleaned = sanitizeWidgetHex(raw)
                        hexDraft = cleaned
                        parseWidgetHexArgb(cleaned)?.let { draft = it }
                    },
                    singleLine = true,
                    textStyle = TextStyle(color = palette.text, fontSize = 16.sp, fontFamily = FontFamily.Monospace),
                    modifier = Modifier.width(112.dp).height(44.dp).clip(RoundedCornerShape(7.dp))
                        .background(palette.field).border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                        .onFocusChanged {
                            if (!it.isFocused && hexDraft.length != 6) {
                                hexDraft = String.format(Locale.ROOT, "%06X", draft and 0xFFFFFF)
                            }
                        }
                        .padding(horizontal = 10.dp),
                    decorationBox = { field ->
                        Row(Modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
                            Text("#", color = palette.muted, fontSize = 16.sp, fontFamily = FontFamily.Monospace)
                            field()
                        }
                    }
                )
                Spacer(Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                listOf(palette.accent, palette.green, palette.yellow, palette.red, Color.Gray, Color.White, Color.Black).forEach { color ->
                    val press = rememberPressFeedback(true)
                    Box(
                        Modifier.size(36.dp).then(press.modifier).clip(RoundedCornerShape(6.dp)).background(color)
                            .border(if (draft == color.toArgb()) 3.dp else 1.dp, palette.borderStrong, RoundedCornerShape(6.dp))
                            .semantics { contentDescription = String.format(Locale.ROOT, "#%06X", color.toArgb() and 0xFFFFFF) }
                            .clickable(interactionSource = press.interactionSource, indication = null) { updateDraftColor(color.toArgb()) }
                    )
                }
            }
            listOf(16 to "R", 8 to "G", 0 to "B").forEach { (shift, label) ->
                WidgetNumberLine(label, "", (draft ushr shift) and 0xFF, 0..255, "", palette, true) { value ->
                    updateDraftColor((draft and (0xFF shl shift).inv()) or (value shl shift))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HudButton(language.choose("Обрати", "Select", "Выбрать"), palette, primary = true, width = 0.dp, modifier = Modifier.weight(1f)) { onSelect(draft) }
                HudButton(language.choose("Скасувати", "Cancel", "Отмена"), palette, primary = false, width = 0.dp, modifier = Modifier.weight(1f), onClick = onDismiss)
            }
        }
    }
}

private fun sanitizeWidgetHex(raw: String): String = raw.removePrefix("#")
    .filter { it.isDigit() || it.uppercaseChar() in 'A'..'F' }
    .take(6)
    .uppercase()

private fun parseWidgetHexArgb(raw: String): Int? = sanitizeWidgetHex(raw)
    .takeIf { it.length == 6 }
    ?.toIntOrNull(16)
    ?.or(0xFF000000.toInt())

@Composable
private fun DashboardWidgetGraphic(
    state: DashboardWidgetState,
    modifier: Modifier = Modifier,
    size: Dp = state.sizeDp.dp,
    content: @Composable BoxScope.() -> Unit = {}
) {
    val shape = if (state.shape == DashboardWidgetShape.Circle) CircleShape else {
        RoundedCornerShape(state.cornerRadiusDp.coerceIn(state.cornerRadiusRange).dp)
    }
    Box(
        modifier.size(size).graphicsLayer { alpha = state.alpha }
            .background(Color(state.fillArgb), shape)
            .then(if (state.borderDp == 0) Modifier else Modifier.border(state.borderDp.dp, Color(state.borderArgb), shape)),
        contentAlignment = Alignment.Center,
        content = content
    )
}

@Composable
private fun DashboardWidgetSample(state: DashboardWidgetState, language: Language, palette: Palette) {
    Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(language.choose("Вигляд віджета", "Widget preview", "Виджет"), color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Box(
            Modifier.fillMaxWidth().height(196.dp).clip(RoundedCornerShape(8.dp))
                .background(palette.field).border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (state.enabled) DashboardWidgetGraphic(state) {
                val foreground = if (Color(state.fillArgb).luminance() > 0.5f) Color.Black else Color.White
                Icon(
                    painterResource(R.drawable.ic_widget_toggle),
                    contentDescription = null,
                    modifier = Modifier.size(state.sizeDp.dp),
                    tint = foreground
                )
            }
            else Text(language.choose("Вимкнено", "Off", "Выкл."), color = palette.muted, fontSize = 14.sp)
        }
        Text(
            language.choose("Натисніть віджет, щоб розкрити режими\nПеретягніть у зручне місце\nЗатисніть, щоб приховати до наступного відкриття застосунку",
                "Tap the widget to expand the modes\nDrag to a convenient position\nLong-press to hide until the app is opened again",
                "Нажмите на виджет, чтобы открыть режимы\nПеретащите его в удобное место\nУдерживайте, чтобы скрыть до следующего открытия приложения"),
            color = palette.muted, fontSize = 13.sp
        )
        if (state.hidden && state.enabled) Text(
            language.choose("Віджет приховано — відкрийте BYD HUD, щоб повернути",
                "Widget hidden — open BYD HUD to restore", "Виджет скрыт — откройте BYD HUD, чтобы вернуть"),
            color = palette.yellow,
            fontSize = 13.sp
        )
    }
}

private class DashboardWidgetPointerGesture {
    var down = Offset.Zero
    var previous = Offset.Zero
    var dragging = false
    var longPressTriggered = false
    var longPressJob: Job? = null

    fun reset() {
        longPressJob?.cancel()
        longPressJob = null
        dragging = false
        longPressTriggered = false
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun DashboardWidgetAnchorContent(
    state: DashboardWidgetState,
    windowSizeDp: Offset,
    language: Language,
    onChange: (DashboardWidgetState) -> Unit,
    onHide: () -> Unit,
    onPositionSettled: () -> Unit,
    onInteraction: () -> Unit
) {
    val latestState by rememberUpdatedState(state)
    val latestOnChange by rememberUpdatedState(onChange)
    val latestOnHide by rememberUpdatedState(onHide)
    val latestOnPositionSettled by rememberUpdatedState(onPositionSettled)
    val latestOnInteraction by rememberUpdatedState(onInteraction)
    val density = androidx.compose.ui.platform.LocalDensity.current
    val viewConfiguration = LocalViewConfiguration.current
    val gestureScope = rememberCoroutineScope()
    val gesture = remember { DashboardWidgetPointerGesture() }
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, label = "widget-press")
    val latestWindow by rememberUpdatedState(windowSizeDp)
    val graphicSize = state.sizeDp.dp
    val foreground = if (Color(state.fillArgb).luminance() > 0.5f) Color.Black else Color.White
    val anchorInteraction = Modifier
        .semantics {
            role = Role.Button
            contentDescription = language.choose("Плаваючий віджет приборки", "Floating dashboard widget", "Плавающий виджет приборки")
            onClick(if (state.expanded) language.choose("Згорнути", "Collapse", "Свернуть") else language.choose("Розкрити", "Expand", "Развернуть")) {
                latestOnInteraction()
                val next = latestState.toggleExpanded()
                latestOnChange(next)
                latestOnPositionSettled()
                true
            }
            onLongClick(language.choose("Приховати до відкриття застосунку", "Hide until the app opens", "Скрыть до открытия приложения")) { latestOnHide(); true }
        }
        .pointerInteropFilter { event ->
            fun dragBy(delta: Offset) {
                val current = latestState
                val cell = minOf(current.sizeDp.toFloat(), latestWindow.x, latestWindow.y)
                latestOnChange(current.dragBy(
                    delta.x / density.density,
                    delta.y / density.density,
                    latestWindow.x - cell,
                    latestWindow.y - cell
                ).normalized())
            }
            val raw = Offset(event.rawX, event.rawY)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gesture.reset()
                    latestOnInteraction()
                    gesture.down = raw
                    gesture.previous = raw
                    pressed = true
                    gesture.longPressJob = gestureScope.launch {
                        delay(1_000L)
                        if (!gesture.dragging && !gesture.longPressTriggered) {
                            gesture.longPressTriggered = true
                            pressed = false
                            latestOnHide()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gesture.longPressTriggered
                        && !gesture.dragging
                        && (raw - gesture.down).getDistance() > viewConfiguration.touchSlop
                    ) {
                        gesture.dragging = true
                        gesture.longPressJob?.cancel()
                        gesture.longPressJob = null
                        pressed = false
                    }
                    if (gesture.dragging) {
                        latestOnInteraction()
                        dragBy(raw - gesture.previous)
                        gesture.previous = raw
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    gesture.longPressJob?.cancel()
                    pressed = false
                    val moved = (raw - gesture.down).getDistance() > viewConfiguration.touchSlop
                    if (!gesture.longPressTriggered && (gesture.dragging || moved)) {
                        if (!gesture.dragging) dragBy(raw - gesture.previous)
                        latestOnPositionSettled()
                    } else if (!gesture.longPressTriggered) {
                        latestOnInteraction()
                        val next = latestState.toggleExpanded()
                        latestOnChange(next)
                        latestOnPositionSettled()
                    }
                    gesture.reset()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    gesture.longPressJob?.cancel()
                    pressed = false
                    if (gesture.dragging) latestOnPositionSettled()
                    gesture.reset()
                    true
                }
                else -> true
            }
        }
    Box(
        Modifier.size(graphicSize).then(anchorInteraction),
        contentAlignment = Alignment.Center
    ) {
        DashboardWidgetGraphic(
            state,
            Modifier.graphicsLayer { scaleX = scale; scaleY = scale },
            size = graphicSize
        ) {
            if (state.expanded) {
                WidgetCloseIcon(graphicSize * 0.45f, foreground)
            } else {
                Icon(
                    painterResource(R.drawable.ic_widget_toggle),
                    contentDescription = null,
                    modifier = Modifier.size(graphicSize),
                    tint = foreground
                )
            }
        }
    }
}

@Composable
internal fun DashboardWidgetMenuContent(
    state: DashboardWidgetState,
    layout: DashboardWidgetMenuLayout,
    busy: Boolean,
    onMode: (DashboardWidgetMode) -> Unit,
    onInteraction: () -> Unit
) {
    val latestOnMode by rememberUpdatedState(onMode)
    val latestOnInteraction by rememberUpdatedState(onInteraction)
    val graphicSize = layout.cellSize.dp
    val foreground = if (Color(state.fillArgb).luminance() > 0.5f) Color.Black else Color.White
    val fields: @Composable () -> Unit = {
        state.fields(layout.expandForward).filterNotNull().forEach { mode ->
            key(mode) {
                val interaction = remember { MutableInteractionSource() }
                val modePressed by interaction.collectIsPressedAsState()
                Box(
                    Modifier.size(graphicSize).clickable(
                        enabled = !busy,
                        interactionSource = interaction,
                        indication = null,
                        role = Role.Button
                    ) {
                            latestOnInteraction()
                            latestOnMode(mode)
                    },
                    contentAlignment = Alignment.Center
                ) {
                    DashboardWidgetGraphic(
                        state,
                        Modifier.graphicsLayer { scaleX = if (modePressed && !busy) 0.97f else 1f; scaleY = scaleX },
                        size = graphicSize
                    ) {
                        val resource = when (mode) {
                            DashboardWidgetMode.IpcOff -> R.drawable.ic_widget_ipc_off
                            DashboardWidgetMode.Tbt -> R.drawable.ic_widget_tbt
                            DashboardWidgetMode.Mini -> R.drawable.ic_widget_mini
                            DashboardWidgetMode.Full -> R.drawable.ic_widget_full
                        }
                        Icon(painterResource(resource), mode.label, Modifier.size(graphicSize * 0.8f), tint = foreground)
                    }
                }
            }
        }
    }
    Box(Modifier.size(layout.width.dp, layout.height.dp)) {
        if (state.orientation == DashboardWidgetOrientation.Vertical) {
            Column(verticalArrangement = Arrangement.spacedBy(DashboardWidgetState.GAP.dp)) { fields() }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(DashboardWidgetState.GAP.dp)) { fields() }
        }
    }
}

@Composable
private fun WidgetCloseIcon(size: Dp, tint: Color) {
    Canvas(Modifier.size(size)) {
        val inset = 2.dp.toPx()
        drawLine(tint, Offset(inset, inset), Offset(this.size.width - inset, this.size.height - inset), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        drawLine(tint, Offset(this.size.width - inset, inset), Offset(inset, this.size.height - inset), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
    }
}

@Composable
private fun AdbReminderOverlay(language: Language, palette: Palette, onConfirm: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            Modifier.width(560.dp).clip(RoundedCornerShape(8.dp)).background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(language.choose(
                "Необхідна повторна авторизація ADB",
                "ADB authorization required again",
                "Необходима повторная авторизация ADB"
            ), color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(buildAnnotatedString {
                append(language.choose(
                    "Доступ ADB втрачено.\nУ наступному системному вікні встановіть прапорець ",
                    "ADB access was lost.\nIn the next system dialog, select ",
                    "Доступ ADB потерян.\nВ следующем системном окне установите флажок "
                ))
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(language.choose("«Завжди\u00a0дозволяти»", "“Always\u00a0allow”", "«Всегда\u00a0разрешать»"))
                }
                append(language.choose(
                    " та підтвердьте авторизацію.",
                    " and confirm authorization.",
                    " и подтвердите авторизацию."
                ))
            }, color = palette.text, fontSize = 16.sp, lineHeight = 23.sp)
            HudButton(language.choose("ОК", "OK", "ОК"), palette, primary = true,
                width = 0.dp, modifier = Modifier.fillMaxWidth(), onClick = onConfirm)
        }
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun SetupReminderOverlay(
    copy: Copy,
    palette: Palette,
    onSupport: () -> Unit,
    onPrimary: () -> Unit,
    onDismiss: () -> Unit
) {
    // Copy's generated copy$default already reaches the JVM parameter limit.
    val supportTitle = copy.language.choose(
        "BYD HUD — безкоштовний проєкт із відкритим вихідним кодом.",
        "BYD HUD is a free, open-source project.",
        "BYD HUD — бесплатный проект с открытым исходным кодом.")
    val supportBody = copy.language.choose(
        "Ви можете добровільно підтримати його розробку та вдосконалення переказом на картку, через monobank або PayPal.",
        "You can voluntarily support its development and improvement by card transfer, monobank or PayPal.",
        "Вы можете добровольно поддержать его разработку и улучшение переводом на карту, через monobank или PayPal.")
    val supportAction = copy.language.choose(
        "💙 Підтримати проєкт", "💙 Support the project", "💙 Поддержать проект")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .heightIn(max = 530.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = copy.setupDialogTitle,
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                SetupInstructionBlock(
                    palette = palette,
                    text = copy.setupDialogInstruction
                )
                Text(copy.setupDialogText, color = palette.muted, fontSize = 14.sp, lineHeight = 19.sp)
                Box(Modifier.fillMaxWidth().height(1.dp).background(palette.border))
                Text(supportTitle, color = palette.text,
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold, lineHeight = 19.sp)
                Text(supportBody, color = palette.muted, fontSize = 14.sp, lineHeight = 19.sp)
                Text(supportAction, color = if (palette.dark) Color(0xFF2F86F6) else Color(0xFF1565C0),
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(4.dp))
                        .clickable(role = Role.Button, onClick = onSupport)
                        .padding(vertical = 12.dp))
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudButton(
                    text = copy.setupDialogPrimary,
                    palette = palette,
                    primary = true,
                    width = 138.dp,
                    onClick = onPrimary
                )
                HudButton(
                    text = copy.setupDialogDismiss,
                    palette = palette,
                    width = 138.dp,
                    onClick = onDismiss
                )
            }
        }
    }
}

@Composable
//updates shared state here so freshness and lifecycle checks use the same evidence.
private fun UpdateCheckOverlay(
    copy: Copy,
    palette: Palette,
    language: Language,
    state: UpdateCheckState,
    onUpdate: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit
) {
    val notesScroll = rememberScrollState()
    val updateEnabled = state is UpdateCheckState.Available || state is UpdateCheckState.Ready
    val downloading = state as? UpdateCheckState.Downloading
    val cancellingText = language.choose("Скасовується…", "Cancelling…", "Отменяется…")
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .height(430.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(copy.updateTitle, color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("${copy.updateCurrentVersion} v${BuildConfig.VERSION_NAME}", color = palette.muted, fontSize = 14.sp)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(notesScroll),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    //render update result inside fixed area so long GitHub notes scroll instead of resizing popup.
                    when (state) {
                        UpdateCheckState.Checking -> Text(
                            copy.updateChecking,
                            color = palette.text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        UpdateCheckState.Latest -> Text(
                            copy.updateLatest,
                            color = palette.text,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        is UpdateCheckState.Available -> AvailableUpdateNotes(
                            copy = copy,
                            palette = palette,
                            version = state.info.version,
                            historyComplete = state.info.historyComplete,
                            notes = AppUpdateManager.releaseNotesForLanguage(
                                state.info,
                                language.code
                            )
                        )
                        is UpdateCheckState.Ready -> {
                            if (state.installerError) {
                                Text(
                                    copy.updateInstallerError,
                                    color = palette.red,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            AvailableUpdateNotes(
                                copy = copy,
                                palette = palette,
                                version = state.info.version,
                                historyComplete = state.info.historyComplete,
                                notes = AppUpdateManager.releaseNotesForLanguage(
                                    state.info,
                                    language.code
                                )
                            )
                        }
                        is UpdateCheckState.Downloading -> {
                            Text(
                                when {
                                    state.cancellationFailed -> language.choose(
                                        "Не вдалося повністю скасувати оновлення. Натисніть «Скасувати» ще раз.",
                                        "Could not fully cancel the update. Press Cancel to retry.",
                                        "Не удалось полностью отменить обновление. Нажмите «Отменить» ещё раз.")
                                    state.cancelling -> cancellingText
                                    else -> copy.updateDownloading
                                },
                                color = if (state.cancellationFailed) palette.red else palette.text,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            AvailableUpdateNotes(
                                copy = copy,
                                palette = palette,
                                version = state.info.version,
                                historyComplete = state.info.historyComplete,
                                notes = AppUpdateManager.releaseNotesForLanguage(
                                    state.info,
                                    language.code
                                )
                            )
                        }
                        is UpdateCheckState.Error -> Text(
                            state.message,
                            color = palette.red,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
            if (state is UpdateCheckState.Downloading && !state.cancellationFailed) {
                UpdateProgressBar(progress = state.progress, palette = palette)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudButton(
                    when {
                        downloading?.cancelling == true -> cancellingText
                        downloading?.cancellable == true -> language.choose("Скасувати", "Cancel", "Отменить")
                        else -> copy.updateAction
                    },
                    palette,
                    primary = true,
                    enabled = updateEnabled || downloading?.cancellable == true,
                    width = 138.dp,
                    onClick = if (downloading?.cancellable == true) onCancel else onUpdate
                )
                HudButton(copy.updateClose, palette, width = 138.dp, onClick = onClose)
            }
        }
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun AvailableUpdateNotes(copy: Copy, palette: Palette, version: String, notes: String, historyComplete: Boolean) {
    Column {
        Text(
            "${copy.updateAvailableVersion} v$version",
            color = palette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(12.dp))
        if (!historyComplete) {
            Text(copy.updateHistoryIncomplete, color = palette.yellow, fontSize = 13.sp)
            Spacer(Modifier.height(12.dp))
        }
        MarkdownPatchNotesText(notes, palette)
    }
}

@Composable
//render release-note markdown locally so update UI stays dependency-free and predictable.
private fun MarkdownPatchNotesText(text: String, palette: Palette) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val lines = text
            .replace("\r\n", "\n")
            .lines()
            .map { it.trimEnd() }
            .dropWhile { it.isBlank() }
            .dropLastWhile { it.isBlank() }
        if (lines.isEmpty()) {
            Text("", color = palette.muted, fontSize = 13.sp)
        } else {
            lines.forEach { rawLine ->
                val line = rawLine.trim()
                when {
                    line.isBlank() -> Spacer(Modifier.height(6.dp))
                    line == "---" -> HorizontalDivider(color = palette.border)
                    line.startsWith("### ") -> MarkdownTextLine(
                        text = line.removePrefix("### ").trim(),
                        palette = palette,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    line.startsWith("## ") -> Text(
                        markdownInline(line.removePrefix("## ").trim(), palette),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.text
                    )
                    line.startsWith("# ") -> MarkdownTextLine(
                        text = line.removePrefix("# ").trim(),
                        palette = palette,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    line.startsWith("- ") || line.startsWith("* ") -> MarkdownBulletLine(
                        bullet = "•",
                        text = line.drop(2).trim(),
                        palette = palette
                    )
                    ORDERED_LIST_REGEX.containsMatchIn(line) -> {
                        val match = ORDERED_LIST_REGEX.find(line)
                        MarkdownBulletLine(
                            bullet = (match?.groupValues?.getOrNull(1) ?: "") + ".",
                            text = line.replaceFirst(ORDERED_LIST_REGEX, "").trim(),
                            palette = palette
                        )
                    }
                    else -> MarkdownTextLine(
                        text = line,
                        palette = palette,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Normal
                    )
                }
            }
        }
    }
}

private val ORDERED_LIST_REGEX = Regex("""^(\d+)\.\s+""")

@Composable
//render list rows with stable indentation so long release-note items wrap cleanly.
private fun MarkdownBulletLine(bullet: String, text: String, palette: Palette) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(bullet, color = palette.text, fontSize = 13.sp, lineHeight = 18.sp)
        Text(
            markdownInline(text, palette),
            color = palette.text,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
//render one markdown paragraph without supporting full GitHub-flavored markdown.
private fun MarkdownTextLine(
    text: String,
    palette: Palette,
    fontSize: TextUnit,
    fontWeight: FontWeight
) {
    Text(
        markdownInline(text, palette),
        color = palette.text,
        fontSize = fontSize,
        fontWeight = fontWeight,
        lineHeight = 18.sp
    )
}

//parse only the inline subset used by BYD HUD release notes: bold and code.
private fun markdownInline(text: String, palette: Palette): AnnotatedString = buildAnnotatedString {
    var index = 0
    while (index < text.length) {
        val bold = text.indexOf("**", index)
        val code = text.indexOf("`", index)
        val next = listOf(bold, code).filter { it >= 0 }.minOrNull() ?: -1
        if (next < 0) {
            append(text.substring(index))
            break
        }
        if (next > index) {
            append(text.substring(index, next))
        }
        if (next == bold) {
            val end = text.indexOf("**", next + 2)
            if (end < 0) {
                append(text.substring(next))
                break
            }
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                append(text.substring(next + 2, end))
            }
            index = end + 2
        } else {
            val end = text.indexOf("`", next + 1)
            if (end < 0) {
                append(text.substring(next))
                break
            }
            withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Monospace,
                    background = palette.disabled,
                    color = palette.text
                )
            ) {
                append(text.substring(next + 1, end))
            }
            index = end + 1
        }
    }
}

@Composable
//updates shared state here so freshness and lifecycle checks use the same evidence.
private fun UpdateProgressBar(progress: String, palette: Palette) {
    val percent = progress.removeSuffix("%").toFloatOrNull()?.coerceIn(0f, 100f) ?: 0f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(palette.disabled)
            .border(1.dp, palette.border, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth((percent / 100f).coerceIn(0.02f, 1f))
                .fillMaxHeight()
                .align(Alignment.CenterStart)
                .background(palette.accent)
        )
        Text(
            "${percent.toInt()}%",
            color = palette.text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun StorageShareDestinationOverlay(
    copy: Copy,
    shareCopy: ShareCopy,
    palette: Palette,
    dayCount: Int,
    fileCount: Int,
    sourceBytes: Long,
    onSentry: () -> Unit,
    sentryButtonText: String,
    sentryButtonEnabled: Boolean,
    onAnotherApp: () -> Unit,
    onSaveAs: () -> Unit,
    onCancel: () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(minOf(880.dp, (maxWidth - 72.dp).coerceAtLeast(0.dp)))
                .heightIn(max = (maxHeight - 72.dp).coerceAtLeast(0.dp))
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                shareCopy.shareLogsTitle,
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    String.format(
                        Locale.US,
                        shareCopy.shareLogsSelection,
                        dayCount,
                        fileCount,
                        formatBytes(sourceBytes, copy)
                    ),
                    color = palette.text,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    shareCopy.shareLogsArchiveHint,
                    color = palette.text,
                    fontSize = 14.sp,
                    lineHeight = 19.sp
                )
                Text(
                    shareCopy.shareLogsSensitiveWarning,
                    color = palette.yellow,
                    fontSize = 14.sp,
                    lineHeight = 19.sp
                )
                Text(
                    shareCopy.shareLogsSentryNotice,
                    color = palette.text,
                    fontSize = 14.sp,
                    lineHeight = 19.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
            ) {
                HudButton(
                    sentryButtonText,
                    palette,
                    primary = true,
                    enabled = sentryButtonEnabled,
                    width = 210.dp,
                    onClick = onSentry
                )
                ShareIconLabelButton(
                    shareCopy.shareToAnotherApp,
                    palette,
                    enabled = true,
                    width = 190.dp,
                    onClick = onAnotherApp
                )
                HudButton(
                    copy.language.choose("Зберегти як…", "Save as…", "Сохранить как…"),
                    palette,
                    mainBackground = true,
                    width = 190.dp,
                    onClick = onSaveAs
                )
                HudButton(shareCopy.cancel, palette, width = 138.dp, onClick = onCancel)
            }
        }
    }
}

@Composable
private fun SentryCommentDialog(
    copy: ShareCopy,
    palette: Palette,
    comment: String,
    onCommentChange: (String) -> Unit,
    onDismiss: () -> Unit,
    okEnabled: Boolean,
    onOk: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Column(
            modifier = Modifier
                .width(560.dp)
                .heightIn(max = 400.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                copy.commentTitle,
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            BasicTextField(
                value = comment,
                onValueChange = onCommentChange,
                minLines = 3,
                maxLines = 5,
                textStyle = TextStyle(color = palette.text, fontSize = 16.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 110.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(palette.field)
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                    .padding(10.dp)
                    .semantics { contentDescription = copy.commentTitle },
                decorationBox = { field ->
                    Box {
                        if (comment.isEmpty()) {
                            Text(copy.commentPlaceholder, color = palette.muted, fontSize = 16.sp)
                        }
                        field()
                    }
                }
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HudButton(
                    copy.commentOk,
                    palette,
                    primary = true,
                    enabled = okEnabled,
                    width = 138.dp,
                    onClick = onOk
                )
            }
        }
    }
}

@Composable
private fun SentryArchiveLimitDialog(
    language: Language,
    palette: Palette,
    archiveBytes: Long,
    onCancel: () -> Unit,
    onAnotherApp: () -> Unit
) {
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)
    ) {
        Column(
            Modifier.width(560.dp).clip(RoundedCornerShape(8.dp)).background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp)).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(language.choose(
                "Перевищено розмір архіву для надсилання через Sentry",
                "Archive size limit for sending via Sentry exceeded",
                "Превышен размер архива для отправки через Sentry"
            ), color = palette.red, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(language.choose(
                "ZIP: ${archiveBytes / 1_000_000} МБ. Для Sentry — менше 39 МБ.",
                "ZIP: ${archiveBytes / 1_000_000} MB. Sentry requires less than 39 MB.",
                "ZIP: ${archiveBytes / 1_000_000} МБ. Для Sentry — менее 39 МБ."
            ), color = palette.text, fontSize = 16.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                HudButton(language.choose("Інший застосунок", "Another app", "Другое приложение"), palette,
                    primary = true, width = 220.dp, onClick = onAnotherApp)
                HudButton(language.choose("Скасувати", "Cancel", "Отмена"), palette,
                    width = 140.dp, onClick = onCancel)
            }
        }
    }
}

@Composable
private fun OperationProgressStack(
    copy: Copy,
    shareCopy: ShareCopy,
    palette: Palette,
    patchOperations: List<MainActivity.ComposePatchOperation>,
    storageLogShares: List<StorageLogShareSnapshot>,
    configurationExport: ConfigurationExportSnapshot?,
    onCancelShare: (String) -> Unit,
    onCloseShare: (String) -> Unit,
    onCancelConfiguration: () -> Unit,
    onCloseConfiguration: () -> Unit,
    onShareConfiguration: () -> Unit,
    onSaveConfiguration: (String) -> Unit,
    onCancelPatch: (String) -> Unit,
    onDismissPatch: (String) -> Unit
) {
    var detailsKey by remember { mutableStateOf("") }
    val language = copy.language
    val visibleStorageShares = storageLogShares.filterNot { it.dismissed }
    val visibleConfigurationExport = configurationExport?.takeUnless { it.dismissed }
    val cards = buildList {
        visibleStorageShares.forEach { state ->
            val busy = storageLogShareBusy(state.phase)
            val sending = state.phase == StorageLogSharePhase.UPLOADING
            val terminal = !busy
            val operationDetail = buildString {
                if (state.collectionOutcome == "PARTIAL") append(language.choose(
                    "Збирання журналів було частковим.", "Log collection was partial.", "Сбор журналов был частичным."))
                if (state.patchReportsIncomplete) {
                    if (isNotEmpty()) append("\n")
                    append(language.choose(
                        "Є незавершені звіти патчера.", "Some patch reports are incomplete.", "Есть незавершённые отчёты патчера."))
                }
                if (state.detail.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(state.detail)
                }
            }
            val phase = when (state.phase) {
                StorageLogSharePhase.PREPARING -> language.choose("Підготовка архіву", "Preparing archive", "Подготовка архива")
                StorageLogSharePhase.WAITING_FOR_WRITES -> shareCopy.waitingForWrites
                StorageLogSharePhase.WAITING_FOR_WORKER -> language.choose(
                    "Очікування запуску архівування", "Waiting for archive worker", "Ожидание запуска архивации")
                StorageLogSharePhase.COPYING -> shareCopy.copying
                StorageLogSharePhase.ARCHIVING -> shareCopy.archiving
                StorageLogSharePhase.WAITING_FOR_SHARE -> language.choose("Очікування Android Share", "Waiting for Android share", "Ожидание Android Share")
                StorageLogSharePhase.READY -> language.choose("Готово до надсилання", "Ready to share", "Готово к отправке")
                StorageLogSharePhase.OVERSIZED -> language.choose("Перевищено розмір ZIP", "ZIP size limit exceeded", "Превышен размер ZIP")
                StorageLogSharePhase.UPLOADING -> shareCopy.uploading
                StorageLogSharePhase.SENT -> shareCopy.success
                StorageLogSharePhase.FAILED -> shareCopy.failure
                    StorageLogSharePhase.OUTCOME_UNKNOWN -> language.choose(
                        "Результат невідомий", "Outcome unknown", "Результат неизвестен")
                    StorageLogSharePhase.ARCHIVE_READY -> language.choose(
                        "Архів готовий", "Archive ready", "Архив готов")
                StorageLogSharePhase.DELIVERY_UNCONFIRMED -> language.choose(
                    "Доставку не підтверджено", "Delivery not confirmed", "Доставка не подтверждена")
                StorageLogSharePhase.CANCELLING -> language.choose("Зупинення", "Stopping", "Остановка")
                StorageLogSharePhase.CANCELLED -> language.choose("Скасовано", "Cancelled", "Отменено")
                StorageLogSharePhase.WAITING_FOR_DESTINATION -> language.choose(
                    "Очікування місця збереження", "Waiting for destination", "Ожидание места сохранения")
                StorageLogSharePhase.SAVING_DOCUMENT -> language.choose(
                    "Збереження ZIP", "Saving ZIP", "Сохранение ZIP")
                StorageLogSharePhase.SAVE_RESULT -> when {
                    state.saveSucceeded == true -> language.choose("Збережено", "Saved", "Сохранено")
                    state.saveCancelled -> language.choose("Збереження скасовано", "Save cancelled", "Сохранение отменено")
                    else -> language.choose("Не вдалося зберегти", "Save failed", "Не удалось сохранить")
                }
            }
            val preparingFiles = state.progressFilesTotal > 0 && state.phase in setOf(
                StorageLogSharePhase.PREPARING, StorageLogSharePhase.COPYING, StorageLogSharePhase.ARCHIVING)
            val summary = if (state.destination == ArchiveExportDestination.SAVE_AS &&
                state.phase in setOf(
                    StorageLogSharePhase.WAITING_FOR_DESTINATION,
                    StorageLogSharePhase.SAVING_DOCUMENT,
                    StorageLogSharePhase.SAVE_RESULT
                )
            ) state.detail else buildString {
                if (state.collectionOutcome == "PARTIAL") append(language.choose(
                    "Журнали зібрано частково · ", "Logs collected partially · ", "Журналы собраны частично · "))
                if (state.patchReportsIncomplete) append(language.choose(
                    "Є незавершені звіти патчера · ", "Patch reports pending · ", "Есть незавершённые отчёты патчера · "))
                if (preparingFiles) append("${state.progressFilesDone}/${state.progressFilesTotal} ${language.choose("файлів", "files", "файлов")}")
                else if (state.foundFiles > 0) append("${state.foundFiles} ${language.choose("файлів", "files", "файлов")}")
                if (state.knownBytes > 0) {
                    if (isNotEmpty()) append(" · ")
                    append(formatBytes(state.knownBytes, copy))
                }
                if (state.eventId.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append("${shareCopy.reportId}: ${state.eventId}")
                }
            }
            add(OperationCardSpec(
                key = "share-${state.operationId}",
                title = if (state.destination == ArchiveExportDestination.SAVE_AS) {
                    language.choose("Збереження журналів", "Saving logs", "Сохранение журналов")
                } else shareCopy.uploadTitle,
                phase = phase,
                detail = summary,
                startedAt = state.startedAtEpochMs,
                startedAtElapsedMs = state.startedAtElapsedMs,
                endedAtElapsedMs = state.endedAtElapsedMs,
                busy = busy,
                stopEnabled = busy && !sending && state.phase != StorageLogSharePhase.CANCELLING &&
                    state.phase != StorageLogSharePhase.WAITING_FOR_DESTINATION,
                closeEnabled = sending || terminal,
                details = operationDetails(
                    operationId = state.operationId,
                    currentFile = state.currentFile,
                    detail = operationDetail,
                    eventId = state.eventId,
                    unavailable = 0,
                    language = language,
                    reportTitle = state.reportTitle
                ),
                failed = state.phase == StorageLogSharePhase.FAILED ||
                    state.phase == StorageLogSharePhase.SAVE_RESULT &&
                    state.saveSucceeded == false && !state.saveCancelled,
                success = (state.destination == ArchiveExportDestination.SAVE_AS &&
                    state.phase == StorageLogSharePhase.SAVE_RESULT && state.saveSucceeded == true &&
                    state.collectionOutcome == "FULL" && !state.patchReportsIncomplete) ||
                    state.collectionOutcome == "FULL" &&
                    (state.phase == StorageLogSharePhase.SENT || state.phase == StorageLogSharePhase.READY),
                progressPercent = if (state.phase == StorageLogSharePhase.SAVING_DOCUMENT &&
                    state.saveTotalBytes > 0L
                ) (state.savedBytes * 100L / state.saveTotalBytes).toInt().coerceIn(0, 100)
                else if (preparingFiles) (state.progressFilesDone * 100L / state.progressFilesTotal).toInt()
                else null,
                stopActionText = if (state.destination == ArchiveExportDestination.SAVE_AS) {
                    language.choose("Скасувати", "Cancel", "Отмена")
                } else "",
                    primaryActionText = if (state.phase == StorageLogSharePhase.ARCHIVE_READY) {
                        if (state.destination == ArchiveExportDestination.SAVE_AS)
                            language.choose("Зберегти як…", "Save as…", "Сохранить как…")
                        else language.choose("Поділитися", "Share", "Поделиться")
                    } else "",
                    onPrimary = { StorageLogShareWorkflow.useRecoveredArchive(state.operationId) },
                onStop = { onCancelShare(state.operationId) },
                onClose = { onCloseShare(state.operationId) }
            ))
        }
        visibleConfigurationExport?.let { state ->
            val busy = configurationExportBusy(state.phase)
            val phase = when (state.phase) {
                ConfigurationExportPhase.INVENTORY -> language.choose("Пошук доступних файлів", "Finding available files", "Поиск доступных файлов")
                ConfigurationExportPhase.DIAGNOSTICS -> language.choose("Збирання діагностики", "Collecting diagnostics", "Сбор диагностики")
                ConfigurationExportPhase.COPYING -> language.choose("Копіювання файлів", "Copying files", "Копирование файлов")
                ConfigurationExportPhase.ARCHIVING -> language.choose("Архівування", "Archiving", "Архивирование")
                ConfigurationExportPhase.READY, ConfigurationExportPhase.WAITING_FOR_SHARE ->
                    language.choose("Готово", "Ready", "Готово")
                ConfigurationExportPhase.OUTCOME_UNKNOWN -> language.choose(
                    "Результат невідомий", "Outcome unknown", "Результат неизвестен")
                ConfigurationExportPhase.EXPIRED -> language.choose("Строк минув · архів недоступний", "Expired · archive unavailable", "Срок истёк · архив недоступен")
                ConfigurationExportPhase.FAILED -> language.choose("Помилка експорту", "Export failed", "Ошибка экспорта")
                ConfigurationExportPhase.CANCELLING -> language.choose("Скасування", "Cancelling", "Отмена")
                ConfigurationExportPhase.CANCELLED -> language.choose("Експорт скасовано", "Export cancelled", "Экспорт отменён")
                ConfigurationExportPhase.WAITING_FOR_DESTINATION -> language.choose(
                    "Очікування місця збереження", "Waiting for destination", "Ожидание места сохранения")
                ConfigurationExportPhase.SAVING_DOCUMENT -> language.choose(
                    "Збереження ZIP", "Saving ZIP", "Сохранение ZIP")
                ConfigurationExportPhase.SAVE_RESULT -> when {
                    state.saveSucceeded == true -> language.choose("Збережено", "Saved", "Сохранено")
                    state.saveCancelled -> language.choose("Збереження скасовано", "Save cancelled", "Сохранение отменено")
                    else -> language.choose("Не вдалося зберегти", "Save failed", "Не удалось сохранить")
                }
            }
            val summary = if (state.phase == ConfigurationExportPhase.OUTCOME_UNKNOWN)
                language.choose("Перевіримо після відновлення зв’язку", "Checking again on reconnect", "Проверим после восстановления связи")
            else if (busy) state.detail.ifBlank { state.currentFile } else if (state.expiresAtEpochMs > 0) {
                val deadline = configurationExportDateTime(state.expiresAtEpochMs)
                language.choose("Видалення: $deadline", "Deletion: $deadline", "Удаление: $deadline")
            } else language.choose("Щоб поділитися, сформуйте новий архів.", "Create a new archive to share it.", "Для отправки сформируйте новый архив.")
            add(OperationCardSpec(
                key = "configuration-export",
                title = language.choose("Експорт конфігурації", "Configuration export", "Экспорт конфигурации"),
                phase = phase,
                detail = summary,
                startedAt = state.startedAtEpochMs,
                startedAtElapsedMs = state.startedAtElapsedMs,
                endedAtElapsedMs = state.endedAtElapsedMs,
                busy = busy,
                stopEnabled = busy && state.phase != ConfigurationExportPhase.CANCELLING &&
                    state.phase != ConfigurationExportPhase.WAITING_FOR_DESTINATION,
                closeEnabled = !busy,
                configuration = state,
                details = "configuration",
                primaryActionText = if (state.archiveAvailable && !busy &&
                    state.phase != ConfigurationExportPhase.WAITING_FOR_SHARE
                ) language.choose("Поділитися", "Share", "Поделиться") else "",
                secondaryActionText = if (state.archiveAvailable && !busy &&
                    state.phase != ConfigurationExportPhase.WAITING_FOR_SHARE
                ) language.choose("Зберегти як…", "Save as…", "Сохранить как…") else "",
                failed = state.phase == ConfigurationExportPhase.FAILED || state.phase == ConfigurationExportPhase.EXPIRED ||
                    state.phase == ConfigurationExportPhase.SAVE_RESULT &&
                    state.saveSucceeded != true && !state.saveCancelled,
                success = state.phase == ConfigurationExportPhase.READY ||
                    state.phase == ConfigurationExportPhase.SAVE_RESULT && state.saveSucceeded == true,
                onStop = onCancelConfiguration,
                onPrimary = onShareConfiguration,
                onSecondary = { onSaveConfiguration(state.operationId) },
                onClose = onCloseConfiguration
            ))
        }
        patchOperations.filter {
            it.kind.isNotEmpty() && it.phase != "IDLE"
                    && !(it.recoveryRequired && it.acknowledged)
        }.forEach { operation ->
            val navigator = if (operation.profileId == "waze") "Waze" else "Google Maps"
            val phase = patchStepLabel(operation, copy.language).let { label ->
                if (operation.progress in 1..99) "$label · ${operation.progress}%" else label
            }
            val rawDetail = operation.detail.takeIf {
                it.startsWith(PARTIAL_MAP_DETAIL_PREFIX)
            } ?: operation.error.ifEmpty { operation.detail }
            val (detail, details) = patchOperationDisplayDetail(rawDetail, copy)
            add(OperationCardSpec(
                key = "patch-${operation.profileId}",
                title = "$navigator · ${patchProgressTitle(operation, copy)}",
                phase = phase,
                detail = detail,
                startedAt = operation.startedAt,
                busy = operation.busy,
                stopEnabled = operation.cancelAllowed,
                closeEnabled = operation.phase == "FAILED" || operation.phase == "CANCELLED"
                        || operation.recoveryRequired,
                details = details,
                failed = operation.phase == "FAILED" || operation.recoveryRequired,
                success = operation.phase == "VERIFIED",
                onStop = { onCancelPatch(operation.profileId) },
                onClose = { onDismissPatch(operation.profileId) }
            ))
        }
    }.sortedByDescending { it.startedAt }

    if (cards.isEmpty()) return
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().padding(end = 24.dp, bottom = 24.dp),
        contentAlignment = Alignment.BottomEnd
    ) {
        val stackHeight = 170.dp * cards.size + 12.dp * (cards.size - 1)
        val scrollModifier = if (stackHeight > maxHeight) {
            Modifier.verticalScroll(rememberScrollState())
        } else Modifier
        Column(
            modifier = Modifier.width(if (visibleConfigurationExport != null) 600.dp else 460.dp).then(scrollModifier),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            cards.forEach { card ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    OperationProgressCard(
                        card = card,
                        copy = shareCopy,
                        palette = palette,
                        language = copy.language,
                        onDetails = { detailsKey = card.key }
                    )
                }
            }
        }
    }
    cards.firstOrNull { it.key == detailsKey }?.let { card ->
        if (card.configuration != null) {
            ConfigurationExportDetailsOverlay(copy.language, palette, card.configuration) { detailsKey = "" }
        } else {
            OperationDetailsOverlay(card.title, card.details, shareCopy.close, palette) { detailsKey = "" }
        }
    }
}

@Composable
private fun OperationProgressCard(
    card: OperationCardSpec,
    copy: ShareCopy,
    palette: Palette,
    language: Language,
    onDetails: () -> Unit
) {
    var nowElapsedMs by remember(card.key, card.startedAtElapsedMs, card.endedAtElapsedMs) {
        mutableLongStateOf(SystemClock.elapsedRealtime())
    }
    LaunchedEffect(card.key, card.startedAtElapsedMs, card.endedAtElapsedMs) {
        while (card.startedAtElapsedMs > 0L && card.endedAtElapsedMs == 0L) {
            nowElapsedMs = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }
    val elapsed = if (card.startedAtElapsedMs > 0L) {
        ((if (card.endedAtElapsedMs > 0L) card.endedAtElapsedMs else nowElapsedMs) -
            card.startedAtElapsedMs).coerceAtLeast(0L) / 1_000L
    } else null
    if (card.configuration != null) {
        ConfigurationExportProgressCard(card, palette, language, elapsed ?: 0, onDetails)
        return
    }
    val summary = buildString {
        append(card.detail)
        elapsed?.let {
            if (isNotEmpty()) append(" · ")
            append(language.choose("${it} с", "${it} s", "${it} с"))
        }
    }
    Column(
        modifier = Modifier
            .width(460.dp)
            .height(170.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(palette.surface.copy(alpha = 0.70f))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            card.title,
            color = palette.text,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (card.busy) LoadingSpinner(palette)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    card.phase,
                    color = when {
                        card.failed -> palette.red
                        card.success -> palette.green
                        else -> palette.text
                    },
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (summary.isNotEmpty()) {
                    if (card.progressPercent == null) {
                        Text(
                            summary,
                            color = palette.muted,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                card.progressPercent?.let { UpdateProgressBar("$it%", palette) }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
        ) {
            if (card.details.isNotEmpty()) {
                HudButton(
                    language.choose("Деталі", "Details", "Детали"),
                    palette,
                    width = 105.dp,
                    onClick = onDetails
                )
            }
            if (card.primaryActionText.isNotEmpty()) {
                HudButton(
                    card.primaryActionText,
                    palette,
                    primary = true,
                    width = 160.dp,
                    onClick = card.onPrimary
                )
            }
            if (card.busy && card.stopEnabled) {
                HudButton(
                    card.stopActionText.ifEmpty {
                        language.choose("Зупинити", "Stop", "Остановить")
                    },
                    palette,
                    width = 105.dp,
                    onClick = card.onStop
                )
            }
            if (card.closeEnabled) {
                HudButton(copy.close, palette, width = 105.dp, onClick = card.onClose)
            }
        }
    }
}

private fun storageLogShareBusy(phase: StorageLogSharePhase): Boolean = when (phase) {
    StorageLogSharePhase.PREPARING, StorageLogSharePhase.WAITING_FOR_WRITES,
    StorageLogSharePhase.WAITING_FOR_WORKER, StorageLogSharePhase.COPYING,
    StorageLogSharePhase.ARCHIVING, StorageLogSharePhase.UPLOADING,
    StorageLogSharePhase.CANCELLING, StorageLogSharePhase.WAITING_FOR_DESTINATION,
    StorageLogSharePhase.SAVING_DOCUMENT -> true
    StorageLogSharePhase.WAITING_FOR_SHARE, StorageLogSharePhase.READY, StorageLogSharePhase.OVERSIZED, StorageLogSharePhase.SENT,
    StorageLogSharePhase.FAILED, StorageLogSharePhase.DELIVERY_UNCONFIRMED, StorageLogSharePhase.CANCELLED,
    StorageLogSharePhase.OUTCOME_UNKNOWN, StorageLogSharePhase.ARCHIVE_READY, StorageLogSharePhase.SAVE_RESULT -> false
}

private fun storageLogSharePreparationBusy(phase: StorageLogSharePhase): Boolean = when (phase) {
    StorageLogSharePhase.PREPARING, StorageLogSharePhase.WAITING_FOR_WRITES,
    StorageLogSharePhase.WAITING_FOR_WORKER, StorageLogSharePhase.COPYING,
    StorageLogSharePhase.ARCHIVING, StorageLogSharePhase.CANCELLING,
    StorageLogSharePhase.WAITING_FOR_DESTINATION, StorageLogSharePhase.SAVING_DOCUMENT,
    StorageLogSharePhase.OVERSIZED -> true
    StorageLogSharePhase.WAITING_FOR_SHARE, StorageLogSharePhase.READY,
    StorageLogSharePhase.UPLOADING, StorageLogSharePhase.SENT,
    StorageLogSharePhase.FAILED, StorageLogSharePhase.DELIVERY_UNCONFIRMED, StorageLogSharePhase.CANCELLED,
    StorageLogSharePhase.OUTCOME_UNKNOWN, StorageLogSharePhase.ARCHIVE_READY, StorageLogSharePhase.SAVE_RESULT -> false
}

private fun configurationExportBusy(phase: ConfigurationExportPhase): Boolean = when (phase) {
    ConfigurationExportPhase.INVENTORY, ConfigurationExportPhase.DIAGNOSTICS,
    ConfigurationExportPhase.COPYING, ConfigurationExportPhase.ARCHIVING,
    ConfigurationExportPhase.WAITING_FOR_DESTINATION, ConfigurationExportPhase.SAVING_DOCUMENT,
    ConfigurationExportPhase.CANCELLING -> true
    else -> false
}

private fun configurationExportDateTime(value: Long): String =
    java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(value))

@Composable
private fun ConfigurationExportProgressCard(
    card: OperationCardSpec, palette: Palette, language: Language, elapsed: Long, onDetails: () -> Unit
) {
    val state = requireNotNull(card.configuration)
    Column(Modifier.size(width = 600.dp, height = 170.dp).clip(RoundedCornerShape(8.dp))
        .background(palette.surface.copy(alpha = 0.70f))
        .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text(card.title, color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(language.choose("$elapsed с", "$elapsed s", "$elapsed с"), color = palette.muted, fontSize = 12.sp)
        }
        Text(card.phase, color = if (card.failed) palette.red else palette.text,
            fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(card.detail, color = palette.muted, fontSize = 12.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically) {
            if (card.busy && state.phase != ConfigurationExportPhase.WAITING_FOR_DESTINATION) {
                Box(Modifier.weight(1f)) {
                    val copied = if (state.phase == ConfigurationExportPhase.SAVING_DOCUMENT) {
                        state.savedBytes
                    } else state.copiedBytes
                    val total = if (state.phase == ConfigurationExportPhase.SAVING_DOCUMENT) {
                        state.saveTotalBytes
                    } else state.totalBytes ?: 0L
                    UpdateProgressBar(
                        if (total > 0) "${(copied * 100 / total).coerceIn(0, 100)}%" else "",
                        palette
                    )
                }
            }
            HudButton(language.choose("Деталі", "Details", "Детали"), palette, width = 100.dp, onClick = onDetails)
            if (card.primaryActionText.isNotEmpty()) {
                ShareIconLabelButton(card.primaryActionText, palette, enabled = true, width = 150.dp,
                    primary = true, onClick = card.onPrimary)
            }
            if (card.secondaryActionText.isNotEmpty()) HudButton(
                card.secondaryActionText, palette, mainBackground = true, width = 135.dp,
                onClick = card.onSecondary
            )
            HudButton(
                when {
                    state.phase == ConfigurationExportPhase.WAITING_FOR_DESTINATION ->
                        language.choose("Очікування…", "Waiting…", "Ожидание…")
                    card.busy -> language.choose("Скасувати", "Cancel", "Отмена")
                    else -> language.choose("Закрити", "Close", "Закрыть")
                },
                palette, width = 105.dp, enabled = if (card.busy) card.stopEnabled else card.closeEnabled,
                onClick = if (card.busy) card.onStop else card.onClose)
        }
    }
}

@Composable
private fun ConfigurationExportDetailsOverlay(
    language: Language, palette: Palette, state: ConfigurationExportSnapshot, onClose: () -> Unit
) {
    BackHandler(onBack = onClose)
    BoxWithConstraints(Modifier.fillMaxSize()
        .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center) {
        ModalInputBlocker()
        Column(Modifier.width(minOf(720.dp, maxWidth - 36.dp)).heightIn(max = maxHeight - 36.dp)
            .clip(RoundedCornerShape(8.dp)).background(palette.surface)
            .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
            .verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(language.choose("Деталі експорту конфігурації", "Configuration export details", "Детали экспорта конфигурации"),
                color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(language.choose(
                "Доступно: ${state.foundFiles} · зібрано: ${state.copiedFiles} · недоступно: ${state.unavailableFiles}",
                "Available: ${state.foundFiles} · collected: ${state.copiedFiles} · unavailable: ${state.unavailableFiles}",
                "Доступно: ${state.foundFiles} · собрано: ${state.copiedFiles} · недоступно: ${state.unavailableFiles}"),
                color = palette.text, fontSize = 15.sp)
            val total = state.totalBytes ?: state.knownBytes
            Text(language.choose(
                "Скопійовано: ${state.copiedBytes / 1_000_000} / ${total / 1_000_000} МБ",
                "Copied: ${state.copiedBytes / 1_000_000} / ${total / 1_000_000} MB",
                "Скопировано: ${state.copiedBytes / 1_000_000} / ${total / 1_000_000} МБ"),
                color = palette.muted, fontSize = 14.sp)
            if (state.currentFile.isNotEmpty()) CodeBlock(state.currentFile, palette, compact = true)
            if (state.completedAtEpochMs > 0) {
                val created = configurationExportDateTime(state.completedAtEpochMs)
                val expires = configurationExportDateTime(state.expiresAtEpochMs)
                Text(language.choose("Створено: $created\nВидалення: $expires",
                    "Created: $created\nDeletion: $expires", "Создано: $created\nУдаление: $expires"),
                    color = palette.text, fontSize = 14.sp, lineHeight = 21.sp)
                Text(state.volumeSizes.mapIndexed { index, bytes ->
                    language.choose("Том ${index + 1}: ${bytes / 1_000_000} МБ", "Volume ${index + 1}: ${bytes / 1_000_000} MB", "Том ${index + 1}: ${bytes / 1_000_000} МБ")
                }.joinToString(" · "), color = palette.muted, fontSize = 14.sp)
            }
            if (state.detail.isNotBlank()) Text(state.detail, color = palette.text, fontSize = 14.sp)
            if (state.phase == ConfigurationExportPhase.EXPIRED) Text(
                language.choose("Строк зберігання минув. Сформуйте новий архів.",
                    "The retention period has expired. Create a new archive.",
                    "Срок хранения истёк. Создайте новый архив."), color = palette.text, fontSize = 14.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HudButton(language.choose("Закрити", "Close", "Закрыть"), palette, width = 138.dp, onClick = onClose)
            }
        }
    }
}

private fun operationDetails(
    operationId: String,
    currentFile: String,
    detail: String,
    eventId: String,
    unavailable: Int,
    language: Language,
    reportTitle: String = ""
): String = buildString {
    append("Operation ID: $operationId")
    if (reportTitle.isNotBlank()) {
        append("\n\n${language.choose("Заголовок звіту", "Report title", "Заголовок отчёта")}:\n$reportTitle")
    }
    if (currentFile.isNotBlank()) append("\n\n${language.choose("Поточний файл", "Current file", "Текущий файл")}:\n$currentFile")
    if (unavailable > 0 && !detail.contains("manifest.json")) {
        append("\n\n${language.choose("Недоступно", "Unavailable", "Недоступно")}: $unavailable")
    }
    if (detail.isNotBlank()) append("\n\n$detail")
    if (eventId.isNotBlank() && !detail.contains(eventId)) append("\n\nEvent ID: $eventId")
}

@Composable
private fun OperationDetailsOverlay(
    title: String,
    details: String,
    closeText: String,
    palette: Palette,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(minOf(560.dp, maxWidth - 36.dp))
                .heightIn(max = maxHeight - 36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(title, color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Box(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                CodeBlock(details, palette, compact = true)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HudButton(closeText, palette, width = 138.dp, onClick = onClose)
            }
        }
    }
}

@Composable
private fun ConfigurationShareDestinationOverlay(
    copy: ShareCopy,
    palette: Palette,
    startError: String,
    language: Language,
    onShare: () -> Unit,
    onSaveAs: () -> Unit,
    onCancel: () -> Unit
) {
    BackHandler(onBack = onCancel)
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(minOf(820.dp, (maxWidth - 72.dp).coerceAtLeast(0.dp)))
                .heightIn(max = (maxHeight - 72.dp).coerceAtLeast(0.dp))
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                copy.configurationTitle,
                color = palette.text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    copy.configurationWarning,
                    color = palette.yellow,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
                Text(language.choose(
                    "Лише надсилання великого архіву розбиває його на томи до 1 ГБ. «Зберегти як» створює один повний ZIP, і збережена копія залишається. Тимчасовий архів автоматично видаляється через 15 хвилин після завершення створення. Закриття картки та повторне надсилання не продовжують строк; після закриття потрібно створити новий архів.",
                    "Only sharing splits a large archive into volumes of up to 1 GB. Save as creates one complete ZIP, and the saved copy is retained. The temporary archive is automatically deleted 15 minutes after creation finishes. Closing the card or sharing again does not extend the deadline; after closing, create a new archive.",
                    "Только при отправке большой архив делится на тома до 1 ГБ. «Сохранить как» создаёт один полный ZIP, и сохранённая копия остаётся. Временный архив автоматически удаляется через 15 минут после завершения создания. Закрытие карточки и повторная отправка не продлевают срок; после закрытия нужно создать новый архив."),
                    color = palette.yellow, fontSize = 15.sp, lineHeight = 21.sp)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
            ) {
                ShareIconLabelButton(
                    language.choose("Поділитися", "Share", "Поделиться"),
                    palette,
                    enabled = true,
                    width = 150.dp,
                    primary = true,
                    onClick = onShare
                )
                HudButton(language.choose("Зберегти як…", "Save as…", "Сохранить как…"),
                    palette, mainBackground = true, width = 190.dp, onClick = onSaveAs)
                HudButton(copy.cancel, palette, width = 138.dp, onClick = onCancel)
            }
            if (startError.isNotEmpty()) Text(startError, color = palette.yellow, fontSize = 14.sp)
        }
    }
}

@Composable
//asks once before deleting folders so a miss-click cannot start destructive cleanup.
private fun StorageDeleteConfirmOverlay(
    copy: Copy,
    palette: Palette,
    folderCount: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(copy.storageDeleteTitle, color = palette.text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    String.format(Locale.US, copy.storageDeleteSelected, folderCount),
                    color = palette.yellow,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(copy.storageDeleteQuestion, color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(copy.storageDeleteCannotStop, color = palette.muted, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudButton(copy.storageDeleteYes, palette, primary = true, width = 138.dp, onClick = onConfirm)
                HudButton(copy.storageDeleteNo, palette, width = 138.dp, onClick = onDismiss)
            }
        }
    }
}

@Composable
//keeps deletion visibly alive while the filesystem work happens off the UI thread.
private fun StorageDeleteOverlay(
    copy: Copy,
    palette: Palette,
    folderName: String,
    step: Int,
    total: Int
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(copy.storageDeleteTitle, color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LoadingSpinner(palette)
                    Spacer(Modifier.width(18.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            String.format(Locale.US, copy.storageDeleteStep, step.coerceAtLeast(1), total.coerceAtLeast(1)),
                            color = palette.muted,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${copy.storageDeletingFolder} ",
                                color = palette.text,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                folderName,
                                color = palette.yellow,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HudButton(copy.updateClose, palette, enabled = false, width = 138.dp, onClick = {})
            }
        }
    }
}

@Composable
//draws an indeterminate spinner without adding a progress pre-scan or extra filesystem work.
private fun LoadingSpinner(palette: Palette) {
    val transition = rememberInfiniteTransition(label = "storageDeleteSpinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
        label = "storageDeleteSpinnerAngle"
    )
    Canvas(modifier = Modifier.size(22.dp)) {
        drawArc(
            color = palette.accent,
            startAngle = angle,
            sweepAngle = 270f,
            useCenter = false,
            style = Stroke(width = 3.4f, cap = StrokeCap.Round)
        )
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun SetupInstructionBlock(
    palette: Palette,
    text: String
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(palette.yellowSoft)
            .border(
                1.dp,
                palette.yellow.copy(alpha = 0.55f),
                RoundedCornerShape(8.dp)
            )
            .padding(14.dp)
    ) {
        Text(
            text = text,
            color = if (palette.dark) palette.yellow else palette.text,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            lineHeight = 20.sp
        )
    }
}

@Composable
private fun NavigatorAssetList(
    copy: Copy,
    palette: Palette,
    assets: List<NavigatorAssetManager.AssetSnapshot>,
    onDownload: (String) -> Unit,
    onInstall: (String) -> Unit,
    onRestore: (String) -> Unit,
    onShowError: (String) -> Unit
) {
    Section("${copy.notice}: ${copy.navigatorAssetsNotice}", palette, Modifier.guideAnchor("versions")) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            NavigatorVersionSection(
                title = "Waze",
                assets = assets.filter { it.packageName == "com.waze" },
                copy = copy,
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onDownload = onDownload,
                onInstall = onInstall,
                onRestore = onRestore,
                onShowError = onShowError
            )
            NavigatorVersionSection(
                title = "Google Maps\nReVanced",
                assets = assets.filter {
                    it.packageName == "app.revanced.android.apps.maps"
                },
                copy = copy,
                palette = palette,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onDownload = onDownload,
                onInstall = onInstall,
                onRestore = onRestore,
                onShowError = onShowError
            )
        }
    }
}

@Composable
private fun NavigatorVersionSection(
    title: String,
    assets: List<NavigatorAssetManager.AssetSnapshot>,
    copy: Copy,
    palette: Palette,
    modifier: Modifier,
    onDownload: (String) -> Unit,
    onInstall: (String) -> Unit,
    onRestore: (String) -> Unit,
    onShowError: (String) -> Unit
) {
    Row(
        modifier = modifier
            .border(1.dp, palette.borderStrong, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = title,
            color = palette.text,
            fontSize = 15.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.width(116.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            assets.forEach { asset ->
                val variant = if (asset.id.contains("-stock-")) {
                    copy.navigatorAssetStock
                } else {
                    copy.navigatorAssetPatched
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(28.dp)
                        .border(1.dp, palette.border, RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = variant + " " + asset.versionName,
                        color = palette.muted,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    NavigatorAssetAction(
                        copy, palette, asset, onDownload, onInstall, onRestore, onShowError
                    )
                }
            }
        }
    }
}

@Composable
private fun NavigatorAssetAction(
    copy: Copy,
    palette: Palette,
    asset: NavigatorAssetManager.AssetSnapshot,
    onDownload: (String) -> Unit,
    onInstall: (String) -> Unit,
    onRestore: (String) -> Unit,
    onShowError: (String) -> Unit
) {
    val label = when (asset.state) {
        NavigatorAssetManager.DOWNLOADING -> asset.progress
        NavigatorAssetManager.VERIFYING -> copy.navigatorAssetVerifying
        NavigatorAssetManager.READY -> copy.navigatorAssetInstall
        NavigatorAssetManager.INSTALL_REQUESTED,
        NavigatorAssetManager.UNINSTALL_REQUESTED -> copy.navigatorAssetInstalling
        NavigatorAssetManager.INSTALLED -> copy.navigatorAssetInstalled
        NavigatorAssetManager.RECOVERY_REQUIRED -> copy.navigatorAssetRestore
        NavigatorAssetManager.ERROR -> copy.navigatorAssetRetry
        else -> copy.navigatorAssetDownload
    }
    val enabled = asset.state != NavigatorAssetManager.DOWNLOADING
            && asset.state != NavigatorAssetManager.VERIFYING
            && asset.state != NavigatorAssetManager.INSTALL_REQUESTED
            && asset.state != NavigatorAssetManager.UNINSTALL_REQUESTED
            && (!asset.recoveryOnly || asset.state == NavigatorAssetManager.RECOVERY_REQUIRED)
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    val renderedBackground = if (asset.state == NavigatorAssetManager.RECOVERY_REQUIRED && press.pressed) {
        palette.red.copy(alpha = if (palette.dark) 0.30f else 0.18f)
    } else {
        pressBackground(Color.Transparent, palette, press.pressed)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (asset.state == NavigatorAssetManager.ERROR) {
            NavigatorAssetTextAction(
                text = copy.navigatorAssetError,
                color = palette.red,
                palette = palette,
                onClick = { onShowError(asset.id) }
            )
        }
        val viewConfiguration = LocalViewConfiguration.current
        val compactViewConfiguration = remember(viewConfiguration) {
            object : ViewConfiguration by viewConfiguration {
                override val minimumTouchTargetSize = DpSize(48.dp, 28.dp)
            }
        }
        CompositionLocalProvider(LocalViewConfiguration provides compactViewConfiguration) {
            Text(
                text = label,
                color = when {
                    asset.state == NavigatorAssetManager.RECOVERY_REQUIRED -> palette.red
                    enabled -> palette.accent
                    else -> palette.muted
                },
                fontSize = 13.sp,
                lineHeight = 18.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(renderedBackground)
                    .then(press.modifier)
                    .clickable(
                        enabled = enabled,
                        interactionSource = press.interactionSource,
                        indication = null
                    ) {
                        when (asset.state) {
                            NavigatorAssetManager.READY -> onInstall(asset.id)
                            NavigatorAssetManager.INSTALLED -> if (asset.downloadReady) {
                                onInstall(asset.id)
                            } else {
                                onDownload(asset.id)
                            }
                            NavigatorAssetManager.RECOVERY_REQUIRED -> onRestore(asset.id)
                            else -> onDownload(asset.id)
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun NavigatorAssetTextAction(
    text: String,
    color: Color,
    palette: Palette,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(true, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    val viewConfiguration = LocalViewConfiguration.current
    val compactViewConfiguration = remember(viewConfiguration) {
        object : ViewConfiguration by viewConfiguration {
            override val minimumTouchTargetSize = DpSize(48.dp, 28.dp)
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides compactViewConfiguration) {
        Text(
            text = text,
            color = color,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(pressBackground(Color.Transparent, palette, press.pressed))
                .then(press.modifier)
                .clickable(
                    interactionSource = press.interactionSource,
                    indication = null,
                    onClick = onClick
                )
                .padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun AppsTab(
    copy: Copy,
    palette: Palette,
    scrollState: LazyListState,
    snapshot: MainActivity.ComposeSnapshot,
    activity: MainActivity,
    runAction: (() -> Unit) -> Unit,
    onDownloadAsset: (String) -> Unit,
    onInstallAsset: (String) -> Unit,
    onRestoreAsset: (String) -> Unit,
    onShowAssetError: (String) -> Unit
) {
    val scanningLabel = copy.language.choose("Сканування", "Scanning", "Сканирование")
    val scanFailedLabel = copy.language.choose("Помилка сканування", "Scan failed", "Ошибка сканирования")
    val scanStatusText = when {
        snapshot.appScanInProgress -> scanningLabel
        snapshot.appScanStatus.isNotBlank() -> "$scanFailedLabel: ${snapshot.appScanStatus}"
        else -> "${copy.lastScan}: ${snapshot.lastScanText}"
    }
    val scanStatusColor = if (snapshot.appScanStatus.isNotBlank() && !snapshot.appScanInProgress) {
        palette.red to palette.redSoft
    } else {
        palette.muted to palette.disabled
    }
    LazyPageSurface(copy.apps, copy.appsHint, palette, scrollState, headerAction = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill(scanStatusText, scanStatusColor.first, scanStatusColor.second, Modifier.width(230.dp))
            HudButton(copy.refreshApps, palette, primary = true, width = 178.dp, modifier = Modifier.height(36.dp)) {
                runAction { activity.composeRefreshApps() }
            }
        }
    }, itemSpacing = 0.dp) {
        item(key = "apps-page-gap") {
            Spacer(Modifier.height(10.dp))
        }

        item(key = "navigator-assets") {
            NavigatorAssetList(
                copy = copy,
                palette = palette,
                assets = snapshot.navigatorAssets,
                onDownload = onDownloadAsset,
                onInstall = onInstallAsset,
                onRestore = onRestoreAsset,
                onShowError = onShowAssetError
            )
        }

        item(key = "supported-apps-gap") {
            Spacer(Modifier.height(10.dp))
        }
        item(key = "supported-apps-header") {
            AppSectionHeader(
                copy.supportedApps,
                palette,
                modifier = Modifier.guideAnchor("section"),
                bottom = snapshot.appScanCacheAvailable && snapshot.supportedApps.isEmpty()
            )
        }
        if (!snapshot.appScanCacheAvailable) {
            item(key = "supported-apps-status") {
                AppSectionMessage(scanStatusText, palette)
            }
        } else {
            items(
                count = snapshot.supportedApps.size,
                key = { index -> snapshot.supportedApps[index].packageName }
            ) { index ->
                AppSectionRow(index, snapshot.supportedApps.lastIndex, palette) {
                    AppRow(
                        snapshot.supportedApps[index],
                        copy,
                        palette,
                        supported = snapshot.supportedApps[index].supportedHud,
                        runtimeStatusKnown = snapshot.appRuntimeStatusKnown,
                        activity = activity,
                        runAction = runAction
                    )
                }
            }
        }

        item(key = "all-apps-gap") {
            Spacer(Modifier.height(10.dp))
        }
        item(key = "all-apps-header") {
            AppSectionHeader(copy.allApps, palette)
        }
        if (!snapshot.appScanCacheAvailable) {
            item(key = "all-apps-status") {
                AppSectionMessage(scanStatusText, palette)
            }
        } else if (snapshot.allApps.isEmpty()) {
            item(key = "all-apps-empty") {
                AppSectionMessage(copy.noBackgroundApps, palette)
            }
        } else {
            items(
                count = snapshot.allApps.size,
                key = { index -> snapshot.allApps[index].packageName }
            ) { index ->
                AppSectionRow(index, snapshot.allApps.lastIndex, palette) {
                    AppRow(
                        snapshot.allApps[index],
                        copy,
                        palette,
                        supported = false,
                        runtimeStatusKnown = snapshot.appRuntimeStatusKnown,
                        activity = activity,
                        runAction = runAction
                    )
                }
            }
        }
    }
}

@Composable
private fun AppSectionHeader(title: String, palette: Palette, bottom: Boolean = false, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .appSectionSegmentFrame(palette, palette.panelAlt, top = true, bottom = bottom)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Text(
            title.uppercase(),
            color = palette.muted,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp
        )
    }
}

@Composable
private fun AppSectionMessage(text: String, palette: Palette, bottom: Boolean = true) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .appSectionSegmentFrame(palette, palette.panel, top = false, bottom = bottom)
    ) {
        Text(text, color = palette.muted, fontSize = 14.sp, modifier = Modifier.padding(14.dp))
    }
}

@Composable
private fun AppSectionRow(
    index: Int,
    lastIndex: Int,
    palette: Palette,
    closeSection: Boolean = true,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .appSectionSegmentFrame(
                palette,
                palette.panel,
                top = false,
                bottom = closeSection && index == lastIndex
            )
    ) {
        if (index > 0) Divider(palette)
        content()
    }
}

private fun Modifier.appSectionSegmentFrame(
    palette: Palette,
    background: Color,
    top: Boolean,
    bottom: Boolean
): Modifier {
    val shape = RoundedCornerShape(
        topStart = if (top) 8.dp else 0.dp,
        topEnd = if (top) 8.dp else 0.dp,
        bottomStart = if (bottom) 8.dp else 0.dp,
        bottomEnd = if (bottom) 8.dp else 0.dp
    )
    return clip(shape)
        .background(background)
        .drawBehind {
            val strokeWidth = 1.dp.toPx()
            val halfStroke = strokeWidth / 2f
            val radius = 8.dp.toPx()
            val arcSize = Size(radius * 2f - strokeWidth, radius * 2f - strokeWidth)
            val sideTop = if (top) radius else 0f
            val sideBottom = if (bottom) size.height - radius else size.height
            drawLine(
                palette.border,
                Offset(halfStroke, sideTop),
                Offset(halfStroke, sideBottom),
                strokeWidth
            )
            drawLine(
                palette.border,
                Offset(size.width - halfStroke, sideTop),
                Offset(size.width - halfStroke, sideBottom),
                strokeWidth
            )
            if (top) {
                drawLine(
                    palette.border,
                    Offset(radius, halfStroke),
                    Offset(size.width - radius, halfStroke),
                    strokeWidth
                )
                drawArc(
                    palette.border,
                    180f,
                    90f,
                    false,
                    Offset(halfStroke, halfStroke),
                    arcSize,
                    style = Stroke(strokeWidth)
                )
                drawArc(
                    palette.border,
                    270f,
                    90f,
                    false,
                    Offset(size.width - radius * 2f + halfStroke, halfStroke),
                    arcSize,
                    style = Stroke(strokeWidth)
                )
            }
            if (bottom) {
                drawLine(
                    palette.border,
                    Offset(radius, size.height - halfStroke),
                    Offset(size.width - radius, size.height - halfStroke),
                    strokeWidth
                )
                drawArc(
                    palette.border,
                    90f,
                    90f,
                    false,
                    Offset(halfStroke, size.height - radius * 2f + halfStroke),
                    arcSize,
                    style = Stroke(strokeWidth)
                )
                drawArc(
                    palette.border,
                    0f,
                    90f,
                    false,
                    Offset(size.width - radius * 2f + halfStroke,
                        size.height - radius * 2f + halfStroke),
                    arcSize,
                    style = Stroke(strokeWidth)
                )
            }
        }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun AppRow(
    row: MainActivity.ComposeAppRow,
    copy: Copy,
    palette: Palette,
    supported: Boolean,
    runtimeStatusKnown: Boolean,
    activity: MainActivity,
    runAction: (() -> Unit) -> Unit
) {
    val dashboardEnabled = row.runtimeBacked && row.dashboardStateKnown && !row.dashboardMoveInProgress
    val runningForStatus = row.runtimeBacked
    val dashboardText = when {
        !row.runtimeBacked -> copy.startAppFirst
        row.canReturnToMain -> copy.sendMain
        else -> copy.sendDashboard
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(appLabel(row), color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            row.packageVersions.forEach { packageVersion ->
                val versionSuffix = packageVersion.versionName
                    .takeIf { it.isNotBlank() }
                    ?.let { "  •  ${copy.appVersion} $it" }
                    .orEmpty()
                Text(
                    "${packageVersion.packageName}$versionSuffix",
                    color = palette.muted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (supported) {
                    StatusChip(if (row.installed) copy.installed else copy.notInstalled,
                        if (row.installed) ChipKind.Green else ChipKind.Red, palette, width = 116.dp)
                }
                if (runtimeStatusKnown) {
                    StatusChip(if (runningForStatus) copy.running else copy.notRunning,
                        if (runningForStatus) ChipKind.Green else ChipKind.Yellow, palette, width = 174.dp)
                }
                StatusChip(
                    when {
                        supported && row.supportedHud -> copy.supported
                        supported -> copy.logCandidate
                        else -> copy.logCandidate
                    },
                    if (row.supportedHud) ChipKind.Green else ChipKind.Neutral,
                    palette,
                    width = 132.dp
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val controlWidth = 220.dp
            if (supported) {
                CompactSwitchBox(copy.hud, row.hudEnabled, palette, width = controlWidth,
                modifier = Modifier.guideAnchor("toggle-${row.packageName}")) {
                    runAction { activity.composeSetHudForPackage(row.packageName, it) }
                }
            } else {
                CompactSwitchBox(copy.log, row.logOnlyEnabled, palette, width = controlWidth) {
                    runAction { activity.composeSetLogOnlyForPackage(row.packageName, it) }
                }
            }
            HudButton(
                dashboardText,
                palette,
                primary = row.runtimeBacked && !row.canReturnToMain,
                enabled = dashboardEnabled,
                width = controlWidth,
            modifier = Modifier.guideAnchor("transfer-${row.packageName}")
            ) {
                runAction { activity.composeToggleDashboard(row.packageName) }
            }
        }
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun StorageTab(
    copy: Copy,
    palette: Palette,
    scrollState: LazyListState,
    dayScrollState: LazyListState,
    snapshot: MainActivity.ComposeSnapshot,
    configurationShareBusy: Boolean,
    logcatBusy: Boolean,
    logcatLocked: Boolean,
    onStartLogcat: () -> Unit,
    onStopLogcat: () -> Unit,
    onShareConfiguration: () -> Unit,
    sortOldestFirst: Boolean,
    selectedDays: List<String>,
    storageActionBusy: Boolean,
    storageSortBusy: Boolean,
    storageLimitDraft: Int,
    onStorageLimitDraftChange: (Int) -> Unit,
    onStorageLimitGb: (Int) -> Unit,
    onSortOldestFirst: (Boolean) -> Unit,
    onToggleDay: (String) -> Unit,
    onDeleteSelected: (List<String>) -> Unit,
    onShareSelected: (List<String>) -> Unit
) {
    val storageScanText = copy.language.choose("Сканування сховища...", "Scanning storage...", "Сканирование хранилища...")
    val storageScanFailureText = copy.language.choose("Помилка сканування", "Scan failed", "Ошибка сканирования")
    val coldStorageText = if (snapshot.storageScanError.isNotBlank()) {
        "$storageScanFailureText: ${snapshot.storageScanError}"
    } else {
        storageScanText
    }
    val days = if (sortOldestFirst) {
        snapshot.storageDays.sortedBy { it.name }
    } else {
        snapshot.storageDays.sortedByDescending { it.name }
    }
    val selectedDayNames = selectedDays.filter { selected ->
        days.any { it.name == selected }
    }
    val storageFolderBlocks = snapshot.navCaptureFolderPaths
        .distinct()
        .map { path ->
            val public = path.trimEnd('/').endsWith("/Documents/BYD-HUD", ignoreCase = true)
            Triple(if (public) 0 else 1, if (public) copy.publicStorageLocation else copy.privateStorageLocation, path)
        }
        .sortedBy { it.first }
    LazyPageSurface(copy.storage, copy.storageHint, palette, scrollState) {
        item(key = "storage-settings") {
            Section(copy.storageSettings, palette, Modifier.guideAnchor("log-limit")) {
                SettingRow(
                title = copy.navLogsFolderLimit,
                hint = copy.navLogsFolderLimitHint,
                palette = palette,
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
                        ReadOnlyValueField(
                            label = copy.storageLimitGb,
                            value = "$storageLimitDraft ${gbUnit(copy)}",
                            palette = palette,
                            modifier = Modifier.width(150.dp)
                        )
                        HudButton(
                            "OK",
                            palette,
                            primary = true,
                            enabled = storageLimitDraft != snapshot.storageLimitGb,
                            width = 190.dp
                        ) {
                            onStorageLimitGb(storageLimitDraft)
                        }
                    }
                }
                )
                StorageLimitSlider(storageLimitDraft, palette, onStorageLimitDraftChange)
                Divider(palette)
                SettingRow(
                title = copy.currentNavLogsSize,
                hint = "",
                palette = palette,
                action = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (!snapshot.storageCacheAvailable) {
                            Pill(
                                coldStorageText,
                                if (snapshot.storageScanError.isNotBlank()) palette.red else palette.muted,
                                if (snapshot.storageScanError.isNotBlank()) palette.redSoft else palette.disabled
                            )
                        } else {
                            if (snapshot.storageCalculating) {
                                Pill(copy.storageCalculating, palette.muted, palette.disabled)
                            }
                            if (snapshot.storageScanError.isNotBlank()) {
                                Pill(storageScanFailureText, palette.red, palette.redSoft)
                            }
                            val usageColors = storageUsageColors(
                                snapshot.navCaptureFolderBytes,
                                snapshot.storageLimitGb,
                                palette
                            )
                            Pill(
                                formatStorageUsage(
                                    snapshot.navCaptureFolderBytes,
                                    snapshot.storageLimitGb,
                                    copy
                                ),
                                usageColors.first,
                                usageColors.second
                            )
                            Text(
                                "(${snapshot.storageSessionCount} ${copy.storageSessionsShort})",
                                color = palette.muted,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                    }
                )
            }
        }

        item(key = "storage-logs") {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .guideAnchor(if (LocalGuideFocus.current?.step?.target == "log-actions") "section" else "log-days")
                        .appSectionSegmentFrame(palette, palette.panelAlt, top = true, bottom = false)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(copy.logs.uppercase(Locale.ROOT), color = palette.muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        ShareIconLabelButton(
                            label = copy.shareSelected,
                            palette = palette,
                            enabled = selectedDayNames.isNotEmpty() && !storageActionBusy &&
                                !configurationShareBusy,
                            width = 190.dp,
                            onClick = { onShareSelected(selectedDayNames) }
                        )
                        HudButton(
                            if (sortOldestFirst) copy.sortByName else copy.sortByDate,
                            palette,
                            primary = false,
                            enabled = snapshot.storageCacheAvailable && !storageSortBusy,
                            width = 180.dp,
                            onClick = { onSortOldestFirst(!sortOldestFirst) }
                        )
                    }
                }
                if (days.isEmpty()) {
                    AppSectionMessage(
                        if (!snapshot.storageCacheAvailable) coldStorageText else copy.storageNoDayFolders,
                        palette,
                        bottom = false
                    )
                } else {
                    LazyColumn(
                        state = dayScrollState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                    ) {
                        items(
                            count = days.size,
                            key = { index -> "storage-day-${days[index].name}" },
                            contentType = { "storage-day" }
                        ) { index ->
                            val day = days[index]
                            Box(
                                Modifier.fillMaxWidth()
                                    .then(if (day.name in selectedDays) Modifier.guideAnchor("example-day") else Modifier)
                                    .appSectionSegmentFrame(palette, palette.panel, top = false, bottom = false)
                                    .padding(start = 14.dp, end = 14.dp, top = 10.dp)
                            ) {
                                StorageDayRow(
                                    day = day,
                                    copy = copy,
                                    palette = palette,
                                    selected = selectedDays.contains(day.name),
                                    enabled = !storageSortBusy,
                                    onToggle = { onToggleDay(day.name) }
                                )
                            }
                        }
                    }
                }
                Box(
                    modifier = Modifier.fillMaxWidth().appSectionSegmentFrame(palette, palette.panel, top = false, bottom = true)
                        .padding(14.dp)
                ) {
                    HudButton(
                        if (snapshot.logcatRecording) copy.stopLogcat else copy.startLogcat,
                        palette,
                        primary = true,
                        enabled = !storageActionBusy && !logcatBusy && !logcatLocked,
                        width = 180.dp,
                        modifier = Modifier.align(Alignment.CenterStart).guideAnchor("log-actions")
                    ) {
                        if (snapshot.logcatRecording) onStopLogcat() else onStartLogcat()
                    }
                    HudButton(
                        copy.shareConfiguration,
                        palette,
                        primary = false,
                        enabled = !storageActionBusy && !configurationShareBusy,
                        width = 300.dp,
                        modifier = Modifier.align(Alignment.Center).guideAnchor("configuration"),
                        onClick = onShareConfiguration
                    )
                    HudButton(
                        copy.deleteSelected,
                        palette,
                        enabled = selectedDayNames.isNotEmpty() && !storageActionBusy,
                        primary = true,
                        width = 190.dp,
                        modifier = Modifier.align(Alignment.CenterEnd),
                        onClick = { onDeleteSelected(selectedDayNames) }
                    )
                }
            }
        }

        item(key = "navigation-log-folders") {
            Section(copy.navigationLogsFolder, palette, bodyPadding = 14.dp) {
                when {
                    !snapshot.storageCacheAvailable ->
                        CodeBlock(coldStorageText, palette, compact = true)
                    storageFolderBlocks.isEmpty() ->
                        CodeBlock(copy.storageNoDayFolders, palette, compact = true)
                    storageFolderBlocks.size == 1 -> {
                        val (_, label, path) = storageFolderBlocks.single()
                        CodeBlock("$label:\n$path", palette, compact = true)
                    }
                    else -> Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        storageFolderBlocks.forEach { (_, label, path) ->
                            CodeBlock(
                                "$label:\n$path",
                                palette,
                                compact = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PatchTab(
    copy: Copy,
    palette: Palette,
    scrollState: LazyListState,
    snapshot: MainActivity.ComposeSnapshot,
    actionPendingProfiles: Set<String>,
    onSelectFile: (String) -> Unit,
    onClear: (String) -> Unit,
    onCheck: (String) -> Unit,
    onPatch: (String) -> Unit,
    onRestore: (String) -> Unit
) {
    LazyPageSurface(copy.patchTab, copy.patchHint, palette, scrollState) {
        item(key = "patch-warning") {
            Section(copy.patchWarning, palette) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(copy.patchWarningText, color = palette.text, fontSize = 14.sp, lineHeight = 20.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(copy.patchRiskWarning, color = palette.yellow, fontSize = 14.sp, lineHeight = 20.sp)
                    Spacer(Modifier.height(8.dp))
                    RepositoryLink(palette)
                }
            }
        }

        item(key = "available-navigators") {
            Section(copy.availableNavigators, palette) {
                if (snapshot.patchRows.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 0.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                            .padding(18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(copy.noSupportedNavigators, color = palette.muted, fontSize = 14.sp)
                    }
                } else {
                    snapshot.patchRows.forEach { row ->
                        val operation = snapshot.patchOperations.firstOrNull {
                            it.profileId == row.profileId
                        }
                        val busy = actionPendingProfiles.contains(row.profileId)
                                || operation?.busy == true
                                || operation?.recoveryRequired == true
                        Divider(palette)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                                .guideAnchor("patch-${row.packageName}")
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                                .background(palette.field)
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(modifier = Modifier.width(245.dp)) {
                                Text(
                                    row.label,
                                    color = palette.text,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 17.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    row.packageName,
                                    color = palette.muted,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val version = if (row.externalSource) {
                                    row.sourceVersion
                                } else {
                                    row.installedVersion
                                }
                                if (version.isNotEmpty()) {
                                    Text("${copy.appVersion}: $version", color = palette.muted, fontSize = 12.sp)
                                }
                                Text(
                                    "${copy.patchSource}: ${if (row.externalSource) row.sourceName else copy.patchInstalledSource}",
                                    color = palette.muted,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            val componentStates = buildList {
                                add(copy.patchDirectChannel to row.directState)
                                if (row.gmsCoreLabel.isNotEmpty()) {
                                    add(patchSecondaryLabel(row, copy.language) to row.gmsCoreState)
                                }
                                add(patchOptionalLabel(row, copy.language) to row.optionalState)
                                if (row.alertLabel.isNotEmpty()) {
                                    add(patchAlertLabel(row, copy.language, copy) to row.alertState)
                                }
                                add(copy.patchMap to row.mapState)
                                if (row.profileId == "waze" &&
                                    row.sourceVersion.ifEmpty { row.installedVersion } == "5.25.0.1") {
                                    add(copy.language.choose("Аудіоканал", "Audio channel", "Аудиоканал") to row.audioState)
                                    add(copy.language.choose("Експорт маршруту", "Route export", "Экспорт маршрута") to row.exportState)
                                }
                            }
                            Row(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                BoxWithConstraints(modifier = Modifier.weight(1f)) {
                                    val chipWidth = minOf(
                                        240.dp,
                                        (maxWidth - 8.dp).coerceAtLeast(1.dp) / 2f
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        componentStates.chunked(2).forEach { rowStates ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                rowStates.forEach { (label, state) ->
                                                    PatchComponentChip(
                                                        label, state, copy, palette, chipWidth
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Column(
                                modifier = Modifier.width(550.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (row.externalSource) {
                                        SelectedPatchFileField(
                                            version = selectedPatchVersion(row),
                                            copy = copy,
                                            palette = palette,
                                            enabled = !busy,
                                            onClear = { onClear(row.profileId) }
                                        )
                                    } else {
                                        HudButton(
                                            copy.patchSelectFile,
                                            palette,
                                            enabled = !busy,
                                            width = 210.dp,
                                            onClick = { onSelectFile(row.profileId) }
                                        )
                                    }
                                    HudButton(
                                        copy.checkPatch,
                                        palette,
                                        enabled = !busy,
                                        width = 150.dp,
                                        onClick = { onCheck(row.profileId) }
                                    )
                                    HudButton(
                                        copy.applyPatch,
                                        palette,
                                        primary = true,
                                        enabled = (!busy && row.patchEnabled) ||
                                                (operation?.approvalRequired == true &&
                                                !actionPendingProfiles.contains(row.profileId)),
                                        width = 150.dp,
                                        onClick = { onPatch(row.profileId) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        snapshot.patchOperations.filter { it.recoveryRequired }.forEach { operation ->
            item(key = "patch-recovery-${operation.profileId}") {
                Section(copy.patchRecovery, palette) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            operation.detail,
                            color = palette.red,
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f)
                        )
                        HudButton(
                            copy.patchRestore,
                            palette,
                            primary = true,
                            enabled = !actionPendingProfiles.contains(operation.profileId),
                            width = 190.dp,
                            onClick = { onRestore(operation.profileId) }
                        )
                    }
                }
            }
        }

    }
}

private fun selectedPatchVersion(row: MainActivity.ComposeNavigatorPatchRow): String {
    if (row.sourceVersion.isNotEmpty()) return row.sourceVersion
    val match = Regex("\\d+(?:\\.\\d+){2,}").find(row.sourceName)
    return match?.value ?: row.sourceName.ifEmpty { "selected" }
}

private fun patchOptionalLabel(
    row: MainActivity.ComposeNavigatorPatchRow,
    language: Language
): String {
    if (row.profileId == "waze") {
        return language.choose("Стабільність", "Stability", "Стабильность")
    }
    return language.choose("Аудіоканал", row.optionalLabel, "Аудиоканал")
}

private fun patchSecondaryLabel(
    row: MainActivity.ComposeNavigatorPatchRow,
    language: Language
): String {
    if (row.profileId == "waze") {
        return language.choose("Смуги", "Lanes", "Полосы")
    }
    return row.gmsCoreLabel
}

private fun patchAlertLabel(
    row: MainActivity.ComposeNavigatorPatchRow,
    language: Language,
    copy: Copy
): String {
    if (row.profileId != "waze") return row.alertLabel
    return copy.patchWazeAlerts
}

@Composable
private fun PatchComponentChip(
    label: String,
    state: String,
    copy: Copy,
    palette: Palette,
    width: Dp
) {
    val stateCopy = when (state) {
        "PATCHABLE" -> copy.patchPatchable
        "PATCHED" -> copy.patchPatched
        "FAILED" -> copy.patchFailed
        "UNSUPPORTED" -> copy.patchUnsupported
        else -> copy.patchNotChecked
    }
    val kind = when (state) {
        "PATCHABLE" -> ChipKind.Yellow
        "PATCHED" -> ChipKind.Green
        "FAILED", "UNSUPPORTED" -> ChipKind.Red
        else -> ChipKind.Neutral
    }
    StatusChip("$label: $stateCopy", kind, palette, width = width)
}

private const val PARTIAL_MAP_DETAIL_PREFIX = "PARTIAL_MAP:"

private fun patchOperationDisplayDetail(detail: String, copy: Copy): Pair<String, String> {
    if (!detail.startsWith(PARTIAL_MAP_DETAIL_PREFIX)) return detail to ""
    val reason = detail.removePrefix(PARTIAL_MAP_DETAIL_PREFIX).trim()
    val summary = if (reason.isEmpty()) copy.patchPartialMap
    else "${copy.patchPartialMap}: $reason"
    val details = if (reason.isEmpty()) copy.patchPartialMap
    else "${copy.patchPartialMap}\n\n${copy.patchMap}: $reason"
    return summary to details
}

@Composable
private fun RepositoryLink(palette: Palette) {
    val uriHandler = LocalUriHandler.current
    Text(
        text = PROJECT_REPOSITORY_URL,
        color = palette.accent,
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clickable { uriHandler.openUri(PROJECT_REPOSITORY_URL) }
    )
}

@Composable
private fun SelectedPatchFileField(
    version: String,
    copy: Copy,
    palette: Palette,
    enabled: Boolean,
    onClear: () -> Unit
) {
    Row(
        modifier = Modifier
            .width(210.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
            .background(palette.panelAlt),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = version,
            color = palette.text,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 11.dp)
        )
        HudIconButton(
            icon = android.R.drawable.ic_menu_close_clear_cancel,
            contentDescription = copy.patchClearSelection,
            palette = palette,
            tint = palette.muted,
            enabled = enabled,
            modifier = Modifier.width(40.dp).height(44.dp),
            onClick = onClear
        )
    }
}

@Composable
private fun PatchFileSelectionOverlay(
    copy: Copy,
    palette: Palette,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(620.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = highlightPatchSelectionText(copy.patchSelectFileTitle, copy.language, palette.yellow),
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = highlightPatchSelectionText(copy.patchSelectFileText, copy.language, palette.yellow),
                color = palette.text,
                fontSize = 15.sp,
                lineHeight = 21.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
            ) {
                HudButton(copy.patchConfirmOk, palette, primary = true, width = 138.dp, onClick = onConfirm)
                HudButton(copy.patchConfirmCancel, palette, width = 138.dp, onClick = onDismiss)
            }
        }
    }
}

@Composable
private fun PatchFileErrorOverlay(
    copy: Copy,
    palette: Palette,
    message: String,
    onClose: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(copy.patchSelectionErrorText, color = palette.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(message, color = palette.text, fontSize = 15.sp, lineHeight = 21.sp)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HudButton(copy.updateClose, palette, primary = true, width = 138.dp, onClick = onClose)
            }
        }
    }
}

private fun highlightPatchSelectionText(
    text: String,
    language: Language,
    highlight: Color
) = buildAnnotatedString {
    append(text)
    val words = when (language) {
        Language.Ua -> listOf("іншу", "замінить")
        Language.En -> listOf("another", "replace")
        Language.Ru -> listOf("другую", "заменит")
    }
    words.forEach { word ->
        var start = text.indexOf(word)
        while (start >= 0) {
            addStyle(SpanStyle(color = highlight), start, start + word.length)
            start = text.indexOf(word, start + word.length)
        }
    }
}

@Composable
private fun NavigatorAssetConfirmOverlay(
    copy: Copy,
    palette: Palette,
    asset: NavigatorAssetManager.AssetSnapshot,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(620.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                copy.navigatorAssetConfirmTitle.replace("%s", asset.label),
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                copy.navigatorAssetConfirmText,
                color = palette.yellow,
                fontSize = 15.sp,
                lineHeight = 21.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                HudButton(copy.navigatorAssetConfirmCancel, palette, onClick = onDismiss)
                Spacer(Modifier.width(10.dp))
                HudButton(
                    copy.navigatorAssetConfirmOk,
                    palette,
                    primary = true,
                    onClick = onConfirm
                )
            }
        }
    }
}

private fun navigatorAssetErrorReason(copy: Copy, category: String): String = when (category) {
    NavigatorAssetManager.ERROR_NETWORK -> copy.navigatorAssetErrorNetwork
    NavigatorAssetManager.ERROR_STORAGE -> copy.navigatorAssetErrorStorage
    NavigatorAssetManager.ERROR_MISSING_OPERATION -> copy.navigatorAssetErrorMissingFile
    NavigatorAssetManager.ERROR_INVALID_APK -> copy.navigatorAssetErrorInvalidApk
    NavigatorAssetManager.ERROR_INTEGRITY -> copy.navigatorAssetErrorIntegrity
    else -> copy.navigatorAssetErrorSystem
}

@Composable
private fun NavigatorAssetErrorOverlay(
    copy: Copy,
    palette: Palette,
    asset: NavigatorAssetManager.AssetSnapshot,
    onClose: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(560.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                copy.navigatorAssetErrorTitle,
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "${copy.navigatorAssetErrorNavigator}: ${asset.label}",
                    color = palette.text,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
                Text(
                    "${copy.navigatorAssetErrorVersion}: ${asset.versionName}",
                    color = palette.text,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
                Text(
                    navigatorAssetErrorReason(copy, asset.errorCategory),
                    color = palette.red,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                HudButton(
                    copy.updateClose,
                    palette,
                    primary = true,
                    width = 138.dp,
                    onClick = onClose
                )
            }
        }
    }
}

@Composable
private fun PatchConfirmOverlay(
    copy: Copy,
    palette: Palette,
    navigator: String,
    destructive: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.dark) 0.48f else 0.32f)),
        contentAlignment = Alignment.Center
    ) {
        ModalInputBlocker()
        Column(
            modifier = Modifier
                .width(620.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                copy.patchConfirmTitle.replace("%s", navigator),
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    if (destructive) copy.patchConfirmText else copy.language.choose(
                        "Патч буде встановлено як оновлення. Дані навігатора буде збережено.",
                        "The patch will be installed as an update. Navigation app data will be preserved.",
                        "Патч будет установлен как обновление. Данные навигатора будут сохранены."),
                    color = palette.text,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
                Text(copy.patchRiskWarning, color = palette.yellow, fontSize = 15.sp, lineHeight = 21.sp)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
            ) {
                HudButton(copy.patchConfirmOk, palette, primary = true, width = 138.dp, onClick = onConfirm)
                HudButton(copy.patchConfirmCancel, palette, width = 138.dp, onClick = onDismiss)
            }
        }
    }
}

private fun patchProgressTitle(
    operation: MainActivity.ComposePatchOperation,
    copy: Copy
): String {
    return if (operation.kind == "CHECK" || operation.kind == "SELECT") {
        copy.language.choose("Перевірка сумісності навігатора для патчу",
            "Checking navigator compatibility for patching",
            "Проверка совместимости навигатора для патча")
    } else {
        copy.patchProgress
    }
}

private fun patchStepLabel(
    operation: MainActivity.ComposePatchOperation,
    language: Language
): String {
    val step = when (operation.kind) {
        "CHECK" -> when (operation.phase) {
            "COPYING" -> 1 to 3
            "VERIFYING" -> 2 to 3
            "SCANNING" -> 3 to 3
            else -> null
        }
        "PATCH" -> when (operation.phase) {
            "COPYING" -> 1 to 6
            "VERIFYING" -> 2 to 6
            "SCANNING" -> 3 to 6
            "PATCHING" -> 4 to 6
            "SIGNING" -> 5 to 6
            "OUTPUT_VERIFY" -> 6 to 6
            else -> null
        }
        else -> null
    }
    val label = patchPhaseLabel(operation.phase, language)
    return if (step == null) label else "(${step.first}/${step.second}) $label"
}

private fun patchPhaseLabel(phase: String, language: Language): String {
    if (language != Language.En) {
        return when (phase) {
            "COPYING" -> language.choose("Копіювання застосунку", "", "Копирование приложения")
            "VERIFYING" -> language.choose("Перевірка пакета", "", "Проверка пакета")
            "SCANNING" -> language.choose("Перевірка сумісності", "", "Проверка совместимости")
            "PATCHING" -> language.choose("Застосування патчу", "", "Применение патча")
            "REPACKING" -> language.choose("Перепакування APK", "", "Перепаковка APK")
            "SIGNING" -> language.choose("Підпис APK", "", "Подпись APK")
            "OUTPUT_VERIFY" -> language.choose("Перевірка результату", "", "Проверка результата")
            "INSTALLED_VERIFY" -> language.choose("Перевірка встановленого APK", "", "Проверка установленного APK")
            "READY_TO_INSTALL" -> language.choose("Очікування черги встановлення", "", "Ожидание очереди установки")
            "AWAITING_PERMISSION" -> language.choose("Очікування дозволу", "", "Ожидание разрешения")
            "CANCEL_REQUESTED" -> language.choose("Зупинка операції", "", "Остановка операции")
            "INSTALL_PREPARING" -> language.choose("Підготовка системного інсталятора", "", "Подготовка системного установщика")
            "COMMITTING" -> language.choose("Передавання APK системному інсталятору", "", "Передача APK системному установщику")
            "UNINSTALL_REQUESTED" -> language.choose("Очікування видалення", "", "Ожидание удаления")
            "INSTALL_REQUESTED" -> language.choose("Очікування встановлення", "", "Ожидание установки")
            "RECOVERY_REQUIRED" -> language.choose("Потрібне відновлення", "", "Требуется восстановление")
            "FAILED" -> language.choose("Помилка", "", "Ошибка")
            "CANCELLED" -> language.choose("Скасовано", "", "Отменено")
            "VERIFIED" -> language.choose("Перевірено", "", "Проверено")
            else -> language.choose("Підготовка операції", "", "Подготовка операции")
        }
    }
    return when (phase) {
        "COPYING" -> "Copying application"
        "VERIFYING" -> "Verifying package"
        "SCANNING" -> "Checking compatibility"
        "PATCHING" -> "Applying patch"
        "REPACKING" -> "Repacking APK"
        "SIGNING" -> "Signing APK"
        "OUTPUT_VERIFY" -> "Verifying result"
        "INSTALLED_VERIFY" -> "Verifying installed APK"
        "READY_TO_INSTALL" -> "Waiting in install queue"
        "AWAITING_PERMISSION" -> "Waiting for permission"
        "CANCEL_REQUESTED" -> "Stopping operation"
        "INSTALL_PREPARING" -> "Preparing Android installer"
        "COMMITTING" -> "Submitting APK to Android installer"
        "UNINSTALL_REQUESTED" -> "Waiting for removal"
        "INSTALL_REQUESTED" -> "Waiting for installation"
        "RECOVERY_REQUIRED" -> "Recovery required"
        "FAILED" -> "Failed"
        "CANCELLED" -> "Cancelled"
        "VERIFIED" -> "Verified"
        else -> phase.lowercase(Locale.ROOT).replace('_', ' ')
    }
}

@Composable
//renders a disabled value field for values that must be committed through a separate action.
private fun ReadOnlyValueField(
    label: String,
    value: String,
    palette: Palette,
    modifier: Modifier = Modifier
) {
    Column(modifier) {
        Text(
            label,
            color = palette.muted,
            fontWeight = FontWeight.SemiBold,
            fontSize = 13.sp,
            modifier = Modifier.fillMaxWidth(),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        Spacer(Modifier.height(5.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .clip(RoundedCornerShape(7.dp))
                .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                .background(palette.field),
            contentAlignment = Alignment.Center
        ) {
            Text(value, color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
//guards storage-limit selection with a real draggable control and no zero-weight endpoint layout.
private fun StorageLimitSlider(
    limit: Int,
    palette: Palette,
    onLimit: (Int) -> Unit
) {
    val coerced = limit.coerceIn(1, 10)
    Slider(
        value = coerced.toFloat(),
        onValueChange = { onLimit(storageLimitFromSliderValue(it)) },
        valueRange = 1f..10f,
        steps = 8,
        colors = SliderDefaults.colors(
            thumbColor = if (palette.dark) Color(0xFFD9ECFF) else Color.White,
            activeTrackColor = palette.accent,
            inactiveTrackColor = palette.disabled
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
    )
}

//guards persisted storage limit from drag/tap float noise before it reaches prefs.
private fun storageLimitFromSliderValue(value: Float): Int =
    value.roundToInt().coerceIn(1, 10)

@Composable
private fun DashboardPercentRow(
    title: String,
    hint: String,
    percent: Int,
    minPercent: Int,
    maxPercent: Int,
    palette: Palette,
    onPercent: (Int) -> Unit
) {
    val coerced = percent.coerceIn(minPercent, maxPercent)
    var sliderValue by remember(coerced) { mutableStateOf(coerced.toFloat()) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                color = palette.text,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                "${sliderValue.roundToInt()}%",
                color = palette.text,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp
            )
        }
        Text(rowExplanation(hint), color = palette.muted, fontSize = 13.sp)
        Slider(
            value = sliderValue,
            onValueChange = { sliderValue = it.coerceIn(minPercent.toFloat(), maxPercent.toFloat()) },
            onValueChangeFinished = {
                val next = sliderValue.roundToInt().coerceIn(minPercent, maxPercent)
                sliderValue = next.toFloat()
                onPercent(next)
            },
            valueRange = minPercent.toFloat()..maxPercent.toFloat(),
            steps = (maxPercent - minPercent) - 1,
            colors = SliderDefaults.colors(
                thumbColor = if (palette.dark) Color(0xFFD9ECFF) else Color.White,
                activeTrackColor = palette.accent,
                inactiveTrackColor = palette.disabled
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
        )
    }
}

@Composable
private fun MapGeometryRow(
    title: String,
    hint: String,
    value: Float,
    minimum: Int,
    maximum: Int,
    palette: Palette,
    enabled: Boolean,
    showTicks: Boolean,
    suffix: String = "",
    onValueChange: (Float) -> Unit
) {
    MapNumberLine(title, hint, value, minimum..maximum, suffix, palette, enabled, showTicks) {
        onValueChange(it)
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun StorageDayRow(
    day: MainActivity.ComposeStorageDay,
    copy: Copy,
    palette: Palette,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    val press = rememberPressFeedback(enabled)
    val baseBackground = if (selected) palette.active else palette.panelAlt
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, if (selected) palette.accent else palette.border, RoundedCornerShape(8.dp))
            .background(pressBackground(baseBackground, palette, press.pressed))
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onToggle
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(day.name, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(
                "${copy.created}: ${day.createdLabel}  •  ${day.sessions} ${sessionLabel(day.sessions, copy)}  •  ${storageLocationLabel(day, copy)}",
                color = palette.muted,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp
            )
        }
        Spacer(Modifier.width(12.dp))
        Pill(formatBytes(day.bytes, copy), palette.muted, palette.disabled)
        if (day.active) {
            Spacer(Modifier.width(8.dp))
            Pill(copy.activeToday, palette.green, palette.greenSoft)
        }
        Spacer(Modifier.width(8.dp))
        Pill(
            if (selected) copy.folderSelected else copy.folderNotSelected,
            if (selected) palette.accent else palette.muted,
            if (selected) palette.active else palette.disabled
        )
    }
}

private fun storageLocationLabel(day: MainActivity.ComposeStorageDay, copy: Copy): String = when {
    day.hasPublicStorage && day.hasPrivateStorage -> copy.bothStorageLocations.lowercase(Locale.ROOT)
    day.hasPublicStorage -> copy.publicStorageLocation.lowercase(Locale.ROOT)
    else -> copy.privateStorageLocation.lowercase(Locale.ROOT)
}

@Composable
//keeps HUD checks on the shared runtime snapshot; the worker owns cadence and payload sends.
private fun HudCheckTab(
    copy: Copy,
    palette: Palette,
    scrollState: LazyListState,
    snapshot: MainActivity.ComposeSnapshot,
    activity: MainActivity,
    runAction: (() -> Unit) -> Unit
) {
    val state = snapshot.hudCheck
    val shanghai = if (LocalGuideFocus.current == null) snapshot.shanghai else remember { ShanghaiTestState() }
    val shanghaiBusy = shanghai.isBusy()
    val ukrainian = snapshot.uaLanguage
    val language = copy.language
    val statusText = if (state.running) copy.hudCheckRunning else copy.hudCheckStopped
    val deliveryStatus = snapshot.hudCheckStatus.trim()
    val statusIsError = deliveryStatus.contains("error", ignoreCase = true)
        || deliveryStatus.contains("failed", ignoreCase = true)
        || deliveryStatus.contains("помил", ignoreCase = true)
        || deliveryStatus.contains("ошиб", ignoreCase = true)
    val statusColor = when {
        statusIsError -> palette.red to palette.redSoft
        state.running -> palette.green to palette.greenSoft
        else -> palette.muted to palette.disabled
    }
    fun step(field: HudCheckState.Field, delta: Int) =
        runAction { activity.composeHudCheckStep(field, delta) }

    LazyPageSurface(
        title = copy.hudCheck,
        hint = copy.hudCheckHint,
        palette = palette,
        state = scrollState,
        itemSpacing = if (state.mode == HudCheckState.Mode.SHANGHAI) 6.dp else 10.dp,
        headerAction = {
            if (state.mode != HudCheckState.Mode.SHANGHAI) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Pill(statusText, statusColor.first, statusColor.second)
                    HudButton(
                        if (state.running) copy.hudCheckStop else copy.hudCheckStart,
                        palette,
                        primary = true,
                        width = 180.dp,
                        modifier = Modifier.height(36.dp)
                    ) { runAction { activity.composeHudCheckToggleRunning() } }
                }
            }
        }
    ) {
        item(key = "hud-check-mode") {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
                HudCheckModeTile(
                    copy.basicOutput,
                    copy.basicOutputHint,
                    state.mode == HudCheckState.Mode.BASIC,
                    palette,
                    Modifier.weight(1f).guideAnchor("basic"),
                    enabled = !shanghaiBusy
                ) { runAction { activity.composeHudCheckSelectMode(HudCheckState.Mode.BASIC) } }
                HudCheckModeTile(
                    copy.extendedOutput,
                    copy.extendedOutputHint,
                    state.mode == HudCheckState.Mode.EXTENDED,
                    palette,
                    Modifier.weight(1f).guideAnchor("extended"),
                    enabled = !shanghaiBusy
                ) { runAction { activity.composeHudCheckSelectMode(HudCheckState.Mode.EXTENDED) } }
                HudCheckModeTile(
                    language.choose("Тест у Шанхаї", "Shanghai test", "Тест в Шанхае"),
                    language.choose(
                        "Штатна навігація · маршрут із підміною GPS",
                        "Stock navigation · mock GPS route",
                        "Штатная навигация · маршрут с подменой GPS"
                    ),
                    state.mode == HudCheckState.Mode.SHANGHAI,
                    palette,
                    Modifier.weight(1f).guideAnchor("shanghai"),
                    enabled = !shanghaiBusy
                ) { runAction { activity.composeHudCheckSelectMode(HudCheckState.Mode.SHANGHAI) } }
            }
        }
        if (state.mode != HudCheckState.Mode.SHANGHAI) {
            item(key = "hud-check-status") {
                if (deliveryStatus.isNotBlank()) {
                    Text(
                        deliveryStatus,
                        color = if (statusIsError) palette.red else palette.muted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            item(key = "hud-check-shared-settings") {
                HudCheckSharedSettings(state, activity, language, palette, runAction)
            }
        }
        if (state.mode == HudCheckState.Mode.BASIC && !state.isDenzaOem()) {
            item(key = "hud-check-basic") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                        .background(palette.panel)
                ) {
                    HudCheckRow(copy.checkManeuvers, copy.checkManeuversHint,
                        localizeHudCheckLabel(state.maneuverLabel(ukrainian), language), palette,
                        onPrevious = { step(HudCheckState.Field.MANEUVER, -1) },
                        onNext = { step(HudCheckState.Field.MANEUVER, 1) },
                        option = {
                            OutputImageChoice(
                                bitmap = state.effectiveManeuverBitmap(),
                                stockText = copy.stockImage,
                                bitmapText = copy.bitmapImage,
                                palette = palette,
                                enabled = state.format == HudCheckState.Format.NO_PNG
                            ) { runAction { activity.composeHudCheckSetManeuverBitmap(it) } }
                        })
                    Divider(palette)
                    HudCheckRow(copy.checkLanes, copy.checkLanesHint, state.lanes(), palette, monospace = true,
                        onPrevious = { step(HudCheckState.Field.LANES, -1) },
                        onNext = { step(HudCheckState.Field.LANES, 1) },
                        option = {
                            OutputImageChoice(
                                bitmap = state.effectiveLaneBitmap(),
                                stockText = copy.stockImage,
                                bitmapText = copy.bitmapImage,
                                palette = palette,
                                enabled = state.format == HudCheckState.Format.NO_PNG
                            ) { runAction { activity.composeHudCheckSetLaneBitmap(it) } }
                        })
                    Divider(palette)
                    HudCheckRow(copy.distanceMeters, copy.checkDistanceHint, state.distance().toString(), palette,
                        onPrevious = { step(HudCheckState.Field.DISTANCE, -1) },
                        onNext = { step(HudCheckState.Field.DISTANCE, 1) })
                    Divider(palette)
                    HudCheckRow(copy.streetText, copy.checkStreetHint, state.effectiveStreet(), palette,
                        onPrevious = { step(HudCheckState.Field.STREET, -1) },
                        onNext = { step(HudCheckState.Field.STREET, 1) },
                        option = {
                            CompactSwitchBox(
                                label = copy.checkTransliteration,
                                checked = state.transliterate,
                                palette = palette,
                                width = 230.dp
                            ) { runAction { activity.composeHudCheckSetTransliterate(it) } }
                        })
                    Divider(palette)
                    StreetTestFieldControls(state, activity, runAction, language, palette, enabled = !shanghaiBusy)
                    Divider(palette)
                    HudCheckRow(copy.checkTrafficLight, copy.checkTrafficLightHint,
                        localizeHudCheckLabel(state.trafficLightLabel(ukrainian), language), palette,
                        onPrevious = { step(HudCheckState.Field.TRAFFIC_LIGHT, -1) },
                        onNext = { step(HudCheckState.Field.TRAFFIC_LIGHT, 1) })
                }
            }
        } else if (state.mode == HudCheckState.Mode.EXTENDED && !state.isDenzaOem()) {
            val extendedHud = state.toHudState()
            val livePipeline = state.isLivePipelineCheck()
            val legacyGeometry = state.isGeometryCheck()
            val geometryCard = (livePipeline && state.format != HudCheckState.Format.D) || legacyGeometry
            val liveGeometry = if (livePipeline) state.liveGeometry() else null
            val selectedLabel = if (livePipeline && language == Language.Ru) {
                state.extendedLabelRussian()
            } else localizeHudCheckLabel(state.extendedLabel(ukrainian), language)
            val liveFrameForBaseline = if (livePipeline) state.liveFrame() else null
            val liveExitForBaseline = liveFrameForBaseline?.roundaboutExit
            val baselineManeuverLabel = if (!livePipeline) localizeHudCheckLabel(state.maneuverLabel(ukrainian), language) else when {
                liveExitForBaseline != null && liveExitForBaseline.hasDirection() -> {
                    val direction = when (liveExitForBaseline.direction.name) {
                        "LEFT" -> language.choose("ліворуч", "left", "налево")
                        "RIGHT" -> language.choose("праворуч", "right", "направо")
                        "STRAIGHT" -> language.choose("прямо", "straight", "прямо")
                        else -> liveExitForBaseline.direction.name.lowercase()
                    }
                    language.choose("Коло · $direction", "Roundabout · $direction", "Круг · $direction")
                }
                liveFrameForBaseline?.amapManeuver == 2 -> language.choose("Ліворуч", "Left", "Налево")
                liveFrameForBaseline?.amapManeuver == 3 -> language.choose("Праворуч", "Right", "Направо")
                else -> language.choose("Прямо", "Straight", "Прямо")
            }
            val listChannel = language.choose("список", "list", "список")
            val omittedChannel = language.choose("відсутнє", "omitted", "отсутствует")
            val roadInfoLaneOmitted = if (state.format == HudCheckState.Format.D) language.choose(
                "RoadInfo: поля смуг відсутні",
                "RoadInfo: lane fields omitted",
                "RoadInfo: поля полос отсутствуют"
            ) else language.choose(
                "RoadInfo: f7 відсутнє",
                "RoadInfo: f7 omitted",
                "RoadInfo: f7 отсутствует"
            )
            val maneuverBitmap = state.effectiveManeuverBitmap()
            val laneBitmap = state.effectiveLaneBitmap()
            val maneuverChannel = when {
                maneuverBitmap -> copy.bitmapImage
                state.format == HudCheckState.Format.B || state.format == HudCheckState.Format.C -> listChannel
                else -> copy.stockImage
            }
            val laneChannel = when {
                laneBitmap -> copy.bitmapImage
                state.format == HudCheckState.Format.C -> listChannel
                state.format != HudCheckState.Format.NO_PNG -> roadInfoLaneOmitted
                else -> copy.stockImage
            }
            val pngSource = when {
                maneuverBitmap -> "PNG ${extendedHud.turnBitmapId}"
                state.format == HudCheckState.Format.B || state.format == HudCheckState.Format.C -> listChannel
                else -> omittedChannel
            }
            val nativeCode = state.liveNativeManeuver().toString()
            val baselineManeuver = "$baselineManeuverLabel · $maneuverChannel"
            val inheritedFormat = hudCheckFormatLabel(state.format, language)
            val inheritedCodeTable = hudCheckCodeTableLabel(state.effectiveCodeTable())
            val geometryHeading = liveGeometry?.heading
                ?: if (legacyGeometry) HudCheckGeometry.heading(state.extendedIndex) else 0.0
            val geometryName = liveGeometry?.name ?: "straight"
            val geometryNameLabel = when (geometryName) {
                "left" -> language.choose("ліворуч", "left", "налево")
                "right" -> language.choose("праворуч", "right", "направо")
                else -> language.choose("прямо", "straight", "прямо")
            }
            val geometryMetadata = if (livePipeline && liveGeometry != null) {
                val frame = state.liveFrame()
                val exit = frame?.roundaboutExit
                val exitLabel = if (exit != null && exit.hasDirection()) {
                    val direction = when (exit.direction.name) {
                        "LEFT" -> language.choose("ліворуч", "left", "налево")
                        "RIGHT" -> language.choose("праворуч", "right", "направо")
                        "STRAIGHT" -> language.choose("прямо", "straight", "прямо")
                        else -> exit.direction.name.lowercase()
                    }
                    language.choose(" · виїзд $direction", " · exit $direction", " · съезд $direction")
                } else ""
                if (state.format == HudCheckState.Format.D) {
                    language.choose(
                        "RoadInfo: базовий кадр без AR-полів · f28: $nativeCode\nAMap: ${frame?.amapManeuver} · піктограма TBT: ${frame?.amapBroadcastManeuver} · f8: $pngSource · джерело HUD_CHECK$exitLabel",
                        "RoadInfo: base frame omits AR fields · f28: $nativeCode\nAMap: ${frame?.amapManeuver} · TBT broadcast icon: ${frame?.amapBroadcastManeuver} · f8: $pngSource · source HUD_CHECK$exitLabel",
                        "RoadInfo: базовый кадр без AR-полей · f28: $nativeCode\nAMap: ${frame?.amapManeuver} · значок TBT: ${frame?.amapBroadcastManeuver} · f8: $pngSource · источник HUD_CHECK$exitLabel"
                    )
                } else {
                    language.choose(
                        "f19: ${liveGeometry.longitude} · f20: ${liveGeometry.latitude} · f28: $nativeCode · f31: [] · f32: ${liveGeometry.heading}° · геометрія: $geometryNameLabel\nAMap: ${frame?.amapManeuver} · піктограма TBT: ${frame?.amapBroadcastManeuver} · f8: $pngSource · джерело HUD_CHECK$exitLabel",
                        "f19: ${liveGeometry.longitude} · f20: ${liveGeometry.latitude} · f28: $nativeCode · f31: [] · f32: ${liveGeometry.heading}° · geometry: $geometryNameLabel\nAMap: ${frame?.amapManeuver} · TBT broadcast icon: ${frame?.amapBroadcastManeuver} · f8: $pngSource · source HUD_CHECK$exitLabel",
                        "f19: ${liveGeometry.longitude} · f20: ${liveGeometry.latitude} · f28: $nativeCode · f31: [] · f32: ${liveGeometry.heading}° · геометрия: $geometryNameLabel\nAMap: ${frame?.amapManeuver} · значок TBT: ${frame?.amapBroadcastManeuver} · f8: $pngSource · источник HUD_CHECK$exitLabel"
                    )
                }
            } else if (legacyGeometry) {
                language.choose(
                    "f19: ${HudCheckGeometry.LONGITUDE} · f20: ${HudCheckGeometry.LATITUDE} · f28: $nativeCode · f8: $pngSource · f31: [] · f32: $geometryHeading°",
                    "f19: ${HudCheckGeometry.LONGITUDE} · f20: ${HudCheckGeometry.LATITUDE} · f28: $nativeCode · f8: $pngSource · f31: [] · f32: $geometryHeading°",
                    "f19: ${HudCheckGeometry.LONGITUDE} · f20: ${HudCheckGeometry.LATITUDE} · f28: $nativeCode · f8: $pngSource · f31: [] · f32: $geometryHeading°"
                )
            } else ""
            item(key = "hud-check-baseline") {
                Section(
                    "${copy.checkBaseline} · $inheritedFormat · $inheritedCodeTable",
                    palette,
                    bodyPadding = 10.dp,
                    headerVerticalPadding = 6.dp
                ) {
                    val baseline = listOf(
                        copy.checkManeuvers to "$baselineManeuver · f28 $nativeCode",
                        copy.checkLanes to "${state.lanes()} · $laneChannel",
                        copy.distanceMeters to extendedHud.distanceToIntersection.toString(),
                        copy.streetText to extendedHud.roadName,
                        copy.checkTrafficLight to localizeHudCheckLabel(state.trafficLightLabel(ukrainian), language)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                        baseline.forEach { (title, value) ->
                            Column(Modifier.weight(1f)) {
                                Text(title, color = palette.muted, fontSize = 13.sp)
                                Spacer(Modifier.height(4.dp))
                                Text(value, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            }
                        }
                    }
                    if (geometryCard) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            geometryMetadata,
                            color = palette.muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp
                        )
                    }
                }
            }
            item(key = "hud-check-extended") {
                Section(copy.currentField, palette, bodyPadding = 10.dp, headerVerticalPadding = 6.dp) {
                    if (!HudCheckChannelPolicy.supportsExtendedStage(state)) {
                        Text(
                            language.choose(
                                "Цей етап не передається вибраним каналом",
                                "This stage is not transmitted by the selected channel",
                                "Этот этап не передаётся выбранным каналом"
                            ),
                            color = palette.yellow,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.weight(1f)) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth(if (geometryCard) 1f else 0.7f)
                                    .heightIn(min = 100.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(palette.field)
                                    .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                                    .padding(if (geometryCard) 8.dp else 12.dp),
                                verticalArrangement = Arrangement.Center
                            ) {
                                if (geometryCard) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(selectedLabel, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                                        Text("f32: ${geometryHeading}°", color = palette.accent,
                                            fontFamily = FontFamily.Monospace, fontSize = 16.sp)
                                    }
                                    Text(state.extendedField(), color = palette.muted,
                                        fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                                    Spacer(Modifier.height(4.dp))
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        state.extendedValue().lines().chunked(4).forEachIndexed { column, points ->
                                            Column(Modifier.weight(1f)) {
                                                points.forEachIndexed { row, point ->
                                                    Text(
                                                        if (state.extendedValue() == "[]") point else "${column * 4 + row + 1}. $point",
                                                        color = palette.accent, fontFamily = FontFamily.Monospace,
                                                        fontSize = 12.sp, lineHeight = 16.sp
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                Text(selectedLabel, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                                Text(state.extendedField(), color = palette.muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                                Spacer(Modifier.height(8.dp))
                                Text(state.extendedValue(), color = palette.accent, fontFamily = FontFamily.Monospace, fontSize = 20.sp)
                                }
                            }
                        }
                        Column(Modifier.width(280.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            CompactSwitchBox(
                                label = if (state.automatic) copy.checkAutomatic else copy.checkManualCycle,
                                checked = state.automatic,
                                palette = palette,
                                width = 280.dp
                            ) { runAction { activity.composeHudCheckSetAutomatic(it) } }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                HudChevronButton(
                                    direction = ChevronDirection.Left,
                                    contentDescription = copy.previous,
                                    palette = palette,
                                    enabled = !state.automatic
                                ) { runAction { activity.composeHudCheckStepExtended(-1) } }
                                Text(
                                    "${state.extendedIndex + 1} / ${HudCheckState.extendedCount()}",
                                    color = palette.text,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 15.sp,
                                    modifier = Modifier.weight(1f),
                                    textAlign = TextAlign.Center
                                )
                                HudChevronButton(
                                    direction = ChevronDirection.Right,
                                    contentDescription = copy.next,
                                    palette = palette,
                                    enabled = !state.automatic
                                ) { runAction { activity.composeHudCheckStepExtended(1) } }
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (livePipeline && state.automatic) language.choose(
                            "Кожен наскрізний сценарій триває 10 секунд · передавання 1 Гц",
                            "Each live pipeline scenario lasts 10 seconds · transmission rate: 1 Hz",
                            "Каждый потоковый сценарий длится 10 секунд · передача 1 Гц"
                        ) else if (legacyGeometry && state.automatic) language.choose(
                            "Кожен етап перевірки геометрії — 10 секунд · частота передачі — 1 Гц",
                            "Each geometry stage lasts 10 seconds · transmission rate: 1 Hz",
                            "Каждый этап проверки геометрии — 10 секунд · частота передачи — 1 Гц"
                        ) else if (state.automatic) copy.checkCycle else copy.checkManualCycleHint,
                        color = palette.text,
                        fontSize = 13.sp
                    )
                    Text(if (livePipeline) language.choose(
                        "Маневр, дистанція, штатна іконка, смуги та геометрія проходять через той самий форматтер Direct TBT · координати схематичні · GPS не змінюється",
                        "Maneuver, distance, stock icon, lanes and geometry use the same Direct TBT formatter · coordinates are schematic · GPS stays unchanged",
                        "Манёвр, дистанция, штатная иконка, полосы и геометрия проходят через тот же форматтер Direct TBT · координаты схематичные · GPS не меняется"
                    ) else if (legacyGeometry) language.choose(
                        "Змінюється лише геометрія f30 · курс f32 та координати незмінні · GPS не змінюється",
                        "Only geometry f30 changes · heading f32 and position stay fixed · GPS stays unchanged",
                        "Меняется только геометрия f30 · курс f32 и координаты неизменны · GPS не меняется"
                    ) else copy.checkExtendedNotice, color = palette.muted, fontSize = 13.sp)
                }
            }
        } else if (state.mode == HudCheckState.Mode.SHANGHAI) {
            item(key = "hud-check-shanghai") {
                ShanghaiTestSection(
                    state = shanghai,
                    copy = copy,
                    palette = palette,
                    onStart = { runAction { activity.composeShanghaiStart() } },
                    onStop = { runAction { activity.composeShanghaiStop() } },
                    onReset = { runAction { activity.composeShanghaiResetMockGps() } }
                )
            }
        }
    }
}

@Composable
private fun ShanghaiTestSection(
    state: ShanghaiTestState,
    copy: Copy,
    palette: Palette,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onReset: () -> Unit
) {
    val language = copy.language
    val duration = language.choose("4 хв 55 сек", "4 min 55 sec", "4 мин 55 сек")
    val elapsedSeconds = state.elapsedSeconds.coerceIn(0, ShanghaiTestState.DURATION_SECONDS)
    val progress = state.progress().toFloat().coerceIn(0f, 1f)
    val phaseText = when (state.phase) {
        ShanghaiTestState.Phase.IDLE -> language.choose("Готовий до запуску", "Ready to start", "Готов к запуску")
        ShanghaiTestState.Phase.STARTING -> language.choose("Запуск тесту", "Starting the test", "Запуск теста")
        ShanghaiTestState.Phase.PREPARING -> {
            val remaining = (ShanghaiTestState.PREPARATION_SECONDS - elapsedSeconds).coerceAtLeast(0)
            language.choose(
                "Рух почнеться через $remaining с",
                "Drive starts in $remaining s",
                "Движение начнётся через $remaining с"
            )
        }
        ShanghaiTestState.Phase.DRIVING -> language.choose("Поїздка маршрутом", "Driving the route", "Поездка по маршруту")
        ShanghaiTestState.Phase.FINISHING -> language.choose("Завершення", "Finishing", "Завершение")
        ShanghaiTestState.Phase.COMPLETED -> language.choose("Завершено", "Completed", "Завершено")
        ShanghaiTestState.Phase.STOPPED -> if (state.captureStatus == ShanghaiTestState.CaptureStatus.NOT_STARTED) {
            language.choose("Підміну GPS скинуто", "GPS mock reset", "Подмена GPS сброшена")
        } else language.choose("Завершено достроково", "Stopped early", "Завершено досрочно")
        ShanghaiTestState.Phase.ERROR -> language.choose("Помилка тесту", "Test error", "Ошибка теста")
        ShanghaiTestState.Phase.RECOVERING -> language.choose("Відновлення GPS", "Restoring GPS", "Восстановление GPS")
    }
    val statusColors = when {
        state.phase == ShanghaiTestState.Phase.ERROR -> palette.red to palette.redSoft
        state.isBusy() -> palette.green to palette.greenSoft
        state.cleanupPending -> palette.yellow to palette.yellowSoft
        else -> palette.muted to palette.disabled
    }

    val footerStatus = state.footerStatus()
    val footerColor = when (footerStatus) {
        ShanghaiTestState.FooterStatus.CLEANUP_PENDING,
        ShanghaiTestState.FooterStatus.PARTIAL -> palette.yellow
        ShanghaiTestState.FooterStatus.FAILURE -> palette.red
        ShanghaiTestState.FooterStatus.NORMAL -> palette.muted
    }
    val footerPrimary = when (footerStatus) {
        ShanghaiTestState.FooterStatus.CLEANUP_PENDING -> state.detail.ifBlank { language.choose(
            "Очищення штучних координат не завершено.",
            "Mock location cleanup is still pending.",
            "Очистка искусственных координат ещё не завершена."
        ) }
        ShanghaiTestState.FooterStatus.FAILURE -> state.detail.ifBlank { language.choose(
            "Тест або запис завершився з помилкою.",
            "The test or recording failed.",
            "Тест или запись завершились с ошибкой."
        ) }
        ShanghaiTestState.FooterStatus.PARTIAL -> language.choose(
            "Покриття діагностики часткове.",
            "Diagnostic coverage is partial.",
            "Покрытие диагностики частичное."
        )
        ShanghaiTestState.FooterStatus.NORMAL -> when (state.phase) {
            ShanghaiTestState.Phase.STARTING -> language.choose(
                "Підготовка запису діагностики.", "Preparing diagnostic recording.", "Подготовка записи диагностики."
            )
            ShanghaiTestState.Phase.PREPARING,
            ShanghaiTestState.Phase.DRIVING -> language.choose(
                "Тест виконується; запис готовий.", "Test running; recording is ready.", "Тест выполняется; запись готова."
            )
            ShanghaiTestState.Phase.FINISHING -> language.choose(
                "Завершення тесту й очищення GPS.", "Finishing the test and restoring GPS.", "Завершение теста и очистка GPS."
            )
            ShanghaiTestState.Phase.RECOVERING -> language.choose(
                "Скидання штучних координат.", "Resetting mock location.", "Сброс искусственных координат."
            )
            ShanghaiTestState.Phase.COMPLETED -> language.choose(
                "Діагностику збережено.", "Diagnostics saved.", "Диагностика сохранена."
            )
            ShanghaiTestState.Phase.STOPPED -> if (state.captureStatus == ShanghaiTestState.CaptureStatus.NOT_STARTED) {
                language.choose("Готовий до нового тесту.", "Ready for a new test.", "Готов к новому тесту.")
            } else language.choose("Тест завершено достроково.", "Test stopped early.", "Тест завершён досрочно.")
            else -> language.choose("Готовий до запуску.", "Ready to start.", "Готов к запуску.")
        }
    }
    val footerSecondary = when (footerStatus) {
        ShanghaiTestState.FooterStatus.CLEANUP_PENDING -> language.choose(
            "Натисніть «Скинути штучні координати», щоб повторити очищення.",
            "Press Reset mock location to retry cleanup.",
            "Нажмите «Сбросить искусственные координаты», чтобы повторить очистку."
        )
        ShanghaiTestState.FooterStatus.FAILURE -> language.choose(
            "Перевірте результат у розділі «Сховище та логи».",
            "Review the result in Storage and logs.",
            "Проверьте результат в разделе «Хранилище и логи»."
        )
        ShanghaiTestState.FooterStatus.PARTIAL -> language.choose(
            "Доступні канали й втрати описані у звіті.",
            "Available channels and losses are listed in the report.",
            "Доступные каналы и потери описаны в отчёте."
        )
        ShanghaiTestState.FooterStatus.NORMAL -> when {
            state.isBusy() -> language.choose(
                "Режими HUD Check і керування Logcat заблоковано до завершення тесту.",
                "HUD Check modes and Logcat controls stay locked until the test ends.",
                "Режимы HUD Check и управление Logcat заблокированы до завершения теста."
            )
            else -> language.choose(
                "Після тесту відновлюється попередній стан Logcat.",
                "The previous Logcat state is restored after the test.",
                "После теста восстанавливается прежнее состояние Logcat."
            )
        }
    }

    Section(language.choose("Порядок тесту", "Test procedure", "Порядок теста"), palette,
        bodyPadding = 14.dp, headerVerticalPadding = 4.dp) {
        Text(
            language.choose(
                "1. Натисніть «Почати». За 15 секунд відкрийте штатний навігатор і запустіть маршрут з виводом на HUD.\n2. Дочекайтеся завершення маршруту або натисніть «Завершити»; після тесту GPS-мок вимикається.\n3. Logcat записується весь тест; перехід в інший застосунок не зупиняє маршрут.",
                "1. Press Start. Within 15 seconds, open stock navigation and start guidance with HUD output.\n2. Wait for the route to finish or press Stop; mock GPS ends with the test.\n3. Logcat records throughout the test; switching apps does not stop the route.",
                "1. Нажмите «Начать». За 15 секунд откройте штатный навигатор и запустите маршрут с выводом на HUD.\n2. Дождитесь завершения маршрута или нажмите «Завершить»; после теста GPS-мок отключается.\n3. Logcat записывается весь тест; переход в другое приложение не останавливает маршрут."
            ),
            color = palette.muted,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                language.choose(
                    "Шанхай · ≈3 км · 40 км/год",
                    "Shanghai · ≈3 km · 40 km/h",
                    "Шанхай · ≈3 км · 40 км/ч"
                ),
                modifier = Modifier.weight(1f),
                color = palette.muted,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
            Spacer(Modifier.width(8.dp))
            Text(phaseText, color = palette.text, fontSize = 15.sp,
                lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            Pill(
                if (state.isBusy()) copy.hudCheckRunning else copy.hudCheckStopped,
                statusColors.first,
                statusColors.second
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "${elapsedSeconds / 60}:${(elapsedSeconds % 60).toString().padStart(2, '0')} / $duration",
                color = palette.muted,
                fontSize = 13.sp,
                lineHeight = 18.sp
            )
        }
        Spacer(Modifier.height(6.dp))
        Canvas(Modifier.fillMaxWidth().height(6.dp).progressSemantics(progress)) {
            val corner = CornerRadius(size.height / 2f)
            val boundary = size.width * ShanghaiTestState.PREPARATION_SECONDS / ShanghaiTestState.DURATION_SECONDS
            val halfGap = 2.dp.toPx()
            fun drawSegment(start: Float, end: Float) {
                val width = (end - start).coerceAtLeast(0f)
                if (width <= 0f) return
                drawRoundRect(palette.disabled, Offset(start, 0f), Size(width, size.height), corner)
                val filledWidth = (size.width * progress - start).coerceIn(0f, width)
                if (filledWidth > 0f) {
                    drawRoundRect(palette.accent, Offset(start, 0f), Size(filledWidth, size.height), corner)
                }
            }
            drawSegment(0f, boundary - halfGap)
            drawSegment(boundary + halfGap, size.width)
        }
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HudButton(
                language.choose("Почати", "Start", "Начать"),
                palette,
                primary = true,
                enabled = !state.isBusy() && !state.cleanupPending,
                width = 180.dp,
                onClick = onStart
            )
            HudButton(
                language.choose("Завершити", "Stop", "Завершить"),
                palette,
                enabled = state.canStop(),
                width = 180.dp,
                onClick = onStop
            )
            Spacer(Modifier.weight(1f))
            HudButton(
                language.choose(
                    "Скинути штучні координати",
                    "Reset mock location",
                    "Сбросить искусственные координаты"
                ),
                palette,
                enabled = state.canReset(),
                width = 320.dp,
                onClick = onReset
            )
        }
        Spacer(Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(footerPrimary, color = footerColor, fontSize = 13.sp, lineHeight = 18.sp)
            Text(footerSecondary, color = footerColor, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
private fun HudCheckSharedSettings(
    state: HudCheckState,
    activity: MainActivity,
    language: Language,
    palette: Palette,
    runAction: (() -> Unit) -> Unit
) {
    val denza = state.isDenzaOem()
    val addSomeIpAllowed = state.channel == HudCheckState.Channel.INSTRUMENT
        || state.channel == HudCheckState.Channel.CLUSTER_DEBUG
        || state.channel == HudCheckState.Channel.AMAP
    val channels = listOf(
        HudCheckState.Channel.BASIC,
        HudCheckState.Channel.SOMEIP,
        HudCheckState.Channel.INSTRUMENT,
        HudCheckState.Channel.CLUSTER_DEBUG,
        HudCheckState.Channel.AMAP
    )
    val channelSelectionOffset by animateDpAsState(
        targetValue = (channels.indexOf(state.channel).coerceAtLeast(0) * 132).dp,
        animationSpec = tween(durationMillis = 140),
        label = "hudCheckChannelSelection"
    )

    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .background(palette.panel)
    ) {
        if (HudCheckState.experimentalControlsEnabled()) {
            val formatSelectionOffset by animateDpAsState(
                targetValue = when (state.format) {
                    HudCheckState.Format.NO_PNG -> 0.dp
                    HudCheckState.Format.A -> 84.dp
                    HudCheckState.Format.B -> 228.dp
                    HudCheckState.Format.C -> 372.dp
                    HudCheckState.Format.D -> 516.dp
                },
                animationSpec = tween(durationMillis = 140),
                label = "hudCheckFormatSelection"
            )
            ActionRow(
                language.choose("Формат перевірки", "Check format", "Формат проверки"),
                language.choose(
                    "Формат пакета SOME/IP. Basic — поточний формат виводу",
                    "SOME/IP packet format. Basic is the current output format",
                    "Формат пакета SOME/IP. Basic — текущий формат вывода"
                ),
                palette,
                verticalPadding = 6.dp,
                enabled = !denza,
                rowFill = palette.redSoft
            ) {
                Box(
                    modifier = Modifier.selectableGroup()
                        .alpha(if (denza) 0.5f else 1f)
                        .height(42.dp)
                        .clip(RoundedCornerShape(22.dp))
                        .border(1.dp, palette.borderStrong, RoundedCornerShape(22.dp))
                        .background(palette.panelAlt)
                        .padding(5.dp)
                ) {
                    Box(
                        Modifier.offset(x = formatSelectionOffset)
                            .width(if (state.format == HudCheckState.Format.NO_PNG) 84.dp else 144.dp)
                            .height(32.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(palette.accent)
                    )
                    Row {
                        listOf(
                            HudCheckState.Format.NO_PNG,
                            HudCheckState.Format.A,
                            HudCheckState.Format.B,
                            HudCheckState.Format.C,
                            HudCheckState.Format.D
                        ).forEach { format ->
                            SegmentedItem(
                                text = hudCheckFormatLabel(format, language),
                                active = state.format == format,
                                palette = palette,
                                itemWidth = if (format == HudCheckState.Format.NO_PNG) 84.dp else 144.dp,
                                onClick = { runAction { activity.composeHudCheckSelectFormat(format) } },
                                enabled = !denza,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
            Divider(palette)
            val denzaSwitchControl = remember { mutableStateOf<SwitchExternalControl?>(null) }
            val onDenzaOemTest: (Boolean) -> Unit = {
                runAction { activity.composeHudCheckSetDenzaOem(it) }
            }
            ActionRow(
                "Denza OEM Test",
                language.choose(
                    "Штатний запис Denza N9 без змін. Ручні поля не застосовуються; канал обирається нижче",
                    "Unmodified Denza N9 stock recording. Manual fields do not apply; select the channel below",
                    "Штатная запись Denza N9 без изменений. Ручные поля не применяются; канал выбирается ниже"
                ),
                palette,
                verticalPadding = 6.dp,
                toggleChecked = state.denzaOem,
                onToggle = onDenzaOemTest,
                switchControl = denzaSwitchControl,
                rowFill = palette.redSoft
            ) {
                HudSwitch(state.denzaOem, onDenzaOemTest, palette,
                    externalControl = denzaSwitchControl)
            }
            Divider(palette)
        }
        ActionRow(
            language.choose("Таблиця кодів маневрів", "Maneuver code table", "Таблица кодов манёвров"),
            language.choose(
                "Коди маневрів у SOME/IP; не вмикає канал AMap",
                "Maneuver codes in SOME/IP; does not enable the AMap channel",
                "Коды манёвров в SOME/IP; не включает канал AMap"
            ),
            palette,
            enabled = !denza
        ) {
            Segmented(
                left = "BYD / Denza",
                right = "AMap",
                leftActive = state.effectiveCodeTable() == HudCheckState.CodeTable.BYD,
                palette = palette,
                onLeft = { runAction { activity.composeHudCheckSelectCodeTable(HudCheckState.CodeTable.BYD) } },
                onRight = { runAction { activity.composeHudCheckSelectCodeTable(HudCheckState.CodeTable.AMAP) } },
                itemWidth = 220.dp,
                third = "Huawei",
                thirdActive = state.effectiveCodeTable() == HudCheckState.CodeTable.HUAWEI,
                onThird = { runAction { activity.composeHudCheckSelectCodeTable(HudCheckState.CodeTable.HUAWEI) } },
                enabled = !denza
            )
        }
        Divider(palette)
        ActionRow(
            language.choose("Канал виводу", "Output channel", "Канал вывода"),
            language.choose(
                "Basic — звичайний пайплайн тесту; інші варіанти — окремий канал",
                "Basic uses the normal test pipeline; other choices select one channel",
                "Basic — обычный пайплайн теста; другие варианты — отдельный канал"
            ),
            palette
        ) {
            Box(
                Modifier.selectableGroup()
                    .height(42.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(22.dp))
                    .background(palette.panelAlt)
                    .padding(5.dp)
            ) {
                Box(
                    Modifier.offset(x = channelSelectionOffset)
                        .width(132.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(palette.accent)
                )
                Row {
                    channels.forEach { channel ->
                        val label = when (channel) {
                            HudCheckState.Channel.BASIC -> "Basic"
                            HudCheckState.Channel.SOMEIP -> "SOME/IP"
                            HudCheckState.Channel.INSTRUMENT -> "Instrument"
                            HudCheckState.Channel.CLUSTER_DEBUG -> "ClusterDebug"
                            HudCheckState.Channel.AMAP -> "AMap broadcast"
                        }
                        SegmentedItem(
                            text = label,
                            active = state.channel == channel,
                            palette = palette,
                            itemWidth = 132.dp,
                            onClick = { runAction { activity.composeHudCheckSelectChannel(channel) } },
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
        Divider(palette)
        val addSomeIpSwitchControl = remember { mutableStateOf<SwitchExternalControl?>(null) }
        val onAddSomeIp: (Boolean) -> Unit = {
            runAction { activity.composeHudCheckSelectAddSomeIp(it) }
        }
        ActionRow(
            language.choose("Додавати SOME/IP", "Add SOME/IP", "Добавлять SOME/IP"),
            language.choose(
                "Додатковий канал для Instrument, ClusterDebug або AMap",
                "An additional channel for Instrument, ClusterDebug or AMap",
                "Дополнительный канал для Instrument, ClusterDebug или AMap"
            ),
            palette,
            enabled = addSomeIpAllowed,
            toggleChecked = state.effectiveAddSomeIp(),
            onToggle = onAddSomeIp,
            switchControl = addSomeIpSwitchControl
        ) {
            HudSwitch(
                state.effectiveAddSomeIp(),
                onAddSomeIp,
                palette,
                enabled = addSomeIpAllowed,
                externalControl = addSomeIpSwitchControl
            )
        }
    }
}

@Composable
private fun HudCheckRow(
    title: String,
    hint: String,
    value: String,
    palette: Palette,
    monospace: Boolean = false,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    rowFill: Color = Color.Transparent,
    option: @Composable () -> Unit = {}
) {
    ActionRow(title, hint, palette, verticalPadding = 6.dp, rowFill = rowFill) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            HudChevronButton(ChevronDirection.Left, "$title: previous", palette, onClick = onPrevious)
            Box(
                modifier = Modifier
                    .width(310.dp)
                    .height(44.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                    .background(palette.field)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    value,
                    color = palette.text,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            HudChevronButton(ChevronDirection.Right, "$title: next", palette, onClick = onNext)
        }
        Spacer(Modifier.width(20.dp))
        Box(Modifier.width(230.dp), contentAlignment = Alignment.CenterEnd) { option() }
    }
}

@Composable
private fun StreetTestFieldControls(
    state: HudCheckState,
    activity: MainActivity,
    runAction: (() -> Unit) -> Unit,
    language: Language,
    palette: Palette,
    enabled: Boolean
) {
    val empty = language.choose("Порожнє значення у тесті", "Empty value in the test", "Пустое значение в тесте")
    val unchanged = language.choose("Без перевизначення поточного значення", "Keep the current value", "Без переопределения текущего значения")
    val stock = language.choose("як у штатному записі Шанхая", "as in the stock Shanghai recording", "как в штатной записи Шанхая")
    Column(Modifier.fillMaxWidth()) {
        SwitchRow(
            title = language.choose("Координати призначення · f25", "Destination coordinates · f25", "Координаты назначения · f25"),
            hint = if (state.streetTestDestination) "121.482646,31.235493" else empty,
            checked = state.streetTestDestination,
            palette = palette,
            enabled = enabled,
            verticalPadding = 12.dp,
            onChecked = { runAction { activity.composeHudCheckSetStreetTestDestination(it) } }
        )
        Divider(palette)
        ActionRow(
            language.choose("Час прибуття · f26", "Arrival time · f26", "Время прибытия · f26"),
            language.choose("Завжди у тесті", "Always included in the test", "Всегда в тесте"),
            palette,
            verticalPadding = 6.dp
        ) {
            Text("14:51", color = palette.text, fontFamily = FontFamily.Monospace, fontSize = 16.sp)
        }
        Divider(palette)
        SwitchRow(
            title = language.choose("Опорна точка маневру · f31", "Maneuver guide point · f31", "Опорная точка манёвра · f31"),
            hint = if (state.streetTestGuidePoint) "121.47840472222222,31.228449722222223,0" else empty,
            checked = state.streetTestGuidePoint,
            palette = palette,
            enabled = enabled,
            verticalPadding = 12.dp,
            onChecked = { runAction { activity.composeHudCheckSetStreetTestGuidePoint(it) } }
        )
        Divider(palette)
        SwitchRow(
            title = language.choose("Стан мапи · f2", "Map state · f2", "Состояние карты · f2"),
            hint = if (state.streetTestMapState) "2 · $stock" else unchanged,
            checked = state.streetTestMapState,
            palette = palette,
            enabled = enabled,
            verticalPadding = 12.dp,
            onChecked = { runAction { activity.composeHudCheckSetStreetTestMapState(it) } }
        )
        Divider(palette)
        SwitchRow(
            title = language.choose("Клас дороги · f6", "Road class · f6", "Класс дороги · f6"),
            hint = if (state.streetTestRoadClass) "7 · $stock" else unchanged,
            checked = state.streetTestRoadClass,
            palette = palette,
            enabled = enabled,
            verticalPadding = 12.dp,
            onChecked = { runAction { activity.composeHudCheckSetStreetTestRoadClass(it) } }
        )
    }
}

private enum class ChevronDirection { Left, Right }

@Composable
private fun HudChevronButton(
    direction: ChevronDirection,
    contentDescription: String,
    palette: Palette,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Box(
        modifier = Modifier
            .width(44.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
            .background(pressBackground(if (enabled) palette.panelAlt else palette.disabled, palette, press.pressed))
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.size(20.dp)) {
            val color = if (enabled) palette.text else palette.muted.copy(alpha = 0.55f)
            val centerY = size.height / 2f
            val edgeX = if (direction == ChevronDirection.Left) size.width * 0.68f else size.width * 0.32f
            val tipX = if (direction == ChevronDirection.Left) size.width * 0.32f else size.width * 0.68f
            drawLine(color, Offset(edgeX, centerY - size.height * 0.28f), Offset(tipX, centerY), strokeWidth = 2.2f, cap = StrokeCap.Round)
            drawLine(color, Offset(tipX, centerY), Offset(edgeX, centerY + size.height * 0.28f), strokeWidth = 2.2f, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun HudCheckModeTile(
    title: String,
    hint: String,
    selected: Boolean,
    palette: Palette,
    modifier: Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(enabled)
    val background = when {
        !enabled -> palette.disabled
        selected -> palette.active
        else -> palette.panelAlt
    }
    Column(
        modifier = modifier
            .height(74.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, if (selected) palette.accent else palette.border, RoundedCornerShape(8.dp))
            .background(pressBackground(background, palette, press.pressed))
            .then(press.modifier)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(title, color = if (enabled) palette.text else palette.muted, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Text(rowExplanation(hint), color = palette.muted.copy(alpha = if (enabled) 1f else 0.62f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun OutputImageChoice(
    bitmap: Boolean,
    stockText: String,
    bitmapText: String,
    palette: Palette,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    val selectedOffset by animateDpAsState(
        targetValue = if (bitmap) 117.dp else 5.dp,
        animationSpec = tween(durationMillis = 140),
        label = "outputImageChoiceOffset"
    )
    Box(
        modifier = Modifier
            .width(230.dp)
            .height(42.dp)
            .alpha(if (enabled) 1f else 0.5f)
            .clip(RoundedCornerShape(22.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(22.dp))
            .background(palette.panelAlt)
    ) {
        Box(
            Modifier
                .offset(x = selectedOffset, y = 5.dp)
                .width(108.dp)
                .height(32.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(palette.accent)
        )
        Row(
            modifier = Modifier.fillMaxSize().padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            OutputImageChoiceItem(stockText, !bitmap, palette, Modifier.weight(1f), enabled) { onChange(false) }
            OutputImageChoiceItem(bitmapText, bitmap, palette, Modifier.weight(1f), enabled) { onChange(true) }
        }
    }
}

@Composable
private fun OutputImageChoiceItem(
    text: String,
    active: Boolean,
    palette: Palette,
    modifier: Modifier,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(18.dp))
            .background(pressBackground(Color.Transparent, palette, press.pressed))
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .semantics {
                selected = active
                role = Role.RadioButton
            },
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = if (active) Color.White else palette.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

@Composable
private fun LazyPageSurface(
    title: String,
    hint: String,
    palette: Palette,
    state: LazyListState,
    headerAction: (@Composable () -> Unit)? = null,
    itemSpacing: Dp = 10.dp,
    content: LazyListScope.() -> Unit
) {
    LazyColumn(
        state = state,
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .background(palette.panel),
        contentPadding = when (LocalGuideFocus.current?.step?.tab) {
            null -> PaddingValues(14.dp)
            RuntimeTab.Storage -> PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 228.dp)
            else -> PaddingValues(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 84.dp)
        },
        verticalArrangement = Arrangement.spacedBy(itemSpacing)
    ) {
        item(key = "page-header") {
            PageSurfaceHeader(title, hint, palette, headerAction)
            Spacer(Modifier.height(4.dp))
        }
        content()
    }
}

@Composable
private fun PageSurfaceHeader(
    title: String,
    hint: String,
    palette: Palette,
    headerAction: (@Composable () -> Unit)?
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, maxLines = 1)
            Text(
                hint,
                color = palette.muted,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        headerAction?.invoke()
    }
}

private data class OptionsRowSpec(
    val key: String,
    val content: @Composable () -> Unit
)

private class OptionsSectionScope {
    val rows = mutableListOf<OptionsRowSpec>()

    fun row(key: String, content: @Composable () -> Unit) {
        rows += OptionsRowSpec(key, content)
    }
}

private data class OptionsSectionSpec(
    val key: String,
    val title: String,
    @DrawableRes val icon: Int,
    val rows: List<OptionsRowSpec>,
    val preview: (@Composable () -> Unit)? = null
)

private class OptionsSectionsScope {
    val sections = mutableListOf<OptionsSectionSpec>()

    fun optionsSection(
        key: OptionsSectionKey,
        title: String,
        @DrawableRes icon: Int,
        preview: (@Composable () -> Unit)? = null,
        content: OptionsSectionScope.() -> Unit
    ) {
        sections += OptionsSectionSpec(
            key = key.id,
            title = title,
            icon = icon,
            preview = preview,
            rows = OptionsSectionScope().apply(content).rows.toList()
        )
    }
}

private fun buildOptionsSections(
    content: OptionsSectionsScope.() -> Unit
): List<OptionsSectionSpec> = OptionsSectionsScope().apply(content).sections.toList()

@Composable
private fun SidebarOptionsSurface(
    title: String,
    hint: String,
    categoriesLabel: String,
    sections: List<OptionsSectionSpec>,
    palette: Palette,
    selectedKey: String,
    onSelectedKeyChange: (String) -> Unit,
    categoryScrollState: LazyListState,
    sectionScrollStates: Map<String, LazyListState>
) {
    val selectedSection = sections.firstOrNull { it.key == selectedKey } ?: sections.first()
    val guide = LocalGuideFocus.current?.step
    if (guide != null) {
        LaunchedEffect(guide) {
            categoryScrollState.scrollToItem((sections.indexOf(selectedSection) - 1).coerceAtLeast(0))
            // The section header occupies the first item.
            val indices = selectedSection.rows.mapIndexedNotNull { index, row ->
                if (row.key in guide.targets) index + 1 else null
            }
            val list = sectionScrollStates.getValue(selectedSection.key)
            val layout = list.layoutInfo
            if (indices.any { index -> layout.visibleItemsInfo.none {
                    it.index == index && it.offset >= 0 && it.offset + it.size <= layout.viewportEndOffset
                } }) list.scrollToItem(indices.first())
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .background(palette.panel)
            .padding(14.dp)
    ) {
        PageSurfaceHeader(title, hint, palette, null)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(
                modifier = Modifier
                    .width(260.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                    .background(palette.panelAlt)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                Text(
                    text = categoriesLabel.uppercase(Locale.ROOT),
                    color = palette.muted,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                )
                Spacer(Modifier.height(2.dp))
                LazyColumn(
                    state = categoryScrollState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(
                        count = sections.size,
                        key = { index -> sections[index].key },
                        contentType = { "options-category" }
                    ) { index ->
                        val section = sections[index]
                        SidebarOptionsCategoryItem(
                            section = section,
                            selected = section.key == selectedSection.key,
                            palette = palette,
                            onClick = { onSelectedKeyChange(section.key) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                key(selectedSection.key) {
                    LazyColumn(
                        state = sectionScrollStates.getValue(selectedSection.key),
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, palette.border, RoundedCornerShape(12.dp))
                            .background(palette.surface),
                        contentPadding = if (guide == null) PaddingValues(12.dp)
                            else PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 72.dp)
                    ) {
                        sidebarOptionsSection(selectedSection, palette)
                    }
                }
                selectedSection.preview?.let { preview ->
                    Box(Modifier.width(196.dp).fillMaxHeight().guideAnchor("widget-sample")) { preview() }
                }
            }
        }
    }
}

@Composable
private fun SidebarOptionsCategoryItem(
    section: OptionsSectionSpec,
    selected: Boolean,
    palette: Palette,
    onClick: () -> Unit
) {
    val foreground = if (selected) palette.accent else palette.muted
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (selected) Modifier.guideAnchor("section") else Modifier)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) palette.accent.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(section.icon),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            colorFilter = ColorFilter.tint(foreground),
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = section.title,
            color = foreground,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun LazyListScope.sidebarOptionsSection(
    section: OptionsSectionSpec,
    palette: Palette
) {
    item(key = "${section.key}:header", contentType = "options-header") {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .appSectionSegmentFrame(palette, palette.panelAlt, top = true, bottom = false)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(section.title.uppercase(Locale.ROOT), color = palette.muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        }
    }
    section.rows.forEachIndexed { index, row ->
        item(key = "${section.key}:${row.key}", contentType = "options-row") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .guideAnchor(row.key)
                    .appSectionSegmentFrame(
                        palette,
                        palette.panel,
                        top = false,
                        bottom = index == section.rows.lastIndex
                    )
            ) {
                if (index > 0) Divider(palette)
                row.content()
            }
        }
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun Section(
    title: String,
    palette: Palette,
    modifier: Modifier = Modifier,
    bodyPadding: Dp = 0.dp,
    headerVerticalPadding: Dp = 10.dp,
    content: @Composable () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .background(palette.panel)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(palette.panelAlt)
                .padding(horizontal = 14.dp, vertical = headerVerticalPadding)
        ) {
            Text(title.uppercase(), color = palette.muted, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
        }
        Column(modifier = Modifier.padding(bodyPadding)) {
            content()
        }
    }
}

private fun rowExplanation(text: String): String = text.trimEnd().removeSuffix(".")

@Composable
private fun HudHelpOverlay(
    request: HudHelpRequest,
    language: Language,
    palette: Palette,
    onDismiss: () -> Unit
) {
    val topic = HudHelpCatalog.topic(request.topic)
    var localChecked by remember(request) { mutableStateOf(request.checked) }
    var localIndex by remember(request) { mutableIntStateOf(request.selectedIndex) }
    var localValue by remember(request) { mutableIntStateOf(request.value) }
    var localPresentation by remember(request) { mutableStateOf(request.presentation) }
    var showLocalColorPicker by remember(request) { mutableStateOf(false) }
    val previewEtaMask = if (request.etaMask == 0) 7 else request.etaMask
    val etaMetricBit = when (request.topic) {
        HudHelpTopicId.EtaOutput -> 1
        HudHelpTopicId.RemainingTime -> 2
        HudHelpTopicId.RemainingDistance -> 4
        else -> 0
    }
    val helpEtaMask = if (etaMetricBit == 0) previewEtaMask else if (localChecked) {
        request.etaMask or etaMetricBit
    } else {
        request.etaMask and etaMetricBit.inv()
    }
    val selectedEtaOutputMode = if (request.topic == HudHelpTopicId.EtaOutputMode) {
        localIndex.coerceIn(HudPrefs.ETA_OUTPUT_OFF, HudPrefs.ETA_OUTPUT_ALTERNATIVE)
    } else request.etaOutputMode
    val isEtaDisplayHelp = request.topic in setOf(
        HudHelpTopicId.EtaOutputMode,
        HudHelpTopicId.EtaMode,
        HudHelpTopicId.EtaOutputField,
        HudHelpTopicId.EtaStreetFormat,
        HudHelpTopicId.EtaOutput,
        HudHelpTopicId.RemainingTime,
        HudHelpTopicId.RemainingDistance
    ) || (request.topic == HudHelpTopicId.TextColor && request.colorSlot != HudTextColorSlot.Warning)
    val selectedFrame = when (request.topic) {
        HudHelpTopicId.BasicPng,
        HudHelpTopicId.BasicNative,
        HudHelpTopicId.BasicLanes,
        HudHelpTopicId.BasicStreet,
        HudHelpTopicId.BasicDistance,
        HudHelpTopicId.SmallDistanceClamp,
        HudHelpTopicId.EtaOutput,
        HudHelpTopicId.RemainingTime,
        HudHelpTopicId.RemainingDistance,
        HudHelpTopicId.WazeAlerts -> topic.frames.getOrElse(if (localChecked) 1 else 0) { topic.frames.first() }
        HudHelpTopicId.BasicTransliteration,
        HudHelpTopicId.MapOutputMode,
        HudHelpTopicId.SpeedLimitNativeFallbackMode,
        HudHelpTopicId.SpeedLimitFallback,
        HudHelpTopicId.SpeedLimitCompositeField,
        HudHelpTopicId.WazeAlertField,
        HudHelpTopicId.EtaMode,
        HudHelpTopicId.EtaOutputMode,
        HudHelpTopicId.EtaOutputField,
        HudHelpTopicId.EtaStreetFormat,
        HudHelpTopicId.SpeedLimitMode -> topic.frames.getOrElse(localIndex) { topic.frames.first() }
        HudHelpTopicId.TextColor,
        HudHelpTopicId.SpeedLimitCompositeManeuverSize,
        HudHelpTopicId.SpeedLimitCompositeLaneSize -> topic.frames.first()
    }
    var scene = selectedFrame.scene
    if (isEtaDisplayHelp) {
        val etaStreet = when (request.topic) {
            HudHelpTopicId.EtaOutputField -> localIndex == HudPrefs.ETA_OUTPUT_FIELD_STREET
            HudHelpTopicId.EtaStreetFormat -> true
            else -> request.etaStreet
        }
        val streetFormat = if (request.topic == HudHelpTopicId.EtaStreetFormat) {
            EtaStreetFormat.entries[localIndex.coerceIn(0, EtaStreetFormat.entries.lastIndex)]
        } else localPresentation.streetFormat
        scene = scene.copy(
            etaMode = selectedEtaOutputMode,
            etaMask = if (etaMetricBit == 0) previewEtaMask else helpEtaMask,
            etaStreet = etaStreet,
            streetFormat = streetFormat
        )
    }
    if (request.topic == HudHelpTopicId.SpeedLimitMode) {
        scene = scene.copy(maneuver = true, nativeManeuver = true, lanes = true, speed = when (localIndex.coerceIn(0, 6)) {
            0 -> HudHelpSpeed.None
            1, 2 -> HudHelpSpeed.Native
            3 -> HudHelpSpeed.Maneuver
            4 -> HudHelpSpeed.Lanes
            5 -> when (request.freeFieldOverlapIndex.coerceIn(0, 2)) {
                1 -> HudHelpSpeed.Maneuver
                2 -> HudHelpSpeed.Lanes
                else -> HudHelpSpeed.None
            }
            else -> if (request.compositeFieldIndex % 2 == 1) HudHelpSpeed.CompositeLanes else HudHelpSpeed.CompositeManeuver
        })
    }
    if (request.topic == HudHelpTopicId.SpeedLimitCompositeManeuverSize || request.topic == HudHelpTopicId.SpeedLimitCompositeLaneSize) {
        val maneuver = request.topic == HudHelpTopicId.SpeedLimitCompositeManeuverSize
        val nominal = if (maneuver) 64 else 36
        val maximum = if (maneuver) 103 else 36
        val value = localValue.coerceIn(1, maximum)
        scene = scene.copy(
            speed = if (maneuver) HudHelpSpeed.CompositeManeuver else HudHelpSpeed.CompositeLanes,
            signSize = value * 68f / nominal
        )
    }
    if (request.topic == HudHelpTopicId.WazeAlerts) {
        scene = scene.copy(warning = if (!localChecked) HudHelpWarning.None else if (request.warningFieldIndex == HudPrefs.WAZE_ALERT_FIELD_EXPERIMENTAL) {
            HudHelpWarning.Separate
        } else HudHelpWarning.Maneuver)
    }
    if (request.topic == HudHelpTopicId.TextColor && request.colorSlot == HudTextColorSlot.Warning) {
        scene = scene.copy(etaMode = HudPrefs.ETA_OUTPUT_OFF, warning = HudHelpWarning.Separate)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true
        )
    ) {
        Column(
            modifier = Modifier
                .width(820.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(language.choose("Передпоказ", "Preview", "Предпросмотр"), color = palette.text,
                fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(3f)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black)
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(6.dp)),
                contentAlignment = Alignment.Center
            ) {
                HudHelpImage(
                    scene = scene,
                    language = language,
                    presentation = localPresentation,
                    contentDescription = request.title,
                    modifier = Modifier.fillMaxSize()
                )
            }
            if (request.kind == HudHelpControlKind.Switch) {
                val switchControl = remember { mutableStateOf<SwitchExternalControl?>(null) }
                val rowEnabled = switchControl.value?.pending != true
                val press = rememberPressFeedback(
                    rowEnabled,
                    releaseHoldMillis = VISUAL_PRESS_HOLD_MS
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(7.dp))
                        .background(pressBackground(Color.Transparent, palette, press.pressed))
                        .then(press.modifier)
                        .toggleable(
                            value = localChecked,
                            enabled = rowEnabled,
                            role = Role.Switch,
                            interactionSource = press.interactionSource,
                            indication = null,
                            onValueChange = { switchControl.value?.trigger?.invoke() }
                        )
                        .semantics(mergeDescendants = true) {},
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(request.title, color = palette.text, fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp, modifier = Modifier.weight(1f))
                    HudSwitch(
                        localChecked,
                        { localChecked = it },
                        palette,
                        externalControl = switchControl
                    )
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(request.title, color = palette.text, fontWeight = FontWeight.SemiBold,
                        fontSize = 15.sp, modifier = Modifier.weight(1f))
                    when (request.kind) {
                        HudHelpControlKind.Switch -> Unit
                        HudHelpControlKind.Dropdown -> HudDropdown(
                            selectedIndex = localIndex,
                            options = request.options,
                            palette = palette,
                            width = 230.dp,
                            disabledOptions = request.disabledOptions,
                            onSelected = { localIndex = it }
                        )
                        HudHelpControlKind.Integer -> HudIntegerStepper(
                            value = localValue,
                            palette = palette,
                            enabled = true,
                            maxValue = when (request.topic) {
                                HudHelpTopicId.SpeedLimitCompositeManeuverSize -> 103
                                HudHelpTopicId.SpeedLimitCompositeLaneSize -> 36
                                else -> 10
                            },
                            fallbackValue = if (request.topic == HudHelpTopicId.SpeedLimitCompositeLaneSize) 36
                                else if (request.topic == HudHelpTopicId.SpeedLimitCompositeManeuverSize) 64 else 5,
                            onValueChange = { localValue = it }
                        )
                        HudHelpControlKind.Color -> {
                            val slot = requireNotNull(request.colorSlot)
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .background(Color(localPresentation.color(slot)), RoundedCornerShape(4.dp))
                                    .border(1.dp, palette.borderStrong, RoundedCornerShape(4.dp))
                            )
                            Spacer(Modifier.width(10.dp))
                            HudIconButton(
                                icon = R.drawable.ic_palette,
                                contentDescription = request.title,
                                palette = palette,
                                tint = palette.accent,
                                modifier = Modifier.size(44.dp),
                                onClick = { showLocalColorPicker = true }
                            )
                        }
                    }
                }
            }
            val helpCaptionIndex = when (request.topic) {
                HudHelpTopicId.EtaOutput,
                HudHelpTopicId.RemainingTime,
                HudHelpTopicId.RemainingDistance -> if (localChecked) 1 else 0
                else -> localIndex
            }
            val showHelpCaption = request.topic == HudHelpTopicId.EtaOutputMode
                || request.topic == HudHelpTopicId.EtaMode
                || request.topic == HudHelpTopicId.EtaOutputField
                || request.topic == HudHelpTopicId.EtaOutput
                || request.topic == HudHelpTopicId.RemainingTime
                || request.topic == HudHelpTopicId.RemainingDistance
                || request.topic == HudHelpTopicId.SpeedLimitMode
                || request.topic == HudHelpTopicId.SpeedLimitNativeFallbackMode
                || request.topic == HudHelpTopicId.MapOutputMode
            val helpCaption = topic.frames.getOrElse(helpCaptionIndex) {
                topic.frames.first()
            }.caption(language)
            if (showHelpCaption && helpCaption.isNotBlank()) {
                Text(helpCaption, color = palette.muted, fontSize = 13.sp)
            }
            HudButton(language.choose("Закрити", "Close", "Закрыть"), palette, width = 0.dp,
                modifier = Modifier.fillMaxWidth(), onClick = onDismiss)
        }
    }
    if (showLocalColorPicker) {
        val slot = requireNotNull(request.colorSlot)
        WidgetColorPicker(
            initialArgb = localPresentation.color(slot),
            title = request.title,
            copy = when (language) { Language.Ua -> uaCopy(); Language.En -> enCopy(); Language.Ru -> ruCopy() },
            palette = palette,
            onDismiss = { showLocalColorPicker = false },
            onSelect = { color ->
                localPresentation = localPresentation.withColor(slot, color)
                showLocalColorPicker = false
            }
        )
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun SettingRow(
    title: String,
    hint: String,
    palette: Palette,
    enabled: Boolean = true,
    onHelp: (() -> Unit)? = null,
    rowFill: Color = Color.Transparent,
    verticalPadding: Dp = 14.dp,
    action: @Composable () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowFill)
            .padding(horizontal = 14.dp, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (enabled) palette.text else palette.muted.copy(alpha = 0.62f),
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
            if (hint.isNotBlank()) {
                Text(
                    rowExplanation(hint),
                    color = palette.muted.copy(alpha = if (enabled) 1f else 0.52f),
                    fontSize = 13.sp
                )
            }
        }
        if (onHelp != null) {
            HudHelpButton(palette, onHelp)
            Spacer(Modifier.width(10.dp))
        }
        action()
    }
}

private fun localizedColorTitle(slot: HudTextColorSlot, language: Language): String = when (slot) {
    HudTextColorSlot.Arrival -> language.choose("Колір часу прибуття", "Arrival time color", "Цвет времени прибытия")
    HudTextColorSlot.Duration -> language.choose("Колір залишку часу", "Remaining time color", "Цвет оставшегося времени")
    HudTextColorSlot.Remaining -> language.choose("Колір залишку дистанції", "Remaining distance color", "Цвет оставшегося расстояния")
    HudTextColorSlot.Warning -> language.choose("Колір дистанції до попередження", "Warning distance color", "Цвет расстояния до предупреждения")
}

private fun localizeHudCheckLabel(value: String, language: Language): String {
    if (language != Language.Ru) return value
    return when (value) {
        "Straight" -> "Прямо"
        "Left" -> "Налево"
        "Right" -> "Направо"
        "Slight left" -> "Плавно налево"
        "Slight right" -> "Плавно направо"
        "Sharp left" -> "Резко налево"
        "Sharp right" -> "Резко направо"
        "Left U-turn candidate" -> "Разворот налево · кандидат"
        "Right U-turn candidate" -> "Разворот направо · кандидат"
        "Left U-turn" -> "Разворот налево"
        "Right U-turn" -> "Разворот направо"
        "Roundabout right exit 2" -> "Круг, второй съезд направо"
        "Exit ramp left" -> "Съезд налево"
        "Exit ramp right" -> "Съезд направо"
        "Arrival time" -> "Время прибытия"
        "Remaining time" -> "Оставшееся время"
        "Remaining distance" -> "Оставшееся расстояние"
        "Road speed limit" -> "Ограничение скорости дороги"
        "Speed data" -> "Данные скорости"
        "Camera type and distance" -> "Тип камеры и расстояние"
        "Warning" -> "Предупреждение"
        "Points of interest" -> "Объекты на маршруте"
        "Destination" -> "Пункт назначения"
        "Position" -> "Положение"
        "Road data" -> "Данные дороги"
        "Guide line" -> "Линия маршрута"
        "Guide point" -> "Точка маршрута"
        "Heading" -> "Курс"
        "Route progress" -> "Прогресс маршрута"
        "Map path" -> "Путь на карте"
        "Navigation map" -> "Навигационная карта"
        "Traffic speed limit" -> "Ограничение скорости движения"
        "Speed camera" -> "Камера скорости"
        else -> value.replace("Green", "Зелёный").replace("Red", "Красный")
            .replace("Yellow", "Жёлтый").replace("straight", "прямо")
            .replace("left", "налево").replace("right", "направо")
            .replace("U-turn", "разворот").replace("Pass", "Проезд")
            .replace("Wait", "Ожидание").replace("Caution", "Внимание")
    }
}

private fun hudCheckFormatLabel(format: HudCheckState.Format, language: Language): String = when (format) {
    HudCheckState.Format.NO_PNG -> "Basic"
    HudCheckState.Format.A -> language.choose("A — Без полів 7/8", "A — No fields 7/8", "A — Без полей 7/8")
    HudCheckState.Format.B -> language.choose("B — Поле 8 списком", "B — Field 8 as a list", "B — Поле 8 списком")
    HudCheckState.Format.C -> language.choose("C — Поля 7/8 списками", "C — Fields 7/8 as lists", "C — Поля 7/8 списками")
    HudCheckState.Format.D -> language.choose("D — Denza без AR", "D — Denza without AR", "D — Denza без AR")
}

private fun hudCheckCodeTableLabel(table: HudCheckState.CodeTable): String = when (table) {
    HudCheckState.CodeTable.BYD -> "BYD / Denza"
    HudCheckState.CodeTable.AMAP -> "AMap"
    HudCheckState.CodeTable.HUAWEI -> "Huawei"
}

private fun steeringButtonLabel(keyCode: Int, language: Language): String {
    if (keyCode < 0) return ""
    val name = when (keyCode) {
        294 -> language.choose("Камери 360°", "360° cameras", "Камеры 360°")
        304, 320 -> language.choose("Голосове керування", "Voice control", "Голосовое управление")
        305 -> language.choose("Ліва зірочка", "Left star", "Левая звёздочка")
        309 -> language.choose("Режими приборки / завершення виклику", "Dashboard modes / end call", "Режимы приборки / завершение вызова")
        310 -> language.choose("Круговий огляд", "Surround view", "Круговой обзор")
        321 -> language.choose("Ліва додаткова", "Left auxiliary", "Левая дополнительная")
        351 -> language.choose("Права зірочка", "Right star", "Правая звёздочка")
        383 -> language.choose("Права додаткова", "Right auxiliary", "Правая дополнительная")
        else -> return language.choose("Кнопка (код $keyCode)", "Button (code $keyCode)", "Кнопка (код $keyCode)")
    }
    return "$name ($keyCode)"
}

@Composable
private fun TransferProfileRow(
    summary: String,
    language: Language,
    palette: Palette,
    enabled: Boolean = true,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            summary,
            color = if (enabled) palette.text else palette.muted.copy(alpha = 0.62f),
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        TransferProfileIconButton(false, language.choose("Редагувати профіль", "Edit profile", "Редактировать профиль"),
            palette, enabled, onEdit)
        TransferProfileIconButton(true, language.choose("Видалити профіль", "Delete profile", "Удалить профиль"),
            palette, enabled, onDelete)
    }
}

@Composable
private fun TransferProfileIconButton(
    delete: Boolean,
    description: String,
    palette: Palette,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val tint = when {
        !enabled -> palette.muted
        delete -> palette.red
        else -> palette.accent
    }
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, tint.copy(alpha = 0.85f), RoundedCornerShape(7.dp))
            .background(tint.copy(alpha = if (press.pressed) 0.55f else 0.16f))
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .semantics { contentDescription = description }
            .padding(9.dp),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(id = if (delete) R.drawable.ic_delete else R.drawable.ic_edit),
            contentDescription = null,
            tint = tint,
            modifier = Modifier.fillMaxSize()
        )
    }
}

private fun mapProfileSourceTitle(source: HudMapProfile.Source, language: Language): String = when (source) {
    HudMapProfile.Source.GOOGLE_MAPS -> "Google Maps"
    HudMapProfile.Source.WAZE -> language.choose("Waze без Surface", "Waze without Surface", "Waze без Surface")
    HudMapProfile.Source.WAZE_SURFACE -> language.choose("Waze із Surface", "Waze with Surface", "Waze с Surface")
}

@Composable
private fun MapProfileAddButton(label: String, palette: Palette, enabled: Boolean, onClick: () -> Unit) {
    HudButton("+ $label", palette, primary = true, width = 210.dp, enabled = enabled, onClick = onClick)
}

@Composable
private fun MapProfileEditorDialog(
    editor: MapProfileEditorDraft,
    sourceOptions: List<HudMapProfile.Source>,
    occupiedSources: Set<HudMapProfile.Source>,
    calibration: HudMapProfileCalibrationState,
    decodedFrame: DecodedMapProfileFrame?,
    installedSources: Set<HudMapProfile.Source>,
    mapMode: Int,
    shanghaiBusy: Boolean,
    showRequested: Boolean,
    saving: Boolean,
    error: String,
    language: Language,
    palette: Palette,
    onDraftChange: (HudMapProfile) -> Unit,
    onShow: () -> Unit,
    onHide: () -> Unit,
    onSave: () -> Unit,
    onClose: () -> Unit
) {
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val frameWidth = with(density) { 300.toDp() }
    val frameHeight = with(density) { 180.toDp() }
    val compact = configuration.screenHeightDp < 720 || configuration.fontScale > 1.2f
    val maxDialogHeight = (configuration.screenHeightDp - 28).coerceAtLeast(260).dp
    val draft = editor.draft
    var choosingColor by remember { mutableIntStateOf(-1) }
    val colorTitles = listOf(
        language.choose("Сторонні дороги", "Non-route roads", "Дороги вне маршрута"),
        language.choose("Маршрут", "Route", "Маршрут"),
        language.choose("Маркер авто", "Vehicle marker", "Маркер автомобиля"),
        language.choose("Тло", "Background", "Фон")
    )
    val colorValues = listOf(draft.palette.road, draft.palette.route, draft.palette.marker, draft.palette.background)
    val sourceIndex = sourceOptions.indexOf(draft.source).coerceAtLeast(0)
    val disabledSourceOptions = sourceOptions.mapIndexedNotNull { index, source ->
        index.takeIf { source in occupiedSources }
    }.toSet()
    val profileRunning = calibration.running
    val frameReady = profileRunning && calibration.frameReady
        && calibration.draft?.source == draft.source
    val frameMatches = frameReady
        && decodedFrame != null
        && decodedFrame.session == calibration.session
        && decodedFrame.source == draft.source
        && decodedFrame.revision <= calibration.frameRevision
    val availableToShow = mapMode != HudMapSettings.OFF
        && !shanghaiBusy && draft.source in installedSources
        && draft.source !in occupiedSources
    val profileReason = when (calibration.reason) {
        "missing-profile" -> language.choose(
            "Виберіть профіль мапи.",
            "Select a map profile.",
            "Выберите профиль карты.")
        "user-shutdown" -> language.choose(
            "BYD HUD вимкнено.",
            "BYD HUD is shut down.",
            "BYD HUD выключен.")
        "source-unavailable" -> language.choose(
            "Вибраний навігатор недоступний.",
            "The selected navigator is unavailable.",
            "Выбранный навигатор недоступен.")
        "map-mode-off" -> language.choose(
            "Увімкніть Native або Experimental для показу профілю.",
            "Enable Native or Experimental mode to show this profile.",
            "Включите Native или Experimental для показа профиля.")
        "shanghai-active" -> language.choose(
            "Спочатку завершіть тест у Шанхаї.",
            "Finish the Shanghai test first.",
            "Сначала завершите тест в Шанхае.")
        "runtime-disabled" -> language.choose(
            "Службу BYD HUD вимкнено.",
            "The BYD HUD service is disabled.",
            "Служба BYD HUD отключена.")
        else -> ""
    }
    val languageTitle = if (editor.originalSource == null) {
        language.choose("Створити профіль мапи", "Create map profile", "Создать профиль карты")
    } else {
        language.choose("Профіль мапи", "Map profile", "Профиль карты")
    }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier.fillMaxSize().padding(14.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.96f)
                    .widthIn(max = 960.dp)
                    .fillMaxHeight(0.94f)
                    .heightIn(max = maxDialogHeight)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.surface)
                    .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                    .padding(if (compact) 12.dp else 18.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(languageTitle, color = palette.text,
                        fontSize = if (compact) 19.sp else 22.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Box(Modifier.width(180.dp), contentAlignment = Alignment.CenterEnd) {
                        Pill(
                            when {
                                !profileRunning && !showRequested -> language.choose("Зупинено", "Stopped", "Остановлено")
                                !frameReady -> language.choose("Очікування кадру", "Waiting for a frame", "Ожидание кадра")
                                else -> language.choose("Показ", "Showing", "Показ")
                            },
                            if (frameReady) palette.green else palette.muted,
                            if (frameReady) palette.greenSoft else palette.disabled
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp)
                ) {
                    SettingRow(
                        language.choose("Навігатор", "Navigator", "Навигатор"),
                        language.choose(
                            "Окремий профіль для кожного джерела картинки",
                            "A separate profile for each image source",
                            "Отдельный профиль для каждого источника картинки"),
                        palette,
                        enabled = !saving && sourceOptions.isNotEmpty()
                    ) {
                        HudDropdown(
                            selectedIndex = sourceIndex,
                            options = sourceOptions.map { mapProfileSourceTitle(it, language) },
                            palette = palette,
                            width = 260.dp,
                            enabled = !saving && sourceOptions.isNotEmpty(),
                            disabledOptions = disabledSourceOptions,
                            onSelected = { index ->
                                sourceOptions.getOrNull(index)?.let { source ->
                                    onDraftChange(
                                        if (draft == HudMapProfile.defaults(draft.source))
                                            HudMapProfile.defaults(source)
                                        else draft.withSource(source)
                                    )
                                }
                            }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        HudButton(
                            language.choose("Показати мапу", "Show map", "Показать карту"),
                            palette,
                            primary = true,
                            enabled = availableToShow && !profileRunning && !showRequested && !saving,
                            width = 0.dp,
                            modifier = Modifier.weight(1f),
                            onClick = onShow
                        )
                        HudButton(
                            language.choose("Прибрати мапу", "Hide map", "Убрать карту"),
                            palette,
                            enabled = (profileRunning || showRequested) && !saving,
                            width = 0.dp,
                            modifier = Modifier.weight(1f),
                            onClick = onHide
                        )

                    }
                    SettingRow(
                        language.choose("Типовий профіль", "Default profile", "Типовой профиль"),
                        language.choose(
                            "Відновлює X, Y, масштаб і кольори. Натисніть «Зберегти», щоб залишити зміни.",
                            "Restores X, Y, scale and colors. Press Save to keep the changes.",
                            "Восстанавливает X, Y, масштаб и цвета. Нажмите «Сохранить», чтобы оставить изменения."),
                        palette,
                        enabled = !saving
                    ) {
                        HudButton(
                            language.choose("Відновити типові", "Restore defaults", "Восстановить типовые"),
                            palette,
                            width = 220.dp,
                            enabled = !saving && draft != HudMapProfile.defaults(draft.source),
                            onClick = {
                                focusManager.clearFocus()
                                onDraftChange(HudMapProfile.defaults(draft.source))
                            }
                        )
                    }
                    if (shanghaiBusy || error.isNotEmpty() || profileReason.isNotEmpty()) {
                        Text(
                            when {
                                error.isNotEmpty() -> error
                                shanghaiBusy -> language.choose(
                                    "Спочатку завершіть тест у Шанхаї.",
                                    "Finish the Shanghai test first.",
                                    "Сначала завершите тест в Шанхае.")
                                else -> profileReason
                            },
                            color = if (error.isNotEmpty()) palette.red else palette.muted,
                            fontSize = 13.sp
                        )
                    }
                    Text(
                        language.choose(
                            "Кадрування змінює лише картинку в області HUD, не розташування мапи та смуг.",
                            "Cropping changes only the image inside the HUD region, not map or lane layout.",
                            "Кадрирование меняет только картинку в области HUD, не расположение карты и полос."),
                        color = palette.muted,
                        fontSize = if (compact) 12.sp else 13.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 18.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Column(Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .size(frameWidth, frameHeight)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Color.Black),
                                contentAlignment = Alignment.Center
                            ) {
                                decodedFrame?.takeIf { frameMatches }?.let { frame ->
                                    Image(
                                        bitmap = frame.image,
                                        contentDescription = language.choose(
                                            "Кадр мапи для профілю",
                                            "Map profile frame",
                                            "Кадр карты для профиля"),
                                        contentScale = ContentScale.FillBounds,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            MapNumberLine(
                                language.choose("Картинка вліво–вправо", "Image left–right", "Картинка влево–вправо"),
                                language.choose("Мінус — вправо, плюс — вліво", "Minus — right, plus — left", "Минус — вправо, плюс — влево"),
                                draft.x,
                                -100..100,
                                "%",
                                palette,
                                enabled = !saving,
                                showTicks = false
                            ) { onDraftChange(draft.withX(it)) }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 18.dp)
                    ) {
                        Column(Modifier.weight(1f)) {
                            MapNumberLine(
                                language.choose("Масштаб картинки", "Image scale", "Масштаб картинки"),
                                language.choose("Змінює картинку всередині області HUD", "Changes the image inside the HUD area", "Меняет картинку внутри области HUD"),
                                draft.scale,
                                20..300,
                                "%",
                                palette,
                                enabled = !saving,
                                showTicks = false
                            ) { onDraftChange(draft.withScale(it)) }
                        }
                        Column(Modifier.weight(1f)) {
                            MapNumberLine(
                                language.choose("Картинка вгору–вниз", "Image up–down", "Картинка вверх–вниз"),
                                language.choose("Мінус — вгору, плюс — вниз", "Minus — up, plus — down", "Минус — вверх, плюс — вниз"),
                                draft.y,
                                -100..100,
                                "%",
                                palette,
                                enabled = !saving,
                                showTicks = false
                            ) { onDraftChange(draft.withY(it)) }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        colorTitles.forEachIndexed { index, title ->
                            WidgetColorLine(title, colorValues[index], palette, !saving,
                                verticalPadding = 6.dp) {
                                choosingColor = index
                            }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                ) {
                    HudButton(
                        language.choose("Зберегти", "Save", "Сохранить"),
                        palette,
                        primary = true,
                        enabled = editor.canSave && !saving,
                        onClick = { focusManager.clearFocus(); onSave() }
                    )
                    HudButton(
                        language.choose("Закрити", "Close", "Закрыть"),
                        palette,
                        onClick = onClose
                    )
                }
            }
        }
    }
    if (choosingColor in colorTitles.indices) {
        WidgetColorPicker(
            initialArgb = colorValues[choosingColor], title = colorTitles[choosingColor],
            copy = when (language) { Language.Ua -> uaCopy(); Language.En -> enCopy(); Language.Ru -> ruCopy() },
            palette = palette, onDismiss = { choosingColor = -1 },
            onSelect = { color ->
                val colors = colorValues.toMutableList()
                colors[choosingColor] = color
                onDraftChange(draft.withPalette(com.bydhud.mapcapture.MapPalette(colors[0], colors[1], colors[2], colors[3])))
                choosingColor = -1
            }
        )
    }
}

@Composable
private fun TransferProfileEditorDialog(
    draft: SteeringTransferDraft,
    apps: List<InstalledTransferAppCatalog.Entry>,
    pressModes: List<String>,
    windowProfiles: List<String>,
    conflictSummary: String?,
    language: Language,
    palette: Palette,
    onDraftChange: (SteeringTransferDraft) -> Unit,
    onSelectButton: () -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val pressIndex = when (draft.pressMode) {
        SteeringTransferPreferences.PRESS_HOLD -> 1
        SteeringTransferPreferences.PRESS_DOUBLE -> 2
        else -> 0
    }
    val windowIndex = when (draft.windowProfile) {
        SteeringTransferPreferences.PROFILE_PARTIAL -> 1
        SteeringTransferPreferences.PROFILE_FULL -> 2
        else -> 0
    }
    val canSave = draft.keyCode >= 0 && draft.packageName.isNotBlank()
        && conflictSummary == null
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            modifier = Modifier
                .width(860.dp)
                .heightIn(max = 650.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .verticalScroll(rememberScrollState())
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                if (draft.id == null) language.choose("Створення профілю перенесення",
                    "Create transfer profile", "Создание профиля переноса")
                else language.choose("Редагування профілю перенесення",
                    "Edit transfer profile", "Редактирование профиля переноса"),
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.field)
                    .border(1.dp, palette.border, RoundedCornerShape(8.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(language.choose("Кнопка та тип натискання", "Button and press type", "Кнопка и тип нажатия"),
                    color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HudButton(language.choose("Вибрати кнопку", "Select button", "Выбрать кнопку"), palette,
                        primary = true, width = 190.dp, onClick = onSelectButton)
                    HudReadOnlyField(
                        if (draft.keyCode < 0) {
                            language.choose("Кнопку не вибрано", "No button selected", "Кнопка не выбрана")
                        } else steeringButtonLabel(draft.keyCode, language),
                        palette,
                        Modifier.weight(1f)
                    )
                    HudDropdown(
                        selectedIndex = pressIndex,
                        options = pressModes,
                        palette = palette,
                        width = 170.dp,
                        onSelected = { index ->
                            onDraftChange(draft.copy(pressMode = when (index) {
                                1 -> SteeringTransferPreferences.PRESS_HOLD
                                2 -> SteeringTransferPreferences.PRESS_DOUBLE
                                else -> SteeringTransferPreferences.PRESS_SINGLE
                            }))
                        }
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(language.choose("Застосунок", "Application", "Приложение"), color = palette.text,
                        fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                        modifier = Modifier.weight(1f))
                    HudTransferAppDropdown(
                        entries = apps,
                        selectedPackage = draft.packageName,
                        language = language,
                        palette = palette,
                        width = 350.dp,
                        onSelected = { onDraftChange(draft.copy(packageName = it)) }
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(language.choose("Профіль перенесення на приборку", "Dashboard transfer profile", "Профиль переноса на приборку"),
                        color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                        modifier = Modifier.weight(1f))
                    HudDropdown(
                        selectedIndex = windowIndex,
                        options = windowProfiles,
                        palette = palette,
                        width = 240.dp,
                        onSelected = { index ->
                            onDraftChange(draft.copy(windowProfile = when (index) {
                                1 -> SteeringTransferPreferences.PROFILE_PARTIAL
                                2 -> SteeringTransferPreferences.PROFILE_FULL
                                else -> SteeringTransferPreferences.PROFILE_SELECTED
                            }))
                        }
                    )
                }
            }
            if (conflictSummary != null) {
                Text(
                    language.choose("Такий профіль уже створено: $conflictSummary",
                        "This profile already exists: $conflictSummary",
                        "Такой профиль уже создан: $conflictSummary"),
                    color = palette.yellow,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 21.sp
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudButton(language.choose("Зберегти", "Save", "Сохранить"), palette, primary = true,
                    enabled = canSave, width = 150.dp, onClick = onSave)
                HudButton(language.choose("Скасувати", "Cancel", "Отмена"), palette,
                    width = 150.dp, onClick = onDismiss)
                Spacer(Modifier.weight(1f))
                if (onDelete != null) {
                    HudButton(language.choose("Видалити", "Delete", "Удалить"), palette,
                        destructive = true, width = 150.dp, onClick = onDelete)
                }
            }
        }
    }
}

@Composable
private fun TransferProfileDeleteConfirmDialog(
    summary: String,
    language: Language,
    palette: Palette,
    onNo: () -> Unit,
    onYes: () -> Unit
) {
    Dialog(onDismissRequest = onNo, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            modifier = Modifier
                .width(700.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(language.choose("Видалення профілю", "Delete profile", "Удалить профиль"), color = palette.text,
                fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(
                language.choose("Ви впевнені, що хочете видалити профіль:\n$summary?",
                    "Are you sure you want to delete this profile:\n$summary?",
                    "Вы уверены, что хотите удалить профиль:\n$summary?"),
                color = palette.text, fontSize = 16.sp, lineHeight = 23.sp
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
                HudButton(language.choose("Так", "Yes", "Да"), palette, destructive = true,
                    width = 138.dp, onClick = onYes)
                HudButton(language.choose("Ні", "No", "Нет"), palette, width = 138.dp, onClick = onNo)
            }
        }
    }
}

@Composable
private fun HudReadOnlyField(
    value: String,
    palette: Palette,
    modifier: Modifier = Modifier
) {
    Box(
        modifier
            .height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(palette.field)
            .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            value,
            color = palette.text,
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun HudTransferAppDropdown(
    entries: List<InstalledTransferAppCatalog.Entry>,
    selectedPackage: String,
    language: Language,
    palette: Palette,
    width: Dp,
    onSelected: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = remember(entries, selectedPackage) {
        InstalledTransferAppCatalog.selectionOrFallback(entries, selectedPackage)
    }
    val hasSelection = selectedPackage.isNotBlank()
    val fieldText = if (hasSelection) selected.label() else {
        language.choose("Вибрати застосунок для перенесення", "Select app to transfer", "Выбрать приложение для переноса")
    }
    val selectedBackground = palette.accent.copy(alpha = if (palette.dark) 0.20f else 0.04f)
    val fieldBackground = if (entries.isNotEmpty()) selectedBackground
        else palette.accent.copy(alpha = if (palette.dark) 0.78f else 0.08f)
    Box(Modifier.width(width)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(7.dp))
                .border(1.dp, palette.accent, RoundedCornerShape(7.dp))
                .background(fieldBackground)
                .clickable(enabled = entries.isNotEmpty()) { expanded = true }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (hasSelection) {
                TransferAppIcon(selected, palette)
                Spacer(Modifier.width(9.dp))
            }
            Text(
                fieldText,
                color = if (palette.dark) Color.White else palette.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text("▾", color = palette.text.copy(alpha = 0.78f), fontSize = 18.sp)
        }
        if (expanded) {
            Popup(
                popupPositionProvider = HudDropdownPositionProvider,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                LazyColumn(
                    Modifier
                        .width(width)
                        .heightIn(max = 330.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
                        .background(palette.panel)
                ) {
                    items(entries.size, key = { entries[it].packageName() }) { index ->
                        val entry = entries[index]
                        val selectedRow = entry.packageName() == selectedPackage
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .background(
                                    if (selectedRow) selectedBackground
                                    else Color.Transparent
                                )
                                .clickable {
                                    onSelected(entry.packageName())
                                    expanded = false
                                }
                                .padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TransferAppIcon(entry, palette)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    entry.label(),
                                    color = palette.text,
                                    fontSize = 14.sp,
                                    fontWeight = if (selectedRow) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    entry.packageName(),
                                    color = palette.muted,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (index < entries.lastIndex) Divider(palette)
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferAppIcon(
    entry: InstalledTransferAppCatalog.Entry,
    palette: Palette
) {
    if (entry.isFallback()) {
        Icon(
            painterResource(R.drawable.ic_options_open_in_new),
            contentDescription = null,
            tint = palette.muted,
            modifier = Modifier.size(30.dp)
        )
        return
    }
    val bitmap = remember(entry.packageName(), entry.icon()) {
        entry.icon().toBitmap().asImageBitmap()
    }
    Image(
        bitmap = bitmap,
        contentDescription = null,
        contentScale = ContentScale.Fit,
        modifier = Modifier.size(30.dp)
    )
}

@Composable
private fun SteeringButtonCaptureDialog(
    language: Language,
    palette: Palette,
    onDismiss: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            Modifier
                .width(560.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(palette.surface)
                .border(1.dp, palette.borderStrong, RoundedCornerShape(8.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                language.choose("Натисніть кнопку на кермі...", "Press a steering-wheel button...", "Нажмите кнопку на руле..."),
                color = palette.text,
                fontSize = 22.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                language.choose(
                    "Під час роботи вибраного застосунку призначена кнопка не виконуватиме штатну дію",
                    "While the selected app is active, the assigned button will not perform its original action",
                    "Пока выбранное приложение активно, назначенная кнопка не будет выполнять штатное действие"),
                color = palette.muted,
                fontSize = 13.sp
            )
            HudButton(
                language.choose("Скасувати", "Cancel", "Отмена"),
                palette,
                width = 0.dp,
                modifier = Modifier.fillMaxWidth(),
                onClick = onDismiss
            )
        }
    }
}

@Composable
private fun HudDropdown(
    selectedIndex: Int,
    options: List<String>,
    palette: Palette,
    width: Dp,
    enabled: Boolean = true,
    optionIcons: List<Int?> = emptyList(),
    disabledOptions: Set<Int> = emptySet(),
    onSelected: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val safeIndex = selectedIndex.coerceIn(options.indices)
    val rowHeight = 40.dp
    val selectedBackground = palette.accent.copy(alpha = if (palette.dark) 0.20f else 0.04f)
    val selectedContent = if (palette.dark) Color.White else palette.text
    val fieldBackground = if (enabled) selectedBackground else palette.panelAlt
    val fieldBorder = if (enabled) palette.accent else palette.borderStrong
    val fieldContent = if (enabled) selectedContent else palette.muted.copy(alpha = 0.62f)

    Box(modifier = Modifier.width(width)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(rowHeight)
                .clip(RoundedCornerShape(6.dp))
                .border(1.dp, fieldBorder, RoundedCornerShape(6.dp))
                .background(fieldBackground)
                .clickable(enabled = enabled) { expanded = true }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            optionIcons.getOrNull(safeIndex)?.let {
                Box(Modifier.align(Alignment.CenterStart).padding(start = 8.dp)) {
                    WidgetOptionIcon(it, fieldContent)
                }
            }
            Text(
                text = options[safeIndex],
                color = fieldContent,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
            )
            Text(
                text = "▾",
                color = fieldContent.copy(alpha = 0.78f),
                fontSize = 18.sp,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }
        if (expanded && enabled) {
            Popup(
                popupPositionProvider = HudDropdownPositionProvider,
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                Column(
                    modifier = Modifier
                        .width(width)
                        .clip(RoundedCornerShape(6.dp))
                        .border(1.dp, palette.borderStrong, RoundedCornerShape(6.dp))
                        .background(palette.panel)
                ) {
                    options.forEachIndexed { index, option ->
                        val optionEnabled = index !in disabledOptions
                        val optionColor = when {
                            !optionEnabled -> palette.muted.copy(alpha = 0.62f)
                            index == safeIndex && palette.dark -> Color.White
                            else -> palette.text
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(rowHeight)
                                .background(if (index == safeIndex) selectedBackground else Color.Transparent)
                                .clickable(enabled = optionEnabled) {
                                    onSelected(index)
                                    expanded = false
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            optionIcons.getOrNull(index)?.let {
                                Box(Modifier.align(Alignment.CenterStart).padding(start = 8.dp)) {
                                    WidgetOptionIcon(it, optionColor)
                                }
                            }
                            Text(
                                text = option,
                                color = optionColor,
                                fontSize = 14.sp,
                                fontWeight = if (index == safeIndex) FontWeight.SemiBold else FontWeight.Normal,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp)
                            )
                            if (index < options.lastIndex) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .height(1.dp)
                                        .background(palette.border)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WidgetOptionIcon(kind: Int, tint: Color) {
    Canvas(Modifier.size(18.dp)) {
        if (kind == 1) {
            drawRect(tint, style = Stroke(width = 2.dp.toPx()))
        } else {
            drawCircle(tint, radius = size.minDimension * 0.38f, style = Stroke(width = 2.dp.toPx()))
        }
    }
}

private object HudDropdownPositionProvider : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val anchoredX = if (layoutDirection == LayoutDirection.Ltr) {
            anchorBounds.left
        } else {
            anchorBounds.right - popupContentSize.width
        }
        val below = anchorBounds.bottom
        val above = anchorBounds.top - popupContentSize.height
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val y = when {
            below + popupContentSize.height <= windowSize.height -> below
            above >= 0 -> above
            else -> below.coerceIn(0, maxY)
        }
        return IntOffset(anchoredX.coerceIn(0, maxX), y)
    }
}

@Composable
private fun HudIntegerStepper(
    value: Int,
    palette: Palette,
    enabled: Boolean,
    minValue: Int = 1,
    maxValue: Int? = 10,
    fallbackValue: Int = 5,
    onValueChange: (Int) -> Unit
) {
    val current = value.takeIf { isValidHudInteger(it, minValue, maxValue) }
        ?: fallbackValue
    var textValue by remember(value, minValue, maxValue, fallbackValue) {
        mutableStateOf(current.toString())
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        HudButton(
            text = "-",
            palette = palette,
            width = 42.dp,
            enabled = enabled && current > minValue,
            onClick = { onValueChange(current - 1) }
        )
        BasicTextField(
            value = textValue,
            onValueChange = { rawValue ->
                val candidate = rawValue.filterIndexed { index, char ->
                    char.isDigit() || (minValue < 0 && index == 0 && char == '-')
                }
                val signedDraft = minValue < 0 && candidate == "-"
                if (signedDraft || candidate.isEmpty() || isValidHudInteger(
                        candidate.toIntOrNull(), minValue, maxValue
                    )) {
                    textValue = candidate
                    candidate.toIntOrNull()?.let(onValueChange)
                }
            },
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            textStyle = TextStyle(
                color = if (enabled) palette.text else palette.muted.copy(alpha = 0.62f),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            ),
            modifier = Modifier
                .width(52.dp)
                .onFocusChanged { focusState ->
                    if (enabled && !focusState.isFocused && !isValidHudInteger(
                            textValue.toIntOrNull(), minValue, maxValue
                        )) {
                        textValue = fallbackValue.toString()
                        onValueChange(fallbackValue)
                    }
                },
            decorationBox = { innerTextField ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(7.dp))
                        .border(
                            1.dp,
                            if (enabled) palette.borderStrong else palette.border,
                            RoundedCornerShape(7.dp)
                        )
                        .background(if (enabled) palette.field else palette.panelAlt),
                    contentAlignment = Alignment.Center
                ) {
                    innerTextField()
                }
            }
        )
        HudButton(
            text = "+",
            palette = palette,
            width = 42.dp,
            enabled = enabled && current < (maxValue ?: Int.MAX_VALUE),
            onClick = { onValueChange(current + 1) }
        )
    }
}

private fun isValidHudInteger(value: Int?, minValue: Int, maxValue: Int?): Boolean =
    value != null && value >= minValue && (maxValue == null || value <= maxValue)

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
private fun SwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    palette: Palette,
    enabled: Boolean = true,
    onHelp: (() -> Unit)? = null,
    rowFill: Color = Color.Transparent,
    verticalPadding: Dp = 14.dp,
    onChecked: (Boolean) -> Unit
) {
    val switchControl = remember { mutableStateOf<SwitchExternalControl?>(null) }
    val rowEnabled = enabled && switchControl.value?.pending != true
    val press = rememberPressFeedback(rowEnabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowFill, RoundedCornerShape(7.dp))
            .padding(horizontal = 14.dp, vertical = verticalPadding)
            .background(pressBackground(Color.Transparent, palette, press.pressed), RoundedCornerShape(7.dp))
            .then(press.modifier)
            .toggleable(
                value = checked,
                enabled = rowEnabled,
                role = Role.Switch,
                interactionSource = press.interactionSource,
                indication = null,
                onValueChange = { switchControl.value?.trigger?.invoke() }
            )
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (enabled) palette.text else palette.muted.copy(alpha = 0.62f),
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
            if (hint.isNotBlank()) {
                Text(
                    rowExplanation(hint),
                    color = palette.muted.copy(alpha = if (enabled) 1f else 0.52f),
                    fontSize = 13.sp
                )
            }
        }
        if (onHelp != null) {
            HudHelpButton(palette, onHelp)
            Spacer(Modifier.width(10.dp))
        }
        HudSwitch(
            checked,
            onChecked,
            palette,
            enabled = enabled,
            externalControl = switchControl
        )
    }
}

@Composable
//updates shared state here so freshness and lifecycle checks use the same evidence.
private fun UpdateCheckLine(
    title: String,
    hint: String,
    buttonText: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onCheckClick: () -> Unit,
    palette: Palette
) {
    val switchControl = remember { mutableStateOf<SwitchExternalControl?>(null) }
    val rowEnabled = switchControl.value?.pending != true
    val press = rememberPressFeedback(rowEnabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(7.dp))
            .background(pressBackground(Color.Transparent, palette, press.pressed))
            .then(press.modifier)
            .toggleable(
                value = checked,
                enabled = rowEnabled,
                role = Role.Switch,
                interactionSource = press.interactionSource,
                indication = null,
                onValueChange = { switchControl.value?.trigger?.invoke() }
            )
            .semantics(mergeDescendants = true) {}
    ) {
        SettingRow(title, hint, palette) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                HudButton(buttonText, palette, width = 190.dp, onClick = onCheckClick)
                HudSwitch(
                    checked,
                    onCheckedChange,
                    palette,
                    externalControl = switchControl
                )
            }
        }
    }
}

@Composable
//renders this UI section here so screen structure stays traceable during preview and car testing.
internal fun ActionRow(
    title: String,
    hint: String,
    palette: Palette,
    verticalPadding: Dp = 12.dp,
    enabled: Boolean = true,
    onHelp: (() -> Unit)? = null,
    rowFill: Color = Color.Transparent,
    toggleChecked: Boolean? = null,
    onToggle: ((Boolean) -> Unit)? = null,
    switchControl: MutableState<SwitchExternalControl?>? = null,
    action: @Composable () -> Unit
) {
    val toggleValue = toggleChecked
    val toggle = onToggle
    val toggleEnabled = enabled && switchControl?.value?.pending != true
    val togglePress = if (toggle != null && toggleValue != null) {
        rememberPressFeedback(toggleEnabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    } else null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowFill)
            .then(
                if (togglePress != null && toggleValue != null && toggle != null) {
                    Modifier
                        .background(pressBackground(Color.Transparent, palette, togglePress.pressed))
                        .then(togglePress.modifier)
                        .toggleable(
                            value = toggleValue,
                            enabled = toggleEnabled,
                            role = Role.Switch,
                            interactionSource = togglePress.interactionSource,
                            indication = null,
                            onValueChange = { selected ->
                                val trigger = switchControl?.value?.trigger
                                if (trigger != null) trigger() else toggle(selected)
                            }
                        )
                } else Modifier
            )
            .padding(horizontal = 14.dp, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (enabled) palette.text else palette.muted.copy(alpha = 0.62f),
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp
            )
            Text(
                rowExplanation(hint),
                color = palette.muted.copy(alpha = if (enabled) 1f else 0.52f),
                fontSize = 13.sp
            )
        }
        Spacer(Modifier.width(10.dp))
        if (onHelp != null) {
            HudHelpButton(palette, onHelp)
            Spacer(Modifier.width(6.dp))
            action()
        } else {
            action()
        }
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun CodeBlock(text: String, palette: Palette, compact: Boolean = false, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, palette.border, RoundedCornerShape(7.dp))
            .background(if (palette.dark) Color(0xFF0C1219) else Color(0xFFF7FAFD))
            .padding(if (compact) 10.dp else 14.dp)
    ) {
        Text(text, color = palette.muted, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun Divider(palette: Palette) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(palette.border)
    )
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
internal fun HudButton(
    text: String,
    palette: Palette,
    primary: Boolean = false,
    enabled: Boolean = true,
    destructive: Boolean = false,
    width: Dp = 150.dp,
    modifier: Modifier = Modifier,
    highlightOnPress: Boolean = true,
    mainBackground: Boolean = false,
    icon: ImageVector? = null,
    horizontalPadding: Dp = 12.dp,
    fontStyle: FontStyle = FontStyle.Normal,
    onClick: () -> Unit
) {
    val base = if (width == 0.dp) modifier.height(44.dp) else modifier.width(width).height(44.dp)
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    val baseBackground = when {
        !enabled -> palette.disabled
        destructive -> palette.redSoft
        primary -> palette.accent.copy(alpha = if (palette.dark) 0.82f else 0.08f)
        mainBackground -> palette.background
        else -> palette.panelAlt
    }
    val renderedBackground = if (!highlightOnPress) baseBackground else if (destructive && press.pressed) {
        palette.red.copy(alpha = if (palette.dark) 0.30f else 0.18f)
    } else {
        pressBackground(baseBackground, palette, press.pressed)
    }
    Box(
        modifier = base
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, when {
                destructive -> palette.red
                primary -> palette.accent
                else -> palette.borderStrong
            }, RoundedCornerShape(7.dp))
            .background(renderedBackground)
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center
    ) {
        val tint = when {
            !enabled -> palette.muted.copy(alpha = 0.55f)
            destructive -> palette.red
            primary && palette.dark -> Color.White
            else -> palette.text
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = tint)
            Text(text, color = tint, fontWeight = FontWeight.SemiBold, fontStyle = fontStyle,
                fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
//keeps destructive icon actions visually distinct while reusing the same tap scale feedback.
internal fun HudIconButton(
    @DrawableRes
    icon: Int,
    contentDescription: String,
    palette: Palette,
    tint: Color,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    val baseBackground = tint.copy(alpha = if (palette.dark) 0.20f else 0.12f)
    val pressedBackground = tint.copy(alpha = if (palette.dark) 0.88f else 0.72f)
    Box(
        modifier = modifier
            .size(42.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, tint.copy(alpha = 0.85f), RoundedCornerShape(7.dp))
            .background(if (press.pressed) pressedBackground else baseBackground)
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(6.dp),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(id = icon),
            contentDescription = contentDescription,
            tint = when {
                !enabled -> palette.muted.copy(alpha = 0.55f)
                press.pressed -> Color.White
                else -> tint
            },
            modifier = Modifier.size(28.dp)
        )
    }
}

@Composable
private fun HudHelpButton(palette: Palette, onClick: () -> Unit) {
    val press = rememberPressFeedback(true, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
            .background(pressBackground(palette.panelAlt, palette, press.pressed))
            .then(press.modifier)
            .clickable(
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .semantics { contentDescription = "Help" },
        contentAlignment = Alignment.Center
    ) {
        Text("?", color = if (press.pressed) Color.White else palette.text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ShareIconLabelButton(
    label: String,
    palette: Palette,
    enabled: Boolean,
    width: Dp,
    primary: Boolean = false,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Row(
        modifier = Modifier.width(width).height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, if (primary) palette.accent else palette.borderStrong, RoundedCornerShape(7.dp))
            .background(pressBackground(if (!enabled) palette.disabled else if (primary) palette.accent.copy(alpha = if (palette.dark) 0.82f else 0.08f) else palette.panelAlt, palette, press.pressed))
            .then(press.modifier)
            .clickable(enabled = enabled, interactionSource = press.interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_share),
            contentDescription = null,
            tint = if (enabled && primary && palette.dark) Color.White else if (enabled) palette.accent else palette.muted.copy(alpha = 0.55f),
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            color = if (enabled && primary && palette.dark) Color.White else if (enabled) palette.text else palette.muted.copy(alpha = 0.55f),
            fontWeight = FontWeight.SemiBold,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun CompactSwitchBox(
    label: String,
    checked: Boolean,
    palette: Palette,
    width: Dp,
    modifier: Modifier = Modifier,
    onChecked: (Boolean) -> Unit
) {
    val switchControl = remember { mutableStateOf<SwitchExternalControl?>(null) }
    val rowEnabled = switchControl.value?.pending != true
    val press = rememberPressFeedback(rowEnabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Row(
        modifier = modifier
            .width(width)
            .height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(7.dp))
            .background(pressBackground(palette.panelAlt, palette, press.pressed))
            .then(press.modifier)
            .toggleable(
                value = checked,
                enabled = rowEnabled,
                role = Role.Switch,
                interactionSource = press.interactionSource,
                indication = null,
                onValueChange = { switchControl.value?.trigger?.invoke() }
            )
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.weight(1f))
        HudSwitch(checked, onChecked, palette, compact = true, externalControl = switchControl)
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
internal fun HudSwitch(
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
    palette: Palette,
    compact: Boolean = false,
    enabled: Boolean = true,
    externalControl: MutableState<SwitchExternalControl?>? = null
) {
    val width = if (compact) 42.dp else 56.dp
    val height = if (compact) 27.dp else 32.dp
    val knobOff = if (compact) 16.dp else 19.dp
    val knobPending = if (compact) 18.dp else 22.dp
    val knobOn = if (compact) 20.dp else 25.dp
    val pendingHolder = remember { mutableStateOf<SwitchPendingState?>(null) }
    val pendingState = pendingHolder.value
    val isPending = pendingState != null
    val press = rememberPressFeedback(enabled && !isPending, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    val scope = rememberCoroutineScope()
    val latestOnChecked by rememberUpdatedState(onChecked)
    val latestChecked by rememberUpdatedState(checked)
    val triggerToggle = remember(scope, enabled) {
        {
            if (enabled && pendingHolder.value == null) {
                val from = latestChecked
                val target = !from
                pendingHolder.value = SwitchPendingState(
                    from = from,
                    target = target,
                    startedAtMs = SystemClock.elapsedRealtime()
                )
                scope.launch {
                    latestOnChecked(target)
                    val deadline = SystemClock.elapsedRealtime() + SWITCH_PENDING_TIMEOUT_MS
                    while (SystemClock.elapsedRealtime() < deadline) {
                        if (latestChecked == target) {
                            pendingHolder.value = null
                            return@launch
                        }
                        delay(50L)
                    }
                    pendingHolder.value = null
                }
            }
        }
    }
    val trackChecked = pendingState?.from ?: checked
    val knobSize by animateDpAsState(
        targetValue = when {
            isPending -> knobPending
            checked -> knobOn
            else -> knobOff
        },
        animationSpec = tween(durationMillis = 140),
        label = "switchKnobSize"
    )
    val knobOffset by animateDpAsState(
        targetValue = when {
            isPending -> (width - knobPending) / 2f
            checked -> width - knobOn - 3.dp
            else -> 3.dp
        },
        animationSpec = tween(durationMillis = 140),
        label = "switchKnobOffset"
    )
    SideEffect {
        externalControl?.value = SwitchExternalControl(triggerToggle, isPending)
    }
    Box(
        modifier = Modifier
            .size(width = width, height = height)
            .clip(RoundedCornerShape(100.dp))
            .background(
                pressBackground(
                    if (enabled && trackChecked) palette.accent else palette.disabled,
                    palette,
                    press.pressed
                )
            )
            .then(press.modifier)
            .toggleable(
                value = trackChecked,
                enabled = enabled && !isPending,
                role = Role.Switch,
                interactionSource = press.interactionSource,
                indication = null,
                onValueChange = { triggerToggle() }
            )
            .then(if (externalControl != null) Modifier.clearAndSetSemantics {} else Modifier)
            .padding(0.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .size(knobSize)
                .offset(x = knobOffset, y = 0.dp)
                .clip(RoundedCornerShape(100.dp))
                .background(
                    if (enabled) {
                        if (trackChecked) Color(0xFFD9ECFF) else Color(0xFFD8E3EE)
                    } else {
                        palette.muted.copy(alpha = 0.45f)
                    }
                )
        )
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
internal fun Segmented(
    left: String,
    right: String,
    leftActive: Boolean,
    palette: Palette,
    onLeft: () -> Unit,
    onRight: () -> Unit,
    itemWidth: Dp = 64.dp,
    third: String? = null,
    thirdActive: Boolean = false,
    onThird: () -> Unit = {},
    enabled: Boolean = true
) {
    val selectionOffset by animateDpAsState(
        targetValue = when { thirdActive -> itemWidth * 2; leftActive -> 0.dp; else -> itemWidth },
        animationSpec = tween(durationMillis = 140),
        label = "segmentedSelectionOffset"
    )
    Box(
        modifier = Modifier
            .selectableGroup()
            .alpha(if (enabled) 1f else 0.5f)
            .height(42.dp)
            .clip(RoundedCornerShape(22.dp))
            .border(1.dp, palette.borderStrong, RoundedCornerShape(22.dp))
            .background(palette.panelAlt)
            .padding(5.dp)
    ) {
        Box(
            Modifier
                .offset(x = selectionOffset)
                .width(itemWidth)
                .height(32.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(palette.accent)
        )
        Row {
            SegmentedItem(left, leftActive, palette, itemWidth, onLeft, enabled)
            SegmentedItem(right, !leftActive && !thirdActive, palette, itemWidth, onRight, enabled)
            if (third != null) SegmentedItem(third, thirdActive, palette, itemWidth, onThird, enabled)
        }
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun SegmentedItem(
    text: String,
    active: Boolean,
    palette: Palette,
    itemWidth: Dp,
    onClick: () -> Unit,
    enabled: Boolean = true,
    fontSize: TextUnit = 14.sp
) {
    val press = rememberPressFeedback(enabled, releaseHoldMillis = VISUAL_PRESS_HOLD_MS)
    Box(
        modifier = Modifier
            .height(32.dp)
            .width(itemWidth)
            .clip(RoundedCornerShape(18.dp))
            .background(pressBackground(Color.Transparent, palette, press.pressed))
            .then(press.modifier)
            .selectable(
                selected = active,
                enabled = enabled,
                role = Role.RadioButton,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = if (active) Color.White else palette.muted, fontWeight = FontWeight.SemiBold, fontSize = fontSize)
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun Pill(text: String, color: Color, background: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(background)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun StatusChip(text: String, kind: ChipKind, palette: Palette, width: Dp) {
    val colors = when (kind) {
        ChipKind.Green -> palette.green to palette.greenSoft
        ChipKind.Yellow -> palette.yellow to palette.yellowSoft
        ChipKind.Red -> palette.red to palette.redSoft
        ChipKind.Neutral -> palette.muted to palette.disabled
    }
    Pill(text, colors.first, colors.second, Modifier.width(width))
}

//defines class UI/state support so Compose code can keep rendering intent explicit.
private enum class ChipKind {
    Green,
    Yellow,
    Red,
    Neutral
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun HudStatusPill(status: String, copy: Copy, palette: Palette) {
    val normalized = status.lowercase()
    val text = when (normalized) {
        "running" -> copy.hudRunning
        "failed" -> copy.hudFailed
        else -> copy.hudIdle
    }
    val colors = when (normalized) {
        "running" -> palette.green to palette.greenSoft
        "failed" -> palette.red to palette.redSoft
        else -> palette.muted to palette.disabled
    }
    Pill(text, colors.first, colors.second)
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun BottomTabs(copy: Copy, palette: Palette, selected: RuntimeTab, onSelect: (RuntimeTab) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(58.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .background(palette.panel)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        TabButton(copy.apps, RuntimeTab.Apps, selected, palette, Modifier.weight(1f), onSelect)
        TabButton(copy.main, RuntimeTab.Options, selected, palette, Modifier.weight(1f), onSelect)
        TabButton(copy.storage, RuntimeTab.Storage, selected, palette, Modifier.weight(1f), onSelect)
        TabButton(copy.patch, RuntimeTab.Patch, selected, palette, Modifier.weight(1f), onSelect)
        TabButton(copy.hudCheck, RuntimeTab.HudCheck, selected, palette, Modifier.weight(1f), onSelect)
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun TabButton(
    text: String,
    tab: RuntimeTab,
    selected: RuntimeTab,
    palette: Palette,
    modifier: Modifier,
    onSelect: (RuntimeTab) -> Unit
) {
    val active = tab == selected
    val press = rememberPressFeedback()
    val baseBackground = if (active) palette.active else Color.Transparent
    Row(
        modifier = modifier
            .fillMaxHeight()
            .then(if (active) Modifier.guideAnchor("tab") else Modifier)
            .clip(RoundedCornerShape(6.dp))
            .border(1.dp, if (active) palette.accent else Color.Transparent, RoundedCornerShape(6.dp))
            .background(pressBackground(baseBackground, palette, press.pressed))
            .then(press.modifier)
            .clickable(
                interactionSource = press.interactionSource,
                indication = null
            ) { onSelect(tab) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        TabIcon(tab, palette, active)
        Spacer(Modifier.width(9.dp))
        Text(text, color = if (active) palette.text else palette.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

@Composable
//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun TabIcon(tab: RuntimeTab, palette: Palette, active: Boolean) {
    Icon(
        painter = painterResource(id = iconFor(tab)),
        contentDescription = null,
        tint = if (active) palette.text else palette.muted,
        modifier = Modifier.size(20.dp)
    )
}

//keeps tab icon resources local so production does not pull the full material-icons-extended dex payload.
@DrawableRes
private fun iconFor(tab: RuntimeTab): Int = when (tab) {
    RuntimeTab.Options -> R.drawable.ic_tab_options
    RuntimeTab.Apps -> R.drawable.ic_tab_apps
    RuntimeTab.Storage -> R.drawable.ic_tab_storage
    RuntimeTab.Patch -> R.drawable.ic_tab_patch
    RuntimeTab.HudCheck -> R.drawable.ic_tab_manual
}

//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun appLabel(row: MainActivity.ComposeAppRow): String {
    return when (row.packageName) {
        "com.waze" -> "Waze"
        "com.google.android.apps.maps", "app.revanced.android.apps.maps" -> "Google Maps"
        "com.iternio.abrpapp" -> "A Better Routeplanner"
        else -> row.label.ifBlank { row.packageName }
    }
}

private fun sanitizeStorageLimitInput(value: String): String {
    val digits = value.filter { it.isDigit() }.take(2)
    if (digits.isEmpty()) return ""
    return digits.toIntOrNull()?.coerceIn(1, 10)?.toString() ?: "5"
}

//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun formatBytes(bytes: Long, copy: Copy): String {
    val gb = bytes / 1_000_000_000.0
    val mb = bytes / 1_000_000.0
    return if (gb >= 1.0) {
        "${String.format(Locale.US, "%.1f", gb)} ${gbUnit(copy)}"
    } else {
        "${String.format(Locale.US, "%.1f", mb)} ${mbUnit(copy)}"
    }
}

//formats the storage quota compactly so the status pill remains stable on the car tablet.
private fun formatStorageUsage(bytes: Long, limitGb: Int, copy: Copy): String {
    val usedGb = bytes / 1_000_000_000.0
    return "${String.format(Locale.US, "%.1f", usedGb)}/$limitGb ${gbUnit(copy)}"
}

//maps usage ratio to the approved green/yellow/red storage states.
private fun storageUsageColors(bytes: Long, limitGb: Int, palette: Palette): Pair<Color, Color> {
    val ratio = if (limitGb <= 0) 0.0 else bytes / (limitGb * 1_000_000_000.0)
    return when {
        ratio <= 0.5 -> palette.green to palette.greenSoft
        ratio <= 0.9 -> palette.yellow to palette.yellowSoft
        else -> palette.red to palette.redSoft
    }
}

private fun gbUnit(copy: Copy): String =
    copy.language.choose("ГБ", "GB", "ГБ")

private fun mbUnit(copy: Copy): String =
    copy.language.choose("МБ", "MB", "МБ")

//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun sessionLabel(count: Int, copy: Copy): String {
    if (copy.language == Language.En) {
        return if (count == 1) "session" else "sessions"
    }
    val mod100 = count % 100
    val mod10 = count % 10
    return when (copy.language) {
        Language.Ua -> when {
            mod100 in 11..14 -> "сесій"
            mod10 == 1 -> "сесія"
            mod10 in 2..4 -> "сесії"
            else -> "сесій"
        }
        Language.Ru -> when {
            mod100 in 11..14 -> "сессий"
            mod10 == 1 -> "сессия"
            mod10 in 2..4 -> "сессии"
            else -> "сессий"
        }
        Language.En -> error("handled above")
    }
}

//keeps this HUD step isolated so cluster payload behavior stays predictable.
internal fun darkPalette() = Palette(
    dark = true,
    background = Color(0xFF080D12),
    surface = Color(0xFF0E151D),
    panel = Color(0xFF131B25),
    panelAlt = Color(0xFF172231),
    field = Color(0xFF18212C),
    border = Color(0xFF2B3847),
    borderStrong = Color(0xFF40536A),
    text = Color(0xFFF1F6FF),
    muted = Color(0xFFAAB8CA),
    active = Color(0xFF173A5C),
    accent = Color(0xFF1F6FD8),
    green = Color(0xFF54D898),
    greenSoft = Color(0xFF123C2B),
    yellow = Color(0xFFF2C34E),
    yellowSoft = Color(0xFF453817),
    red = Color(0xFFFF8C8C),
    redSoft = Color(0xFF4C252A),
    disabled = Color(0xFF394453)
)

//keeps this HUD step isolated so cluster payload behavior stays predictable.
internal fun lightPalette() = Palette(
    dark = false,
    background = Color(0xFFEAF1F8),
    surface = Color(0xFFFFFFFF),
    panel = Color(0xFFFFFFFF),
    panelAlt = Color(0xFFF0F5FB),
    field = Color(0xFFF7FAFE),
    border = Color(0xFFC9D6E4),
    borderStrong = Color(0xFF6D7D8F),
    text = Color(0xFF121A23),
    muted = Color(0xFF526274),
    active = Color(0xFFD9EAFE),
    accent = Color(0xFF1F6FD8),
    green = Color(0xFF147A55),
    greenSoft = Color(0xFFD8F4E7),
    yellow = Color(0xFF7A5A00),
    yellowSoft = Color(0xFFFFF1C9),
    red = Color(0xFFB42318),
    redSoft = Color(0xFFFFE1E1),
    disabled = Color(0xFFE1E7EF)
)

//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun enCopy() = Copy(
    language = Language.En,
    title = "BYD HUD",
    subtitle = "HUD navigation output | v${BuildConfig.VERSION_NAME}",
    main = "Options",
    apps = "Apps",
    patch = "Patch",
    hudCheck = "HUD check",
    hudRunning = "HUD: running",
    hudIdle = "HUD: idle",
    hudFailed = "HUD: failed",
    adbOk = "ADB: OK",
    adbNotGranted = "ADB: not granted",
    adbChecking = "ADB: checking",
    permissionsOk = "Permissions: OK",
    permissionsMissing = "Permissions: missing",
    ukr = "Укр",
    eng = "ENG",
    ru = "Рос",
    dark = "Dark",
    light = "Light",
    mainHint = "Navigation settings",
    permissionsRuntime = "Permissions and Runtime",
    adbPermissions = "ADB permissions",
    adbHint = "Self-check grants required nav capture permissions automatically when ADB is authorized.",
    grantAdb = "Grant ADB",
    backgroundApps = "Background apps",
    backgroundHint = "Open background management screen.",
    disableBgApps = "Disable BG Apps",
    setupDialogTitle = "Background work",
    setupDialogText = "Check this after every install or update, otherwise DiLink can stop HUD while the app is in the background.",
    setupDialogInstruction = "Set Disable background Apps -> BYD HUD = OFF",
    setupDialogPrimary = "Open",
    setupDialogDismiss = "Got it",
    bootRuntime = "Boot runtime service",
    bootRuntimeHint = "Start HUD automatically after boot, unlock or an app update. Turning this off does not stop the current session.",
    saveScreenshotsLogs = "Save diagnostic screenshots and extended logs",
    saveScreenshotsLogsHint = "Keep Waze and map images, detailed navigation and frame diagnostics, and full log history. Basic events and errors are always logged.",
    checkForUpdates = "Check for updates",
    checkForUpdatesHint = "Check for new version and offer updating",
    checkForUpdatesButton = "Check for updates",
    betaTesting = "Take part in beta-testing",
    betaTestingHint = "Check for experimental version. Usage may be unstable or broken",
    shutdown = "Shutdown",
    shutdownHint = "Stop the app until it is opened again",
    updateTitle = "Update",
    updateCurrentVersion = "Current version:",
    updateAvailableVersion = "Available version:",
    updateHistoryIncomplete = "Some release notes could not be loaded. Check for updates again to retry.",
    updateChecking = "Checking for update...",
    updateLatest = "This is the latest app version",
    updateDownloading = "Downloading update...",
    updateInstallerError = "Android could not open the installer. Try the update again.",
    updateClose = "Close",
    updateAction = "Update",
    basicNavigationOutput = "Basic navigation output",
    extraNavigationOptions = "Extra navigation options",
    dashboardWindowSize = "Dashboard window profile",
    notice = "Notice",
    wazeDirectNotice = "Waze HUD output works best through the direct channel. Supported versions:",
    wazeSupportedVersions = "patched 5.20.0.1",
    pngOutput = "PNG output",
    pngHint = "Send maneuver source image payload.",
    nativeOutput = "Native output",
    nativeHint = "Send native maneuver id.",
    laneOutput = "Lane output",
    laneHint = "Send lane bitmap payload for multi-lane guidance.",
    distanceOutput = "Distance output",
    distanceHint = "Send distance-to-maneuver field in live navigation payload.",
    streetOutput = "Street output",
    streetHint = "Send next road or Waze street text when available.",
    textTransliteration = "Text transliteration",
    textTransliterationHint = "Convert Ukrainian Cyrillic or other scripts to Latin characters for street names and directions if the HUD does not display them correctly.",
    textDirectionOutput = "Text direction output",
    textDirectionOutputHint = "Send text direction in street output (\"Continue straight\") if no street text available. Street output has priority.",
    showWazeAlerts = "Show alerts",
    showWazeAlertsHint = "Display navigation alerts on the HUD.",
    tbtWithoutHudOutput = "Create a TBT card even for an active navigator session without HUD output",
    tbtWithoutHudOutputHint = "The TBT card is also created for an active navigator not selected for HUD output.\nIf two navigators are active, priority goes to the navigator with HUD output, or to the most recently started navigator when no HUD output is selected.",
    switchToTbtOnHudStart = "Switch to the TBT card when HUD output starts",
    switchToTbtOnHudStartHint = "Automatically open the TBT card when navigation output to the HUD starts.",
    showWholeRouteMetrics = "Show ETA/time/distance for entire route",
    showWholeRouteMetricsHint = "Prefer whole-route values. Waze falls back to an available next-stop value when an individual whole-route metric is missing.",
    showEta = "Show ETA",
    showEtaHint = "Show the estimated arrival time in the selected ETA output field.",
    showRemainingTime = "Show remaining time",
    showRemainingTimeHint = "Show the remaining trip time in the selected ETA output field.",
    showRemainingDistance = "Show remaining distance",
    showRemainingDistanceHint = "Show the remaining trip distance in the selected ETA output field.",
    dashboardScreenMode = "Dashboard screen mode",
    dashboardScreenModeHint = "Choose the dashboard screen mode",
    dashboardWidth = "Width",
    dashboardWidthHint = "Window width as a percentage of the dashboard width.",
    dashboardHeight = "Height",
    dashboardHeightHint = "Window height as a percentage of the dashboard height.",
    dashboardOffset = "Horizontal offset",
    dashboardOffsetHint = "Position within the remaining horizontal space: 0% left, 50% center, 100% right.",
    dashboardScale = "Scale",
    dashboardScaleHint = "Scale the projected dashboard content inside the window.",
    smallDistanceClamp = "Small distance clamp",
    smallDistanceHint = "Send 11 m for distances from 0 to 10 m instead of the OEM close marker.",
    appsHint = "Manage navigator output to the HUD and dashboard.",
    lastScan = "Last scan",
    refreshApps = "Refresh apps",
    supportedApps = "Supported navigation apps",
    allApps = "All background apps",
    installed = "installed",
    notInstalled = "not installed",
    running = "running in background",
    notRunning = "not running",
    supported = "supported",
    dashboardUnavailable = "dashboard unavailable",
    logCandidate = "log candidate",
    navigatorAssetsNotice = "Direct HUD output works best with these supported navigator builds",
    navigatorAssetDownload = "Download",
    navigatorAssetInstall = "Install",
    navigatorAssetInstalled = "Installed",
    navigatorAssetStock = "Stock",
    navigatorAssetPatched = "Patched",
    navigatorAssetError = "Error",
    navigatorAssetRetry = "Retry",
    navigatorAssetRestore = "Restore",
    navigatorAssetInstalling = "Installing...",
    navigatorAssetVerifying = "Verifying...",
    navigatorAssetConfirmTitle = "Replace %s?",
    navigatorAssetConfirmText = "The installed navigator will be removed before this APK is installed. Its local data may be lost. The previous APK-set is staged for recovery.",
    navigatorAssetConfirmOk = "Replace",
    navigatorAssetConfirmCancel = "Cancel",
    navigatorAssetErrorTitle = "Download error",
    navigatorAssetErrorNavigator = "Navigator",
    navigatorAssetErrorVersion = "Version",
    navigatorAssetErrorNetwork = "The network or download server is unavailable. Try again.",
    navigatorAssetErrorStorage = "The download cannot access enough device storage.",
    navigatorAssetErrorMissingFile = "The downloaded file could not be found.",
    navigatorAssetErrorInvalidApk = "The downloaded file is not a valid supported APK.",
    navigatorAssetErrorIntegrity = "The APK failed its integrity or identity check.",
    navigatorAssetErrorSystem = "Android could not complete the download. Try again.",
    wazeFeatures = "Waze features",
    customSurface = "Start with custom surface",
    customSurfaceHint = "Open Waze's navigation surface only after a route starts. Use ordinary Waze for search and route setup.",
    hud = "Show on HUD",
    log = "Record logs",
    sendDashboard = "Send to dashboard",
    sendMain = "Send to main",
    startAppFirst = "Start app first",
    noBackgroundApps = "Supported apps are not duplicated here. This list shows only current non-system background apps.",
    startLogcat = "Start Logcat",
    stopLogcat = "Stop Logcat",
    shareConfiguration = "Export configuration",
    storage = "Storage and logs",
    storageHint = "Navigation log recording, sharing, retention, and cleanup controls.",
    storageSettings = "Storage settings",
    navLogsFolderLimit = "Navigation logs folder limit",
    navLogsFolderLimitHint = "Old data is deleted while the app is running when this folder exceeds the limit.",
    storageLimitGb = "Limit, GB",
    currentNavLogsSize = "Current navigation logs folder size",
    navigationLogsFolder = "Navigation logs folder",
    logs = "Logs",
    privateStorageLocation = "Private folder",
    publicStorageLocation = "Public folder",
    bothStorageLocations = "Public and private folders",
    shareSelected = "Share logs",
    sortByDate = "Newest first",
    sortByName = "Oldest first",
    deleteSelected = "Delete selected",
    activeToday = "active today",
    sessions = "sessions",
    created = "created",
    folderSelected = "selected",
    folderNotSelected = "tap to select",
    storageNoDayFolders = "No day folders yet. New navigation logs will appear here after dated sessions are created.",
    storageCalculating = "calculating...",
    storageSessionsShort = "sess.",
    storageDeleteTitle = "Delete selected",
    storageDeleteSelected = "Selected %d folders for deletion",
    storageDeleteQuestion = "Run deletion?",
    storageDeleteCannotStop = "After it starts, the operation cannot be stopped from the app.",
    storageDeleteYes = "Yes",
    storageDeleteNo = "No",
    storageDeletingFolder = "Deleting data folder",
    storageDeleteStep = "step %d/%d",
    patchTab = "APPLICATION PATCH",
    patchHint = "Patch navigation apps to enable direct HUD output.",
    patchWarning = "Warning",
    patchWarningText = "Select an installed navigator or an APK/APKM/APKS/APK-only XAPK file. Compatible components are patched locally and verified before Android asks you to install the result. Patch eligibility uses package, archive topology, manifest, and exact DEX structure; a repository signer is not required. A signer mismatch may require removing the installed app and can lose local data. Report unsupported versions for analysis:",
    patchRiskWarning = "Proceed at your own risk. App developer is not responsible for any data loss or errors.",
    availableNavigators = "Available navigation apps",
    noSupportedNavigators = "No supported navigation apps",
    appVersion = "Version",
    patchNotChecked = "check",
    patchDirectChannel = "Direct channel",
    patchMap = "Map",
    patchWazeAlerts = "Alerts",
    patchClearSelection = "Clear selected file",
    patchSelectFile = "Optionally select file",
    patchSelectFileTitle = "Select another app version?",
    patchSelectFileText = "Select another downloaded version of the app that will replace the currently installed version.",
    patchUnsupportedFileText = "Only APK, APKM, APKS, and APK-only XAPK files are supported.",
    patchSelectionErrorText = "The selected source could not be used.",
    patchPatchable = "patch",
    patchPatched = "ready",
    patchFailed = "failed",
    patchUnsupported = "unsupported",
    patchPartialMap = "Partial · Direct ready · Map unavailable",
    patchSource = "Source",
    patchInstalledSource = "installed app",
    patchProgress = "Applying navigator patch",
    patchRecovery = "Recovery required",
    patchRestore = "Restore source package",
    checkPatch = "Check",
    applyPatch = "Patch",
    patchConfirmTitle = "Patch %s?",
    patchConfirmText = "The installed navigation app must be removed before the patched package can be installed. Its local data will be lost. The selected source package is kept for recovery.",
    patchConfirmOk = "OK",
    patchConfirmCancel = "Cancel",
    hudCheckHint = "Direct payload checks for HUD and dashboard TBT output",
    basicOutput = "Basic output",
    basicOutputHint = "Independent controls for the main output fields",
    extendedOutput = "Extended output",
    extendedOutputHint = "Constant basic packet · automatic or manual cycle",
    checkManeuvers = "Maneuvers",
    checkManeuversHint = "PNG and native follow the same maneuver",
    checkLanes = "Lanes",
    checkLanesHint = "Recommended and combined lane directions",
    distanceMeters = "Distance, m",
    checkDistanceHint = "1 · 11 · 20 · 55 · 155 · 1555 · 15555",
    streetText = "Street",
    checkStreetHint = "Latin, Cyrillic and Chinese words · only Cyrillic is transliterated",
    checkTransliteration = "Transliteration",
    checkTrafficLight = "Traffic-light field",
    checkTrafficLightHint = "Directions, colors, numbers and stock symbols",
    stockImage = "Stock",
    bitmapImage = "Bitmap",
    hudCheckRunning = "Running",
    hudCheckStopped = "Stopped",
    hudCheckStart = "Start",
    hudCheckStop = "Stop",
    checkBaseline = "Constant basic packet",
    currentField = "Expected additional output",
    checkAutomatic = "Auto",
    checkManualCycle = "Manual",
    checkManualCycleHint = "Use the arrows to change fields · Auto resumes from this step",
    checkCycle = "One step every 500 ms · turn Auto off to hold the current step",
    checkExtendedNotice = "The basic packet stays unchanged · additional field visibility depends on the vehicle",
    previous = "Previous",
    next = "Next",
)

//keeps this HUD step isolated so cluster payload behavior stays predictable.
private fun uaCopy() = enCopy().copy(
    language = Language.Ua,
    subtitle = "Виведення навігації на HUD | v${BuildConfig.VERSION_NAME}",
    main = "Налаштування",
    apps = "Застосунки",
    patch = "Патч",
    hudCheck = "Перевірка HUD",
    hudRunning = "HUD: працює",
    hudIdle = "HUD: очікує",
    hudFailed = "HUD: помилка",
    adbNotGranted = "ADB: не видано",
    adbChecking = "ADB: перевірка",
    permissionsOk = "Права: OK",
    permissionsMissing = "Права: немає",
    dark = "Темна",
    light = "Світла",
    mainHint = "Налаштування навігації",
    permissionsRuntime = "Дозволи та служба",
    adbPermissions = "Дозволи ADB",
    adbHint = "Самоперевірка автоматично видає потрібні дозволи, коли ADB авторизований.",
    grantAdb = "Видати ADB",
    backgroundApps = "Робота у фоні",
    backgroundHint = "Відкрити екран керування фоновою роботою.",
    disableBgApps = "Робота у фоні",
    setupDialogTitle = "Робота у фоні",
    setupDialogText = "Це потрібно перевірити після кожного встановлення або оновлення, інакше DiLink може зупинити HUD у фоні.",
    setupDialogInstruction = "Установіть Disable background Apps -> BYD HUD = OFF",
    setupDialogPrimary = "Відкрити",
    setupDialogDismiss = "Зрозуміло",
    bootRuntime = "Авто-запуск",
    bootRuntimeHint = "Автоматично запускати HUD після завантаження системи, розблокування або оновлення застосунку. Вимкнення не зупиняє поточну роботу.",
    saveScreenshotsLogs = "Зберігати діагностичні скріншоти та розширені логи",
    saveScreenshotsLogsHint = "Зберігати кадри Waze й мап, детальну діагностику навігації та кадрів і повну історію логів. Основні події та помилки записуються завжди.",
    checkForUpdates = "Перевіряти оновлення",
    checkForUpdatesHint = "Перевіряти наявність нової версії та пропонувати оновитися",
    checkForUpdatesButton = "Перевірити оновлення",
    betaTesting = "Участь у бета-тестуванні",
    betaTestingHint = "Перевіряти наявність експериментальних версій. Може бути нестабільна або зламана робота",
    shutdown = "Вимкнути",
    shutdownHint = "Завершити роботу застосунку до наступного відкриття",
    updateTitle = "Оновлення",
    updateCurrentVersion = "Поточна версія:",
    updateAvailableVersion = "Доступна версія:",
    updateHistoryIncomplete = "Частину описів змін не вдалося завантажити. Повторіть перевірку оновлень.",
    updateChecking = "Перевіряємо оновлення...",
    updateLatest = "Це остання версія застосунку",
    updateDownloading = "Завантажуємо оновлення...",
    updateInstallerError = "Android не вдалося відкрити інсталятор. Спробуйте оновити ще раз.",
    updateClose = "Закрити",
    updateAction = "Оновити",
    basicNavigationOutput = "Базовий вивід навігації",
    extraNavigationOptions = "Додаткові функції навігації",
    dashboardWindowSize = "Профіль вікна приборки",
    notice = "Примітка",
    wazeDirectNotice = "Вивід Waze на HUD найкраще працює через прямий канал. Підтримувані версії:",
    wazeSupportedVersions = "патчена 5.20.0.1",
    pngOutput = "Вивід PNG",
    pngHint = "Надсилати зображення маневру.",
    nativeOutput = "Вивід штатного маневру",
    nativeHint = "Надсилати штатне динамічне зображення маневру.",
    laneOutput = "Вивід смуг",
    laneHint = "Надсилати зображення смуг, коли аналізатор виявляє багатосмугові підказки.",
    distanceOutput = "Вивід дистанції",
    distanceHint = "Надсилати дистанцію до маневру в даних активної навігації.",
    streetOutput = "Вивід вулиці",
    streetHint = "Надсилати наступну дорогу або назву вулиці з Waze, коли вона доступна.",
    textTransliteration = "Транслітерація тексту",
    textTransliterationHint = "Перетворювати українську кирилицю або інші системи письма на латиницю для вулиць/напрямків, якщо HUD не відображає назви коректно.",
    textDirectionOutput = "Вивід напрямків текстом",
    textDirectionOutputHint = "Виводити у поле для вулиці текстові напрямки (\"Прямуйте далі\"), якщо відсутній текст вулиці. Вивід вулиці має пріоритет.",
    showWazeAlerts = "Показувати попередження",
    showWazeAlertsHint = "Відображати навігаційні попередження на HUD.",
    tbtWithoutHudOutput = "Формувати TBT-картку навіть для активної сесії навігатора без виводу на HUD",
    tbtWithoutHudOutputHint = "TBT-картка формуватиметься і для активного навігатора, не вибраного для виводу на HUD.\nЯкщо одночасно активні два навігатори, пріоритет має навігатор з активним виводом на HUD або останній запущений навігатор, якщо вивід на HUD не вибрано.",
    switchToTbtOnHudStart = "Перемикатися на TBT-картку при початку виводу на HUD",
    switchToTbtOnHudStartHint = "Автоматично відкривати TBT-картку, коли починається вивід навігації на HUD.",
    showWholeRouteMetrics = "Показувати ETA/час/дистанцію всього маршруту",
    showWholeRouteMetricsHint = "Надавати перевагу значенням усього маршруту. Waze використовує доступне значення до зупинки, якщо окремий показник усього маршруту відсутній.",
    showEta = "Показувати час прибуття",
    showEtaHint = "Показувати очікуваний час прибуття у вибраному полі виводу ЕТА.",
    showRemainingTime = "Показувати залишок часу",
    showRemainingTimeHint = "Показувати залишок часу поїздки у вибраному полі виводу ЕТА.",
    showRemainingDistance = "Показувати залишок дистанції",
    showRemainingDistanceHint = "Показувати залишок дистанції поїздки у вибраному полі виводу ЕТА.",
    dashboardScreenMode = "Режим екрану на приборці",
    dashboardScreenModeHint = "Оберіть режим екрану на приборці",
    dashboardWidth = "Ширина",
    dashboardWidthHint = "Ширина вікна у відсотках від ширини приборки.",
    dashboardHeight = "Висота",
    dashboardHeightHint = "Висота вікна у відсотках від висоти приборки.",
    dashboardOffset = "Горизонтальне зміщення",
    dashboardOffsetHint = "Положення у вільному просторі: 0% ліворуч, 50% по центру, 100% праворуч.",
    dashboardScale = "Масштаб",
    dashboardScaleHint = "Масштаб проєктованого вмісту приборки всередині вікна.",
    smallDistanceClamp = "Обрізка малої дистанції",
    smallDistanceHint = "Передавати 11 м для дистанцій від 0 до 10 м замість штатного маркера близької відстані.",
    appsHint = "Керування виводом навігаторів на HUD та приборку.",
    lastScan = "Останнє сканування",
    refreshApps = "Оновити застосунки",
    supportedApps = "Підтримувані навігатори",
    allApps = "Усі фонові застосунки",
    installed = "встановлено",
    notInstalled = "не встановлено",
    running = "працює у фоні",
    notRunning = "не запущено",
    supported = "підтримується",
    dashboardUnavailable = "приборка недоступна",
    logCandidate = "кандидат для логів",
    navigatorAssetsNotice = "Вивід на HUD найкраще працює з цими підтримуваними збірками навігаторів",
    navigatorAssetDownload = "Скачати",
    navigatorAssetInstall = "Встановити",
    navigatorAssetInstalled = "Встановлено",
    navigatorAssetStock = "Стокова",
    navigatorAssetPatched = "Патчена",
    navigatorAssetError = "Помилка",
    navigatorAssetRetry = "Повторити",
    navigatorAssetRestore = "Відновити",
    navigatorAssetInstalling = "Встановлення...",
    navigatorAssetVerifying = "Перевірка...",
    navigatorAssetConfirmTitle = "Замінити %s?",
    navigatorAssetConfirmText = "Перед встановленням цього APK установлений навігатор буде видалено. Його локальні дані може бути втрачено. Попередній APK-set збережено для відновлення.",
    navigatorAssetConfirmOk = "Замінити",
    navigatorAssetConfirmCancel = "Скасувати",
    navigatorAssetErrorTitle = "Помилка завантаження",
    navigatorAssetErrorNavigator = "Навігатор",
    navigatorAssetErrorVersion = "Версія",
    navigatorAssetErrorNetwork = "Мережа або сервер завантаження недоступні. Спробуйте ще раз.",
    navigatorAssetErrorStorage = "Для завантаження немає доступу до достатнього обсягу пам’яті пристрою.",
    navigatorAssetErrorMissingFile = "Завантажений файл не знайдено.",
    navigatorAssetErrorInvalidApk = "Завантажений файл не є дійсним підтримуваним APK.",
    navigatorAssetErrorIntegrity = "APK не пройшов перевірку цілісності або ідентичності.",
    navigatorAssetErrorSystem = "Android не вдалося завершити завантаження. Спробуйте ще раз.",
    wazeFeatures = "Функції Waze",
    customSurface = "Запускати з власним surface",
    customSurfaceHint = "Відкривати навігаційний surface Waze лише після початку маршруту. Для пошуку та побудови маршруту використовуйте звичайний Waze.",
    hud = "Виводити на HUD",
    log = "Записувати логи",
    sendDashboard = "На приборку",
    sendMain = "На основний екран",
    startAppFirst = "Спочатку запусти",
    noBackgroundApps = "Підтримувані застосунки тут не дублюються. Тут тільки поточні несистемні фонові застосунки.",
    startLogcat = "Почати Logcat",
    stopLogcat = "Зупинити Logcat",
    shareConfiguration = "Експортувати конфігурацію",
    storage = "Сховище та логи",
    storageHint = "Запис, поширення, зберігання й очищення навігаційних логів.",
    storageSettings = "Налаштування сховища",
    navLogsFolderLimit = "Ліміт теки з журналом навігації",
    navLogsFolderLimitHint = "Старі дані видаляються під час роботи застосунку, коли тека перевищує ліміт.",
    storageLimitGb = "Ліміт, ГБ",
    currentNavLogsSize = "Поточний розмір теки з журналом навігації",
    navigationLogsFolder = "Тека журналу навігації",
    logs = "Логи",
    privateStorageLocation = "Приватна тека",
    publicStorageLocation = "Публічна тека",
    bothStorageLocations = "Публічна та приватна теки",
    shareSelected = "Поділитись логами",
    ukr = "Укр",
    eng = "ENG",
    ru = "Рос",
    sortByDate = "Нові спочатку",
    sortByName = "Старі спочатку",
    deleteSelected = "Видалити вибране",
    activeToday = "активна сьогодні",
    sessions = "сесій",
    created = "створено",
    folderSelected = "вибрано",
    folderNotSelected = "натисни для вибору",
    storageNoDayFolders = "Денних тек ще немає. Нові навігаційні логи з'являться після створення сесій.",
    storageCalculating = "обчислюємо...",
    storageSessionsShort = "сес.",
    storageDeleteTitle = "Видалення даних",
    storageDeleteSelected = "Обрано %d тек для видалення",
    storageDeleteQuestion = "Виконати видалення?",
    storageDeleteCannotStop = "Після початку зупинити операцію із застосунку неможливо.",
    storageDeleteYes = "Так",
    storageDeleteNo = "Ні",
    storageDeletingFolder = "Видаляємо теку з даними",
    storageDeleteStep = "крок %d/%d",
    patchTab = "ПАТЧ ЗАСТОСУНКУ",
    patchHint = "Патч навігатора для підтримки прямого каналу виводу на HUD.",
    patchWarning = "Попередження",
    patchWarningText = "Оберіть установлений навігатор або файл APK/APKM/APKS/XAPK без OBB. Сумісні компоненти буде пропатчено локально та перевірено до системного запиту на встановлення. Сумісність визначається package, структурою архіву, manifest і точною DEX-структурою; ключ репозиторію не потрібен. Невідповідність підпису може вимагати видалення встановленого застосунку та призвести до втрати локальних даних. Повідомляйте про непідтримувані версії для аналізу:",
    patchRiskWarning = "Дійте на власний ризик. Розробник застосунку не несе відповідальності за втрату даних та помилки.",
    availableNavigators = "Доступні навігатори",
    noSupportedNavigators = "Немає підтримуваних навігаторів",
    appVersion = "Версія",
    patchNotChecked = "перевір",
    patchDirectChannel = "Прямий канал",
    patchMap = "Мапа",
    patchWazeAlerts = "Попередження",
    patchClearSelection = "Скасувати вибір файла",
    patchSelectFile = "Опційно обрати файл",
    patchSelectFileTitle = "Обрати іншу версію застосунку?",
    patchSelectFileText = "Обрати іншу завантажену версію застосунку, яка замінить поточну встановлену версію застосунку.",
    patchUnsupportedFileText = "Підтримуються лише файли APK, APKM, APKS та XAPK без OBB.",
    patchSelectionErrorText = "Обране джерело неможливо використати.",
    patchPatchable = "патчити",
    patchPatched = "готово",
    patchFailed = "помилка",
    patchUnsupported = "не підтримується",
    patchPartialMap = "Частково · Прямий канал готовий · Мапа недоступна",
    patchSource = "Джерело",
    patchInstalledSource = "установлений застосунок",
    patchProgress = "Застосування патчу навігатора",
    patchRecovery = "Потрібне відновлення",
    patchRestore = "Відновити вихідний пакет",
    checkPatch = "Перевір",
    applyPatch = "Пропатчити",
    patchConfirmTitle = "Пропатчити %s?",
    patchConfirmText = "Перед встановленням пропатченого пакета установлений навігатор потрібно видалити. Його локальні дані буде втрачено. Обраний вихідний пакет зберігається для відновлення.",
    patchConfirmOk = "Ок",
    patchConfirmCancel = "Скасувати",
    hudCheckHint = "Пряма перевірка даних HUD і TBT-картки приборки",
    basicOutput = "Базовий вивід",
    basicOutputHint = "Незалежне керування основними полями виводу",
    extendedOutput = "Розширений вивід",
    extendedOutputHint = "Постійний базовий пакет · цикл авто або ручний",
    checkManeuvers = "Маневри",
    checkManeuversHint = "PNG і native відповідають одному маневру",
    checkLanes = "Смуги",
    checkLanesHint = "Рекомендовані та суміщені напрямки",
    distanceMeters = "Дистанція, м",
    checkDistanceHint = "1 · 11 · 20 · 55 · 155 · 1555 · 15555",
    streetText = "Вулиця",
    checkStreetHint = "Латиниця, кирилиця й китайська · транслітерація лише кирилиці",
    checkTransliteration = "Транслітерація",
    checkTrafficLight = "Поле світлофора",
    checkTrafficLightHint = "Напрямки, кольори, числа та штатні символи",
    stockImage = "Штатне",
    bitmapImage = "Bitmap",
    hudCheckRunning = "Працює",
    hudCheckStopped = "Зупинено",
    hudCheckStart = "Почати",
    hudCheckStop = "Зупинити",
    checkBaseline = "Постійний базовий пакет",
    currentField = "Додатково має відображатись",
    checkAutomatic = "Авто",
    checkManualCycle = "Ручний",
    checkManualCycleHint = "Стрілки змінюють поле · Авто продовжує з цього кроку",
    checkCycle = "Один крок кожні 500 мс · вимкніть Авто, щоб утримати крок",
    checkExtendedNotice = "Базовий пакет не змінюється · відображення додаткового поля залежить від автомобіля",
    previous = "Попередній",
    next = "Наступний",
)

private fun ruCopy() = enCopy().copy(
    language = Language.Ru,
    title = "BYD HUD",
    subtitle = "Вывод навигации на HUD | v${BuildConfig.VERSION_NAME}",
    main = "Настройки",
    apps = "Приложения",
    storage = "Хранилище и логи",
    patch = "Патч",
    hudCheck = "Проверка HUD",
    hudRunning = "HUD: работает",
    hudIdle = "HUD: ожидание",
    hudFailed = "HUD: ошибка",
    adbOk = "ADB: ОК",
    adbNotGranted = "ADB: нет доступа",
    adbChecking = "ADB: проверка",
    permissionsOk = "Разрешения: ОК",
    permissionsMissing = "Разрешения: отсутствуют",
    ukr = "Укр",
    eng = "ENG",
    ru = "Рос",
    dark = "Тёмная",
    light = "Светлая",
    mainHint = "Настройки навигации",
    permissionsRuntime = "Разрешения и работа",
    adbPermissions = "Разрешения ADB",
    adbHint = "Самопроверка автоматически выдаёт необходимые разрешения для захвата навигации, когда ADB авторизован.",
    grantAdb = "Выдать ADB",
    backgroundApps = "Фоновые приложения",
    backgroundHint = "Открыть экран управления фоновой работой.",
    disableBgApps = "Фоновые приложения",
    setupDialogTitle = "Работа в фоне",
    setupDialogText = "Проверяйте после каждой установки или обновления, иначе DiLink может остановить HUD в фоне.",
    setupDialogInstruction = "Установите Disable background Apps -> BYD HUD = OFF",
    setupDialogPrimary = "Открыть",
    setupDialogDismiss = "Понятно",
    bootRuntime = "Автозапуск",
    bootRuntimeHint = "Автоматически запускать HUD после загрузки системы, разблокировки или обновления приложения. Отключение не останавливает текущую работу.",
    saveScreenshotsLogs = "Сохранять диагностические снимки и расширенные логи",
    saveScreenshotsLogsHint = "Хранить кадры Waze и карт, подробную диагностику навигации и кадров и полную историю логов. Основные события и ошибки записываются всегда.",
    checkForUpdates = "Проверить обновления",
    checkForUpdatesHint = "Проверять наличие новой версии и предлагать обновление",
    checkForUpdatesButton = "Проверить обновления",
    betaTesting = "Участвовать в бета-тестировании",
    betaTestingHint = "Проверять экспериментальные версии. Возможна нестабильная работа или ошибки",
    shutdown = "Выключить",
    shutdownHint = "Остановить приложение до следующего открытия",
    updateTitle = "Обновление",
    updateCurrentVersion = "Текущая версия:",
    updateAvailableVersion = "Доступная версия:",
    updateHistoryIncomplete = "Часть описаний изменений не удалось загрузить. Повторите проверку обновлений.",
    updateChecking = "Проверка обновления...",
    updateLatest = "Установлена последняя версия приложения",
    updateDownloading = "Загрузка обновления...",
    updateInstallerError = "Android не удалось открыть установщик. Попробуйте обновить ещё раз.",
    updateClose = "Закрыть",
    updateAction = "Обновить",
    basicNavigationOutput = "Основной вывод навигации",
    extraNavigationOptions = "Дополнительные параметры навигации",
    dashboardWindowSize = "Профиль окна приборки",
    logs = "Логи",
    notice = "Обратите внимание",
    wazeDirectNotice = "Вывод Waze на HUD лучше всего работает через прямой канал. Поддерживаемые версии:",
    wazeSupportedVersions = "патченная 5.20.0.1",
    pngOutput = "Вывод PNG",
    pngHint = "Передавать исходное изображение манёвра.",
    nativeOutput = "Штатный вывод",
    nativeHint = "Передавать штатное динамическое изображение.",
    laneOutput = "Вывод полос",
    laneHint = "Передавать изображение полос, когда обнаружены указания по нескольким полосам.",
    distanceOutput = "Вывод дистанции",
    distanceHint = "Передавать дистанцию до манёвра в текущих данных навигации.",
    streetOutput = "Вывод улицы",
    streetHint = "Передавать следующую дорогу или текст улицы Waze, когда он доступен.",
    textTransliteration = "Транслитерация текста",
    textTransliterationHint = "Преобразовывать украинскую кириллицу и другие системы письма в латиницу для улиц и направлений, если HUD отображает их неправильно.",
    textDirectionOutput = "Вывод текстового направления",
    textDirectionOutputHint = "Передавать направление в поле улицы (\"Продолжайте прямо\"), если названия улицы нет. Название улицы имеет приоритет.",
    showWazeAlerts = "Показывать предупреждения",
    showWazeAlertsHint = "Показывать навигационные предупреждения на HUD.",
    tbtWithoutHudOutput = "Создавать карточку TBT даже для активной сессии навигатора без вывода на HUD",
    tbtWithoutHudOutputHint = "Карточка TBT также создаётся для активного навигатора, не выбранного для вывода на HUD.\nЕсли активны два навигатора, приоритет у навигатора с выводом на HUD; если вывод не выбран — у последнего запущенного.",
    switchToTbtOnHudStart = "Переключаться на карточку TBT при запуске вывода на HUD",
    switchToTbtOnHudStartHint = "Автоматически открывать карточку TBT при запуске вывода навигации на HUD.",
    showWholeRouteMetrics = "Показывать ETA, время и дистанцию всего маршрута",
    showWholeRouteMetricsHint = "Предпочитать значения всего маршрута. Waze использует доступное значение до остановки, если отдельного значения всего маршрута нет.",
    showEta = "Показывать ETA",
    showEtaHint = "Ожидаемое время прибытия в выбранную точку маршрута.",
    showRemainingTime = "Показывать оставшееся время",
    showRemainingTimeHint = "Оставшееся время в пути до выбранной точки маршрута.",
    showRemainingDistance = "Показывать оставшееся расстояние",
    showRemainingDistanceHint = "Оставшееся расстояние до выбранной точки маршрута.",
    dashboardScreenMode = "Режим экрана приборки",
    dashboardScreenModeHint = "Выберите режим экрана приборки",
    dashboardWidth = "Ширина",
    dashboardWidthHint = "Ширина окна в процентах от ширины приборки.",
    dashboardHeight = "Высота",
    dashboardHeightHint = "Высота окна в процентах от высоты приборки.",
    dashboardOffset = "Горизонтальное смещение",
    dashboardOffsetHint = "Положение в свободном пространстве: 0% слева, 50% по центру, 100% справа.",
    dashboardScale = "Масштаб",
    dashboardScaleHint = "Масштаб проецируемого содержимого внутри окна приборки.",
    smallDistanceClamp = "Малая дистанция",
    smallDistanceHint = "Передавать 11 м для дистанций от 0 до 10 м вместо штатного маркера близкого манёвра.",
    appsHint = "Управление выводом навигаторов на HUD и приборку.",
    lastScan = "Последнее сканирование",
    refreshApps = "Обновить приложения",
    supportedApps = "Поддерживаемые навигаторы",
    allApps = "Все фоновые приложения",
    installed = "установлено",
    notInstalled = "не установлено",
    running = "работает в фоне",
    notRunning = "не запущено",
    supported = "поддерживается",
    dashboardUnavailable = "приборка недоступна",
    logCandidate = "кандидат для логов",
    navigatorAssetsNotice = "Вывод на HUD лучше всего работает с этими поддерживаемыми сборками навигаторов",
    navigatorAssetDownload = "Скачать",
    navigatorAssetInstall = "Установить",
    navigatorAssetInstalled = "Установлено",
    navigatorAssetStock = "Оригинальная",
    navigatorAssetPatched = "С патчем",
    navigatorAssetError = "Ошибка",
    navigatorAssetRetry = "Повторить",
    navigatorAssetRestore = "Восстановить",
    navigatorAssetInstalling = "Установка...",
    navigatorAssetVerifying = "Проверка...",
    navigatorAssetConfirmTitle = "Заменить %s?",
    navigatorAssetConfirmText = "Перед установкой этого APK установленный навигатор будет удалён. Его локальные данные могут быть потеряны. Предыдущий APK-set сохранён для восстановления.",
    navigatorAssetConfirmOk = "Заменить",
    navigatorAssetConfirmCancel = "Отмена",
    navigatorAssetErrorTitle = "Ошибка скачивания",
    navigatorAssetErrorNavigator = "Навигатор",
    navigatorAssetErrorVersion = "Версия",
    navigatorAssetErrorNetwork = "Сеть или сервер скачивания недоступны. Попробуйте ещё раз.",
    navigatorAssetErrorStorage = "Для скачивания нет доступа к достаточному объёму памяти устройства.",
    navigatorAssetErrorMissingFile = "Скачанный файл не найден.",
    navigatorAssetErrorInvalidApk = "Скачанный файл не является допустимым поддерживаемым APK.",
    navigatorAssetErrorIntegrity = "APK не прошёл проверку целостности или идентичности.",
    navigatorAssetErrorSystem = "Android не удалось завершить скачивание. Попробуйте ещё раз.",
    wazeFeatures = "Возможности Waze",
    customSurface = "Запускать с собственным surface",
    customSurfaceHint = "Открывать навигационный surface Waze только после начала маршрута. Для поиска и построения маршрута используйте обычный Waze.",
    hud = "Выводить на HUD",
    log = "Записывать логи",
    sendDashboard = "На приборку",
    sendMain = "На главный экран",
    startAppFirst = "Сначала запусти",
    noBackgroundApps = "Поддерживаемые приложения здесь не дублируются. Здесь только текущие несистемные фоновые приложения.",
    startLogcat = "Начать Logcat",
    stopLogcat = "Остановить Logcat",
    shareConfiguration = "Экспорт конфигурации",
    storageHint = "Запись, отправка, хранение и очистка навигационных логов.",
    storageSettings = "Настройки хранилища",
    navLogsFolderLimit = "Лимит папки навигационных логов",
    navLogsFolderLimitHint = "Старые данные удаляются во время работы приложения при превышении лимита папки.",
    storageLimitGb = "Лимит, ГБ",
    currentNavLogsSize = "Текущий размер папки навигационных логов",
    navigationLogsFolder = "Папка навигационных логов",
    privateStorageLocation = "Приватная папка",
    publicStorageLocation = "Публичная папка",
    bothStorageLocations = "Публичная и приватная папки",
    shareSelected = "Поделиться логами",
    sortByDate = "Сначала новые",
    sortByName = "Сначала старые",
    deleteSelected = "Удалить выбранное",
    activeToday = "активна сегодня",
    sessions = "сессий",
    created = "создано",
    folderSelected = "выбрано",
    folderNotSelected = "нажмите для выбора",
    storageNoDayFolders = "Папок по дням пока нет. Новые навигационные логи появятся после создания сессий.",
    storageCalculating = "подсчёт...",
    storageSessionsShort = "сесс.",
    storageDeleteTitle = "Удаление данных",
    storageDeleteSelected = "Выбрано папок для удаления: %d",
    storageDeleteQuestion = "Выполнить удаление?",
    storageDeleteCannotStop = "После запуска операцию нельзя остановить из приложения.",
    storageDeleteYes = "Да",
    storageDeleteNo = "Нет",
    storageDeletingFolder = "Удаление папки с данными",
    storageDeleteStep = "шаг %d/%d",
    patchTab = "ПАТЧ ПРИЛОЖЕНИЯ",
    patchHint = "Патч навигаторов для прямого вывода на HUD.",
    patchWarning = "Предупреждение",
    patchWarningText = "Выберите установленный навигатор или файл APK/APKM/APKS/XAPK без OBB. Совместимые компоненты обрабатываются локально и проверяются перед запросом Android на установку. Возможность патча определяется пакетом, структурой архива, манифестом и точной структурой DEX; ключ репозитория не требуется. Несовпадение подписей может потребовать удаления приложения и привести к потере локальных данных. Сообщайте о неподдерживаемых версиях для анализа:",
    patchRiskWarning = "Продолжайте на свой риск. Разработчик не несёт ответственности за потерю данных или ошибки.",
    availableNavigators = "Доступные навигаторы",
    noSupportedNavigators = "Нет поддерживаемых навигаторов",
    appVersion = "Версия",
    patchNotChecked = "проверить",
    patchDirectChannel = "Прямой канал",
    patchMap = "Карта",
    patchWazeAlerts = "Предупреждения",
    patchClearSelection = "Отменить выбор файла",
    patchSelectFile = "Можно выбрать файл",
    patchSelectFileTitle = "Выбрать другую версию приложения?",
    patchSelectFileText = "Выберите другую скачанную версию приложения, которая заменит установленную.",
    patchUnsupportedFileText = "Поддерживаются только файлы APK, APKM, APKS и XAPK без OBB.",
    patchSelectionErrorText = "Выбранный источник нельзя использовать.",
    patchPatchable = "патч",
    patchPatched = "готово",
    patchFailed = "ошибка",
    patchUnsupported = "не поддерживается",
    patchPartialMap = "Частично · Прямой канал готов · Карта недоступна",
    patchSource = "Источник",
    patchInstalledSource = "установленное приложение",
    patchProgress = "Применение патча навигатора",
    patchRecovery = "Требуется восстановление",
    patchRestore = "Восстановить исходный пакет",
    checkPatch = "Проверить",
    applyPatch = "Патч",
    patchConfirmTitle = "Применить патч к %s?",
    patchConfirmText = "Перед установкой изменённого пакета установленный навигатор нужно удалить. Его локальные данные будут потеряны. Выбранный исходный пакет сохраняется для восстановления.",
    patchConfirmOk = "Ок",
    patchConfirmCancel = "Отмена",
    hudCheckHint = "Прямая проверка данных HUD и TBT-карточки приборки",
    basicOutput = "Основной вывод",
    basicOutputHint = "Независимые настройки основных полей вывода",
    extendedOutput = "Расширенный вывод",
    extendedOutputHint = "Постоянный базовый пакет · автоматический или ручной цикл",
    checkManeuvers = "Манёвры",
    checkManeuversHint = "PNG и штатный вывод соответствуют одному манёвру",
    checkLanes = "Полосы",
    checkLanesHint = "Рекомендуемые и совмещённые направления",
    distanceMeters = "Дистанция, м",
    checkDistanceHint = "1 · 11 · 20 · 55 · 155 · 1555 · 15555",
    streetText = "Улица",
    checkStreetHint = "Латиница, кириллица и китайский · транслитерация только кириллицы",
    checkTransliteration = "Транслитерация",
    checkTrafficLight = "Поле светофора",
    checkTrafficLightHint = "Направления, цвета, числа и штатные символы",
    stockImage = "Штатное",
    bitmapImage = "Bitmap",
    hudCheckRunning = "Работает",
    hudCheckStopped = "Остановлено",
    hudCheckStart = "Запустить",
    hudCheckStop = "Остановить",
    checkBaseline = "Постоянный базовый пакет",
    currentField = "Ожидаемый дополнительный вывод",
    checkAutomatic = "Авто",
    checkManualCycle = "Ручной",
    checkManualCycleHint = "Стрелки переключают поля · Авто продолжает с текущего шага",
    checkCycle = "Шаг каждые 500 мс · выключите Авто, чтобы задержаться на текущем шаге",
    checkExtendedNotice = "Базовый пакет не меняется · видимость дополнительных полей зависит от автомобиля",
    previous = "Назад",
    next = "Далее",
)

private fun shareCopy(language: Language) = when (language) { Language.Ua -> {
    ShareCopy(
        shareLogsTitle = "Поділитися навігаційними логами",
        shareLogsSelection = "Обрано днів: %d · файлів: %d · %s",
        shareLogsArchiveHint = "Буде підготовлено один ZIP-архів із повним вмістом усіх обраних тек за дні.",
        shareLogsSensitiveWarning = "Архів може містити точні координати, маршрути, назви вулиць і пошукові запити, знімки або direct-зображення Waze та повний системний logcat.",
        shareLogsSentryNotice = "Надсилання розробнику використовує сервіс Sentry.",
        shareToSentry = "Надіслати розробнику",
        commentTitle = "Коментар до логів",
        commentPlaceholder = "Опишіть проблему або додайте пояснення (необов’язково)",
        commentOk = "Ок",
        shareToAnotherApp = "Інший застосунок",
        cancel = "Скасувати",
        waitingForWrites = "Очікування записів",
        copying = "Копіювання",
        archiving = "Архівація",
        uploadTitle = "Надсилання логів розробнику",
        preparing = "Готуємо архів...",
        uploading = "Надсилаємо архів...",
        success = "Логи успішно надіслано.",
        failure = "Не вдалося надіслати логи.",
        reportId = "ID звіту",
        close = "Закрити",
        configurationTitle = "Експорт конфігурації авто",
        configurationWarning = "Архів міститиме доступні значення HUD/приборки, FID, дозволи, стан BYD HUD, відомості про прошивку, дисплеї, аудіо, мережу та SOME/IP. Також додаються самі діагностично потрібні системні застосунки з split APK, бібліотеки, framework та конфіги, включно з повним CarSettingsPlugins. Пакет може бути великим, а збирання — тривалим. Не пов’язані з діагностикою застосунки й особисті дані застосунків (акаунти, маршрути та записи) не читаються. Бінарні файли прошивки копіюються без змін і можуть містити вбудовані виробником дані. Мережеві адреси й чутливі ідентифікатори у текстовій діагностиці та конфігурації маскуються. Автоматичного надсилання немає. Передавайте архів лише довіреному отримувачу.",
        configurationUploadTitle = "Надсилання конфігурації розробнику",
        configurationSuccess = "Конфігурацію успішно надіслано.",
        configurationFailure = "Не вдалося надіслати конфігурацію."
    )
}; Language.En -> {
    ShareCopy(
        shareLogsTitle = "Share navigation logs",
        shareLogsSelection = "%d selected days · %d files · %s",
        shareLogsArchiveHint = "One ZIP archive containing the complete selected day folders will be prepared.",
        shareLogsSensitiveWarning = "The archive may contain exact coordinates, routes, street and search text, Waze screenshots or direct images, and full system logcat output.",
        shareLogsSentryNotice = "Sending to developer uses Sentry service.",
        shareToSentry = "Send to developer",
        commentTitle = "Comment on logs",
        commentPlaceholder = "Describe the problem or add a note (optional)",
        commentOk = "OK",
        shareToAnotherApp = "Another app",
        cancel = "Cancel",
        waitingForWrites = "Waiting for writes",
        copying = "Copying",
        archiving = "Archiving",
        uploadTitle = "Sending logs to developer",
        preparing = "Preparing the archive...",
        uploading = "Uploading the archive...",
        success = "Logs were sent successfully.",
        failure = "The logs could not be sent.",
        reportId = "Report ID",
        close = "Close",
        configurationTitle = "Export vehicle configuration",
        configurationWarning = "The archive includes available HUD/cluster values, FIDs, permissions, BYD HUD state, firmware, display, audio, network and SOME/IP diagnostics. It also includes the relevant system apps with split APKs, libraries, framework and configs, including complete CarSettingsPlugins. The package may be large and collection may take time. Unrelated apps and personal app data (accounts, routes and recordings) are not read. Binary firmware files are copied unchanged and may contain vendor-embedded data. Network addresses and sensitive identifiers in text diagnostics and configuration values are masked. Nothing is uploaded automatically. Share only with a trusted recipient.",
        configurationUploadTitle = "Sending configuration to developer",
        configurationSuccess = "Configuration sent successfully.",
        configurationFailure = "The configuration could not be sent."
    )
}; Language.Ru -> {
    ShareCopy(
        shareLogsTitle = "Поделиться навигационными логами",
        shareLogsSelection = "Выбрано дней: %d · файлов: %d · %s",
        shareLogsArchiveHint = "Будет подготовлен один ZIP-архив с полным содержимым выбранных папок за дни.",
        shareLogsSensitiveWarning = "Архив может содержать точные координаты, маршруты, названия улиц и поисковые запросы, снимки или direct-изображения Waze и полный системный logcat.",
        shareLogsSentryNotice = "Отправка разработчику использует сервис Sentry.",
        shareToSentry = "Отправить разработчику",
        commentTitle = "Комментарий к логам",
        commentPlaceholder = "Опишите проблему или добавьте пояснение (необязательно)",
        commentOk = "Ок",
        shareToAnotherApp = "Другое приложение",
        cancel = "Отмена",
        waitingForWrites = "Ожидание записи",
        copying = "Копирование",
        archiving = "Архивация",
        uploadTitle = "Отправка логов разработчику",
        preparing = "Подготовка архива...",
        uploading = "Отправка архива...",
        success = "Логи успешно отправлены.",
        failure = "Не удалось отправить логи.",
        reportId = "ID отчёта",
        close = "Закрыть",
        configurationTitle = "Экспорт конфигурации авто",
        configurationWarning = "Архив содержит доступные значения HUD/приборки, FID, разрешения, состояние BYD HUD, сведения о прошивке, дисплеях, аудио, сети и SOME/IP. Также добавляются необходимые для диагностики системные приложения со split APK, библиотеки, framework и конфигурации, включая полный CarSettingsPlugins. Пакет может быть большим, а сбор — длительным. Не связанные с диагностикой приложения и личные данные приложений (аккаунты, маршруты и записи) не читаются. Бинарные файлы прошивки копируются без изменений и могут содержать встроенные производителем данные. Сетевые адреса и чувствительные идентификаторы в текстовой диагностике и конфигурации маскируются. Автоматической отправки нет. Передавайте архив только доверенному получателю.",
        configurationUploadTitle = "Отправка конфигурации разработчику",
        configurationSuccess = "Конфигурация успешно отправлена.",
        configurationFailure = "Не удалось отправить конфигурацию."
    )
} }
