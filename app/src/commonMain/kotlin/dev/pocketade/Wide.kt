package dev.pocketade

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * How much the window can show at once. A phone, upright or sideways, shows one screen at a time.
 * [Split] (a tablet, a small DeX window) puts an opened tool beside the conversation.
 * [Desk] (a large DeX window) also keeps the conversation list open on the left.
 */
enum class WindowClass { Phone, Split, Desk }

fun windowClass(width: Dp, height: Dp) = when {
    width < 840.dp || height < 480.dp -> WindowClass.Phone
    width < 1200.dp -> WindowClass.Split
    else -> WindowClass.Desk
}

val LocalWindowClass = staticCompositionLocalOf { WindowClass.Phone }

/** Lines of chat text longer than this are hard to read; a wider pane centers the conversation. */
private val ChatWidth = 860.dp

/** The conversation list: a drawer over the screen, or on a [WindowClass.Desk] a column beside it that [shown] folds away. */
@Composable fun SidebarFrame(docked: Boolean, shown: Boolean, drawer: DrawerState, sidebar: @Composable ColumnScope.() -> Unit, content: @Composable () -> Unit) {
    if (!docked) ModalNavigationDrawer(drawerState = drawer, gesturesEnabled = drawer.isOpen, drawerContent = {
        ModalDrawerSheet(modifier = Modifier.widthIn(max = 330.dp), drawerContainerColor = Panel, content = sidebar)
    }, content = content)
    else {
        // A drawer left open before the window grew would keep Back and the unread marks waiting for it.
        LaunchedEffect(Unit) { drawer.snapTo(DrawerValue.Closed) }
        Row(Modifier.fillMaxSize().background(Ink)) {
            val edge = WindowInsets.safeDrawing.only(WindowInsetsSides.Start)
            if (shown) {
                Surface(Modifier.width(300.dp).fillMaxHeight(), color = Panel) {
                    Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Vertical)), content = sidebar)
                }
                VerticalDivider(color = Line)
            }
            Box(Modifier.weight(1f).fillMaxHeight().then(if (shown) Modifier.consumeWindowInsets(edge) else Modifier)) { content() }
        }
    }
}

/**
 * The screens under the top bar. A phone shows [view] alone. A wider window keeps the conversation on the left
 * and gives an opened tool the right side, with its own title and Back, and a divider to drag.
 */
@Composable fun Panes(view: Screen, title: String, back: () -> Unit, screen: @Composable (Screen) -> Unit) {
    if (LocalWindowClass.current == WindowClass.Phone) { screen(view); return }
    val tool = view != Screen.Chat
    var share by rememberSaveable { mutableFloatStateOf(.5f) }
    var width by remember { mutableIntStateOf(1) }
    Row(Modifier.fillMaxSize().onSizeChanged { width = it.width }) {
        Box(Modifier.weight(if (tool) 1f - share else 1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = ChatWidth)) { screen(Screen.Chat) }
        }
        if (tool) {
            Box(Modifier.width(9.dp).fillMaxHeight().pointerHoverIcon(HorizontalResizeIcon)
                .draggable(rememberDraggableState { share = (share - it / width).coerceIn(.25f, .75f) }, Orientation.Horizontal),
                contentAlignment = Alignment.Center) { VerticalDivider(color = Line) }
            Column(Modifier.weight(share).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth().height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back) { Icon(Icons.Outlined.ArrowBack, "뒤로", Modifier.size(19.dp)) }
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(end = 12.dp))
                }
                HorizontalDivider(color = Line)
                screen(view)
            }
        }
    }
}

/** What the top bar, or a tool's pane, calls [view]. */
fun UiState.title(view: Screen, harness: HarnessState) = when (view) {
    Screen.Files -> file?.path?.substringAfterLast('/') ?: "코드"; Screen.Changes -> diffPath ?: "변경 사항"
    Screen.Terminal -> "터미널"; Screen.Thread -> "작업 스레드"; Screen.Harness -> harness.doc?.title ?: "스킬 · 하네스"
    Screen.Chat -> session?.title?.takeUnless { it == "새 작업" } ?: "새 대화"
}


/**
 * Enter on a physical keyboard sends; Shift+Enter, and Enter on the screen keyboard, break the line.
 * The keyboard app gets physical keys first and types Enter as a line break itself, finishing a Korean syllable on the way.
 * So a plain Enter is only noted on its way to the keyboard app ([watchEnter]), and the line break it then types becomes the send ([take]).
 * Screen keyboards type through the keyboard app alone and never pass here.
 */
class HardEnter(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var at = 0L
    /** Types a line break at the cursor, for Shift+Enter where the text field itself ignores it (computers). */
    var lineBreak: () -> Unit = {}
    fun noteEnter(shift: Boolean) { at = if (shift) 0L else now() }
    /** [next] without the line break a plain Enter just typed, or null when this edit is something else. */
    fun take(previous: TextFieldValue, next: TextFieldValue): TextFieldValue? {
        val cursor = next.selection.start
        if (at == 0L || now() - at > 1_000 || !next.selection.collapsed || next.text.length <= previous.text.length || cursor == 0 || next.text[cursor - 1] != '\n') return null
        at = 0L
        return TextFieldValue(next.text.removeRange(cursor - 1, cursor), TextRange(cursor - 1))
    }
}

/** Ctrl+S (Cmd+S on a Mac), as in a desktop editor. */
fun Modifier.saveOnCtrlS(save: () -> Unit) = onPreviewKeyEvent { e ->
    if (!(e.isCtrlPressed || e.isMetaPressed) || e.key != ComposeKey.S) false else { if (e.type == KeyEventType.KeyDown) save(); true }
}

/** A click, and a long press for more. A mouse's right button does what the long press does. */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.pressable(onLongClick: (() -> Unit)?, onClick: () -> Unit): Modifier =
    (if (onLongClick == null) this else pointerInput(onLongClick) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) { event.changes.forEach { it.consume() }; onLongClick() }
            }
        }
    }).combinedClickable(onClick = onClick, onLongClick = onLongClick)
