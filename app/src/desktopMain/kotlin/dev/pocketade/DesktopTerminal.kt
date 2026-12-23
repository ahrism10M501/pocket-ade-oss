package dev.pocketade

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import com.jediterm.core.util.TermSize
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.settings.DefaultSettingsProvider
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * The PC shell as JediTerm sees it: output the model received, decoded as UTF-8 even when a character is split
 * between two chunks, and keys and size changes sent back through the model.
 */
private class PcTty(private val model: WorkspaceModel) : TtyConnector {
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var carry = ByteArray(0)
    private val text = StringBuilder()
    private val lock = Object()
    @Volatile private var open = true

    fun feed(bytes: ByteArray) {
        val input = ByteBuffer.wrap(carry + bytes)
        val out = CharBuffer.allocate(input.remaining() + 1)
        decoder.decode(input, out, false)
        carry = ByteArray(input.remaining()).also { input.get(it) }
        out.flip()
        synchronized(lock) { text.append(out); lock.notifyAll() }
    }

    override fun read(buf: CharArray, offset: Int, length: Int): Int = synchronized(lock) {
        while (text.isEmpty() && open) lock.wait()
        if (text.isEmpty()) return -1
        val n = minOf(length, text.length)
        text.getChars(0, n, buf, offset); text.delete(0, n)
        n
    }
    override fun write(bytes: ByteArray) = write(String(bytes, Charsets.UTF_8))
    override fun write(string: String) = model.terminalInput(string)
    override fun isConnected() = open
    override fun resize(termSize: TermSize) { model.terminalResize(termSize.columns, termSize.rows) }
    override fun waitFor(): Int { synchronized(lock) { while (open) lock.wait() }; return 0 }
    override fun ready() = synchronized(lock) { text.isNotEmpty() }
    override fun getName() = "PC"
    override fun close() = synchronized(lock) { open = false; lock.notifyAll() }
}

/** The app's colors; Ctrl+Shift+C/V (Cmd+C/V on a Mac) copy and paste, as JediTerm sets them. */
private class PocketTerminalSettings(private val size: Int) : DefaultSettingsProvider() {
    override fun getTerminalFontSize() = size + 2f
    override fun getDefaultBackground() = TerminalColor(0x10, 0x13, 0x11)
    override fun getDefaultForeground() = TerminalColor(0xEB, 0xF0, 0xE6)
    override fun getSelectionColor() = TextStyle(TerminalColor(0xEB, 0xF0, 0xE6), TerminalColor(0x37, 0x4B, 0x2E))
    override fun audibleBell() = false
}

/** One emulator per shell output stream; [show] hands it only the chunks it has not seen. */
private class TerminalSession(model: WorkspaceModel, fontSize: Int) {
    private val tty = PcTty(model)
    val widget = JediTermWidget(80, 24, PocketTerminalSettings(fontSize)).apply { setTtyConnector(tty); start() }
    private var shown = 0
    fun show(chunks: List<String>) { while (shown < chunks.size) tty.feed(Base64.getDecoder().decode(chunks[shown++])) }
    fun close() { tty.close(); widget.close() }
}

@Composable actual fun TerminalViewport(s: TerminalState, model: WorkspaceModel, fontSize: Int, modifier: Modifier) {
    // A new epoch means the PC replaced the output (another shell, or a reset): start a fresh emulator and replay it.
    val session = remember(s.id, s.epoch, fontSize) { TerminalSession(model, fontSize) }
    DisposableEffect(session) { onDispose { session.close() } }
    SideEffect { session.show(s.chunks) }
    key(session) { SwingPanel(background = Ink, factory = { session.widget }, modifier = modifier) }
}
