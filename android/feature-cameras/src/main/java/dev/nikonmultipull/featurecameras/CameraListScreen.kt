package dev.nikonmultipull.featurecameras

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nikonmultipull.transfer.CameraRuntimeState
import dev.nikonmultipull.transfer.CameraStatus

/**
 * 设备页（表格）：已保存的相机 —— 设备 / 状态 / 下载进度 / 操作（丢弃队列、移除）。
 * 不显示已下载的照片列表；每个相机显示当前下载进度条。
 */
@Composable
fun DevicesScreen(
    statuses: List<CameraStatus>,
    onDiscardQueue: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var pendingRemove by remember { mutableStateOf<CameraStatus?>(null) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text("设备（${statuses.size}）", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("设备", Modifier.weight(1.5f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
            Text("状态", Modifier.weight(0.95f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
            Text("下载", Modifier.weight(1.25f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
            Text("操作", Modifier.width(96.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline, textAlign = TextAlign.End)
        }
        HorizontalDivider()
        if (statuses.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "还没有设备\n点下方「＋」添加相机",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.outline,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f)) {
                items(statuses, key = { "dev:" + it.profile.id }) { st ->
                    DeviceRow(st = st, onDiscardQueue = onDiscardQueue, onRemove = { pendingRemove = st })
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
    pendingRemove?.let { st ->
        val name = st.profile.displayName.ifBlank { st.profile.host }
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("移除设备？") },
            text = { Text("将断开与「$name」的连接并删除该设备配置。\n已保存到手机的照片不受影响，重新连接时可再次添加。") },
            confirmButton = {
                TextButton(onClick = { onRemove(st.profile.id); pendingRemove = null }) {
                    Text("移除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { pendingRemove = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun DeviceRow(st: CameraStatus, onDiscardQueue: (String) -> Unit, onRemove: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1.5f).padding(end = 4.dp)) {
            Text(
                st.profile.displayName.ifBlank { st.profile.host },
                fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${st.profile.host}:${st.profile.port}",
                fontSize = 10.sp, color = MaterialTheme.colorScheme.outline,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(Modifier.weight(0.95f).padding(end = 4.dp)) {
            Text(
                stateLabel(st.state), color = stateColor(st.state), fontSize = 11.sp,
                fontWeight = FontWeight.Medium, lineHeight = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (st.downloaded > 0) {
                Text("已存 ${st.downloaded} 张", fontSize = 9.sp, color = MaterialTheme.colorScheme.outline, maxLines = 1)
            }
        }
        Column(Modifier.weight(1.25f).padding(end = 4.dp)) {
            val t = st.transfer
            if (t != null) {
                Text("下载中", color = MaterialTheme.colorScheme.primary, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Text(
                    if (t.speedBps > 0) fmtSpeed(t.speedBps) else "…",
                    fontSize = 10.sp, color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text("—", fontSize = 11.sp, color = MaterialTheme.colorScheme.outline)
            }
        }
        Row(Modifier.width(96.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { onDiscardQueue(st.profile.id) },
                enabled = st.state == CameraRuntimeState.ONLINE,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                modifier = Modifier.height(30.dp),
            ) { Text("丢弃队列", fontSize = 11.sp) }
            IconButton(onClick = { onRemove(st.profile.id) }, modifier = Modifier.size(30.dp)) {
                Icon(
                    Icons.Filled.DeleteOutline, contentDescription = "移除",
                    tint = MaterialTheme.colorScheme.outline, modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

fun fmtSize(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> String.format("%.1f KB", n / 1024.0)
    else -> String.format("%.1f MB", n / 1024.0 / 1024.0)
}

fun fmtSpeed(bps: Long): String = when {
    bps <= 0 -> "…"
    bps < 1024 -> "$bps B/s"
    bps < 1024 * 1024 -> String.format("%.1f KB/s", bps / 1024.0)
    else -> String.format("%.1f MB/s", bps / 1024.0 / 1024.0)
}

fun stateLabel(s: CameraRuntimeState): String = when (s) {
    CameraRuntimeState.UNPAIRED -> "未配对"
    CameraRuntimeState.OFFLINE -> "离线·重连中"
    CameraRuntimeState.CONNECTING -> "连接中…"
    CameraRuntimeState.PAIRING -> "配对中…"
    CameraRuntimeState.ONLINE -> "已连接"
    CameraRuntimeState.ERROR -> "出错"
}

@Composable
fun stateColor(s: CameraRuntimeState) = when (s) {
    CameraRuntimeState.ONLINE -> MaterialTheme.colorScheme.primary
    CameraRuntimeState.CONNECTING, CameraRuntimeState.PAIRING -> MaterialTheme.colorScheme.tertiary
    CameraRuntimeState.ERROR, CameraRuntimeState.OFFLINE -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.outline
}
