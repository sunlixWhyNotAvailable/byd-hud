package com.bydhud.app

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

@Composable
internal fun ManeuverTrafficLightSettings(language: Language, palette: Palette) {
    val context = LocalContext.current
    var settings by remember(context) { mutableStateOf(HudPrefs.maneuverLightSettings(context)) }
    var helpOpen by remember { mutableStateOf(false) }
    val title = language.choose("Наступний маневр на маршруті", "Next maneuver on the route",
        "Следующий манёвр по маршруту")
    val enabled = settings.mode != ManeuverTrafficLight.OFF
    val unit = if (enabled) settings.mode else settings.lastUnit
    val time = unit == ManeuverTrafficLight.TIME
    val colors = LightColor.entries.filter { settings.mask and it.bit != 0 }
        .let { if (settings.reversed) it.asReversed() else it }
    val first = if (time) settings.secondsFirst else settings.metersFirst
    val second = if (time) settings.secondsSecond else settings.metersSecond
    val two = if (time) settings.secondsTwo else settings.metersTwo

    fun save(mode: Int = settings.mode, mask: Int = settings.mask,
        reversed: Boolean = settings.reversed, low: Int = first, high: Int = second,
        split: Int = two) {
        settings = ManeuverTrafficLight.Settings(mode,
            if (mode == ManeuverTrafficLight.OFF) unit else mode, mask, reversed,
            if (time) settings.metersFirst else low, if (time) settings.metersSecond else high,
            if (time) settings.metersTwo else split, if (time) low else settings.secondsFirst,
            if (time) high else settings.secondsSecond, if (time) split else settings.secondsTwo)
        HudPrefs.setManeuverLightSettings(context, settings)
    }

    Column {
        ActionRow(title, "", palette, rowFill = palette.yellowSoft, onHelp = { helpOpen = true }) {
            Segmented(language.choose("Вимкнено", "Off", "Выключено"),
                metricTitle(ManeuverTrafficLight.DISTANCE, language), !enabled, palette,
                itemWidth = 96.dp, onLeft = { save(mode = ManeuverTrafficLight.OFF) },
                onRight = { save(mode = ManeuverTrafficLight.DISTANCE) },
                third = metricTitle(ManeuverTrafficLight.TIME, language),
                thirdActive = settings.mode == ManeuverTrafficLight.TIME,
                onThird = { save(mode = ManeuverTrafficLight.TIME) })
        }
        ActionRow(language.choose("Кольори", "Colors", "Цвета"), "", palette,
            enabled = enabled, verticalPadding = 5.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                LightColor.entries.forEach { color ->
                    val selected = color in colors
                    val (ink, fill) = when (color) {
                        LightColor.Red -> palette.red to palette.redSoft
                        LightColor.Yellow -> palette.yellow to palette.yellowSoft
                        LightColor.Green -> palette.green to palette.greenSoft
                    }
                    FilterChip(selected = selected, onClick = { save(mask = settings.mask xor color.bit) },
                        label = { Text(color.title(language)) },
                        enabled = enabled && (!selected || colors.size > 1),
                        colors = FilterChipDefaults.filterChipColors(labelColor = palette.muted,
                            selectedLabelColor = ink, selectedContainerColor = fill,
                            disabledSelectedContainerColor = fill,
                            disabledLabelColor = palette.muted.copy(alpha = 0.62f)))
                }
            }
        }
        if (colors.size > 1) {
            val reverse: (Boolean) -> Unit = { save(reversed = it) }
            val control = remember { mutableStateOf<SwitchExternalControl?>(null) }
            ActionRow(language.choose("Зворотний порядок кольорів", "Reverse color order",
                "Обратный порядок цветов"), colors.joinToString(" → ") { it.title(language) },
                palette, verticalPadding = 5.dp, enabled = enabled,
                toggleChecked = settings.reversed, onToggle = reverse, switchControl = control) {
                HudSwitch(settings.reversed, reverse, palette, enabled = enabled, externalControl = control)
            }
            key(unit, colors.size) {
                val twoColors = colors.size == 2
                ThresholdRow(colors[0], colors[1], unit, language, palette, enabled,
                    if (twoColors) two else first, 1, if (twoColors) 255 else second - 1) {
                    if (twoColors) save(split = it) else save(low = it)
                }
                if (!twoColors) {
                    ThresholdRow(colors[1], colors[2], unit, language, palette, enabled,
                        second, first + 1, 255) { save(high = it) }
                }
            }
        }
        Text(language.choose("255 означає, що значення недоступне або становить щонайменше 255.",
            "255 means the reading is unavailable or is at least 255.",
            "255 означает, что значение недоступно или составляет не менее 255."),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 5.dp),
            color = palette.muted, fontSize = 13.sp)
    }
    if (helpOpen) ManeuverLightExample(title, unit, settings, language, palette) { helpOpen = false }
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
private fun ManeuverLightExample(title: String, initialUnit: Int,
    settings: ManeuverTrafficLight.Settings, language: Language, palette: Palette, close: () -> Unit) {
    var unit by remember { mutableIntStateOf(initialUnit) }
    val value = if (unit == ManeuverTrafficLight.TIME) 3 else 30
    val color = LightColor.entries.first { it.bit == settings.color(value.toLong(), unit) }
    val reading = "$value ${metricUnit(unit, language)}"
    val description = language.choose("$reading до повороту ліворуч", "$reading to the left turn",
        "$reading до поворота налево")
    val scene = HudHelpScene(maneuverLightDigits = value, maneuverLightColor = color.argb)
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
