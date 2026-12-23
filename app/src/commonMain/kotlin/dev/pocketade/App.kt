package dev.pocketade

import dev.pocketade.res.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

/** Sheets shown over the current screen. */
private enum class Sheet { None, Folder, Agent, Config, Inbox }

@Composable fun PocketApp(model: WorkspaceModel) {
    val external = LocalUriHandler.current
    var asking by remember { mutableStateOf<AppLink.PcWeb?>(null) }
    val openWeb = remember(external, model) { { target: AppLink.PcWeb -> model.openPcWeb(target) { address -> runCatching { external.openUri(address) }
        .onFailure { model.showError("이 주소를 열 수 있는 브라우저가 없어요.") } } } }
    val links = remember(external, model) { object : UriHandler {
        override fun openUri(uri: String) {
            when (val target = appLink(uri)) {
                is AppLink.PcFile -> model.openFileLink(target.path)
                // A new port asks first: any app on the phone can reach an open tunnel, and a link's text can hide its port.
                is AppLink.PcWeb -> if (model.tunnelOpen(target.port)) openWeb(target) else asking = target
                is AppLink.External -> runCatching { external.openUri(target.uri) }
                    .onFailure { model.showError("이 링크를 열 수 있는 앱이 없어요.") }
                is AppLink.Unsupported -> model.showError(target.message)
            }
        }
    } }
    BoxWithConstraints {
        CompositionLocalProvider(LocalUriHandler provides links, LocalWindowClass provides windowClass(maxWidth, maxHeight)) { PocketWorkspace(model) }
    }
    asking?.let { target ->
        AlertDialog(onDismissRequest = { asking = null }, title = { Text("localhost:${target.port} 열기") }, text = {
            Text("PC의 이 포트로 가는 터널을 열고 휴대폰 브라우저로 엽니다. 터널이 열려 있는 동안에는 휴대폰의 다른 앱도 이 포트에 접속할 수 있어요. 10분 동안 쓰지 않으면 닫혀요.", fontSize = 13.sp)
        }, confirmButton = { TextButton(onClick = { asking = null; openWeb(target) }) { Text("열기") } },
            dismissButton = { TextButton(onClick = { asking = null }) { Text("취소") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PocketWorkspace(model: WorkspaceModel) {
    val s by model.state.collectAsStateWithLifecycle()
    val harness by model.harness.collectAsStateWithLifecycle()
    val live = s.connected || s.reconnecting
    val drawer = rememberDrawerState(DrawerValue.Closed)
    // A wide window keeps the conversation beside an opened tool; a large one keeps the conversation list open too.
    val wide = LocalWindowClass.current != WindowClass.Phone
    val docked = LocalWindowClass.current == WindowClass.Desk
    var sidebar by rememberSaveable { mutableStateOf(true) }
    SideEffect { model.wide = wide }
    // The open conversation's result counts as seen only while its chat is showing, not behind the drawer or another screen.
    val chatShown = live && (wide || s.view == Screen.Chat) && drawer.targetValue == DrawerValue.Closed
    LaunchedEffect(chatShown) { model.showingChat(chatShown) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var sheet by remember { mutableStateOf(Sheet.None) }
    var configId by remember { mutableStateOf("") }
    var connection by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val holder = rememberSaveableStateHolder()
    // Each visit starts the chat fresh (scroll, drafts); drop the previous visit's saved state so the holder does not grow.
    val chatKey = "chat:${s.session?.key ?: "new"}:${s.visit}"
    var previousChat by remember { mutableStateOf(chatKey) }
    LaunchedEffect(chatKey) { if (previousChat != chatKey) { holder.removeState(previousChat); previousChat = chatKey } }
    // The pairing file holds the SSH key; it is small, so a large file is the wrong one.
    val importer = rememberFilePicker(multiple = false) { files ->
        runCatching {
            files.first().open().use { input ->
                val bytes = ByteArray(65537); val size = input.readFully(bytes)
                require(size <= 65536) { "연결 파일이 너무 큽니다." }; model.importPairing(String(bytes, 0, size, Charsets.UTF_8))
            }
        }.onFailure { model.showError(it.message ?: "파일을 읽을 수 없습니다.") }
    }
    val clearInputFocus: () -> Unit = { focus.clearFocus(); keyboard?.hide() }
    // A focused input would pop the keyboard back up on return and push the screen; the draft text stays.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { clearInputFocus() }
    val openFolder: () -> Unit = { clearInputFocus(); sheet = Sheet.Folder; model.browseFolder() }
    val openNotice: (Notice) -> Unit = { notice -> notice.file?.let(model::openSaved) }
    val edge = with(LocalDensity.current) { 24.dp.toPx() }
    val gestureHalfHeight = with(LocalDensity.current) { 100.dp.toPx() }
    BackHandler(enabled = drawer.isOpen || (live && s.view != Screen.Chat)) {
        if (drawer.isOpen) scope.launch { drawer.close() } else model.back()
    }
    SidebarFrame(docked && live, sidebar, drawer, sidebar = {
            Sidebar(s, model, visible = docked || drawer.isOpen || drawer.targetValue == DrawerValue.Open,
                close = { clearInputFocus(); scope.launch { drawer.close() } }, folder = { scope.launch { drawer.close() }; openFolder() })
    }) {
        Box {
        Scaffold(containerColor = Ink, contentWindowInsets = WindowInsets.safeDrawing, topBar = {
            // Opaque from the status bar down: the chat list has been seen drawing past its clip, up through the bar.
            if (live) Column(Modifier.background(Ink).windowInsetsPadding(WindowInsets.statusBars)) {
                Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val chat = wide || s.view == Screen.Chat
                    IconButton(onClick = { if (docked) sidebar = !sidebar else if (chat) { clearInputFocus(); scope.launch { drawer.open() } } else model.back() }) {
                        // Another conversation wants an answer, or has a result not looked at yet.
                        val alert = if (!chat) null else s.sessions.filter { it.key != s.session?.key }.map { s.runState(it) }
                            .filter { it != RunState.Running && it != RunState.None }.minByOrNull { it.ordinal }
                        BadgedBox(badge = { if (alert != null) Badge(containerColor = alert.color) }) {
                            Icon(if (chat) Icons.Outlined.Menu else Icons.Outlined.ArrowBack, if (chat) "모든 대화" + (alert?.let { " · ${it.label}" } ?: "") else "뒤로", Modifier.size(21.dp))
                        }
                    }
                    Column(Modifier.weight(1f).clickable { if (chat) openFolder() }) {
                        Text(s.title(if (wide) Screen.Chat else s.view, harness), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        if (s.reconnecting) Text("PC에 다시 연결하는 중…", color = Warning, fontSize = 10.sp, maxLines = 1)
                    }
                    if (chat) IconButton(onClick = { clearInputFocus(); sheet = Sheet.Inbox }) {
                        BadgedBox(badge = { if (s.inboxUnread > 0) Badge(containerColor = Accent) }) {
                            Icon(Icons.Outlined.Notifications, if (s.inboxUnread > 0) "알림 · 새 알림 ${s.inboxUnread}개" else "알림", Modifier.size(21.dp))
                        }
                    }
                    if (chat) GlyphButton(Res.drawable.ic_code, "코드 열기") { model.showView(Screen.Files) }
                    if (wide) GlyphButton(Res.drawable.ic_diff, "변경 사항") { model.showView(Screen.Changes) }
                    if (wide) GlyphButton(Res.drawable.ic_terminal, "터미널") { model.showView(Screen.Terminal) }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Outlined.MoreVert, "도구 메뉴", Modifier.size(21.dp)) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("변경 사항") }, leadingIcon = { Glyph(Res.drawable.ic_diff) }, onClick = { menu = false; model.showView(Screen.Changes) })
                            DropdownMenuItem(text = { Text("터미널") }, leadingIcon = { Glyph(Res.drawable.ic_terminal) }, onClick = { menu = false; model.showView(Screen.Terminal) })
                            DropdownMenuItem(text = { Text("스킬 · 하네스") }, leadingIcon = { Icon(Icons.Outlined.Build, null) }, onClick = { menu = false; model.openHarness() })
                            DropdownMenuItem(text = { Text("계정") }, leadingIcon = { Icon(Icons.Outlined.Person, null) }, onClick = { menu = false; model.openAccounts() })
                            DropdownMenuItem(text = { Text("폴더 열기") }, leadingIcon = { Glyph(Res.drawable.ic_folder) }, onClick = { menu = false; openFolder() })
                            DropdownMenuItem(text = { Text("새 대화") }, leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { menu = false; model.newConversation() })
                            DropdownMenuItem(text = { Text("새로고침") }, leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, onClick = { menu = false; model.refresh() })
                            DropdownMenuItem(text = { Text("PC 연결 · ${s.host}") }, leadingIcon = { Icon(Icons.Outlined.Info, null) }, onClick = { menu = false; connection = true })
                        }
                    }
                    Box(Modifier.padding(end = 8.dp).size(5.dp).background(if (s.connected) Accent else Warning, RoundedCornerShape(50)))
                }
                // Reconnecting shows inside the bar, so the screen below does not move.
                if (s.reconnecting) LinearProgressIndicator(Modifier.fillMaxWidth().height(1.dp), color = Warning, trackColor = Line) else HorizontalDivider(color = Line)
            }
        }) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).edgeSwipeExclusion { coordinates ->
                val middle = coordinates.size.height / 2f
                if (s.connected) Rect(0f, (middle - gestureHalfHeight).coerceAtLeast(0f), edge, (middle + gestureHalfHeight).coerceAtMost(coordinates.size.height.toFloat())) else Rect.Zero
            }.pointerInput(drawer.isOpen, s.connected, docked) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (s.connected && !docked && !drawer.isOpen && down.position.x < edge) {
                        var movement = 0f
                        do {
                            val event = awaitPointerEvent(); val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            movement += change.positionChange().x
                            if (movement > edge * 2) { change.consume(); clearInputFocus(); scope.launch { drawer.open() }; break }
                        } while (change.pressed)
                    }
                }
            }) {
                s.error?.let { ErrorBanner(it, model) }
                if (live) StatusStrip(s, model, openNotice)
                if (!live) ConnectScreen(s, { importer() }, { model.connect() })
                else Panes(s.view, s.title(s.view, harness), model::back) { view -> when (view) {
                    Screen.Files -> FilesScreen(s, model)
                    Screen.Changes -> ChangesScreen(s, model)
                    Screen.Terminal -> TerminalsScreen(s, model)
                    Screen.Thread -> ActivityScreen(model)
                    Screen.Harness -> HarnessScreen(s, model)
                    Screen.Chat -> holder.SaveableStateProvider(chatKey) {
                        ChatScreen(s, model,
                            agent = { clearInputFocus(); sheet = Sheet.Agent; model.prepareModels(); model.loadProfiles() },
                            config = { id -> clearInputFocus(); configId = id; sheet = Sheet.Config },
                            folder = openFolder)
                    }
                } }
            }
        }
        // Covers the navigation bar for the same reason as the top bar.
        if (live) Spacer(Modifier.align(Alignment.BottomCenter).fillMaxWidth().windowInsetsBottomHeight(WindowInsets.navigationBars).background(Ink))
        }
    }
    if (live) when (sheet) {
        Sheet.Folder -> FolderSheet(s, model, dismiss = { sheet = Sheet.None })
        Sheet.Agent -> AgentSheet(s, model, dismiss = { sheet = Sheet.None })
        Sheet.Config -> ConfigSheet(s, model, configId, dismiss = { sheet = Sheet.None })
        Sheet.Inbox -> InboxSheet(s, model, dismiss = { sheet = Sheet.None })
        Sheet.None -> {}
    }
    if (live) s.accounts?.let { AccountsSheet(it, model) }
    if (live) s.handoff?.takeUnless { it.preparing }?.let { HandoffDialog(it, model) }
    if (live) s.viewer?.let { FileViewer(s, it, model, openNotice) }
    if (connection) AlertDialog(onDismissRequest = { connection = false }, title = { Text(s.host.ifBlank { "내 PC" }) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.address, color = Muted, fontSize = 13.sp)
            Text("AI와 셸은 PC에서 실행됩니다. Zed에서는 Pocket 공유 에이전트로 같은 대화를 열 수 있어요.", fontSize = 13.sp)
            TextButton(onClick = { connection = false; importer() }) { Text("PC 연결 파일 가져오기") }
            TextButton(onClick = { connection = false; model.forget() }) { Text("이 기기의 연결 정보 지우기", color = ErrorText) }
        }
    }, confirmButton = { TextButton(onClick = { connection = false; model.disconnect() }) { Text("연결 끊기") } }, dismissButton = { TextButton(onClick = { connection = false }) { Text("닫기") } })
}
