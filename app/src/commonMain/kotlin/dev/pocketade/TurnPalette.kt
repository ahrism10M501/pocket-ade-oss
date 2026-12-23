package dev.pocketade

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.key.Key as ComposeKey
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import org.json.JSONObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.*
import java.util.Locale

private data class PaletteEntry(val key: String, val kind: String, val text: String, val at: String? = null)

// A turn earns its wheel once the work runs long. Quick replies keep the chat compact.
private const val LongTurnSeconds = 15
private const val LongTurnNarrations = 3
private const val LongTurnActivities = 12
// The wheel slides 112dp along its 100dp band (about 64°, 1.78 steps of 36°), so it rolls in instead of skidding.
private val WheelSlide = 112.dp
private const val WheelRollSteps = 1.78f
private const val WheelEnterMillis = 620
// The wheel's band radius and the width it takes from the card's right edge. Text keeps the rest.
private val WheelRadius = 100.dp
private val WheelWidth = 108.dp
private val WheelBubble = 38.dp

private fun reportDuration(seconds: Double): String {
    val n = seconds.roundToInt().coerceAtLeast(0)
    return when { n < 60 -> "${n}초"; n < 3600 -> "${n / 60}분 ${n % 60}초"; else -> "${n / 3600}시간 ${n / 60 % 60}분" }
}

/** A token count in Korean units: 4,700 · 4.7만 · 272만 · 1.2억. */
internal fun tokenCount(n: Long): String = when {
    n < 10_000 -> String.format(Locale.ROOT, "%,d", n)
    n < 100_000 -> String.format(Locale.ROOT, "%.1f", n / 10_000.0).removeSuffix(".0") + "만"
    n < 100_000_000 -> String.format(Locale.ROOT, "%,d", (n + 5_000) / 10_000) + "만"
    else -> String.format(Locale.ROOT, "%.1f", n / 100_000_000.0).removeSuffix(".0") + "억"
}

internal fun tokenSummary(t: TurnTokens): String {
    val parts = listOfNotNull(t.input?.let { "입력 ${tokenCount(it)}" }, t.output?.let { "출력 ${tokenCount(it)}" })
    return if (parts.isEmpty()) "처리 합계 ${tokenCount(t.total)} 토큰" else parts.joinToString(" · ") + " 토큰"
}

internal fun tokenCacheSummary(t: TurnTokens): String = listOfNotNull(
    t.cachedRead?.takeIf { it > 0 }?.let { "캐시 읽기 ${tokenCount(it)}" },
    t.cachedWrite?.takeIf { it > 0 }?.let { "캐시 쓰기 ${tokenCount(it)}" }
).joinToString(" · ")

