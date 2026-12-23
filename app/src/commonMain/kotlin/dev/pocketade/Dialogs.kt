package dev.pocketade

import dev.pocketade.res.*

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun FolderSheet(s: UiState, model: WorkspaceModel, dismiss: () -> Unit) {
    val f = s.folder
    var address by remember { mutableStateOf(f.path) }
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(f.path) { address = f.path }
    val open: (String) -> Unit = { path -> typing = false; model.browseFolder(path) }
    // Fully expanded, so the sheet grows above the keyboard while a path is typed.
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Panel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        // IME padding sits outside the height cap so the keyboard does not eat the list.
        val suggesting = typing && address != f.path && address.isNotBlank()
        Column(Modifier.fillMaxWidth().imePadding().heightIn(max = 640.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("PC 폴더", fontSize = 19.sp, modifier = Modifier.weight(1f))
                val pinned = f.path in s.favorites
                GlyphButton(if (pinned) Res.drawable.ic_star else Res.drawable.ic_star_outline, if (pinned) "즐겨찾기 해제" else "즐겨찾기", tint = if (pinned) Warning else Muted) { model.toggleFavorite(f.path) }
                TextButton(onClick = { model.hiddenFiles(!f.showHidden) }) { Text(if (f.showHidden) "숨김 표시 중" else "숨김 파일", fontSize = 11.sp, color = Muted) }
                IconButton(onClick = { f.parent?.let(open) }, enabled = f.parent != null) { Icon(Icons.Outlined.KeyboardArrowUp, "상위 폴더") }
            }
            Breadcrumbs(f.path, s.roots, Modifier.fillMaxWidth().padding(horizontal = 10.dp), onOpen = open)
            OutlinedTextField(value = address, onValueChange = { address = it; typing = true; model.completeFolder(it) }, singleLine = true,
                textStyle = LocalTextStyle.current.copy(fontSize = 12.sp), placeholder = { Text("경로 또는 폴더 이름", fontSize = 12.sp) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).onFocusChanged { if (!it.isFocused) typing = false },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onGo = { (f.suggestions.firstOrNull()?.path?.takeIf { typing && !address.endsWith("/") } ?: address).let(open) }),
                trailingIcon = { IconButton(onClick = { open(address) }) { Icon(Icons.Outlined.KeyboardArrowRight, "경로 열기") } })
            val quick = remember(s.favorites, s.recentProjects, s.roots) { (s.favorites + s.roots + s.recentProjects).distinct() }
            if (!suggesting) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                quick.forEach { path ->
                    val star = path in s.favorites
                    Pill(path.substringAfterLast('/').ifBlank { "/" }, selected = path == f.path,
                        leading = if (star) ({ Glyph(Res.drawable.ic_star, null, Modifier.size(12.dp), Warning) }) else null,
                        onLongClick = { model.toggleFavorite(path) }) { open(path) }
                }
            }
            HorizontalDivider(color = Line, modifier = Modifier.padding(top = if (suggesting) 8.dp else 0.dp))
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().heightIn(min = 80.dp)) {
                if (suggesting) {
                    items(f.suggestions, key = { "s:" + it.path }) { entry ->
                        Row(Modifier.fillMaxWidth().clickable { open(entry.path) }.padding(horizontal = 18.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Search, null, Modifier.size(16.dp), tint = Muted)
                            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                Text(entry.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(entry.path, fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.StartEllipsis)
                            }
                        }
                    }
                    if (f.suggestions.isEmpty()) item { Text("일치하는 폴더가 없어요. 입력 후 → 를 눌러 직접 열 수 있어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp)) }
                } else {
                    items(f.entries, key = { it.path }) { folder ->
                        Row(Modifier.fillMaxWidth().clickable { open(folder.path) }.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Glyph(Res.drawable.ic_folder, tint = Muted)
                            Text(folder.name, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 12.dp))
                            Icon(Icons.Outlined.KeyboardArrowRight, null, Modifier.size(17.dp), tint = Muted)
                        }
                    }
                    if (f.entries.isEmpty()) item { Text("하위 폴더가 없어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp)) }
                }
            }
            if (!suggesting) Button(onClick = { model.chooseFolder(); dismiss() }, enabled = f.path.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(14.dp).height(46.dp)) { Text("이 폴더에서 작업") }
        }
    }
}

