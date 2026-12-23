package dev.pocketade

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One-shot CTRL / ALT from the key bar, applied to the next key typed on the soft keyboard. */
class KeyMods {
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)
    /** xterm modifier parameter: 1 + alt(2) + ctrl(4). */
    val code get() = 1 + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
    fun reset() { ctrl = false; alt = false }
    fun apply(data: String): String {
        if (!ctrl && !alt) return data
        var out = if (ctrl && data.length == 1) controlChar(data[0]) else data
        if (alt) out = "\u001b" + out
        reset(); return out
    }
}

fun controlChar(c: Char): String = when (c) {
    in 'a'..'z' -> (c - 'a' + 1).toChar().toString()
    in 'A'..'Z' -> (c - 'A' + 1).toChar().toString()
    '@', ' ', '2' -> "\u0000"; '[', '3' -> "\u001b"; '\\', '4' -> "\u001c"; ']', '5' -> "\u001d"
    '^', '6' -> "\u001e"; '_', '-', '/', '7' -> "\u001f"; '?', '8' -> "\u007f"
    else -> c.toString()
}

private class TerminalDisplay(val web: WebView) {
    var epoch = -1
    var shown = 0
    var ready = false
    fun js(code: String) { if (ready) web.evaluateJavascript(code, null) }
    fun display(state: TerminalState) {
        if (!ready) return
        if (epoch != state.epoch) {
            web.evaluateJavascript("window.pocketReset()", null)
            epoch = state.epoch; shown = 0
        }
        while (shown < state.chunks.size) {
            val data = state.chunks[shown++]
            // Base64 alphabet cannot escape the string literal.
            web.evaluateJavascript("window.pocketWrite('$data')", null)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable actual fun TerminalViewport(s: TerminalState, model: WorkspaceModel, fontSize: Int, modifier: Modifier) {
    var display by remember { mutableStateOf<TerminalDisplay?>(null) }
    val latest by rememberUpdatedState(s)
    val font by rememberUpdatedState(fontSize)
    val mods = remember { KeyMods() }
    val context = LocalContext.current
    val clipboard = remember(context) { context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }
    val paste = {
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (text.isNotEmpty()) display?.js("window.pocketPaste('${Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP)}')")
    }
    DisposableEffect(Unit) { onDispose { display?.web?.destroy(); display = null } }
    LaunchedEffect(fontSize) { display?.js("window.pocketFont($fontSize)") }
    Column(modifier) {
        AndroidView(modifier = Modifier.weight(1f).fillMaxWidth().background(Ink), factory = { ctx ->
            WebView(ctx).apply {
                WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
                setBackgroundColor(0xFF101311.toInt())
                settings.javaScriptEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
                settings.builtInZoomControls = false
                val assets = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx)).build()
                webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                        if (BuildConfig.DEBUG) android.util.Log.d("PocketTerminal", message.message())
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?) = true
                    override fun shouldInterceptRequest(view: WebView?, request: android.webkit.WebResourceRequest?) =
                        request?.url?.let { assets.shouldInterceptRequest(it) }
                }
                val renderer = TerminalDisplay(this)
                display = renderer
                // Called on the JavaBridge thread; hop to the main thread so input stays in order.
                addJavascriptInterface(object {
                    @JavascriptInterface fun input(data: String) { post { model.terminalInput(mods.apply(data)) } }
                    @JavascriptInterface fun send(data: String) { post { model.terminalInput(data) } }
                    @JavascriptInterface fun resize(cols: Int, rows: Int) { model.terminalResize(cols, rows) }
                    // Ctrl+Shift+C and Ctrl+Shift+V on a physical keyboard.
                    @JavascriptInterface fun copy(text: String) { if (text.isNotEmpty()) post { clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text)) } }
                    @JavascriptInterface fun paste() { post { paste() } }
                    @JavascriptInterface fun ready() { post { renderer.ready = true; renderer.js("window.pocketFont($font)"); renderer.display(latest) } }
                }, "Pocket")
                loadUrl("https://appassets.androidplatform.net/assets/terminal.html")
            }
        }, update = { display?.display(s) })
        // The key bar stands in for keys a screen keyboard lacks.
        if (!hardKeyboard()) ExtraKeys(mods) { key ->
            val web = display ?: return@ExtraKeys
            when (key) {
                is Key.Named -> { web.js("window.pocketKey('${key.name}',${mods.code})"); mods.reset() }
                is Key.Text -> model.terminalInput(mods.apply(key.data))
                is Key.Raw -> { mods.reset(); model.terminalInput(key.data) }
                Key.Paste -> paste()
            }
            web.js("window.pocketFocus()")
        }
    }
}

sealed interface Key {
    data class Named(val name: String) : Key   // Mode-aware sequence built by xterm.js (arrows, home, end, pages).
    data class Text(val data: String) : Key    // Subject to one-shot CTRL/ALT.
    data class Raw(val data: String) : Key     // Sent as is.
    data object Paste : Key
}

private data class KeyCap(val label: String, val key: Key?, val repeat: Boolean = false)

/** Termux-style two rows; arrows repeat while held. CTRL/ALT light up until the next key. */
@Composable private fun ExtraKeys(mods: KeyMods, press: (Key) -> Unit) {
    val rows = remember {
        listOf(
            listOf(KeyCap("ESC", Key.Text("\u001b")), KeyCap("/", Key.Text("/")), KeyCap("-", Key.Text("-")), KeyCap("HOME", Key.Named("home")),
                KeyCap("↑", Key.Named("up"), true), KeyCap("END", Key.Named("end")), KeyCap("PGUP", Key.Named("pgup"), true), KeyCap("^C", Key.Raw("\u0003"))),
            listOf(KeyCap("TAB", Key.Text("\t")), KeyCap("CTRL", null), KeyCap("ALT", null), KeyCap("←", Key.Named("left"), true),
                KeyCap("↓", Key.Named("down"), true), KeyCap("→", Key.Named("right"), true), KeyCap("PGDN", Key.Named("pgdn"), true), KeyCap("붙여넣기", Key.Paste)),
        )
    }
    val latestPress by rememberUpdatedState(press)
    Column(Modifier.fillMaxWidth().background(Panel).padding(vertical = 2.dp)) {
        rows.forEach { row ->
            Row(Modifier.fillMaxWidth().height(36.dp)) {
                row.forEach { cap ->
                    val active = (cap.label == "CTRL" && mods.ctrl) || (cap.label == "ALT" && mods.alt)
                    val fire: () -> Unit = {
                        when (cap.label) { "CTRL" -> mods.ctrl = !mods.ctrl; "ALT" -> mods.alt = !mods.alt; else -> cap.key?.let { latestPress(it) } }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().background(if (active) Line else Color.Transparent).pointerInput(cap) {
                        val pointer = this
                        coroutineScope {
                            val scope = this
                            pointer.awaitEachGesture {
                                awaitFirstDown()
                                if (cap.repeat) {
                                    // Repeat at about 16 keys per second after a short hold.
                                    fire()
                                    val job = scope.launch { delay(380); while (true) { fire(); delay(60) } }
                                    waitForUpOrCancellation(); job.cancel()
                                } else if (waitForUpOrCancellation() != null) fire()
                            }
                        }
                    }, contentAlignment = Alignment.Center) {
                        Text(cap.label, color = if (active) Accent else Muted, fontSize = if (cap.label.length > 3) 10.sp else 12.sp, fontWeight = if (active) FontWeight.Bold else null, maxLines = 1)
                    }
                }
            }
        }
    }
}
