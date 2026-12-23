package dev.pocketade

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Skills and the rest of each agent's harness, for every project (전역) or the open one (이 프로젝트).
 * Switches write each agent's own setting; skills added here are kept in a manifest and linked like `uv sync`.
 */
@Composable fun HarnessScreen(s: UiState, model: WorkspaceModel) {
    val h by model.harness.collectAsStateWithLifecycle()
    h.doc?.let { DocView(it); return }
    val inv = h.inventory
    var query by rememberSaveable { mutableStateOf("") }
    var adding by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<SkillRow?>(null) }
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().height(46.dp).padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("이 프로젝트", selected = !h.global) { model.harnessScope(false) }
            Pill("전역", selected = h.global) { model.harnessScope(true) }
            Spacer(Modifier.weight(1f))
            if (h.loading || h.busy) Spinner(Modifier.size(14.dp), strokeWidth = 1.5.dp)
            IconButton(onClick = { adding = true }, enabled = !h.busy) { Icon(Icons.Outlined.Add, "스킬 추가", tint = Accent) }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "하네스 메뉴", Modifier.size(19.dp)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("동기화") }, leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, enabled = !h.busy, onClick = { menu = false; model.syncHarness(false) })
                    DropdownMenuItem(text = { Text("Git 스킬 최신으로") }, enabled = !h.busy, onClick = { menu = false; model.syncHarness(true) })
                    DropdownMenuItem(text = { Text("목록 새로고침") }, onClick = { menu = false; model.refreshHarness() })
                }
            }
        }
        val scopeLine = if (h.global) "모든 프로젝트 · 설정은 각 에이전트의 사용자 설정에, 추가한 스킬은 PC 서비스의 global.toml에 기록돼요."
            else "${inv?.project ?: s.project?.path ?: "폴더를 선택하세요"} · ${if (inv?.manifest == true) ".pocket/harness.toml" else "바꾸면 .pocket/harness.toml이 생겨요"}"
        Text(scopeLine, fontSize = 10.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 14.dp))
        inv?.error?.takeIf { it.isNotBlank() && !h.global }?.let { Text(it, fontSize = 11.sp, color = ErrorText, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) }
        if (!h.global && inv != null) Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("전역 스킬", fontSize = 11.sp, color = Muted)
            Pill("모두 사용", selected = inv.globalSkills != "none") { if (inv.globalSkills == "none") model.globalSkillsMode(false) }
            Pill("켠 것만", selected = inv.globalSkills == "none") { if (inv.globalSkills != "none") model.globalSkillsMode(true) }
        }
        OutlinedTextField(value = query, onValueChange = { query = it }, placeholder = { Text("스킬·하네스 검색", fontSize = 12.sp) }, singleLine = true,
            leadingIcon = { Icon(Icons.Outlined.Search, null, Modifier.size(17.dp)) }, textStyle = LocalTextStyle.current.copy(fontSize = 13.sp), shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Line, focusedBorderColor = Accent))
        HorizontalDivider(color = Line, modifier = Modifier.padding(top = 6.dp))
        if (inv == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { if (h.loading) Spinner(Modifier.size(22.dp), strokeWidth = 2.dp) }
        else {
            fun matches(vararg text: String) = query.isBlank() || text.any { it.contains(query, ignoreCase = true) }
            fun shown(items: List<HarnessItem>) = items.filter { (h.global == (it.scope == "global")) && matches(it.title, it.detail) }
            val skills = inv.skills.filter { matches(it.name, it.description) }
            LazyColumn(Modifier.weight(1f)) {
                if (!h.global) {
                    section("이 프로젝트의 스킬")
                    val own = skills.filter { it.scope == "project" }
                    items(own, key = { "p:" + it.name }) { row -> SkillLine(row, inv, global = false, model) { detail = row } }
                    if (own.isEmpty()) note("프로젝트 전용 스킬이 없어요. + 로 폴더나 Git 저장소의 스킬을 추가하면 Claude는 .claude/skills, Codex는 .agents/skills에 연결돼요.")
                }
                section(if (h.global) "전역 스킬" else "전역 스킬 · 이 프로젝트에서")
                val shared = skills.filter { it.scope == "global" }
                items(shared, key = { "g:" + it.name }) { row -> SkillLine(row, inv, h.global, model) { detail = row } }
                if (shared.isEmpty()) note(if (query.isBlank()) "설치된 전역 스킬이 없어요." else "검색 결과가 없어요.")
                val plugins = inv.plugins.filter { p -> matches(p.title, p.description, *p.skills.map { it.first }.toTypedArray()) }
                if (plugins.isNotEmpty()) {
                    section("Claude 플러그인")
                    items(plugins, key = { "plugin:" + it.name }) { p -> PluginLine(p, h.global, model) }
                }
                harnessItems("지침 파일", shown(inv.instructions)) { model.openDoc(it.title, it.path) }
                harnessItems("서브에이전트", shown(inv.subagents)) { model.openDoc(it.title, it.path) }
                harnessItems("MCP 서버", shown(inv.mcp), null)
                harnessItems("훅", shown(inv.hooks), null)
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
    if (adding) AddSkillDialog(h.global, model) { adding = false }
    detail?.let { row -> SkillDetail(inv?.skills?.find { it.name == row.name && it.scope == row.scope } ?: row, h.global, model) { detail = null } }
}

private fun LazyListScope.section(title: String) = item(key = "section:$title") {
    Text(title, fontSize = 11.sp, color = Accent, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 4.dp))
}

private fun LazyListScope.note(text: String) = item(key = "note:$text") {
    Text(text, fontSize = 11.sp, color = Muted, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
}

private fun LazyListScope.harnessItems(title: String, list: List<HarnessItem>, open: ((HarnessItem) -> Unit)?) {
    if (list.isEmpty()) return
    section(title)
    items(list, key = { "$title:${it.agent}:${it.path}:${it.title}" }) { item ->
        Row(Modifier.fillMaxWidth().let { m -> if (open != null) m.clickable { open(item) } else m }.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            AgentIcon(item.agent, Modifier.size(14.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(item.title, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.detail.isNotBlank()) Text(item.detail, fontSize = 10.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (open != null) Icon(Icons.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp), tint = Muted)
        }
    }
}

private fun stateColor(value: String) = when (value) { "on" -> Accent; "off" -> Muted; else -> Warning }

/** One skill: its name, what it does, and one chip per agent that loads it (or could). */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun SkillLine(row: SkillRow, inv: Inventory, global: Boolean, model: WorkspaceModel, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(row.name, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (row.managed != null) Text(if (row.managed.git) "Pocket · Git" else "Pocket", fontSize = 9.sp, color = Warning,
                modifier = Modifier.padding(start = 6.dp).background(Ink, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp))
        }
        if (row.description.isNotBlank()) Text(row.description, fontSize = 11.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp, modifier = Modifier.padding(top = 2.dp))
        FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            inv.agents.filter { it.id in row.agents || it.install }.forEach { agent -> AgentChip(row, agent, global, model) }
        }
    }
    HorizontalDivider(Modifier.padding(start = 14.dp), color = Line)
}

@Composable private fun AgentChip(row: SkillRow, agent: HarnessAgent, global: Boolean, model: WorkspaceModel) {
    val info = row.agents[agent.id]
    var open by remember { mutableStateOf(false) }
    // A global skill seen from a project shows what the agent actually loads there.
    val value = when { info == null -> null; !info.installed -> "pending"; !global && row.scope == "global" -> info.here; else -> info.state }
    Box {
        Row(Modifier.height(26.dp).background(if (value == null) Color.Transparent else Ink, RoundedCornerShape(13.dp)).clickable { open = true }.padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AgentIcon(agent.id, Modifier.size(12.dp))
            Text(when (value) { null -> " + ${agent.name}"; "pending" -> " 동기화 대기"; else -> " ${stateLabel(value)}" }, fontSize = 11.sp,
                color = when (value) { null -> Muted; "pending" -> Warning; else -> stateColor(value) })
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Text(agent.name, fontSize = 11.sp, color = Muted, modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
            when {
                // From a project, a global skill this agent lacks is installed for it in this project only.
                value == null -> DropdownMenuItem(text = { Text(if (global || row.scope == "project") "${agent.name}에 설치" else "이 프로젝트의 ${agent.name}에만 설치") },
                    leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { open = false; model.installSkill(row, agent.id, true) })
                value == "pending" -> DropdownMenuItem(text = { Text("지금 동기화") }, onClick = { open = false; model.syncHarness(false) })
                agent.switches.isEmpty() -> Text("이 에이전트의 스킬은 아직 켜고 끌 수 없어요.", fontSize = 12.sp, color = Muted, modifier = Modifier.widthIn(max = 260.dp).padding(horizontal = 14.dp, vertical = 8.dp))
                !global && row.scope == "global" && !agent.projectSwitch -> Text(agent.note, fontSize = 12.sp, color = Muted, lineHeight = 17.sp, modifier = Modifier.widthIn(max = 280.dp).padding(horizontal = 14.dp, vertical = 8.dp))
                else -> agent.switches.forEach { option ->
                    DropdownMenuItem(text = { Text(stateLabel(option), color = if (option == value) Accent else Paper) },
                        leadingIcon = { if (option == value) Icon(Icons.Outlined.Check, null, tint = Accent) else Spacer(Modifier.size(24.dp)) },
                        onClick = { open = false; if (option != value) model.switchSkill(row, agent.id, option) })
                }
            }
            if (value != null && value != "pending" && agent.install && (global || row.scope == "project") && (row.managed != null || info?.linked == true)) {
                HorizontalDivider(color = Line)
                DropdownMenuItem(text = { Text("${agent.name}에서 제거", color = ErrorText) }, onClick = { open = false; model.installSkill(row, agent.id, false) })
            }
        }
    }
}

@Composable private fun PluginLine(p: PluginRow, global: Boolean, model: WorkspaceModel) {
    val on = (if (global) p.state else p.here) == "on"
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(p.title + if (p.version.isNotBlank()) "  ${p.version}" else "", fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (p.description.isNotBlank()) Text(p.description, fontSize = 11.sp, color = Muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (p.skills.isNotEmpty()) Text(p.skills.joinToString(" · ") { it.first }, fontSize = 10.sp, color = Muted, fontFamily = FontFamily.Monospace, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Switch(on, onCheckedChange = { model.switchPlugin(p, it) }, colors = SwitchDefaults.colors(checkedTrackColor = Accent))
    }
    HorizontalDivider(Modifier.padding(start = 14.dp), color = Line)
}

@Composable private fun SkillDetail(row: SkillRow, global: Boolean, model: WorkspaceModel, dismiss: () -> Unit) {
    var removing by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = dismiss, title = { Text(row.name, fontSize = 18.sp) }, text = {
        Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(if (row.scope == "project") "이 프로젝트의 스킬" else "전역 스킬", fontSize = 11.sp, color = Muted)
            row.managed?.let { m -> Text("Pocket 관리 · ${m.source}${if (m.rev.isNotBlank()) " @ ${m.rev}" else ""}", fontSize = 11.sp, color = Warning) }
            if (row.description.isNotBlank()) Text(row.description, fontSize = 13.sp, lineHeight = 19.sp)
            row.agents.values.filter { it.installed }.forEach { a ->
                Column {
                    Text("${engineName(a.id)} · ${stateLabel(if (!global && row.scope == "global") a.here else a.state)}", fontSize = 11.sp)
                    SelectionContainer { Text(a.path + if (a.linked) " (링크)" else "", fontSize = 10.sp, color = Muted, fontFamily = FontFamily.Monospace) }
                }
            }
        }
    }, confirmButton = {
        Row {
            if (row.managed != null) TextButton(onClick = { removing = true }) { Text("빼기", color = ErrorText) }
            if (row.file.isNotBlank()) TextButton(onClick = { dismiss(); model.openDoc(row.name, row.file) }) { Text("SKILL.md 보기") }
        }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("닫기") } })
    if (removing) ConfirmDialog("${row.name} 빼기", "빼기", dismiss = { removing = false }, confirm = { removing = false; dismiss(); model.removeSkill(row) }) {
        Text("매니페스트에서 빼고 Pocket이 만든 링크를 지워요. 원본 폴더는 그대로 남아요.", fontSize = 13.sp)
    }
}

/** A folder, a git URL, or a GitHub folder link copied from the browser (…/tree/main/skills/x). */
@Composable private fun AddSkillDialog(global: Boolean, model: WorkspaceModel, dismiss: () -> Unit) {
    var source by remember { mutableStateOf("") }
    var subdir by remember { mutableStateOf("") }
    var rev by remember { mutableStateOf("") }
    var agents by remember { mutableStateOf(setOf("claude", "codex")) }
    val git = Regex("^(https://|ssh://|git@)").containsMatchIn(source.trim()) || source.trim().endsWith(".git")
    val folderLink = source.contains("/tree/") || source.contains("/blob/")
    AlertDialog(onDismissRequest = dismiss, title = { Text(if (global) "전역 스킬 추가" else "이 프로젝트에 스킬 추가") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(source, { source = it }, singleLine = true, label = { Text("폴더 경로 또는 Git 주소") },
                placeholder = { Text("~/workspace/x/skills/y · https://github.com/…/tree/main/skills/y", fontSize = 11.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false), textStyle = LocalTextStyle.current.copy(fontSize = 13.sp, fontFamily = FontFamily.Monospace))
            if (git && !folderLink) {
                OutlinedTextField(subdir, { subdir = it }, singleLine = true, label = { Text("저장소 안 폴더 (선택)") }, textStyle = LocalTextStyle.current.copy(fontSize = 13.sp, fontFamily = FontFamily.Monospace))
                OutlinedTextField(rev, { rev = it }, singleLine = true, label = { Text("브랜치·태그·커밋 (선택)") }, textStyle = LocalTextStyle.current.copy(fontSize = 13.sp, fontFamily = FontFamily.Monospace))
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("claude", "codex").forEach { id ->
                    Pill(engineName(id), selected = id in agents, leading = { AgentIcon(id, Modifier.size(12.dp)) }) { agents = if (id in agents) agents - id else agents + id }
                }
            }
            Text(if (git) "PC가 저장소를 받아 커밋을 잠금 파일(harness.lock)에 기록해요. 동기화해도 같은 버전을 쓰고, 메뉴의 ‘Git 스킬 최신으로’로 올려요."
                else "폴더를 그대로 링크해요. 원본을 고치면 바로 반영돼요. 허용한 작업 폴더 안의 경로만 쓸 수 있어요.", fontSize = 11.sp, color = Muted, lineHeight = 16.sp)
        }
    }, confirmButton = {
        TextButton(onClick = { model.addSkill(source.trim(), subdir.trim(), rev.trim(), agents.toList(), dismiss) }, enabled = source.isNotBlank() && agents.isNotEmpty()) { Text("추가") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}

@Composable private fun DocView(doc: HarnessDoc) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp)) {
        SelectionContainer { Text(doc.path, fontSize = 10.sp, color = Muted, fontFamily = FontFamily.Monospace) }
        Markdown(doc.content.removePrefix("\uFEFF").let { text -> if (text.startsWith("---")) text.substringAfter("\n---", text).trimStart('-', '\n') else text },
            Modifier.padding(top = 12.dp))
    }
}
