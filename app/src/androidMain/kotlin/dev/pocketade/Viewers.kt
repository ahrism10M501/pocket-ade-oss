package dev.pocketade

import dev.pocketade.res.*

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Base64
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ImageView
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/** Hand a viewed copy to another app. False when no app takes it. */
fun openWith(context: Context, file: File): Boolean = try {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
    val type = mimeOf(file.name).takeUnless { it == "application/octet-stream" } ?: "*/*"
    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    true
} catch (_: ActivityNotFoundException) { false }


// --- Full-screen viewer --------------------------------------------------------------

@Composable actual fun FileViewer(s: UiState, view: FileView, model: WorkspaceModel, openNotice: (Notice) -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(Unit) {
        model.outside.collect { if (!openWith(context, it)) model.showError("이 파일을 열 수 있는 앱이 없어요. 휴대폰에 내려받아 파일 앱에서 열어 보세요.") }
    }
    Dialog(onDismissRequest = model::closeViewer, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = Ink, contentColor = Paper) { Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = model::closeViewer) { Icon(Icons.Outlined.ArrowBack, "닫기", Modifier.size(21.dp)) }
                Text(view.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                GlyphButton(Res.drawable.ic_folder, "코드에서 파일 위치 보기") { model.openFileLink(view.path, revealOnly = true) }
                GlyphButton(Res.drawable.ic_open, "다른 앱으로 열기", enabled = !view.fetching) { model.openOutside() }
                GlyphButton(Res.drawable.ic_download, "휴대폰에 내려받기", enabled = s.transfer == null) { model.download(view.path) }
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
                    view.kind == ViewKind.Video -> VideoPlayer(file)
                    view.kind == ViewKind.Pdf -> PdfPages(file)
                }
            }
        } }
    }
}




// --- Images ------------------------------------------------------------------------

/** Light checks behind images, so transparent diagrams with dark lines stay readable. */
private fun checkerTile(density: Float): Bitmap {
    val cell = (8 * density).roundToInt().coerceAtLeast(4)
    return Bitmap.createBitmap(cell * 2, cell * 2, Bitmap.Config.ARGB_8888).apply {
        eraseColor(0xFFF2F2F2.toInt())
        val canvas = Canvas(this); val paint = Paint().apply { color = 0xFFD9D9D9.toInt() }
        canvas.drawRect(0f, 0f, cell.toFloat(), cell.toFloat(), paint)
        canvas.drawRect(cell.toFloat(), cell.toFloat(), 2f * cell, 2f * cell, paint)
    }
}
@Composable private fun checkerBrush(): ShaderBrush {
    val density = LocalDensity.current.density
    return remember(density) { ShaderBrush(ImageShader(checkerTile(density).asImageBitmap(), TileMode.Repeated, TileMode.Repeated)) }
}

/** Decodes at most [max] pixels on the long side. A Drawable decode keeps animated GIF/WebP animated. */
private fun fit(max: Int) = ImageDecoder.OnHeaderDecodedListener { decoder, info, _ ->
    val long = maxOf(info.size.width, info.size.height)
    if (long > max) decoder.setTargetSize((info.size.width * max / long).coerceAtLeast(1), (info.size.height * max / long).coerceAtLeast(1))
}

