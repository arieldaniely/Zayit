package io.github.kdroidfilter.seforimapp.features.sourceassistant

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kdroidfilter.seforimapp.core.presentation.utils.rememberCopyToClipboard
import io.github.kdroidfilter.seforimapp.features.bookcontent.ui.components.PaneHeader
import io.github.kdroidfilter.seforimapp.framework.di.LocalAppGraph
import io.github.kdroidfilter.seforimapp.icons.Book
import io.github.kdroidfilter.seforimapp.icons.Book_2
import io.github.kdroidfilter.seforimapp.icons.Filter
import io.github.kdroidfilter.seforimapp.icons.Library_books
import io.github.kdroidfilter.seforimapp.icons.Link
import io.github.kdroidfilter.seforimapp.icons.Manage_search
import io.github.kdroidfilter.seforimapp.icons.MaterialIconsDisplay_settings
import io.github.kdroidfilter.seforimapp.icons.MaterialSymbolsMagicButton
import io.github.kdroidfilter.seforimapp.icons.Target
import io.github.kdroidfilter.seforimlibrary.core.models.Line
import io.github.kdroidfilter.seforimlibrary.search.SearchMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.Icon
import org.jetbrains.jewel.ui.component.IconActionButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.icon.IconKey
import org.jetbrains.jewel.ui.icons.AllIconsKeys
import seforimapp.seforimapp.generated.resources.*
import java.awt.FileDialog
import java.awt.Frame
import java.nio.file.Path
import java.util.UUID

private data class SourceExchange(
    val question: String,
    val timeline: List<SourceEvent> = emptyList(),
    val answer: SourceAnswer? = null,
)

