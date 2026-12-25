package dev.nikonmultipull.featurecameras

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.discovery.DiscoveredCamera
import dev.nikonmultipull.transfer.CameraRuntimeState
import dev.nikonmultipull.transfer.CameraStatus

/** 相机列表页：已发现/已配对/在线/离线/下载中/错误；扫描局域网、手动 IP、PIN 配对、自动拉取开关 */
@Composable
fun CameraListScreen(
    statuses: List<CameraStatus>,
    discovered: List<DiscoveredCamera>,
    scanning: Boolean,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onAddDiscovered: (DiscoveredCamera) -> Unit,
    onAddManual: (String, Int) -> Unit,
    onPair: (cameraId: String, pin: String) -> Unit,
    onToggleAutoPull: (cameraId: String, enabled: Boolean) -> Unit,
    onRemove: (cameraId: String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var showManual by remember { mutableStateOf(false) }
    var pinTarget by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = if (scanning) onStopScan else onScan) { Text(if (scanning) "停止扫描" else "扫描局域网") }
            OutlinedButton(onClick = { showManual = true }) { Text("手动添加 IP") }
            OutlinedButton(onClick = onOpenSettings) { Text("设置") }
            if (scanning) CircularProgressIndicator(Modifier.height(20.dp), strokeWidth = 2.dp)
        }
        Spacer(Modifier.height(8.dp))
        if (discovered.isNotEmpty()) {
            Text("发现 ${discovered.size} 个候选", style = MaterialTheme.typography.labelLarge)
            LazyColumn(Modifier.weight(0.35f)) {
                items(discovered, key = { it.key }) { d ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name.ifBlank { d.host }, fontWeight = FontWeight.Medium)
                            Text("${d.host}:${d.port} · ${d.source.name}${d.serial?.let { " · SN $it" } ?: ""}", style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedButton(onClick = { onAddDiscovered(d) }) { Text("添加") }
                    }
                }
            }
        }
        Text("相机（${statuses.size}）", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(vertical = 6.dp))
        if (statuses.isEmpty()) {
            Text("还没有相机。点「扫描局域网」发现 _ptp._tcp 服务，或「手动添加 IP」。", style = MaterialTheme.typography.bodyMedium)
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(statuses, key = { it.profile.id }) { st ->
                CameraCard(
                    st = st,
                    onPair = { pinTarget = st.profile.id },
                    onToggleAutoPull = { onToggleAutoPull(st.profile.id, it) },
                    onRemove = { onRemove(st.profile.id) },
                )
            }
        }
        errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }

    if (showManual) {
        var host by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("15740") }
        AlertDialog(
            onDismissRequest = { showManual = false },
            title = { Text("手动添加相机 IP") },
            text = {
                Column {
                    Text("相机与本机需在同一 Wi-Fi/AP（STA 模式），PTP/IP 端口默认 15740。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(host, { host = it }, label = { Text("IP 地址，如 192.168.1.50") }, singleLine = true)
                    OutlinedTextField(port, { port = it }, label = { Text("端口") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (host.isNotBlank()) { onAddManual(host.trim(), port.toIntOrNull() ?: 15740); showManual = false }
                }) { Text("添加") }
            },
            dismissButton = { TextButton(onClick = { showManual = false }) { Text("取消") } },
        )
    }

    pinTarget?.let { id ->
        var pin by remember { mutableStateOf("") }
        val name = statuses.firstOrNull { it.profile.id == id }?.profile?.displayName ?: id
        AlertDialog(
            onDismissRequest = { pinTarget = null },
            title = { Text("输入 PIN — $name") },
            text = {
                Column {
                    Text("首次配对需要输入相机屏幕显示的 PIN。配对成功后 GUID 会持久化，之后自动重连。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(pin, { pin = it.filter { c -> c.isDigit() } }, label = { Text("PIN（2~8 位数字）") }, singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = { if (pin.length >= 2) { onPair(id, pin); pinTarget = null } }) { Text("配对") }
            },
            dismissButton = { TextButton(onClick = { pinTarget = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun CameraCard(st: CameraStatus, onPair: () -> Unit, onToggleAutoPull: (Boolean) -> Unit, onRemove: () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(st.profile.displayName.ifBlank { st.profile.host }, fontWeight = FontWeight.SemiBold)
                    Text("${st.profile.host}:${st.profile.port}" + (st.profile.serial?.let { " · SN $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                }
                Text(stateLabel(st.state), color = stateColor(st.state), fontWeight = FontWeight.Medium)
            }
            Text(
                "配对：${if (st.profile.paired) "已配对（GUID 已保存）" else "未配对"} · 队列 ${st.queueLength} · 已拉取 ${st.downloaded}",
                style = MaterialTheme.typography.bodySmall,
            )
            st.lastPhotoPath?.let { Text("最近下载：${it.substringAfterLast('/')}", style = MaterialTheme.typography.bodySmall) }
            st.lastError?.let { Text("最后错误：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!st.profile.paired || st.state == CameraRuntimeState.UNPAIRED) {
                    Button(onClick = onPair) { Text(if (st.profile.paired) "重新配对" else "输入 PIN 配对") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("自动拉取", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = st.profile.autoPull, onCheckedChange = onToggleAutoPull)
                }
                TextButton(onClick = onRemove) { Text("移除") }
            }
        }
    }
}

fun stateLabel(s: CameraRuntimeState): String = when (s) {
    CameraRuntimeState.UNPAIRED -> "未配对"
    CameraRuntimeState.OFFLINE -> "离线"
    CameraRuntimeState.CONNECTING -> "连接中"
    CameraRuntimeState.PAIRING -> "配对中"
    CameraRuntimeState.ONLINE -> "在线"
    CameraRuntimeState.DOWNLOADING -> "下载中"
    CameraRuntimeState.ERROR -> "错误"
}

@Composable
fun stateColor(s: CameraRuntimeState) = when (s) {
    CameraRuntimeState.ONLINE -> MaterialTheme.colorScheme.primary
    CameraRuntimeState.DOWNLOADING, CameraRuntimeState.CONNECTING, CameraRuntimeState.PAIRING -> MaterialTheme.colorScheme.tertiary
    CameraRuntimeState.ERROR -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.outline
}

/** 传输记录页：成功/失败/重试，可手动重试 */
@Composable
fun TransferRecordsScreen(records: List<dev.nikonmultipull.data.TransferRecord>, onRetry: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { Text("传输记录（${records.size}）", style = MaterialTheme.typography.titleMedium) }
        items(records, key = { it.dedupeKey }) { r ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.originalFilename, fontWeight = FontWeight.Medium)
                            Text("${r.cameraName} · ${r.size} B · 尝试 ${r.attempts} 次", style = MaterialTheme.typography.bodySmall)
                        }
                        Text(r.status.name, color = if (r.status.name == "FAILED") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }
                    r.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    r.finalPath?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (r.status.name == "FAILED" || r.status.name == "PAUSED") {
                        OutlinedButton(onClick = { onRetry(r.dedupeKey) }) { Text("重试") }
                    }
                }
            }
        }
    }
}
