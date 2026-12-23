package dev.pocketade

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The command being typed: the input is `/name` or `$name` with nothing after it yet. */
fun typedCommand(prompt: String): String? = prompt.takeIf { Regex("[/$][^\\s]*").matches(it) }

/** Pocket's commands first, then the agent's commands, then skills; names that start with the query before others. */
fun matchCommands(query: String, local: List<SlashCommand>, agent: List<SlashCommand>): List<SlashCommand> {
    val needle = query.drop(1).lowercase()
    val pool = if (query.startsWith("$")) agent.filter { it.name.startsWith("$") } else local + agent
    fun key(c: SlashCommand) = c.name.removePrefix("$").lowercase()
    val hits = pool.filter { key(it).contains(needle) || (needle.length > 2 && it.description.contains(needle, ignoreCase = true)) }
    return hits.sortedWith(compareBy({ !key(it).startsWith(needle) }, { !it.local }, { it.skill }, { key(it) }))
}

/** Suggestions above the input while a slash command is typed. Tapping one runs Pocket's or completes the agent's. */
@Composable fun CommandPopup(prompt: String, model: WorkspaceModel, pick: (SlashCommand) -> Unit) {
    val query = typedCommand(prompt) ?: return
    val list by model.commands.collectAsState()
    val matches = remember(query, list) { matchCommands(query, model.localCommands(), list.commands) }
    if (matches.isEmpty()) return
    Surface(color = Panel, shape = RoundedCornerShape(10.dp), tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).heightIn(max = 280.dp)) {
        LazyColumn {
            items(matches, key = { (if (it.local) "p:" else "a:") + it.name }) { c ->
                Row(Modifier.fillMaxWidth().clickable { pick(c) }.padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(c.token, fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = Accent, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (c.hint.isNotBlank()) Text("  ${c.hint}", fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (c.description.isNotBlank()) Text(c.description, fontSize = 11.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
                    }
                    val badge = when { c.local -> "Pocket"; c.skill -> "스킬"; else -> null }
                    if (badge != null) Text(badge, fontSize = 9.sp, color = if (c.local) Warning else Muted,
                        modifier = Modifier.padding(start = 8.dp, top = 2.dp).background(Ink, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
                }
            }
        }
    }
}

/** `/auth`: each agent's sign-in as the agent itself reports it, with its own login and logout. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun AccountsSheet(state: AccountsState, model: WorkspaceModel) {
    var leaving by remember { mutableStateOf<AgentAuth?>(null) }
    var editing by remember { mutableStateOf<AgentAuth?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<AgentAuth?>(null) }
    val s by model.state.collectAsState()
    val selected = s.session?.agent ?: s.agent
    ModalBottomSheet(onDismissRequest = model::closeAccounts, containerColor = Panel) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 18.dp, end = 18.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("계정과 프로필", fontSize = 19.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = model::openAccounts, enabled = !state.loading) { Text("새로고침", fontSize = 12.sp, color = Muted) }
            }
            if (s.api >= 7) {
                Text("프로필은 기기에서 선택한 계정으로 유지돼요. 다른 프로필을 선택하면 새 대화를 열고, 기존 작업은 PC에서 계속됩니다.", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
                OutlinedButton(onClick = { adding = true }) { Text("계정 프로필 추가", fontSize = 12.sp) }
            }
            if (state.loading) Row(verticalAlignment = Alignment.CenterVertically) {
                Spinner(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                Text("  에이전트에 묻는 중…", fontSize = 12.sp, color = Muted)
            }
            state.agents.forEach { agent ->
                Column(Modifier.fillMaxWidth().background(Ink, RoundedCornerShape(8.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AgentIcon(agent.engine, Modifier.size(18.dp))
                        Text(agent.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 8.dp).weight(1f))
                        val (label, color) = when (agent.state) { "authenticated" -> "로그인됨" to Accent; "unauthenticated" -> "로그인 필요" to Warning; "signing_in" -> "로그인 진행 중" to Warning; else -> "확인 불가" to Muted }
                        Text(label, fontSize = 11.sp, color = color)
                    }
                    agent.accounts.forEach { a ->
                        val plan = a.plan.takeIf { it.isNotBlank() && !a.label.contains(it, ignoreCase = true) }?.let { " · $it" }.orEmpty()
                        Text(a.label + plan, fontSize = 12.sp)
                        listOf(a.email, a.organization.takeIf { it != a.email && !it.startsWith(a.email) }).filterNotNull().filter { it.isNotBlank() }.forEach { Text(it, fontSize = 11.sp, color = Muted) }
                    }
                    if (agent.state == "authenticated") QuotaBars(agent.usage)
                    if (agent.error.isNotBlank()) Text(agent.error, fontSize = 11.sp, color = ErrorText, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        if (state.busy == agent.id) Spinner(Modifier.size(14.dp), strokeWidth = 1.5.dp)
                        agent.methods.forEach { m -> TextButton(onClick = { model.login(agent, m) }, enabled = state.busy == null) { Text(if (agent.methods.size > 1) m.name else "로그인", fontSize = 12.sp) } }
                        if (agent.logout && agent.state == "authenticated") TextButton(onClick = { leaving = agent }, enabled = state.busy == null) { Text("로그아웃", fontSize = 12.sp, color = ErrorText) }
                    }
                    if (s.api >= 7) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (agent.isolated) {
                            TextButton(onClick = { editing = agent }) { Text("이름", fontSize = 12.sp) }
                            TextButton(onClick = { deleting = agent }) { Text("삭제", fontSize = 12.sp, color = ErrorText) }
                        }
                        TextButton(onClick = { model.useAccount(agent) }, enabled = agent.state == "authenticated" && agent.id != selected) {
                            Text(if (agent.id == selected) "현재 선택" else "이 계정 사용", fontSize = 12.sp)
                        }
                    }
                }
            }
            Text("로그인은 PC 터미널에서 에이전트의 로그인 명령으로 진행돼요. 주소가 나오면 휴대폰에서 열고, 코드를 터미널에 붙여 넣거나 웹에 입력하세요. API 키 모델은 모델 선택의 API 모델에서 관리해요.",
                fontSize = 11.sp, color = Muted, lineHeight = 16.sp)
            if (s.api >= 7) Text("같은 PC 사용자로 연결한 기기끼리는 프로필 목록을 공유해요. 한도가 걸려도 다른 사람의 계정으로 자동 전환하지 않습니다.", color = Muted, fontSize = 11.sp, lineHeight = 16.sp)
        }
    }
    if (adding || editing != null) AccountProfileDialog(editing, model) { adding = false; editing = null }
    deleting?.let { agent ->
        ConfirmDialog("${agent.name} 프로필 삭제", "삭제", dismiss = { deleting = null }, confirm = { model.deleteAccount(agent) { deleting = null } }) {
            Text("이 프로필의 대화를 먼저 삭제해야 해요. PC의 로그인 파일과 에이전트 원본 기록은 남습니다. 선택 중인 프로필을 지워도 다른 계정으로 자동 전환하지 않습니다.", fontSize = 13.sp)
        }
    }
    leaving?.let { agent ->
        ConfirmDialog("${agent.name} 로그아웃", "로그아웃", dismiss = { leaving = null }, confirm = { model.logout(agent); leaving = null }) {
            Text(if (agent.isolated) "이 프로필에서 로그아웃합니다. 다른 계정의 로그인은 유지됩니다." else "이 PC의 ${agent.name} 로그인이 풀립니다. Zed·터미널의 ${agent.name}도 다시 로그인해야 해요.", fontSize = 13.sp)
        }
    }
}
