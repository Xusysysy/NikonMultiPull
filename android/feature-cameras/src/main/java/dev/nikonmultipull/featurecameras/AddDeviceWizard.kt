package dev.nikonmultipull.featurecameras

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nikonmultipull.discovery.DiscoveredCamera
import dev.nikonmultipull.transfer.CameraRuntimeState
import dev.nikonmultipull.transfer.CameraStatus
import kotlinx.coroutines.delay

/**
 * 添加设备引导（底栏「＋」进入）：
 *  0) 指导开启尼康「连接到计算机 / 连接至 PC」并接入同一局域网
 *  1) 相机进入显示设备名/等待连接的界面后点「开始搜索」
 *  2) 自动搜索局域网内在线设备（已连接的灰色不可选）
 *  3) 选择后连接（0x952B→0x935A 配对；相机屏幕显示「配对完成」时需在相机上按确定）→ 等到已连接
 *  4) 连接成功 → 自动返回设备页
 */
@Composable
fun AddDeviceWizard(
    statuses: List<CameraStatus>,
    onCancel: () -> Unit,
    onScan: suspend () -> List<DiscoveredCamera>,
    onConnect: suspend (host: String, port: Int) -> String?,
    onDone: () -> Unit,
) {
    var step by remember { mutableStateOf(0) }
    var found by remember { mutableStateOf<List<DiscoveredCamera>?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var scanSeq by remember { mutableStateOf(0) }
    var selected by remember { mutableStateOf<DiscoveredCamera?>(null) }
    var connecting by remember { mutableStateOf(false) }
    var connectError by remember { mutableStateOf<String?>(null) }
    var connectSeq by remember { mutableStateOf(0) }

    LaunchedEffect(scanSeq) {
        if (scanSeq == 0) return@LaunchedEffect
        scanning = true
        found = null
        val r = runCatching { onScan() }.getOrDefault(emptyList())
        found = r
        scanning = false
    }
    LaunchedEffect(connectSeq) {
        if (connectSeq == 0) return@LaunchedEffect
        val dev = selected ?: return@LaunchedEffect
        connecting = true
        connectError = null
        val err = onConnect(dev.host, dev.port)
        connecting = false
        if (err == null) step = 4 else connectError = err
    }
    LaunchedEffect(step) {
        if (step == 4) { delay(700); onDone() }
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("添加设备", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = onCancel) { Text("取消") }
        }
        Spacer(Modifier.height(8.dp))

        when (step) {
            0 -> GuideStepOne(onNext = { step = 1 })
            1 -> GuideStepTwo(onBack = { step = 0 }, onSearch = { step = 2; scanSeq++ })
            2 -> SearchStep(
                scanning = scanning, found = found, statuses = statuses,
                onRescan = { scanSeq++ }, onBack = { step = 1 },
                onPick = { d -> selected = d; step = 3; connectSeq++ },
            )
            3 -> ConnectingStep(
                host = selected?.host ?: "", port = selected?.port ?: 15740,
                connecting = connecting, error = connectError,
                onRetry = { connectSeq++ }, onBack = { step = 2 },
            )
            else -> ConnectedStep(selected?.host ?: "")
        }
    }
}

@Composable
private fun GuideStepOne(onNext: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("第 1 步 / 2：在相机上开启「连接到计算机」", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        StepLine("1", "让相机连接与手机相同的 Wi-Fi 局域网（同一路由器/热点）。")
        StepLine("2", "在相机上进入：MENU → 网络菜单 → 连接到计算机（连接至 PC），选择连接到网络并确认。")
        StepLine("3", "建议同时开启「选项 → 自动发送」，这样用相机拍照后会自动传到手机。")
        Spacer(Modifier.weight(1f))
        Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) { Text("下一步") }
    }
}

@Composable
private fun GuideStepTwo(onBack: () -> Unit, onSearch: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("第 2 步 / 2：让相机进入等待连接界面", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        StepLine("1", "完成上一步后，相机屏幕会显示相机名称（如 Z6_3_xxxx）并停留在「正在连接到计算机」的等待界面。")
        StepLine("2", "请保持相机停留在该界面（不要退出、不要休眠），然后点下方「开始搜索」。")
        Spacer(Modifier.weight(1f))
        Button(onClick = onSearch, modifier = Modifier.fillMaxWidth()) { Text("开始搜索") }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("上一步") }
    }
}

@Composable
private fun StepLine(no: String, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.size(22.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(11.dp)),
            contentAlignment = Alignment.Center,
        ) { Text(no, fontSize = 12.sp, color = MaterialTheme.colorScheme.onPrimaryContainer) }
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

private fun isConnected(d: DiscoveredCamera, statuses: List<CameraStatus>): Boolean =
    statuses.any {
        it.profile.host == d.host &&
            (it.state == CameraRuntimeState.ONLINE || it.state == CameraRuntimeState.CONNECTING || it.state == CameraRuntimeState.PAIRING)
    }

@Composable
private fun SearchStep(
    scanning: Boolean,
    found: List<DiscoveredCamera>?,
    statuses: List<CameraStatus>,
    onRescan: () -> Unit,
    onBack: () -> Unit,
    onPick: (DiscoveredCamera) -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("正在搜索局域网内的相机", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (scanning || found == null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text("扫描 15740 端口（约需 3~10 秒）…", style = MaterialTheme.typography.bodyMedium)
            }
        } else if (found.isEmpty()) {
            Text("未发现相机", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
            Text(
                "请确认：\n• 相机停在「连接到计算机」等待界面（该界面下 15740 端口才开放）\n• 相机与手机在同一 Wi-Fi 局域网\n• 相机没有休眠",
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            Text("发现 ${found.size} 个在线设备，点一个进行连接：", style = MaterialTheme.typography.bodyMedium)
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(found, key = { "found:" + it.key }) { d ->
                    val conn = isConnected(d, statuses)
                    Card(
                        Modifier.fillMaxWidth().alpha(if (conn) 0.45f else 1f)
                            .clickable(enabled = !conn) { onPick(d) },
                    ) {
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(d.name.ifBlank { d.host }, fontWeight = FontWeight.Medium)
                                Text("${d.host}:${d.port}", style = MaterialTheme.typography.bodySmall)
                            }
                            Text(
                                if (conn) "已连接" else "连接",
                                color = if (conn) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
        if (!scanning && found != null) {
            OutlinedButton(onClick = onRescan, modifier = Modifier.fillMaxWidth()) { Text("重新搜索") }
        }
        if (scanning) Spacer(Modifier.weight(1f))
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("上一步") }
    }
}

@Composable
private fun ConnectingStep(
    host: String, port: Int, connecting: Boolean, error: String?,
    onRetry: () -> Unit, onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("正在连接 $host:$port", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (error == null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text("连接中…", style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                "相机屏幕出现「配对完成」时，请在相机上按【确定】。\n按确定后手机会自动连上并开始接收相机队列里的照片。",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            Text("连接失败：$error", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Text("请确认相机仍停在「连接到计算机」界面，然后重试。", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("重试") }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回选择设备") }
        }
    }
}

@Composable
private fun ConnectedStep(host: String) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("连接成功", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(host, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
    }
}