/** An ImageView that paints the checks only under the picture itself. */
private class PictureView(context: Context) : ImageView(context) {
    private val checks = Paint().apply { shader = BitmapShader(checkerTile(resources.displayMetrics.density), Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
    private val area = RectF()
    init { scaleType = ScaleType.FIT_CENTER }
    override fun onDraw(canvas: Canvas) {
        drawable?.let { d ->
            area.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
            imageMatrix.mapRect(area); area.offset(paddingLeft.toFloat(), paddingTop.toFloat())
            canvas.drawRect(area, checks)
        }
        super.onDraw(canvas)
    }
}

@Composable private fun ZoomableImage(file: File) {
    val picture by produceState<Result<Drawable>?>(null, file) {
        value = try { Result.success(withContext(Dispatchers.IO) { ImageDecoder.decodeDrawable(ImageDecoder.createSource(file), fit(4096)) }) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    }
    val drawable = picture?.getOrNull()
    if (picture == null) { Spinner(Modifier.size(22.dp)); return }
    if (drawable == null) { ViewerMessage("이 이미지는 앱에서 열 수 없어요. 오른쪽 위 ‘다른 앱으로 열기’를 눌러 보세요."); return }
    var scale by remember(file) { mutableFloatStateOf(1f) }
    var shift by remember(file) { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val half = Offset(constraints.maxWidth / 2f, constraints.maxHeight / 2f)
        fun clamp(o: Offset, s: Float) = Offset(o.x.coerceIn(-half.x * (s - 1), half.x * (s - 1)), o.y.coerceIn(-half.y * (s - 1), half.y * (s - 1)))
        Box(Modifier.fillMaxSize()
            .pointerInput(file) {
                detectTapGestures(onDoubleTap = { at ->
                    if (scale > 1.01f) { scale = 1f; shift = Offset.Zero } else { scale = 2.5f; shift = clamp((half - at) * 1.5f, 2.5f) }
                })
            }
            .pointerInput(file) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val next = (scale * zoom).coerceIn(1f, 8f)
                    // Keep the point under the fingers in place while zooming.
                    val focus = centroid - half
                    shift = clamp(focus - (focus - shift) * (next / scale) + pan, next)
                    scale = next
                }
            }
            .graphicsLayer { scaleX = scale; scaleY = scale; translationX = shift.x; translationY = shift.y }) {
            AndroidView(factory = { PictureView(it) }, update = { view ->
                if (view.drawable !== drawable) { view.setImageDrawable(drawable); (drawable as? Animatable)?.start() }
            }, modifier = Modifier.fillMaxSize())
        }
    }
}

/** A PC image inline (Markdown, attachments). [thumbnail] crops to a square of that size. */
@Composable actual fun PcImage(path: String, alt: String, thumbnail: Dp?) {
    val files = LocalPcFiles.current ?: return
    val image by produceState<Result<ImageBitmap>?>(null, path) {
        value = try {
            val file = files.fetch(path)
            Result.success(withContext(Dispatchers.IO) { ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), fit(if (thumbnail != null) 512 else 2048)).asImageBitmap() })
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
        bitmap != null -> {
            // Image pixels as dp, as a browser lays them out; never wider than the text column.
            Image(bitmap, alt, Modifier.widthIn(max = bitmap.width.dp).fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)
                .clip(shape).background(checkerBrush()).clickable { files.open(path) }, contentScale = ContentScale.Fit)
        }
        image == null -> Box(Modifier.fillMaxWidth().height(96.dp).background(Panel, shape), contentAlignment = Alignment.Center) { Spinner(Modifier.size(16.dp), strokeWidth = 1.5.dp) }
        else -> Text("🖼 ${alt.ifBlank { path.substringAfterLast('/') }} · 불러오지 못했어요", color = Muted, fontSize = 12.sp)
    }
}

/** SVG drawn by the WebView engine, with scripts and network loads off. */
@Composable actual fun SvgPreview(svg: String, modifier: Modifier) {
    val html = remember(svg) {
        "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1,maximum-scale=10'>" +
            "<style>html,body{height:100%;margin:0}body{display:flex;align-items:center;justify-content:center;background:#101311}" +
            "img{max-width:100%;max-height:100%;background:repeating-conic-gradient(#f2f2f2 0 25%,#d9d9d9 0 50%) 0 0/16px 16px}</style>" +
            "<img src='data:image/svg+xml;base64,${Base64.encodeToString(svg.toByteArray(), Base64.NO_WRAP)}'>"
    }
    AndroidView(factory = { context -> WebView(context).apply {
        // WRAP_CONTENT (AndroidView's default) gives the page a zero-height viewport.
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        settings.javaScriptEnabled = false; settings.allowFileAccess = false; settings.blockNetworkLoads = true
        settings.builtInZoomControls = true; settings.displayZoomControls = false
        setBackgroundColor(Ink.toArgb())
    } }, update = { web -> if (web.tag != html) { web.tag = html; web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) } },
        onRelease = { it.destroy() }, modifier = modifier)
}

// --- Video ---------------------------------------------------------------------------

private fun clock(ms: Int): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

