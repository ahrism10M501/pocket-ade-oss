package dev.pocketade

import dev.pocketade.res.*

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONArray
import org.json.JSONObject

@Composable fun ChatScreen(s: UiState, model: WorkspaceModel, agent: () -> Unit, config: (String) -> Unit, folder: () -> Unit) {
    val chat by model.chat.collectAsStateWithLifecycle()
    val history by model.steps.collectAsStateWithLifecycle()
    var contextOpen by rememberSaveable { mutableStateOf(false) }
    val picker = rememberFilePicker { model.attach(it) }
    val list = rememberLazyListState()
    var anchored by rememberSaveable { mutableStateOf(false) }
    var follow by rememberSaveable { mutableStateOf(true) }
    var autoScrolling by remember { mutableStateOf(false) }
    val latest by rememberUpdatedState(chat)
    // A new conversation gets its agent session right away, so model, effort and mode can be chosen before the first message.
    LaunchedEffect(s.session == null, s.agent, s.project?.path) { if (s.session == null && s.project != null) model.prepareModels() }
    LaunchedEffect(Unit) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.distinctUntilChanged().collect { (moving, canForward) ->
            if (moving && !autoScrolling) follow = !canForward
        }
    }
    LaunchedEffect(Unit) {
        snapshotFlow { Triple(list.firstVisibleItemIndex, list.isScrollInProgress, anchored) }.distinctUntilChanged().collect { (index, moving, ready) ->
            if (index == 0 && moving && ready && latest.hasMore && !latest.loadingOlder) model.loadOlder()
        }
    }
    // While following, keep the bottom pinned when the last turn grows without new text, e.g. its thought wheel sliding in.
    LaunchedEffect(Unit) {
        snapshotFlow { list.canScrollForward }.distinctUntilChanged().collect { more ->
            if (more && follow && anchored && !autoScrolling && !list.isScrollInProgress) {
                autoScrolling = true
                try { list.scrollBy(list.layoutInfo.viewportSize.height.toFloat()) } finally { autoScrolling = false }
            }
        }
    }
    LaunchedEffect(chat.loading, chat.turns.lastOrNull()?.id, chat.turns.lastOrNull()?.answer?.length, s.working, follow) {
        if (!chat.loading && chat.turns.isNotEmpty() && (!anchored || follow)) {
            autoScrolling = true
            try {
                val last = chat.turns.lastIndex + if (chat.hasMore) 1 else 0
                // Streaming text arrives many times a second. Jumping to the turn's top and back each time made it shake,
                // so once the last turn is on screen only scroll down by what it grew.
                val onScreen = anchored && list.layoutInfo.visibleItemsInfo.any { it.index == last }
                if (!onScreen) list.scrollToItem(last)
                withFrameNanos { }
                val layout = list.layoutInfo
                val item = layout.visibleItemsInfo.lastOrNull()
                val below = if (item == null) 0 else item.offset + item.size - (layout.viewportEndOffset - layout.afterContentPadding)
                if (below > 0) list.scrollBy(below.toFloat())
                anchored = true
            } finally { autoScrolling = false }
        }
    }
    val info = s.agentInfo()
    // Images in messages load from the PC; relative paths start at the conversation folder.
    val base = s.session?.cwd ?: s.project?.path ?: "/"
    val pcFiles = remember(base) { PcFiles(base, model::cachedFile, model::view) }
    Column(Modifier.fillMaxSize().imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            if (chat.loading) Spinner(Modifier.align(Alignment.Center).size(22.dp), strokeWidth = 2.dp)
            else if (chat.turns.isEmpty()) Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("무엇을 이어갈까요?", fontSize = 21.sp, fontWeight = FontWeight.Medium)
                Text(s.project?.path ?: "폴더를 선택하세요", fontSize = 11.sp, color = Muted, maxLines = 2,
                    modifier = Modifier.padding(top = 10.dp).clickable(onClick = folder))
            } else LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
                if (chat.hasMore) item(key = "older") {
                    TextButton(onClick = { model.loadOlder() }, enabled = !chat.loadingOlder, modifier = Modifier.fillMaxWidth()) {
                        Text(if (chat.loadingOlder) "이전 대화 불러오는 중…" else "이전 대화 불러오기", color = Muted, fontSize = 11.sp)
                    }
                }
                items(chat.turns, key = { "turn:${it.id}" }) { turn ->
                    val active = s.working && turn.id == chat.turns.lastOrNull()?.id
                    Column(Modifier.fillMaxWidth()) {
                        if (turn.user.isNotBlank()) Surface(color = Panel, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp)) {
                                CompositionLocalProvider(LocalPcFiles provides pcFiles) {
                                    Markdown(turn.user)
                                    TurnAttachments(turn, s.session?.cwd, model)
                                }
                            }
                        }
                        // Question, then the work (wheel and thread link), then the agent's final answer.
                        var wheel = false
                        if (turn.activities > 0 || active || turn.report != null) {
                            wheel = TurnPalette(turn, active, chat.permissions.firstOrNull().takeIf { active },
                                history.turns[turn.id].orEmpty().takeIf { history.key == s.session?.key && history.epoch == chat.epoch }.orEmpty(),
                                inspect = { model.loadSteps(turn.id) },
                                openThread = { model.openActivity(turn.id, it) }, changes = { model.showView(Screen.Changes) })
                        }
                        if (turn.activities > 0 || active) {
                            Row(Modifier.padding(top = 8.dp).clickable { model.openActivity(turn.id) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (active) Spinner(Modifier.size(11.dp), strokeWidth = 1.5.dp)
                                else Glyph(Res.drawable.ic_diff, modifier = Modifier.size(13.dp), tint = Muted)
                                Text("  ${if (active) "작업 중" else "작업 기록"} · ${turn.activities}개${if (turn.files.isNotEmpty()) " · 파일 ${turn.files.size}개" else ""}", color = Muted, fontSize = 11.sp)
                                Icon(Icons.Outlined.KeyboardArrowRight, "작업 스레드 열기", Modifier.size(15.dp), tint = Muted)
                            }
                        }
                        // While the wheel is up, the latest message is only an in-between report; the chat waits for the final one.
                        if (turn.answer.isNotBlank() && !(wheel && active && !turn.complete)) {
                            Row(Modifier.padding(top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                AgentIcon(info.engine, Modifier.size(16.dp))
                                Text(s.session?.model?.ifBlank { info.name } ?: info.name, fontSize = 10.sp, color = Muted, modifier = Modifier.padding(start = 7.dp))
                            }
                            CompositionLocalProvider(LocalPcFiles provides pcFiles) { Markdown(turn.answer) }
                        }
                        turn.error?.takeIf { it.isNotBlank() }?.let { Text(it, color = ErrorText, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp)) }
                    }
                }
            }
            if (!follow && chat.turns.isNotEmpty()) SmallFloatingActionButton(onClick = { follow = true }, modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp), containerColor = Line) {
                Icon(Icons.Outlined.KeyboardArrowDown, "최신 메시지로", tint = Accent)
            }
        }
        // Opaque, and drawn after the list: the list has been seen drawing past its clip, through these controls.
        Column(Modifier.fillMaxWidth().background(Ink)) {
            chat.permissions.forEach { if (it.optString("type") == "question") QuestionCard(it, model) else PermissionCard(it, model) }
            HorizontalDivider(color = Line)
            SessionControls(s, agent, config, folder, chat, { contextOpen = true })
            if (s.attachments.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                s.attachments.forEach { file ->
                    Row(Modifier.height(28.dp).clip(RoundedCornerShape(14.dp)).background(Panel).clickable { model.view(file.path) }.padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Glyph(Res.drawable.ic_file, modifier = Modifier.size(13.dp), tint = if (file.image) Accent else Muted)
                        Text(file.name, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp).padding(start = 5.dp))
                        IconButton(onClick = { model.removeAttachment(file) }, modifier = Modifier.size(28.dp)) { Icon(Icons.Outlined.Close, "${file.name} 첨부 빼기", Modifier.size(14.dp), tint = Muted) }
                    }
                }
            }
            // Text set from outside (a picked command, an inserted path) puts the cursor at its end.
            var field by remember { mutableStateOf(TextFieldValue(s.prompt, TextRange(s.prompt.length))) }
            LaunchedEffect(s.promptEdit) { if (field.text != s.prompt) field = TextFieldValue(s.prompt, TextRange(s.prompt.length)) }
            val submit = { if (!model.runLocal(s.prompt, agent)) model.send() }
            val ready = (s.prompt.isNotBlank() || s.attachments.isNotEmpty()) && !s.modelLoading && s.transfer == null
            // With a keyboard attached, a conversation is ready to type into as soon as it opens.
            val focus = remember { FocusRequester() }
            val keys = hardKeyboard()
            LaunchedEffect(keys) { if (keys) focus.requestFocus() }
            val enter = remember { HardEnter() }
            enter.lineBreak = {
                val at = field.selection.min
                val text = field.text.replaceRange(at, field.selection.max, "\n")
                field = TextFieldValue(text, TextRange(at + 1)); model.prompt(text)
            }
            val pickCommand: (SlashCommand) -> Unit = { c ->
                when {
                    c.local && c.name == "usage" -> { model.setPrompt(c.token); model.send() }
                    c.local -> model.runLocal(c.token, agent)
                    else -> model.setPrompt(c.token + " ")
                }
            }
            CommandPopup(s.prompt, model, pickCommand)
            Row(Modifier.fillMaxWidth().padding(start = 2.dp, end = 6.dp, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
                GlyphButton(Res.drawable.ic_upload, "휴대폰 파일 첨부", enabled = s.transfer == null) { picker() }
                OutlinedTextField(value = field, onValueChange = { next ->
                        val sent = enter.take(field, next)
                        field = sent ?: next; model.prompt(field.text)
                        // While suggestions show, Enter picks the first, as a tap would. A command typed out in full runs as typed.
                        val suggestion = if (sent == null) null else typedCommand(field.text)?.let { typed ->
                            matchCommands(typed, model.localCommands(), model.commands.value.commands).firstOrNull()?.takeIf { it.token != typed }
                        }
                        if (suggestion != null) pickCommand(suggestion)
                        else if (sent != null && !s.working && (field.text.isNotBlank() || s.attachments.isNotEmpty()) && !s.modelLoading && s.transfer == null) {
                            if (!model.runLocal(field.text, agent)) model.send()
                        }
                    }, placeholder = { Text("메시지 · / 명령", fontSize = 14.sp) },
                    maxLines = 5, textStyle = LocalTextStyle.current.copy(fontSize = 14.sp), shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).focusRequester(focus).watchEnter(enter),
                    colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Line, focusedBorderColor = Accent))
                IconButton(onClick = { if (s.working) model.cancel() else submit() }, enabled = s.working || ready, modifier = Modifier.padding(bottom = 3.dp)) {
                    if (s.working) Box(Modifier.size(14.dp).background(Accent, RoundedCornerShape(2.dp))) else Icon(Icons.Outlined.Send, "메시지 보내기", tint = if (s.prompt.isBlank() && s.attachments.isEmpty()) Muted else Accent)
                }
            }
        }
    }
    if (contextOpen) ContextDialog(s, chat, model) { contextOpen = false }
}

