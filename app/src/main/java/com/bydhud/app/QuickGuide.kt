package com.bydhud.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal val Palette.guideAccent: Color
    get() = if (dark) lerp(accent, text, .4f) else Color(0xFF1565C0)

internal class GuideFocus(val step: GuideStep) {
    val bounds = mutableStateMapOf<String, Rect>()
    val anchors = step.targets + when (step.target) {
        "mail-list" -> emptyList()
        "mail-profile", "mail-notifications" -> listOf("mail-heading")
        "status", "mail", "support", "versions" -> listOf("tab")
        else -> listOf("section", "tab")
    }
}

// Join adjacent rows, but leave unrelated controls between the highlights dimmed.
private fun GuideFocus.frames(): List<Rect> {
    val rows = step.targets.mapNotNull { bounds[it] }.sortedBy { it.top }
    val frames = mutableListOf<Rect>()
    for (row in rows) {
        val previous = frames.lastOrNull()
        if (previous != null && previous.left == row.left && previous.right == row.right &&
            row.top <= previous.bottom + 1f) {
            frames[frames.lastIndex] = previous.copy(bottom = maxOf(previous.bottom, row.bottom))
        } else frames.add(row)
    }
    return frames
}

internal val LocalGuideFocus = compositionLocalOf<GuideFocus?> { null }

internal fun Modifier.guideAnchor(id: String) = composed {
    val focus = LocalGuideFocus.current
    if (focus == null || id !in focus.anchors) this else {
        DisposableEffect(focus, id) { onDispose { focus.bounds.remove(id) } }
        onGloballyPositioned {
            val rect = it.boundsInRoot()
            if (rect.isEmpty) focus.bounds.remove(id) else focus.bounds[id] = rect
        }
    }
}

// The scrim intercepts pointers. Also exclude the demonstration from keyboard and accessibility actions.
private fun Modifier.guideBackdrop() = clearAndSetSemantics {}.focusProperties { canFocus = false }

internal enum class GuideEntry { Invitation, Picker }

@Composable
internal fun GuideHost(
    copy: Copy, p: Palette, entry: GuideEntry, onClose: () -> Unit, content: @Composable (GuideStep) -> Unit
) {
    var tour by remember { mutableStateOf<GuideTour?>(null) }
    DisposableEffect(Unit) {
        val session = Any()
        DeveloperMailbox.openGuide(session)
        onDispose { DeveloperMailbox.closeGuide(session) }
    }
    val current = tour
    if (current == null && entry == GuideEntry.Invitation) {
        GuideInvitation(copy.language, p, onStart = { tour = GuideTour(guideCatalog(copy)) }, onSkip = onClose)
        return
    }
    if (current == null || current.singleTopic) {
        GuidePicker(copy, p, visible = current == null, onClose = onClose, onStart = { tour = it })
    }
    if (current == null) return
    val step = current.current
    val focus = remember(step) { GuideFocus(step) }
    fun exit() { if (current.singleTopic) tour = null else onClose() }
    // A separate window keeps input and focus away from the live runtime underneath.
    Dialog(onDismissRequest = ::exit, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(p.background)) {
            CompositionLocalProvider(LocalGuideFocus provides focus) {
                Box(Modifier.fillMaxSize().guideBackdrop()) {
                    key(step.target) {
                        content(step)
                        if (step.target in listOf("mail-list", "mail-profile", "mail-notifications")) {
                            MailDialog(DeveloperMailbox, copy.language, p, demo = true,
                                showSettings = step.target != "mail-list") {}
                        }
                    }
                }
            }
            GuideOverlay(current, focus, copy.language, p,
                onNext = { if (current.last) exit() else tour = current.next() },
                onBack = { tour = current.previous() }, onExit = onClose)
        }
    }
}

private fun Language.guideTitle() = choose("Швидкий гід", "Quick guide", "Быстрый гид")

