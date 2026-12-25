package dev.nikonmultipull.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import dev.nikonmultipull.featurecameras.CameraListScreen
import dev.nikonmultipull.featurecameras.TransferRecordsScreen
import dev.nikonmultipull.featuresettings.SettingsScreen
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.TransferRecord
import dev.nikonmultipull.discovery.DiscoveredCamera
import dev.nikonmultipull.transfer.CameraCoordinator
import dev.nikonmultipull.transfer.CameraStatus
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val app get() = application as NmpApp
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 允许则显示通知 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android 13+ 通知权限（前台服务通知需要）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { MaterialTheme { AppRoot(app) } }
    }
}

@Composable
private fun AppRoot(app: NmpApp) {
    var tab by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val statuses by app.coordinator.statuses.collectAsState()
    val logs by app.coordinator.logs.collectAsState()
    val discovered by app.discovery.found.collectAsState()
    val records by app.transferRepo.recordsFlow.collectAsState(initial = emptyList())
    val settings by app.settingsRepo.settings.collectAsState(initial = dev.nikonmultipull.data.AppSettings())
    var scanning by remember { mutableStateOf(false) }
    var serviceStarted by remember { mutableStateOf(false) }

    // 首次进入启动前台服务
    LaunchedEffect(Unit) {
        if (!serviceStarted) { serviceStarted = true; runCatching { PullService.start(app) } }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Filled.CameraAlt, null) }, label = { Text("相机") })
                NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Filled.SwapHoriz, null) }, label = { Text("传输") })
                NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Filled.Settings, null) }, label = { Text("设置") })
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when (tab) {
            0 -> CameraListScreen(
                statuses = statuses.values.sortedBy { it.profile.id },
                discovered = discovered,
                scanning = scanning,
                onScan = { scanning = true; app.discovery.startScan() },
                onStopScan = { scanning = false; app.discovery.stopScan() },
                onAddDiscovered = { d: DiscoveredCamera ->
                    scope.launch {
                        val profile = CameraProfile(
                            id = "${d.host}:${d.port}", displayName = d.name.ifBlank { d.host }, host = d.host, port = d.port,
                            serial = d.serial, model = d.model, autoPull = true,
                        )
                        app.profileStore.upsert(profile)
                        app.coordinator.addOrUpdate(profile)
                    }
                },
                onAddManual = { host, port ->
                    scope.launch {
                        val profile = CameraProfile(id = "manual-$host:$port", displayName = host, host = host, port = port, autoPull = true)
                        app.profileStore.upsert(profile)
                        app.coordinator.addOrUpdate(profile)
                    }
                },
                onPair = { id, pin ->
                    scope.launch {
                        runCatching { app.coordinator.pair(id, pin) }.onFailure { e ->
                            app.coordinator.addOrUpdate(statuses[id]?.profile ?: return@onFailure)
                            android.util.Log.w("NmpApp", "pair failed: ${e.message}")
                        }
                    }
                },
                onToggleAutoPull = { id, enabled ->
                    app.coordinator.setAutoPull(id, enabled)
                },
                onRemove = { id ->
                    scope.launch { app.coordinator.remove(id); app.profileStore.remove(id) }
                },
                onOpenSettings = { tab = 2 },
            )
            1 -> TransferRecordsScreen(records = records, onRetry = { key -> scope.launch { app.coordinator.retryRecord(key) } })
            else -> SettingsScreen(
                settings = settings,
                logs = logs,
                onSave = { s ->
                    scope.launch {
                        app.settingsRepo.update { s }
                        app.coordinator.applySettings(s)
                    }
                },
                onExportLogs = {
                    scope.launch {
                        val file = java.io.File(app.getExternalFilesDir(null), "nmp-logs-${System.currentTimeMillis()}.txt")
                        file.parentFile?.mkdirs()
                        file.writeText(logs.joinToString("\n") { "${it.at} [${it.level}] ${it.message}" })
                        app.coordinator.addLog("INFO", "日志已导出: ${file.absolutePath}")
                    }
                },
            )
        }
    }
}
