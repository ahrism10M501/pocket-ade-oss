package dev.pocketade

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** The PC daemon's RPC level this app needs. Keep in sync with server/common.py API_VERSION. */
const val REQUIRED_API = 3

enum class Screen { Chat, Files, Changes, Terminal, Thread, Harness }

data class Project(val path: String) { val name get() = path.substringAfterLast('/') }
/** [finished] is the PC time (epoch seconds) the latest turn ended; 0 if unknown. */
/** [elsewhere] names the PC program (Zed, a terminal CLI) whose turn runs outside Pocket, if one does. */
data class WorkSession(val id: String, val cwd: String, val title: String, val status: String, val agent: String = "codex", val model: String = "", val finished: Double = 0.0, val archived: Boolean = false,
                       /** Where the user filed it in the list: a named group, and the id of the conversation it sits under. */
                       val group: String = "", val parent: String = "", val elsewhere: String = "",
                       /** PC time (epoch seconds) the agent or Pocket last changed it; 0 if unknown. */
                       val updated: Double = 0.0) {
    val key get() = "$agent:$id"
    /** When the user last talked in it, as far as the PC knows: the later of its last change and its last finished turn. */
    val lastActive get() = maxOf(updated, finished)
}
data class AgentInfo(val id: String, val name: String, val engine: String, val custom: Boolean = false, val model: String = "", val accountProfile: Boolean = false)
data class Profile(val id: String, val name: String, val engine: String, val baseUrl: String, val model: String, val keyHint: String)
data class FileEntry(val name: String, val path: String, val directory: Boolean)
data class RevealedFile(val path: String, val visit: Int)
data class OpenFile(val path: String, val text: String, val original: String, val hash: String) { val dirty get() = text != original }
data class Turn(val id: Long, val user: String, val answer: String, val activities: Int, val files: List<String>, val error: String?, val complete: Boolean, val attachments: List<String> = emptyList(),
    val step: Step? = null, val planDone: Int = 0, val planTotal: Int = 0, val report: TurnReport? = null,
    val palette: List<Step> = emptyList(), val paletteCount: Int = 0, val thought: String = "", val thoughtAt: String? = null,
    /** PC paths of [attachments]; empty from older PC services. */
    val attachmentPaths: List<String> = emptyList(), val tokens: TurnTokens? = null)
/** One progress label in a turn (no tool input/output). [at] is the activity item it starts at, if any. */
data class Step(val index: Int, val label: String, val source: String, val at: String?, val text: String = "")
/** Agent-reported prompt usage. Older servers may return estimates with [exact] false. */
data class TurnTokens(val total: Long, val output: Long?, val exact: Boolean,
    val input: Long? = null, val cachedRead: Long? = null, val cachedWrite: Long? = null)
/** Rule-based result of a finished turn. [seconds] is null when the PC has no timing for it. */
data class TurnReport(val seconds: Double?, val edited: Int, val stop: String)
data class StepsState(val key: String = "", val epoch: Long = 0, val turns: Map<Long, List<Step>> = emptyMap())
data class ContextUsage(val used: Long, val size: Long) {
    val fraction get() = (used.toDouble() / size).coerceIn(0.0, 1.0).toFloat()
    val percent get() = (used.toDouble() / size * 100).toInt()
}
data class HandoffState(val source: WorkSession, val turnId: Long = 0, val text: String = "", val preparing: Boolean = true, val starting: Boolean = false)
/** A phone file already copied to the PC, waiting to go out with the next message. */
data class Attachment(val name: String, val path: String, val image: Boolean)
data class Choice(val value: String, val name: String, val group: String = "", val description: String = "")

enum class ConfigKind { Model, Effort, Permission, Mode, Other }
data class Config(val id: String, val name: String, val category: String, val value: String, val choices: List<Choice>) {
    val label get() = choices.find { it.value == value }?.name ?: value
    val kind get() = when {
        category == "model" -> ConfigKind.Model
        category in setOf("thought_level", "reasoning", "reasoning_effort") || listOf("effort", "thought", "reasoning").any { it in id.lowercase() } -> ConfigKind.Effort
        category == "mode" -> ConfigKind.Permission
        category.endsWith("mode") -> ConfigKind.Mode
        else -> ConfigKind.Other
    }
    /** Short chip title shown beside the value, e.g. "추론 · High". */
    val title get() = when (kind) { ConfigKind.Model -> "모델"; ConfigKind.Effort -> "추론"; ConfigKind.Permission -> "권한"; ConfigKind.Mode -> "모드"; ConfigKind.Other -> name }
}
data class ChatState(val turns: List<Turn> = emptyList(), val permissions: List<JSONObject> = emptyList(), val configs: List<Config> = emptyList(), val cursor: Long = 0, val hasMore: Boolean = false, val before: Long = 0, val loading: Boolean = false, val loadingOlder: Boolean = false, val epoch: Long = 0, val commandsVersion: Long = 0,
    val context: ContextUsage? = null, val compaction: String = "")

/** A slash command: the agent's own (its list arrives with the session), or Pocket's ([local]). */
data class SlashCommand(val name: String, val description: String, val hint: String = "", val skill: Boolean = false, val local: Boolean = false) {
    /** Codex mentions skills as `$name`; everything else is `/name`. */
    val token get() = if (name.startsWith("$")) name else "/$name"
}
/** The agent commands of one conversation, refetched when its version moves. */
data class CommandList(val key: String = "", val version: Long = -1, val commands: List<SlashCommand> = emptyList())
data class AuthAccount(val label: String, val email: String, val organization: String, val plan: String)
data class AuthMethod(val id: String, val name: String, val description: String)
data class QuotaWindow(val label: String, val remaining: Float, val resetsAt: String)
data class AccountUsage(val windows: List<QuotaWindow> = emptyList(), val checkedAt: Double = 0.0, val message: String = "사용량 조회 불가")
data class AgentAuth(val id: String, val name: String, val engine: String, val state: String, val accounts: List<AuthAccount>, val methods: List<AuthMethod>, val logout: Boolean, val error: String,
    val isolated: Boolean = false, val usage: AccountUsage = AccountUsage())
data class AccountsState(val loading: Boolean = false, val agents: List<AgentAuth> = emptyList(), val busy: String? = null)

data class SkillAgent(val id: String, val installed: Boolean, val state: String, val here: String, val linked: Boolean, val path: String)
data class Managed(val source: String, val git: Boolean, val rev: String)
data class SkillRow(val name: String, val scope: String, val description: String, val file: String, val managed: Managed?, val agents: Map<String, SkillAgent>)
data class HarnessAgent(val id: String, val name: String, val switches: List<String>, val projectSwitch: Boolean, val install: Boolean, val note: String)
data class PluginRow(val name: String, val title: String, val description: String, val version: String, val state: String, val here: String, val skills: List<Pair<String, String>>)
/** Read-only parts of the harness: instruction files, MCP servers, hooks and subagents. */
data class HarnessItem(val agent: String, val scope: String, val title: String, val detail: String, val path: String)
data class Inventory(val agents: List<HarnessAgent>, val project: String?, val manifest: Boolean, val globalSkills: String, val error: String, val skills: List<SkillRow>,
                     val plugins: List<PluginRow>, val instructions: List<HarnessItem>, val mcp: List<HarnessItem>, val hooks: List<HarnessItem>, val subagents: List<HarnessItem>)
data class HarnessDoc(val title: String, val path: String, val content: String)
data class HarnessState(val global: Boolean = false, val loading: Boolean = false, val busy: Boolean = false, val inventory: Inventory? = null, val doc: HarnessDoc? = null)
data class Shell(val id: String, val name: String, val cwd: String, val exited: Boolean)
data class TerminalState(val id: String? = null, val chunks: List<String> = emptyList(), val epoch: Int = 0)
data class ChangeFile(val path: String, val name: String, val status: String, val added: String, val deleted: String, val directory: Boolean)
/** [textLength] is the whole text's length. The thread list comes without text; an item's text loads when it is opened. */
data class ActivityItem(val id: String, val kind: String, val title: String, val status: String, val text: String, val textLength: Int = text.length) {
    val key get() = "$kind:$id"
    val cut get() = textLength > text.length
}
/** [full] keeps texts already loaded, so the thread's refreshes while the turn runs keep them. */
data class ThreadState(val turnId: Long = 0, val items: List<ActivityItem> = emptyList(), val loading: Boolean = false, val focus: String? = null,
    val full: Map<String, String> = emptyMap())
data class FolderBrowser(val path: String = "", val parent: String? = null, val entries: List<FileEntry> = emptyList(), val showHidden: Boolean = false, val suggestions: List<FileEntry> = emptyList())
data class Transfer(val label: String, val done: Long, val total: Long, val upload: Boolean) { val fraction get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f }
/** [id] tells two notices with the same words apart, so each gets its own time on screen. */
data class Notice(val text: String, val file: SavedFile? = null, val id: Long = System.nanoTime())
/** Newer builds the PC offers: its service code on disk and/or an app APK in artifacts/. */
data class UpdateOffer(val service: String?, val app: String?) {
    val label get() = listOfNotNull(service?.let { "PC 서비스 $it" }, app?.let { "앱 $it" }).joinToString(" · ")
}
data class UiState(
    val paired: Boolean = false, val connecting: Boolean = false, val connected: Boolean = false, val reconnecting: Boolean = false,
    val host: String = "", val address: String = "", val roots: List<String> = emptyList(), val error: String? = null, val notice: Notice? = null,
    val project: Project? = null, val sessions: List<WorkSession> = emptyList(), val session: WorkSession? = null,
    val agents: List<AgentInfo> = emptyList(), val agent: String = "codex", val profiles: List<Profile> = emptyList(),
    val view: Screen = Screen.Chat, val visit: Int = 0,
    val prompt: String = "", val loading: Boolean = false, val working: Boolean = false,
    val directory: String = "", val files: List<FileEntry> = emptyList(), val file: OpenFile? = null, val selection: String = "",
    /** A photo, video or PDF shown full screen over any tab. */
    val viewer: FileView? = null,
    val revealedFile: RevealedFile? = null,
    val folder: FolderBrowser = FolderBrowser(), val recentFolders: List<String> = emptyList(), val favorites: List<String> = emptyList(),
    val branch: String = "", val gitError: String? = null, val changes: List<ChangeFile> = emptyList(),
    val diffPath: String? = null, val diff: String = "", val diffKind: String = "diff", val shells: List<Shell> = emptyList(),
    val modelLoading: Boolean = false, val transfer: Transfer? = null,
    /** [updateHidden]: the banner was closed or timed out; the offer stays startable from the notification list. */
    val serverVersion: String = "", val update: UpdateOffer? = null, val updateHidden: Boolean = false, val updating: Boolean = false,
    /** The notification history, newest first, and how many arrived since the list was last opened. */
    val inbox: List<InboxEntry> = emptyList(), val inboxUnread: Int = 0,
    /** Per conversation key, the latest finished turn the user has looked at. Older results count as seen. */
    val seen: Map<String, Double> = emptyMap(), val seenFloor: Double = 0.0,
    /** Groups ([groupKey]) and conversation keys folded shut in the list. Everything else is open. */
    val folded: Set<String> = emptySet(),
    val handoff: HandoffState? = null,
    val attachments: List<Attachment> = emptyList(), val api: Int = 0,
    /** Moves when the prompt is set from outside the input (a picked command, an inserted path, a send). */
    val promptEdit: Int = 0,
    /** The `/auth` sheet: open when not null. */
    val accounts: AccountsState? = null,
    val accountStatus: Map<String, AgentAuth> = emptyMap(),
    val accountLoading: Set<String> = emptySet(),
) {
    fun agentInfo(id: String = session?.agent ?: agent) = agents.find { it.id == id } ?: AgentInfo(id, engineName(id), id)
    /** Folders worth one tap: recently chosen ones first, then those of recent conversations. */
    val recentProjects get() = (recentFolders + sessions.map { it.cwd }).distinct().take(16)
}

