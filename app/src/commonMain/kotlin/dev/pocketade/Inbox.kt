package dev.pocketade

import dev.pocketade.res.*

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class InboxKind(val color: Color) { Done(Accent), Failed(ErrorText), Waiting(Warning), Update(Accent), Updated(Muted), Lost(ErrorText) }

/**
 * One line of the notification history. [at] is when it happened (epoch ms); [session] is the conversation key it
 * opens and [cwd] its project folder on the PC, if any; [detail] is the answer's first sentence for finished work.
 */
data class InboxEntry(val kind: InboxKind, val title: String, val text: String, val at: Long, val session: String? = null, val detail: String = "", val cwd: String = "")

/** A project folder as its name and the folder it sits in: `/home/me/workspace/app` → `app`, `/home/me/workspace`. */
fun projectPlace(cwd: String): Pair<String, String>? {
    if (cwd.isBlank()) return null
    val path = cwd.trimEnd('/').ifEmpty { return "/" to "" }
    val parent = path.substringBeforeLast('/', "").ifEmpty { if (path.startsWith("/")) "/" else "" }
    return path.substringAfterLast('/') to parent
}

/** The phone keeps only this many, newest first. */
const val INBOX_LIMIT = 200

/** Newest first: a result caught up after a reconnect lands at the time it finished, not when the phone heard of it. */
fun List<InboxEntry>.adding(entry: InboxEntry) = (this + entry).sortedByDescending { it.at }.take(INBOX_LIMIT)

/** Day heading of the history: 오늘, 어제, 11월 15일 (일), and the year once it is not this year's. */
fun inboxDay(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val day = Instant.ofEpochMilli(at).atZone(zone).toLocalDate(); val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return when {
        day == today -> "오늘"
        day == today.minusDays(1) -> "어제"
        else -> DateTimeFormatter.ofPattern(if (day.year == today.year) "M월 d일 (E)" else "yyyy년 M월 d일 (E)", Locale.KOREAN).format(day)
    }
}
/** How long ago a conversation was last active ([at] in epoch seconds): 방금, 5분 전, 3시간 전, 어제, 4일 전, 11월 2일. Empty if unknown. */
fun sessionAge(at: Double, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    if (at <= 0) return ""
    val minutes = (now / 1000 - at.toLong()) / 60
    val day = Instant.ofEpochSecond(at.toLong()).atZone(zone).toLocalDate(); val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val days = java.time.temporal.ChronoUnit.DAYS.between(day, today)
    return when {
        minutes < 1 -> "방금"
        minutes < 60 -> "${minutes}분 전"
        minutes < 24 * 60 && days <= 0 -> "${minutes / 60}시간 전"
        days == 1L -> "어제"
        days < 7 -> "${days}일 전"
        else -> DateTimeFormatter.ofPattern(if (day.year == today.year) "M월 d일" else "yyyy. M. d.", Locale.KOREAN).format(day)
    }
}
fun inboxClock(at: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    DateTimeFormatter.ofPattern("a h:mm", Locale.KOREAN).format(Instant.ofEpochMilli(at).atZone(zone))

/**
 * What the phone was told while connected: finished or stopped work, agent questions, new and applied versions, a lost
 * connection. A pending update can be started from here even after its banner hid itself.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun InboxSheet(s: UiState, model: WorkspaceModel, dismiss: () -> Unit) {
    LaunchedEffect(s.inboxUnread) { if (s.inboxUnread > 0) model.readInbox() }
    val now = remember { System.currentTimeMillis() }
    val days = remember(s.inbox) { s.inbox.groupBy { inboxDay(it.at, now) } }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Panel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().heightIn(max = 640.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("알림", fontSize = 20.sp, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
                if (s.inbox.isNotEmpty()) TextButton(onClick = model::clearInbox) { Text("모두 지우기", fontSize = 12.sp, color = Muted) }
            }
            s.update?.let { offer ->
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("새 버전 · ${offer.label}", fontSize = 12.sp, modifier = Modifier.weight(1f))
                    if (s.updating) Spinner(Modifier.padding(horizontal = 14.dp).size(14.dp), strokeWidth = 1.5.dp)
                    else TextButton(onClick = { dismiss(); model.update() }) { Text("업데이트", fontSize = 12.sp, color = Accent) }
                }
            }
            HorizontalDivider(color = Line)
            if (s.inbox.isEmpty()) Text("작업이 끝나거나 에이전트가 답을 기다리거나 새 버전이 나오면 여기에 남아요.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 24.dp))
            else LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                days.forEach { (day, entries) ->
                    item(key = "day:$day") { Text(day, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 18.dp, top = 14.dp, bottom = 2.dp)) }
                    items(entries) { e -> InboxRow(e) { dismiss(); model.openInboxEntry(e) } }
                }
            }
            Text("PC에 연결되어 있던 동안 받은 것만, 이 폰에 최근 ${INBOX_LIMIT}개까지 남아요.", color = Muted, fontSize = 10.sp,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 20.dp))
        }
    }
}

@Composable private fun InboxRow(e: InboxEntry, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = e.session != null, onClick = open).padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.padding(top = 5.dp).size(8.dp).background(e.kind.color, RoundedCornerShape(50)))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(e.title, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(e.text, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            projectPlace(e.cwd)?.let { (name, parent) ->
                // The project name stays whole; a long parent path gives way from its start.
                Row(Modifier.padding(top = 3.dp).semantics(mergeDescendants = true) { contentDescription = "프로젝트 $name, 위치 ${e.cwd}" },
                    verticalAlignment = Alignment.CenterVertically) {
                    Glyph(Res.drawable.ic_folder, null, Modifier.size(12.dp), Muted)
                    Text(name, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 5.dp).weight(1f, fill = false))
                    if (parent.isNotEmpty()) Text(parent, color = Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.StartEllipsis,
                        modifier = Modifier.padding(start = 6.dp).weight(1f, fill = false))
                }
            }
            if (e.detail.isNotBlank()) Text(e.detail, color = Muted, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        }
        Text(inboxClock(e.at), color = Muted, fontSize = 10.sp, modifier = Modifier.padding(start = 10.dp, top = 2.dp))
    }
}
