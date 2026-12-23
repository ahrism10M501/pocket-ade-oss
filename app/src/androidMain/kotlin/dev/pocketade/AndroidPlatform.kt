package dev.pocketade

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The phone: Android Keystore, notifications with the foreground service, MediaStore downloads, the APK installer. */
class AndroidPlatform(private val app: Application) : Platform {
    override val appVersion: String = BuildConfig.VERSION_NAME
    override val store = Vault(app)
    override val cacheDir: File get() = app.cacheDir
    override val notifier = AndroidNotifier(app)
    override val updater = Updater(app)
    override val messages: MutableStateFlow<String?> = InstallReceiver.messages

    override suspend fun saveDownload(name: String, write: suspend (OutputStream) -> Unit): SavedFile {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) error("다운로드는 Android 10 이상에서 지원합니다.")
        val resolver = app.contentResolver
        var uri: Uri? = null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(name))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Pocket ADE")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val target = withContext(Dispatchers.IO) { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) } ?: error("다운로드 폴더에 저장할 수 없습니다.")
            uri = target
            withContext(Dispatchers.IO) { resolver.openOutputStream(target) }?.use { write(it) } ?: error("다운로드 폴더에 저장할 수 없습니다.")
            withContext(Dispatchers.IO) { resolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) }
            // MediaStore may rename duplicates, e.g. "a (1).txt".
            val shown = withContext(Dispatchers.IO) { displayName(app, target) } ?: name
            return SavedFile(shown, target.toString())
        } catch (e: Throwable) {
            uri?.let { withContext(NonCancellable + Dispatchers.IO) { runCatching { resolver.delete(it, null, null) } } }
            throw e
        }
    }

    override fun open(file: SavedFile): Boolean = runCatching {
        val uri = Uri.parse(file.location)
        app.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, app.contentResolver.getType(uri) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }.isSuccess
}

/** A document picked through Android's file picker. */
class UriFile(private val context: Context, private val uri: Uri) : LocalFile {
    override val name: String get() = displayName(context, uri) ?: "upload"
    override val size: Long get() = context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
    } ?: -1L
    override fun open(): InputStream = context.contentResolver.openInputStream(uri) ?: error("파일을 열 수 없습니다.")
}

private fun displayName(context: Context, uri: Uri): String? = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
}


/** Notifications and the foreground service that keeps the SSH link while the phone sleeps. */
class AndroidNotifier(private val app: Application) : Notifier {
    init { Alerts.channels(app) }
    override fun allowed() = Alerts.allowed(app)
    override fun waiting(session: WorkSession, text: String) = Alerts.waiting(app, session, text)
    override fun result(session: WorkSession, text: String, preview: String) = Alerts.result(app, session, text, preview)
    override fun clear(sessionId: String) = Alerts.clear(app, sessionId)
    override fun lost() = Alerts.lost(app)
    override fun keepAwake(busy: List<WorkSession>, ports: List<Int>, inFront: Boolean) {
        if (busy.isEmpty() && ports.isEmpty() || !Alerts.allowed(app)) WorkService.stop(app)
        else WorkService.show(app, Alerts.ongoing(app, busy, ports), inFront)
    }
    override fun stopKeepAwake() = WorkService.stop(app)
    override val keepingAwake get() = WorkService.running
}

/** Device-bound AES-GCM; Android backup is disabled. No secrets go into logs or saved UI state. */
class Vault(context: Context) : SecretStore {
    private val prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE)
    private val alias = "pocket-ade-v1"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    @Synchronized override fun put(name: String, raw: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val bytes = cipher.doFinal(raw.toByteArray(Charsets.UTF_8))
        prefs.edit().putString(name, Base64.encodeToString(cipher.iv + bytes, Base64.NO_WRAP)).apply()
    }
    @Synchronized override fun get(name: String): String? {
        val raw = prefs.getString(name, null) ?: return null
        return runCatching {
            val bytes = Base64.decode(raw, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            }
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        }.getOrNull()
    }
    override fun remove(name: String) { prefs.edit().remove(name).apply() }
}

