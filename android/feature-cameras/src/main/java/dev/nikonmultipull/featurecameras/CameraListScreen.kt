package dev.nikonmultipull.featurecameras

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import dev.nikonmultipull.data.TransferRecord
import dev.nikonmultipull.data.TransferStatus
import dev.nikonmultipull.discovery.DiscoveredCamera
import dev.nikonmultipull.transfer.CameraRuntimeState
import dev.nikonmultipull.transfer.CameraStatus

/**
 * 最简主页：扫描/添加 IP → 相机卡片（配对/移除）→ 照片记录。
 * 连接/拉取全自动（连接后一直挂起 0x9010，相机拍照即自动下载）；无需手动选模式。
 */
@Composable
fun CameraListScreen(
    statuses: List<CameraStatus>,
    discovered: List<DiscoveredCamera>,
    scanning: Boolean,
    records: List<TransferRecord>,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
    onAddDiscovered: (DiscoveredCamera) -> Unit,
    onAddManual: (String, Int) -> Unit,
    onPair: (cameraId: String) -> Unit,
    onRemove: (cameraId: String) -> Unit,
) {
    var showManual by remember { mutableStateOf(false) }
    var pairTarget by remember { mutableStateOf<String?>(null) }
    val photos = records.sortedByDescending { it.updatedAt }.take(100)

    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = if (scanning) onStopScan else onScan) { Text(if (scanning) "停止扫描" else "扫描相机") }
                OutlinedButton(onClick = { showManual = true }) { Text("添加 IP") }
                if (scanning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        }
        if (discovered.isNotEmpty()) {
            item { Text("发现的相机（${discovered.size}）", style = MaterialTheme.typography.labelLarge) }
            items(discovered, key = { "disc:" + it.key }) { d ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(d.name.ifBlank { d.host }, fontWeight = FontWeight.Medium)
                        Text("${d.host}:${d.port}", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = { onAddDiscovered(d) }) { Text("添加") }
                }
            }
        }
        item { Text("相机（${statuses.size}）", style = MaterialTheme.typography.titleMedium) }
        if (statuses.isEmpty()) {
            item { Text("还没有相机：相机进入「网络菜单 → 连接到计算机」后点「扫描相机」，或点「添加 IP」。", style = MaterialTheme.typography.bodyMedium) }
        }
        items(statuses, key = { "cam:" + it.profile.id }) { st ->
            CameraCard(st = st, onPair = { pairTarget = st.profile.id }, onRemove = { onRemove(st.profile.id) })
        }
        item { Text("照片（${records.size}）", style = MaterialTheme.typography.titleMedium) }
        if (photos.isEmpty()) {
            item { Text("还没有照片：相机连接后，用相机快门拍照（需开启「自动发送」），照片会自动保存。", style = MaterialTheme.typography.bodyMedium) }
        }
        items(photos, key = { "photo:" + it.dedupeKey }) { r -> PhotoRow(r) }
    }

    if (showManual) {
        var host by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("15740") }
        AlertDialog(
            onDismissRequest = { showManual = false },
            title = { Text("添加相机 IP") },
            text = {
                Column {
                    Text("相机需与手机在同一 Wi-Fi。相机上进入：网络菜单 → 连接到计算机。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(host, { host = it }, label = { Text("IP 地址，例如 10.234.123.133") }, singleLine = true)
                    OutlinedTextField(port, { port = it.filter { c -> c.isDigit() } }, label = { Text("端口") }, singleLine = true)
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

    pairTarget?.let { id ->
        val name = statuses.firstOrNull { it.profile.id == id }?.profile?.displayName ?: id
        AlertDialog(
            onDismissRequest = { pairTarget = null },
            title = { Text("配对 — $name") },
            text = {
                Text(
                    "请先在相机上进入：网络菜单 → 连接到计算机（屏幕显示相机名/配对界面）。" +
                        "点「开始配对」后，相机屏幕会显示 PIN 或「配对完成」，按相机上的 OK 即可；以后自动重连。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = { TextButton(onClick = { onPair(id); pairTarget = null }) { Text("开始配对") } },
            dismissButton = { TextButton(onClick = { pairTarget = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun CameraCard(st: CameraStatus, onPair: () -> Unit, onRemove: () -> Unit) {
    val needPair = !st.profile.paired || st.state == CameraRuntimeState.UNPAIRED ||
        (st.lastError?.contains("InitFail") == true || st.lastError?.contains("配对") == true)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(st.profile.displayName.ifBlank { st.profile.host }, fontWeight = FontWeight.SemiBold)
                    Text("${st.profile.host}:${st.profile.port} · 已拉取 ${st.downloaded} 张", style = MaterialTheme.typography.bodySmall)
                }
                Text(stateLabel(st.state), color = stateColor(st.state), fontWeight = FontWeight.Medium)
            }
            st.lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (needPair) Button(onClick = onPair) { Text("配对") }
                TextButton(onClick = onRemove) { Text("移除") }
            }
        }
    }
}

@Composable
private fun PhotoRow(r: TransferRecord) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.originalFilename, fontWeight = FontWeight.Medium)
                Text("${r.cameraName.ifBlank { r.cameraId }} · ${fmtSize(r.size)}", style = MaterialTheme.typography.bodySmall)
            }
            Text(recordLabel(r.status), color = if (r.status == TransferStatus.FAILED) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        }
    }
}

private fun fmtSize(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> String.format("%.1f KB", n / 1024.0)
    else -> String.format("%.2f MB", n / 1024.0 / 1024.0)
}

private fun recordLabel(s: TransferStatus): String = when (s) {
    TransferStatus.QUEUED -> "排队中"
    TransferStatus.DOWNLOADING -> "下载中…"
    TransferStatus.PAUSED -> "已暂停·自动续传"
    TransferStatus.DONE -> "完成"
    TransferStatus.FAILED -> "失败"
}

fun stateLabel(s: CameraRuntimeState): String = when (s) {
    CameraRuntimeState.UNPAIRED -> "未配对"
    CameraRuntimeState.OFFLINE -> "离线·自动重连"
    CameraRuntimeState.CONNECTING -> "连接中…"
    CameraRuntimeState.PAIRING -> "配对中…"
    CameraRuntimeState.ONLINE -> "已连接"
    CameraRuntimeState.DOWNLOADING -> "下载中…"
    CameraRuntimeState.ERROR -> "出错"
}

@Composable
fun stateColor(s: CameraRuntimeState) = when (s) {
    CameraRuntimeState.ONLINE, CameraRuntimeState.DOWNLOADING -> MaterialTheme.colorScheme.primary
    CameraRuntimeState.CONNECTING, CameraRuntimeState.PAIRING -> MaterialTheme.colorScheme.tertiary
    CameraRuntimeState.ERROR, CameraRuntimeState.OFFLINE -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.outline
}