class WorkspaceModel(private val platform: Platform) : ViewModel() {
    private val vault = platform.store
    private val notifier = platform.notifier
    private val _state = MutableStateFlow(UiState(paired = vault.get("pairing") != null))
    val state = _state.asStateFlow()
    private val _chat = MutableStateFlow(ChatState())
    val chat = _chat.asStateFlow()
    private val _terminal = MutableStateFlow(TerminalState())
    val terminal = _terminal.asStateFlow()
    private val _thread = MutableStateFlow(ThreadState())
    val thread = _thread.asStateFlow()
    private val _steps = MutableStateFlow(StepsState())
    val steps = _steps.asStateFlow()
    private val _commands = MutableStateFlow(CommandList())
    val commands = _commands.asStateFlow()
    private val _harness = MutableStateFlow(HarnessState())
    val harness = _harness.asStateFlow()
    private val rpc = SshRpc({ event -> launch { receive(event) } }, { text ->
        viewModelScope.launch {
            // While we mean to stay connected the screen stays as it is and reconnects; only a failed reconnect shows an error.
            _state.update { it.copy(connected = false, connecting = false, reconnecting = wantConnection,
                error = if (foreground && !wantConnection && !_state.value.updating) text else null, transfer = null) }
            // In front (e.g. Wi-Fi to mobile data): try once right away. In the background, wait for onForeground().
            if (foreground && wantConnection) { delay(800); onForeground() }
            reconnectInBackground()
        }
    }, { viewModelScope.launch { keepAwake() } })
    private var foreground = true
    private val transfers = TransferClient(rpc, platform)
    private val updater = platform.updater
    private var refreshJob: Job? = null
    private var draftJob: Job? = null
    private var completeJob: Job? = null
    private var transferJob: Job? = null
    private var viewJob: Job? = null
    private var fileLinkJob: Job? = null
    private val draftLock = Mutex()
    private var refreshing = false
    private var refreshAgain = false
    private var terminalLoading = false
    private var terminalAgain = false
    private var terminalOffset = 0L
    private var sessionGeneration = 0
    private var threadUpdated = 0L
    /** The user wants to stay connected; Android may still close sockets while the app is in the background. */
    private var wantConnection = false
    private val terminalInputs = Channel<Pair<String, String>>(Channel.UNLIMITED)

