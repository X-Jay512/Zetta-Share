package com.xjay512.zettashare.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.BuildConfig
import com.xjay512.zettashare.R
import com.xjay512.zettashare.benchmark.BenchmarkReport
import com.xjay512.zettashare.benchmark.BenchmarkRunner
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import dev.offlineshare.transport.TransportPreference
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun SettingsScreen(
    controller: ZettaShareSessionController,
    useAppLinkFormat: Boolean,
    onToggleAppLink: (Boolean) -> Unit,
    onOpenBenchmark: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val nickname by controller.deviceNickname.collectAsStateWithLifecycle()
    val transportPreference by controller.transportPreference.collectAsStateWithLifecycle()
    var editingName by remember(nickname) { mutableStateOf(nickname) }
    var showAdvancedTransport by remember { mutableStateOf(false) }
    val localIps = remember { controller.getLocalIpsSummary() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.action_settings), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onBack) { Text(stringResource(R.string.action_back)) }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Device Nickname", style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = editingName,
                    onValueChange = { editingName = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { controller.setNickname(editingName) },
                    enabled = editingName.isNotBlank() && editingName.trim() != nickname,
                ) {
                    Text("Save")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Use App Link QR URL", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = if (useAppLinkFormat) {
                            "https://${ZettaShareSessionController.LINK_BASE}/p#..."
                        } else {
                            "osp1:... (compact offline)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                Switch(checked = useAppLinkFormat, onCheckedChange = onToggleAppLink)
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Local Network IPs", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = if (localIps.isEmpty()) "None active" else localIps.joinToString(", "),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvancedTransport = !showAdvancedTransport },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.advanced_transport_title), style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = stringResource(R.string.advanced_transport_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { showAdvancedTransport = !showAdvancedTransport }) {
                        Text(if (showAdvancedTransport) "Hide" else "Configure")
                    }
                }
                if (showAdvancedTransport) {
                    val options = listOf(
                        TransportPreference.AUTO to stringResource(R.string.transport_auto),
                        TransportPreference.LAN_ONLY to stringResource(R.string.transport_lan_only),
                        TransportPreference.WIFI_DIRECT_ONLY to stringResource(R.string.transport_wifi_direct_only),
                        TransportPreference.LOCAL_HOTSPOT_ONLY to stringResource(R.string.transport_hotspot_only),
                    )
                    for ((pref, label) in options) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { controller.setTransportPreference(pref) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = transportPreference == pref,
                                onClick = { controller.setTransportPreference(pref) },
                            )
                            Text(text = label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }

        if (BuildConfig.DEBUG) {
            OutlinedButton(
                onClick = onOpenBenchmark,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text(stringResource(R.string.benchmark_title))
            }
        }
    }
}

@Composable
fun BenchmarkScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<BenchmarkReport?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.benchmark_title), style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onBack) { Text(stringResource(R.string.action_back)) }
        }

        Button(
            onClick = {
                running = true
                error = null
                scope.launch {
                    runCatching { BenchmarkRunner.runAll(context) }
                        .onSuccess { report = it }
                        .onFailure { error = it.message ?: "Benchmark failed" }
                    running = false
                }
            },
            enabled = !running,
            modifier = Modifier.fillMaxWidth().height(54.dp),
        ) {
            Text(stringResource(R.string.run_benchmark))
        }

        if (running) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        report?.let { r ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricRow("Sample Size", "${r.sampleSizeMb} MiB (256 KB pool)")
                    MetricRow("Disk Write (fsync)", String.format(Locale.US, "%.1f MB/s", r.diskWriteMbPerSec))
                    MetricRow("Disk Read", String.format(Locale.US, "%.1f MB/s", r.diskReadMbPerSec))
                    MetricRow("Raw Loopback Socket", String.format(Locale.US, "%.1f MB/s", r.rawSocketMbPerSec))
                    MetricRow("TLS + SHA-256 Pipeline", String.format(Locale.US, "%.1f MB/s", r.fullPipelineMbPerSec))
                    MetricRow(
                        "Pipeline / Raw Ratio",
                        String.format(Locale.US, "%.1f%% (target >= 80%%)", r.pipelineToRawPercent),
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}
