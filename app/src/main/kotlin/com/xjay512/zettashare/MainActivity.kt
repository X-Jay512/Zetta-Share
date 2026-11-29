package com.xjay512.zettashare

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import com.xjay512.zettashare.ui.BenchmarkScreen
import com.xjay512.zettashare.ui.ReceiveScreen
import com.xjay512.zettashare.ui.SendScreen
import com.xjay512.zettashare.ui.SettingsScreen
import dev.offlineshare.protocol.BootstrapPayload

private enum class AppScreen {
    HOME,
    SEND,
    RECEIVE,
    SETTINGS,
    BENCHMARK,
}

class MainActivity : ComponentActivity() {
    private lateinit var controller: ZettaShareSessionController
    private val deepLinkQr = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        controller = ZettaShareSessionController(applicationContext)
        handleIncomingIntent(intent)

        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                ZettaShareRoot(
                    controller = controller,
                    pendingQrText = deepLinkQr.value,
                    onConsumePendingQr = { deepLinkQr.value = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.release()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uriString = intent?.dataString ?: return
        runCatching { BootstrapPayload.decodeQrText(uriString) }
            .onSuccess { deepLinkQr.value = uriString }
    }
}

@Composable
private fun ZettaShareRoot(
    controller: ZettaShareSessionController,
    pendingQrText: String?,
    onConsumePendingQr: () -> Unit,
) {
    var screen by remember { mutableStateOf(AppScreen.HOME) }
    var useAppLinkFormat by remember { mutableStateOf(true) }
    var showHistoryDialog by remember { mutableStateOf(false) }

    val targetFromDeepLink = remember(pendingQrText) {
        if (pendingQrText == null) {
            null
        } else {
            runCatching {
                val decoded = BootstrapPayload.decodeQrText(pendingQrText)
                if ((decoded.flags and 0x01) != 0) AppScreen.SEND else AppScreen.RECEIVE
            }.getOrNull()
        }
    }
    if (targetFromDeepLink != null && screen == AppScreen.HOME) {
        screen = targetFromDeepLink
    }

    BackHandler(enabled = screen != AppScreen.HOME) {
        if (screen == AppScreen.BENCHMARK) {
            screen = AppScreen.SETTINGS
        } else {
            controller.cancelActiveSession()
            onConsumePendingQr()
            screen = AppScreen.HOME
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        val contentMod = Modifier.padding(innerPadding)
        when (screen) {
            AppScreen.HOME -> HomeScreen(
                onSend = { screen = AppScreen.SEND },
                onReceive = { screen = AppScreen.RECEIVE },
                onHistory = { showHistoryDialog = true },
                onSettings = { screen = AppScreen.SETTINGS },
                modifier = contentMod,
            )
            AppScreen.SEND -> SendScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                initialScannedQr = pendingQrText,
                onBack = {
                    onConsumePendingQr()
                    screen = AppScreen.HOME
                },
                modifier = contentMod,
            )
            AppScreen.RECEIVE -> ReceiveScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                initialScannedQr = pendingQrText,
                onBack = {
                    onConsumePendingQr()
                    screen = AppScreen.HOME
                },
                modifier = contentMod,
            )
            AppScreen.SETTINGS -> SettingsScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                onToggleAppLink = { useAppLinkFormat = it },
                onOpenBenchmark = { screen = AppScreen.BENCHMARK },
                onBack = { screen = AppScreen.HOME },
                modifier = contentMod,
            )
            AppScreen.BENCHMARK -> BenchmarkScreen(
                onBack = { screen = AppScreen.SETTINGS },
                modifier = contentMod,
            )
        }
    }

    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text(stringResource(R.string.action_history)) },
            text = { Text(stringResource(R.string.history_phase3_note)) },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) { Text("OK") }
            },
        )
    }
}

@Composable
private fun HomeScreen(
    onSend: () -> Unit,
    onReceive: () -> Unit,
    onHistory: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.SpaceBetween,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.home_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Button(
                onClick = onSend,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(76.dp),
            ) {
                Text(
                    text = stringResource(R.string.action_send),
                    style = MaterialTheme.typography.titleLarge,
                )
            }

            OutlinedButton(
                onClick = onReceive,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(76.dp),
            ) {
                Text(
                    text = stringResource(R.string.action_receive),
                    style = MaterialTheme.typography.titleLarge,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            TextButton(onClick = onHistory) {
                Text(text = stringResource(R.string.action_history))
            }
            TextButton(onClick = onSettings) {
                Text(text = stringResource(R.string.action_settings))
            }
        }
    }
}
