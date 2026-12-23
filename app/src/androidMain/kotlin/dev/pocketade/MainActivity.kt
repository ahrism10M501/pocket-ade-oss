package dev.pocketade

import dev.pocketade.res.*

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

class MainActivity : ComponentActivity() {
    private val model: WorkspaceModel by viewModels { viewModelFactory { initializer { WorkspaceModel(AndroidPlatform(application)) } } }
    private val installer = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        InstallReceiver.activityResult(this, it.resultCode, it.data)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) model.notificationsAllowed()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val justUpdated = InstallReceiver.completeIfInstalled(this)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        if (justUpdated && model.state.value.paired) model.connect()
        if (BuildConfig.DEBUG && intent.getBooleanExtra("debugPairing", false)) {
            val file = java.io.File(filesDir, "debug-pairing.json")
            if (file.exists()) { val raw = file.readText(); file.delete(); model.importPairing(raw) }
        }
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) model.onForeground() else if (event == Lifecycle.Event.ON_STOP) model.onBackground()
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                InstallReceiver.pending.filterNotNull().collect { intent ->
                    InstallReceiver.pending.value = null
                    runCatching { installer.launch(intent) }.onFailure {
                        InstallReceiver.messages.value = "시스템 설치 화면을 열지 못했어요. 앱을 연 상태에서 다시 업데이트해 주세요."
                    }
                }
            }
        }
        if (savedInstanceState == null) openNotified(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) { model.state.first { it.working }; askForNotifications() }
        }
        setContent { PocketTheme { PocketApp(model) } }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); openNotified(intent) }
    /** A tapped notification names its conversation. */
    private fun openNotified(intent: Intent?) {
        val id = intent?.getStringExtra(Alerts.EXTRA_SESSION) ?: return
        intent.removeExtra(Alerts.EXTRA_SESSION)
        model.openNotified(id)
    }
    /** Asked once, when the first prompt runs: that is when "tell me when it is done" makes sense. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("alerts", MODE_PRIVATE)
        if (prefs.getBoolean("asked", false)) return
        prefs.edit { putBoolean("asked", true) }
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
