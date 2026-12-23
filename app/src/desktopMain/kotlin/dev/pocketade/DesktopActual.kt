package dev.pocketade

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.layout.LayoutCoordinates
import java.awt.Cursor
import java.awt.FileDialog
import java.awt.Frame
import java.net.URLConnection

@Composable actual fun hardKeyboard() = true

/** A plain Enter: the field types the line break, and [HardEnter] turns it into the send.
 *  Shift+Enter: the field ignores it on a computer, so the line break is typed here. */
actual fun Modifier.watchEnter(enter: HardEnter): Modifier = onPreviewKeyEvent { e ->
    if (e.key != ComposeKey.Enter && e.key != ComposeKey.NumPadEnter) false
    else if (e.isShiftPressed) { if (e.type == KeyEventType.KeyDown) enter.lineBreak(); true }
    else { if (e.type == KeyEventType.KeyDown) enter.noteEnter(false); false }
}

actual val HorizontalResizeIcon: PointerIcon = PointerIcon(Cursor(Cursor.E_RESIZE_CURSOR))

/** A window has no Back gesture; the window's Esc key and the screens' own back buttons do this. */
@Composable actual fun BackHandler(enabled: Boolean, onBack: () -> Unit) {}

actual fun Modifier.edgeSwipeExclusion(rect: (LayoutCoordinates) -> Rect): Modifier = this

private val MIME = mapOf(
    "md" to "text/markdown", "txt" to "text/plain", "json" to "application/json", "svg" to "image/svg+xml", "webp" to "image/webp",
    "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "bmp" to "image/bmp", "heic" to "image/heic",
    "pdf" to "application/pdf", "mp4" to "video/mp4", "webm" to "video/webm", "mov" to "video/quicktime", "zip" to "application/zip",
)
actual fun mimeOf(name: String): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    return MIME[ext] ?: URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
}

/** The OS file dialog (the native one on Windows and macOS, GTK's on Linux). */
@Composable actual fun rememberFilePicker(multiple: Boolean, onPicked: (List<LocalFile>) -> Unit): () -> Unit {
    val latest by rememberUpdatedState(onPicked)
    return remember(multiple) {
        {
            val dialog = FileDialog(null as Frame?, "파일 선택", FileDialog.LOAD).apply { isMultipleMode = multiple }
            dialog.isVisible = true // Modal: returns once the user picks or cancels.
            val files = dialog.files.orEmpty().filter { it.isFile }
            if (files.isNotEmpty()) latest(files.map(::DiskFile))
        }
    }
}
