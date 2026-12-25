package dev.nikonmultipull.featuresettings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import dev.nikonmultipull.data.AppSettings
import dev.nikonmultipull.transfer.CameraCoordinator

/** 设置页：轮询间隔、并发数、保存目录、日志级别、导出日志 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    logs: List<CameraCoordinator.LogEntry>,
    onSave: (AppSettings) -> Unit,
    onExportLogs: () -> Unit,
) {
    var poll by remember(settings.pollIntervalMs) { mutableStateOf(settings.pollIntervalMs.toString()) }
    var reconcile by remember(settings.reconcileIntervalMs) { mutableStateOf(settings.reconcileIntervalMs.toString()) }
    var concurrency by remember(settings.downloadConcurrency) { mutableStateOf(settings.downloadConcurrency.toString()) }
    var saveDir by remember(settings.saveDir) { mutableStateOf(settings.saveDir) }
    var logLevel by remember(settings.logLevel) { mutableStateOf(settings.logLevel) }
    var port by remember(settings.cameraPort) { mutableStateOf(settings.cameraPort.toString()) }
    var retries by remember(settings.objectNotReadyRetries) { mutableStateOf(settings.objectNotReadyRetries.toString()) }
    var timeout by remember(settings.transferTimeoutMs) { mutableStateOf(settings.transferTimeoutMs.toString()) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("设置", style = MaterialTheme.typography.titleMedium)
        NumberField("事件轮询间隔 (ms)", poll, { poll = it })
        NumberField("对账间隔 (ms)", reconcile, { reconcile = it })
        NumberField("全局下载并发", concurrency, { concurrency = it })
        NumberField("PTP/IP 端口", port, { port = it })
        NumberField("对象未就绪重试次数", retries, { retries = it })
        NumberField("单次传输超时 (ms)", timeout, { timeout = it })
        OutlinedTextField(saveDir, { saveDir = it }, label = { Text("保存目录（MediaStore 相对路径）") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(logLevel, { logLevel = it }, label = { Text("日志级别（DEBUG/INFO/WARN/ERROR）") }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                onSave(settings.copy(
                    pollIntervalMs = poll.toIntOrNull()?.coerceAtLeast(100) ?: settings.pollIntervalMs,
                    reconcileIntervalMs = reconcile.toIntOrNull()?.coerceAtLeast(2000) ?: settings.reconcileIntervalMs,
                    downloadConcurrency = concurrency.toIntOrNull()?.coerceIn(1, 16) ?: settings.downloadConcurrency,
                    cameraPort = port.toIntOrNull()?.coerceIn(1, 65535) ?: settings.cameraPort,
                    objectNotReadyRetries = retries.toIntOrNull()?.coerceIn(0, 30) ?: settings.objectNotReadyRetries,
                    transferTimeoutMs = timeout.toIntOrNull()?.coerceAtLeast(5000) ?: settings.transferTimeoutMs,
                    saveDir = saveDir.ifBlank { settings.saveDir },
                    logLevel = logLevel.ifBlank { "INFO" },
                ))
            }) { Text("保存设置") }
            OutlinedButton(onClick = onExportLogs) { Text("导出日志") }
        }
        Text("最近日志（${logs.size}）", style = MaterialTheme.typography.titleSmall)
        logs.takeLast(200).reversed().forEach { l ->
            Text("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(l.at))} [${l.level}] ${l.message}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun NumberField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { onChange(it.filter { c -> c.isDigit() }) }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
}