    init {
        writeTerminals()
        vault.get("pairing")?.let { raw -> runCatching { Pairing.parse(raw) }.getOrNull()?.let { pair ->
            _state.update { it.copy(host = pair.name, address = pair.host) }
        } }
        _state.update { it.copy(recentFolders = savedPaths("recentFolders"), favorites = savedPaths("favorites"), folded = savedPaths("folded").toSet()) }
        restoreSeen()
        restoreInbox()
        viewModelScope.launch { platform.messages.filterNotNull().collect { text -> platform.messages.value = null; _state.update { it.copy(notice = Notice(text)) } } }
    }
    private fun savedPaths(name: String) = vault.get(name)?.let { raw -> runCatching { JSONObject(raw).getJSONArray("paths").strings() }.getOrNull() }.orEmpty()
    private fun savePaths(name: String, paths: List<String>) = vault.put(name, obj("paths" to JSONArray(paths)).toString())
    /** The first run counts everything finished so far as seen, so only new results get flagged. */
    private fun restoreSeen() {
        val saved = vault.get("seen")?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
        val keys = saved?.optJSONObject("keys")?.let { k -> k.keys().asSequence().associateWith { k.getDouble(it) } }.orEmpty()
        _state.update { it.copy(seen = keys, seenFloor = saved?.optDouble("floor", 0.0) ?: (System.currentTimeMillis() / 1000.0)) }
        if (saved == null) saveSeen()
    }
    private fun saveSeen() = _state.value.let { vault.put("seen", obj("floor" to it.seenFloor, "keys" to JSONObject(it.seen)).toString()) }
    /** The UI reports whether the open conversation's chat is on screen (not covered by the drawer or another view). */
    private var chatShown = false
    /** The window shows the conversation beside a tool (set by the UI). */
    var wide = false
    /** A conversation opens with the chat in front. A wide window keeps the terminal beside it; other tools belong to the previous conversation or folder. */
    private fun Screen.besideChat() = if (wide && this == Screen.Terminal) this else Screen.Chat
    fun showingChat(shown: Boolean) { chatShown = shown; markOpenSeen() }
    /** A result counts as seen only while the app is in front with its chat showing, so a drawer or a locked phone keeps it unread. */
    private fun markOpenSeen() {
        if (!foreground || !chatShown || _chat.value.loading) return
        val s = _state.value
        (s.sessions.find { it.key == s.session?.key } ?: s.session)?.let { markSeen(it.key, it.finished); notifier.clear(it.id) }
    }
    /** The user has the conversation's latest result in front of them. Keeps the newest 500; older ones fold into the floor. */
    private fun markSeen(key: String, finished: Double) {
        val s = _state.value
        if (finished <= maxOf(s.seenFloor, s.seen[key] ?: 0.0)) return
        val all = (s.seen + (key to finished)).entries.sortedByDescending { it.value }
        _state.update { it.copy(seen = all.take(500).associate { e -> e.key to e.value }, seenFloor = maxOf(it.seenFloor, all.getOrNull(500)?.value ?: 0.0)) }
        saveSeen()
    }
    /**
     * Every result so far counts as seen, in every folder. Raises the floor to the newest finish the PC reported, not the
     * phone's clock, so a turn that ends later still gets flagged. Clears the result notifications too.
     */
    fun markAllSeen() {
        val s = _state.value
        val newest = s.sessions.maxOfOrNull { it.finished } ?: return
        _state.update { it.copy(seen = it.seen.filterValues { at -> at > newest }, seenFloor = maxOf(it.seenFloor, newest)) }
        saveSeen()
        s.sessions.forEach { if (it.status !in BUSY) notifier.clear(it.id) }
    }
    private fun launch(block: suspend () -> Unit): Job = viewModelScope.launch {
        try { block() } catch (e: CancellationException) { throw e }
        catch (e: NotConnected) {
            // Android dropped the socket (background, network switch). Reconnect quietly when we can;
            // a call racing an ongoing reconnect is simply dropped.
            _chat.update { it.copy(loading = false, loadingOlder = false) }
            _state.update { it.copy(loading = false, modelLoading = false) }
            if (!_state.value.connecting) { if (wantConnection) { if (foreground) onForeground() } else showError(e.message ?: "PC 연결이 끊겼습니다.") }
        }
        catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: "요청을 처리하지 못했습니다.", connecting = false, reconnecting = false, loading = false, modelLoading = false) }
            _chat.update { it.copy(loading = false, loadingOlder = false) }
        }
    }
    fun showError(text: String) { _state.update { it.copy(error = text) } }
    /** With [only], a banner that timed out: clears it unless another one replaced it meanwhile. */
    fun dismissError(only: String? = null) { _state.update { if (only == null || it.error == only) it.copy(error = null) else it } }
    fun dismissNotice(only: Notice? = null) { _state.update { if (only == null || it.notice == only) it.copy(notice = null) else it } }

    // --- Connection -------------------------------------------------------------------

    fun importPairing(raw: String) {
        runCatching { Pairing.parse(raw) }.onSuccess { pair ->
            vault.put("pairing", raw); _state.update { it.copy(paired = true, host = pair.name, address = pair.host) }; connect()
        }.onFailure { showError("연결 파일이 올바르지 않습니다. PC에서 새 연결 파일을 만들어 가져와 주세요.") }
    }
    fun connect(reconnect: Boolean = false) = launch {
        if (_state.value.connecting) return@launch
        val pair = Pairing.parse(vault.get("pairing") ?: error("PC 연결 파일을 가져와 주세요."))
        _state.update { it.copy(connecting = true, reconnecting = reconnect, error = null) }
        rpc.connect(pair)
        // A failure here is reported like any other, so the attempt does not stay "connecting".
        val status = try { rpc.call("status") } catch (e: NotConnected) { throw IllegalStateException("PC 서비스에 연결하지 못했습니다. 다시 시도해 주세요.", e) }
        if (status.optInt("apiVersion") < REQUIRED_API) {
            rpc.close(); error("PC 서비스가 이전 버전입니다. PC에서 `python3 server/pocket_ade.py upgrade`를 실행한 뒤 다시 연결해 주세요.")
        }
        val roots = status.getJSONArray("roots").strings()
        val agents = agentsOf(status)
        val preferred = vault.get("agent") ?: "codex"
        val path = vault.get("project")?.takeIf { saved -> roots.any { saved == it || saved.startsWith("$it/") } } ?: roots.first()
        // Coming back from the background keeps the screen: folder, view, open conversation with its scroll and input.
        val resume = reconnect && _state.value.project?.path?.let { p -> roots.any { p == it || p.startsWith("$it/") } } == true
        wantConnection = true
        val offer = offerOf(status)
        noteVersions(status.optString("version"), offer)
        _state.update {
            val live = it.copy(connected = true, connecting = false, reconnecting = false, api = status.optInt("apiVersion"), host = status.getString("host"), address = pair.host, serverVersion = status.optString("version"), update = offer, updateHidden = false,
                agents = agents, roots = roots)
            if (resume) live else live.copy(agent = if (preferred.startsWith("account-")) preferred else preferred.takeIf { a -> agents.any { x -> x.id == a } } ?: agents.firstOrNull()?.id ?: "codex",
                accountStatus = emptyMap(), accountLoading = emptySet(),
                project = Project(path), directory = path, folder = it.folder.copy(path = path))
        }
        launch { loadSessions(false) }
        if (resume) {
            showView(_state.value.view) // Reloads what the current screen shows and watches again.
            _state.value.session?.let { launch { resumeSession(it) }.join() }
        } else {
            watch(); restoreDraft(path)
            val previousView = _state.value.view
            _state.value.session?.let { openSession(it).join() }
            if (previousView in setOf(Screen.Files, Screen.Changes, Screen.Terminal)) showView(previousView)
        }
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (isActive) { delay(8000); if (_state.value.connected && _state.value.session != null) runCatching { refreshConversation() } }
        }
    }
    private fun agentsOf(status: JSONObject): List<AgentInfo> = status.optJSONArray("agentInfo")?.objects()?.map {
        AgentInfo(it.getString("id"), it.optString("name", engineName(it.getString("id"))), it.optString("engine", it.getString("id")), it.optBoolean("custom"), it.optString("model"), it.optBoolean("accountProfile"))
    } ?: status.getJSONArray("agents").strings().map { AgentInfo(it, engineName(it), it) }
    /** Back in front: restore a connection Android closed in the background, keeping the current screen. */
    fun onBackground() { foreground = false }
    fun onForeground() {
        keepAwake(inFront = true)
        foreground = true
        markOpenSeen()
        val s = _state.value
        if (wantConnection && s.paired && !s.connected && !s.connecting) connect(reconnect = true)
    }
    private suspend fun awaitConnected() {
        if (_state.value.connected) return
        onForeground()
        withTimeoutOrNull(30_000) { state.first { it.connected || !it.connecting } }
        if (!_state.value.connected) error("PC에 다시 연결하지 못했습니다. 연결을 확인해 주세요.")
    }
    fun disconnect() { wantConnection = false; refreshJob?.cancel(); transferJob?.cancel(); rpc.close(); rpc.closeForwards(); _state.update { it.copy(connected = false, connecting = false, loading = false, transfer = null) }; keepAwake() }
    fun forget() {
        disconnect(); listOf("pairing", "project", "draft", "recentFolders", "favorites", "inbox", "serviceVersion", "offerNoted", "folded").forEach(vault::remove)
        _state.value = UiState(); _chat.value = ChatState(); _terminal.value = TerminalState()
    }
    private suspend fun watch() { rpc.call("client.watch", obj("sessionId" to _state.value.session?.id, "terminalId" to _terminal.value.id.takeIf { _state.value.view == Screen.Terminal })) }

    // --- Conversations ----------------------------------------------------------------

    private suspend fun loadSessions(refresh: Boolean) {
        _state.update { it.copy(loading = true) }
        val data = rpc.call("sessions.all", obj("refresh" to refresh))
        val before = _state.value.sessions
        _state.update { it.copy(sessions = data.getJSONArray("sessions").objects().map { j -> j.session() }, loading = false) }
        alert(before, _state.value.sessions)
        markOpenSeen(); openNotifiedSession()
    }
    fun refreshSessions() = launch { loadSessions(true) }
    private fun changeSession(key: String, change: (WorkSession) -> WorkSession) = _state.update { s ->
        s.copy(sessions = s.sessions.map { if (it.key == key) change(it) else it }, session = s.session?.let { if (it.key == key) change(it) else it })
    }
    fun renameSession(session: WorkSession, title: String) = launch {
        val name = rpc.call("sessions.rename", obj("id" to session.id, "title" to title)).optString("title", title)
        changeSession(session.key) { it.copy(title = name) }
    }
    fun archiveSession(session: WorkSession, archived: Boolean) = launch {
        rpc.call("sessions.archive", obj("id" to session.id, "archived" to archived))
        changeSession(session.key) { it.copy(archived = archived) }
    }
    /** Files a conversation under a group and/or another conversation; "" takes it out, null leaves that side alone. */
    fun organizeSession(session: WorkSession, group: String? = null, parent: String? = null) = launch {
        if (_state.value.api < 9) { showError("대화를 묶으려면 먼저 PC 서비스를 업데이트해 주세요."); return@launch }
        val request = obj("id" to session.id).apply { group?.let { put("group", it) }; parent?.let { put("parent", it) } }
        val result = rpc.call("sessions.organize", request)
        changeSession(session.key) { it.copy(group = result.optString("group", it.group), parent = result.optString("parent", it.parent)) }
        // Opening a folded place to show where the conversation went.
        val target = result.optString("parent").ifEmpty { null }?.let { id -> _state.value.sessions.find { it.id == id }?.key } ?: result.optString("group").ifEmpty { null }?.let(::groupKey)
        if (target != null && target in _state.value.folded) toggleFolded(target)
    }
    /** Renames a group everywhere; "" dissolves it and its conversations go back to the top level. */
    fun renameGroup(old: String, new: String) = launch {
        val name = rpc.call("sessions.groups.rename", obj("from" to old, "to" to new)).optString("to", new)
        _state.update { s -> s.copy(sessions = s.sessions.map { if (it.group == old) it.copy(group = name) else it }) }
        if (groupKey(old) in _state.value.folded) { toggleFolded(groupKey(old)); if (name.isNotEmpty()) toggleFolded(groupKey(name)) }
    }
    fun toggleFolded(key: String) {
        val folded = _state.value.folded.let { if (key in it) it - key else it + key }
        _state.update { it.copy(folded = folded) }; savePaths("folded", folded.toList().takeLast(300))
    }
    fun deleteSession(session: WorkSession) = launch {
        rpc.call("sessions.delete", obj("id" to session.id))
        if (_state.value.session?.key == session.key) newConversation()
        _state.update { s -> s.copy(sessions = s.sessions.filter { it.key != session.key }) }
    }
    fun openSession(session: WorkSession) = launch {
        sessionGeneration++; val generation = sessionGeneration; _chat.value = ChatState(loading = true)
        val result = openOnPc(session)
        if (generation != sessionGeneration) return@launch
        _state.update { it.copy(session = session, project = Project(session.cwd), agent = session.agent, view = it.view.besideChat(), visit = it.visit + 1, working = false,
            attachments = if (it.session?.key == session.key) it.attachments else emptyList()) }
        vault.put("project", session.cwd); applyConversation(result, initial = true); markOpenSeen(); watch(); refreshConversation()
    }
    /** After a reconnect: reattach the open conversation and merge what happened meanwhile, without a spinner or a fresh screen. */
    private suspend fun resumeSession(session: WorkSession) {
        val generation = sessionGeneration
        val result = openOnPc(session)
        if (generation != sessionGeneration) return
        applyConversation(result); markOpenSeen(); refreshConversation()
    }
    private suspend fun openOnPc(session: WorkSession) =
        rpc.call("sessions.open", obj("id" to session.id, "cwd" to session.cwd, "agent" to session.agent, "title" to session.title, "view" to "turns"))
    /** Start an empty conversation, optionally in another folder. The draft session is created on demand. */
    fun newConversation(path: String? = null) {
        if (path != null && path != _state.value.project?.path) {
            if (_state.value.file?.dirty == true) { showError("저장하지 않은 파일을 먼저 저장하거나 수정을 버려 주세요."); return }
            useFolder(path)
        }
        sessionGeneration++; _state.update { it.copy(session = null, view = it.view.besideChat(), visit = it.visit + 1, working = false, promptEdit = it.promptEdit + 1, prompt = "", attachments = emptyList()) }
        _chat.value = ChatState(); launch { watch() }
    }
    private suspend fun ensureDraft(agent: String = _state.value.agent) = draftLock.withLock {
        if (_state.value.session != null && _state.value.session!!.agent == agent) return@withLock
        if (_state.value.agents.none { it.id == agent }) error("선택했던 계정 프로필이 없어요. 사이드바에서 사용할 계정을 직접 선택해 주세요.")
        val project = _state.value.project ?: error("작업 폴더를 선택해 주세요.")
        val generation = sessionGeneration
        _state.update { it.copy(modelLoading = true) }
        try {
            val result = rpc.call("sessions.new", obj("cwd" to project.path, "agent" to agent, "draft" to true, "view" to "turns"))
            // The user may have opened another conversation while the agent was starting.
            if (generation != sessionGeneration || _state.value.session != null) return@withLock
            _state.update { it.copy(session = result.session(), agent = agent, working = false, view = it.view.besideChat()) }
            _chat.value = ChatState(); applyConversation(result, initial = true); watch()
        } finally { _state.update { it.copy(modelLoading = false) } }
    }
    fun prepareModels() = launch { ensureDraft() }
    fun selectAgent(agent: String) = launch {
        if (_state.value.agent == agent && _state.value.session != null) return@launch
        sessionGeneration++
        _state.update { it.copy(session = null, agent = agent, working = false) }; vault.put("agent", agent); _chat.value = ChatState(); ensureDraft(agent)
    }
    fun configure(config: Config, value: String) = launch {
        val session = _state.value.session ?: return@launch
        _state.update { it.copy(modelLoading = true) }
        try {
            val result = rpc.call("sessions.configure", obj("id" to session.id, "configId" to config.id, "value" to value))
            if (_state.value.session?.key == session.key) {
                _chat.update { it.copy(configs = result.optJSONArray("configOptions")?.objects().orEmpty().map { j -> j.config() }) }
                _state.update { it.copy(session = it.session?.copy(model = result.optString("model"))) }
            }
        } finally { _state.update { it.copy(modelLoading = false) } }
    }
    /** Sets the input from outside it; the field moves its cursor to the end. */
    fun setPrompt(text: String) { _state.update { it.copy(promptEdit = it.promptEdit + 1, prompt = text) } }
    fun prompt(text: String) {
        _state.update { it.copy(prompt = text) }
        // Quietly: typing must not raise banners. Without the list, Pocket's own commands still show.
        if (text.startsWith("/") || text.startsWith("$")) viewModelScope.launch { runCatching { loadCommands() } }
    }
    private suspend fun loadCommands() {
        val session = _state.value.session ?: return
        val version = _chat.value.commandsVersion
        if (_state.value.api < 5 || (_commands.value.key == session.key && _commands.value.version == version)) return
        _commands.value = CommandList(session.key, version, _commands.value.commands.takeIf { _commands.value.key == session.key }.orEmpty())
        val data = rpc.call("sessions.commands", obj("id" to session.id))
        if (_state.value.session?.key != session.key) return
        _commands.value = CommandList(session.key, data.optLong("version"), data.getJSONArray("commands").objects().map {
            SlashCommand(it.getString("name"), it.optString("description"), it.optString("hint"), it.optBoolean("skill"))
        })
    }
    /** Pocket's commands, shown with the agent's. An agent command of the same name wins. */
    fun localCommands(): List<SlashCommand> {
        val has = _commands.value.commands.map { it.name }.toSet()
        val codex = _state.value.agentInfo().engine == "codex"
        return listOfNotNull(
            SlashCommand("auth", "계정 · 로그인 상태, 로그인과 로그아웃", local = true).takeIf { "auth" !in has },
            SlashCommand("harness", "스킬 · 하네스: 전역과 이 프로젝트에서 켜고 끄기", local = true),
            SlashCommand("skills", "스킬 · 하네스 관리 화면 열기", local = true).takeIf { "skills" !in has },
            SlashCommand("usage", "사용량 · 한도 (Codex의 /status)", local = true).takeIf { codex && "usage" !in has },
            SlashCommand("model", "모델 · 추론 강도 고르기", local = true).takeIf { "model" !in has },
            SlashCommand("new", "새 대화", local = true).takeIf { "new" !in has },
            SlashCommand("clear", "새 대화 (지금 대화는 목록에 남아요)", local = true).takeIf { "clear" !in has })
    }
    /** Runs a Pocket command typed or picked in the input. Returns false for anything meant for the agent. */
    fun runLocal(text: String, openModels: () -> Unit): Boolean {
        val trimmed = text.trim()
        if (!trimmed.startsWith("/")) return false
        if (trimmed == "/model") { setPrompt(""); openModels(); return true } // A bare /model opens the picker.
        val local = localCommands().find { it.name == trimmed.removePrefix("/").substringBefore(' ') } ?: return false
        if (local.name == "usage") return false // Sent to Codex as /status.
        setPrompt("")
        when (local.name) {
            "auth" -> openAccounts()
            "harness", "skills" -> openHarness()
            "new", "clear" -> newConversation()
            "model" -> openModels()
        }
        return true
    }
    fun send() = launch {
        var text = _state.value.prompt.trim(); val files = _state.value.attachments
        if (text.isBlank() && files.isEmpty()) return@launch
        ensureDraft(); val session = _state.value.session ?: return@launch
        if (text.startsWith("/")) runCatching { loadCommands() }
        if (text == "/usage" && localCommands().any { it.name == "usage" }) text = "/status"
        val params = obj("id" to session.id, "text" to text)
        if (files.isNotEmpty()) params.put("attachments", JSONArray(files.map { obj("path" to it.path) }))
        rpc.call("sessions.prompt", params)
        _state.update { it.copy(promptEdit = it.promptEdit + 1, prompt = "", attachments = it.attachments - files.toSet(), working = true) }; refreshConversation(); launch { loadSessions(false) }
    }
    /** Copy phone files into the conversation folder's `.pocket-attachments` (ignored by Git) and attach them to the next message. */
    fun attach(files: List<LocalFile>) {
        val s = _state.value; val cwd = s.session?.cwd ?: s.project?.path ?: return
        if (s.api < 4) { showError("PC 서비스를 업데이트하면 파일을 첨부할 수 있어요."); return }
        if (s.attachments.size + files.size > 10) { showError("첨부는 한 번에 10개까지 보낼 수 있어요."); return }
        runTransfer("첨부", upload = true) { progress ->
            val folder = rpc.call("attachments.folder", obj("cwd" to cwd)).getString("path")
            for (picked in files) {
                val name = transfers.upload(folder, picked, progress)
                val file = Attachment(name, "$folder/$name", mimeOf(name).startsWith("image/"))
                _state.update { it.copy(attachments = it.attachments + file) }
            }
        }
    }
    fun removeAttachment(file: Attachment) { _state.update { it.copy(attachments = it.attachments - file) } }
    fun cancel() = launch { _state.value.session?.let { rpc.call("sessions.cancel", obj("id" to it.id)) } }
    fun resolvePermission(id: String, option: String?) = launch { rpc.call("permissions.resolve", obj("id" to id, "optionId" to option)); refreshConversation() }
    /** Answer an agent's question form; [action] is accept, decline or cancel. */
    fun answerQuestion(id: String, action: String, content: JSONObject = JSONObject()) = launch { rpc.call("questions.answer", obj("id" to id, "action" to action, "content" to content)); refreshConversation() }
    private suspend fun refreshConversation() {
        if (refreshing) { refreshAgain = true; return }; refreshing = true
        try {
            do {
                refreshAgain = false; val session = _state.value.session ?: break
                val result = rpc.call("sessions.get", obj("id" to session.id, "view" to "turns", "after" to _chat.value.cursor))
                if (_state.value.session?.key == session.key) applyConversation(result)
            } while (refreshAgain)
        } finally { refreshing = false }
    }
    private fun applyConversation(j: JSONObject, initial: Boolean = false, older: Boolean = false) {
        if (j.optString("id") != _state.value.session?.id) return
        // The PC reloaded this conversation's history (e.g. Zed reopened it), which renumbers its turns.
        val epoch = j.optLong("epoch"); val known = _chat.value.epoch
        if (!initial && epoch != 0L && known != 0L && epoch != known) { launch { reloadConversation() }; return }
        val incoming = j.getJSONArray("turns").objects().map { it.turn() }
        _chat.update { old ->
            val merged = if (initial) incoming else (old.turns + incoming).associateBy { it.id }.values.sortedBy { it.id }
            old.copy(turns = merged, cursor = if (initial) j.getLong("cursor") else maxOf(old.cursor, j.getLong("cursor")), loading = false, loadingOlder = false, epoch = if (j.has("epoch")) epoch else old.epoch,
                hasMore = if (initial || older) j.getBoolean("hasMore") else old.hasMore, before = merged.firstOrNull()?.id ?: 0,
                permissions = j.getJSONArray("permissions").objects(), configs = j.optJSONArray("configOptions")?.objects().orEmpty().map { it.config() },
                commandsVersion = j.optLong("commandsVersion"),
                context = j.optJSONObject("context")?.let { c -> val size = c.optLong("size"); val used = c.optLong("used", -1); if (size > 0 && used >= 0) ContextUsage(used, size) else null },
                compaction = j.optJSONObject("compaction")?.optString("status").orEmpty())
        }
        val status = j.getString("status"); val old = _state.value
        val updated = old.session?.copy(title = j.getString("title"), status = status, model = j.optString("model"))
        if (updated != old.session || old.working != (status in BUSY)) _state.update { it.copy(session = updated, working = status in BUSY) }
        val handoff = _state.value.handoff
        if (handoff != null && handoff.preparing && handoff.source.key == _state.value.session?.key && handoff.turnId != 0L) {
            _chat.value.turns.find { it.id == handoff.turnId }?.let { turn ->
                if (turn.error != null || (turn.complete && turn.report?.stop != "end_turn")) {
                    _state.update { it.copy(handoff = null, error = "인계문 작성이 중단됐어요. 기존 대화에서 다시 준비할 수 있어요.") }
                } else if (turn.complete) {
                    if (turn.answer.isBlank()) _state.update { it.copy(handoff = null, error = "인계문을 받지 못했어요. 다시 준비해 주세요.") }
                    else _state.update { it.copy(handoff = handoff.copy(preparing = false, text = turn.answer)) }
                }
            }
        }
        if (_state.value.view == Screen.Thread && System.currentTimeMillis() - threadUpdated > 600) launch { loadActivity(_thread.value.turnId) }
    }
    private suspend fun reloadConversation() {
        val session = _state.value.session ?: return
        val result = rpc.call("sessions.get", obj("id" to session.id, "view" to "turns"))
        if (_state.value.session?.key == session.key) applyConversation(result, initial = true)
    }
    fun loadOlder() = launch {
        val session = _state.value.session ?: return@launch; val chat = _chat.value
        if (!chat.hasMore || chat.loadingOlder || chat.loading) return@launch
        _chat.update { it.copy(loadingOlder = true) }
        val result = rpc.call("sessions.get", obj("id" to session.id, "view" to "turns", "before" to chat.before))
        if (_state.value.session?.key == session.key) applyConversation(result, older = true)
    }
    /** [focus] is an activity item to scroll to, e.g. where a status-toast step starts. */
    fun openActivity(id: Long, focus: String? = null) = launch { _state.update { it.copy(view = Screen.Thread) }; _thread.value = ThreadState(id, loading = true, focus = focus); loadActivity(id) }
    private suspend fun loadActivity(id: Long) {
        val session = _state.value.session ?: return
        val result = rpc.call("sessions.activity", obj("id" to session.id, "turnId" to id, "lazy" to true)); threadUpdated = System.currentTimeMillis()
        val items = result.getJSONArray("activity").objects().map {
            val text = it.optString("text")
            ActivityItem(it.getString("id"), it.getString("kind"), it.getString("title"), it.optString("status"), text, it.optInt("textLength", text.length))
        }
        _thread.update { t -> if (t.turnId != id) t else t.copy(loading = false,
            items = items.map { item -> t.full[item.key]?.let { item.copy(text = it, textLength = it.length) } ?: item }) }
    }
    private val itemLoads = mutableSetOf<String>()
    /** A thread item's text, when it is opened. */
    fun loadActivityItem(item: ActivityItem) = launch {
        val session = _state.value.session ?: return@launch
        val turnId = _thread.value.turnId
        if (!item.cut || !itemLoads.add(item.key)) return@launch
        try {
            val text = rpc.call("sessions.activityItem", obj("id" to session.id, "turnId" to turnId, "itemId" to item.id, "kind" to item.kind)).optString("text")
            _thread.update { t -> if (t.turnId != turnId) t else t.copy(full = t.full + (item.key to text),
                items = t.items.map { if (it.key == item.key) it.copy(text = text, textLength = text.length) else it }) }
        } finally { itemLoads.remove(item.key) }
    }
    /** Fetch longer narration history only when a wheel is explored, and keep it per turn. */
    private val stepLoads = mutableSetOf<String>()
    fun loadSteps(turnId: Long) = viewModelScope.launch {
        val session = _state.value.session ?: return@launch
        val epoch = _chat.value.epoch
        val key = "${session.key}:$epoch:$turnId"
        if (!stepLoads.add(key)) return@launch
        try {
            val result = rpc.call("sessions.steps", obj("id" to session.id, "turnId" to turnId))
            if (_state.value.session?.key == session.key && _chat.value.epoch == epoch) {
                val old = _steps.value
                val turns = if (old.key == session.key && old.epoch == epoch) old.turns else emptyMap()
                val history = (result.optJSONArray("palette") ?: result.optJSONArray("steps"))?.objects().orEmpty().map { it.step() }.filter { it.source != "tool" }
                _steps.value = StepsState(session.key, epoch, (turns + (turnId to history)).entries.toList().takeLast(40).associate { it.toPair() })
            }
        } catch (_: Exception) { /* The bounded preview and activity thread remain available. */ }
        finally { stepLoads.remove(key) }
    }

    fun contextCommands() = viewModelScope.launch { runCatching { loadCommands() } }
    fun compact() = launch {
        val s = _state.value; val session = s.session ?: return@launch
        check(!s.working) { "현재 작업이 끝난 뒤에 정리할 수 있어요." }
        loadCommands()
        check(_commands.value.commands.any { it.name == "compact" && !it.local }) { "이 에이전트는 /compact를 제공하지 않아요. 새 세션으로 이어갈 수 있어요." }
        rpc.call("sessions.prompt", obj("id" to session.id, "text" to "/compact"))
        if (_state.value.session?.key == session.key) { _state.update { it.copy(working = true) }; refreshConversation() }
    }
    fun prepareHandoff() = launch {
        val s = _state.value; val session = s.session ?: return@launch
        check(s.api >= 6) { "PC 서비스를 0.4.1 이상으로 업데이트해 주세요." }
        check(!s.working && s.handoff == null) { "현재 작업이 끝난 뒤에 인계문을 준비할 수 있어요." }
        check(s.prompt.isBlank() && s.attachments.isEmpty()) { "작성 중인 메시지를 먼저 보내거나 비워 주세요." }
        _state.update { it.copy(handoff = HandoffState(session)) }
        try {
            val result = rpc.call("sessions.handoff.prepare", obj("id" to session.id))
            _state.update { it.copy(handoff = it.handoff?.copy(turnId = result.getLong("turnId"))) }
            if (_state.value.session?.key == session.key) { _state.update { it.copy(working = true) }; refreshConversation() }
        } catch (e: Exception) { _state.update { it.copy(handoff = null) }; throw e }
    }
    fun dismissHandoff() { if (_state.value.handoff?.starting != true) _state.update { it.copy(handoff = null) } }
    fun startHandoff(text: String) = launch {
        val s = _state.value; val handoff = s.handoff ?: return@launch
        if (handoff.preparing || handoff.starting) return@launch
        check(s.prompt.isBlank() && s.attachments.isEmpty()) { "작성 중인 메시지를 먼저 보내거나 비워 주세요. 인계문은 그대로 남아 있어요." }
        _state.update { it.copy(handoff = handoff.copy(starting = true)) }
        val generation = sessionGeneration
        try {
            val result = rpc.call("sessions.handoff.start", obj("id" to handoff.source.id, "turnId" to handoff.turnId, "text" to text))
            // A successful start belongs to the daemon even if the user navigated away meanwhile.
            if (generation != sessionGeneration) { _state.update { it.copy(handoff = null) }; loadSessions(false); return@launch }
            sessionGeneration++
            val session = result.session()
            _state.update { it.copy(handoff = null, session = session, agent = session.agent,
                project = Project(session.cwd), view = it.view.besideChat(), visit = it.visit + 1, working = true) }
            _chat.value = ChatState(); applyConversation(result, initial = true)
            vault.put("project", session.cwd); watch(); loadSessions(false)
        } catch (e: Exception) { _state.update { it.copy(handoff = it.handoff?.copy(starting = false)) }; throw e }
    }

    // --- Accounts (`/auth`) -------------------------------------------------------------

    fun refreshAccount(agent: String) = launch {
        if (_state.value.api < 7 || !_state.value.connected || agent in _state.value.accountLoading) return@launch
        _state.update { it.copy(accountLoading = it.accountLoading + agent) }
        try {
            val data = rpc.call("auth.status", obj("agent" to agent, "includeUsage" to true))
            val auth = data.getJSONArray("agents").getJSONObject(0).auth()
            _state.update { it.copy(accountStatus = it.accountStatus + (agent to auth)) }
        } catch (_: Exception) {
            _state.update { it.copy(accountStatus = it.accountStatus - agent) }
        } finally { _state.update { it.copy(accountLoading = it.accountLoading - agent) } }
    }

    fun saveAccount(id: String?, name: String, engine: String, done: () -> Unit) = launch {
        rpc.call("accounts.save", obj("id" to id, "name" to name, "engine" to engine))
        reloadAgents(); done(); openAccounts()
    }
    fun deleteAccount(agent: AgentAuth, done: () -> Unit) = launch {
        rpc.call("accounts.delete", obj("id" to agent.id))
        reloadAgents()
        _state.update { it.copy(accountStatus = it.accountStatus - agent.id) }
        // Keep a deleted selection visibly unresolved; never use a shared account as a fallback.
        if (_state.value.agent == agent.id) newConversation()
        done(); openAccounts()
    }
    fun useAccount(agent: AgentAuth) { closeAccounts(); selectAgent(agent.id) }

    fun openAccounts() {
        if (_state.value.api < 5) { showError("PC 서비스를 0.4.0 이상으로 업데이트하면 계정 상태를 볼 수 있어요."); return }
        _state.update { it.copy(accounts = AccountsState(loading = true)) }
        launch {
            val data = try { rpc.call("auth.status", obj("includeUsage" to true)) } catch (e: Exception) { _state.update { it.copy(accounts = null) }; throw e }
            val agents = data.getJSONArray("agents").objects().map { it.auth() }
            _state.update { s -> s.copy(accountStatus = s.accountStatus + agents.associateBy { it.id }, accounts = s.accounts?.copy(loading = false, agents = agents)) }
        }
    }
    fun closeAccounts() { _state.update { it.copy(accounts = null) } }
    /** The agent's own login runs in a PC terminal; the phone follows its URL or code there. */
    fun login(agent: AgentAuth, method: AuthMethod) = launch {
        val terminal = rpc.call("auth.login", obj("agent" to agent.id, "method" to method.id, "cwd" to _state.value.project?.path))
        _state.update { it.copy(accounts = null, accountStatus = it.accountStatus - agent.id, notice = Notice("${agent.name} 로그인을 터미널에서 이어 가세요. 끝나면 사이드바에서 계정을 확인해요.")) }
        switchTerminal(terminal.getString("id")); showView(Screen.Terminal)
    }
    fun logout(agent: AgentAuth) = launch {
        _state.update { s -> s.copy(accounts = s.accounts?.copy(busy = agent.id)) }
        try {
            val updated = rpc.call("auth.logout", obj("agent" to agent.id)).auth()
            _state.update { s -> s.copy(accountStatus = s.accountStatus + (agent.id to updated), accounts = s.accounts?.let { a -> a.copy(agents = a.agents.map { if (it.id == agent.id) updated else it }) }) }
        } finally { _state.update { s -> s.copy(accounts = s.accounts?.copy(busy = null)) } }
    }

    // --- Skills and harness -------------------------------------------------------------

    fun openHarness() {
        if (_state.value.api < 5) { showError("PC 서비스를 0.4.0 이상으로 업데이트하면 스킬·하네스를 관리할 수 있어요."); return }
        showView(Screen.Harness)
    }
    private fun harnessParams(vararg values: Pair<String, Any?>) = obj("scope" to if (_harness.value.global) "global" else "project", "cwd" to _state.value.project?.path, *values)
    private suspend fun loadHarness() {
        _harness.update { it.copy(loading = true) }
        try {
            val data = rpc.call("harness.inventory", obj("cwd" to _state.value.project?.path))
            _harness.update { it.copy(inventory = data.inventory()) }
        } finally { _harness.update { it.copy(loading = false) } }
    }
    fun refreshHarness() = launch { loadHarness() }
    fun harnessScope(global: Boolean) { _harness.update { it.copy(global = global) } }
    /** Every change returns what was linked, unlinked or refused; say it in one line. */
    private suspend fun harnessChange(method: String, params: JSONObject, done: String) {
        _harness.update { it.copy(busy = true) }
        try {
            val report = rpc.call(method, params)
            fun list(key: String) = report.optJSONArray(key)?.strings().orEmpty()
            val problems = list("errors") + list("conflicts").map { "직접 만든 폴더가 있어 연결하지 않았어요: ${it.substringAfterLast('/')}" }
            val counts = listOfNotNull(list("linked").size.takeIf { it > 0 }?.let { "연결 $it" }, list("removed").size.takeIf { it > 0 }?.let { "해제 $it" })
            if (problems.isNotEmpty()) showError(problems.joinToString("\n"))
            _state.update { it.copy(notice = Notice((listOf(done) + counts + list("warnings").take(1)).joinToString(" · "))) }
            loadHarness()
        } finally { _harness.update { it.copy(busy = false) } }
    }
    fun switchSkill(row: SkillRow, agent: String, value: String) = launch {
        harnessChange("harness.switch", harnessParams("name" to row.name, "agent" to agent, "value" to value), "${row.name} · ${engineName(agent)} ${stateLabel(value)}")
    }
    fun switchPlugin(plugin: PluginRow, on: Boolean) = launch {
        harnessChange("harness.switch", harnessParams("kind" to "plugin", "name" to plugin.name, "value" to if (on) "on" else "off"), "${plugin.title} ${if (on) "켬" else "끔"}")
    }
    fun installSkill(row: SkillRow, agent: String, installed: Boolean) = launch {
        harnessChange("harness.install", harnessParams("name" to row.name, "agent" to agent, "installed" to installed), "${row.name} · ${engineName(agent)} ${if (installed) "설치" else "제거"}")
    }
    fun addSkill(source: String, subdir: String, rev: String, agents: List<String>, done: () -> Unit) = launch {
        harnessChange("harness.add", harnessParams("source" to source, "subdir" to subdir, "rev" to rev, "agents" to JSONArray(agents)), "스킬 추가"); done()
    }
    fun removeSkill(row: SkillRow) = launch { harnessChange("harness.remove", harnessParams("name" to row.name), "${row.name} 뺌") }
    fun syncHarness(upgrade: Boolean) = launch { harnessChange("harness.sync", harnessParams("upgrade" to upgrade), if (upgrade) "최신 버전으로 동기화" else "동기화") }
    fun globalSkillsMode(none: Boolean) = launch {
        harnessChange("harness.mode", harnessParams("globalSkills" to if (none) "none" else "all"), if (none) "전역 스킬은 켠 것만 사용" else "전역 스킬 모두 사용")
    }
    fun openDoc(title: String, path: String) = launch {
        val data = rpc.call("harness.read", obj("path" to path, "cwd" to _state.value.project?.path))
        _harness.update { it.copy(doc = HarnessDoc(title, path, data.getString("content"))) }
    }
    fun closeDoc() { _harness.update { it.copy(doc = null) } }

    // --- API model profiles -----------------------------------------------------------

    fun loadProfiles() = launch {
        val data = rpc.call("profiles.list")
        _state.update { it.copy(profiles = data.getJSONArray("profiles").objects().map { j -> j.profile() }) }
    }
    fun saveProfile(id: String?, name: String, engine: String, baseUrl: String, modelId: String, key: String, done: () -> Unit) = launch {
        val saved = rpc.call("profiles.save", obj("id" to id, "name" to name, "engine" to engine, "baseUrl" to baseUrl, "model" to modelId, "key" to key.ifBlank { null })).profile()
        reloadAgents(); loadProfiles().join(); done()
        if (id == null) selectAgent(saved.id) else if (_state.value.agent == saved.id) { sessionGeneration++; _state.update { it.copy(session = null) }; _chat.value = ChatState(); ensureDraft(saved.id) }
    }
    fun deleteProfile(id: String, done: () -> Unit) = launch {
        rpc.call("profiles.delete", obj("id" to id))
        reloadAgents(); loadProfiles().join(); done()
        if (_state.value.agent == id) selectAgent(_state.value.agents.firstOrNull()?.id ?: "codex")
        loadSessions(true)
    }
    private suspend fun reloadAgents() { val agents = agentsOf(rpc.call("status")); _state.update { it.copy(agents = agents) } }

    // --- Screens ----------------------------------------------------------------------

    fun showView(view: Screen) {
        _state.update { it.copy(view = view) }
        launch {
            when (view) {
                Screen.Files -> {
                    val project = _state.value.project ?: return@launch
                    val path = _state.value.directory.takeIf { it == project.path || it.startsWith(project.path + "/") } ?: project.path
                    loadFiles(path)
                }
                Screen.Changes -> loadGit()
                Screen.Terminal -> loadTerminals()
                Screen.Harness -> loadHarness()
                else -> {}
            }
            watch()
        }
    }
    fun back() {
        when {
            _state.value.view == Screen.Changes && _state.value.diffPath != null -> _state.update { it.copy(diffPath = null, diff = "") }
            _state.value.view == Screen.Files && _state.value.file != null -> closeFile()
            _state.value.view == Screen.Harness && _harness.value.doc != null -> closeDoc()
            else -> showView(Screen.Chat)
        }
    }
    fun refresh() = launch {
        when (_state.value.view) { Screen.Chat -> { loadSessions(true); refreshConversation() }; Screen.Files -> loadFiles(_state.value.directory); Screen.Changes -> loadGit(); Screen.Terminal -> loadTerminals(); Screen.Harness -> loadHarness(); else -> {} }
    }

    // --- Folders ----------------------------------------------------------------------

    fun browseFolder(path: String? = null) = launch {
        val selected = path ?: _state.value.project?.path ?: _state.value.roots.firstOrNull() ?: return@launch
        val data = rpc.call("folders.list", obj("path" to selected, "showHidden" to _state.value.folder.showHidden))
        _state.update { it.copy(folder = it.folder.copy(path = data.getString("path"), parent = if (data.isNull("parent")) null else data.getString("parent"),
            entries = data.folders(), suggestions = emptyList())) }
    }
    fun hiddenFiles(show: Boolean) { _state.update { it.copy(folder = it.folder.copy(showHidden = show)) }; browseFolder(_state.value.folder.path) }
    /** Debounced suggestions while a path is typed. Errors are ignored: typing must not raise banners. */
    fun completeFolder(input: String) {
        completeJob?.cancel()
        if (input.isBlank() || input == _state.value.folder.path) { _state.update { it.copy(folder = it.folder.copy(suggestions = emptyList())) }; return }
        completeJob = viewModelScope.launch {
            delay(150)
            val f = _state.value.folder
            runCatching { rpc.call("folders.complete", obj("input" to input, "base" to f.path.ifBlank { null }, "showHidden" to f.showHidden)) }.onSuccess { data ->
                _state.update { it.copy(folder = it.folder.copy(suggestions = data.folders())) }
            }
        }
    }
    fun chooseFolder() {
        if (_state.value.file?.dirty == true) { showError("저장하지 않은 파일을 먼저 저장하거나 수정을 버려 주세요."); return }
        newConversation(_state.value.folder.path)
    }
    private fun useFolder(path: String) {
        val recent = (listOf(path) + _state.value.recentFolders).distinct().take(12)
        _state.update { it.copy(project = Project(path), directory = path, file = null, recentFolders = recent) }
        vault.put("project", path); savePaths("recentFolders", recent)
    }
    fun toggleFavorite(path: String) {
        val favorites = _state.value.favorites.let { if (path in it) it - path else (it + path).take(24) }
        _state.update { it.copy(favorites = favorites) }; savePaths("favorites", favorites)
    }

    // --- Files ------------------------------------------------------------------------

    private fun restoreDraft(path: String) {
        vault.get("draft")?.let { raw -> runCatching {
            val j = JSONObject(raw); val file = j.getString("path")
            if (file.startsWith("$path/")) _state.update { it.copy(file = OpenFile(file, j.getString("text"), j.getString("original"), j.getString("hash"))) }
        } }
    }
    private suspend fun loadFiles(path: String) {
        val result = rpc.call("files.list", obj("path" to path))
        _state.update { it.copy(directory = result.getString("path"), files = result.files()) }
    }
    fun browse(path: String) = launch {
        if (_state.value.file?.dirty == true) error("먼저 파일을 저장하거나 수정을 버려 주세요.")
        _state.update { it.copy(file = null, selection = "", revealedFile = null) }; loadFiles(path)
    }

    /** Chat/file-preview links resolve on the PC before opening media or revealing a download. */
    fun openFileLink(path: String, revealOnly: Boolean = false) {
        if (_state.value.api < 8) { showError("파일 링크를 열려면 먼저 PC 서비스를 업데이트해 주세요."); return }
        fileLinkJob?.cancel()
        val state = _state.value
        val base = state.file?.takeIf { state.view == Screen.Files }?.path?.substringBeforeLast('/')
            ?: state.session?.cwd ?: state.project?.path
        val generation = sessionGeneration
        fileLinkJob = launch {
            val result = rpc.call("files.locate", obj("path" to path, "base" to base))
            if (generation != sessionGeneration) return@launch
            val target = result.getString("target")
            if (!revealOnly && !result.getBoolean("directory") && viewKind(target) in setOf(ViewKind.Image, ViewKind.Video, ViewKind.Pdf)) {
                view(target)
                return@launch
            }
            if (_state.value.file?.dirty == true) error("먼저 코드 탭의 파일을 저장하거나 수정을 버려 주세요.")
            closeViewer()
            _state.update { current -> current.copy(view = Screen.Files, directory = result.getString("path"),
                file = null, selection = "", files = result.files(), revealedFile = RevealedFile(target, (current.revealedFile?.visit ?: 0) + 1)) }
            watch()
        }
    }
    fun openFile(entry: FileEntry) = launch {
        if (entry.directory) { browse(entry.path); return@launch }
        viewKind(entry.name)?.let { showViewer(FileView(entry.path, it)); return@launch }
        readFile(entry.path)
    }
    private suspend fun readFile(path: String) {
        if (_state.value.file?.dirty == true) error("먼저 파일을 저장하거나 수정을 버려 주세요.")
        val file = try { rpc.call("files.read", obj("path" to path)) }
        catch (e: NotConnected) { throw e }
        // Binary, not UTF-8, or over 2 MB: another app on the phone may still open it.
        catch (e: IllegalStateException) { showViewer(FileView(path, ViewKind.Other, error = e.message)); return }
        _state.update { it.copy(file = OpenFile(file.getString("path"), file.getString("content"), file.getString("content"), file.getString("sha256")), selection = "") }
    }
    fun closeFile() {
        if (_state.value.file?.dirty == true) { showError("먼저 파일을 저장하거나 수정을 버려 주세요."); return }
        _state.update { it.copy(file = null, selection = "") }
    }
    fun edit(text: String) {
        _state.update { it.copy(file = it.file?.copy(text = text)) }; draftJob?.cancel()
        draftJob = viewModelScope.launch {
            delay(400)
            _state.value.file?.let { f -> withContext(Dispatchers.IO) {
                vault.put("draft", obj("path" to f.path, "text" to f.text, "original" to f.original, "hash" to f.hash).toString())
            } }
        }
    }
    fun selection(text: String) { _state.update { it.copy(selection = text) } }
    fun saveFile() = launch {
        val f = _state.value.file ?: return@launch
        val result = rpc.call("files.write", obj("path" to f.path, "content" to f.text, "sha256" to f.hash))
        // Do not discard keystrokes typed while the network write was pending.
        _state.update { old -> old.copy(file = old.file?.takeIf { it.path == f.path }?.copy(original = f.text, hash = result.getString("sha256")) ?: old.file) }
        draftJob?.cancel(); vault.remove("draft")
        if (_state.value.file?.dirty == true) edit(_state.value.file!!.text)
    }
    fun discardFile() { draftJob?.cancel(); vault.remove("draft"); _state.update { it.copy(file = it.file?.let { f -> f.copy(text = f.original) }) } }

    /** New folder or empty file in the folder being browsed. A new file opens in the editor. */
    fun createEntry(name: String, folder: Boolean) = launch {
        val directory = _state.value.directory.ifBlank { return@launch }
        val made = rpc.call("files.create", obj("directory" to directory, "name" to name, "kind" to if (folder) "folder" else "file"))
        if (_state.value.directory == directory) loadFiles(directory)
        if (folder) _state.update { it.copy(notice = Notice("폴더를 만들었어요 · ${made.getString("name")}")) }
        else openFile(FileEntry(made.getString("name"), made.getString("path"), false))
    }
    fun renameEntry(entry: FileEntry, name: String) = launch {
        inUse(entry.path)?.let { error(it) }
        val moved = rpc.call("files.rename", obj("path" to entry.path, "name" to name))
        movePaths(entry.path, moved.getString("path"))
        loadFiles(_state.value.directory)
    }
    fun trashEntry(entry: FileEntry) = launch {
        inUse(entry.path)?.let { error(it) }
        rpc.call("files.trash", obj("path" to entry.path))
        movePaths(entry.path, null)
        loadFiles(_state.value.directory)
        _state.update { it.copy(notice = Notice("PC 휴지통으로 옮겼어요 · ${entry.name}")) }
    }
    /** The working folder, its conversation and terminals would point at a path that no longer exists. */
    private fun inUse(path: String): String? = _state.value.project?.path?.takeIf { it == path || it.startsWith("$path/") }
        ?.let { "지금 작업 중인 폴더예요. 사이드바에서 다른 폴더를 연 뒤 다시 시도해 주세요." }
    /** Keep pinned and recent folders pointing at a renamed folder; drop them when it went to the trash. */
    private fun movePaths(from: String, to: String?) {
        fun move(paths: List<String>) = paths.mapNotNull { p -> if (p == from || p.startsWith("$from/")) to?.plus(p.removePrefix(from)) else p }.distinct()
        val s = _state.value; val recent = move(s.recentFolders); val favorites = move(s.favorites)
        if (recent != s.recentFolders) savePaths("recentFolders", recent)
        if (favorites != s.favorites) savePaths("favorites", favorites)
        _state.update { it.copy(recentFolders = recent, favorites = favorites) }
    }
    fun insertPath(path: String) {
        _state.update { it.copy(promptEdit = it.promptEdit + 1, prompt = it.prompt.let { p -> if (p.isEmpty() || p.endsWith(" ") || p.endsWith("\n")) p else "$p " } + path + " ",
            notice = Notice("메시지 입력창에 경로를 넣었어요 · ${path.substringAfterLast('/')}")) }
    }
    fun attachCode() {
        val s = _state.value; val file = s.file ?: return
        val code = s.selection.ifBlank { file.text.take(16000) }
        _state.update { it.copy(promptEdit = it.promptEdit + 1, prompt = it.prompt + "${file.path}\n```\n$code\n```\n\n", view = if (wide) it.view else Screen.Chat) }
        launch { watch() }
    }

    // --- Viewer -----------------------------------------------------------------------

    private val _outside = Channel<File>(Channel.CONFLATED)
    /** Viewed copies to hand to another app; the viewer starts the activity. */
    val outside = _outside.receiveAsFlow()

    /** Open a PC file from anywhere: media full screen over the current tab, text in the Code tab. */
    fun view(path: String) {
        val kind = viewKind(path)
        if (kind != null) { showViewer(FileView(path, kind)); return }
        launch {
            val open = _state.value.file
            if (open?.path != path) {
                if (open?.dirty == true) error("먼저 코드 탭에서 ${open.path.substringAfterLast('/')}을(를) 저장하거나 수정을 버려 주세요.")
                readFile(path)
            }
            if (_state.value.viewer == null) { _state.update { it.copy(view = Screen.Files) }; loadFiles(path.substringBeforeLast('/')) }
        }
    }
    private fun showViewer(view: FileView) {
        viewJob?.cancel(); _outside.tryReceive()
        _state.update { it.copy(viewer = view) }
        if (view.kind != ViewKind.Other) fetchView(outside = false)
    }
    fun retryView() = fetchView(outside = false)
    /** Give the viewed file to another app, copying it to the phone first if needed. */
    fun openOutside() { val v = _state.value.viewer ?: return; v.file?.let { _outside.trySend(it) } ?: fetchView(outside = true) }
    fun closeViewer() { viewJob?.cancel(); _outside.tryReceive(); _state.update { it.copy(viewer = null) } }
    private fun updateViewer(path: String, change: (FileView) -> FileView) = _state.update { s -> s.copy(viewer = s.viewer?.let { if (it.path == path) change(it) else it }) }
    private fun fetchView(outside: Boolean) {
        val view = _state.value.viewer ?: return
        viewJob?.cancel()
        updateViewer(view.path) { it.copy(fetching = true, error = if (it.kind == ViewKind.Other) it.error else null, done = 0, total = 0) }
        viewJob = viewModelScope.launch {
            try {
                awaitConnected()
                val file = transfers.fetch(view.path, view.kind.limit, throttled { _, done, total -> updateViewer(view.path) { it.copy(done = done, total = total) } })
                updateViewer(view.path) { it.copy(file = file, fetching = false) }
                if (outside) _outside.trySend(file)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { updateViewer(view.path) { it.copy(fetching = false, error = e.message ?: "PC에서 파일을 가져오지 못했어요.") } }
        }
    }
    /** A phone copy of a small PC file for inline previews (images in Markdown, attachment thumbnails). */
    suspend fun cachedFile(path: String): File = transfers.fetch(path, 32L shl 20)

    // --- Phone transfers --------------------------------------------------------------

    /** Save a PC file, or a folder as zip, into the phone's Download/Pocket ADE folder. */
    fun download(path: String) = runTransfer(path.substringAfterLast('/'), upload = false) { progress ->
        val saved = transfers.download(path, progress)
        _state.update { it.copy(notice = Notice("다운로드 폴더에 저장했어요 · Pocket ADE/${saved.name}", saved)) }
    }
    fun upload(files: List<LocalFile>) {
        val directory = _state.value.directory.ifBlank { return }
        runTransfer("업로드", upload = true) { progress ->
            val names = files.map { picked -> transfers.upload(directory, picked, progress) }
            if (_state.value.directory == directory) loadFiles(directory)
            _state.update { it.copy(notice = Notice(if (names.size == 1) "PC에 올렸어요 · ${names[0]}" else "PC에 ${names.size}개 파일을 올렸어요")) }
        }
    }
    fun cancelTransfer() { transferJob?.cancel() }
    /** Shows a downloaded file in another app. */
    fun openSaved(file: SavedFile) { if (!platform.open(file)) showError("이 파일을 열 수 있는 앱이 없어요. 다운로드 폴더의 Pocket ADE에서 확인해 주세요.") }

    // --- Updates ----------------------------------------------------------------------

    private fun offerOf(status: JSONObject): UpdateOffer? {
        if (status.optInt("apiVersion") < 4) return null // Older services cannot update themselves from here.
        val service = status.optString("serviceVersion").takeIf { it.isNotBlank() && newerVersion(it, status.optString("version")) }
        val app = status.optJSONObject("release")?.optString("version")?.takeIf { updater != null && newerVersion(it, platform.appVersion) }
        return if (service == null && app == null) null else UpdateOffer(service, app)
    }
    fun dismissUpdate() { _state.update { it.copy(updateHidden = true) } }
    /** One tap: apply the newer PC service (the daemon restarts, we reconnect), then install the newer app. */
    fun update() {
        val offer = _state.value.update ?: return
        if (_state.value.updating || transferJob?.isActive == true) return
        if (offer.app != null && updater?.ensureAllowed() == false) { showError("Pocket ADE의 ‘이 출처 허용’을 켠 뒤 다시 업데이트를 눌러 주세요."); return }
        _state.update { it.copy(updating = true, updateHidden = false, error = null) }
        launch {
            try { offer.service?.let { applyService(it) } } finally { _state.update { it.copy(updating = false) } }
            val app = _state.value.update?.app
            if (app == null) { _state.update { it.copy(notice = Notice("PC 서비스를 ${offer.service}(으)로 업데이트했어요.")) }; return@launch }
            runTransfer("Pocket ADE $app", upload = false) { progress ->
                (updater ?: return@runTransfer).install(rpc, progress)
                _state.update { it.copy(notice = Notice("설치 화면에서 ‘업데이트’를 누르세요. 설치가 끝나면 앱을 다시 열어 주세요.")) }
            }
        }
    }
    private suspend fun applyService(target: String) {
        _state.update { it.copy(notice = Notice("PC 서비스 $target 적용 중… 연결이 잠시 끊겼다가 다시 이어집니다.")) }
        try { rpc.call("service.update") } catch (_: NotConnected) { } // The upgrade may already be closing this connection.
        val deadline = System.currentTimeMillis() + 90_000
        while (true) {
            delay(1500)
            val s = _state.value
            if (s.connected && s.serverVersion == target) break
            if (System.currentTimeMillis() > deadline) error("PC 서비스 업데이트를 확인하지 못했어요. PC의 ~/.local/share/pocket-ade/daemon.log를 확인해 주세요.")
            if (!s.connected) { if (!s.connecting) connect(reconnect = true); continue }
            // Still the old daemon. The upgrade refuses busy terminals and says why.
            val status = try { rpc.call("status") } catch (_: NotConnected) { continue }
            status.optString("upgradeError").takeIf { it.isNotBlank() }?.let { error("PC 서비스를 업데이트하지 못했어요: $it") }
        }
    }

    private fun runTransfer(label: String, upload: Boolean, block: suspend (Progress) -> Unit) {
        if (transferJob?.isActive == true) { showError("이전 전송이 끝난 뒤 다시 시도해 주세요."); return }
        _state.update { it.copy(transfer = Transfer(label, 0, 0, upload), notice = null) }
        transferJob = launch {
            try {
                awaitConnected() // A document picker sends the app to the background, which can drop the connection.
                block(throttled { name, done, total -> _state.update { it.copy(transfer = Transfer(name, done, total, upload)) } })
            } finally { _state.update { it.copy(transfer = null) } }
        }
    }
    /** Passes progress on at most every 120 ms, and always the last chunk, so a fast copy does not flood the UI. */
    private fun throttled(show: Progress): Progress {
        var shown = 0L
        return Progress { name, done, total ->
            val now = System.currentTimeMillis()
            if (now - shown > 120 || done == total) { shown = now; show.report(name, done, total) }
        }
    }

    // --- Git --------------------------------------------------------------------------

    private suspend fun loadGit() {
        val project = _state.value.project ?: return
        _state.update { it.copy(loading = true) }
        try {
            val result = rpc.call("git.files", obj("cwd" to project.path))
            _state.update { it.copy(branch = result.getString("branch"), gitError = null, diffPath = null, diff = "", loading = false,
                changes = result.getJSONArray("files").objects().map { j -> ChangeFile(j.getString("path"), j.getString("name"), j.getString("status"), j.getString("added"), j.getString("deleted"), j.optBoolean("directory")) }) }
        } catch (e: Exception) {
            val message = e.message.orEmpty().let { if (it.isBlank() || "not a git repository" in it) "Git 저장소가 아닌 폴더예요." else it }
            _state.update { it.copy(gitError = message, changes = emptyList(), loading = false) }
        }
    }
    fun openDiff(file: ChangeFile) = launch {
        if (file.directory) { browse(file.path); _state.update { it.copy(view = Screen.Files) }; return@launch }
        val cwd = _state.value.project?.path ?: return@launch
        val result = rpc.call("git.file", obj("cwd" to cwd, "path" to file.path))
        _state.update { it.copy(diffPath = file.name, diff = result.getString("content"), diffKind = result.getString("kind")) }
    }

    // --- Terminals --------------------------------------------------------------------

    private suspend fun loadTerminals() {
        val shells = rpc.call("terminals.list").getJSONArray("terminals").objects().map { j -> Shell(j.getString("id"), j.optString("name", "터미널"), j.getString("cwd"), !j.isNull("exitCode")) }
        _state.update { it.copy(shells = shells) }
        if (_terminal.value.id !in shells.map { it.id }) {
            val selected = shells.lastOrNull { !it.exited }
            if (selected != null) switchTerminal(selected.id) else newTerminal()
        } else readTerminal()
    }
    fun newTerminal() = launch {
        val path = _state.value.project?.path ?: return@launch
        val result = rpc.call("terminals.create", obj("cwd" to path))
        val shell = Shell(result.getString("id"), result.getString("name"), path, false)
        _state.update { it.copy(shells = it.shells + shell) }; switchTerminal(shell.id)
    }
    fun selectTerminal(id: String) = launch { switchTerminal(id) }
    private suspend fun switchTerminal(id: String) {
        terminalOffset = 0; _terminal.update { TerminalState(id, epoch = it.epoch + 1) }; watch(); readTerminal()
    }
    fun renameTerminal(id: String, name: String) = launch {
        rpc.call("terminals.rename", obj("id" to id, "name" to name))
        _state.update { it.copy(shells = it.shells.map { shell -> if (shell.id == id) shell.copy(name = name) else shell }) }
    }
    fun closeTerminal(id: String) = launch {
        rpc.call("terminals.close", obj("id" to id)); _state.update { it.copy(shells = it.shells.filterNot { shell -> shell.id == id }) }
        if (_terminal.value.id == id) {
            val next = _state.value.shells.lastOrNull()
            if (next != null) switchTerminal(next.id) else { _terminal.update { TerminalState(epoch = it.epoch + 1) }; watch() }
        }
    }
    private suspend fun readTerminal() {
        if (terminalLoading) { terminalAgain = true; return }; terminalLoading = true
        try {
            do {
                terminalAgain = false; val id = _terminal.value.id ?: break
                val result = rpc.call("terminals.read", obj("id" to id, "after" to terminalOffset))
                if (_terminal.value.id != id) { terminalAgain = true; continue }
                terminalOffset = result.getLong("total"); val data = result.getString("data"); val reset = result.getBoolean("reset")
                if (_terminal.value.chunks.sumOf { it.length } + data.length > 1_500_000) {
                    val snapshot = rpc.call("terminals.read", obj("id" to id, "after" to 0)); terminalOffset = snapshot.getLong("total")
                    _terminal.update { it.copy(chunks = listOf(snapshot.getString("data")), epoch = it.epoch + 1) }
                } else if (data.isNotEmpty() || reset) _terminal.update { it.copy(chunks = (if (reset) emptyList() else it.chunks) + listOf(data).filter(String::isNotEmpty), epoch = it.epoch + if (reset) 1 else 0) }
            } while (terminalAgain)
        } finally { terminalLoading = false }
    }
    /** Keystrokes go through one queue so they reach the shell in order; bursts are coalesced into one write. */
    fun terminalInput(data: String) { val id = _terminal.value.id ?: return; if (data.isNotEmpty()) terminalInputs.trySend(id to data) }
    private fun writeTerminals() = viewModelScope.launch {
        for (first in terminalInputs) {
            val batch = mutableListOf(first)
            while (true) batch += terminalInputs.tryReceive().getOrNull() ?: break
            val writes = mutableListOf<Pair<String, StringBuilder>>()
            for ((id, data) in batch) {
                val last = writes.lastOrNull()
                if (last != null && last.first == id && last.second.length + data.length <= 16_000) last.second.append(data) else writes += id to StringBuilder(data)
            }
            for ((id, data) in writes) {
                try { rpc.call("terminals.write", obj("id" to id, "data" to data.toString())) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { showError(e.message ?: "터미널에 입력하지 못했습니다.") }
            }
        }
    }
    fun terminalResize(cols: Int, rows: Int) = launch { _terminal.value.id?.let { rpc.call("terminals.resize", obj("id" to it, "cols" to cols, "rows" to rows)) } }

    // --- Notifications ----------------------------------------------------------------

    /**
     * Compares the conversation list before and after a change, and tells the user when one finished or started waiting
     * for them, unless it is the chat on screen. A conversation the list did not know yet (the first list after launch,
     * a new one) only sets the baseline. [event] is the PC's status event, which words what the agent waits for.
     */
    private fun alert(before: List<WorkSession>, after: List<WorkSession>, event: JSONObject? = null) {
        val old = before.associateBy { it.id }; val s = _state.value
        for (now in after) {
            val was = old[now.id] ?: continue
            val looking = foreground && chatShown && s.session?.id == now.id
            val detail = event?.takeIf { it.optString("sessionId") == now.id }
            if (now.status == "permission" && was.status != "permission") {
                if (!looking) waitingText(detail, now.elsewhere).let { text -> notifier.waiting(now, text); record(entryOf(InboxKind.Waiting, now, text)) }
            }
            else if (was.status == "permission" && now.status != "permission") notifier.clear(now.id) // Answered here, in Zed, or withdrawn.
            if (was.status in BUSY && now.status !in BUSY && (now.finished > was.finished || now.status == "disconnected")) {
                val text = resultText(now.status, detail?.optString("stop").orEmpty(), now.elsewhere); val answer = detail?.optString("answer").orEmpty()
                if (!looking) notifier.result(now, text, answer)
                // The history keeps every finished turn, also the ones watched on screen, at the PC's finish time.
                val at = if (now.finished > was.finished) (now.finished * 1000).toLong() else System.currentTimeMillis()
                record(entryOf(if (now.status in setOf("error", "disconnected")) InboxKind.Failed else InboxKind.Done, now, text, at, answer))
            }
        }
        keepAwake()
    }
    /** [elsewhere]: the PC program the agent waits in; the phone can't answer it there. */
    private fun waitingText(event: JSONObject?, elsewhere: String = ""): String {
        val waiting = event?.optJSONObject("waiting"); val title = waiting?.optString("title").orEmpty()
        if (elsewhere.isNotEmpty()) return "${elsewhere}에서 답을 기다려요" + if (title.isBlank()) "" else " · $title"
        return when (waiting?.optString("kind")) {
            "question" -> if (title.isBlank()) "에이전트가 질문했어요" else "질문 · $title"
            "permission" -> if (title.isBlank()) "실행 승인을 기다려요" else "승인 요청 · $title"
            else -> "에이전트가 답을 기다려요"
        }
    }
    private fun resultText(status: String, stop: String, elsewhere: String = "") = (if (elsewhere.isEmpty()) "" else "${elsewhere}에서 ") + when {
        status == "error" -> "오류로 멈췄어요"
        status == "disconnected" -> "에이전트 연결이 끊겼어요"
        stop == "cancelled" -> "작업을 중단했어요"
        stop == "max_tokens" || stop == "max_turn_requests" -> "한도에 닿아 멈췄어요"
        stop == "refusal" -> "에이전트가 요청을 거절했어요"
        else -> "작업을 마쳤어요"
    }
    /** Keeps the PC link open while a conversation works or waits, so a locked phone still gets the result. */
    private fun keepAwake(inFront: Boolean = foreground) {
        val s = _state.value
        val busy = (listOfNotNull(s.session) + s.sessions).distinctBy { it.id }.filter { it.status in BUSY }
        // An open localhost tunnel also needs the connection while the browser is in front and this app is not.
        val ports = rpc.forwardedPorts
        if (!wantConnection) notifier.stopKeepAwake() else notifier.keepAwake(busy, ports, inFront)
    }

    /** A tunnel to the PC's localhost:[port] is open; opening another port asks first. */
    fun tunnelOpen(port: Int) = port in rpc.forwardedPorts
    /** Opens a PC address (`http://localhost:3000/x`) in the phone's browser through an SSH tunnel to that port. */
    fun openPcWeb(link: AppLink.PcWeb, open: (String) -> Unit) = launch {
        awaitConnected()
        val port = withContext(Dispatchers.IO) { rpc.forward(link.port) }
        keepAwake(inFront = true)
        open("${if (link.https) "https" else "http"}://localhost:$port${link.rest}")
    }
    /** The user just allowed notifications: cover work already running. */
    fun notificationsAllowed() = keepAwake(inFront = true)
    private var retryJob: Job? = null
    /**
     * Dropped in the background while the service runs (e.g. Wi-Fi to mobile data): reconnect so results still arrive.
     * After half an hour of failures, stop the service and say so rather than hold it for nothing.
     */
    private fun reconnectInBackground() {
        if (foreground || !wantConnection || !notifier.keepingAwake || retryJob?.isActive == true) return
        retryJob = viewModelScope.launch {
            val until = System.currentTimeMillis() + 30 * 60_000L
            var wait = 2_000L
            while (!foreground && wantConnection && !_state.value.connected) {
                if (System.currentTimeMillis() > until) {
                    notifier.stopKeepAwake(); notifier.lost()
                    record(InboxEntry(InboxKind.Lost, "PC와 연결이 끊겼어요", "30분 동안 다시 연결하지 못했어요. 그 뒤의 결과는 앱을 열면 확인해요.", System.currentTimeMillis()))
                    break
                }
                delay(wait); wait = (wait * 2).coerceAtMost(60_000L)
                if (!foreground && !_state.value.connecting && !_state.value.connected) connect(reconnect = true).join()
            }
        }
    }

    // --- Notification history ---------------------------------------------------------

    private fun restoreInbox() {
        val saved = vault.get("inbox")?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }
        val entries = saved?.optJSONArray("entries")?.objects().orEmpty().mapNotNull { j ->
            val kind = InboxKind.entries.find { it.name == j.optString("kind") } ?: return@mapNotNull null
            InboxEntry(kind, j.optString("title"), j.optString("text"), j.optLong("at"), if (j.isNull("session")) null else j.optString("session"), j.optString("detail"), j.optString("cwd"))
        }
        _state.update { it.copy(inbox = entries, inboxUnread = saved?.optInt("unread") ?: 0) }
        // The app version moved since the last start: the update was installed.
        val last = vault.get("appVersion")
        if (last != platform.appVersion) {
            if (last != null) record(InboxEntry(InboxKind.Updated, "업데이트 적용", "앱 $last → ${platform.appVersion}", System.currentTimeMillis()))
            vault.put("appVersion", platform.appVersion)
        }
    }
    private fun saveInbox() = _state.value.let { s ->
        vault.put("inbox", obj("unread" to s.inboxUnread, "entries" to JSONArray(s.inbox.map { e ->
            obj("kind" to e.kind.name, "title" to e.title, "text" to e.text, "at" to e.at, "session" to e.session, "detail" to e.detail, "cwd" to e.cwd)
        })).toString())
    }
    private fun record(entry: InboxEntry) {
        _state.update { it.copy(inbox = it.inbox.adding(entry), inboxUnread = (it.inboxUnread + 1).coerceAtMost(INBOX_LIMIT)) }
        saveInbox()
    }
    private fun entryOf(kind: InboxKind, session: WorkSession, text: String, at: Long = System.currentTimeMillis(), detail: String = "") =
        InboxEntry(kind, session.title.ifBlank { "새 대화" }, text, at, session.key, detail, session.cwd)
    /** A PC service version other than last time (updated here or on the PC), and each new offer once. */
    private fun noteVersions(version: String, offer: UpdateOffer?) {
        val known = vault.get("serviceVersion")
        if (version.isNotBlank() && version != known) {
            if (known != null) record(InboxEntry(InboxKind.Updated, "업데이트 적용", "PC 서비스 $known → $version", System.currentTimeMillis()))
            vault.put("serviceVersion", version)
        }
        if (offer != null && offer.label != vault.get("offerNoted")) {
            record(InboxEntry(InboxKind.Update, "새 버전", offer.label, System.currentTimeMillis()))
            vault.put("offerNoted", offer.label)
        }
    }
    fun readInbox() { _state.update { it.copy(inboxUnread = 0) }; saveInbox() }
    fun clearInbox() { _state.update { it.copy(inbox = emptyList(), inboxUnread = 0) }; saveInbox() }
    fun openInboxEntry(entry: InboxEntry) {
        val s = _state.value
        val session = s.sessions.find { it.key == entry.session }
        when {
            session == null -> showError("이 대화를 찾지 못했어요. 지워졌거나 아직 목록을 불러오는 중이에요.")
            s.session?.key == session.key -> showView(Screen.Chat)
            else -> openSession(session)
        }
    }

    /** A tapped notification's conversation. Opened once connected and the list has it (after a reconnect, too). */
    private var notified: String? = null
    fun openNotified(id: String) {
        notified = id
        val s = _state.value
        if (s.connected) openNotifiedSession() else if (s.paired && !s.connecting) connect(reconnect = s.sessions.isNotEmpty())
    }
    private fun openNotifiedSession() {
        val id = notified ?: return; val s = _state.value
        val session = s.sessions.find { it.id == id } ?: return
        notified = null
        if (s.session?.id == id) showView(Screen.Chat) else openSession(session)
    }

    // --- PC events --------------------------------------------------------------------

    private suspend fun receive(event: JSONObject) {
        val p = event.optJSONObject("payload") ?: return
        when (event.optString("kind")) {
            "conversation", "configuration" -> if (p.optString("sessionId") == _state.value.session?.id) refreshConversation()
            "status" -> {
                val sid = p.optString("sessionId"); val status = p.optString("status")
                val change: (WorkSession) -> WorkSession = { if (it.id == sid) it.copy(status = status, finished = p.optDouble("finished", it.finished), elsewhere = p.optString("elsewhere")) else it }
                val before = _state.value.sessions
                _state.update { old -> old.copy(sessions = old.sessions.map(change),
                    session = old.session?.let(change), working = if (old.session?.id == sid) status in BUSY else old.working) }
                alert(before, _state.value.sessions, p)
                val s = _state.value
                // The open conversation's result counts as seen if its chat is showing. Work started elsewhere (Zed) should show up in the list.
                if (s.session?.id == sid) markOpenSeen()
                if (status in BUSY && s.sessions.none { it.id == sid }) loadSessions(false)
            }
            "terminal" -> if (p.optString("terminalId") == _terminal.value.id) readTerminal()
            "terminal.exit" -> _state.update { old -> old.copy(shells = old.shells.map { if (it.id == p.optString("terminalId")) it.copy(exited = true) else it }) }
        }
    }
    override fun onCleared() { rpc.close(); notifier.stopKeepAwake(); super.onCleared() }
}