/** Agent/model, reasoning effort, permission and mode as separate chips; each opens its own picker. */
@Composable private fun SessionControls(s: UiState, agent: () -> Unit, config: (String) -> Unit, folder: () -> Unit,
    chat: ChatState, context: () -> Unit) {
    val configs = chat.configs
    val info = s.agentInfo()
    val modelConfig = configs.firstOrNull { it.kind == ConfigKind.Model }
    Row(Modifier.fillMaxWidth().height(38.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).clipToBounds()) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                ControlChip(modelConfig?.label ?: s.session?.model?.ifBlank { null } ?: info.name, leading = { AgentIcon(info.engine, Modifier.size(13.dp)) }, onClick = agent)
                configs.filter { it.kind != ConfigKind.Model && it.choices.isNotEmpty() }.sortedBy { it.kind }.forEach { c ->
                    ControlChip("${c.title} · ${c.label}") { config(c.id) }
                }
                if (s.modelLoading) Spinner(Modifier.size(12.dp), strokeWidth = 1.5.dp)
            }
        }
        if (s.api >= 6 && s.session != null) TextButton(onClick = context, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(if (s.handoff?.preparing == true) "인계문 작성 중" else if (chat.compaction == "in_progress") "대화 정리 중"
                else chat.context?.let { "컨텍스트 ${it.percent}%" } ?: "이어가기",
                color = if ((chat.context?.fraction ?: 0f) >= .85f) Warning else Muted, fontSize = 10.sp)
        }
        else Text(s.project?.name ?: "폴더", color = Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 96.dp).background(Ink).clickable(onClick = folder).padding(horizontal = 10.dp, vertical = 8.dp))
    }
}

