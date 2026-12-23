package dev.pocketade

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private fun resetLabel(value: String): String = runCatching {
    val instant = value.toLongOrNull()?.let { Instant.ofEpochSecond(it) } ?: Instant.parse(value)
    DateTimeFormatter.ofPattern("M/d HH:mm").withZone(ZoneId.systemDefault()).format(instant)
}.getOrDefault("")

@Composable fun QuotaBars(usage: AccountUsage, compact: Boolean = false) {
    if (usage.windows.isEmpty()) {
        Text(usage.message.ifBlank { "사용량 조회 불가" }, color = Muted, fontSize = 10.sp)
        return
    }
    usage.windows.take(if (compact) 2 else 4).forEach { window ->
        val color = if (window.remaining <= 10) Warning else Accent
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(window.label, color = Muted, fontSize = 10.sp, modifier = Modifier.weight(1f))
            Text("${window.remaining.toInt()}% 남음", color = color, fontSize = 10.sp)
        }
        LinearProgressIndicator(progress = { window.remaining / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp), color = color, trackColor = Line)
        if (!compact) resetLabel(window.resetsAt).takeIf { it.isNotBlank() }?.let {
            Text("$it 초기화", color = Muted, fontSize = 10.sp)
        }
    }
    if (!compact && usage.checkedAt > 0) {
        Text("${resetLabel(usage.checkedAt.toLong().toString())} 확인", color = Muted, fontSize = 10.sp)
    }
}

/** Keep sessions in view; account details for every profile are available on demand. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SidebarAccount(s: UiState, model: WorkspaceModel, visible: Boolean) {
    val id = s.session?.agent ?: s.agent
    val info = s.agentInfo(id)
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(visible) { if (!visible) expanded = false }
    val agents = s.agents
    val requested = agents.filter { (expanded || it.id == id) && (!it.custom || it.accountProfile) }.map { it.id }
    LaunchedEffect(visible, s.connected, s.api, requested) {
        if (visible && s.connected && s.api >= 7) {
            while (true) {
                requested.map { model.refreshAccount(it) }.joinAll()
                delay(60_000)
            }
        }
    }
    val selectedModel = s.session?.model?.takeIf { it.isNotBlank() } ?: info.model.ifBlank { "모델 미확인" }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
        .background(Ink, RoundedCornerShape(8.dp))) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp)
                .semantics { stateDescription = if (expanded) "모델·프로필 펼쳐짐" else "모델·프로필 접힘" }
                .clickable(onClickLabel = if (expanded) "모델·프로필 접기" else "모델·프로필 ${agents.size}개 펼치기") { expanded = !expanded }
                .padding(start = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AgentIcon(info.engine, Modifier.size(16.dp))
                Text(if (agents.none { it.id == id }) "프로필 선택 필요" else info.name,
                    fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(selectedModel, fontSize = 10.sp, color = Muted, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.2f))
                Text("${agents.size}", fontSize = 10.sp, color = Muted)
                Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                    null, Modifier.size(18.dp), tint = Muted)
            }
            IconButton(onClick = model::openAccounts) {
                Icon(Icons.Outlined.Settings, "계정·프로필 관리", Modifier.size(18.dp), tint = Muted)
            }
        }
    }
    if (expanded && visible) {
        ModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = Panel,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("모델·프로필 ${agents.size}개", fontSize = 18.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { expanded = false; model.openAccounts() }) { Text("관리", fontSize = 12.sp) }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false),
                    contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (agents.isEmpty()) item { Text("등록된 프로필이 없어요. 관리에서 추가하세요.", color = Muted, fontSize = 11.sp) }
                    items(agents, key = { it.id }) { agent ->
                        val modelName = if (agent.id == id) selectedModel else agent.model.ifBlank { "모델은 대화별 설정" }
                        SidebarProfile(s, agent, modelName, selected = agent.id == id)
                    }
                }
            }
        }
    }
}

@Composable private fun SidebarProfile(s: UiState, info: AgentInfo, modelName: String, selected: Boolean) {
    val apiKey = info.custom && !info.accountProfile
    val auth = s.accountStatus[info.id]
    val account = auth?.accounts?.firstOrNull()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AgentIcon(info.engine, Modifier.size(14.dp))
            Text(info.name, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (selected) Text("현재", color = Accent, fontSize = 10.sp)
            if (apiKey) Text("API", color = Muted, fontSize = 9.sp)
        }
        Text(modelName, fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val identity = when {
            apiKey -> "API 키 연결"
            info.id in s.accountLoading && auth == null -> "계정 확인 중…"
            account != null -> listOf(account.email.ifBlank { account.label }, account.plan).filter { it.isNotBlank() }.joinToString(" · ")
            auth?.state == "unauthenticated" -> "로그인 필요"
            auth?.state == "signing_in" -> "로그인 터미널에서 진행 중…"
            else -> "계정 확인 불가"
        }
        Text(identity, fontSize = 11.sp, color = if (auth?.state == "unauthenticated") Warning else Muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!apiKey && auth?.state == "authenticated") QuotaBars(auth.usage, compact = true)
    }
}

@Composable fun AccountProfileDialog(agent: AgentAuth?, model: WorkspaceModel, dismiss: () -> Unit) {
    var name by remember { mutableStateOf(agent?.name.orEmpty()) }
    var engine by remember { mutableStateOf(agent?.engine ?: "claude") }
    var saving by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(if (agent == null) "계정 프로필 추가" else "프로필 이름 변경") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(value = name, onValueChange = { name = it.take(40) }, label = { Text("프로필 이름") }, placeholder = { Text("예: 지민 · 개인") }, singleLine = true)
            if (agent == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("claude", "codex").forEach { id -> FilterChip(selected = engine == id, onClick = { engine = id }, label = { Text(engineName(id)) }) }
            }
            Text("PC에 로그인된 계정과 별도로 로그인합니다. 추가한 뒤 로그인 버튼을 눌러 계정을 연결하세요.", color = Muted, fontSize = 12.sp)
        }
    }, confirmButton = {
        TextButton(enabled = name.isNotBlank() && !saving, onClick = {
            saving = true
            val job = model.saveAccount(agent?.id, name.trim(), engine, dismiss)
            job.invokeOnCompletion { saving = false }
        }) { Text("저장") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}