/** A conversation that is working or waiting for the user. */
val BUSY = setOf("running", "permission")
/** Agents report times as epoch seconds or ISO-8601 strings (Zed's `updatedAt`); anything else is 0. */
fun epochSeconds(value: Any?): Double = when (value) {
    is Number -> value.toDouble()
    is String -> runCatching { java.time.OffsetDateTime.parse(value).toInstant() }.recoverCatching { java.time.Instant.parse(value) }
        .recoverCatching { java.time.LocalDateTime.parse(value).atZone(java.time.ZoneId.systemDefault()).toInstant() }
        .getOrNull()?.let { it.epochSecond + it.nano / 1e9 } ?: value.toDoubleOrNull() ?: 0.0
    else -> 0.0
}
private fun JSONObject.session() = WorkSession(getString("id"), getString("cwd"), optString("title", "새 대화"), optString("status", "saved"), optString("agent", "codex"), optString("model"), optDouble("finished", 0.0), optBoolean("archived"), optString("group"), optString("parent"), optString("elsewhere"), epochSeconds(opt("updated")))
private fun JSONObject.turn() = Turn(getLong("id"), optString("user"), optString("answer"), optInt("activityCount"), optJSONArray("files")?.strings().orEmpty(), if (isNull("error")) null else optString("error"), optBoolean("complete"), optJSONArray("attachments")?.strings().orEmpty(),
    step = optJSONObject("step")?.step(), planDone = optJSONObject("plan")?.optInt("done") ?: 0, planTotal = optJSONObject("plan")?.optInt("total") ?: 0,
    report = optJSONObject("report")?.let { TurnReport(if (it.isNull("seconds")) null else it.optDouble("seconds"), it.optInt("edited"), it.optString("stop")) },
    palette = optJSONArray("palette")?.objects().orEmpty().map { it.step() }, paletteCount = optInt("paletteCount"), thought = optString("thought"), thoughtAt = if (isNull("thoughtAt")) null else optString("thoughtAt"),
    attachmentPaths = optJSONArray("attachmentPaths")?.strings().orEmpty(),
    tokens = optJSONObject("tokens")?.let { TurnTokens(it.optLong("total"), it.tokenCountOrNull("output"), it.optBoolean("exact"),
        it.tokenCountOrNull("input"), it.tokenCountOrNull("cachedRead"), it.tokenCountOrNull("cachedWrite")) })