@Composable private fun VideoPlayer(file: File) {
    var position by rememberSaveable(file.path) { mutableIntStateOf(0) }
    var duration by remember(file) { mutableIntStateOf(0) }
    var playing by remember(file) { mutableStateOf(false) }
    var failed by remember(file) { mutableStateOf(false) }
    var video by remember(file) { mutableStateOf<VideoView?>(null) }
    LaunchedEffect(video, playing) { val v = video ?: return@LaunchedEffect; while (playing) { position = v.currentPosition; delay(200) } }
    if (failed) { ViewerMessage("이 영상은 앱에서 재생할 수 없어요. 오른쪽 위 ‘다른 앱으로 열기’를 눌러 보세요."); return }
    val toggle = {
        video?.let { v ->
            if (v.isPlaying) { v.pause(); playing = false }
            else { if (duration > 0 && position >= duration - 300) v.seekTo(0); v.start(); playing = true }
        }
        Unit
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black).pointerInput(file) { detectTapGestures { toggle() } }, contentAlignment = Alignment.Center) {
            AndroidView(factory = { context -> VideoView(context).apply {
                keepScreenOn = true
                setOnPreparedListener { player -> duration = player.duration; seekTo(position); start(); playing = true }
                setOnCompletionListener { playing = false; position = duration }
                setOnErrorListener { _, _, _ -> failed = true; true }
                setVideoPath(file.path)
                video = this
            } }, onRelease = { it.stopPlayback(); video = null })
            if (!playing && duration > 0) Icon(Icons.Outlined.PlayArrow, null, Modifier.size(56.dp).background(Color(0x99000000), RoundedCornerShape(50)).padding(10.dp), tint = Paper)
            if (duration == 0) Spinner(Modifier.size(22.dp))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = toggle, enabled = duration > 0) {
                if (playing) Glyph(Res.drawable.ic_pause, "일시 정지", Modifier.size(20.dp)) else Icon(Icons.Outlined.PlayArrow, "재생", Modifier.size(22.dp))
            }
            Text(clock(position), color = Muted, fontSize = 11.sp)
            Slider(value = position.coerceIn(0, duration).toFloat(), onValueChange = { position = it.roundToInt(); video?.seekTo(position) },
                valueRange = 0f..duration.coerceAtLeast(1).toFloat(), enabled = duration > 0,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Line),
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
            Text(clock(duration), color = Muted, fontSize = 11.sp, modifier = Modifier.padding(end = 12.dp))
        }
    }
}

// --- PDF -----------------------------------------------------------------------------

/** One open PDF. PdfRenderer allows one page at a time, so every use takes [lock]. */
private class PdfDocument(file: File) : Closeable {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try { PdfRenderer(fd) } catch (e: Exception) { fd.close(); throw e }
    private val lock = Mutex()
    private var closed = false
    /** Page sizes in PDF points, for laying pages out before they are drawn. */
    val pages: List<Pair<Int, Int>> = (0 until renderer.pageCount).map { i -> renderer.openPage(i).use { it.width to it.height } }