@Composable private fun TokenUsage(tokens: TurnTokens) {
    var details by remember(tokens) { mutableStateOf(false) }
    // One line each: a wrapped line here takes its height from the message above it.
    Column(Modifier.clickable { details = true }.padding(vertical = 4.dp)) {
        Text(tokenSummary(tokens) + " ›", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        tokenCacheSummary(tokens).takeIf { it.isNotEmpty() }?.let {
            Text(it, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (details) AlertDialog(onDismissRequest = { details = false },
        title = { Text("에이전트 보고 사용량") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("입력" to tokens.input, "출력" to tokens.output,
                    "캐시 읽기" to tokens.cachedRead, "캐시 쓰기" to tokens.cachedWrite,
                    "처리 합계" to tokens.total).forEach { (label, count) ->
                    count?.let { Text("$label: ${String.format(Locale.ROOT, "%,d", it)} 토큰") }
                }
                Text("제공되지 않은 항목은 표시하지 않아요. 캐시 읽기는 이전 입력을 재사용한 양이에요. " +
                    "처리 합계는 에이전트가 보고한 값이며, 실제 요금은 모델과 캐시 요율에 따라 달라요.", fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = { details = false }) { Text("닫기") } })
}

/** A turn's wheel belongs to the chat, so old wheels and the user's selection scroll with it.
 *  It stays hidden for quick turns and slides in from the right once the work runs long.
 *  Returns whether the wheel is up: then it alone carries the in-between messages. */
@Suppress("ComposableNaming")
@Composable fun TurnPalette(turn: Turn, active: Boolean, waiting: JSONObject?, history: List<Step>,
    inspect: () -> Unit, openThread: (String?) -> Unit, changes: () -> Unit): Boolean {
    val entries = remember(turn, waiting, history) {
        val finalMessage = turn.step?.takeIf { turn.complete && it.source == "message" }?.index
        val preview = turn.palette.ifEmpty { listOfNotNull(turn.step).filter { it.source in setOf("message", "plan") } }
        val steps = (history + preview).filter { it.source != "tool" && it.index != finalMessage }
            .associateBy { it.index }.values.sortedBy { it.index }
        // The PC keeps only the start of each message. The one still being written is the turn's answer, so show all of it.
        val live = steps.lastOrNull { it.source == "message" }?.index?.takeUnless { turn.complete }
        buildList {
            steps.forEach { add(PaletteEntry("step:${it.index}", it.source,
                (if (it.index == live) turn.answer else it.text).ifBlank { it.label }, it.at)) }
            waiting?.let { add(PaletteEntry("wait:${it.optString("id")}", "waiting",
                if (it.optString("type") == "question") it.optString("message").ifBlank { "에이전트의 질문에 답해 주세요." }
                else it.optJSONObject("toolCall")?.optString("title")?.ifBlank { null } ?: "실행 승인이 필요해요.")) }
            turn.report?.let { report ->
                add(PaletteEntry("report", if (report.stop == "error") "error" else "report",
                    turn.error?.takeIf { report.stop == "error" } ?: turn.answer.lineSequence()
                        .map { it.trim().trimStart('#', '*', ' ') }.firstOrNull { it.isNotBlank() }.orEmpty()))
            }
        }
    }
    val narrations = maxOf(turn.paletteCount, entries.count { it.kind == "message" || it.kind == "plan" })
    // The phone has no start time for a running turn, so it counts uninterrupted work it has watched. Sending the
    // next message briefly marks the previous turn active again; that blip must not count as a long turn.
    var overdue by remember(turn.id) { mutableStateOf(false) }
    LaunchedEffect(turn.id, active) {
        if (active) { delay(LongTurnSeconds * 1000L); overdue = true }
    }
    val long = overdue || narrations >= LongTurnNarrations || turn.planTotal > 0 || turn.activities >= LongTurnActivities ||
        (turn.report?.seconds ?: 0.0) >= LongTurnSeconds
    val wanted = long && (narrations > 0 || turn.thought.isNotBlank())
    // An old long turn shows its wheel at once. Once shown, it stays even if the final answer takes the last narration.
    val shown = remember(turn.id) { MutableTransitionState(wanted) }
    if (wanted) shown.targetState = true
    AnimatedVisibility(shown, enter = expandVertically(tween(360, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) +
        fadeIn(tween(240)), label = "생각 캐러셀") {
        ThoughtWheel(turn, active, waiting, entries, rollIn = !shown.currentState, inspect, openThread, changes)
    }
    val edited = turn.report?.edited ?: 0
    if (!shown.targetState && edited > 0) Text("파일 ${edited}개 수정 · 변경 보기 ›", color = Accent, fontSize = 11.sp,
        modifier = Modifier.padding(top = 8.dp).clickable(onClick = changes).padding(vertical = 6.dp))
    return shown.targetState
}

@Composable private fun AnimatedVisibilityScope.ThoughtWheel(turn: Turn, active: Boolean, waiting: JSONObject?,
    entries: List<PaletteEntry>, rollIn: Boolean, inspect: () -> Unit, openThread: (String?) -> Unit, changes: () -> Unit) {
    var selectedKey by rememberSaveable(turn.id) { mutableStateOf<String?>(null) }
    val selected = entries.indexOfFirst { it.key == selectedKey }.takeIf { it >= 0 } ?: entries.lastIndex
    val entry = entries.getOrNull(selected)
    val narration = if (entry?.kind == "report") entries.lastOrNull { it.kind in setOf("message", "plan") } else entry
    val following = selectedKey == null || selected == entries.lastIndex
    val selectIndex by rememberUpdatedState<(Int) -> Unit> { index ->
        selectedKey = entries.getOrNull(index)?.key.takeUnless { index == entries.lastIndex }
    }
    val latestMove by rememberUpdatedState<(Int) -> Boolean> { direction ->
        inspect()
        val current = entries.indexOfFirst { it.key == selectedKey }.takeIf { it >= 0 } ?: entries.lastIndex
        val next = (current + direction).coerceIn(0, maxOf(0, entries.lastIndex))
        if (next != current) { selectIndex(next); true } else false
    }
    val tone = when { waiting != null -> Warning; turn.error != null -> ErrorText; active || turn.complete -> Accent; else -> Muted }
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val position = remember(turn.id) { Animatable(maxOf(selected, 0).toFloat()) }
    var dragging by remember(turn.id) { mutableStateOf(false) }
    var releaseVelocity by remember(turn.id) { mutableFloatStateOf(0f) }
    val lastIndex by rememberUpdatedState(maxOf(entries.lastIndex, 0))
    LaunchedEffect(selected, dragging, entries.size) {
        if (!dragging) {
            val target = maxOf(selected, 0).toFloat()
            // Loading older history can prepend many entries. Keep the same card in view.
            if (abs(target - position.value) > 4f) position.snapTo(target)
            else position.animateTo(target, spring(dampingRatio = .9f, stiffness = 420f),
                initialVelocity = releaseVelocity)
            releaseVelocity = 0f
        }
    }
    val height = 292.dp * density.fontScale.coerceIn(1f, 1.5f)
    val roll = remember(turn.id) { Animatable(if (rollIn) WheelRollSteps else 0f) }
    LaunchedEffect(turn.id) { roll.animateTo(0f, tween(WheelEnterMillis, easing = FastOutSlowInEasing)) }
    val slideIn = slideInHorizontally(tween(WheelEnterMillis, easing = FastOutSlowInEasing)) { with(density) { WheelSlide.roundToPx() } }

    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp).height(height)
        .clip(RoundedCornerShape(12.dp)).background(Panel.copy(alpha = .65f))) {
        val bandRadius = with(density) { WheelRadius.toPx() }
        val wheelCenter = Offset(with(density) { (maxWidth + 20.dp).toPx() }, with(density) { (maxHeight / 2).toPx() })
        // The wheel is taller than the card, so a separate 320dp spinner was squeezed to the card's height and rose off
        // centre. Drawing it here keeps it on the guide ring.
        val spin = if (active && turn.planTotal == 0) rememberSpinAngle() else null
        val displayedPosition = position.value.coerceIn(0f, lastIndex.toFloat()) + roll.value
        val stepDistance = with(density) { 64.dp.toPx() }
        val touchAreaLeft = maxWidth - WheelWidth
        Box(Modifier.fillMaxSize().animateEnterExit(enter = slideIn)) {
            Canvas(Modifier.fillMaxSize()) {
                drawCircle(Line.copy(alpha = .75f), bandRadius, wheelCenter, style = Stroke(22.dp.toPx()))
                val ring = bandRadius + 18.dp.toPx()
                val ringTopLeft = Offset(wheelCenter.x - ring, wheelCenter.y - ring)
                drawCircle(tone.copy(alpha = .22f), ring, wheelCenter, style = Stroke(1.dp.toPx()))
                if (active && turn.planTotal > 0) drawArc(tone, 90f, 180f * turn.planDone.toFloat() / turn.planTotal, false,
                    ringTopLeft, Size(ring * 2, ring * 2), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                spin?.let { drawArc(tone, it.floatValue - 90f, 100f, false, ringTopLeft, Size(ring * 2, ring * 2),
                    style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round)) }
            }
        }

        Column(Modifier.fillMaxSize().animateEnterExit(enter = fadeIn(tween(320, delayMillis = 220)))
            .padding(start = 16.dp, end = WheelWidth + 8.dp, top = 14.dp, bottom = 10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(when (narration?.kind) { "plan" -> "계획"; "waiting" -> "응답 대기"; "error" -> "오류"; else -> "중간 응답" },
                        color = if (entry?.kind in setOf("waiting", "error")) tone else Muted, fontSize = 11.sp)

                }
                if (entries.isNotEmpty()) Text("${selected + 1}/${entries.size}", fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp, color = Muted)
            }
            val preview = narration?.text?.takeIf { it.isNotBlank() } ?: turn.thought
            // Text scrolls independently; the right-hand wheel changes the selected entry.
            key(narration?.key) {
                val textScroll = rememberScrollState()
                Text(preview.ifBlank { "아직 중간 응답이 없어요." }, color = if (preview.isBlank()) Muted else Paper,
                    fontSize = 14.sp, lineHeight = 22.sp,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 10.dp, bottom = 8.dp)
                        .verticalScroll(textScroll))
            }
            // The live thought only matters while the agent works; a finished card gives its room to the message.
            if (active && following && turn.thought.isNotBlank() && !narration?.text.isNullOrBlank()) {
                Text(turn.thought.takeLast(220), color = Muted, fontSize = 11.sp, lineHeight = 16.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable { openThread(turn.thoughtAt) }.padding(bottom = 4.dp))
            }
            Text("전체 기록 보기 ›", color = Accent, fontSize = 11.sp, maxLines = 1,
                modifier = Modifier.clickable { openThread(narration?.at ?: turn.thoughtAt) }.padding(vertical = 4.dp))
            val report = turn.report
            Text(when {
                waiting != null -> "응답 대기"; active && turn.planTotal > 0 -> "계획 ${turn.planDone}/${turn.planTotal}"
                active -> "진행 중"; report?.stop == "error" -> "오류"; report?.stop == "cancelled" -> "중지됨"
                turn.complete -> "완료"; else -> "작업 기록"
            } + (report?.seconds?.let { " · ${reportDuration(it)}" } ?: ""), color = tone, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val reportedTokens = turn.tokens?.takeIf { it.exact }
            if (reportedTokens != null) TokenUsage(reportedTokens)
            else if (turn.complete || turn.error != null) Text("토큰 사용량 미제공", color = Muted, fontSize = 11.sp, maxLines = 1)
            if ((report?.edited ?: 0) > 0) Text("파일 ${report!!.edited}개 수정 · 변경 보기 ›", color = Accent, fontSize = 11.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClick = changes).padding(vertical = 4.dp))
        }

        Box(Modifier.align(Alignment.CenterEnd).width(WheelWidth).fillMaxHeight().animateEnterExit(enter = slideIn)
            .semantics(mergeDescendants = false) {
                contentDescription = "생각 캐러셀. 위아래로 돌려 이전 단계를 볼 수 있어요."
                stateDescription = if (entries.isEmpty()) "아직 중간 응답 없음" else "${selected + 1}/${entries.size} · ${entry?.text.orEmpty()}"
                customActions = listOf(CustomAccessibilityAction("이전 단계") { latestMove(-1) },
                    CustomAccessibilityAction("다음 단계") { latestMove(1) },
                    CustomAccessibilityAction("최신 단계") { selectedKey = null; true })
            }.onKeyEvent {
                if (it.type != KeyEventType.KeyDown) false else when (it.key) {
                    ComposeKey.DirectionUp -> latestMove(-1); ComposeKey.DirectionDown -> latestMove(1)
                    ComposeKey.MoveEnd -> { selectedKey = null; true }; else -> false
                }
            }.focusable()
            .draggable(rememberDraggableState { delta ->
                scope.launch {
                    val next = (position.value - delta / stepDistance).coerceIn(0f, lastIndex.toFloat())
                    position.snapTo(next)
                    selectIndex(next.roundToInt())
                }
            }, Orientation.Vertical, enabled = entries.isNotEmpty(),
                onDragStarted = {
                    dragging = true
                    position.stop()
                    releaseVelocity = 0f
                    selectIndex(position.value.roundToInt().coerceIn(0, lastIndex))
                }, onDragStopped = { velocity ->
                    // A short glide, then a spring settles the nearest card into the centre.
                    releaseVelocity = (-velocity / stepDistance).coerceIn(-12f, 12f)
                    val target = (position.value + releaseVelocity * .14f).roundToInt().coerceIn(0, lastIndex)
                    selectIndex(target)
                    dragging = false
                    inspect()
                })) {
            entries.forEachIndexed { index, card ->
                val distance = index - displayedPosition
                if (abs(distance) <= 2.5f) {
                    val radians = Math.toRadians((180f - distance * 36f).toDouble())
                    val x = with(density) { (wheelCenter.x + cos(radians).toFloat() * bandRadius).toDp() } - touchAreaLeft - WheelBubble / 2
                    val y = with(density) { (wheelCenter.y + sin(radians).toFloat() * bandRadius).toDp() } - WheelBubble / 2
                    Box(Modifier.offset(x, y).size(WheelBubble).clip(CircleShape)
                        .background(if (index == selected) tone else Panel)
                        .border(1.dp, if (index == selected) tone else Line, CircleShape)
                        .clickable { inspect(); selectIndex(index) }
                        .semantics { contentDescription = "${index + 1}번째 단계 · ${card.text}" }, contentAlignment = Alignment.Center) {
                        val icon = when (card.kind) { "report" -> Icons.Outlined.Check; "error", "waiting" -> Icons.Outlined.Warning
                            "plan" -> Icons.Outlined.List; else -> Icons.Outlined.Edit }
                        Icon(icon, null, Modifier.size(17.dp), tint = if (index == selected) Ink else Muted)
                    }
                }
            }
            if (!following) Text("최신 ↓", color = Accent, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.BottomEnd).clickable { selectedKey = null }.padding(horizontal = 14.dp, vertical = 14.dp))
        }
    }
}
