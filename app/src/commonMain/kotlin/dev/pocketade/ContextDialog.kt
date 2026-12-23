package dev.pocketade

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat

@Composable fun ContextDialog(s: UiState, chat: ChatState, model: WorkspaceModel, close: () -> Unit) {
    val commands by model.commands.collectAsStateWithLifecycle()
    LaunchedEffect(s.session?.key) { model.contextCommands() }
    val canCompact = commands.key == s.session?.key && commands.commands.any { it.name == "compact" && !it.local }
    val idle = !s.working && s.connected && s.handoff == null && !chat.loading
    AlertDialog(onDismissRequest = close, title = { Text("컨텍스트 · 이어가기", fontSize = 18.sp) }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val usage = chat.context
            if (usage == null) Text("아직 컨텍스트 사용량을 받지 못했어요. 값을 받으면 이곳에 표시합니다.", fontSize = 13.sp, color = Muted)
            else {
                Text("${usage.percent}% 사용 중", fontSize = 22.sp, color = if (usage.fraction >= .85f) Warning else Accent)
                LinearProgressIndicator(progress = { usage.fraction }, modifier = Modifier.fillMaxWidth(), color = if (usage.fraction >= .85f) Warning else Accent, trackColor = Line)
                val format = NumberFormat.getIntegerInstance()
                Text("${format.format(usage.used)} / ${format.format(usage.size)} 토큰 · 에이전트가 알려준 최신값", fontSize = 11.sp, color = Muted)
                Text(when { usage.fraction >= .95f -> "컨텍스트가 거의 찼어요. 대화를 정리하거나 필요한 정보만 새 세션으로 넘기는 것을 권합니다."
                    usage.fraction >= .85f -> "대화가 길어졌어요. 지금까지의 결정을 정리하고 새 세션으로 이어갈 시점입니다."
                    usage.fraction >= .7f -> "대화가 길어지고 있어요. 작업의 한 단락이 끝나면 정리해 두세요."
                    else -> "현재 대화에서 계속 작업할 여유가 있어요." }, fontSize = 13.sp)
            }
            when (chat.compaction) {
                "in_progress" -> Text("에이전트가 대화를 정리하고 있어요.", fontSize = 12.sp, color = Accent)
                "completed" -> Text("최근 대화 정리가 완료됐어요.", fontSize = 12.sp, color = Muted)
                "failed" -> Text("최근 대화 정리가 실패했어요. 다시 시도하거나 새 세션으로 이어갈 수 있어요.", fontSize = 12.sp, color = Warning)
                "cancelled" -> Text("최근 대화 정리가 중지됐어요.", fontSize = 12.sp, color = Muted)
            }
            OutlinedButton(onClick = { close(); model.compact() }, enabled = idle && canCompact, modifier = Modifier.fillMaxWidth()) { Text("현재 대화 정리 · /compact") }
            if (!canCompact) Text("이 세션에서 /compact를 사용할 수 없으면 새 세션으로 이어가세요.", color = Muted, fontSize = 11.sp)
            HorizontalDivider(color = Line)
            Text("새 세션으로 이어가기", fontSize = 14.sp)
            Text("현재 에이전트가 목표·결정·남은 작업을 짧은 인계문으로 작성합니다. 내용을 확인하고 고친 뒤 같은 폴더와 모델의 새 세션에서 시작할 수 있어요.", fontSize = 12.sp, color = Muted)
            Button(onClick = { close(); model.prepareHandoff() }, enabled = idle && chat.turns.isNotEmpty(), modifier = Modifier.fillMaxWidth()) { Text("인계문 준비") }
            if (s.working) Text("현재 작업이 끝나면 사용할 수 있어요.", color = Muted, fontSize = 11.sp)
        }
    }, confirmButton = { TextButton(onClick = close) { Text("닫기") } })
}

@Composable fun HandoffDialog(handoff: HandoffState, model: WorkspaceModel) {
    var text by remember(handoff.source.key, handoff.turnId) { mutableStateOf(handoff.text) }
    AlertDialog(onDismissRequest = { if (!handoff.starting) model.dismissHandoff() }, title = { Text("새 세션으로 이어가기", fontSize = 18.sp) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("필요한 정보가 빠지지 않았는지 확인해 주세요. 기존 대화는 목록에 남아 있어요.", color = Muted, fontSize = 12.sp)
            Text(handoff.source.cwd, color = Muted, fontSize = 10.sp, maxLines = 2)
            OutlinedTextField(text, { text = it }, enabled = !handoff.starting, modifier = Modifier.fillMaxWidth(),
                minLines = 5, maxLines = 12, textStyle = LocalTextStyle.current.copy(fontSize = 12.sp), label = { Text("다음 세션에 넘길 인계문") })
            if (handoff.starting) Row { Spinner(Modifier.size(14.dp)); Text("  새 세션을 시작하고 있어요…", color = Muted, fontSize = 12.sp) }
        }
    }, confirmButton = { TextButton(onClick = { model.startHandoff(text) }, enabled = !handoff.starting && text.isNotBlank()) { Text("새 세션에서 시작") } },
        dismissButton = { TextButton(onClick = model::dismissHandoff, enabled = !handoff.starting) { Text("나중에") } })
}
