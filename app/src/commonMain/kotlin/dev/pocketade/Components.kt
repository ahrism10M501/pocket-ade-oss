package dev.pocketade

import dev.pocketade.res.*

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.platform.LocalAccessibilityManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

val Ink = Color(0xFF101311)
val Panel = Color(0xFF191D19)
val Line = Color(0xFF30382F)
val Muted = Color(0xFF9DAA9A)
val Accent = Color(0xFFB4DD86)
val Paper = Color(0xFFEBF0E6)
val Warning = Color(0xFFE2BF7B)
val ErrorText = Color(0xFFFFB4A9)
val ErrorPanel = Color(0xFF362720)

/** A spinner's angle in degrees, one turn per 1.2 s. Display frames drive it, so it turns even when animator
 *  duration scale is zero. Read it while drawing so each frame only redraws. */
@Composable fun rememberSpinAngle(): FloatState {
    val angle = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (isActive) withFrameNanos { now -> angle.floatValue = ((now - start) % 1_200_000_000L) / 1_200_000_000f * 360f }
    }
    return angle
}

/** A liveness indicator driven by display frames, including when animator duration scale is zero. */
@Composable fun Spinner(modifier: Modifier = Modifier, color: Color = Accent, strokeWidth: Dp = 2.dp) {
    val angle by rememberSpinAngle()
    Canvas(modifier.semantics { contentDescription = "진행 중"; progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }) {
        val width = strokeWidth.toPx().coerceAtMost(size.minDimension / 2)
        val diameter = (size.minDimension - width).coerceAtLeast(0f)
        drawArc(color, angle - 90f, 100f, false,
            Offset((size.width - diameter) / 2, (size.height - diameter) / 2), Size(diameter, diameter),
            style = Stroke(width, cap = StrokeCap.Round))
    }
}

@Composable fun PocketTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Ink, background = Ink, onBackground = Paper,
        surface = Panel, onSurface = Paper, surfaceVariant = Line, onSurfaceVariant = Muted, outline = Line,
        secondaryContainer = Line, onSecondaryContainer = Accent, tertiary = Warning, error = ErrorText), content = content)
}

/** Display name of a built-in engine. API profiles carry their own names in [AgentInfo]. */
fun engineName(engine: String) = when (engine) { "claude" -> "Claude"; "antigravity" -> "Antigravity"; "codex" -> "Codex"; else -> "API 모델" }

@Composable fun AgentIcon(engine: String, modifier: Modifier = Modifier.size(18.dp)) {
    val icon = when (engine) { "claude" -> Res.drawable.agent_claude; "antigravity" -> Res.drawable.agent_antigravity; else -> Res.drawable.agent_codex }
    Icon(painterResource(icon), engineName(engine), modifier, tint = LocalContentColor.current)
}
@Composable fun Glyph(id: DrawableResource, label: String? = null, modifier: Modifier = Modifier.size(20.dp), tint: Color = LocalContentColor.current) {
    Icon(painterResource(id), label, modifier, tint = tint)
}
@Composable fun GlyphButton(id: DrawableResource, label: String, enabled: Boolean = true, tint: Color = LocalContentColor.current, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) { Glyph(id, label, Modifier.size(19.dp), if (enabled) tint else Muted.copy(alpha = .5f)) }
}

/** Raw tool output: code fences are monospaced, nothing else is interpreted. */
@Composable fun MessageText(text: String, modifier: Modifier = Modifier) {
    SelectionContainer(modifier) {
        Column(Modifier.fillMaxWidth()) {
            text.split("```").forEachIndexed { i, part ->
                if (i % 2 == 1) Text(part.trim(), fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 19.sp,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).background(Panel, RoundedCornerShape(6.dp)).horizontalScroll(rememberScrollState()).padding(10.dp))
                else if (part.isNotBlank()) Text(part.trim(), fontSize = 14.sp, lineHeight = 22.sp)
            }
        }
    }
}

/** Compact pill. Long press is optional (used to pin folders). */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun Pill(label: String, selected: Boolean = false, leading: (@Composable () -> Unit)? = null, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.height(30.dp).clip(RoundedCornerShape(15.dp)).background(if (selected) Line else Color.Transparent)
        .border(1.dp, if (selected) Accent.copy(alpha = .6f) else Line, RoundedCornerShape(15.dp))
        .pressable(onLongClick, onClick).padding(horizontal = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) { leading(); Spacer(Modifier.width(5.dp)) }
        Text(label, fontSize = 11.sp, maxLines = 1, color = if (selected) Accent else Paper)
    }
}

/** root › a › b, each segment jumps there. Scrolls sideways and keeps the current end in view. */
@Composable fun Breadcrumbs(path: String, roots: List<String>, modifier: Modifier = Modifier, onOpen: (String) -> Unit) {
    val root = roots.filter { path == it || path.startsWith("$it/") }.maxByOrNull { it.length }
    val segments = remember(path, root) {
        if (root == null) listOf(path to path)
        else listOf(root.substringAfterLast('/').ifBlank { "/" } to root) +
            path.removePrefix(root).split('/').filter { it.isNotEmpty() }.runningFold(root) { acc, part -> "$acc/$part" }.drop(1).map { it.substringAfterLast('/') to it }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(path) { scroll.animateScrollTo(scroll.maxValue) }
    LaunchedEffect(scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
        segments.forEachIndexed { i, (name, target) ->
            if (i > 0) Text("›", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 1.dp))
            val last = i == segments.lastIndex
            Text(name, color = if (last) Paper else Accent, fontSize = 12.sp, fontWeight = if (last) FontWeight.Medium else null, maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = !last) { onOpen(target) }.padding(horizontal = 6.dp, vertical = 6.dp))
        }
    }
}

