package com.xjay512.zettashare.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

/**
 * Zapya 7.1.1 Profile & Settings screen (matches zapya_profile2.png: coral smiley avatar,
 * inline-editable device name, and crisp grouped white row cards over a subtle neutral backdrop).
 */
@Composable
fun SettingsScreen(
    controller: ZettaShareSessionController,
    useAppLinkFormat: Boolean,
    onToggleAppLink: (Boolean) -> Unit,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    onOpenHistory: () -> Unit,
    onOpenBenchmark: () -> Unit,
    onBack: () -> Unit,
    showBackArrow: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val nickname by controller.deviceNickname.collectAsStateWithLifecycle()
    val transportPreference by controller.transportPreference.collectAsStateWithLifecycle()
    var showRenameDialog by remember { mutableStateOf(false) }
    var showAdvancedTransport by remember { mutableStateOf(false) }
    var doctorReportPreview by remember { mutableStateOf<String?>(null) }
    val localIps = remember { controller.getLocalIpsSummary() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Zapya Profile Top Header
        Surface(color = MaterialTheme.colorScheme.surface) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .padding(horizontal = 12.dp),
            ) {
                if (showBackArrow) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onBack)
                            .align(Alignment.CenterStart),
                        contentAlignment = Alignment.Center,
                    ) {
                        ZettaIcon(ZettaIconKind.BACK_ARROW, tint = MaterialTheme.colorScheme.onSurface, size = 22.dp)
                    }
                }
                Text(
                    text = stringResource(R.string.tab_profile),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outline)

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Identity Banner Card (exact Zapya Profile avatar + nickname + edit pencil)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showRenameDialog = true }
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(66.dp)
                            .clip(CircleShape)
                            .background(ZettaColors.AccentCoral),
                        contentAlignment = Alignment.Center,
                    ) {
                        ZettaIcon(ZettaIconKind.PROFILE_SMILEY, tint = Color.White, size = 34.dp)
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = nickname,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            ZettaIcon(
                                kind = ZettaIconKind.EDIT_PENCIL,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                size = 18.dp,
                            )
                        }
                        Text(
                            text = if (localIps.isEmpty()) "Offline Ready" else "IP: ${localIps.first()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Quick History Shortcut Strip (matches Transfer History row in zapya_profile2.png)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ProfileActionRow(
                    icon = ZettaIconKind.HISTORY_CLOCK,
                    title = stringResource(R.string.history_tab_transfers),
                    subtitle = stringResource(R.string.history_tab_trusted),
                    onClick = onOpenHistory,
                )
            }

            // Core Transfer & Appearance Settings Group
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Theme Mode Segmented Pill Row
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.theme_mode_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val themeChoices = listOf(
                                ThemeMode.SYSTEM to R.string.theme_system,
                                ThemeMode.LIGHT to R.string.theme_light,
                                ThemeMode.DARK to R.string.theme_dark,
                            )
                            for ((mode, labelRes) in themeChoices) {
                                val selected = themeMode == mode
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (selected) ZettaColors.RoyalBlue else MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(999.dp))
                                        .clickable { onThemeModeChange(mode) },
                                ) {
                                    Text(
                                        text = stringResource(labelRes),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        modifier = Modifier.padding(vertical = 8.dp).fillMaxWidth(),
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                    // App-Link QR toggle
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Use App Link QR URL", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = if (useAppLinkFormat) {
                                    "https://${ZettaShareSessionController.LINK_BASE}/p#..."
                                } else {
                                    "osp1:... (compact offline)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = useAppLinkFormat, onCheckedChange = onToggleAppLink)
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                    // Transport Engine Override
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAdvancedTransport = !showAdvancedTransport },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    stringResource(R.string.advanced_transport_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = stringResource(R.string.advanced_transport_subtitle),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            ZettaIcon(
                                kind = if (showAdvancedTransport) ZettaIconKind.CHEVRON_DOWN else ZettaIconKind.CHEVRON_RIGHT,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                size = 18.dp,
                            )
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

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                    ProfileActionRow(
                        icon = ZettaIconKind.SHIELD_TRUST,
                        title = stringResource(R.string.connection_doctor_title),
                        subtitle = stringResource(R.string.connection_doctor_subtitle),
                        onClick = { doctorReportPreview = controller.generateScrubbedConnectionDoctorReport() },
                    )

                    if (BuildConfig.DEBUG) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                        ProfileActionRow(
                            icon = ZettaIconKind.SETTINGS_GEAR,
                            title = stringResource(R.string.benchmark_title),
                            subtitle = if (localIps.isEmpty()) "Debug tools" else "IPs: ${localIps.joinToString(", ")}",
                            onClick = onOpenBenchmark,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    if (showRenameDialog) {
        var editingName by remember(nickname) { mutableStateOf(nickname) }
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(stringResource(R.string.edit_nickname_title)) },
            text = {
                OutlinedTextField(
                    value = editingName,
                    onValueChange = { editingName = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (editingName.isNotBlank()) controller.setNickname(editingName.trim())
                        showRenameDialog = false
                    },
                    enabled = editingName.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
                ) {
                    Text(stringResource(R.string.save_label))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    doctorReportPreview?.let { reportText ->
        var copied by remember(reportText) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { doctorReportPreview = null },
            title = { Text(stringResource(R.string.connection_doctor_title)) },
            text = {
                Column(modifier = Modifier.height(300.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        text = reportText,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "Zetta Share Connection Doctor")
                            putExtra(Intent.EXTRA_TEXT, reportText)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(sendIntent, "Share Diagnostics"))
                        }
                    },
                ) {
                    Text(stringResource(R.string.share_report))
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("Connection Doctor", reportText))
                            copied = true
                        },
                    ) {
                        Text(
                            if (copied) {
                                stringResource(R.string.copied_passphrase)
                            } else {
                                stringResource(R.string.copy_text)
                            },
                        )
                    }
                    TextButton(onClick = { doctorReportPreview = null }) {
                        Text(stringResource(R.string.action_back))
                    }
                }
            },
        )
    }
}

@Composable
private fun ProfileActionRow(
    icon: ZettaIconKind,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ZettaIcon(kind = icon, tint = MaterialTheme.colorScheme.onSurface, size = 22.dp)
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ZettaIcon(kind = ZettaIconKind.CHEVRON_RIGHT, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = 18.dp)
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
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.benchmark_title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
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
            shape = RoundedCornerShape(999.dp),
            colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
            modifier = Modifier.fillMaxWidth().height(50.dp),
        ) {
            Text(stringResource(R.string.run_benchmark), fontWeight = FontWeight.Bold)
        }

        if (running) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        report?.let { r ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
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
