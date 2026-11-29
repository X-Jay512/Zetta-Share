package com.xjay512.zettashare

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.media.FilePickerHelper
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareAppContainer
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import com.xjay512.zettashare.ui.BenchmarkScreen
import com.xjay512.zettashare.ui.HistoryScreen
import com.xjay512.zettashare.ui.HomeDashboardScreen
import com.xjay512.zettashare.ui.HomeFileTab
import com.xjay512.zettashare.ui.ReceiveScreen
import com.xjay512.zettashare.ui.SendScreen
import com.xjay512.zettashare.ui.SettingsScreen
import com.xjay512.zettashare.ui.ThemeMode
import com.xjay512.zettashare.ui.ZettaColors
import com.xjay512.zettashare.ui.ZettaIcon
import com.xjay512.zettashare.ui.ZettaIconKind
import com.xjay512.zettashare.ui.ZettaShareTheme
import dev.offlineshare.protocol.BootstrapPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AppScreen {
    HOME,
    FILES_TAB,
    SEND,
    RECEIVE,
    HISTORY,
    PROFILE,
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
            val themeMode by controller.themeMode.collectAsStateWithLifecycle()
            ZettaShareTheme(themeMode = themeMode) {
                ZettaShareRoot(
                    controller = controller,
                    pendingQrText = deepLinkQr.value,
                    onConsumePendingQr = { deepLinkQr.value = null },
                    shareTrigger = shareTriggerCount.value,
                    themeMode = themeMode,
                    onThemeModeChange = controller::setThemeMode,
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
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
) {
    var screen by remember { mutableStateOf(AppScreen.HOME) }
    val useAppLinkFormat by controller.useAppLinkFormat.collectAsStateWithLifecycle()
    var initialSendTab by remember { mutableStateOf(HomeFileTab.FILES) }
    var openSendConnectDirectly by remember { mutableStateOf(false) }

    LaunchedEffect(shareTrigger) {
        if (shareTrigger > 0) {
            openSendConnectDirectly = true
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
        openSendConnectDirectly = targetFromDeepLink == AppScreen.SEND
        screen = targetFromDeepLink
    }

    fun navigateHomeFromSessionScreen() {
        if (controller.sessionState.value !is SessionUiState.Transferring) {
            controller.cancelActiveSession()
        }
        onConsumePendingQr()
        openSendConnectDirectly = false
        screen = AppScreen.HOME
    }

    BackHandler(enabled = screen != AppScreen.HOME) {
        when (screen) {
            AppScreen.BENCHMARK -> screen = AppScreen.PROFILE
            AppScreen.SEND, AppScreen.RECEIVE -> navigateHomeFromSessionScreen()
            AppScreen.FILES_TAB, AppScreen.HISTORY, AppScreen.PROFILE -> screen = AppScreen.HOME
            AppScreen.HOME -> Unit
        }
    }

    val showBottomBar = screen == AppScreen.HOME ||
        screen == AppScreen.FILES_TAB ||
        screen == AppScreen.HISTORY ||
        screen == AppScreen.PROFILE

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            if (showBottomBar) {
                ZapyaBottomNavBar(
                    currentScreen = screen,
                    onSelect = { target ->
                        if (target == AppScreen.FILES_TAB) {
                            openSendConnectDirectly = false
                            initialSendTab = HomeFileTab.FILES
                        }
                        screen = target
                    },
                )
            }
        },
    ) { innerPadding ->
        val contentMod = Modifier.padding(innerPadding)
        when (screen) {
            AppScreen.HOME -> HomeDashboardScreen(
                controller = controller,
                onSend = {
                    initialSendTab = HomeFileTab.FILES
                    openSendConnectDirectly = false
                    screen = AppScreen.SEND
                },
                onReceive = { screen = AppScreen.RECEIVE },
                onOpenRadarConnect = {
                    openSendConnectDirectly = true
                    screen = AppScreen.SEND
                },
                onOpenSelectFiles = { tab ->
                    initialSendTab = tab
                    openSendConnectDirectly = false
                    screen = AppScreen.SEND
                },
                onOpenHistory = { screen = AppScreen.HISTORY },
                onOpenProfile = { screen = AppScreen.PROFILE },
                modifier = contentMod,
            )
            AppScreen.FILES_TAB -> SendScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                initialScannedQr = null,
                initialTab = initialSendTab,
                openConnectOnLaunch = false,
                showBackArrow = false,
                onBack = { screen = AppScreen.HOME },
                modifier = contentMod,
            )
            AppScreen.SEND -> SendScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                initialScannedQr = pendingQrText,
                initialTab = initialSendTab,
                openConnectOnLaunch = openSendConnectDirectly,
                showBackArrow = true,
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
                showBackArrow = false,
                modifier = contentMod,
            )
            AppScreen.PROFILE -> SettingsScreen(
                controller = controller,
                useAppLinkFormat = useAppLinkFormat,
                onToggleAppLink = controller::setUseAppLinkFormat,
                themeMode = themeMode,
                onThemeModeChange = onThemeModeChange,
                onOpenHistory = { screen = AppScreen.HISTORY },
                onOpenBenchmark = { screen = AppScreen.BENCHMARK },
                onBack = { screen = AppScreen.HOME },
                showBackArrow = false,
                modifier = contentMod,
            )
            AppScreen.BENCHMARK -> BenchmarkScreen(
                onBack = { screen = AppScreen.PROFILE },
                modifier = contentMod,
            )
        }
    }
}

/**
 * Clean flat Zapya 7.1.1 Bottom Navigation Bar (coral-pink #F13370 active tint, crisp hairline divider).
 */
@Composable
private fun ZapyaBottomNavBar(
    currentScreen: AppScreen,
    onSelect: (AppScreen) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .height(58.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ZapyaNavItem(
                    label = stringResource(R.string.tab_home),
                    icon = ZettaIconKind.HOME,
                    selected = currentScreen == AppScreen.HOME,
                    onClick = { onSelect(AppScreen.HOME) },
                    modifier = Modifier.weight(1f),
                )
                ZapyaNavItem(
                    label = stringResource(R.string.tab_files),
                    icon = ZettaIconKind.FOLDER,
                    selected = currentScreen == AppScreen.FILES_TAB,
                    onClick = { onSelect(AppScreen.FILES_TAB) },
                    modifier = Modifier.weight(1f),
                )
                ZapyaNavItem(
                    label = stringResource(R.string.action_history),
                    icon = ZettaIconKind.HISTORY_CLOCK,
                    selected = currentScreen == AppScreen.HISTORY,
                    onClick = { onSelect(AppScreen.HISTORY) },
                    modifier = Modifier.weight(1f),
                )
                ZapyaNavItem(
                    label = stringResource(R.string.tab_profile),
                    icon = ZettaIconKind.PROFILE_SMILEY,
                    selected = currentScreen == AppScreen.PROFILE,
                    onClick = { onSelect(AppScreen.PROFILE) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ZapyaNavItem(
    label: String,
    icon: ZettaIconKind,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tint = if (selected) ZettaColors.AccentCoral else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = modifier
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
    ) {
        ZettaIcon(kind = icon, tint = tint, size = 22.dp)
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