@Composable private fun ControlChip(text: String, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.height(26.dp).background(Panel, RoundedCornerShape(13.dp)).clickable(onClick = onClick).padding(start = 9.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        if (leading != null) { leading(); Spacer(Modifier.width(5.dp)) }
        Text(text, fontSize = 11.sp, color = Paper, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp))
        Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(14.dp), tint = Muted)
    }
}

/** Generic approval names get short Korean labels. Specific ones (Claude plan modes, Codex scopes such as
 *  "for this session" vs "in the future", an Antigravity question's choices) stay as the agent wrote them,
 *  so no two buttons look alike. */
private val genericApprovals = mapOf(
    "allow" to "이번만 허용", "allow once" to "이번만 허용", "yes" to "이번만 허용", "yes, proceed" to "이번만 허용", "yes, just this once" to "이번만 허용", "approve" to "이번만 허용",
    "always allow" to "항상 허용", "allow always" to "항상 허용",
    "reject" to "거절", "reject once" to "거절", "deny" to "거절", "no" to "거절", "decline" to "거절",
    "always reject" to "항상 거절", "reject always" to "항상 거절", "always deny" to "항상 거절")

internal fun optionLabel(rawName: String, kind: String): String {
    val name = rawName.trim()
    val byKind = when (kind) { "allow_once" -> "이번만 허용"; "allow_always" -> "항상 허용"; "reject_once" -> "거절"; "reject_always" -> "항상 거절"; else -> null }
    // A generic name is shown by its kind, so an always-allow option named "Allow" can't read as allow-once.
    genericApprovals[name.lowercase().trimEnd('.')]?.let { return byKind ?: it }
    return name.ifEmpty { byKind ?: "선택" }
}