    suspend fun render(index: Int, width: Int): Bitmap? = lock.withLock {
        withContext(Dispatchers.IO) {
            if (closed) return@withContext null
            renderer.openPage(index).use { page ->
                // Bound both dimensions and the allocation for unusually long PDF pages.
                val area = page.width.toDouble().coerceAtLeast(1.0) * page.height.coerceAtLeast(1)
                val scale = minOf(width.toDouble() / page.width.coerceAtLeast(1),
                    4096.0 / page.height.coerceAtLeast(1), kotlin.math.sqrt(4_000_000.0 / area))
                val bitmapWidth = (page.width * scale).toInt().coerceAtLeast(1)
                val bitmapHeight = (page.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(android.graphics.Color.WHITE)
                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    override fun close() { GlobalScope.launch(Dispatchers.IO) { lock.withLock { closed = true; renderer.close(); fd.close() } } }
}

@Composable private fun PdfPages(file: File) {
    val opened by produceState<Result<PdfDocument>?>(null, file) {
        val doc = withContext(NonCancellable + Dispatchers.IO) { runCatching { PdfDocument(file) } }
        value = doc
        awaitDispose { doc.getOrNull()?.close() }
    }
    val doc = opened?.getOrNull()
    when {
        opened == null -> Spinner(Modifier.size(22.dp))
        doc == null -> ViewerMessage("이 PDF는 앱에서 열 수 없어요. 암호가 걸렸거나 손상된 파일일 수 있어요. 오른쪽 위 ‘다른 앱으로 열기’를 눌러 보세요.")
        doc.pages.isEmpty() -> ViewerMessage("쪽이 없는 PDF예요.")
        else -> PdfList(doc)
    }
}

@Composable private fun PdfList(doc: PdfDocument) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFF2A2F2A))) {
        val base = constraints.maxWidth
        val list = rememberLazyListState(); val across = rememberScrollState(); val scope = rememberCoroutineScope()
        // [zoom] is the laid-out page width; [pinch] scales the picture only while two fingers are down.
        var zoom by rememberSaveable { mutableFloatStateOf(1f) }
        var pinch by remember { mutableFloatStateOf(1f) }
        var pivot by remember { mutableStateOf(Offset.Zero) }
        fun commit(target: Float, focus: Offset) {
            val next = target.coerceIn(1f, 4f); val ratio = next / zoom
            if (abs(ratio - 1f) < 0.01f) return
            val x = (across.value + focus.x) * ratio - focus.x
            val first = list.firstVisibleItemIndex; val y = (list.firstVisibleItemScrollOffset + focus.y) * ratio - focus.y
            zoom = next
            // Scroll once the pages have been laid out at the new width.
            scope.launch { withFrameNanos { }; withFrameNanos { }; across.scrollTo(x.roundToInt()); list.scrollToItem(first, y.roundToInt().coerceAtLeast(0)) }
        }
        Box(Modifier.fillMaxSize()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var pinched = false
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            pinched = true
                            pinch = (pinch * event.calculateZoom()).coerceIn(1f / zoom, 4f / zoom)
                            pivot = event.calculateCentroid()
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                    if (pinched) { val target = zoom * pinch; pinch = 1f; commit(target, pivot) }
                }
            }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { commit(if (zoom > 1.05f) 1f else 2f, it) }) }
            .graphicsLayer {
                scaleX = pinch; scaleY = pinch
                if (size.width > 0 && size.height > 0) transformOrigin = TransformOrigin(pivot.x / size.width, pivot.y / size.height)
            }
            .horizontalScroll(across)) {
            val width = with(LocalDensity.current) { (base * zoom).toDp() }
            LazyColumn(state = list, modifier = Modifier.width(width).fillMaxHeight(),
                contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(doc.pages) { index, (w, h) ->
                    // Never a bitmap wider than 2560 px: at 4x the page is a little soft rather than out of memory.
                    val pixels = (base * zoom).roundToInt().coerceIn(1, 2560)
                    val requestedHeight = base.toDouble() * zoom * h / w.coerceAtLeast(1)
                    val pageHeight = with(LocalDensity.current) { requestedHeight.coerceIn(1.0, 16_000.0).toFloat().toDp() }
                    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
                    var failed by remember { mutableStateOf(false) }
                    LaunchedEffect(index, pixels) {
                        failed = false
                        try { doc.render(index, pixels)?.let { bitmap = it.asImageBitmap() } }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { failed = true }
                    }
                    Box(Modifier.fillMaxWidth().height(pageHeight).background(Color.White)) {
                        bitmap?.let { Image(it, "${index + 1}쪽", Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                        if (failed) Text("이 쪽을 표시할 수 없어요. ‘다른 앱으로 열기’를 이용해 주세요.", color = Color.DarkGray, fontSize = 12.sp, modifier = Modifier.padding(16.dp))
                        else if (requestedHeight > 16_000) Text("매우 긴 페이지는 축소해 표시해요. 다른 앱으로 열 수도 있어요.", color = Color.DarkGray, fontSize = 12.sp, modifier = Modifier.padding(16.dp))
                    }
                }
            }
        }
        Text("${list.firstVisibleItemIndex + 1} / ${doc.pages.size}", color = Paper, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp).background(Color(0xB3101311), RoundedCornerShape(10.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
    }
}
