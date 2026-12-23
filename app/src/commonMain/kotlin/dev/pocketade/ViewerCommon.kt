package dev.pocketade

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketade.res.*
import java.io.File

/* Viewing PC files: photos, videos and PDFs full screen; Markdown and SVG as a preview of the editor. */

/** How a media file opens in the full-screen viewer. [limit] is the largest file copied for it. */
enum class ViewKind(val limit: Long) { Image(64L shl 20), Video(1024L shl 20), Pdf(256L shl 20), Other(1024L shl 20) }

private val IMAGES = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "ico")
private val VIDEOS = setOf("mp4", "m4v", "webm", "mkv", "mov", "3gp")
internal fun extension(path: String) = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()

/** The viewer for [path], or null for text, which opens in the code editor. */
fun viewKind(path: String): ViewKind? = when (extension(path)) {
    in IMAGES -> ViewKind.Image; in VIDEOS -> ViewKind.Video; "pdf" -> ViewKind.Pdf
    "ppt", "pptx", "doc", "docx", "xls", "xlsx", "odt", "ods", "odp", "apk", "aab", "zip", "7z", "gz", "tar", "rar" -> ViewKind.Other
    else -> null
}
/** Text files that the Code tab shows rendered first. */
fun previewable(path: String) = extension(path) in setOf("md", "markdown", "svg")
fun isSvg(path: String) = extension(path) == "svg"

/** The full-screen viewer. [file] is the phone copy once fetched; [error] says why it cannot be shown. */
data class FileView(val path: String, val kind: ViewKind, val file: File? = null, val error: String? = null,
                    val fetching: Boolean = false, val done: Long = 0, val total: Long = 0) {
    val name get() = path.substringAfterLast('/')
}

/** PC files for inline previews: [base] resolves relative paths, [fetch] copies a file, [open] shows it full screen. */
class PcFiles(val base: String, val fetch: suspend (String) -> File, val open: (String) -> Unit)
val LocalPcFiles = staticCompositionLocalOf<PcFiles?> { null }

/** An image reference in Markdown as a PC path, or null when it points elsewhere (web, data URI). */
fun resolvePcPath(base: String, src: String): String? {
    val target = appLink(src.trim().removePrefix("<").removeSuffix(">")) as? AppLink.PcFile ?: return null
    return if (target.path.startsWith('/') || target.path.startsWith("~/")) target.path else "$base/${target.path}"
}


// --- Shared viewer states --------------------------------------------------------------

internal fun sizeText(bytes: Long) = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    else -> "${(bytes + 1023) / 1024} KB"
}

@Composable internal fun Fetching(view: FileView) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Spinner(Modifier.size(22.dp))
        Text(if (view.total > 0) "PC에서 가져오는 중 · ${sizeText(view.done)} / ${sizeText(view.total)}" else "PC에서 가져오는 중…",
            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 14.dp))
        if (view.total > 0) LinearProgressIndicator(progress = { (view.done.toFloat() / view.total).coerceIn(0f, 1f) },
            Modifier.padding(top = 10.dp).width(200.dp).height(2.dp), color = Accent, trackColor = Line)
    }
}

@Composable internal fun Unavailable(view: FileView, model: WorkspaceModel) {
    Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Glyph(Res.drawable.ic_file, modifier = Modifier.size(34.dp), tint = Muted)
        Text(if (view.kind == ViewKind.Other) "앱 안에서는 볼 수 없는 파일이에요" else "파일을 가져오지 못했어요", fontSize = 15.sp)
        view.error?.let { Text(it, color = Muted, fontSize = 12.sp, textAlign = TextAlign.Center) }
        if (view.fetching) Fetching(view)
        else if (view.kind == ViewKind.Other) Button(onClick = model::openOutside, modifier = Modifier.padding(top = 6.dp)) { Text("다른 앱으로 열기") }
        else OutlinedButton(onClick = model::retryView, modifier = Modifier.padding(top = 6.dp)) { Text("다시 시도") }
    }
}

/** Center text over a viewer that could not show its file. */
@Composable internal fun ViewerMessage(text: String) {
    Text(text, color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(28.dp))
}