private val BIDI_CONTROLS = Regex("[\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069]")
/** Bidi controls can make a command read differently from what runs (Trojan Source); an approval shows them as codes. */
fun approvalText(title: String): String = BIDI_CONTROLS.replace(title) { "<U+%04X>".format(it.value[0].code) }

/** Every option the agent offers (once, always, reject) is shown; nothing is approved implicitly. */
@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PermissionCard(permission: JSONObject, model: WorkspaceModel) {
    val id = permission.getString("id")
    val order = listOf("allow_once", "allow_always", "reject_once", "reject_always")
    val options = permission.optJSONArray("options")?.objects().orEmpty().sortedBy { order.indexOf(it.optString("kind")).let { i -> if (i < 0) 9 else i } }
    val labels = options.map { optionLabel(it.optString("name"), it.optString("kind")) }
    val decline = options.none { it.optString("kind").startsWith("reject") }
    // Long or many choices (plan approval, an agent's question) read better as a list than as a row.
    val list = options.size > 3 || labels.any { it.length > 14 }
    Surface(color = Panel, border = BorderStroke(1.dp, Warning), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
        Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
            // All of it: a cut-off command could hide what runs after the visible part. The card scrolls, buttons last.
            Text(approvalText(permission.optJSONObject("toolCall")?.optString("title")?.ifBlank { null } ?: "실행 승인"), fontSize = 12.sp, color = Warning)
            if (list) {
                options.forEachIndexed { i, option ->
                    TextButton(onClick = { model.resolvePermission(id, option.getString("optionId")) }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                        Text(labels[i], color = if (option.optString("kind").startsWith("reject")) Muted else Accent, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    }
                }
                if (decline) TextButton(onClick = { model.resolvePermission(id, null) }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)) {
                    Text("거절", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                }
            } else FlowRow(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (decline) TextButton(onClick = { model.resolvePermission(id, null) }) { Text("거절", color = Muted) }
                options.forEachIndexed { i, option ->
                    TextButton(onClick = { model.resolvePermission(id, option.getString("optionId")) }) {
                        Text(labels[i], color = if (option.optString("kind").startsWith("reject")) Muted else Accent, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

private fun Any?.blankAnswer() = this == null || (this is String && isBlank()) || (this is List<*> && isEmpty())

private fun defaultAnswer(field: JSONObject): Any? {
    val value = field.opt("default")
    return when (field.optString("type")) {
        "boolean" -> value as? Boolean ?: false
        "multi" -> (value as? JSONArray)?.strings()
        "number", "integer" -> (value as? Number)?.toString()
        else -> value as? String
    }
}

private fun answersJson(fields: List<JSONObject>, answers: Map<String, Any>) = JSONObject().apply {
    fields.forEach { field ->
        val key = field.getString("id")
        when (val value = answers[key]) {
            is List<*> -> if (value.isNotEmpty()) put(key, JSONArray(value))
            is Boolean -> put(key, value)
            // Numbers are typed as text; the PC checks the range and type.
            is String -> if (value.isNotBlank()) put(key, if (field.optString("type") in setOf("number", "integer")) value.trim().toDoubleOrNull() ?: value else value)
        }
    }
}

/** An agent's question (Claude AskUserQuestion, Codex request_user_input): choices, multi-select and text. */
@Composable private fun QuestionCard(question: JSONObject, model: WorkspaceModel) {
    val id = question.getString("id")
    val fields = remember(id) { question.optJSONArray("fields")?.objects().orEmpty() }
    val answers = remember(id) { mutableStateMapOf<String, Any>().apply { fields.forEach { f -> defaultAnswer(f)?.let { put(f.getString("id"), it) } } } }
    val missing = fields.any { it.optBoolean("required") && answers[it.getString("id")].blankAnswer() }
    Surface(color = Panel, border = BorderStroke(1.dp, Accent), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
        Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("질문", fontSize = 10.sp, color = Accent)
            question.optString("message").takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 13.sp) }
            fields.forEach { QuestionField(it, answers) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { model.answerQuestion(id, "decline") }) { Text("답하지 않기", color = Muted, fontSize = 13.sp) }
                Button(onClick = { model.answerQuestion(id, "accept", answersJson(fields, answers)) }, enabled = !missing, shape = RoundedCornerShape(8.dp)) { Text("보내기", fontSize = 13.sp) }
            }
        }
    }
}

@Composable private fun QuestionField(field: JSONObject, answers: SnapshotStateMap<String, Any>) {
    val key = field.getString("id"); val type = field.optString("type")
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        field.optString("title").takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 12.sp, fontWeight = FontWeight.Medium) }
        field.optString("description").takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 11.sp, color = Muted) }
        when (type) {
            "choice", "multi" -> field.optJSONArray("options")?.objects().orEmpty().forEach { option ->
                val value = option.getString("value")
                @Suppress("UNCHECKED_CAST") val chosen = (answers[key] as? List<String>).orEmpty()
                val picked = if (type == "multi") value in chosen else answers[key] == value
                val row = Modifier.fillMaxWidth().background(if (picked) Line else Color.Transparent, RoundedCornerShape(6.dp))
                Row((if (type == "multi") row.toggleable(picked, role = Role.Checkbox) { answers[key] = if (it) chosen + value else chosen - value }
                     else row.selectable(picked, role = Role.RadioButton) { answers[key] = value }).padding(horizontal = 6.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (type == "multi") Checkbox(picked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Accent, uncheckedColor = Muted, checkmarkColor = Ink))
                    else RadioButton(picked, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = Accent, unselectedColor = Muted))
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(option.optString("label"), fontSize = 13.sp)
                        option.optString("description").takeIf { it.isNotBlank() }?.let { Text(it, fontSize = 11.sp, color = Muted) }
                    }
                }
            }
            "boolean" -> Switch(answers[key] == true, onCheckedChange = { answers[key] = it }, colors = SwitchDefaults.colors(checkedTrackColor = Accent))
            else -> {
                val number = type in setOf("number", "integer"); val secret = field.optBoolean("secret")
                OutlinedTextField(value = answers[key] as? String ?: "", onValueChange = { answers[key] = it }, singleLine = number || secret, maxLines = 4,
                    placeholder = { Text(if (number) "숫자" else "직접 입력", fontSize = 13.sp) }, textStyle = LocalTextStyle.current.copy(fontSize = 14.sp),
                    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = when { number -> KeyboardType.Decimal; secret -> KeyboardType.Password; else -> KeyboardType.Text }),
                    shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Line, focusedBorderColor = Accent))
            }
        }
    }
}

