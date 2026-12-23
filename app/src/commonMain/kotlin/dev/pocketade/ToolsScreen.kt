package dev.pocketade

import dev.pocketade.res.*

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalFoundationApi::class)
@Composable fun FilesScreen(s: UiState, model: WorkspaceModel) {
    val picker = rememberFilePicker { model.upload(it) }
    var actions by remember { mutableStateOf<FileEntry?>(null) }
    var folderMenu by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<NameRequest?>(null) }
    var trashing by remember { mutableStateOf<FileEntry?>(null) }
    val busy = s.transfer != null
    val f = s.file
    // Markdown and SVG open rendered; 편집 switches to the code editor.
    var previewing by rememberSaveable(f?.path) { mutableStateOf(true) }
    val preview = f != null && previewable(f.path) && previewing
    val fileList = rememberLazyListState()
    val emphasis = remember { Animatable(0f) }
    LaunchedEffect(s.revealedFile, s.directory) {
        emphasis.snapTo(0f)
        val index = s.files.indexOfFirst { it.path == s.revealedFile?.path }
        if (f == null && index >= 0) {
            fileList.scrollToItem(index + if (s.directory in s.roots) 0 else 1)
            emphasis.snapTo(1f)
            emphasis.animateTo(0f, tween(2400))
        }
    }
    Column(Modifier.fillMaxSize().imePadding().saveOnCtrlS { if (s.file?.dirty == true) model.saveFile() }) {
        Row(Modifier.fillMaxWidth().height(42.dp).padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Breadcrumbs(f?.path ?: s.directory, s.roots, Modifier.weight(1f)) { model.browse(it) }
            if (f == null) {
                GlyphButton(Res.drawable.ic_upload, "휴대폰 파일을 이 폴더에 올리기", enabled = !busy) { picker() }
                Box {
                    IconButton(onClick = { folderMenu = true }) { Icon(Icons.Outlined.MoreVert, "폴더 메뉴", Modifier.size(18.dp)) }
                    DropdownMenu(expanded = folderMenu, onDismissRequest = { folderMenu = false }) {
                        DropdownMenuItem(text = { Text("새 폴더") }, leadingIcon = { Glyph(Res.drawable.ic_folder) },
                            onClick = { folderMenu = false; naming = NameRequest("새 폴더", "", "만들기") { model.createEntry(it, folder = true) } })
                        DropdownMenuItem(text = { Text("새 파일") }, leadingIcon = { Glyph(Res.drawable.ic_file) },
                            onClick = { folderMenu = false; naming = NameRequest("새 파일", "", "만들기") { model.createEntry(it, folder = false) } })
                        HorizontalDivider(color = Line)
                        DropdownMenuItem(text = { Text("이 폴더를 zip으로 받기") }, leadingIcon = { Glyph(Res.drawable.ic_download) }, enabled = !busy, onClick = { folderMenu = false; model.download(s.directory) })
                        DropdownMenuItem(text = { Text("상위 폴더") }, leadingIcon = { Icon(Icons.Outlined.KeyboardArrowUp, null) }, enabled = s.roots.none { it == s.directory },
                            onClick = { folderMenu = false; model.browse(s.directory.substringBeforeLast('/')) })
                    }
                }
            } else {
                if (previewable(f.path)) TextButton(onClick = { previewing = !previewing }, contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Text(if (preview) "편집" else "미리보기", color = Accent, fontSize = 12.sp)
                }
                IconButton(onClick = model::attachCode) { Icon(Icons.Outlined.Add, "코드를 대화에 첨부", Modifier.size(19.dp), tint = Accent) }
                GlyphButton(Res.drawable.ic_download, "휴대폰에 내려받기", enabled = !busy) { model.download(f.path) }
                GlyphButton(Res.drawable.ic_save, "PC에 파일 저장", f.dirty) { model.saveFile() }
            }
        }
        HorizontalDivider(color = Line)
        if (f == null) LazyColumn(Modifier.weight(1f), state = fileList) {
            if (s.roots.none { it == s.directory }) item(key = "..") {
                Row(Modifier.fillMaxWidth().clickable { model.browse(s.directory.substringBeforeLast('/')) }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.KeyboardArrowUp, "상위 폴더", Modifier.size(17.dp), tint = Muted)
                    Text("..", fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Muted, modifier = Modifier.padding(start = 10.dp))
                }
            }
            items(s.files, key = { it.path }) { entry ->
                Box {
                    val revealed = entry.path == s.revealedFile?.path
                    Row(Modifier.fillMaxWidth().background(if (revealed) Accent.copy(alpha = .18f * emphasis.value) else androidx.compose.ui.graphics.Color.Transparent)
                        .pressable(onLongClick = { actions = entry }) { model.openFile(entry) }
                        .padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically) {
                        Glyph(if (entry.directory) Res.drawable.ic_folder else Res.drawable.ic_file, tint = if (entry.directory) Accent else Muted, modifier = Modifier.size(17.dp))
                        Text(entry.name, fontFamily = FontFamily.Monospace, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 10.dp))
                        if (entry.directory) Icon(Icons.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp), tint = Muted)
                        else if (revealed) GlyphButton(Res.drawable.ic_download, "${entry.name} 휴대폰에 내려받기", enabled = !busy) { model.download(entry.path) }
                    }
                    DropdownMenu(expanded = actions == entry, onDismissRequest = { actions = null }) {
                        DropdownMenuItem(text = { Text(if (entry.directory) "zip으로 내려받기" else "휴대폰에 내려받기") }, leadingIcon = { Glyph(Res.drawable.ic_download) }, enabled = !busy,
                            onClick = { actions = null; model.download(entry.path) })
                        DropdownMenuItem(text = { Text("경로를 메시지에 넣기") }, leadingIcon = { Icon(Icons.Outlined.Edit, null) }, onClick = { actions = null; model.insertPath(entry.path) })
                        HorizontalDivider(color = Line)
                        DropdownMenuItem(text = { Text("이름 바꾸기") }, leadingIcon = { Icon(Icons.Outlined.Create, null) }, onClick = {
                            actions = null
                            // Preselect the part before the extension, as desktop file managers do.
                            val stem = if (entry.directory) entry.name.length else entry.name.lastIndexOf('.').takeIf { it > 0 } ?: entry.name.length
                            naming = NameRequest("이름 바꾸기", entry.name, "변경", stem) { model.renameEntry(entry, it) }
                        })
                        DropdownMenuItem(text = { Text("휴지통으로 이동", color = ErrorText) }, leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = ErrorText) },
                            onClick = { actions = null; trashing = entry })
                    }
                }
            }
            if (s.files.isEmpty()) item { Text("비어 있는 폴더예요. 위의 ↑ 버튼으로 휴대폰 파일을 올리거나, ⋮ 메뉴에서 새 폴더·파일을 만들 수 있어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp)) }
        } else {
            if (!preview) CodeEditor(f, model::edit, model::selection, Modifier.fillMaxWidth().weight(1f))
            else if (isSvg(f.path)) SvgPreview(f.text, Modifier.fillMaxWidth().weight(1f))
            else {
                val folder = f.path.substringBeforeLast('/')
                CompositionLocalProvider(LocalPcFiles provides remember(folder) { PcFiles(folder, model::cachedFile, model::view) }) {
                    MarkdownDocument(f.text, Modifier.fillMaxWidth().weight(1f))
                }
            }
            Row(Modifier.fillMaxWidth().height(32.dp).background(Panel).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${if (f.dirty) "수정 중 · " else ""}UTF-8 · ${f.text.count { it == '\n' } + 1}줄", color = if (f.dirty) Accent else Muted, fontSize = 10.sp, modifier = Modifier.weight(1f))
                if (f.dirty) TextButton(onClick = model::discardFile, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("수정 버리기", color = Muted, fontSize = 10.sp) }
            }
        }
    }
    naming?.let { request -> NameDialog(request) { naming = null } }
    trashing?.let { entry ->
        ConfirmDialog("휴지통으로 이동", "이동", dismiss = { trashing = null }, confirm = { model.trashEntry(entry); trashing = null }) {
            Column {
                Text(entry.name + if (entry.directory) "/" else "", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text(if (entry.directory) "폴더와 안의 파일을 모두 PC 휴지통으로 옮깁니다. PC의 파일 관리자에서 되살릴 수 있어요." else "PC 휴지통으로 옮깁니다. PC의 파일 관리자에서 되살릴 수 있어요.",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

/** A name to type for a new or renamed entry. [select] is how much of [initial] starts selected. [file] applies file name rules. */
class NameRequest(val title: String, val initial: String, val action: String, val select: Int = initial.length, val file: Boolean = true, val submit: (String) -> Unit)

@Composable fun NameDialog(request: NameRequest, dismiss: () -> Unit) {
    var name by remember(request) { mutableStateOf(TextFieldValue(request.initial, TextRange(0, request.select))) }
    val focus = remember { FocusRequester() }
    val value = name.text.trim()
    val valid = value.isNotEmpty() && value != request.initial && (!request.file || (value != "." && value != ".." && '/' !in value))
    val done = { if (valid) { request.submit(value); dismiss() } }
    LaunchedEffect(request) { focus.requestFocus() }
    AlertDialog(onDismissRequest = dismiss, title = { Text(request.title) }, text = {
        Column {
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true, label = { Text("이름") },
                textStyle = LocalTextStyle.current.copy(fontFamily = if (request.file) FontFamily.Monospace else null, fontSize = 13.sp),
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { done() }))
            if (request.file && '/' in value) Text("이름에 /를 넣을 수 없어요.", color = ErrorText, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }, confirmButton = { TextButton(onClick = done, enabled = valid) { Text(request.action) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("취소") } })
}

@Composable fun ChangesScreen(s: UiState, model: WorkspaceModel) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 34.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(s.diffPath ?: s.gitError ?: "${s.branch} · ${s.changes.size}개 파일", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (s.diffPath != null) {
            val lines = remember(s.diff) { s.diff.lineSequence().toList() }
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                    items(lines) { line -> Text(line.ifEmpty { " " }, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 18.sp, softWrap = false,
                        color = when { s.diffKind != "diff" -> Paper; line.startsWith("+") -> Accent; line.startsWith("-") -> ErrorText; line.startsWith("@@") -> Warning; else -> Muted },
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) }
                }
            }
        } else LazyColumn(Modifier.fillMaxSize()) {
            items(s.changes, key = { it.path }) { file ->
                Row(Modifier.fillMaxWidth().clickable { model.openDiff(file) }.padding(horizontal = 14.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (file.status == "??") "+" else file.status.trim(), color = when { 'D' in file.status -> ErrorText; file.status == "??" -> Accent; else -> Warning }, fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.width(28.dp))
                    Text(file.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (file.added != "0" || file.deleted != "0") {
                        Text(" +${file.added}", color = Accent, fontSize = 10.sp); Text(" −${file.deleted}", color = ErrorText, fontSize = 10.sp)
                    }
                    Icon(Icons.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp), tint = Muted)
                }
                HorizontalDivider(Modifier.padding(start = 42.dp), color = Line)
            }
            if (s.changes.isEmpty()) item { Text(if (s.loading) "변경 사항을 확인하는 중…" else "표시할 변경 사항이 없어요.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(20.dp)) }
        }
    }
}

@Composable fun TerminalsScreen(s: UiState, model: WorkspaceModel) {
    val terminal by model.terminal.collectAsStateWithLifecycle()
    var actions by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var close by remember { mutableStateOf(false) }
    var fontSize by remember { mutableIntStateOf(12) }
    val active = s.shells.find { it.id == terminal.id }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().height(40.dp).background(Panel), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                s.shells.forEach { shell ->
                    TextButton(onClick = { model.selectTerminal(shell.id) }, contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text(shell.name + if (shell.exited) " · 종료" else "", color = if (shell.id == terminal.id) Accent else Muted, fontSize = 11.sp)
                    }
                }
            }
            IconButton(onClick = { model.newTerminal() }) { Icon(Icons.Outlined.Add, "새 터미널", Modifier.size(18.dp)) }
            Box {
                IconButton(onClick = { actions = true }) { Icon(Icons.Outlined.MoreVert, "터미널 메뉴", Modifier.size(18.dp)) }
                DropdownMenu(expanded = actions, onDismissRequest = { actions = false }) {
                    DropdownMenuItem(text = { Text("글자 크게 (${fontSize + 1})") }, onClick = { fontSize = (fontSize + 1).coerceAtMost(24) })
                    DropdownMenuItem(text = { Text("글자 작게 (${fontSize - 1})") }, onClick = { fontSize = (fontSize - 1).coerceAtLeast(8) })
                    DropdownMenuItem(text = { Text("이름 변경") }, enabled = active != null, onClick = { actions = false; name = active?.name ?: ""; rename = true })
                    DropdownMenuItem(text = { Text("터미널 종료", color = ErrorText) }, enabled = active != null, onClick = { actions = false; close = true })
                }
            }
        }
        if (terminal.id == null) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { TextButton(onClick = { model.newTerminal() }) { Text("새 터미널") } }
        else TerminalViewport(terminal, model, fontSize, Modifier.weight(1f).fillMaxWidth())
    }
    if (rename && active != null) AlertDialog(onDismissRequest = { rename = false }, title = { Text("터미널 이름") }, text = {
        Column { Text(active.cwd, color = Muted, fontSize = 11.sp); OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, modifier = Modifier.padding(top = 10.dp)) }
    }, confirmButton = { TextButton(onClick = { model.renameTerminal(active.id, name); rename = false }, enabled = name.isNotBlank()) { Text("변경") } }, dismissButton = { TextButton(onClick = { rename = false }) { Text("취소") } })
    if (close && active != null) ConfirmDialog("${active.name} 종료", "종료", dismiss = { close = false }, confirm = { model.closeTerminal(active.id); close = false }) {
        Text("이 셸과 실행 중인 명령을 종료합니다.")
    }
}