private fun JSONObject.tokenCountOrNull(key: String): Long? = if (isNull(key)) null else optLong(key).takeIf { it >= 0 }
private fun JSONObject.step() = Step(optInt("i"), optString("label"), optString("source"), if (isNull("at")) null else optString("at"), optString("text"))
fun stateLabel(value: String) = when (value) { "on" -> "켬"; "off" -> "끔"; "name-only" -> "이름만"; "user-invocable-only" -> "직접 호출만"; else -> value }
private fun JSONObject.auth() = AgentAuth(getString("id"), optString("name"), optString("engine"), optString("state", "unknown"),
    optJSONArray("accounts")?.objects().orEmpty().map { AuthAccount(it.optString("label"), it.optString("email"), it.optString("organization"), it.optString("plan")) },
    optJSONArray("methods")?.objects().orEmpty().map { AuthMethod(it.getString("id"), it.optString("name"), it.optString("description")) }, optBoolean("logout"), optString("error"), optBoolean("isolated"),
    optJSONObject("usage")?.let { usage -> AccountUsage(
        usage.optJSONArray("windows")?.objects().orEmpty().mapNotNull { w ->
            val remaining = w.optDouble("remaining", Double.NaN)
            if (remaining.isFinite() && remaining in 0.0..100.0) QuotaWindow(w.optString("label"), remaining.toFloat(), w.optString("resetsAt").takeUnless { it == "null" }.orEmpty()) else null
        }, usage.optDouble("checkedAt", 0.0), usage.optString("message", "사용량 조회 불가")) } ?: AccountUsage())