@Composable fun ActivityScreen(model: WorkspaceModel) {
    val thread by model.thread.collectAsStateWithLifecycle()
    val list = rememberLazyListState()
    // Opened from a status-toast step: start at the item where that step begins, once.
    var focused by remember(thread.turnId, thread.focus) { mutableStateOf(false) }
    LaunchedEffect(thread.loading, thread.focus) {
        val at = thread.items.indexOfFirst { it.id == thread.focus }
        if (!thread.loading && !focused && at >= 0) { list.scrollToItem(at); focused = true }
    }
    if (thread.loading) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Spinner(Modifier.size(22.dp), strokeWidth = 2.dp) }
    else LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (thread.items.isEmpty()) item { Text("아직 기록이 없어요.", color = Muted, fontSize = 12.sp) }
        items(thread.items, key = { "${it.kind}:${it.id}" }) { item ->
            var expanded by remember(item.id) { mutableStateOf(false) }
            Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(7.dp))
                .then(if (item.id == thread.focus) Modifier.border(1.dp, Accent.copy(alpha = .5f), RoundedCornerShape(7.dp)) else Modifier)
                .clickable { expanded = !expanded }.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(when (item.kind) { "thought" -> "생각"; "progress" -> "진행"; "plan" -> "계획"; else -> if (item.status == "completed") "✓" else if (item.status == "failed") "!" else "·" }, color = if (item.status == "failed") ErrorText else Muted, fontSize = 10.sp, modifier = Modifier.width(28.dp))
                    Text(item.title, fontSize = 12.sp, maxLines = if (expanded) 8 else 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (item.textLength > 0) Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown, "세부 기록", Modifier.size(17.dp), tint = Muted)
                }
                // Prose (thoughts, progress, plans) is Markdown; tool input/output stays literal.
                // The list comes without text; opening an item loads it.
                if (expanded && item.cut) {
                    LaunchedEffect(item.key) { model.loadActivityItem(item) }
                    Text("불러오는 중… · 다시 시도 ›", color = Muted, fontSize = 11.sp,
                        modifier = Modifier.padding(top = 8.dp).clickable { model.loadActivityItem(item) }.padding(vertical = 4.dp))
                } else if (expanded && item.text.isNotBlank()) {
                    if (item.kind in setOf("thought", "progress", "plan")) Markdown(item.text, Modifier.padding(top = 12.dp)) else MessageText(item.text, Modifier.padding(top = 12.dp))
                }
            }
        }
    }
}

/** Files sent with a message: photos as thumbnails, the rest by name. A tap opens them. */
@Composable private fun TurnAttachments(turn: Turn, cwd: String?, model: WorkspaceModel) {
    if (turn.attachments.isEmpty()) return
    // Older PC services send names only; phone attachments always live in the conversation's .pocket-attachments.
    val files = turn.attachments.mapIndexed { i, name -> name to (turn.attachmentPaths.getOrNull(i)?.ifBlank { null } ?: cwd?.let { "$it/.pocket-attachments/$name" }) }
    val (images, others) = files.partition { (name, path) -> path != null && viewKind(name) == ViewKind.Image }
    if (images.isNotEmpty()) Row(Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        images.forEach { (name, path) -> PcImage(path!!, name, thumbnail = 88.dp) }
    }
    others.forEach { (name, path) ->
        Row(Modifier.padding(top = 6.dp).then(if (path != null) Modifier.clickable { model.view(path) } else Modifier).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Glyph(Res.drawable.ic_file, modifier = Modifier.size(13.dp), tint = Muted)
            Text(name, fontSize = 11.sp, color = if (path != null) Paper else Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 6.dp))
        }
    }
}
