package dev.pocketade

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Under cacheDir; also shared through the FileProvider so another app can open a viewed file. */
const val VIEW_CACHE = "view"
private const val VIEW_CACHE_MAX = 512L shl 20

fun interface Progress { fun report(name: String, done: Long, total: Long) }

/** Chunked PC <-> phone file copies over the existing SSH RPC channel. */
class TransferClient(private val rpc: SshRpc, private val platform: Platform) {
    private val cacheDir get() = platform.cacheDir

    suspend fun download(path: String, progress: Progress): SavedFile {
        progress.report(path.substringAfterLast('/'), 0, 0)
        val opened = rpc.call("files.download.open", obj("path" to path))
        val token = opened.getString("token"); val name = opened.getString("name"); val size = opened.getLong("size")
        try {
            return platform.saveDownload(name) { copy(token, it, name, size, progress) }
        } finally {
            withContext(NonCancellable) { runCatching { rpc.call("files.download.close", obj("token" to token)) } }
        }
    }

    /** Upload one picked document into a PC folder. Returns the name the PC chose (never overwrites). */
    suspend fun upload(directory: String, file: LocalFile, progress: Progress): String {
        var name = withContext(Dispatchers.IO) { file.name }
        var size = withContext(Dispatchers.IO) { file.size }
        var spooled: File? = null
        if (size < 0) { // Some providers cannot report a size; spool locally first.
            spooled = withContext(Dispatchers.IO) {
                File.createTempFile("upload", null, cacheDir).also { f -> file.open().use { input -> f.outputStream().use { input.copyTo(it) } } }
            }
            size = spooled.length()
        }
        progress.report(name, 0, size)
        val begin = rpc.call("files.upload.begin", obj("directory" to directory, "name" to name, "size" to size))
        val token = begin.getString("token")
        var finished = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(minOf(begin.optInt("chunk", 512 * 1024), 512 * 1024))
            val stream = withContext(Dispatchers.IO) { spooled?.inputStream() ?: file.open() }
            stream.use { input ->
                var offset = 0L
                while (true) {
                    val n = withContext(Dispatchers.IO) { input.readFully(buffer) }
                    if (n <= 0) break
                    digest.update(buffer, 0, n)
                    rpc.call("files.upload.write", obj("token" to token, "offset" to offset, "data" to Base64.getEncoder().encodeToString(buffer.copyOf(n))))
                    offset += n; progress.report(name, offset, size)
                }
            }
            val done = rpc.call("files.upload.finish", obj("token" to token, "sha256" to digest.digest().joinToString("") { "%02x".format(it) }))
            finished = true
            name = done.getString("name")
            return name
        } finally {
            if (!finished) withContext(NonCancellable) { runCatching { rpc.call("files.upload.cancel", obj("token" to token)) } }
            spooled?.delete()
        }
    }

    private val fetching = ConcurrentHashMap<String, Mutex>()

    /** Copy a PC file into the app cache for viewing. The copy is reused until the file changes on the PC. */
    suspend fun fetch(path: String, limit: Long, progress: Progress? = null): File = fetching.getOrPut(path) { Mutex() }.withLock {
        val opened = rpc.call("files.download.open", obj("path" to path))
        val token = opened.getString("token")
        try {
            val name = opened.getString("name"); val size = opened.getLong("size")
            if (opened.optBoolean("archive")) error("폴더는 앱에서 볼 수 없어요.")
            if (size > limit) error("${limit shr 20} MB보다 큰 파일은 앱에서 열지 않아요. 내려받아서 보세요.")
            // Older PC services send no mtime: always copy again rather than show a stale file.
            val mtime = if (opened.has("mtime")) opened.getLong("mtime") else -1L
            val key = MessageDigest.getInstance("SHA-256").digest("$path\n$size\n$mtime".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
            val folder = File(cacheDir, "$VIEW_CACHE/$key")
            val file = File(folder, name)
            if (mtime >= 0 && file.isFile && file.length() == size) { folder.setLastModified(System.currentTimeMillis()); return@withLock file }
            progress?.report(name, 0, size)
            withContext(Dispatchers.IO) { folder.deleteRecursively(); folder.mkdirs() }
            val part = File(folder, ".part")
            withContext(Dispatchers.IO) { part.outputStream() }.use { copy(token, it, name, size, progress) }
            withContext(Dispatchers.IO) {
                if (!part.renameTo(file)) error("휴대폰 저장 공간에 파일을 둘 수 없어요.")
                prune(keep = folder)
            }
            file
        } finally {
            withContext(NonCancellable) { runCatching { rpc.call("files.download.close", obj("token" to token)) } }
        }
    }

    /** Writes an open download into [out], chunk by chunk. */
    private suspend fun copy(token: String, out: OutputStream, name: String, size: Long, progress: Progress?) {
        var offset = 0L
        while (true) {
            val chunk = rpc.call("files.download.read", obj("token" to token, "offset" to offset))
            val bytes = Base64.getDecoder().decode(chunk.getString("data"))
            withContext(Dispatchers.IO) { out.write(bytes) }
            offset += bytes.size; progress?.report(name, offset, size)
            if (chunk.getBoolean("done") || bytes.isEmpty()) break
        }
    }

    /** Keep the viewing cache near [VIEW_CACHE_MAX], dropping the least recently viewed files first.
     *  Files from the last few minutes stay: another app may not have opened its copy yet. */
    private fun prune(keep: File) {
        var total = keep.walk().sumOf { it.length() }
        val recent = System.currentTimeMillis() - 10 * 60_000
        val others = File(cacheDir, VIEW_CACHE).listFiles().orEmpty().filter { it != keep }.sortedByDescending { it.lastModified() }
        for (folder in others) {
            total += folder.walk().sumOf { it.length() }
            if (total > VIEW_CACHE_MAX && folder.lastModified() < recent) folder.deleteRecursively()
        }
    }
}

fun InputStream.readFully(buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) { val n = read(buffer, total, buffer.size - total); if (n < 0) break; total += n }
    return total
}
