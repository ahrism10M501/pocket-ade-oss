package dev.pocketade

import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** Encrypted settings private to this app on this device: the pairing key, drafts, the notification list. */
interface SecretStore {
    fun get(name: String): String?
    fun put(name: String, raw: String)
    fun remove(name: String)
}

/** A file the user picked on this device to send to the PC. [size] is -1 when the device cannot tell. */
interface LocalFile {
    val name: String
    val size: Long
    fun open(): InputStream
}

/** A download kept on this device. [location] is what [Platform.open] needs: a content URI on Android, a path on a computer. */
data class SavedFile(val name: String, val location: String)

/** What the device shows outside the app window: results, questions, and the link kept while work runs. */
interface Notifier {
    /** Notifications are allowed and switched on. */
    fun allowed(): Boolean
    fun waiting(session: WorkSession, text: String)
    fun result(session: WorkSession, text: String, preview: String)
    fun clear(sessionId: String)
    /** The connection could not come back while the app was in the background. */
    fun lost()
    /** Keep the link to the PC open while [busy] conversations run or [ports] are tunneled. Empty lists let it go. */
    fun keepAwake(busy: List<WorkSession>, ports: List<Int>, inFront: Boolean)
    fun stopKeepAwake()
    /** The link is being kept open now, so a background reconnect is worth trying. */
    val keepingAwake: Boolean
}

/** Installs a newer Pocket ADE the PC offers. */
interface AppUpdater {
    /** False after sending the user to allow installs from this app. */
    fun ensureAllowed(): Boolean
    suspend fun install(rpc: SshRpc, progress: Progress)
}

/** What the shared model needs from the device it runs on. */
interface Platform {
    val appVersion: String
    val store: SecretStore
    /** Private cache for PC files fetched to view. */
    val cacheDir: File
    val notifier: Notifier
    /** App updates from the PC, or null where the app is updated another way. */
    val updater: AppUpdater?
    /** Messages the platform reports on its own, such as the installer's result. The model shows and clears them. */
    val messages: MutableStateFlow<String?>
    /** Saves a download where the user keeps downloads; [write] fills it. Removes a partial file if [write] fails. */
    suspend fun saveDownload(name: String, write: suspend (OutputStream) -> Unit): SavedFile
    /** Shows a saved file in another app. False if nothing can open it. */
    fun open(file: SavedFile): Boolean
}

/** Compare dotted versions such as 0.3.10 > 0.3.9. */
fun newerVersion(candidate: String, current: String): Boolean {
    val a = candidate.split('.').map { it.toIntOrNull() ?: return false }
    val b = current.split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}
