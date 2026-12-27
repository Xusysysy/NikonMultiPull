package dev.nikonmultipull.featuresettings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.transfer.CameraCoordinator

/** 设置页（最简）：保存目录 + 多机同文件夹开关 + 日志 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    logs: List<CameraCoordinator.LogEntry>,
    onSave: (AppSettings) -> Unit,
    onExportLogs: () -> Unit,
) {
    var saveDir by remember(settings.saveDir) { mutableStateOf(settings.saveDir) }
    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("设置", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("多机照片传到同一个文件夹", fontWeight = FontWeight.Medium)
                        Text(
                            "开启后所有相机、所有日期的照片都直接保存到 Pictures/NikonMultiPull/，忽略机器与日期差异",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                    Switch(
                        checked = settings.singleFolder,
                        onCheckedChange = { onSave(settings.copy(singleFolder = it)) },
                    )
                }
                OutlinedTextField(saveDir, { saveDir = it }, label = { Text("保存目录（如 Pictures/NikonMultiPull）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onSave(settings.copy(saveDir = saveDir.ifBlank { settings.saveDir })) }) { Text("保存") }
                    OutlinedButton(onClick = onExportLogs) { Text("导出日志") }
                }
                Text("日志（${logs.size}）", style = MaterialTheme.typography.titleSmall)
            }
        }
        items(logs.takeLast(200).reversed()) { l ->
            Text(
                "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(l.at))} [${l.level}] ${l.message}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
