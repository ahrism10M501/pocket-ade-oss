package dev.pocketade

import dev.pocketade.res.*

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** What a conversation row says at a glance, most urgent first. That order also sorts the list. */
enum class RunState(val label: String, val color: Color) {
    Waiting("응답 필요", Warning), Running("작업 중", Accent), Failed("오류", ErrorText), Done("요청 완료", Accent), None("", Muted);

    /** "Zed에서 작업 중" for a turn another PC program runs: the phone can watch it but not steer it. */
    fun label(x: WorkSession) = if (x.elsewhere.isNotEmpty() && (this == Running || this == Waiting)) "${x.elsewhere}에서 $label" else label
}

/**
 * Finished and failed only count until the user has looked at the conversation's chat. That includes the open one:
 * a result that lands while the drawer covers it stays flagged (see [WorkspaceModel.showingChat]).
 */
fun UiState.runState(x: WorkSession) = when {
    x.status == "permission" -> RunState.Waiting
    x.status == "running" -> RunState.Running
    x.finished <= maxOf(seenFloor, seen[x.key] ?: 0.0) -> RunState.None
    x.status == "error" -> RunState.Failed
    else -> RunState.Done
}

/**
 * All conversations across folders and agents. The chip row filters by folder:
 * the current one, pinned favorites, then recently used projects. Long press pins or unpins.
 * The list is a tree: named groups, conversations, and the conversations filed under them (see [sessionRows]).
 * Conversations that want the user, run, or have an unread result come first at every level. [visible] only gates animation.
 * Long press on a conversation renames, files, archives, or deletes it; archived ones live behind the archive button.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun ColumnScope.Sidebar(s: UiState, model: WorkspaceModel, visible: Boolean, close: () -> Unit, folder: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    var archive by rememberSaveable { mutableStateOf(false) }
    var actions by remember { mutableStateOf<String?>(null) }
    var naming by remember { mutableStateOf<NameRequest?>(null) }
    var deleting by remember { mutableStateOf<WorkSession?>(null) }
    var grouping by remember { mutableStateOf<WorkSession?>(null) }
    var nesting by remember { mutableStateOf<WorkSession?>(null) }
    var groupActions by remember { mutableStateOf<String?>(null) }
    val current = s.project?.path
    val list = remember(s.sessions, s.seen, s.session?.key, query, filter, archive) {
        s.sessions.filter { it.archived == archive && (filter == null || it.cwd == filter) && (query.isBlank() || it.title.contains(query, true) || it.cwd.contains(query, true) || it.group.contains(query, true)) }
            .map { it to s.runState(it) }
    }
    val rows = remember(list, s.folded, query) { sessionRows(list, s.folded, flat = query.isNotBlank()) }
    val organize = s.api >= 9
    val archived = remember(s.sessions) { s.sessions.count { it.archived } }
    val unread = remember(s.sessions, s.seen, s.seenFloor) { s.sessions.count { s.runState(it).let { r -> r == RunState.Done || r == RunState.Failed } } }
    // Ticks the "3분 전" times while the list is open.
    val now by produceState(System.currentTimeMillis(), visible) { while (visible) { value = System.currentTimeMillis(); delay(30_000) } }
    val recents = remember(s.recentProjects, s.favorites, current) { s.recentProjects.filter { it != current && it !in s.favorites } }
    val toggle: (String) -> Unit = { path -> filter = if (filter == path) null else path }
    SidebarAccount(s, model, visible)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (archive) "보관함" else "대화", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        if (unread > 0) TextButton(onClick = { model.markAllSeen() }, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Icon(Icons.Outlined.Done, null, Modifier.size(16.dp), tint = Accent)
            Text("모두 읽음 $unread", fontSize = 12.sp, color = Accent, modifier = Modifier.padding(start = 4.dp))
        }
        if (archive || archived > 0) GlyphButton(Res.drawable.ic_archive, if (archive) "대화 목록으로" else "보관함 ${archived}개", tint = if (archive) Accent else Muted) { archive = !archive }
        IconButton(onClick = { model.refreshSessions() }) { Icon(Icons.Outlined.Refresh, "대화 목록 새로고침", Modifier.size(19.dp), tint = Muted) }
        IconButton(onClick = { model.newConversation(filter); close() }) { Icon(Icons.Outlined.Add, if (filter != null) "이 폴더에서 새 대화" else "새 대화", tint = Accent) }
    }
    OutlinedTextField(value = query, onValueChange = { query = it }, placeholder = { Text("대화와 경로 검색", fontSize = 12.sp) },
        leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(18.dp)) }, singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), textStyle = LocalTextStyle.current.copy(fontSize = 13.sp), shape = RoundedCornerShape(8.dp))
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (current != null) Pill("현재 폴더", selected = filter == current, onLongClick = { model.toggleFavorite(current) }) { toggle(current) }
        s.favorites.forEach { path ->
            Pill(path.substringAfterLast('/'), selected = filter == path, leading = { Glyph(Res.drawable.ic_star, null, Modifier.size(12.dp), Warning) },
                onLongClick = { model.toggleFavorite(path) }) { toggle(path) }
        }
        recents.forEach { path -> Pill(path.substringAfterLast('/'), selected = filter == path, onLongClick = { model.toggleFavorite(path) }) { toggle(path) } }
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(filter ?: "길게 눌러 즐겨찾기", color = Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.StartEllipsis, modifier = Modifier.weight(1f))
        Text("${list.size}개", color = Muted, fontSize = 11.sp)
        val target = filter ?: current
        if (target != null) IconButton(onClick = { model.toggleFavorite(target) }, modifier = Modifier.size(36.dp)) {
            val pinned = target in s.favorites
            Glyph(if (pinned) Res.drawable.ic_star else Res.drawable.ic_star_outline, if (pinned) "즐겨찾기 해제" else "즐겨찾기", Modifier.size(17.dp), if (pinned) Warning else Muted)
        }
    }
    if (s.loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(1.dp), color = Accent, trackColor = Panel)
    // A row that jumps to the top (a new result, a new turn) would land above the view: Compose keeps the old first row in place.
    val scroll = rememberLazyListState()
    LaunchedEffect(rows.firstOrNull()?.key) { if (scroll.firstVisibleItemIndex <= 1) scroll.scrollToItem(0) }
    LazyColumn(Modifier.weight(1f), state = scroll) {
        items(rows, key = { it.key }) { row ->
            if (row is GroupRow) Box {
                GroupHeader(row, onLongClick = { if (organize) groupActions = row.name }) { model.toggleFolded(row.key) }
                DropdownMenu(expanded = groupActions == row.name, onDismissRequest = { groupActions = null }) {
                    DropdownMenuItem(text = { Text("그룹 이름 바꾸기") }, leadingIcon = { Icon(Icons.Outlined.Create, null) }, onClick = {
                        groupActions = null; naming = NameRequest("그룹 이름 바꾸기", row.name, "변경", file = false) { model.renameGroup(row.name, it) }
                    })
                    DropdownMenuItem(text = { Text("그룹 풀기") }, leadingIcon = { Glyph(Res.drawable.ic_folder) }, onClick = { groupActions = null; model.renameGroup(row.name, "") })
                }
            }
            else if (row is SessionRow) {
                val session = row.session; val run = row.run
                val isUnread = run == RunState.Done || run == RunState.Failed
                val shown = if (row.folded) row.state else run
                Box {
                    Row(Modifier.fillMaxWidth().background(if (session.key == s.session?.key) Line else Panel).treeGuides(row.depth)
                        .pressable(onLongClick = { actions = session.key }) { model.openSession(session); close() }
                        .padding(start = 14.dp + Indent * row.depth.coerceAtMost(MaxDepth), end = if (row.children > 0) 2.dp else 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.Top) {
                        AgentIcon(s.agentInfo(session.agent).engine, Modifier.padding(top = 2.dp).size(19.dp))
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(session.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, lineHeight = 19.sp,
                                fontWeight = if (isUnread || run == RunState.Waiting) FontWeight.SemiBold else null)
                            val info = s.agentInfo(session.agent)
                            Text(buildAnnotatedString {
                                if (run != RunState.None) { withStyle(SpanStyle(color = run.color, fontWeight = FontWeight.SemiBold)) { append(run.label(session)) }; append(" · ") }
                                sessionAge(session.lastActive, now).let { if (it.isNotEmpty()) append("$it · ") }
                                if (row.where.isNotEmpty()) append(row.where + " · ")
                                append((if (info.custom) "${info.name} · " else "") + session.cwd)
                            }, maxLines = 1, overflow = TextOverflow.Ellipsis, color = Muted, fontSize = 10.sp, modifier = Modifier.padding(top = 3.dp))
                        }
                        Box(Modifier.padding(start = 8.dp, top = 3.dp).size(14.dp), contentAlignment = Alignment.Center) {
                            when {
                                shown == RunState.Running && visible -> Spinner(Modifier.size(13.dp), color = Accent, strokeWidth = 1.5.dp)
                                shown != RunState.None -> Box(Modifier.size(8.dp).background(shown.color, RoundedCornerShape(50)))
                            }
                        }
                        if (row.children > 0) FoldButton(row.folded, row.children, Modifier.offset(y = (-6).dp)) { model.toggleFolded(session.key) }
                    }
                    DropdownMenu(expanded = actions == session.key, onDismissRequest = { actions = null }) {
                        DropdownMenuItem(text = { Text("이름 바꾸기") }, leadingIcon = { Icon(Icons.Outlined.Create, null) }, onClick = {
                            actions = null; naming = NameRequest("대화 이름 바꾸기", session.title, "변경", file = false) { model.renameSession(session, it) }
                        })
                        DropdownMenuItem(text = { Text(if (session.archived) "보관 해제" else "보관") }, leadingIcon = { Glyph(Res.drawable.ic_archive) },
                            onClick = { actions = null; model.archiveSession(session, !session.archived) })
                        if (organize) {
                            HorizontalDivider(color = Line)
                            DropdownMenuItem(text = { Text("그룹으로 이동") }, leadingIcon = { Glyph(Res.drawable.ic_folder) }, onClick = { actions = null; grouping = session })
                            DropdownMenuItem(text = { Text("다른 대화 아래로") }, leadingIcon = { Icon(Icons.Outlined.KeyboardArrowRight, null) }, onClick = { actions = null; nesting = session })
                            if (session.parent.isNotEmpty()) DropdownMenuItem(text = { Text("한 단계 위로") }, leadingIcon = { Icon(Icons.Outlined.KeyboardArrowUp, null) }, onClick = {
                                actions = null
                                val up = s.sessions.find { it.id == session.parent }
                                model.organizeSession(session, group = up?.group ?: session.group, parent = up?.parent ?: "")
                            })
                        }
                        HorizontalDivider(color = Line)
                        val busy = session.status in BUSY
                        DropdownMenuItem(text = { Text(if (busy) "작업 중에는 지울 수 없어요" else "삭제", color = if (busy) Muted else ErrorText) },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = if (busy) Muted else ErrorText) }, enabled = !busy,
                            onClick = { actions = null; deleting = session })
                    }
                }
            }
        }
        if (rows.isEmpty()) item {
            Text(if (s.loading) "대화를 불러오는 중…" else if (archive) "보관한 대화가 없어요." else "표시할 대화가 없어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp))
        }
    }
    naming?.let { request -> NameDialog(request) { naming = null } }
    grouping?.let { session ->
        GroupPicker(session, s.sessions.map { it.group }.filter { it.isNotEmpty() }.distinct().sorted(), dismiss = { grouping = null },
            create = { grouping = null; naming = NameRequest("새 그룹", "", "만들기", file = false) { model.organizeSession(session, group = it, parent = "") } }) {
            grouping = null; model.organizeSession(session, group = it, parent = "")
        }
    }
    nesting?.let { session ->
        val inside = remember(s.sessions, session) { subtree(session, s.sessions) }
        ParentPicker(session, s.sessions.filter { !it.archived && it.cwd == session.cwd && it.id !in inside }, engine = { s.agentInfo(it).engine }, dismiss = { nesting = null }) { parent ->
            nesting = null; model.organizeSession(session, group = parent.group, parent = parent.id)
        }
    }
    deleting?.let { session ->
        ConfirmDialog("대화 삭제", "삭제", dismiss = { deleting = null }, confirm = { model.deleteSession(session); deleting = null }) {
            Column {
                Text(session.title, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text("Pocket ADE와 Zed 가져오기 목록에서 지웁니다. 에이전트의 원본 기록 파일은 PC에 남지만, 이 앱에서는 다시 열 수 없어요.",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
    HorizontalDivider(color = Line)
    Row(Modifier.fillMaxWidth().clickable(onClick = folder).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(Res.drawable.ic_folder, tint = Accent); Text(s.project?.name ?: "폴더 열기", maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, modifier = Modifier.padding(start = 10.dp).weight(1f))
        Icon(Icons.Outlined.KeyboardArrowRight, null, Modifier.size(18.dp), tint = Muted)
    }
}

private val Indent = 16.dp
private const val MaxDepth = 4

/** One faint line per level under the icon of each row above, so nesting reads like a file tree. */
private fun Modifier.treeGuides(depth: Int) = if (depth == 0) this else drawBehind {
    for (i in 0 until depth.coerceAtMost(MaxDepth)) {
        val x = (14.dp + Indent * i + 9.5.dp).toPx()
        drawLine(Muted.copy(alpha = .35f), Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
    }
}

/** A named group. Folded, it says how many it holds and the most urgent state inside. */
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun GroupHeader(row: GroupRow, onLongClick: () -> Unit, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Panel).pressable(onLongClick, onClick)
        .padding(start = 14.dp, end = 8.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(Res.drawable.ic_folder, null, Modifier.size(19.dp), Accent)
        Text(row.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp).weight(1f))
        if (row.folded && row.state != RunState.None) {
            Box(Modifier.padding(end = 6.dp).size(8.dp).background(row.state.color, RoundedCornerShape(50)))
            Text(row.state.label, color = row.state.color, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(end = 6.dp))
        }
        Text("${row.count}", color = Muted, fontSize = 11.sp)
        Icon(if (row.folded) Icons.Outlined.KeyboardArrowRight else Icons.Outlined.KeyboardArrowDown, if (row.folded) "그룹 펼치기" else "그룹 접기", Modifier.padding(start = 2.dp).size(20.dp), tint = Muted)
    }
}