@Composable fun ConnectScreen(s: UiState, import: () -> Unit, connect: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Pocket ADE", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
        Text("내 PC의 대화와 코드, 터미널을 이어서.", color = Muted, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp, bottom = 28.dp))
        if (s.paired) {
            Text(s.host, fontSize = 14.sp); Text(s.address, fontFamily = FontFamily.Monospace, color = Muted, fontSize = 12.sp)
            Button(onClick = connect, enabled = !s.connecting, modifier = Modifier.fillMaxWidth().padding(top = 20.dp).height(48.dp), shape = RoundedCornerShape(8.dp)) { Text(if (s.connecting) "연결 중…" else "PC에 연결") }
        } else {
            Text("PC와 휴대폰에서 Tailscale을 켠 뒤\nPC에서 만든 연결 파일을 가져오세요.", color = Muted, fontSize = 13.sp, lineHeight = 21.sp)
        }
        TextButton(onClick = import, modifier = Modifier.padding(top = 12.dp)) { Text("PC 연결 파일 가져오기") }
    }
}

/**
 * Hides a top banner by itself once there was time to read it: longer for more words or a button, and as long as the
 * accessibility timeout setting asks. A new [key] (another banner) starts over.
 */
@Composable fun AutoDismiss(key: Any, text: String, action: Boolean = false, dismiss: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    val latest by rememberUpdatedState(dismiss)
    LaunchedEffect(key) {
        val base = (2_500L + text.length * 70L).coerceIn(4_000L, 10_000L) + if (action) 4_000L else 0L
        delay(accessibility?.calculateRecommendedTimeoutMillis(base, containsIcons = true, containsText = true, containsControls = action) ?: base)
        latest()
    }
}

/** The error line under the top bar. It hides itself once there was time to read it. */
@Composable fun ErrorBanner(text: String, model: WorkspaceModel) {
    Row(Modifier.fillMaxWidth().background(ErrorPanel).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = ErrorText, fontSize = 12.sp, maxLines = 4, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
        IconButton(onClick = { model.dismissError() }) { Icon(Icons.Outlined.Close, "오류 닫기", Modifier.size(17.dp)) }
        AutoDismiss(text, text) { model.dismissError(text) }
    }
}

/** Asks before a step that is hard to take back. [action] is the red confirm button. */
@Composable fun ConfirmDialog(title: String, action: String, dismiss: () -> Unit, confirm: () -> Unit, text: @Composable () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = text,
        confirmButton = { TextButton(onClick = confirm) { Text(action, color = ErrorText) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}

/** One-line info or progress bar under the top bar. */
@Composable fun StatusStrip(s: UiState, model: WorkspaceModel, open: (Notice) -> Unit) {
    if (s.session?.status == "permission" && s.view != Screen.Chat && LocalWindowClass.current == WindowClass.Phone) Row(Modifier.fillMaxWidth().background(Panel).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("에이전트의 요청에 응답해 주세요.", color = Warning, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = { model.showView(Screen.Chat) }) { Text("대화에서 확인", color = Warning, fontSize = 12.sp) }
    }
    s.transfer?.let { t ->
        Column(Modifier.fillMaxWidth().background(Panel)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${if (t.upload) "올리는 중" else "받는 중"} · ${t.label}${if (t.total > 0) " · ${(t.fraction * 100).toInt()}%" else ""}",
                    fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButton(onClick = model::cancelTransfer) { Text("취소", fontSize = 11.sp, color = Muted) }
            }
            if (t.total > 0) LinearProgressIndicator(progress = { t.fraction }, Modifier.fillMaxWidth().height(2.dp), color = Accent, trackColor = Line)
            else LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Accent, trackColor = Line)
        }
    }
    s.update?.takeIf { s.transfer == null && !s.updateHidden }?.let { offer ->
        Row(Modifier.fillMaxWidth().background(Panel).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (s.updating) "업데이트 중 · ${offer.label}" else "새 버전 · ${offer.label}",
                fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            if (s.updating) Spinner(Modifier.padding(horizontal = 14.dp).size(14.dp), strokeWidth = 1.5.dp)
            else {
                TextButton(onClick = model::update) { Text("업데이트", fontSize = 11.sp, color = Accent) }
                IconButton(onClick = model::dismissUpdate) { Icon(Icons.Outlined.Close, "업데이트 알림 닫기", Modifier.size(16.dp), tint = Muted) }
                AutoDismiss(offer, offer.label, action = true, dismiss = model::dismissUpdate) // Stays in the notification list; shown again on the next connection.
            }
        }
    }
    s.notice?.let { notice ->
        Row(Modifier.fillMaxWidth().background(Panel).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(notice.text, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            if (notice.file != null) TextButton(onClick = { open(notice) }) { Text("열기", fontSize = 11.sp) }
            IconButton(onClick = { model.dismissNotice() }) { Icon(Icons.Outlined.Close, "알림 닫기", Modifier.size(16.dp), tint = Muted) }
            AutoDismiss(notice, notice.text, action = notice.file != null) { model.dismissNotice(notice) }
        }
    }
}
