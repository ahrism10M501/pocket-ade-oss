package dev.pocketade

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Dp

/* What each platform draws or does its own way. Android: src/androidMain; computers: src/desktopMain. */

/** Full-window viewer for a PC photo, video, PDF or other file. */
@Composable expect fun FileViewer(s: UiState, view: FileView, model: WorkspaceModel, openNotice: (Notice) -> Unit)

/** A PC image inside a message; [thumbnail] makes it a small square that opens the viewer. */
@Composable expect fun PcImage(path: String, alt: String, thumbnail: Dp? = null)

/** An SVG file drawn as the picture it describes. */
@Composable expect fun SvgPreview(svg: String, modifier: Modifier = Modifier)

/** Plain-text code editing with syntax colors. Reports edits and the selected text. */
@Composable expect fun CodeEditor(file: OpenFile, onChange: (String) -> Unit, onSelect: (String) -> Unit, modifier: Modifier)

/** One PC shell, drawn by a terminal emulator. */
@Composable expect fun TerminalViewport(s: TerminalState, model: WorkspaceModel, fontSize: Int, modifier: Modifier = Modifier)

/** Opens the system file picker; [onPicked] gets the chosen files and is not called when the user cancels. */
@Composable expect fun rememberFilePicker(multiple: Boolean = true, onPicked: (List<LocalFile>) -> Unit): () -> Unit

/** A keyboard with keys is attached, so the screen keyboard and the helper key bar stay away. Always true on a computer. */
@Composable expect fun hardKeyboard(): Boolean

/** Notes each Enter pressed on a physical keyboard for [HardEnter], before the keyboard app turns it into a line break. */
expect fun Modifier.watchEnter(enter: HardEnter): Modifier

/** The mouse pointer over a divider that moves sideways. */
expect val HorizontalResizeIcon: PointerIcon

/** The system Back gesture or button, while [enabled]. */
@Composable expect fun BackHandler(enabled: Boolean = true, onBack: () -> Unit)

/** Keeps the system's edge swipe away from the area [rect] returns, so the app's own edge swipe works there. */
expect fun Modifier.edgeSwipeExclusion(rect: (LayoutCoordinates) -> Rect): Modifier

/** The MIME type a file name suggests. */
expect fun mimeOf(name: String): String
