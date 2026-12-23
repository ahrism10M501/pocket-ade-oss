package dev.pocketade

import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.isTraySupported
import androidx.compose.ui.window.rememberTrayState
import androidx.compose.ui.window.rememberWindowState
import dev.pocketade.res.*
import org.jetbrains.compose.resources.painterResource
import java.awt.Dimension

/** Pocket ADE for a computer: the phone app's screens in a window, over the same SSH pairing to the PC. */
fun main() {
    val platform = DesktopPlatform()
    val model = WorkspaceModel(platform)
    application {
        val icon = painterResource(Res.drawable.app_icon)
        val tray = rememberTrayState()
        LaunchedEffect(tray) { platform.notifier.tray = tray }
        if (isTraySupported) Tray(icon, state = tray, tooltip = "Pocket ADE")
        val window = rememberWindowState(size = DpSize(1280.dp, 800.dp), position = WindowPosition(Alignment.Center))
        Window(onCloseRequest = { model.disconnect(); exitApplication() }, state = window, title = "Pocket ADE", icon = icon,
            onPreviewKeyEvent = { e ->
                // Esc steps back out of a tool, as Back does on the phone. The terminal keeps Esc for the shell.
                val view = model.state.value.view
                if (e.key == Key.Escape && e.type == KeyEventType.KeyDown && view != Screen.Chat && view != Screen.Terminal) { model.back(); true } else false
            }) {
            LaunchedEffect(Unit) { this@Window.window.minimumSize = Dimension(420, 560) }
            // Away from the window counts as the phone's background: results notify, and a dropped link retries quietly.
            val focused = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(focused) { if (focused) model.onForeground() else model.onBackground() }
            PocketTheme { PocketApp(model) }
        }
    }
}
