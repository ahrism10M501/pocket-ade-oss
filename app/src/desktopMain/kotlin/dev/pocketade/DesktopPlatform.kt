package dev.pocketade

import androidx.compose.ui.window.Notification
import androidx.compose.ui.window.TrayState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.awt.Desktop
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

private val OS = System.getProperty("os.name").orEmpty().lowercase()
private val WINDOWS = OS.startsWith("windows")
private val MAC = OS.startsWith("mac")
private val HOME = File(System.getProperty("user.home"))

/** Where each OS keeps an app's settings and cache. */
private fun configDir(): File = when {
    WINDOWS -> File(System.getenv("APPDATA") ?: "$HOME/AppData/Roaming", "Pocket ADE")
    MAC -> File(HOME, "Library/Application Support/Pocket ADE")
    else -> File(System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() } ?: "$HOME/.config", "pocket-ade")
}
private fun cacheDir(): File = when {
    WINDOWS -> File(System.getenv("LOCALAPPDATA") ?: "$HOME/AppData/Local", "Pocket ADE/Cache")
    MAC -> File(HOME, "Library/Caches/Pocket ADE")
    else -> File(System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() } ?: "$HOME/.cache", "pocket-ade")
}
/** The user's Downloads folder, as the Linux desktop names it when it can tell. */
private fun downloadsDir(): File {
    if (!WINDOWS && !MAC) runCatching {
        val named = ProcessBuilder("xdg-user-dir", "DOWNLOAD").redirectErrorStream(true).start().inputStream.bufferedReader().readText().trim()
        if (named.isNotEmpty() && named != HOME.path && File(named).isDirectory) return File(named)
    }
    return File(HOME, "Downloads")
}

/** Readable and writable by this user only, like an SSH key. Windows keeps the profile folder private already. */
private fun ownerOnly(file: File, directory: Boolean) {
    if (WINDOWS) return
    runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(if (directory) "rwx------" else "rw-------")) }
}

/** A computer: settings in the user's config folder, tray or desktop notifications, downloads in the Downloads folder. */
class DesktopPlatform : Platform {
    override val appVersion = DesktopBuild.VERSION
    override val store = FileStore(File(configDir(), "settings.json"))
    override val cacheDir: File = cacheDir().apply { mkdirs() }
    override val notifier = DesktopNotifier()
    /** The computer app is updated by installing a new package, not from the PC service. */
    override val updater: AppUpdater? = null
    override val messages = MutableStateFlow<String?>(null)

    override suspend fun saveDownload(name: String, write: suspend (OutputStream) -> Unit): SavedFile = withContext(Dispatchers.IO) {
        val folder = File(downloadsDir(), "Pocket ADE").apply { mkdirs() }
        val target = unique(folder, name)
        val part = File(folder, ".${target.name}.part")
        try {
            part.outputStream().use { write(it) }
            Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            SavedFile(target.name, target.path)
        } catch (e: Throwable) { part.delete(); throw e }
    }

    override fun open(file: SavedFile) = openFile(File(file.location))
}

/** "a.txt", then "a (1).txt", as file managers name copies. */
private fun unique(folder: File, name: String): File {
    val first = File(folder, name)
    if (!first.exists()) return first
    val stem = name.substringBeforeLast('.', name); val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
    return (1..9999).asSequence().map { File(folder, "$stem ($it)$ext") }.first { !it.exists() }
}

/** Shows a file in the app the OS uses for it. */
fun openFile(file: File): Boolean {
    if (!file.exists()) return false
    if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
        // Desktop.open can block while the OS starts the other app.
        Thread { runCatching { Desktop.getDesktop().open(file) }.onFailure { xdgOpen(file.path) } }.apply { isDaemon = true }.start()
        return true
    }
    return xdgOpen(file.path)
}
fun xdgOpen(target: String): Boolean = !WINDOWS && !MAC && runCatching { ProcessBuilder("xdg-open", target).start() }.isSuccess

/** Settings as one JSON file in the config folder, owner-only, replaced atomically on every change. */
class FileStore(private val file: File) : SecretStore {
    private val values = HashMap<String, String>()
    init {
        file.parentFile.mkdirs(); ownerOnly(file.parentFile, directory = true)
        runCatching { JSONObject(file.readText()).let { j -> j.keys().forEach { values[it] = j.getString(it) } } }
    }
    @Synchronized override fun get(name: String) = values[name]
    @Synchronized override fun put(name: String, raw: String) { if (values.put(name, raw) != raw) save() }
    @Synchronized override fun remove(name: String) { if (values.remove(name) != null) save() }
    private fun save() {
        val part = File(file.parentFile, ".${file.name}.part")
        part.delete(); part.createNewFile(); ownerOnly(part, directory = false)
        part.writeText(JSONObject(values as Map<*, *>).toString())
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

/** A file chosen in the OS file dialog. */
class DiskFile(private val file: File) : LocalFile {
    override val name: String get() = file.name
    override val size: Long get() = file.length()
    override fun open(): InputStream = file.inputStream()
}

/**
 * Results and questions as desktop notifications: `notify-send` on Linux desktops, the tray elsewhere.
 * A computer keeps the app running, so the link needs no service to stay open.
 */
class DesktopNotifier : Notifier {
    /** Set by the window once its tray icon exists. */
    @Volatile var tray: TrayState? = null
    private val notifySend = !WINDOWS && !MAC && System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, "notify-send").canExecute() }

    override fun allowed() = true
    override fun waiting(session: WorkSession, text: String) = show(session.title.ifBlank { "새 대화" }, text)
    override fun result(session: WorkSession, text: String, preview: String) =
        show(session.title.ifBlank { "새 대화" }, if (preview.isBlank()) text else "$text\n$preview")
    override fun clear(sessionId: String) {}
    override fun lost() = show("PC와 연결이 끊겼어요", "다시 연결하지 못했어요. 창을 열면 다시 연결해요.")
    override fun keepAwake(busy: List<WorkSession>, ports: List<Int>, inFront: Boolean) {}
    override fun stopKeepAwake() {}
    override val keepingAwake = true

    private fun show(title: String, body: String) {
        val text = body.take(300)
        if (notifySend && runCatching { ProcessBuilder("notify-send", "-a", "Pocket ADE", title, text).start() }.isSuccess) return
        tray?.sendNotification(Notification(title, text, Notification.Type.Info))
    }
}
