package dev.pocketade

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.loadSvgPainter
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.pocketade.res.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Image as SkiaImage
import java.io.File

/* Viewing PC files on a computer: photos in the window, PDFs and videos in the computer's own apps. */

/** Decodes a photo; anything larger than [max] pixels on a side is scaled down to it. */
private fun decodeImage(file: File, max: Int): ImageBitmap {
    val image = SkiaImage.makeFromEncoded(file.readBytes())
    val scale = max.toFloat() / maxOf(image.width, image.height)
    if (scale >= 1f) return image.toComposeImageBitmap()
    val bitmap = Bitmap().apply { allocN32Pixels((image.width * scale).toInt().coerceAtLeast(1), (image.height * scale).toInt().coerceAtLeast(1)) }
    Canvas(bitmap).drawImageRect(image, Rect.makeWH(bitmap.width.toFloat(), bitmap.height.toFloat()))
    return SkiaImage.makeFromBitmap(bitmap).toComposeImageBitmap()
}

@Composable actual fun FileViewer(s: UiState, view: FileView, model: WorkspaceModel, openNotice: (Notice) -> Unit) {
    LaunchedEffect(Unit) {
        model.outside.collect { if (!openFile(it)) model.showError("이 파일을 열 수 있는 앱이 없어요. 내려받아서 열어 보세요.") }
    }
    Dialog(onDismissRequest = model::closeViewer, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Ink, contentColor = Paper) { Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = model::closeViewer) { Icon(Icons.Outlined.ArrowBack, "닫기 (Esc)", Modifier.size(21.dp)) }
                Text(view.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                GlyphButton(Res.drawable.ic_folder, "코드에서 파일 위치 보기") { model.openFileLink(view.path, revealOnly = true) }
                GlyphButton(Res.drawable.ic_open, "기본 앱으로 열기", enabled = !view.fetching) { model.openOutside() }
                GlyphButton(Res.drawable.ic_download, "이 컴퓨터에 내려받기", enabled = s.transfer == null) { model.download(view.path) }
            }
            HorizontalDivider(color = Line)
            s.error?.let { ErrorBanner(it, model) }
            StatusStrip(s, model, openNotice)
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val file = view.file
                when {
                    view.kind == ViewKind.Other || view.error != null -> Unavailable(view, model)
                    file == null -> Fetching(view)
                    view.kind == ViewKind.Image -> ZoomableImage(file)
                    else -> OpensOutside(view, model)
                }
            }
        } }
    }
}

/** PDFs and videos: the computer's viewer and player do this better than a window inside the app. */
@Composable private fun OpensOutside(view: FileView, model: WorkspaceModel) {
    LaunchedEffect(view.path) { model.openOutside() }
    Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Glyph(Res.drawable.ic_open, modifier = Modifier.size(34.dp), tint = Muted)
        Text(if (view.kind == ViewKind.Pdf) "PDF를 컴퓨터의 기본 앱에서 열었어요" else "영상을 컴퓨터의 기본 플레이어에서 열었어요", fontSize = 15.sp)
        OutlinedButton(onClick = model::openOutside, modifier = Modifier.padding(top = 6.dp)) { Text("다시 열기") }
    }
}

/** Fits the window; the mouse wheel zooms, dragging pans, a double click goes back to fit. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable private fun ZoomableImage(file: File) {
    val image by produceState<Result<ImageBitmap>?>(null, file) {
        value = runCatching { withContext(Dispatchers.IO) { decodeImage(file, 4096) } }
    }
    var zoom by remember(file) { mutableFloatStateOf(1f) }
    var offset by remember(file) { mutableStateOf(Offset.Zero) }
    val bitmap = image?.getOrNull()
    when {
        image == null -> Spinner(Modifier.size(22.dp))
        bitmap == null -> ViewerMessage("이 이미지는 앱에서 열 수 없어요. 오른쪽 위 ‘기본 앱으로 열기’를 눌러 보세요.")
        else -> Box(Modifier.fillMaxSize().clipToBounds()
            .onPointerEvent(PointerEventType.Scroll) { e ->
                val dy = e.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                zoom = (zoom * if (dy < 0) 1.15f else 1 / 1.15f).coerceIn(1f, 8f)
                if (zoom == 1f) offset = Offset.Zero
            }
            .pointerInput(file) { detectDragGestures { change, drag -> change.consume(); if (zoom > 1f) offset += drag } }
            .pointerInput(file) { detectTapGestures(onDoubleTap = { zoom = if (zoom > 1.05f) 1f else 2f; offset = Offset.Zero }) }) {
            Image(bitmap, null, Modifier.fillMaxSize().padding(12.dp).graphicsLayer {
                scaleX = zoom; scaleY = zoom; translationX = offset.x; translationY = offset.y
            }, contentScale = ContentScale.Fit)
        }
    }
}

@Composable actual fun PcImage(path: String, alt: String, thumbnail: Dp?) {
    val files = LocalPcFiles.current ?: return
    val image by produceState<Result<ImageBitmap>?>(null, path) {
        value = try {
            val file = files.fetch(path)
            Result.success(withContext(Dispatchers.IO) { decodeImage(file, if (thumbnail != null) 512 else 2048) })
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    }
    val shape = RoundedCornerShape(6.dp)
    val bitmap = image?.getOrNull()
    when {
        thumbnail != null -> Box(Modifier.size(thumbnail).clip(shape).background(Panel).clickable { files.open(path) }, contentAlignment = Alignment.Center) {
            when {
                bitmap != null -> Image(bitmap, alt, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                image == null -> Spinner(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                else -> Glyph(Res.drawable.ic_file, alt, Modifier.size(18.dp), tint = Muted)
            }
        }
        // Image pixels as dp, as a browser lays them out; never wider than the text column.
        bitmap != null -> Image(bitmap, alt, Modifier.widthIn(max = bitmap.width.dp).fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)
            .clip(shape).background(Color(0xFFE6E6E6)).clickable { files.open(path) }, contentScale = ContentScale.Fit)
        image == null -> Box(Modifier.fillMaxWidth().height(96.dp).background(Panel, shape), contentAlignment = Alignment.Center) { Spinner(Modifier.size(16.dp), strokeWidth = 1.5.dp) }
        else -> Text("🖼 ${alt.ifBlank { path.substringAfterLast('/') }} · 불러오지 못했어요", color = Muted, fontSize = 12.sp)
    }
}

/** Drawn by Skia's SVG renderer: no scripts, no network. */
@Composable actual fun SvgPreview(svg: String, modifier: Modifier) {
    val density = LocalDensity.current
    val painter: Result<Painter> = remember(svg, density) { runCatching { loadSvgPainter(svg.byteInputStream(), density) } }
    Box(modifier.background(Ink), contentAlignment = Alignment.Center) {
        painter.getOrNull()?.let { Image(it, null, Modifier.fillMaxSize().padding(16.dp).background(Color(0xFFF2F2F2)), contentScale = ContentScale.Fit) }
            ?: ViewerMessage("이 SVG는 그릴 수 없어요. ‘편집’으로 원문을 보세요.")
    }
}
