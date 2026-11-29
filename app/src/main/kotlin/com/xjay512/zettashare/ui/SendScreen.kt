package com.xjay512.zettashare.ui

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import android.os.StatFs
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xjay512.zettashare.R
import com.xjay512.zettashare.media.FilePickerHelper
import com.xjay512.zettashare.media.PickedFile
import com.xjay512.zettashare.media.ThumbnailCache
import com.xjay512.zettashare.nfc.NfcReaderHelper
import com.xjay512.zettashare.platform.PermissionHelper
import com.xjay512.zettashare.qr.QrCodeEngine
import com.xjay512.zettashare.transfer.SessionUiState
import com.xjay512.zettashare.transfer.ZettaShareSessionController
import dev.offlineshare.protocol.OfferItemKind
import dev.offlineshare.transport.TransportPreference
import dev.offlineshare.transport.TransportRequirement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SendStage {
    SELECT_FILES,
    CONNECT,
}

private enum class FilesSubView {
    ALL,
    CATEGORIES,
}

@Composable
fun SendScreen(
    controller: ZettaShareSessionController,
    useAppLinkFormat: Boolean,
    initialScannedQr: String?,
    initialTab: HomeFileTab = HomeFileTab.FILES,
    openConnectOnLaunch: Boolean = false,
    showBackArrow: Boolean = true,
    onConsumeOpenText: () -> Unit = {},
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val sessionState by controller.sessionState.collectAsStateWithLifecycle()
    val mergedPeers by controller.mergedNearbyPeers.collectAsStateWithLifecycle()
    val nickname by controller.deviceNickname.collectAsStateWithLifecycle()
    val sharedPreload by controller.sharedPreloadFiles.collectAsStateWithLifecycle()

    var pickedFiles by remember { mutableStateOf<List<PickedFile>>(emptyList()) }
    var stage by remember(openConnectOnLaunch) {
        mutableStateOf(if (openConnectOnLaunch) SendStage.CONNECT else SendStage.SELECT_FILES)
    }
    var selectedTab by remember(initialTab) { mutableStateOf(initialTab) }
    var filesSubView by remember { mutableStateOf(FilesSubView.ALL) }
    var showSearchBar by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showQueueSheet by remember { mutableStateOf(false) }
    var showPrepareSheet by remember { mutableStateOf(false) }
    var showScanner by remember { mutableStateOf(false) }
    var showManualIpCard by remember { mutableStateOf(false) }
    var inlineTextInput by remember { mutableStateOf("") }

    var hasCameraPerm by remember { mutableStateOf(PermissionHelper.hasCameraPermission(context)) }
    var hasLocalNetPerm by remember { mutableStateOf(PermissionHelper.hasLocalNetworkPermission(context)) }
    var hasNearbyWifiPerm by remember { mutableStateOf(PermissionHelper.hasNearbyWifiPermission(context)) }
    var hasBleScanPerm by remember { mutableStateOf(PermissionHelper.hasBleScanPermission(context)) }
    var hasNotifPerm by remember { mutableStateOf(PermissionHelper.hasNotificationPermission(context)) }
    var envBlockers by remember {
        mutableStateOf(
            controller.checkEnvironmentRequirements().filterNot { it is TransportRequirement.Permission },
        )
    }
    var manualIp by remember { mutableStateOf("") }
    var manualPort by remember { mutableStateOf("") }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val thumbCache = remember { ThumbnailCache() }

    LaunchedEffect(initialTab) {
        if (initialTab == HomeFileTab.TEXT) {
            onConsumeOpenText()
        }
    }

    LaunchedEffect(sharedPreload) {
        if (sharedPreload.isNotEmpty()) {
            val incoming = controller.consumeSharedPreloadFiles()
            if (incoming.isNotEmpty()) {
                pickedFiles = (pickedFiles + incoming).distinctBy { it.uri }
                stage = SendStage.CONNECT
            }
        }
    }

    fun refreshRequirements() {
        hasCameraPerm = PermissionHelper.hasCameraPermission(context)
        hasLocalNetPerm = PermissionHelper.hasLocalNetworkPermission(context)
        hasNearbyWifiPerm = PermissionHelper.hasNearbyWifiPermission(context)
        hasBleScanPerm = PermissionHelper.hasBleScanPermission(context)
        hasNotifPerm = PermissionHelper.hasNotificationPermission(context)
        envBlockers = controller.checkEnvironmentRequirements().filterNot { it is TransportRequirement.Permission }
        if (hasLocalNetPerm || hasBleScanPerm) {
            controller.startNearbyDiscovery()
        }
    }

    val mediaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    FilePickerHelper.resolvePickedUris(context, uris, fromPhotoPicker = true)
                }
                pickedFiles = (pickedFiles + resolved).distinctBy { it.uri }
            }
        }
    }

    val originalsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    FilePickerHelper.resolvePickedUris(context, uris, fromPhotoPicker = false)
                }
                pickedFiles = (pickedFiles + resolved).distinctBy { it.uri }
            }
        }
    }

    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null) {
            scope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    FilePickerHelper.resolveTreeUri(context, treeUri)
                }
                pickedFiles = (pickedFiles + resolved).distinctBy { it.uri }
            }
        }
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPerm = granted
        if (granted) showScanner = true
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        refreshRequirements()
    }

    val bleScanLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        refreshRequirements()
    }

    LaunchedEffect(hasLocalNetPerm, hasBleScanPerm) {
        controller.startNearbyDiscovery()
    }

    DisposableEffect(activity, pickedFiles, sessionState, stage) {
        if (activity != null &&
            stage == SendStage.CONNECT &&
            sessionState is SessionUiState.Idle &&
            NfcReaderHelper.isNfcEnabled(context)
        ) {
            NfcReaderHelper.enableReader(
                activity = activity,
                onPayload = { payload -> controller.connectFromBootstrapPayload(payload, pickedFiles) },
                onError = { err -> cameraError = err.message ?: "NFC tap failed" },
            )
        }
        onDispose {
            if (activity != null) NfcReaderHelper.disableReader(activity)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            controller.stopNearbyDiscovery()
            if (controller.sessionState.value is SessionUiState.Hosting) {
                controller.cancelActiveSession()
            }
        }
    }

    LaunchedEffect(initialScannedQr, pickedFiles) {
        if (initialScannedQr != null && pickedFiles.isNotEmpty() && sessionState is SessionUiState.Idle) {
            controller.connectFromScannedQr(initialScannedQr, pickedFiles)
        }
    }

    BackHandler(enabled = stage == SendStage.CONNECT || showScanner || showPrepareSheet) {
        when {
            showScanner -> showScanner = false
            showPrepareSheet -> showPrepareSheet = false
            stage == SendStage.CONNECT && !openConnectOnLaunch -> stage = SendStage.SELECT_FILES
            else -> onBack()
        }
    }

    val storageStats = remember {
        runCatching {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val used = (total - stat.availableBytes).coerceAtLeast(0L)
            Triple(used, total, if (total > 0L) (used.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f)
        }.getOrElse { Triple(0L, 1L, 0f) }
    }

    val missingOptionalCount = listOf(
        !hasLocalNetPerm,
        !hasNearbyWifiPerm,
        controller.radarManager.isBleSupported() && !hasBleScanPerm,
        !hasNotifPerm,
        envBlockers.isNotEmpty(),
    ).count { it }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        if (stage == SendStage.SELECT_FILES) {
            // ==================== STAGE 1: ZAPYA SELECT FILES ====================
            Surface(color = MaterialTheme.colorScheme.surface) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (showBackArrow) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onBack),
                                contentAlignment = Alignment.Center,
                            ) {
                                ZettaIcon(
                                    kind = ZettaIconKind.BACK_ARROW,
                                    tint = MaterialTheme.colorScheme.onSurface,
                                    size = 22.dp,
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.select_files_title),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable {
                                    showSearchBar = !showSearchBar
                                    if (!showSearchBar) searchQuery = ""
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            ZettaIcon(
                                kind = ZettaIconKind.SEARCH,
                                tint = MaterialTheme.colorScheme.onSurface,
                                size = 21.dp,
                            )
                        }
                    }

                    if (showSearchBar) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text(stringResource(R.string.search_files_hint)) },
                            singleLine = true,
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        )
                    }

                    // Crisp Zapya Horizontal Underline Tabs: Photos | Videos | Audio | Files | Text
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        val tabs = listOf(
                            HomeFileTab.PHOTOS to stringResource(R.string.category_photos),
                            HomeFileTab.VIDEOS to stringResource(R.string.category_videos),
                            HomeFileTab.AUDIO to stringResource(R.string.category_audio),
                            HomeFileTab.FILES to stringResource(R.string.category_files),
                            HomeFileTab.TEXT to stringResource(R.string.category_text),
                        )
                        for ((tab, title) in tabs) {
                            ZapyaUnderlineTab(
                                label = title,
                                selected = selectedTab == tab,
                                onClick = { selectedTab = tab },
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                }
            }

            // Tab Body Content
            val filteredFiles = remember(pickedFiles, searchQuery) {
                val q = searchQuery.trim()
                if (q.isEmpty()) pickedFiles
                else pickedFiles.filter {
                    it.displayName.contains(q, ignoreCase = true) ||
                        it.relativePath.contains(q, ignoreCase = true)
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (selectedTab) {
                    HomeFileTab.PHOTOS -> {
                        val photoItems = filteredFiles.filter { it.mimeType.startsWith("image/") }
                        MediaCategoryTabBody(
                            items = photoItems,
                            allPickedCount = pickedFiles.size,
                            emptyIcon = ZettaIconKind.PHOTO,
                            emptyColor = ZettaColors.PhotoGreen,
                            promptText = stringResource(R.string.pick_photos_prompt),
                            actionLabel = stringResource(R.string.pick_photos_btn),
                            thumbnailCache = thumbCache,
                            onPick = {
                                mediaLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            onRemove = { item -> pickedFiles = pickedFiles.filterNot { it.uri == item.uri } },
                        )
                    }

                    HomeFileTab.VIDEOS -> {
                        val videoItems = filteredFiles.filter { it.mimeType.startsWith("video/") }
                        MediaCategoryTabBody(
                            items = videoItems,
                            allPickedCount = pickedFiles.size,
                            emptyIcon = ZettaIconKind.VIDEO,
                            emptyColor = ZettaColors.VideoViolet,
                            promptText = stringResource(R.string.pick_videos_prompt),
                            actionLabel = stringResource(R.string.pick_videos_btn),
                            thumbnailCache = thumbCache,
                            onPick = {
                                mediaLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly),
                                )
                            },
                            onRemove = { item -> pickedFiles = pickedFiles.filterNot { it.uri == item.uri } },
                        )
                    }

                    HomeFileTab.AUDIO -> {
                        val audioItems = filteredFiles.filter { it.mimeType.startsWith("audio/") }
                        MediaCategoryTabBody(
                            items = audioItems,
                            allPickedCount = pickedFiles.size,
                            emptyIcon = ZettaIconKind.MUSIC_NOTE,
                            emptyColor = ZettaColors.MusicPink,
                            promptText = stringResource(R.string.pick_audio_prompt),
                            actionLabel = stringResource(R.string.pick_audio_btn),
                            thumbnailCache = thumbCache,
                            onPick = { originalsLauncher.launch(arrayOf("audio/*")) },
                            onRemove = { item -> pickedFiles = pickedFiles.filterNot { it.uri == item.uri } },
                        )
                    }

                    HomeFileTab.FILES -> {
                        FilesBrowserTabBody(
                            subView = filesSubView,
                            onSubViewChange = { filesSubView = it },
                            usedBytes = storageStats.first,
                            totalBytes = storageStats.second,
                            usedFraction = storageStats.third,
                            queuedDocs = filteredFiles.filterNot {
                                it.mimeType.startsWith("image/") ||
                                    it.mimeType.startsWith("video/") ||
                                    it.mimeType.startsWith("audio/") ||
                                    it.itemKind == OfferItemKind.TEXT_UTF8 ||
                                    it.itemKind == OfferItemKind.VCARD
                            },
                            thumbnailCache = thumbCache,
                            onPickAnyFiles = { originalsLauncher.launch(arrayOf("*/*")) },
                            onPickFolder = { folderLauncher.launch(null) },
                            onPickArchives = {
                                originalsLauncher.launch(
                                    arrayOf("application/zip", "application/x-rar-compressed", "application/x-7z-compressed", "*/*"),
                                )
                            },
                            onPickDocuments = {
                                originalsLauncher.launch(
                                    arrayOf("application/pdf", "text/plain", "application/msword", "*/*"),
                                )
                            },
                            onPickMediaAll = {
                                mediaLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                                )
                            },
                            onRemove = { item -> pickedFiles = pickedFiles.filterNot { it.uri == item.uri } },
                        )
                    }

                    HomeFileTab.TEXT -> {
                        val textItems = filteredFiles.filter {
                            it.itemKind == OfferItemKind.TEXT_UTF8 || it.itemKind == OfferItemKind.VCARD
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.send_text_dialog_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    OutlinedTextField(
                                        value = inlineTextInput,
                                        onValueChange = { inlineTextInput = it },
                                        placeholder = { Text(stringResource(R.string.send_text_hint)) },
                                        minLines = 3,
                                        maxLines = 6,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        OutlinedButton(
                                            onClick = {
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                val clip = cm?.primaryClip
                                                val pasted = if (clip != null && clip.itemCount > 0) {
                                                    clip.getItemAt(0).coerceToText(context)?.toString().orEmpty()
                                                } else {
                                                    ""
                                                }
                                                if (pasted.isNotBlank()) inlineTextInput = pasted
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.paste_clipboard))
                                        }
                                        Button(
                                            onClick = {
                                                val item = FilePickerHelper.fromSharedText(inlineTextInput, pickedFiles.size + 1)
                                                if (item != null) {
                                                    pickedFiles = pickedFiles + item
                                                    inlineTextInput = ""
                                                }
                                            },
                                            enabled = inlineTextInput.isNotBlank(),
                                            shape = RoundedCornerShape(999.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text(stringResource(R.string.action_continue))
                                        }
                                    }
                                }
                            }
                            if (textItems.isNotEmpty()) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                ) {
                                    Column(modifier = Modifier.padding(12.dp)) {
                                        for (item in textItems) {
                                            SelectablePickedFileRow(
                                                file = item,
                                                thumbnailCache = thumbCache,
                                                onRemove = { pickedFiles = pickedFiles.filterNot { it.uri == item.uri } },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Pinned Zapya Bottom Dock: [v No file selected / N selected]   [SEND]
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val totalBytes = remember(pickedFiles) { pickedFiles.sumOf { it.sizeBytes } }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Color.Transparent,
                        border = BorderStroke(1.2.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(enabled = pickedFiles.isNotEmpty()) { showQueueSheet = true },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ZettaIcon(
                                kind = ZettaIconKind.CHEVRON_DOWN,
                                tint = MaterialTheme.colorScheme.onSurface,
                                size = 14.dp,
                            )
                            Text(
                                text = if (pickedFiles.isEmpty()) {
                                    stringResource(R.string.no_file_selected)
                                } else {
                                    stringResource(R.string.selected_files_summary, pickedFiles.size, formatBytes(totalBytes))
                                },
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    val hasSelection = pickedFiles.isNotEmpty()
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (hasSelection) ZettaColors.AccentCoral else Color.Transparent,
                        border = BorderStroke(1.4.dp, ZettaColors.AccentCoral),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable {
                                if (hasSelection) {
                                    stage = SendStage.CONNECT
                                } else {
                                    selectedTab = HomeFileTab.FILES
                                    originalsLauncher.launch(arrayOf("*/*"))
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ZettaIcon(
                                kind = ZettaIconKind.SEND_PLANE,
                                tint = if (hasSelection) Color.White else ZettaColors.AccentCoral,
                                size = 16.dp,
                            )
                            Text(
                                text = stringResource(R.string.send_upper),
                                color = if (hasSelection) Color.White else ZettaColors.AccentCoral,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
        } else {
            // ==================== STAGE 2: ZAPYA CONNECT TO SHARE / RADAR ====================
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable {
                                when {
                                    showPrepareSheet -> showPrepareSheet = false
                                    showScanner -> showScanner = false
                                    !openConnectOnLaunch -> stage = SendStage.SELECT_FILES
                                    else -> onBack()
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        ZettaIcon(
                            kind = ZettaIconKind.BACK_ARROW,
                            tint = MaterialTheme.colorScheme.onSurface,
                            size = 22.dp,
                        )
                    }
                    Text(
                        text = stringResource(R.string.connect_to_share),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )

                    if (pickedFiles.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = ZettaColors.AccentCoral.copy(alpha = 0.12f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { stage = SendStage.SELECT_FILES },
                        ) {
                            Text(
                                text = stringResource(R.string.select_files_title),
                                style = MaterialTheme.typography.labelMedium,
                                color = ZettaColors.AccentCoral,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = ZettaColors.RoyalBlue.copy(alpha = 0.12f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { stage = SendStage.SELECT_FILES },
                        ) {
                            Text(
                                text = "${pickedFiles.size} • ${formatBytes(pickedFiles.sumOf { it.sizeBytes })}",
                                style = MaterialTheme.typography.labelMedium,
                                color = ZettaColors.RoyalBlue,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                    }

                    // Calm Prepare status badge instead of loud bottom banners
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable { showPrepareSheet = !showPrepareSheet },
                        contentAlignment = Alignment.Center,
                    ) {
                        ZettaIcon(
                            kind = ZettaIconKind.SHIELD_TRUST,
                            tint = if (missingOptionalCount > 0) ZettaColors.RoyalBlue else ZettaColors.PhotoGreen,
                            size = 20.dp,
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
            ) {
                val isWide = maxWidth >= 660.dp

                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (showPrepareSheet) {
                        PrepareToTransferPanel(
                            requiredItems = buildList {
                                PermissionHelper.localNetworkPermissionNameOrNull()?.let { perm ->
                                    add(
                                        PreparePermissionItem(
                                            title = "Local Network",
                                            subtitle = stringResource(R.string.rationale_local_network),
                                            granted = hasLocalNetPerm,
                                            actionLabel = stringResource(R.string.grant_permission),
                                            onAction = { runtimePermLauncher.launch(perm) },
                                        ),
                                    )
                                }
                                add(
                                    PreparePermissionItem(
                                        title = "Nearby Wi-Fi Direct",
                                        subtitle = stringResource(R.string.rationale_nearby_wifi),
                                        granted = hasNearbyWifiPerm,
                                        actionLabel = stringResource(R.string.grant_permission),
                                        onAction = {
                                            runtimePermLauncher.launch(PermissionHelper.nearbyWifiPermissionName())
                                        },
                                    ),
                                )
                            },
                            optionalItems = buildList {
                                if (controller.radarManager.isBleSupported()) {
                                    add(
                                        PreparePermissionItem(
                                            title = "BLE Nearby Radar",
                                            subtitle = stringResource(R.string.rationale_ble_radar),
                                            granted = hasBleScanPerm,
                                            actionLabel = stringResource(R.string.grant_permission),
                                            onAction = {
                                                bleScanLauncher.launch(PermissionHelper.requiredBleScanPermissions())
                                            },
                                        ),
                                    )
                                }
                                PermissionHelper.notificationPermissionNameOrNull()?.let { perm ->
                                    add(
                                        PreparePermissionItem(
                                            title = stringResource(R.string.notification_channel_name),
                                            subtitle = stringResource(R.string.rationale_notifications),
                                            granted = hasNotifPerm,
                                            actionLabel = stringResource(R.string.grant_permission),
                                            onAction = { runtimePermLauncher.launch(perm) },
                                        ),
                                    )
                                }
                            },
                            nextLabel = stringResource(R.string.action_continue),
                            onNext = {
                                refreshRequirements()
                                showPrepareSheet = false
                            },
                        )
                        if (envBlockers.isNotEmpty()) {
                            RequirementFixCards(
                                requirements = envBlockers,
                                onRetry = { refreshRequirements() },
                                onRequestPermission = { perm -> runtimePermLauncher.launch(perm) },
                            )
                        }
                    }

                    SessionStateOverlay(
                        state = sessionState,
                        onRespondSas = controller::respondToSas,
                        onRespondOffer = controller::respondToOffer,
                        onRespondManualWifiJoin = controller::respondToManualWifiJoin,
                        onRequestPermission = { perm -> runtimePermLauncher.launch(perm) },
                        onPreferWifiDirect = { controller.setTransportPreference(TransportPreference.WIFI_DIRECT_ONLY) },
                        onCancel = controller::cancelActiveSession,
                        onResetToIdle = controller::cancelActiveSession,
                    )

                    val hostingQr = (sessionState as? SessionUiState.Hosting)?.qr
                    if (hostingQr != null) {
                        val qrBitmap = remember(hostingQr.qrText) { QrCodeEngine.generateQrBitmap(hostingQr.qrText) }
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        ) {
                            Column(
                                modifier = Modifier
                                    .padding(16.dp)
                                    .fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(
                                    text = "${stringResource(R.string.show_qr_action)} — ${hostingQr.transportSummary}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Surface(shape = RoundedCornerShape(14.dp), color = Color.White) {
                                    Image(
                                        bitmap = qrBitmap,
                                        contentDescription = "Reverse pairing QR code",
                                        modifier = Modifier
                                            .padding(10.dp)
                                            .size(200.dp),
                                    )
                                }
                                Text(
                                    text = "${hostingQr.endpointLabel} • ${hostingQr.expiresInSec}s",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                                OutlinedButton(
                                    onClick = { controller.cancelActiveSession() },
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text(stringResource(R.string.action_cancel))
                                }
                            }
                        }
                    } else if (sessionState is SessionUiState.Hosting) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(stringResource(R.string.preparing_host_links), style = MaterialTheme.typography.bodyMedium)
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                OutlinedButton(
                                    onClick = { controller.cancelActiveSession() },
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text(stringResource(R.string.action_cancel))
                                }
                            }
                        }
                    }

                    if (sessionState is SessionUiState.Idle && !showPrepareSheet) {
                        val connectLeftContent: @Composable () -> Unit = {
                            if (showScanner) {
                                if (hasCameraPerm) {
                                    QrScannerView(
                                        scannerContentDescription = "QR Scanner viewfinder",
                                        onQrDetected = { qr ->
                                            showScanner = false
                                            controller.connectFromScannedQr(qr, pickedFiles)
                                        },
                                        onCameraError = { err ->
                                            cameraError = err.message ?: "Camera error"
                                            showScanner = false
                                        },
                                    )
                                    OutlinedButton(
                                        onClick = { showScanner = false },
                                        shape = RoundedCornerShape(999.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(stringResource(R.string.action_cancel))
                                    }
                                } else {
                                    PermissionRationaleCard(
                                        rationale = stringResource(R.string.rationale_camera),
                                        onRequest = { cameraPermLauncher.launch(android.Manifest.permission.CAMERA) },
                                        onOpenSettings = { PermissionHelper.openAppSettings(context) },
                                    )
                                }
                            } else {
                                RadarSonarCard(
                                    localNickname = nickname,
                                    peers = mergedPeers,
                                    onPeerSelected = { peer ->
                                        if (pickedFiles.isEmpty()) {
                                            stage = SendStage.SELECT_FILES
                                        } else {
                                            controller.connectViaNearbyRadar(peer, pickedFiles)
                                        }
                                    },
                                )
                            }
                        }

                        val connectRightContent: @Composable () -> Unit = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                QuickConnectGrid(
                                    nfcSupported = NfcReaderHelper.isHardwareSupported(context),
                                    nfcEnabled = NfcReaderHelper.isNfcEnabled(context),
                                    onScanQr = {
                                        if (PermissionHelper.hasCameraPermission(context)) {
                                            hasCameraPerm = true
                                            showScanner = true
                                        } else {
                                            cameraPermLauncher.launch(android.Manifest.permission.CAMERA)
                                        }
                                    },
                                    onReverseQr = {
                                        controller.startReverseSendHosting(pickedFiles, useAppLinkFormat)
                                    },
                                    onNfcAction = {
                                        if (!NfcReaderHelper.isNfcEnabled(context)) {
                                            NfcReaderHelper.openNfcSettings(context)
                                        }
                                    },
                                    onToggleManualIp = { showManualIpCard = !showManualIpCard },
                                )

                                cameraError?.let { msg ->
                                    Text(
                                        msg,
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }

                                if (NfcReaderHelper.isHardwareSupported(context)) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 12.dp, vertical = 8.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = if (NfcReaderHelper.isNfcEnabled(context)) {
                                                    stringResource(R.string.nfc_tap_hint)
                                                } else {
                                                    stringResource(R.string.nfc_off_warning)
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (!NfcReaderHelper.isNfcEnabled(context)) {
                                                TextButton(onClick = { NfcReaderHelper.openNfcSettings(context) }) {
                                                    Text(stringResource(R.string.open_nfc))
                                                }
                                            }
                                        }
                                    }
                                }

                                if (mergedPeers.isNotEmpty()) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = stringResource(R.string.devices_on_network),
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            for (peer in mergedPeers) {
                                                val rssiNote = peer.rssi?.let { r ->
                                                    if (r >= -62) " • Very close" else " • ${r}dBm"
                                                }.orEmpty()
                                                OutlinedButton(
                                                    onClick = {
                                                        if (pickedFiles.isEmpty()) {
                                                            stage = SendStage.SELECT_FILES
                                                        } else {
                                                            controller.connectViaNearbyRadar(peer, pickedFiles)
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(999.dp),
                                                    modifier = Modifier.fillMaxWidth(),
                                                ) {
                                                    Text("${peer.displayName} (${peer.sourceLabel}$rssiNote)")
                                                }
                                            }
                                        }
                                    }
                                }

                                if (mergedPeers.isEmpty()) {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .clickable {
                                                if (pickedFiles.isEmpty()) stage = SendStage.SELECT_FILES else controller.startNearbyDiscovery()
                                            },
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(14.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            ZettaIcon(
                                                kind = ZettaIconKind.RADAR_SONAR,
                                                tint = ZettaColors.SkyCyan,
                                                size = 22.dp,
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = stringResource(R.string.nearby_radar_title),
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                Text(
                                                    text = stringResource(R.string.nearby_empty_hint),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }

                                if (showManualIpCard) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(16.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                stringResource(R.string.manual_ip_title),
                                                style = MaterialTheme.typography.titleSmall,
                                            )
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedTextField(
                                                    value = manualIp,
                                                    onValueChange = { manualIp = it },
                                                    label = { Text("IP (192.168.x.x)") },
                                                    singleLine = true,
                                                    modifier = Modifier.weight(2f),
                                                )
                                                OutlinedTextField(
                                                    value = manualPort,
                                                    onValueChange = { manualPort = it.filter(Char::isDigit) },
                                                    label = { Text("Port") },
                                                    singleLine = true,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                            val portNum = manualPort.toIntOrNull()
                                            Button(
                                                onClick = {
                                                    if (manualIp.isNotBlank() && portNum != null && portNum in 1..65535) {
                                                        controller.connectManualAndSend(manualIp, portNum, pickedFiles)
                                                    }
                                                },
                                                enabled = manualIp.isNotBlank() && portNum != null && portNum in 1..65535,
                                                shape = RoundedCornerShape(999.dp),
                                                modifier = Modifier.fillMaxWidth(),
                                            ) {
                                                Text(stringResource(R.string.connect_button))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (isWide) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Column(modifier = Modifier.weight(1f)) { connectLeftContent() }
                                Column(modifier = Modifier.weight(1f)) { connectRightContent() }
                            }
                        } else {
                            connectLeftContent()
                            connectRightContent()
                        }
                    }
                }
            }
        }
    }

    if (showQueueSheet) {
        AlertDialog(
            onDismissRequest = { showQueueSheet = false },
            title = {
                Text(
                    stringResource(
                        R.string.selected_files_summary,
                        pickedFiles.size,
                        formatBytes(pickedFiles.sumOf { it.sizeBytes }),
                    ),
                )
            },
            text = {
                LazyColumn(modifier = Modifier.height(280.dp)) {
                    items(pickedFiles, key = { it.uri.toString() }) { item ->
                        SelectablePickedFileRow(
                            file = item,
                            thumbnailCache = thumbCache,
                            onRemove = { pickedFiles = pickedFiles.filterNot { it.uri == item.uri } },
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showQueueSheet = false
                        if (pickedFiles.isNotEmpty()) stage = SendStage.CONNECT
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
                ) {
                    Text(stringResource(R.string.send_upper))
                }
            },
            dismissButton = {
                Row {
                    if (pickedFiles.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                pickedFiles = emptyList()
                                showQueueSheet = false
                            },
                        ) {
                            Text(stringResource(R.string.clear_all))
                        }
                    }
                    TextButton(onClick = { showQueueSheet = false }) {
                        Text(stringResource(R.string.action_back))
                    }
                }
            },
        )
    }
}

@Composable
private fun ZapyaUnderlineTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(top = 10.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) MaterialTheme.colorScheme.onSurface else ZettaColors.LightTabUnselected,
        )
        Box(
            modifier = Modifier
                .padding(top = 8.dp)
                .width(28.dp)
                .height(2.5.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (selected) MaterialTheme.colorScheme.onSurface else Color.Transparent),
        )
    }
}

@Composable
private fun MediaCategoryTabBody(
    items: List<PickedFile>,
    allPickedCount: Int,
    emptyIcon: ZettaIconKind,
    emptyColor: Color,
    promptText: String,
    actionLabel: String,
    thumbnailCache: ThumbnailCache,
    onPick: () -> Unit,
    onRemove: (PickedFile) -> Unit,
) {
    if (items.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(emptyColor.copy(alpha = 0.13f)),
                    contentAlignment = Alignment.Center,
                ) {
                    ZettaIcon(kind = emptyIcon, tint = emptyColor, size = 34.dp)
                }
                Text(
                    text = promptText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Button(
                    onClick = onPick,
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
                ) {
                    Text(actionLabel, fontWeight = FontWeight.SemiBold)
                }
                if (allPickedCount > 0) {
                    Text(
                        text = stringResource(R.string.selected_files_summary, allPickedCount, ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    } else {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.selected_files_summary, items.size, formatBytes(items.sumOf { it.sizeBytes })),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Button(
                    onClick = onPick,
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ZettaColors.AccentCoral),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium)
                }
            }
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(items, key = { it.uri.toString() }) { item ->
                    SelectablePickedFileRow(
                        file = item,
                        thumbnailCache = thumbnailCache,
                        onRemove = { onRemove(item) },
                    )
                }
            }
        }
    }
}

@Composable
private fun FilesBrowserTabBody(
    subView: FilesSubView,
    onSubViewChange: (FilesSubView) -> Unit,
    usedBytes: Long,
    totalBytes: Long,
    usedFraction: Float,
    queuedDocs: List<PickedFile>,
    thumbnailCache: ThumbnailCache,
    onPickAnyFiles: () -> Unit,
    onPickFolder: () -> Unit,
    onPickArchives: () -> Unit,
    onPickDocuments: () -> Unit,
    onPickMediaAll: () -> Unit,
    onRemove: (PickedFile) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Authentic Zapya [ All | Categories ] Segmented Toggle Pill
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(modifier = Modifier.padding(4.dp)) {
                SegmentedSubTab(
                    label = stringResource(R.string.tab_all),
                    selected = subView == FilesSubView.ALL,
                    onClick = { onSubViewChange(FilesSubView.ALL) },
                    modifier = Modifier.weight(1f),
                )
                SegmentedSubTab(
                    label = stringResource(R.string.tab_categories),
                    selected = subView == FilesSubView.CATEGORIES,
                    onClick = { onSubViewChange(FilesSubView.CATEGORIES) },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (subView == FilesSubView.ALL) {
            // Internal Storage card matching zapya_select_files.png
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onPickAnyFiles),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ZettaColors.DocAmber),
                            contentAlignment = Alignment.Center,
                        ) {
                            ZettaIcon(ZettaIconKind.FOLDER, tint = Color.White, size = 24.dp)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.internal_storage_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "${formatBytes(usedBytes)} / ${formatBytes(totalBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        ZettaIcon(
                            kind = ZettaIconKind.CHEVRON_RIGHT,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            size = 18.dp,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { usedFraction },
                        color = ZettaColors.SkyCyan,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        gapSize = 0.dp,
                        drawStopIndicator = {},
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp)),
                    )
                }
            }

            ZapyaCategoryRow(
                icon = ZettaIconKind.FILE_DOC,
                badgeColor = ZettaColors.RoyalBlue,
                title = stringResource(R.string.pick_originals),
                subtitle = stringResource(R.string.category_media_all_desc),
                onClick = onPickAnyFiles,
            )
            ZapyaCategoryRow(
                icon = ZettaIconKind.FOLDER,
                badgeColor = ZettaColors.MusicPink,
                title = stringResource(R.string.pick_folder),
                subtitle = stringResource(R.string.folder_transfer_card_desc),
                onClick = onPickFolder,
            )
        } else {
            // Categories matching zapya_select_files_folders.png
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp)) {
                    ZapyaCategoryRow(
                        icon = ZettaIconKind.ARCHIVE_ZIP,
                        badgeColor = ZettaColors.RoyalBlue,
                        title = stringResource(R.string.category_compressed),
                        subtitle = stringResource(R.string.category_compressed_desc),
                        onClick = onPickArchives,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    ZapyaCategoryRow(
                        icon = ZettaIconKind.FILE_DOC,
                        badgeColor = ZettaColors.DocAmber,
                        title = stringResource(R.string.category_documents),
                        subtitle = stringResource(R.string.category_documents_desc),
                        onClick = onPickDocuments,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    ZapyaCategoryRow(
                        icon = ZettaIconKind.PHOTO,
                        badgeColor = ZettaColors.PhotoGreen,
                        title = stringResource(R.string.category_media_all),
                        subtitle = stringResource(R.string.category_media_all_desc),
                        onClick = onPickMediaAll,
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    ZapyaCategoryRow(
                        icon = ZettaIconKind.FOLDER,
                        badgeColor = ZettaColors.SkyCyan,
                        title = stringResource(R.string.category_folder),
                        subtitle = stringResource(R.string.folder_transfer_card_desc),
                        onClick = onPickFolder,
                    )
                }
            }
        }

        if (queuedDocs.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = stringResource(R.string.selected_files_summary, queuedDocs.size, formatBytes(queuedDocs.sumOf { it.sizeBytes })),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                    for (item in queuedDocs) {
                        SelectablePickedFileRow(
                            file = item,
                            thumbnailCache = thumbnailCache,
                            onRemove = { onRemove(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentedSubTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 7.dp),
        )
    }
}

@Composable
private fun ZapyaCategoryRow(
    icon: ZettaIconKind,
    badgeColor: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(badgeColor),
            contentAlignment = Alignment.Center,
        ) {
            ZettaIcon(kind = icon, tint = Color.White, size = 23.dp)
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ZettaIcon(
            kind = ZettaIconKind.CHEVRON_RIGHT,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            size = 18.dp,
        )
    }
}

@Composable
private fun SelectablePickedFileRow(
    file: PickedFile,
    thumbnailCache: ThumbnailCache,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        PickedFileRow(
            file = file,
            thumbnailCache = thumbnailCache,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRemove) {
            Text("✕", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