/** Agent and model. API profiles appear next to the installed agents; another agent starts a new conversation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun AgentSheet(s: UiState, model: WorkspaceModel, dismiss: () -> Unit) {
    val chat by model.chat.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Profile?>(null) }
    var creating by remember { mutableStateOf(false) }
    val modelConfig = chat.configs.firstOrNull { it.kind == ConfigKind.Model }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Panel) {
        Column(Modifier.fillMaxWidth().heightIn(max = 640.dp)) {
            Text("에이전트와 모델", fontSize = 20.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                s.agents.forEach { agent ->
                    FilterChip(selected = s.agent == agent.id, enabled = !s.modelLoading && !s.working,
                        onClick = { model.selectAgent(agent.id) }, label = { Text(agent.name, fontSize = 12.sp) }, leadingIcon = { AgentIcon(agent.engine, Modifier.size(16.dp)) })
                }
            }
            Text(if (s.working) "응답 중에는 이 대화의 모델·설정만 바꿀 수 있어요. 에이전트에 따라 바로 또는 다음 응답부터 적용돼요." else "다른 에이전트를 선택하면 새 대화로 열립니다.", fontSize = 11.sp, color = Muted, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp))
            if (s.api >= 7) TextButton(onClick = { dismiss(); model.openAccounts() }, modifier = Modifier.padding(horizontal = 10.dp)) { Text("계정 프로필 관리", fontSize = 12.sp) }
            HorizontalDivider(color = Line)
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), contentPadding = PaddingValues(bottom = 20.dp)) {
                if (s.modelLoading && modelConfig == null) item {
                    Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spinner(Modifier.size(16.dp), strokeWidth = 2.dp); Text("  선택 가능한 모델을 가져오는 중…", fontSize = 12.sp, color = Muted)
                    }
                } else if (modelConfig == null) item {
                    Text("현재 에이전트가 변경 가능한 모델 목록을 제공하지 않았어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp))
                } else choiceItems(modelConfig, s.modelLoading) { model.configure(modelConfig, it); dismiss() }
                item(key = "api-title") { Text("API 모델", color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 18.dp, top = 22.dp, bottom = 6.dp)) }
                items(s.profiles, key = { "profile:" + it.id }) { p ->
                    Row(Modifier.fillMaxWidth().clickable(enabled = !s.working) { model.selectAgent(p.id) }.padding(start = 18.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        AgentIcon(p.engine, Modifier.size(16.dp))
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(p.name, fontSize = 13.sp)
                            Text(listOf(engineName(p.engine), p.model, p.baseUrl.removePrefix("https://")).filter { it.isNotBlank() }.joinToString(" · "), fontSize = 10.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (s.agent == p.id) Icon(Icons.Outlined.Check, "선택됨", Modifier.size(18.dp), tint = Accent)
                        IconButton(onClick = { editing = p }) { Icon(Icons.Outlined.Edit, "${p.name} 수정", Modifier.size(17.dp), tint = Muted) }
                    }
                }
                item(key = "api-add") {
                    Row(Modifier.fillMaxWidth().clickable { creating = true }.padding(horizontal = 18.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(18.dp), tint = Accent)
                        Text("API 키로 모델 추가", fontSize = 13.sp, color = Accent, modifier = Modifier.padding(start = 10.dp))
                    }
                }
            }
        }
    }
    if (creating || editing != null) ProfileDialog(editing, model, dismiss = { creating = false; editing = null })
}

/** One session setting (effort, permission, mode, …) with the agent's descriptions. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ConfigSheet(s: UiState, model: WorkspaceModel, configId: String, dismiss: () -> Unit) {
    val chat by model.chat.collectAsStateWithLifecycle()
    val config = chat.configs.firstOrNull { it.id == configId }
    ModalBottomSheet(onDismissRequest = dismiss, containerColor = Panel) {
        Column(Modifier.fillMaxWidth().heightIn(max = 620.dp)) {
            Text(config?.let { "${it.title}${if (it.kind == ConfigKind.Other) "" else " · ${it.name}"}" } ?: "설정", fontSize = 19.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp))
            if (config?.kind == ConfigKind.Permission) Text("에이전트가 승인 없이 할 수 있는 범위입니다. 승인 요청은 항상 화면에 표시됩니다.", fontSize = 11.sp, color = Muted, modifier = Modifier.padding(horizontal = 18.dp))
            HorizontalDivider(color = Line, modifier = Modifier.padding(top = 8.dp))
            LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth(), contentPadding = PaddingValues(bottom = 20.dp)) {
                if (config == null) item { Text("이 대화에서는 설정을 바꿀 수 없어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp)) }
                else choiceItems(config, s.modelLoading) { model.configure(config, it); dismiss() }
            }
        }
    }
}

private fun LazyListScope.choiceItems(config: Config, disabled: Boolean, choose: (String) -> Unit) {
    var group = ""
    for (choice in config.choices) {
        if (choice.group.isNotBlank() && choice.group != group) {
            group = choice.group
            item(key = "${config.id}:group:$group") { Text(group, color = Muted, fontSize = 11.sp, modifier = Modifier.padding(start = 18.dp, top = 14.dp, bottom = 2.dp)) }
        }
        item(key = "${config.id}:${choice.value}") {
            Row(Modifier.fillMaxWidth().clickable(enabled = !disabled) { choose(choice.value) }.padding(horizontal = 18.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(choice.name, fontSize = 13.sp)
                    if (choice.description.isNotBlank()) Text(choice.description, fontSize = 10.sp, color = Muted, lineHeight = 14.sp, modifier = Modifier.padding(top = 2.dp))
                }
                if (choice.value == config.value) Icon(Icons.Outlined.Check, "선택됨", Modifier.size(18.dp), tint = Accent)
            }
        }
    }
}

/** API endpoint, model id and key for an installed engine. The key is stored only on the PC. */
@Composable fun ProfileDialog(profile: Profile?, model: WorkspaceModel, dismiss: () -> Unit) {
    var name by remember { mutableStateOf(profile?.name ?: "") }
    var engine by remember { mutableStateOf(profile?.engine ?: "claude") }
    var url by remember { mutableStateOf(profile?.baseUrl ?: "") }
    var modelId by remember { mutableStateOf(profile?.model ?: "") }
    var key by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    val field = Modifier.fillMaxWidth()
    AlertDialog(onDismissRequest = dismiss, title = { Text(if (profile == null) "API 모델 추가" else "API 모델 수정") }, text = {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("claude", "codex").forEach { e ->
                    FilterChip(selected = engine == e, onClick = { engine = e }, label = { Text("${engineName(e)} 엔진", fontSize = 12.sp) }, leadingIcon = { AgentIcon(e, Modifier.size(15.dp)) })
                }
            }
            Text(if (engine == "claude") "Anthropic API 또는 Anthropic 호환 주소(GLM, Kimi, DeepSeek 등)를 Claude 에이전트로 실행합니다."
                 else "OpenAI Responses API 호환 주소를 Codex 에이전트로 실행합니다. 비우면 OpenAI 기본 주소입니다.", fontSize = 11.sp, color = Muted, lineHeight = 15.sp)
            OutlinedTextField(name, { name = it }, field, singleLine = true, label = { Text("표시 이름") })
            OutlinedTextField(url, { url = it }, field, singleLine = true, label = { Text("API 주소 (선택)") },
                placeholder = { Text(if (engine == "claude") "https://api.anthropic.com" else "https://api.openai.com/v1", fontSize = 12.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            OutlinedTextField(modelId, { modelId = it }, field, singleLine = true, label = { Text("모델 ID" + if (engine == "claude") " (호환 주소는 필수)" else " (선택)") },
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
            OutlinedTextField(key, { key = it }, field, singleLine = true, label = { Text("API 키") }, visualTransformation = PasswordVisualTransformation(),
                placeholder = { Text(if (profile != null) "그대로 두려면 비워 두세요 (${profile.keyHint})" else "", fontSize = 12.sp) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
            Text("키는 PC의 비공개 상태 폴더에만 저장되고 휴대폰에는 남지 않아요.", fontSize = 10.sp, color = Muted)
            if (profile != null) TextButton(onClick = { confirmDelete = true }) { Text("이 API 모델 삭제", color = ErrorText) }
        }
    }, confirmButton = {
        TextButton(onClick = { model.saveProfile(profile?.id, name.trim(), engine, url.trim(), modelId.trim(), key.trim(), dismiss) },
            enabled = name.isNotBlank() && (profile != null || key.isNotBlank())) { Text("저장") }
    }, dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
    if (confirmDelete && profile != null) ConfirmDialog("${profile.name} 삭제", "삭제", dismiss = { confirmDelete = false }, confirm = { confirmDelete = false; model.deleteProfile(profile.id, dismiss) }) {
        Text("저장된 키를 지웁니다. 이 모델로 나눈 대화는 ${engineName(profile.engine)} 대화로 남아요.")
    }
}