private fun JSONObject.inventory(): Inventory {
    val project = optJSONObject("project")
    fun items(key: String, title: (JSONObject) -> String, detail: (JSONObject) -> String) = optJSONArray(key)?.objects().orEmpty().map {
        HarnessItem(it.optString("agent"), it.optString("scope"), title(it), detail(it), it.optString("path"))
    }
    return Inventory(
        optJSONArray("agents")?.objects().orEmpty().map { HarnessAgent(it.getString("id"), it.optString("name"), it.optJSONArray("switches")?.strings().orEmpty(), it.optBoolean("projectSwitch"), it.optBoolean("install"), it.optString("note")) },
        project?.optString("path"), project?.optBoolean("manifest") ?: false, project?.optString("globalSkills", "all") ?: "all", project?.optString("error").orEmpty(),
        getJSONArray("skills").objects().map { r ->
            val agents = r.optJSONObject("agents") ?: JSONObject()
            SkillRow(r.getString("name"), r.optString("scope"), r.optString("description"), r.optString("file"),
                r.optJSONObject("managed")?.let { m -> Managed(m.optString("source"), m.optBoolean("git"), m.optString("rev")) },
                agents.keys().asSequence().toList().associateWith { id -> agents.getJSONObject(id).let { a ->
                    SkillAgent(id, a.optBoolean("installed", true), a.optString("state", "on"), a.optString("here", "on"), a.optBoolean("linked"), a.optString("path"))
                } })
        },
        optJSONArray("plugins")?.objects().orEmpty().map { p -> PluginRow(p.getString("name"), p.optString("title"), p.optString("description"), p.optString("version"), p.optString("state"), p.optString("here"),
            p.optJSONArray("skills")?.objects().orEmpty().map { it.optString("name") to it.optString("description") }) },
        items("instructions", { it.optString("path").substringAfterLast('/') }, { "${it.optInt("lines")}줄 · ${it.optString("summary")}" }),
        items("mcp", { it.optString("name") }, { it.optString("transport") }),
        items("hooks", { it.optString("event") }, { "${it.optInt("count")}개 · ${it.optString("path").substringAfterLast('/')}" }),
        items("subagents", { it.optString("name") }, { it.optString("description") }))
}
private fun JSONObject.files() = getJSONArray("entries").objects().map { FileEntry(it.getString("name"), it.getString("path"), it.getBoolean("directory")) }
private fun JSONObject.folders() = getJSONArray("entries").objects().map { FileEntry(it.getString("name"), it.getString("path"), true) }
private fun JSONObject.profile() = Profile(getString("id"), getString("name"), getString("engine"), optString("baseUrl"), optString("model"), optString("keyHint"))
private fun JSONObject.config(): Config {
    fun flatten(items: List<JSONObject>, group: String = ""): List<Choice> = items.flatMap { j ->
        if (j.has("options")) flatten(j.getJSONArray("options").objects(), j.optString("name", j.optString("group", group)))
        else listOf(Choice(j.getString("value"), j.optString("name", j.getString("value")), group, if (j.isNull("description")) "" else j.optString("description")))
    }
    return Config(getString("id"), optString("name", getString("id")), optString("category"), optString("currentValue"), flatten(optJSONArray("options")?.objects().orEmpty()))
}
