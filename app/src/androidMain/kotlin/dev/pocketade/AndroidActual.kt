package dev.pocketade

import android.content.res.Configuration
import android.webkit.MimeTypeMap
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalConfiguration

@Composable actual fun hardKeyboard() = LocalConfiguration.current.let {
    it.keyboard == Configuration.KEYBOARD_QWERTY && it.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_YES
}

/** Watched on its way to the keyboard app; screen keyboards type through the keyboard app alone and never pass here,
 *  so their Enter stays a line break. A plain Enter goes on, and [HardEnter] turns the line break it types into the send.
 *  Shift+Enter is typed here: with the screen keyboard also showing, Gboard swallows it. */
actual fun Modifier.watchEnter(enter: HardEnter): Modifier = onPreInterceptKeyBeforeSoftKeyboard { e ->
    if (e.key != ComposeKey.Enter && e.key != ComposeKey.NumPadEnter) false
    else if (e.isShiftPressed) { if (e.type == KeyEventType.KeyDown) enter.lineBreak(); true }
    else { if (e.type == KeyEventType.KeyDown) enter.noteEnter(false); false }
}

actual val HorizontalResizeIcon: PointerIcon = PointerIcon(android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW)

@Composable actual fun BackHandler(enabled: Boolean, onBack: () -> Unit) = androidx.activity.compose.BackHandler(enabled, onBack)

actual fun Modifier.edgeSwipeExclusion(rect: (LayoutCoordinates) -> Rect): Modifier = systemGestureExclusion(rect)

actual fun mimeOf(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
