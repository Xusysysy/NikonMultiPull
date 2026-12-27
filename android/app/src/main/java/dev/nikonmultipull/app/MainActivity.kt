package dev.nikonmultipull.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.discovery.DiscoveredCamera
import dev.nikonmultipull.featurecameras.AddDeviceWizard
import dev.nikonmultipull.featurecameras.DevicesScreen
import dev.nikonmultipull.featuresettings.SettingsScreen
import dev.nikonmultipull.transfer.CameraRuntimeState
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

class MainActivity : ComponentActivity() {
    private val app get() = application as NmpApp
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 允许则显示通知 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { MaterialTheme { AppRoot(app) } }
    }
}

/**
 * 底部导航：左「设备」/ 中「＋（添加设备）」/ 右「设置」。
 * 内容区使用 Scaffold 的 padding（含顶部状态栏安全区域 + 底部导航栏）。
 */
@Composable
private fun AppRoot(app: NmpApp) {
    var tab by remember { mutableStateOf(0) } // 0 设备, 1 设置
    var showWizard by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val statuses by app.coordinator.statuses.collectAsState()
    val logs by app.coordinator.logs.collectAsState()
    val settings by app.settingsRepo.settings.collectAsState(initial = dev.nikonmultipull.data.AppSettings())
    var serviceStarted by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!serviceStarted) { serviceStarted = true; runCatching { PullService.start(app) } }
    }

    // 引导页用：TCP 扫描本机网段 15740；连接 = 建 profile（如需）→ 0x952B→0x935A 配对 → 等相机按确定后连上
    val scanDevices: suspend () -> List<DiscoveredCamera> = {
        app.discovery.scanTcp(app.settingsRepo.current().cameraPort)
    }
    val connectDevice: suspend (String, Int) -> String? = { host, port ->
        try {
            val id = "$host:$port"
            val existing = app.profileStore.all().firstOrNull { it.id == id }
            val profile = existing ?: CameraProfile(id = id, displayName = host, host = host, port = port, autoPull = true)
            if (existing == null) app.profileStore.upsert(profile)
            app.coordinator.addOrUpdate(profile)
            if (!profile.paired || profile.guidHex == null) app.coordinator.pair(id)
            withTimeout(120_000) {
                app.coordinator.statuses.map { it[id]?.state }.filter { it == CameraRuntimeState.ONLINE }.first()
            }
            null
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0 && !showWizard,
                    onClick = { showWizard = false; tab = 0 },
                    icon = { Icon(Icons.Filled.CameraAlt, contentDescription = null) },
                    label = { Text("设备") },
                )
                NavigationBarItem(
                    selected = showWizard,
                    onClick = { showWizard = true },
                    icon = { Icon(Icons.Filled.Add, contentDescription = "添加设备", modifier = Modifier.size(28.dp)) },
                    label = { Text("添加") },
                )
                NavigationBarItem(
                    selected = tab == 1 && !showWizard,
                    onClick = { showWizard = false; tab = 1 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    label = { Text("设置") },
                )
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                showWizard -> AddDeviceWizard(
                    statuses = statuses.values.sortedBy { it.profile.id },
                    onCancel = { showWizard = false },
                    onScan = scanDevices,
                    onConnect = connectDevice,
                    onDone = { showWizard = false; tab = 0 },
                )
                tab == 0 -> DevicesScreen(
                    statuses = statuses.values.sortedBy { it.profile.id },
                    onDiscardQueue = { id ->
                        val connected = app.coordinator.discardQueue(id)
                        android.widget.Toast.makeText(
                            context,
                            if (connected) "已丢弃队列中的照片（不保存）" else "相机未连接：已清理本地未完成记录",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    },
                    onRemove = { id -> scope.launch { app.coordinator.remove(id); app.profileStore.remove(id) } },
                )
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
}
