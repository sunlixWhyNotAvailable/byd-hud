package com.bydhud.app

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private enum class LightColor(val bit: Int, val argb: Long) {
    Red(ManeuverTrafficLight.RED, 0xFFFF524F),
    Yellow(ManeuverTrafficLight.YELLOW, 0xFFFFD45A),
    Green(ManeuverTrafficLight.GREEN, 0xFF58E68E);

    fun title(language: Language) = when (this) {
        Red -> language.choose("Червоний", "Red", "Красный")
        Yellow -> language.choose("Жовтий", "Yellow", "Жёлтый")
        Green -> language.choose("Зелений", "Green", "Зелёный")
    }
}

// Options renders every logical setting row as its own stable keyed lazy item, so the traffic-light
// section exposes one key per row instead of packing all of its controls into a single lazy item.
private const val ROW_MODE = "mode"
private const val ROW_COLORS = "colors"
private const val ROW_ORDER = "order"
private const val ROW_THRESHOLD_FIRST = "threshold-first"
private const val ROW_THRESHOLD_SECOND = "threshold-second"
internal fun trafficLightSettingsRowKeys(colorCount: Int): List<String> = buildList {
    add(ROW_MODE)
    add(ROW_COLORS)
    if (colorCount > 1) {
        add(ROW_ORDER)
        add(ROW_THRESHOLD_FIRST)
        if (colorCount > 2) add(ROW_THRESHOLD_SECOND)
    }
}

@Composable
internal fun rememberManeuverTrafficLightUi(cruise: Boolean = false): ManeuverTrafficLightUi {
    val context = LocalContext.current
    val demo = LocalGuideFocus.current != null
    return remember(context, cruise, demo) { ManeuverTrafficLightUi(context, cruise, demo) }
}

/** Traffic-light section state, hoisted above the lazy list so each logical row is a separate item. */
@Stable
internal class ManeuverTrafficLightUi(private val context: Context, private val cruise: Boolean, private val demo: Boolean) {
    private var settings by mutableStateOf(
        if (demo) {
            val unit = if (cruise) ManeuverTrafficLight.DISTANCE else ManeuverTrafficLight.TIME
            val defaults = ManeuverTrafficLight.Settings.DEFAULT
            ManeuverTrafficLight.Settings(unit, unit, defaults.mask, defaults.reversed,
                defaults.metersFirst, defaults.metersSecond, defaults.metersTwo,
                defaults.secondsFirst, defaults.secondsSecond, defaults.secondsTwo)
        } else if (cruise) HudPrefs.cruiseLightUiSettings(context) else HudPrefs.maneuverLightSettings(context)
    )
    private var helpOpen by mutableStateOf(false)
    private val enabled get() = settings.mode != ManeuverTrafficLight.OFF
    private val unit get() = if (enabled) settings.mode else settings.lastUnit
    private val time get() = unit == ManeuverTrafficLight.TIME
    private val colors get() = LightColor.entries.filter { settings.mask and it.bit != 0 }
        .let { if (settings.reversed) it.asReversed() else it }
    private val first get() = if (time) settings.secondsFirst else settings.metersFirst
    private val second get() = if (time) settings.secondsSecond else settings.metersSecond
    private val two get() = if (time) settings.secondsTwo else settings.metersTwo

    /** Keys of the logical rows currently shown, in display order. */
    fun rowKeys(): List<String> = trafficLightSettingsRowKeys(colors.size)

    private fun save(mode: Int = settings.mode, mask: Int = settings.mask,
        reversed: Boolean = settings.reversed, low: Int = first, high: Int = second,
        split: Int = two) {
        if (demo) return
        settings = ManeuverTrafficLight.Settings(mode,
            if (mode == ManeuverTrafficLight.OFF) unit else mode, mask, reversed,
            if (time) settings.metersFirst else low, if (time) settings.metersSecond else high,
            if (time) settings.metersTwo else split, if (time) low else settings.secondsFirst,
            if (time) high else settings.secondsSecond, if (time) split else settings.secondsTwo)
        if (cruise) HudPrefs.setCruiseLightUiSettings(context, settings)
        else HudPrefs.setManeuverLightSettings(context, settings)
    }