@Composable private fun FoldButton(folded: Boolean, count: Int, modifier: Modifier = Modifier, toggle: () -> Unit) {
    Row(modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = toggle).padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$count", color = Muted, fontSize = 10.sp)
        Icon(if (folded) Icons.Outlined.KeyboardArrowRight else Icons.Outlined.KeyboardArrowDown, if (folded) "하위 대화 ${count}개 펼치기" else "하위 대화 접기", Modifier.size(16.dp), tint = Muted)
    }
}

@Composable private fun PickRow(label: String, detail: String = "", selected: Boolean = false, leading: @Composable () -> Unit, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        leading()
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(label, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (selected) Accent else Color.Unspecified)
            if (detail.isNotEmpty()) Text(detail, fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (selected) Icon(Icons.Outlined.Check, "지금 위치", Modifier.size(16.dp), tint = Accent)
    }
}

/** Groups are made by moving a conversation into a new one; a group with nothing in it does not exist. */
@Composable private fun GroupPicker(session: WorkSession, groups: List<String>, dismiss: () -> Unit, create: () -> Unit, pick: (String) -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text("그룹으로 이동") }, text = {
        Column {
            Text(session.title, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (session.parent.isNotEmpty()) Text("상위 대화에서 빠져 그룹 바로 아래로 옮겨져요.", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
            LazyColumn(Modifier.padding(top = 8.dp).heightIn(max = 320.dp)) {
                items(groups) { name ->
                    PickRow(name, selected = name == session.group && session.parent.isEmpty(), leading = { Glyph(Res.drawable.ic_folder, null, Modifier.size(18.dp), Accent) }) { pick(name) }
                }
                item { PickRow("새 그룹 만들기", leading = { Icon(Icons.Outlined.Add, null, Modifier.size(18.dp), tint = Accent) }, onClick = create) }
                if (session.group.isNotEmpty() || session.parent.isNotEmpty()) item {
                    PickRow("그룹 밖 맨 위로", leading = { Icon(Icons.Outlined.KeyboardArrowUp, null, Modifier.size(18.dp), tint = Muted) }) { pick("") }
                }
            }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}

/** Conversations in the same folder that are not this one or already under it. */
@Composable private fun ParentPicker(session: WorkSession, candidates: List<WorkSession>, engine: (String) -> String, dismiss: () -> Unit, pick: (WorkSession) -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = candidates.filter { query.isBlank() || it.title.contains(query, true) || it.group.contains(query, true) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("다른 대화 아래로") }, text = {
        Column {
            Text(session.title, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            OutlinedTextField(value = query, onValueChange = { query = it }, placeholder = { Text("대화 검색", fontSize = 12.sp) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp), textStyle = LocalTextStyle.current.copy(fontSize = 13.sp), shape = RoundedCornerShape(8.dp))
            LazyColumn(Modifier.padding(top = 6.dp).heightIn(max = 360.dp)) {
                items(shown, key = { it.key }) { c -> PickRow(c.title, c.group, selected = c.id == session.parent, leading = { AgentIcon(engine(c.agent), Modifier.size(17.dp)) }) { pick(c) } }
                if (shown.isEmpty()) item { Text("이 폴더에 고를 대화가 없어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(8.dp)) }
            }
        }
    }, confirmButton = {}, dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}
