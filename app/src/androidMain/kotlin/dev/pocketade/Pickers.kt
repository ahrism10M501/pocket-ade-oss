package dev.pocketade

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

@Composable actual fun rememberFilePicker(multiple: Boolean, onPicked: (List<LocalFile>) -> Unit): () -> Unit {
    val context = LocalContext.current.applicationContext
    val latest by rememberUpdatedState(onPicked)
    val many = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> if (uris.isNotEmpty()) latest(uris.map { UriFile(context, it) }) }
    val one = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) latest(listOf(UriFile(context, uri))) }
    return { if (multiple) many.launch(arrayOf("*/*")) else one.launch(arrayOf("*/*")) }
}
