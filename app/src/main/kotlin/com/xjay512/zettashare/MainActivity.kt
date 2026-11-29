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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.xjay512.zettashare.media.FilePickerHelper
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareAppContainer
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import com.xjay512.zettashare.ui.BenchmarkScreen
import com.xjay512.zettashare.ui.HistoryScreen
import com.xjay512.zettashare.ui.ReceiveScreen
import com.xjay512.zettashare.ui.SendScreen
import com.xjay512.zettashare.ui.SettingsScreen
import dev.offlineshare.protocol.BootstrapPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AppScreen {
    HOME,
    SEND,
    RECEIVE,
    HISTORY,
    SETTINGS,
    BENCHMARK,
}

class MainActivity : ComponentActivity() {
    private lateinit var controller: ZettaShareSessionController
    private val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val deepLinkQr = mutableStateOf<String?>(null)
    private val shareTriggerCount = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        controller = ZettaShareAppContainer.getController(applicationContext)
        handleIncomingIntent(intent)

        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                ZettaShareRoot(
                    controller = controller,
                    pendingQrText = deepLinkQr.value,
                    onConsumePendingQr = { deepLinkQr.value = null },
                    shareTrigger = shareTriggerCount.value,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        activityScope.cancel()
        // Intentionally do not release singleton controller here so active foreground transfers survive rotation/backgrounding.
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val uriString = intent.dataString ?: return
                runCatching { BootstrapPayload.decodeQrText(uriString) }
                    .onSuccess {
                        deepLinkQr.value = uriString
                        intent.data = null
                    }
            }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val safeIntent = Intent(intent)
                intent.action = null
                activityScope.launch {
                    val resolved = withContext(Dispatchers.IO) {
                        FilePickerHelper.resolveIncomingShareIntent(applicationContext, safeIntent)
                    }
                    if (resolved.isNotEmpty()) {
                        controller.setSharedPreloadFiles(resolved)
                        shareTriggerCount.value += 1
                    }
                }
            }
        }
    }
}

@Composable
private fun ZettaShareRoot(
    controller: ZettaShareSessionController,
    pendingQrText: String?,
    onConsumePendingQr: () -> Unit,
    shareTrigger: Int,
) {
    var screen by remember { mutableStateOf(AppScreen.HOME) }
    var useAppLinkFormat by remember { mutableStateOf(true) }

    LaunchedEffect(shareTrigger) {
        if (shareTrigger > 0) {
            screen = AppScreen.SEND
        }
    }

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

    fun navigateHomeFromSessionScreen() {
        if (controller.sessionState.value !is SessionUiState.Transferring) {
            controller.cancelActiveSession()
        }
        onConsumePendingQr()
        screen = AppScreen.HOME
    }

    BackHandler(enabled = screen != AppScreen.HOME) {
        when (screen) {
            AppScreen.BENCHMARK -> screen = AppScreen.SETTINGS
            AppScreen.SEND, AppScreen.RECEIVE -> navigateHomeFromSessionScreen()
            AppScreen.HISTORY, AppScreen.SETTINGS -> screen = AppScreen.HOME
            AppScreen.HOME -> Unit
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        val contentMod = Modifier.padding(innerPadding)
        when (screen) {
            AppScreen.HOME -> HomeScreen(
                onSend = { screen = AppScreen.SEND },
                onReceive = { screen = AppScreen.RECEIVE },
                onHistory = { screen = AppScreen.HISTORY },
                onSettings = { screen = AppScreen.SETTINGS },
                modifier = contentMod,
            )
            AppScreen.SEND -> SendScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                initialScannedQr = pendingQrText,
                onBack = { navigateHomeFromSessionScreen() },
                modifier = contentMod,
            )
            AppScreen.RECEIVE -> ReceiveScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                initialScannedQr = pendingQrText,
                onBack = { navigateHomeFromSessionScreen() },
                modifier = contentMod,
            )
            AppScreen.HISTORY -> HistoryScreen(
                controller = controller,
                onBack = { screen = AppScreen.HOME },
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
