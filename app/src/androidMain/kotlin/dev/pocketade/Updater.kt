package dev.pocketade

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** Download privately over SSH; a resumed activity hands the checked APK to Android's installer. */
class Updater(private val context: Context) : AppUpdater {
    override fun ensureAllowed(): Boolean {
        if (context.packageManager.canRequestPackageInstalls()) return true
        context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return false
    }

    override suspend fun install(rpc: SshRpc, progress: Progress) {
        val opened = rpc.call("app.release.open")
        val token = opened.getString("token")
        var temporary: File? = null
        try {
            val size = opened.getLong("size")
            check(size > 0) { "설치할 앱 파일이 비어 있어요." }
            val label = "Pocket ADE ${opened.optString("version")}".trim()
            val part = withContext(Dispatchers.IO) {
                val directory = File(context.cacheDir, "updates")
                check(directory.isDirectory || directory.mkdirs()) { "업데이트 파일을 저장할 수 없어요." }
                File.createTempFile("pocket-", ".apk", directory)
            }
            temporary = part
            withContext(Dispatchers.IO) { FileOutputStream(part) }.use { out ->
                var offset = 0L
                progress.report(label, 0, size)
                while (offset < size) {
                    val chunk = rpc.call("files.download.read", obj("token" to token, "offset" to offset))
                    val bytes = java.util.Base64.getDecoder().decode(chunk.getString("data"))
                    check(bytes.isNotEmpty() && bytes.size <= size - offset) { "앱 파일을 끝까지 받지 못했어요. 다시 시도해 주세요." }
                    withContext(Dispatchers.IO) { out.write(bytes) }
                    offset += bytes.size
                    progress.report(label, offset, size)
                    if (chunk.getBoolean("done")) break
                }
                check(offset == size) { "앱 파일을 끝까지 받지 못했어요. 다시 시도해 주세요." }
                withContext(Dispatchers.IO) { out.fd.sync() }
            }
            @Suppress("DEPRECATION")
            val archive = withContext(Dispatchers.IO) { context.packageManager.getPackageArchiveInfo(part.path, 0) }
                ?: error("받은 앱 파일을 읽지 못했어요. 다시 업데이트해 주세요.")
            check(archive.packageName == context.packageName) { "받은 파일이 Pocket ADE 설치 파일이 아니에요." }
            @Suppress("DEPRECATION")
            val installed = context.packageManager.getPackageInfo(context.packageName, 0)
            check(archive.longVersionCode > installed.longVersionCode) { "이미 같은 버전 또는 더 새 버전이 설치돼 있어요. 앱을 다시 열어 주세요." }
            val apk = File(part.parentFile, "pocket-ade.apk")
            withContext(Dispatchers.IO) { java.nio.file.Files.move(part.toPath(), apk.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            temporary = null
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            intent.clipData = ClipData.newRawUri("Pocket ADE update", uri)
            context.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().putLong("versionCode", archive.longVersionCode).apply()
            InstallReceiver.pending.value = intent
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { temporary?.delete() }
            withContext(NonCancellable) { runCatching { rpc.call("files.download.close", obj("token" to token)) } }
        }
    }
}

/** Retain callbacks from older builds' in-flight sessions; no broadcast starts an activity. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                if (confirm != null) pending.value = confirm
                else messages.value = "Android의 설치 확인 정보를 받지 못했어요. 다시 업데이트해 주세요."
            }
            PackageInstaller.STATUS_SUCCESS -> messages.value = "업데이트를 설치했어요."
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty().replace(Regex("\\s+"), " ").take(240)
                val legacy = intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0)
                val verification = intent.getIntExtra("android.content.pm.extra.DEVELOPER_VERIFICATION_FAILURE_REASON", -1)
                messages.value = "Android가 업데이트 설치를 완료하지 못했어요 (상태 $status, 코드 $legacy${if (verification >= 0) ", 개발자 확인 $verification" else ""})." + if (detail.isNotBlank()) " $detail" else " 설치 화면의 안내를 확인해 주세요."
            }
        }
    }

    companion object {
        const val ACTION = "dev.pocketade.INSTALL_STATUS"
        val messages = MutableStateFlow<String?>(null)
        val pending = MutableStateFlow<Intent?>(null)

        fun completeIfInstalled(context: Context): Boolean {
            val preferences = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
            val expected = preferences.getLong("versionCode", 0)
            @Suppress("DEPRECATION")
            val installed = context.packageManager.getPackageInfo(context.packageName, 0)
            if (expected == 0L || installed.longVersionCode < expected) return false
            preferences.edit().remove("versionCode").apply()
            File(context.cacheDir, "updates/pocket-ade.apk").delete()
            messages.value = "업데이트를 설치했어요."
            return true
        }

        fun activityResult(context: Context, result: Int, data: Intent?) {
            if (completeIfInstalled(context)) return
            val code = data?.getIntExtra("android.intent.extra.INSTALL_RESULT", 0) ?: 0
            messages.value = if (result == Activity.RESULT_OK || code == 1) "Android가 업데이트를 적용하고 있어요. 완료되면 앱을 다시 열어 주세요."
            else "설치가 완료되지 않았어요${if (code != 0) " (Android 코드 $code)" else ""}. 시스템 설치 화면의 안내를 확인한 뒤 다시 시도해 주세요."
        }
    }
}