private data class SourcePalette(
    val surface: Color,
    val accent: Color,
    val text: Color,
    val secondary: Color,
    val border: Color,
) {
    val tint get() = accent.copy(alpha = 0.09f)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourceAssistantView(
    anchor: Line?,
    contextScopes: List<SourceScope>,
    onOpen: (SourceCard) -> Unit,
    onHide: () -> Unit,
) {
    val graph = LocalAppGraph.current
    val runtime = remember(graph.settings) { LocalSourceModel(graph.settings) }
    DisposableEffect(runtime) { onDispose { runtime.dispose() } }
    val assistant = remember(graph, runtime) { SourceAssistant(graph, runtime) }
    val coroutine = rememberCoroutineScope()
    var file by remember { mutableStateOf<Path?>(null) }
    var runtimeReady by remember { mutableStateOf(false) }
    var foundModels by remember { mutableStateOf(emptyList<Path>()) }
    LaunchedEffect(runtime) {
        withContext(Dispatchers.IO) { Triple(runtime.discoverModel(), runtime.knownModels(), runtime.hasRuntime()) }.let {
            file = it.first
            foundModels = it.second
            runtimeReady = it.third
        }
    }
    var exchanges by remember { mutableStateOf(emptyList<SourceExchange>()) }
    val history = remember { SourceHistory() }
    var chatId by remember { mutableStateOf(UUID.randomUUID()) }
    var historyOpen by remember { mutableStateOf(false) }
    var historyError by remember { mutableStateOf(false) }
    var work by remember { mutableStateOf<Job?>(null) }
    var download by remember { mutableStateOf<Job?>(null) }
    var engineDownload by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var modelError by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val copy = rememberCopyToClipboard()
    val theme = JewelTheme.globalColors
    val colors =
        SourcePalette(
            theme.panelBackground,
            theme.outlines.focused,
            theme.text.normal,
            theme.text.normal.copy(alpha = 0.72f),
            theme.borders.normal.copy(alpha = 0.65f),
        )

    fun launchRequest(
        request: String = draft,
        explore: Pair<SourceAction, SourceCard>? = null,
    ) {
        if (work != null || request.isBlank()) return
        val text = request.trim()
        val last = exchanges.lastOrNull { !it.answer?.cards.isNullOrEmpty() }
        val entry = exchanges.size
        exchanges = exchanges + SourceExchange(text)
        draft = ""
        work =
            coroutine.launch {
                val answer =
                    try {
                        assistant.answer(
                            text,
                            contextScopes,
                            file.takeIf { runtimeReady },
                            anchor,
                            last?.answer?.cards.orEmpty(),
                            last?.question,
                            explore,
                            onThinking = { text ->
                                withContext(Dispatchers.Main) {
                                    exchanges =
                                        exchanges.updated(entry) {
                                            it.copy(timeline = it.timeline.thinkingUpdate(text))
                                        }
                                }
                            },
                        ) { item ->
                            withContext(Dispatchers.Main) {
                                exchanges =
                                    exchanges.updated(entry) {
                                        it.copy(timeline = it.timeline.toolUpdate(item))
                                    }
                            }
                        }
                    } catch (_: CancellationException) {
                        SourceAnswer(status = SourceStatus.CANCELLED)
                    } catch (failure: Exception) {
                        System.err.println("Source assistant: ${failure.message}")
                        SourceAnswer(status = SourceStatus.MODEL_ERROR)
                    }
                exchanges = exchanges.updated(entry) { it.copy(answer = answer) }
                val turns = exchanges.mapNotNull { exchange -> exchange.answer?.let { SavedTurn(exchange.question, it) } }
                val id = chatId
                if (turns.isNotEmpty()) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        historyError = runCatching { history.save(id, turns) }.isFailure
                    }
                }
                work = null
            }
    }

    fun selectModel(path: Path) {
        modelError = !runtime.choose(path)
        if (!modelError) file = path
    }

    LaunchedEffect(exchanges.size, exchanges.lastOrNull()?.answer) {
        if (exchanges.isNotEmpty()) listState.animateScrollToItem(exchanges.lastIndex)
    }
    LaunchedEffect(copied) {
        kotlinx.coroutines.delay(1800)
        copied = null
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Column(Modifier.fillMaxSize()) {
            PaneHeader(stringResource(Res.string.source_assistant), onHide = onHide) {
                if (work == null && !settingsOpen) {
                    ToolButton(AllIconsKeys.Vcs.History, Res.string.sa_history) { historyOpen = !historyOpen }
                    ToolButton(AllIconsKeys.General.Add, Res.string.sa_new) {
                        chatId = UUID.randomUUID()
                        historyOpen = false
                        exchanges = emptyList()
                        draft = ""
                    }
                }
                ToolButton(AllIconsKeys.General.Settings, Res.string.sa_models) { settingsOpen = !settingsOpen }
            }
            if (historyError) Text(stringResource(Res.string.sa_history_error), Modifier.padding(8.dp), color = colors.secondary)
            if (settingsOpen) {
                SourceChip(stringResource(Res.string.sa_return), colors) { settingsOpen = false }
                val chooseTitle = stringResource(Res.string.sa_choose_model)
                val runtimeTitle = stringResource(Res.string.sa_choose_runtime)
                ModelOptions(
                    colors,
                    file,
                    foundModels,
                    runtimeReady,
                    modelError,
                    download != null,
                    progress,
                    work == null,
                    supportsEngineDownload = runtime.canDownloadRuntime,
                    downloadingEngine = engineDownload != null,
                    onSelect = ::selectModel,
                    onBrowse = {
                        pickFile(chooseTitle, "*.*")?.let { selected ->
                            progress = null
                            modelError = false
                            download =
                                coroutine.launch {
                                    try {
                                        selectModel(runtime.importModel(selected))
                                        foundModels = withContext(Dispatchers.IO) { runtime.knownModels() }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        modelError = true
                                    } finally {
                                        download = null
                                    }
                                }
                        }
                    },
                    onRuntime = {
                        pickFile(runtimeTitle, "llama-server*")?.let {
                            runtime.chooseRuntime(it)
                            runtimeReady = runtime.hasRuntime()
                        }
                    },
                    onEngineDownload = {
                        if (engineDownload != null) {
                            engineDownload?.cancel()
                        } else {
                            modelError = false
                            engineDownload =
                                coroutine.launch {
                                    try {
                                        runtime.downloadRuntime()
                                        runtimeReady = withContext(Dispatchers.IO) { runtime.hasRuntime() }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        modelError = true
                                    } finally {
                                        engineDownload = null
                                    }
                                }
                        }
                    },
                    onDownload = {
                        if (download == null) {
                            progress = null
                            modelError = false
                            download =
                                coroutine.launch {
                                    try {
                                        val path = runtime.downloadModel { progress = it }
                                        selectModel(path)
                                        foundModels = withContext(Dispatchers.IO) { runtime.knownModels() }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        modelError = true
                                    } finally {
                                        download = null
                                        progress = null
                                    }
                                }
                        } else {
                            download?.cancel()
                        }
                    },
                )
            } else if (historyOpen) {
                HistoryView(
                    history,
                    colors,
                    onBack = { historyOpen = false },
                    onOpen = { id, turns ->
                        chatId = id
                        exchanges = turns.map { SourceExchange(it.question, answer = it.answer) }
                        draft = ""
                        historyError = false
                        historyOpen = false
                    },
                    onDelete = { id ->
                        if (id == chatId) {
                            chatId = UUID.randomUUID()
                            exchanges = emptyList()
                            draft = ""
                        }
                    },
                    onError = { historyError = true },
                )
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = listState,
                    contentPadding =
                        androidx.compose.foundation.layout
                            .PaddingValues(14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    if (exchanges.isEmpty()) {
                        item { WelcomeCard(colors, anchor?.heRef, { launchRequest(it) }) }
                    }
                    items(exchanges) { exchange ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                exchange.question,
                                Modifier
                                    .align(Alignment.Start)
                                    .clip(RoundedCornerShape(15.dp, 4.dp, 15.dp, 15.dp))
                                    .background(colors.tint)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                color = colors.text,
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                            )
                            if (work == null) {
                                Row(Modifier.align(Alignment.Start), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                    ToolButton(AllIconsKeys.Actions.Edit, Res.string.sa_edit) { draft = exchange.question }
                                    ToolButton(AllIconsKeys.Actions.Refresh, Res.string.sa_again) { launchRequest(exchange.question) }
                                    ToolButton(AllIconsKeys.Actions.Copy, Res.string.sa_copy) { copy(exchange.question) }
                                }
                            }
                            Activity(exchange, colors)
                            exchange.answer?.let { answer ->
                                if (answer.contextFull) {
                                    Text(stringResource(Res.string.sa_context_full), color = colors.secondary, fontSize = 12.sp)
                                }
                                if (answer.repetitionStopped) {
                                    Text(stringResource(Res.string.sa_repetition), color = colors.secondary, fontSize = 12.sp)
                                } else if (answer.limited) {
                                    Text(stringResource(Res.string.sa_limit), color = colors.secondary, fontSize = 12.sp)
                                }
                                answer.status?.let { status ->
                                    Text(
                                        stringResource(status.resource),
                                        Modifier.fillMaxWidth().background(colors.surface, RoundedCornerShape(12.dp)).padding(12.dp),
                                        color = colors.secondary,
                                        fontSize = 13.sp,
                                        lineHeight = 20.sp,
                                    )
                                    if (status == SourceStatus.MODEL_REQUIRED || status == SourceStatus.MODEL_ERROR) {
                                        SourceChip(stringResource(Res.string.sa_models), colors, MaterialIconsDisplay_settings) {
                                            settingsOpen = true
                                        }
                                    }
                                }
                                if (answer.cards.isNotEmpty()) {
                                    val heading = stringResource(Res.string.sa_sheet)
                                    val ending = stringResource(Res.string.sa_conclusion)
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            heading,
                                            Modifier.weight(1f),
                                            color = colors.text,
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                        ToolButton(AllIconsKeys.Actions.Copy, Res.string.sa_copy_sheet) {
                                            copy(answer.markdown(exchange.question, ending))
                                        }
                                    }
                                    answer.overview?.let {
                                        SelectionContainer { Text(it, color = colors.text, fontSize = 15.sp, lineHeight = 24.sp) }
                                    }
                                }
                                answer.cards.forEachIndexed { index, card ->
                                    ResultCard(
                                        card,
                                        answer.showLink,
                                        copied == card.link,
                                        colors,
                                        primary = index == 0 && answer.cards.size > 1,
                                        onOpen = { onOpen(card) },
                                        onCopy = {
                                            copy(card.link)
                                            copied = card.link
                                        },
                                        onExplore =
                                            if (work == null) {
                                                { action, label -> launchRequest("$label · ${card.title}", action to card) }
                                            } else {
                                                null
                                            },
                                    )
                                }
                                answer.conclusion?.let {
                                    Text(stringResource(Res.string.sa_conclusion), color = colors.text, fontWeight = FontWeight.Bold)
                                    SelectionContainer { Text(it, color = colors.text, fontSize = 15.sp, lineHeight = 24.sp) }
                                }
                            }
                        }
                    }
                }
                val shape = RoundedCornerShape(17.dp)
                var focused by remember { mutableStateOf(false) }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                        .clip(shape)
                        .background(colors.surface)
                        .border(1.dp, if (focused) colors.accent else colors.border, shape)
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val hint = stringResource(if (exchanges.isEmpty()) Res.string.sa_hint else Res.string.sa_follow)
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it.take(400) },
                        modifier =
                            Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.padding(5.dp).onPreviewKeyEvent {
                                if (it.key == Key.Enter && it.type == KeyEventType.KeyDown && !it.isShiftPressed) {
                                    launchRequest()
                                    true
                                } else {
                                    false
                                }
                            },
                        textStyle = TextStyle(color = colors.text, fontSize = 14.sp, lineHeight = 21.sp),
                        cursorBrush = SolidColor(colors.accent),
                        maxLines = 4,
                        decorationBox = { field ->
                            Box {
                                if (draft.isEmpty()) Text(hint, color = colors.secondary, fontSize = 13.sp)
                                field()
                            }
                        },
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val ready = file != null && runtimeReady
                        SourceChip(
                            stringResource(if (ready) Res.string.sa_local_model else Res.string.sa_setup),
                            colors,
                            MaterialIconsDisplay_settings,
                        ) { settingsOpen = true }
                        if (work == null) {
                            ToolButton(AllIconsKeys.Vcs.History, Res.string.sa_history) { historyOpen = true }
                        }
                        Spacer(Modifier.weight(1f))
                        if (work == null && draft.isNotBlank()) {
                            ToolButton(AllIconsKeys.Actions.Close, Res.string.sa_clear) { draft = "" }
                        }
                        val busy = work != null
                        val enabled = busy || draft.isNotBlank()
                        val label = stringResource(if (busy) Res.string.sa_cancel else Res.string.sa_send)
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(if (enabled) colors.accent else colors.tint)
                                .clickable(enabled = enabled, onClickLabel = label) {
                                    if (busy) work?.cancel() else launchRequest()
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(16.dp)) {
                                val ink = if (enabled) Color.White else colors.secondary
                                val u = size.width / 16
                                if (busy) {
                                    drawRect(
                                        ink,
                                        Offset(3 * u, 3 * u),
                                        androidx.compose.ui.geometry
                                            .Size(10 * u, 10 * u),
                                    )
                                } else {
                                    val tip = Offset(8 * u, 2 * u)
                                    drawLine(ink, Offset(8 * u, 14 * u), tip, 2 * u)
                                    drawLine(ink, Offset(2 * u, 8 * u), tip, 2 * u)
                                    drawLine(ink, Offset(14 * u, 8 * u), tip, 2 * u)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ToolButton(
    key: IconKey,
    resource: StringResource,
    onClick: () -> Unit,
) {
    val label = stringResource(resource)
    Tooltip({ Text(label) }) {
        IconActionButton(key = key, onClick = onClick, contentDescription = label)
    }
}

@Composable
private fun WelcomeCard(
    colors: SourcePalette,
    reference: String?,
    onExample: (String) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(top = 36.dp, start = 5.dp, end = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(66.dp).background(Brush.radialGradient(listOf(colors.tint, Color.Transparent)), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(MaterialSymbolsMagicButton, null, Modifier.size(32.dp), tint = colors.accent)
        }
        Text(stringResource(Res.string.sa_welcome), color = colors.text, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        Text(stringResource(Res.string.sa_description), color = colors.secondary, fontSize = 13.sp)
        Spacer(Modifier.height(14.dp))
        val examples =
            listOf(
                Manage_search to stringResource(Res.string.sa_example_topic),
                Book_2 to
                    if (reference.isNullOrBlank()) {
                        stringResource(Res.string.sa_example_commentary)
                    } else {
                        stringResource(Res.string.sa_here, reference)
                    },
                Link to stringResource(Res.string.sa_example_link),
            )
        for ((icon, example) in examples) {
            val shape = RoundedCornerShape(12.dp)
            val interaction = remember { MutableInteractionSource() }
            val hovered by interaction.collectIsHoveredAsState()
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .hoverable(interaction)
                    .background(if (hovered) colors.tint else colors.surface)
                    .border(1.dp, if (hovered) colors.accent else colors.border, shape)
                    .clickable { onExample(example) }
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(icon, null, Modifier.size(18.dp), tint = colors.accent)
                Text(example, Modifier.weight(1f), color = colors.text, fontSize = 13.sp, lineHeight = 19.sp)
                Icon(AllIconsKeys.General.ChevronLeft, null, Modifier.size(16.dp))
            }
        }
    }
}

internal sealed interface SourceEvent {
    data class Thought(
        val text: String,
    ) : SourceEvent

    data class Tool(
        val step: SourceStep,
    ) : SourceEvent
}

internal fun List<SourceEvent>.thinkingUpdate(text: String): List<SourceEvent> {
    val prefix = if (text.isNotEmpty() && lastOrNull() is SourceEvent.Thought) dropLast(1) else this
    return prefix + SourceEvent.Thought(text)
}

internal fun List<SourceEvent>.toolUpdate(item: SourceStep): List<SourceEvent> {
    if (item.count != null) {
        val index =
            indexOfLast {
                it is SourceEvent.Tool && it.step.action == item.action && it.step.query == item.query && it.step.count == null
            }
        if (index >= 0) return toMutableList().also { it[index] = SourceEvent.Tool(item) }
    }
    return this + SourceEvent.Tool(item)
}

@Composable
private fun Activity(
    exchange: SourceExchange,
    colors: SourcePalette,
) {
    var expanded by remember { mutableStateOf(false) }
    val busy = exchange.answer == null
    val events = exchange.timeline
    if (!busy && events.isEmpty()) return
    val count = events.count { it is SourceEvent.Tool }
    Column(
        Modifier.fillMaxWidth().background(colors.tint, RoundedCornerShape(9.dp)).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(MaterialSymbolsMagicButton, null, Modifier.size(16.dp), tint = colors.accent)
            val label = if (busy) stringResource(Res.string.sa_working) else stringResource(Res.string.sa_steps, count)
            Text(label, Modifier.weight(1f), color = colors.text, fontSize = 12.sp)
            Icon(if (expanded) AllIconsKeys.General.ChevronUp else AllIconsKeys.General.ChevronDown, null, Modifier.size(14.dp))
        }
        if (expanded || busy) {
            if (expanded) Text(stringResource(Res.string.sa_draft_warning), color = colors.secondary, fontSize = 11.sp)
            val viewport =
                if (expanded) {
                    Modifier
                } else {
                    Modifier
                        .heightIn(max = 130.dp)
                        .verticalScroll(rememberScrollState(), enabled = false, reverseScrolling = true)
                }
            Column(Modifier.fillMaxWidth().then(viewport), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                events.forEach { event ->
                    when (event) {
                        is SourceEvent.Tool -> StepRow(event.step, colors)
                        is SourceEvent.Thought ->
                            if (event.text.isNotBlank()) {
                                SelectionContainer {
                                    Text(event.text, color = colors.secondary, fontSize = 13.sp, lineHeight = 20.sp)
                                }
                            }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepRow(
    step: SourceStep,
    colors: SourcePalette,
) {
    val mode = step.mode?.let { stringResource(it.resource) }
    val scope = step.scope?.displayName()
    val count = step.count?.let { stringResource(Res.string.sa_match_count, it) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(step.action.icon, null, Modifier.size(15.dp), tint = colors.accent)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                listOfNotNull(stringResource(step.action.resource), mode, scope, count).joinToString(" · "),
                color = colors.text,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (step.query.isNotBlank()) {
                Text(step.query, color = colors.secondary, fontSize = 12.sp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultCard(
    card: SourceCard,
    showLink: Boolean,
    copied: Boolean,
    colors: SourcePalette,
    primary: Boolean,
    onOpen: () -> Unit,
    onCopy: () -> Unit,
    onExplore: ((SourceAction, String) -> Unit)?,
) {
    var expanded by remember(card.link) { mutableStateOf(false) }
    var clipped by remember(card.link) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().animateContentSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (primary || card.foundation) {
            val labels =
                listOfNotNull(
                    stringResource(Res.string.sa_primary).takeIf { primary },
                    stringResource(Res.string.sa_foundation).takeIf { card.foundation },
                )
            Text(labels.joinToString(" · "), color = colors.secondary, fontSize = 12.sp)
        }
        card.summary?.let {
            SelectionContainer { Text(it, color = colors.text, fontSize = 15.sp, lineHeight = 23.sp, fontWeight = FontWeight.Medium) }
        }
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = stringResource(Res.string.sa_open_book), onClick = onOpen),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Book, null, Modifier.size(16.dp), tint = colors.accent)
            Text(card.title, Modifier.weight(1f), color = colors.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Icon(AllIconsKeys.Actions.OpenNewTab, null, Modifier.size(16.dp))
        }
        if (card.excerpt.isNotBlank()) {
            Column(
                Modifier.fillMaxWidth().background(colors.tint, RoundedCornerShape(10.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                SelectionContainer {
                    Text(
                        if (expanded) card.excerpt else card.evidence ?: card.excerpt,
                        color = colors.text,
                        fontSize = 15.sp,
                        lineHeight = 24.sp,
                        maxLines = if (expanded) Int.MAX_VALUE else 4,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded) clipped = it.hasVisualOverflow },
                    )
                }
                if (clipped || card.evidence != null && card.excerpt != card.evidence) {
                    Text(
                        stringResource(if (expanded) Res.string.sa_less else Res.string.sa_more),
                        Modifier.clickable { expanded = !expanded },
                        color = colors.accent,
                        fontSize = 12.sp,
                    )
                }
            }
        }
        if (showLink) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                SelectionContainer { Text(card.link, color = colors.secondary, fontSize = 11.sp) }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            if (onExplore != null) {
                val commentary = stringResource(Res.string.sa_commentaries)
                val related = stringResource(Res.string.sa_related)
                SourceChip(commentary, colors, Book_2) { onExplore(SourceAction.COMMENTARIES, commentary) }
                SourceChip(related, colors, Library_books) { onExplore(SourceAction.RELATED, related) }
            }
            SourceChip(stringResource(if (copied) Res.string.sa_copied else Res.string.sa_copy_link), colors, Link, onClick = onCopy)
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
    }
}

@Composable
private fun ModelOptions(
    colors: SourcePalette,
    selected: Path?,
    models: List<Path>,
    runtimeReady: Boolean,
    error: Boolean,
    downloading: Boolean,
    progress: Float?,
    canChange: Boolean,
    supportsEngineDownload: Boolean,
    downloadingEngine: Boolean,
    onSelect: (Path) -> Unit,
    onBrowse: () -> Unit,
    onRuntime: () -> Unit,
    onEngineDownload: () -> Unit,
    onDownload: () -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(stringResource(Res.string.sa_models), color = colors.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        item {
            Text(
                selected?.fileName?.toString() ?: stringResource(Res.string.sa_no_model),
                Modifier.fillMaxWidth().background(colors.tint, RoundedCornerShape(10.dp)).padding(11.dp),
                color = colors.text,
                fontSize = 13.sp,
            )
        }
        item {
            OutlinedButton(onClick = onBrowse, enabled = canChange && !downloading) { Text(stringResource(Res.string.sa_choose_model)) }
        }
        if (models.any { it != selected }) {
            item { Text(stringResource(Res.string.sa_detected), color = colors.secondary, fontSize = 12.sp) }
            items(models.filter { it != selected }) { path ->
                OutlinedButton(onClick = { onSelect(path) }, enabled = canChange && !downloading) {
                    Text(path.fileName.toString(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        item {
            DefaultButton(onClick = onDownload, enabled = canChange) {
                Text(stringResource(if (downloading) Res.string.sa_cancel else Res.string.sa_download))
            }
        }
        if (downloading) {
            item {
                val amount by animateFloatAsState(progress ?: 0f)
                Box(Modifier.fillMaxWidth().height(4.dp).background(colors.tint, CircleShape)) {
                    Box(Modifier.fillMaxWidth(amount.coerceIn(0f, 1f)).height(4.dp).background(colors.accent, CircleShape))
                }
            }
        }
        if (!runtimeReady) {
            item {
                Text(stringResource(Res.string.sa_runtime_missing), color = colors.secondary, fontSize = 13.sp, lineHeight = 20.sp)
            }
            if (supportsEngineDownload) {
                item {
                    OutlinedButton(onClick = onEngineDownload, enabled = canChange) {
                        Text(stringResource(if (downloadingEngine) Res.string.sa_cancel else Res.string.sa_install_engine))
                    }
                }
            }
        }
        item {
            OutlinedButton(onClick = onRuntime, enabled = canChange) { Text(stringResource(Res.string.sa_choose_runtime)) }
        }
        if (error) item { Text(stringResource(Res.string.sa_model_file_error), color = colors.text, fontSize = 13.sp) }
    }
}

@Composable
private fun SourceChip(
    label: String,
    colors: SourcePalette,
    icon: ImageVector? = null,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(6.dp)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Row(
        Modifier
            .clip(shape)
            .hoverable(interaction)
            .background(if (selected || hovered) colors.tint else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(13.dp), tint = colors.accent)
        Text(label, color = colors.secondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun pickFile(
    title: String,
    pattern: String,
): Path? =
    FileDialog(null as Frame?, title, FileDialog.LOAD).run {
        try {
            file = pattern
            isVisible = true
            file?.let { Path.of(directory, it) }
        } finally {
            dispose()
        }
    }

private fun List<SourceExchange>.updated(
    index: Int,
    update: (SourceExchange) -> SourceExchange,
): List<SourceExchange> = if (index !in indices) this else toMutableList().also { it[index] = update(it[index]) }

@Composable
private fun SourceScope.displayName(): String = label ?: stringResource(if (baseOnly) Res.string.sa_base else Res.string.sa_all)

private val SearchMode.resource: StringResource
    get() =
        when (this) {
            SearchMode.EXACT -> Res.string.sa_exact
            SearchMode.FLEXIBLE -> Res.string.sa_flexible
            SearchMode.SMART -> Res.string.sa_smart
        }

private val SourceAction.resource: StringResource
    get() =
        when (this) {
            SourceAction.ASK -> Res.string.sa_ask
            SourceAction.SEARCH -> Res.string.sa_search
            SourceAction.LOCATE -> Res.string.sa_locate
            SourceAction.LINK -> Res.string.sa_link
            SourceAction.READ -> Res.string.sa_read
            SourceAction.COMMENTARIES -> Res.string.sa_commentaries
            SourceAction.RELATED -> Res.string.sa_related
            SourceAction.WRITE -> Res.string.sa_write
            SourceAction.REVIEW -> Res.string.sa_review
        }

private val SourceAction.icon: ImageVector
    get() =
        when (this) {
            SourceAction.ASK -> MaterialSymbolsMagicButton
            SourceAction.SEARCH -> Manage_search
            SourceAction.LOCATE -> Target
            SourceAction.LINK -> Link
            SourceAction.READ -> Book
            SourceAction.COMMENTARIES -> Book_2
            SourceAction.RELATED -> Library_books
            SourceAction.WRITE -> MaterialSymbolsMagicButton
            SourceAction.REVIEW -> Filter
        }

private val SourceStatus.resource: StringResource
    get() =
        when (this) {
            SourceStatus.EMPTY -> Res.string.sa_no_results
            SourceStatus.DECLINED -> Res.string.sa_scope_only
            SourceStatus.MODEL_REQUIRED -> Res.string.sa_no_model
            SourceStatus.MODEL_ERROR -> Res.string.sa_model_error
            SourceStatus.NO_EVIDENCE -> Res.string.sa_no_evidence
            SourceStatus.CANCELLED -> Res.string.sa_cancelled
            SourceStatus.ERROR -> Res.string.sa_error
        }

internal fun SourceAnswer.markdown(
    question: String,
    ending: String,
): String =
    buildString {
        appendLine("# $question")
        overview?.let { appendLine("\n$it") }
        for (source in cards) {
            appendLine("\n## [${source.title}](${source.link})")
            source.summary?.let { appendLine("\n$it") }
            appendLine("\n> ${source.evidence ?: source.excerpt}")
        }
        conclusion?.let { appendLine("\n## $ending\n\n$it") }
    }

@Composable
private fun HistoryView(
    history: SourceHistory,
    colors: SourcePalette,
    onBack: () -> Unit,
    onOpen: (UUID, List<SavedTurn>) -> Unit,
    onDelete: (UUID) -> Unit,
    onError: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var chats by remember { mutableStateOf<List<SavedChat>?>(null) }
    var confirming by remember { mutableStateOf<UUID?>(null) }
    val reportError by rememberUpdatedState(onError)
    LaunchedEffect(history) {
        runCatching { history.list() }.onSuccess { chats = it }.onFailure { reportError() }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.sa_history), Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.Bold)
            SourceChip(stringResource(Res.string.sa_return), colors, onClick = onBack)
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding =
                androidx.compose.foundation.layout
                    .PaddingValues(10.dp),
        ) {
            if (chats?.isEmpty() == true) item { Text(stringResource(Res.string.sa_history_empty), color = colors.secondary) }
            items(chats.orEmpty(), key = { it.id.toString() }) { chat ->
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                scope.launch {
                                    runCatching { history.load(chat.id) }.onSuccess { onOpen(chat.id, it) }.onFailure { onError() }
                                }
                            }.padding(8.dp),
                    ) {
                        Text(chat.title, maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.text)
                        Text(
                            java.text.DateFormat
                                .getDateTimeInstance(3, 3)
                                .format(java.util.Date(chat.modified)),
                            color = colors.secondary,
                            fontSize = 11.sp,
                        )
                    }
                    if (confirming == chat.id) {
                        SourceChip(stringResource(Res.string.sa_delete_confirm), colors) {
                            scope.launch {
                                runCatching { history.delete(chat.id) }
                                    .onSuccess {
                                        chats = chats.orEmpty() - chat
                                        onDelete(chat.id)
                                        confirming = null
                                    }.onFailure { onError() }
                            }
                        }
                        ToolButton(AllIconsKeys.Actions.Close, Res.string.sa_cancel) { confirming = null }
                    } else {
                        ToolButton(AllIconsKeys.General.Delete, Res.string.sa_delete) { confirming = chat.id }
                    }
                }
            }
        }
    }
}