@Composable
private fun GuideInvitation(language: Language, p: Palette, onStart: () -> Unit, onSkip: () -> Unit) {
    Dialog(onDismissRequest = onSkip, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false
    )) {
        val context = LocalContext.current
        DisposableEffect(Unit) {
            HudRuntimeUpgradeGuard.markGuideOffered(context)
            onDispose {}
        }
        val shape = RoundedCornerShape(8.dp)
        Column(
            Modifier.widthIn(max = 620.dp).fillMaxWidth(.94f).clip(shape).background(p.surface)
                .border(1.dp, p.borderStrong, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(language.guideTitle(), color = p.text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(language.choose(
                "Пропонуємо ознайомитися з можливостями BYD HUD та налаштуваннями застосунку за допомогою інтерактивного гіда.\n\n" +
                    "Усі дії демонстраційні й не змінюють ваших налаштувань.\n\n" +
                    "Ви можете завершити огляд у будь-який момент або запустити його пізніше за допомогою кнопки «Швидкий гід» на верхній панелі застосунку.",
                "Take an interactive tour of BYD HUD features and settings.\n\n" +
                    "The guide uses examples and leaves your settings unchanged.\n\n" +
                    "You can end the tour at any time or start it later using Quick guide in the top bar.",
                "Предлагаем познакомиться с возможностями BYD HUD и настройками приложения с помощью интерактивного гида.\n\n" +
                    "Все действия демонстрационные и не меняют ваших настроек.\n\n" +
                    "Вы можете завершить обзор в любой момент или запустить его позже кнопкой «Быстрый гид» на верхней панели приложения."
            ), modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                color = p.text, fontSize = 16.sp, lineHeight = 23.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HudButton(language.choose("ОК", "OK", "ОК"), p, primary = true,
                    width = 0.dp, modifier = Modifier.weight(1f), onClick = onStart)
                HudButton(language.choose("Пропустити", "Skip", "Пропустить"), p,
                    width = 0.dp, modifier = Modifier.weight(1f), onClick = onSkip)
            }
        }
    }
}

@Composable
internal fun GuideHeaderButton(language: Language, p: Palette, enabled: Boolean, onClick: () -> Unit) {
    HeaderAction(language.guideTitle(), p, icon = Icons.Outlined.Info, enabled = enabled, onClick = onClick)
}

@Composable
private fun GuidePicker(c: Copy, p: Palette, visible: Boolean, onClose: () -> Unit, onStart: (GuideTour) -> Unit) {
    val language = c.language
    fun t(uk: String, en: String, ru: String) = language.choose(uk, en, ru)
    val catalog = remember(language) { guideCatalog(c) }
    val groups = remember(catalog) { catalog.groupBy { it.group } }
    var selected by remember(language) { mutableStateOf(catalog.first().group) }
    var query by remember { mutableStateOf("") }
    // Keep both lists in place while a single topic temporarily replaces the dialog.
    val sections = remember { LazyListState() }
    val results = remember(selected, query) { LazyListState() }
    if (!visible) return
    val searching = query.isNotBlank()
    val matches = remember(query, selected, catalog) {
        if (searching) catalog.matching(query) else groups.getValue(selected)
    }
    val accent = p.guideAccent
    val shape = RoundedCornerShape(8.dp)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = true)) {
        val focus = LocalFocusManager.current
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth(.94f).heightIn(max = 540.dp).fillMaxHeight(.9f)
                .clip(shape).background(p.surface).border(1.dp, p.borderStrong, shape).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HudButton(t("Повний огляд", "Full tour", "Полный обзор"), p, true, width = 176.dp,
                    icon = Icons.Outlined.PlayArrow) { onStart(GuideTour(catalog)) }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(language.guideTitle(), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = p.text)
                    Text(t("Гід показує приклади й не змінює ваші налаштування.",
                        "The guide uses examples and keeps your settings unchanged.",
                        "Гид показывает примеры и не меняет ваши настройки."), fontSize = 14.sp, color = p.muted)
                }
                HudIconButton(android.R.drawable.ic_menu_close_clear_cancel, t("Закрити", "Close", "Закрыть"), p, p.text, onClick = onClose)
            }
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.width(264.dp).fillMaxHeight().clip(shape)
                    .background(p.panelAlt).border(1.dp, p.border, shape).padding(8.dp)) {
                    Text(t("РОЗДІЛИ", "SECTIONS", "РАЗДЕЛЫ"), color = p.muted, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp))
                    LazyColumn(state = sections, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(groups.keys.toList(), key = { it }) { name ->
                            val active = name == selected && !searching
                            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).clip(shape)
                                .background(if (active) p.active else Color.Transparent)
                                .border(1.dp, if (active) p.accent else Color.Transparent, shape)
                                .clickable(role = Role.Button) {
                                    focus.clearFocus()
                                    query = ""
                                    selected = name
                                }.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(name, Modifier.weight(1f), fontSize = 15.sp, color = p.text,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                                Text(groups.getValue(name).size.toString(), fontSize = 13.sp, color = if (active) accent else p.muted)
                            }
                        }
                    }
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val hint = t("Знайти окрему функцію", "Find a feature", "Найти отдельную функцию")
                    Row(Modifier.fillMaxWidth().height(46.dp).clip(shape).background(p.field)
                        .border(1.dp, p.borderStrong, shape).padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Outlined.Search, null, Modifier.size(22.dp), tint = p.muted)
                        BasicTextField(query, { query = it }, singleLine = true,
                            textStyle = TextStyle(fontSize = 16.sp, color = p.text),
                            cursorBrush = SolidColor(p.accent),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                            modifier = Modifier.weight(1f).semantics { contentDescription = hint },
                            decorationBox = { text ->
                                Box(Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.CenterStart) {
                                    if (query.isEmpty()) Text(hint, color = p.muted, fontSize = 16.sp)
                                    text()
                                }
                            })
                        if (query.isNotEmpty()) HudIconButton(android.R.drawable.ic_menu_close_clear_cancel, t("Очистити пошук", "Clear search", "Очистить поиск"),
                            p, p.muted, modifier = Modifier.size(36.dp)) { query = "" }
                    }
                    Column(Modifier.fillMaxWidth().weight(1f).clip(shape).background(p.panel).border(1.dp, p.border, shape)) {
                        Text(if (searching) t("Результати пошуку", "Search results", "Результаты поиска") else selected,
                            color = p.muted, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                            modifier = Modifier.fillMaxWidth().background(p.panelAlt).padding(horizontal = 14.dp, vertical = 10.dp))
                        if (matches.isEmpty()) {
                            Text(t("Нічого не знайдено. Спробуйте інше слово.", "No matches. Try another word.",
                                "Ничего не найдено. Попробуйте другое слово."), color = p.muted, fontSize = 15.sp, modifier = Modifier.padding(16.dp))
                        }
                        key(selected, query) {
                            LazyColumn(state = results) {
                                items(matches, key = { it.target }) { step ->
                                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp)
                                        .clickable(role = Role.Button) { onStart(GuideTour(listOf(step))) }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(step.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = p.text)
                                            Text(if (searching) step.group else step.explanation, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                fontSize = 13.sp, color = p.muted)
                                        }
                                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(22.dp), tint = accent)
                                    }
                                    Spacer(Modifier.fillMaxWidth().height(1.dp).background(p.border))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideOverlay(
    tour: GuideTour, focus: GuideFocus, language: Language, p: Palette,
    onNext: () -> Unit, onBack: () -> Unit, onExit: () -> Unit
) {
    val step = tour.current
    val density = LocalDensity.current
    val padding = with(density) { 4.dp.toPx() }
    val frames = focus.frames().map { it.inflate(padding) }
    val contextFrames = listOfNotNull(focus.bounds["section"], focus.bounds["tab"], focus.bounds["mail-heading"])
        .map { it.inflate(padding / 2) }
    val main = focus.bounds[step.target]
    val frame = main?.let { target ->
        frames.firstOrNull { it.contains(target.center) }
    }
    val shape = RoundedCornerShape(8.dp)
    val accent = p.guideAccent
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        }) {
            val shade = Color.Black.copy(alpha = .73f)
            if (frame == null) {
                drawRect(shade)
            } else {
                val radius = CornerRadius(9.dp.toPx())
                val window = Path().apply {
                    (frames + contextFrames).forEach { addRoundRect(RoundRect(it, radius)) }
                }
                clipPath(window, ClipOp.Difference) { drawRect(shade) }
                for (rect in contextFrames) {
                    drawRoundRect(p.accent, rect.topLeft, rect.size, radius, style = Stroke(1.dp.toPx()))
                }
                for (rect in frames) {
                    drawRoundRect(p.accent, rect.topLeft, rect.size, radius, style = Stroke(2.dp.toPx()))
                }
            }
        }
        if (frame != null) {
            val column = frames.filter { frame.center.x in it.left..it.right }
            val above = with(density) { column.minOf { it.top }.toDp() }
            val bottom = with(density) { column.maxOf { it.bottom }.toDp() }
            val spaceBelow = maxHeight - bottom - 82.dp
            val below = spaceBelow >= above - 12.dp
            val compact = maxOf(spaceBelow, above) < 240.dp
            val width = minOf(if (compact) 620.dp else 450.dp, maxWidth - 32.dp)
            val center = with(density) { frame.center.x.toDp() }
            val left = (center - width / 2).coerceIn(16.dp, maxWidth - width - 16.dp)
            val gap = if (compact) 24.dp else 36.dp
            val cardHeight = (if (below) spaceBelow - gap else above - gap - 12.dp).coerceAtLeast(1.dp)
            val x = center.coerceIn(left + 20.dp, left + width - 20.dp)
            Canvas(Modifier.offset(x - 10.dp, if (below) bottom else above - gap).size(20.dp, gap)) {
                val tip = Offset(size.width / 2, if (below) 5.dp.toPx() else size.height - 5.dp.toPx())
                val end = Offset(tip.x, if (below) size.height else 0f)
                val wing = 6.dp.toPx()
                val dy = if (below) wing else -wing
                val stroke = 2.5.dp.toPx()
                drawLine(p.accent, tip, end, stroke, StrokeCap.Round)
                drawLine(p.accent, tip, tip + Offset(wing, dy), stroke, StrokeCap.Round)
                drawLine(p.accent, tip, tip + Offset(-wing, dy), stroke, StrokeCap.Round)
            }
            Box(Modifier.offset(left, if (below) bottom + gap else 12.dp).width(width).height(cardHeight),
                contentAlignment = if (below) Alignment.TopCenter else Alignment.BottomCenter) {
                key(step.target) {
                    Column(Modifier.fillMaxWidth().clip(shape).background(p.panel).border(1.dp, p.accent, shape)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = if (compact) 9.dp else 14.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (!compact && step.title != step.group) Text(step.group, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(step.title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = p.text)
                        Text(step.explanation, fontSize = 16.sp, lineHeight = 22.sp, color = p.text)
                    }
                }
            }
        }
        Row(Modifier.align(Alignment.BottomStart).padding(start = 18.dp, bottom = 78.dp)
            .clip(shape).background(p.panel).border(1.dp, p.borderStrong, shape).padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            HudButton(if (tour.last) language.choose("Завершити", "Finish", "Завершить") else language.choose("Далі", "Next", "Далее"),
                p, true, width = if (tour.last) 120.dp else 88.dp, enabled = frame != null, horizontalPadding = 6.dp,
                icon = if (tour.last) Icons.Outlined.Check else Icons.AutoMirrored.Outlined.ArrowForward, onClick = onNext)
            if (!tour.singleTopic) HudButton(language.choose("Назад", "Back", "Назад"), p, false,
                width = 88.dp, enabled = !tour.first, horizontalPadding = 6.dp,
                icon = Icons.AutoMirrored.Outlined.ArrowBack, onClick = onBack)
            if (!tour.last) HudButton(language.choose("Вийти", "Exit", "Выйти"), p, false,
                width = 56.dp, horizontalPadding = 6.dp, fontStyle = FontStyle.Italic, onClick = onExit)
            Text("${tour.index + 1} / ${tour.steps.size}", color = p.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}