    @Composable
    fun RowContent(rowKey: String, language: Language, palette: Palette) {
        when (rowKey) {
            ROW_MODE -> {
                val title = if (cruise) language.choose("Камери Waze без маршруту",
                    "Waze cameras without a route", "Камеры Waze без маршрута")
                else language.choose("Наступний маневр на маршруті", "Next maneuver on the route",
                    "Следующий манёвр по маршруту")
                ActionRow(title, "", palette, onHelp = { helpOpen = true }) {
                    Segmented(language.choose("Вимкнено", "Off", "Выключено"),
                        metricTitle(ManeuverTrafficLight.DISTANCE, language), !enabled, palette,
                        itemWidth = 96.dp, onLeft = { save(mode = ManeuverTrafficLight.OFF) },
                        onRight = { save(mode = ManeuverTrafficLight.DISTANCE) },
                        third = metricTitle(ManeuverTrafficLight.TIME, language),
                        thirdActive = settings.mode == ManeuverTrafficLight.TIME,
                        onThird = { save(mode = ManeuverTrafficLight.TIME) })
                }
                if (helpOpen) ManeuverLightExample(title, cruise, unit, settings, language, palette) { helpOpen = false }
            }
            ROW_COLORS -> {
                val selectedColors = colors
                ActionRow(language.choose("Кольори", "Colors", "Цвета"), "", palette,
                    enabled = enabled, verticalPadding = 5.dp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LightColor.entries.forEach { color ->
                            val selected = color in selectedColors
                            val (ink, fill) = when (color) {
                                LightColor.Red -> palette.red to palette.redSoft
                                LightColor.Yellow -> palette.yellow to palette.yellowSoft
                                LightColor.Green -> palette.green to palette.greenSoft
                            }
                            FilterChip(selected = selected, onClick = { save(mask = settings.mask xor color.bit) },
                                label = { Text(color.title(language)) },
                                enabled = enabled && (!selected || selectedColors.size > 1),
                                colors = FilterChipDefaults.filterChipColors(labelColor = palette.muted,
                                    selectedLabelColor = ink, selectedContainerColor = fill,
                                    disabledSelectedContainerColor = fill,
                                    disabledLabelColor = palette.muted.copy(alpha = 0.62f)))
                        }
                    }
                }
            }
            ROW_ORDER -> {
                val selectedColors = colors
                if (selectedColors.size > 1) {
                    val reverse: (Boolean) -> Unit = { save(reversed = it) }
                    val control = remember { mutableStateOf<SwitchExternalControl?>(null) }
                    ActionRow(language.choose("Зворотний порядок кольорів", "Reverse color order",
                        "Обратный порядок цветов"), selectedColors.joinToString(" → ") { it.title(language) },
                        palette, verticalPadding = 5.dp, enabled = enabled,
                        toggleChecked = settings.reversed, onToggle = reverse, switchControl = control) {
                        HudSwitch(settings.reversed, reverse, palette, enabled = enabled, externalControl = control)
                    }
                }
            }
            ROW_THRESHOLD_FIRST, ROW_THRESHOLD_SECOND -> {
                val selectedColors = colors
                key(unit, selectedColors.size) {
                    val twoColors = selectedColors.size == 2
                    if (rowKey == ROW_THRESHOLD_FIRST && selectedColors.size > 1) {
                        ThresholdRow(selectedColors[0], selectedColors[1], unit, language, palette, enabled,
                            if (twoColors) two else first, 1, if (twoColors) 255 else second - 1) {
                            if (twoColors) save(split = it) else save(low = it)
                        }
                    } else if (rowKey == ROW_THRESHOLD_SECOND && selectedColors.size > 2) {
                        ThresholdRow(selectedColors[1], selectedColors[2], unit, language, palette, enabled,
                            second, first + 1, 255) { save(high = it) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TrafficLightValueNote(language: Language, palette: Palette) {
    Text(language.choose("Поле приховується, якщо значення перевищує 255 або актуальних даних немає.",
        "The field is hidden when the value exceeds 255 or no current reading is available.",
        "Поле скрывается, если значение превышает 255 или актуальных данных нет."),
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
        color = palette.muted, fontSize = 13.sp)
}

private fun metricTitle(unit: Int, language: Language) =
    if (unit == ManeuverTrafficLight.TIME) language.choose("Час", "Time", "Время")
    else language.choose("Дистанція", "Distance", "Расстояние")

private fun metricUnit(unit: Int, language: Language) =
    if (unit == ManeuverTrafficLight.TIME) language.choose("с", "s", "с")
    else language.choose("м", "m", "м")

@Composable
private fun ThresholdRow(before: LightColor, after: LightColor, unit: Int, language: Language,
    palette: Palette, enabled: Boolean, value: Int, min: Int, max: Int, save: (Int) -> Unit) {
    var draft by remember(value, enabled) { mutableStateOf(value.toString()) }
    val ink = palette.muted.copy(alpha = if (enabled) 1f else 0.62f)
    ActionRow("${before.title(language)} → ${after.title(language)}", "", palette,
        verticalPadding = 5.dp, enabled = enabled) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(language.choose("Від", "From", "От"), color = ink, fontSize = 13.sp)
            BasicTextField(value = draft, onValueChange = { raw ->
                val next = raw.filter(Char::isDigit)
                val number = next.toIntOrNull()
                if (next.isEmpty() || (number != null && number in 0..max)) {
                    draft = next
                    number?.takeIf { it in min..max }?.let(save)
                }
            }, enabled = enabled, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = TextStyle(color = if (enabled) palette.text else ink, fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center),
                modifier = Modifier.width(52.dp).onFocusChanged {
                    if (!it.isFocused && draft.toIntOrNull()?.let { n -> n in min..max } != true) {
                        draft = value.toString()
                    }
                },
                decorationBox = { field ->
                    val shape = RoundedCornerShape(7.dp)
                    Box(Modifier.fillMaxWidth().height(44.dp).clip(shape)
                        .border(1.dp, if (enabled) palette.borderStrong else palette.border, shape)
                        .background(if (enabled) palette.field else palette.panelAlt),
                        contentAlignment = Alignment.Center) { field() }
                })
            Text(metricUnit(unit, language), color = ink, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ManeuverLightExample(title: String, cruise: Boolean, initialUnit: Int,
    settings: ManeuverTrafficLight.Settings, language: Language, palette: Palette, close: () -> Unit) {
    var unit by remember { mutableIntStateOf(initialUnit) }
    var signalCount by remember { mutableIntStateOf(1) }
    val values = if (unit == ManeuverTrafficLight.TIME) listOf(3, 8, 16) else listOf(30, 80, 160)
    fun color(value: Int) = LightColor.entries.first { it.bit == settings.color(value.toLong(), unit) }.argb
    val value = values.first()
    val reading = "$value ${metricUnit(unit, language)}"
    val description = when {
        !cruise -> language.choose("$reading до повороту ліворуч", "$reading to the left turn",
            "$reading до поворота налево")
        signalCount == 1 -> language.choose("$reading до камери", "$reading to the camera", "$reading до камеры")
        else -> language.choose("Символів у полі: $signalCount", "Symbols in the field: $signalCount",
            "Символов в поле: $signalCount")
    }
    val scene = if (cruise) HudHelpScene(
        maneuver = false, nativeManeuver = false, lanes = false, street = HudHelpStreet.Hidden,
        cruiseLightSignals = values.take(signalCount).map { HudHelpCruiseSignal(it, color(it)) }
    ) else HudHelpScene(maneuverLightDigits = value, maneuverLightColor = color(value))
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val shape = RoundedCornerShape(8.dp)
        Column(Modifier.width(820.dp).clip(shape).background(palette.surface)
            .border(1.dp, palette.borderStrong, shape)
            .verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, color = palette.text, fontWeight = FontWeight.SemiBold, fontSize = 22.sp)
            Box(Modifier.fillMaxWidth().aspectRatio(3f).clip(RoundedCornerShape(6.dp)).background(Color.Black)) {
                HudHelpImage(scene, language, HudPresentationPreview(), description, Modifier.fillMaxSize())
            }
            Text("$description. " + language.choose("Розташування поля залежить від автомобіля.",
                "Field placement may vary by vehicle.", "Расположение поля зависит от автомобиля."),
                color = palette.muted, fontSize = 14.sp)
            if (cruise) {
                Text(language.choose(
                    "На деяких прошивках без маршруту HUD може показувати ліву стрілку замість прямої або правої.",
                    "On some firmware, route-free HUD output may show a left arrow instead of straight or right.",
                    "На некоторых прошивках без маршрута HUD может показывать стрелку налево вместо прямой или правой."
                ), color = palette.muted, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(language.choose("Символів у прикладі", "Symbols in the example", "Символов в примере"),
                        color = palette.muted, fontSize = 14.sp)
                    Segmented("1", "2", signalCount == 1, palette, itemWidth = 48.dp,
                        onLeft = { signalCount = 1 }, onRight = { signalCount = 2 },
                        third = "3", thirdActive = signalCount == 3, onThird = { signalCount = 3 })
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Segmented(metricTitle(ManeuverTrafficLight.DISTANCE, language),
                    metricTitle(ManeuverTrafficLight.TIME, language),
                    unit == ManeuverTrafficLight.DISTANCE, palette, itemWidth = 96.dp,
                    onLeft = { unit = ManeuverTrafficLight.DISTANCE },
                    onRight = { unit = ManeuverTrafficLight.TIME })
                HudButton(language.choose("Закрити", "Close", "Закрыть"), palette, onClick = close)
            }
        }
    }
}
