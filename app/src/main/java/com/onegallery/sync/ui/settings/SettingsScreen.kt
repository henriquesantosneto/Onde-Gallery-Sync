package com.onegallery.sync.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.LocationOn
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Wifi
import android.os.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.onegallery.sync.BuildConfig
import com.onegallery.sync.ui.debug.DebugCrashHistoryScreen
import com.onegallery.sync.R
import com.onegallery.sync.OneGalleryApplication
import com.onegallery.sync.auth.MsalAuthManager
import com.onegallery.sync.data.local.MediaStorageAccess
import com.onegallery.sync.sync.SyncForegroundService
import com.onegallery.sync.sync.SyncMode
import com.onegallery.sync.sync.SyncPreferences
import com.onegallery.sync.sync.SyncProgressPhase
import com.onegallery.sync.sync.cloudServiceName
import com.onegallery.sync.sync.runningHeadlineFallback
import com.onegallery.sync.ui.theme.ZeroScaffoldContentInsets
import com.onegallery.sync.sync.SyncTaskLauncher
import com.onegallery.sync.sync.syncProgressStatusText
import com.onegallery.sync.system.AppStartupPermissions
import com.onegallery.sync.system.BatteryOptimization
import com.onegallery.sync.data.local.MediaAccessPermissions
import com.onegallery.sync.ui.gallery.GalleryPreferences
import com.onegallery.sync.ui.components.LazyColumnScrollbarEndPadding
import com.onegallery.sync.ui.components.LazyColumnVerticalScrollbar
import com.onegallery.sync.ui.library.IndexUsageStats
import com.onegallery.sync.ui.library.LibraryIndexUsageCard

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    authManager: MsalAuthManager,
    syncPreferences: SyncPreferences,
    galleryPreferences: GalleryPreferences,
    onReconfigureCloud: () -> Unit,
    onOpenSyncStatus: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext as OneGalleryApplication
    val cloudFolderReindexHint = stringResource(R.string.settings_cloud_folder_reindex_hint)
    val syncCoordinator = app.syncCoordinator
    val syncTasks = remember { SyncTaskLauncher.from(app) }
    val scope = rememberCoroutineScope()
    val authState by authManager.state.collectAsStateWithLifecycle()
    val syncState by syncCoordinator.state.collectAsStateWithLifecycle()
    val syncBusy = syncState.isSyncBusy
    val indexStats by syncCoordinator.syncIndexStats.collectAsStateWithLifecycle()
    val usageStats = indexStats?.let { IndexUsageStats.from(it) }
    var wifiOnly by remember { mutableStateOf(syncPreferences.wifiOnly) }
    var notificationsEnabled by remember { mutableStateOf(syncPreferences.notificationsEnabled) }
    var pauseSyncOnLowBattery by remember { mutableStateOf(syncPreferences.pauseSyncOnLowBattery) }
    var pauseSyncBatteryPercent by remember {
        mutableStateOf(syncPreferences.pauseSyncBatteryPercent.toFloat())
    }
    var backgroundAlways by remember { mutableStateOf(syncPreferences.backgroundSyncAlwaysEnabled) }
    var backgroundSyncIntervalMinutes by remember {
        mutableStateOf(syncPreferences.backgroundSyncIntervalMinutes.toFloat())
    }
    var autoDeleteRemote by remember { mutableStateOf(syncPreferences.autoDeleteRemoteWhenLocalRemoved) }
    var mediaReadGranted by remember { mutableStateOf(AppStartupPermissions.hasMediaReadAccess(context)) }
    var mediaLocationGranted by remember {
        mutableStateOf(MediaAccessPermissions.hasMediaLocationAccess(context))
    }
    var notificationsGranted by remember { mutableStateOf(AppStartupPermissions.hasNotificationAccess(context)) }
    var deviceLocationGranted by remember {
        mutableStateOf(MediaAccessPermissions.hasDeviceLocationAccess(context))
    }
    var allFilesAccess by remember { mutableStateOf(MediaStorageAccess.hasAllFilesAccess(context)) }
    var batteryOptimizationExempt by remember { mutableStateOf(BatteryOptimization.isExempt(context)) }
    var autoFreeLocalAfterSync by remember {
        mutableStateOf(syncPreferences.autoFreeLocalSpaceWhenSynced)
    }
    var logPerformanceTraces by remember {
        mutableStateOf(galleryPreferences.logPerformanceTraces)
    }
    var autoFreeLocalWhenIdle by remember {
        mutableStateOf(syncPreferences.autoFreeLocalSpaceWhenIdle)
    }
    var idleReleaseDays by remember {
        mutableStateOf(syncPreferences.localCopyIdleReleaseDays.toFloat())
    }
    var settingsInfo by remember { mutableStateOf<SettingsInfoDialog?>(null) }
    var showCrashHistory by remember { mutableStateOf(false) }
    var showResetIndexConfirm by remember { mutableStateOf(false) }
    var showReprocessConfirm by remember { mutableStateOf(false) }
    var pendingAutoReleaseAfterSync by remember { mutableStateOf(false) }
    var pendingAutoReleaseWhenIdle by remember { mutableStateOf(false) }
    val grantLabel = stringResource(R.string.settings_permission_grant)
    val activeLabel = stringResource(R.string.settings_permission_active)
    val runtimePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        mediaReadGranted = AppStartupPermissions.hasMediaReadAccess(context)
        mediaLocationGranted = MediaAccessPermissions.hasMediaLocationAccess(context)
        notificationsGranted = AppStartupPermissions.hasNotificationAccess(context)
        deviceLocationGranted = MediaAccessPermissions.hasDeviceLocationAccess(context)
        app.localMediaRepository.invalidateLocalGallerySnapshot()
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                mediaReadGranted = AppStartupPermissions.hasMediaReadAccess(context)
                mediaLocationGranted = MediaAccessPermissions.hasMediaLocationAccess(context)
                notificationsGranted = AppStartupPermissions.hasNotificationAccess(context)
                deviceLocationGranted = MediaAccessPermissions.hasDeviceLocationAccess(context)
                allFilesAccess = MediaStorageAccess.hasAllFilesAccess(context)
                batteryOptimizationExempt = BatteryOptimization.isExempt(context)
                if (allFilesAccess) {
                    if (pendingAutoReleaseAfterSync) {
                        pendingAutoReleaseAfterSync = false
                        autoFreeLocalAfterSync = true
                        syncPreferences.autoFreeLocalSpaceWhenSynced = true
                    }
                    if (pendingAutoReleaseWhenIdle) {
                        pendingAutoReleaseWhenIdle = false
                        autoFreeLocalWhenIdle = true
                        syncPreferences.autoFreeLocalSpaceWhenIdle = true
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun openAllFilesAccessFromSettings() {
        if (!MediaStorageAccess.openAllFilesAccessSettings(context)) {
            app.userMessages.show(
                "Abra Configurações → Apps → One Gallery Sync → Permissões → " +
                    "Arquivos e mídia → Permitir gerenciamento de todos os arquivos.",
            )
        }
    }

    val dropboxState by app.dropboxAuthManager.state.collectAsStateWithLifecycle()
    val cloudName = syncPreferences.syncMode.cloudServiceName()
    val cloudConnectionTitle = when (syncPreferences.syncMode) {
        SyncMode.ONEDRIVE_GRAPH -> "OneDrive"
        SyncMode.DROPBOX -> "Dropbox"
        SyncMode.LOCAL_ONLY -> "Só galeria local"
        SyncMode.ONEDRIVE_FOLDER -> "Pasta local do OneDrive"
        SyncMode.ONEDRIVE_LOCAL_MIRROR -> "Espelho local do OneDrive"
    }
    val cloudConnectionDetail = when (syncPreferences.syncMode) {
        SyncMode.ONEDRIVE_GRAPH -> {
            val account = when {
                authState.isSignedIn -> authState.displayName ?: "Conta Microsoft"
                authState.isCheckingStoredAccount -> "Verificando conta salva…"
                else -> "Conta Microsoft não conectada"
            }
            val folder = syncCoordinator.graphSyncRootLabel() ?: "Pasta não escolhida"
            "$account · $folder"
        }
        SyncMode.DROPBOX -> {
            val account = dropboxState.accountLabel
                ?: if (dropboxState.signedIn) "Conta Dropbox" else "Conta Dropbox não conectada"
            val folder = syncCoordinator.dropboxSyncRootLabel() ?: "Pasta não escolhida"
            "$account · $folder"
        }
        SyncMode.LOCAL_ONLY -> "As fotos ficam só no aparelho"
        else -> "Reconfigure para escolher OneDrive ou Dropbox"
    }

    if (showCrashHistory) {
        DebugCrashHistoryScreen(onClose = { showCrashHistory = false })
        return
    }

    settingsInfo?.let { info ->
        AlertDialog(
            onDismissRequest = { settingsInfo = null },
            title = { Text(info.title) },
            text = {
                Text(
                    info.body,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { settingsInfo = null }) {
                    Text("Entendi")
                }
            },
        )
    }

    Scaffold(
        contentWindowInsets = ZeroScaffoldContentInsets,
        topBar = { TopAppBar(title = { Text("Ajustes") }) },
    ) { padding ->
        val listState = rememberLazyListState()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(end = LazyColumnScrollbarEndPadding),
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
            item {
                SettingsSectionTitle("Nuvem", Icons.Outlined.Cloud)
            }
            item {
                ListItem(
                    headlineContent = { Text(cloudConnectionTitle) },
                    supportingContent = {
                        Column {
                            Text(
                                cloudConnectionDetail,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            val connectionError = when (syncPreferences.syncMode) {
                                SyncMode.DROPBOX -> dropboxState.lastError
                                SyncMode.ONEDRIVE_GRAPH -> authState.lastError
                                else -> null
                            }
                            connectionError?.let { err ->
                                Text(
                                    err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    },
                )
            }
            item {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Button(
                        onClick = onReconfigureCloud,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (syncPreferences.syncMode == SyncMode.LOCAL_ONLY) {
                                "Configurar nuvem"
                            } else {
                                "Reconfigurar nuvem"
                            },
                        )
                    }
                    TextButton(
                        onClick = {
                            settingsInfo = SettingsInfoDialog(
                                title = "Pasta na nuvem",
                                body = cloudFolderReindexHint,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Text("Sobre a pasta de sync", modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                    if (syncPreferences.syncMode == SyncMode.ONEDRIVE_GRAPH && authState.isSignedIn) {
                        TextButton(
                            onClick = { scope.launch { authManager.signOut() } },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Sair da conta Microsoft")
                        }
                    }
                    if (syncPreferences.syncMode == SyncMode.DROPBOX && dropboxState.signedIn) {
                        TextButton(
                            onClick = { app.dropboxAuthManager.signOut() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Sair da conta Dropbox")
                        }
                    }
                }
            }

            item {
                SettingsSectionTitle("Uso da biblioteca (índice)", Icons.Outlined.Storage)
            }
            item {
                LibraryIndexUsageCard(stats = usageStats)
            }

            item { HorizontalDivider(modifier = Modifier.padding(top = 8.dp)) }

            item {
                SettingsSectionTitle("Sincronização", Icons.Outlined.Sync)
            }
            item {
                ListItem(
                    headlineContent = { Text("Sync") },
                    supportingContent = {
                        Column {
                            if (syncBusy) {
                                Text(
                                    syncState.settingsSyncStatusHeadline(),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                if (!syncState.galleryUsePaused) {
                                    syncState.activityDetail.takeIf { it.isNotBlank() }?.let { detail ->
                                        Text(
                                            detail,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 2.dp),
                                        )
                                    }
                                    val syncPercent = syncState.syncProgressPercent
                                    val preparingOnly = syncState.progressPhase == SyncProgressPhase.PREPARING &&
                                        syncPercent == null
                                    if (!preparingOnly) {
                                        val shownPercent = syncPercent ?: 0
                                        Text(
                                            syncProgressStatusText(
                                                syncState.currentSyncOperationName(),
                                                shownPercent,
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(top = 4.dp),
                                        )
                                        LinearProgressIndicator(
                                            progress = { shownPercent / 100f },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 8.dp),
                                        )
                                    } else {
                                        LinearProgressIndicator(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 8.dp),
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = { syncCoordinator.requestStop() },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                ) {
                                    Text(stringResource(R.string.sync_action_stop))
                                }
                            } else {
                                Text(
                                    syncState.settingsSyncStatusHeadline()
                                        .ifBlank { "Ver fila, transferências e estatísticas" },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    },
                    leadingContent = {
                        Icon(Icons.Outlined.CloudSync, contentDescription = null)
                    },
                    modifier = Modifier.clickable(onClick = onOpenSyncStatus),
                )
            }
            item {
                ListItem(
                    headlineContent = {
                        SettingsHeadlineWithInfo(
                            title = "Espaço local",
                            onInfoClick = {
                                settingsInfo = SettingsInfoDialog(
                                    title = "Espaço local",
                                    body = "Você pode usar as duas opções abaixo juntas ou só uma. " +
                                        "Miniatura no app e arquivo no $cloudName sempre permanecem. " +
                                        "Liberar espaço no aparelho exige “Acesso a todos os arquivos” " +
                                        "na seção Permissões.",
                                )
                            },
                        )
                    },
                )
            }
            item {
                SettingsSwitchRow(
                    title = "Após backup",
                    summary = "Remove cópia local na hora",
                    info = SettingsInfoDialog(
                        title = "Após backup",
                        body = "Só para itens enviados neste sync para o $cloudName — apaga a cópia na galeria " +
                            "depois do upload. Não remove fotos que já estavam sincronizadas antes. " +
                            "Abrir de novo faz recall da nuvem.",
                    ),
                    checked = autoFreeLocalAfterSync,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            autoFreeLocalAfterSync = false
                            syncPreferences.autoFreeLocalSpaceWhenSynced = false
                            return@SettingsSwitchRow
                        }
                        if (MediaStorageAccess.hasAllFilesAccess(context)) {
                            autoFreeLocalAfterSync = true
                            syncPreferences.autoFreeLocalSpaceWhenSynced = true
                        } else {
                            pendingAutoReleaseAfterSync = true
                            openAllFilesAccessFromSettings()
                        }
                    },
                )
            }
            item {
                SettingsSwitchRow(
                    title = "Por inatividade",
                    summary = "Remove se não abrir no prazo",
                    info = SettingsInfoDialog(
                        title = "Por inatividade",
                        body = "Usa a última vez que você abriu no app; se nunca abriu, a data de captura " +
                            "ou de criação local (como na galeria). Só remove a cópia após o prazo — " +
                            "o $cloudName permanece.",
                    ),
                    checked = autoFreeLocalWhenIdle,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            autoFreeLocalWhenIdle = false
                            syncPreferences.autoFreeLocalSpaceWhenIdle = false
                            return@SettingsSwitchRow
                        }
                        if (MediaStorageAccess.hasAllFilesAccess(context)) {
                            autoFreeLocalWhenIdle = true
                            syncPreferences.autoFreeLocalSpaceWhenIdle = true
                        } else {
                            pendingAutoReleaseWhenIdle = true
                            openAllFilesAccessFromSettings()
                        }
                    },
                )
            }
            if (autoFreeLocalWhenIdle) {
                item {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        SettingsHeadlineWithInfo(
                            title = "${idleReleaseDays.toInt()} dias sem abrir",
                            onInfoClick = {
                                settingsInfo = SettingsInfoDialog(
                                    title = "Prazo de inatividade",
                                    body = "O prazo recomeça cada vez que você abre a foto (incluindo depois " +
                                        "de um recall: ao ver o original baixado da nuvem, a contagem zera). " +
                                        "Se nunca abriu no app, usa a data da captura (EXIF). " +
                                        "Intervalo: ${SyncPreferences.MIN_LOCAL_IDLE_RELEASE_DAYS}–" +
                                        "${SyncPreferences.MAX_LOCAL_IDLE_RELEASE_DAYS} dias.",
                                )
                            },
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        ScrollSafeSlider(
                            value = idleReleaseDays,
                            onValueChange = { raw ->
                                idleReleaseDays = raw.roundToInt().coerceIn(
                                    SyncPreferences.MIN_LOCAL_IDLE_RELEASE_DAYS,
                                    SyncPreferences.MAX_LOCAL_IDLE_RELEASE_DAYS,
                                ).toFloat()
                            },
                            onValueChangeFinished = {
                                syncPreferences.localCopyIdleReleaseDays = idleReleaseDays.toInt()
                            },
                            valueRange = SyncPreferences.MIN_LOCAL_IDLE_RELEASE_DAYS.toFloat()..
                                SyncPreferences.MAX_LOCAL_IDLE_RELEASE_DAYS.toFloat(),
                            steps = SyncPreferences.MAX_LOCAL_IDLE_RELEASE_DAYS -
                                SyncPreferences.MIN_LOCAL_IDLE_RELEASE_DAYS - 1,
                            scrollInProgress = listState.isScrollInProgress,
                        )
                    }
                }
            }
            item {
                SettingsSwitchRow(
                    title = "Espelhar exclusão",
                    summary = "Apaga na nuvem se sumir do aparelho",
                    info = SettingsInfoDialog(
                        title = "Espelhar exclusão",
                        body = "Sem confirmação — quando você apaga na galeria do sistema, o app tenta " +
                            "apagar também no $cloudName.",
                    ),
                    checked = autoDeleteRemote,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = {
                        autoDeleteRemote = it
                        syncPreferences.autoDeleteRemoteWhenLocalRemoved = it
                    },
                )
            }
            item {
                SettingsSwitchRow(
                    title = "Notificações",
                    summary = if (notificationsEnabled) {
                        "Mostra o andamento do sync e os outros avisos do app"
                    } else {
                        "O aviso some o quanto o Android permitir. O sync continua."
                    },
                    info = SettingsInfoDialog(
                        title = "Notificações",
                        body = "Desligado por padrão. Ligado, as notificações de sync e as demais do app aparecem. " +
                            "Desligado, o aviso some o quanto o Android permitir e o sync continua. " +
                            "O serviço de primeiro plano segue, para o app não fechar. " +
                            "Se a permissão de notificação já foi concedida, o Android ainda pode manter a notificação mínima desse serviço.",
                    ),
                    checked = notificationsEnabled,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = { enabled ->
                        notificationsEnabled = enabled
                        syncPreferences.notificationsEnabled = enabled
                        SyncForegroundService.applyNotificationPreference()
                        if (enabled) {
                            val missing = AppStartupPermissions.missingNotifications(context)
                            if (missing.isNotEmpty()) runtimePermissionLauncher.launch(missing)
                        }
                    },
                )
            }
            item {
                SettingsSwitchRow(
                    title = "Sync em segundo plano",
                    summary = "Boot, rede, a cada ${formatSyncIntervalMinutes(backgroundSyncIntervalMinutes.toInt())} e mudanças na galeria",
                    info = SettingsInfoDialog(
                        title = "Sync em segundo plano",
                        body = "Após reiniciar o aparelho, no intervalo escolhido, ao voltar a internet e quando " +
                            "fotos/vídeos mudam na galeria. O intervalo vai de 15 min a 12 h. O padrão é 15 min. " +
                            "Durante o sync aparece a notificação em primeiro plano.",
                    ),
                    checked = backgroundAlways,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = { enabled ->
                        backgroundAlways = enabled
                        syncPreferences.backgroundSyncAlwaysEnabled = enabled
                        app.rescheduleBackgroundSync()
                    },
                )
            }
            if (backgroundAlways) {
                item {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(
                            "Intervalo do sincronismo: ${formatSyncIntervalMinutes(backgroundSyncIntervalMinutes.toInt())}",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            "De 15 min a 12 h. O padrão é 15 min.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ScrollSafeSlider(
                            value = backgroundSyncIntervalMinutes,
                            onValueChange = { raw ->
                                val stepped = (
                                    (raw / SyncPreferences.BACKGROUND_SYNC_INTERVAL_STEP_MINUTES).roundToInt() *
                                        SyncPreferences.BACKGROUND_SYNC_INTERVAL_STEP_MINUTES
                                    ).coerceIn(
                                    SyncPreferences.MIN_BACKGROUND_SYNC_INTERVAL_MINUTES,
                                    SyncPreferences.MAX_BACKGROUND_SYNC_INTERVAL_MINUTES,
                                )
                                backgroundSyncIntervalMinutes = stepped.toFloat()
                            },
                            onValueChangeFinished = {
                                syncPreferences.backgroundSyncIntervalMinutes =
                                    backgroundSyncIntervalMinutes.toInt()
                                app.rescheduleBackgroundSync()
                            },
                            valueRange = SyncPreferences.MIN_BACKGROUND_SYNC_INTERVAL_MINUTES.toFloat()..
                                SyncPreferences.MAX_BACKGROUND_SYNC_INTERVAL_MINUTES.toFloat(),
                            steps = (
                                (SyncPreferences.MAX_BACKGROUND_SYNC_INTERVAL_MINUTES -
                                    SyncPreferences.MIN_BACKGROUND_SYNC_INTERVAL_MINUTES) /
                                    SyncPreferences.BACKGROUND_SYNC_INTERVAL_STEP_MINUTES
                                ) - 1,
                            scrollInProgress = listState.isScrollInProgress,
                        )
                    }
                }
            }
            item {
                ListItem(
                    headlineContent = { Text("Só Wi‑Fi") },
                    supportingContent = {
                        Text("O sync automático espera o Wi‑Fi. Sincronizar agora usa a rede que estiver ligada.")
                    },
                    trailingContent = {
                        Switch(
                            checked = wifiOnly,
                            onCheckedChange = { enabled ->
                                wifiOnly = enabled
                                syncPreferences.wifiOnly = enabled
                                app.rescheduleBackgroundSync()
                                syncCoordinator.onWifiOnlyPreferenceChanged(enabled)
                                if (!enabled) {
                                    app.syncTaskLauncher.runBidirectionalSync(userInitiated = true)
                                }
                            },
                        )
                    },
                    leadingContent = {
                        Icon(Icons.Outlined.Wifi, contentDescription = null)
                    },
                )
            }
            item {
                SettingsSwitchRow(
                    title = "Pausar sync com bateria baixa",
                    summary = if (pauseSyncOnLowBattery) {
                        "Com ${pauseSyncBatteryPercent.toInt()}% ou menos, e sem carregar, só o sync automático da nuvem pausa. O aparelho segue. Sincronizar agora faz o sync completo."
                    } else {
                        "O sync segue mesmo com a bateria baixa."
                    },
                    info = SettingsInfoDialog(
                        title = "Pausa com bateria baixa",
                        body = "Ligado, só o sync automático da nuvem pausa quando a bateria chega no percentual escolhido " +
                            "e o aparelho não está carregando. Índice, miniaturas do aparelho e o modo só aparelho seguem. " +
                            "Sincronizar agora faz o sync completo, inclusive a nuvem, mesmo com a bateria baixa. " +
                            "Com o carregador, o sync automático segue. " +
                            "O percentual vai de ${SyncPreferences.MIN_PAUSE_SYNC_BATTERY_PERCENT}% a " +
                            "${SyncPreferences.MAX_PAUSE_SYNC_BATTERY_PERCENT}%. O padrão é " +
                            "${SyncPreferences.DEFAULT_PAUSE_SYNC_BATTERY_PERCENT}%.",
                    ),
                    checked = pauseSyncOnLowBattery,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = { enabled ->
                        val wasBlocked = syncCoordinator.violatesBatteryPolicy()
                        pauseSyncOnLowBattery = enabled
                        syncPreferences.pauseSyncOnLowBattery = enabled
                        if (syncCoordinator.onBatteryPausePreferenceChanged(wasBlocked)) {
                            app.syncTaskLauncher.runBidirectionalSync(userInitiated = false)
                        }
                    },
                )
            }
            if (pauseSyncOnLowBattery) {
                item {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(
                            "Pausar em ${pauseSyncBatteryPercent.toInt()}% ou menos",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        ScrollSafeSlider(
                            value = pauseSyncBatteryPercent,
                            onValueChange = { raw ->
                                pauseSyncBatteryPercent = raw.roundToInt().coerceIn(
                                    SyncPreferences.MIN_PAUSE_SYNC_BATTERY_PERCENT,
                                    SyncPreferences.MAX_PAUSE_SYNC_BATTERY_PERCENT,
                                ).toFloat()
                            },
                            onValueChangeFinished = {
                                val wasBlocked = syncCoordinator.violatesBatteryPolicy()
                                syncPreferences.pauseSyncBatteryPercent = pauseSyncBatteryPercent.toInt()
                                if (syncCoordinator.onBatteryPausePreferenceChanged(wasBlocked)) {
                                    app.syncTaskLauncher.runBidirectionalSync(userInitiated = false)
                                }
                            },
                            valueRange = SyncPreferences.MIN_PAUSE_SYNC_BATTERY_PERCENT.toFloat()..
                                SyncPreferences.MAX_PAUSE_SYNC_BATTERY_PERCENT.toFloat(),
                            steps = (
                                (SyncPreferences.MAX_PAUSE_SYNC_BATTERY_PERCENT -
                                    SyncPreferences.MIN_PAUSE_SYNC_BATTERY_PERCENT) / 5
                                ) - 1,
                            scrollInProgress = listState.isScrollInProgress,
                        )
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            syncTasks.runIndexSanitation(userInitiated = true)
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !syncBusy,
                    ) {
                        Text("Limpar órfãos")
                    }
                    IconButton(
                        onClick = {
                            settingsInfo = SettingsInfoDialog(
                                title = "Limpar órfãos",
                                body = "Remove entradas do índice que não existem mais no aparelho nem na pasta " +
                                    "de sync na nuvem. Não apaga arquivos.",
                            )
                        },
                    ) {
                        Icon(Icons.Outlined.Info, contentDescription = "Mais informações")
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { showReprocessConfirm = true },
                        modifier = Modifier.weight(1f),
                        enabled = !syncBusy,
                    ) {
                        Text("Checagem completa da galeria")
                    }
                    IconButton(
                        onClick = {
                            settingsInfo = SettingsInfoDialog(
                                title = "Checagem completa da galeria",
                                body = "Percorre todos os arquivos e só completa o que ainda falta: data, GPS ou miniatura. " +
                                    "Foto já conferida, inclusive sem GPS, não é reaberta. " +
                                    "Não apaga fotos nem o índice de sincronismo.",
                            )
                        },
                    ) {
                        Icon(Icons.Outlined.Info, contentDescription = "Mais informações")
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { showResetIndexConfirm = true },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Zerar índice e recomeçar")
                    }
                    IconButton(
                        onClick = {
                            settingsInfo = SettingsInfoDialog(
                                title = "Zerar índice e recomeçar",
                                body = "Apaga só a base de dados do app (índice + miniaturas em cache). " +
                                    "Suas fotos na galeria e no $cloudName permanecem. Em seguida roda um sync " +
                                    "completo para montar tudo de novo.",
                            )
                        },
                    ) {
                        Icon(Icons.Outlined.Info, contentDescription = "Mais informações")
                    }
                }
            }

            item { HorizontalDivider(modifier = Modifier.padding(top = 8.dp)) }

            item {
                SettingsSectionTitle(
                    stringResource(R.string.settings_permissions_section),
                    Icons.Outlined.Security,
                )
            }
            item {
                SettingsPermissionRow(
                    title = stringResource(R.string.settings_permission_media_read_title),
                    summaryGranted = stringResource(R.string.settings_permission_media_read_summary_granted),
                    summaryMissing = stringResource(R.string.settings_permission_media_read_summary_missing),
                    granted = mediaReadGranted,
                    grantLabel = grantLabel,
                    activeLabel = activeLabel,
                    leadingIcon = Icons.Outlined.PhotoLibrary,
                    onGrant = {
                        val missing = AppStartupPermissions.missingMediaRead(context)
                        if (missing.isNotEmpty()) runtimePermissionLauncher.launch(missing)
                    },
                )
            }
            item {
                SettingsPermissionRow(
                    title = stringResource(R.string.settings_permission_media_location_title),
                    summaryGranted = stringResource(R.string.settings_permission_media_location_summary_granted),
                    summaryMissing = stringResource(R.string.settings_permission_media_location_summary_missing),
                    granted = mediaLocationGranted,
                    grantLabel = grantLabel,
                    activeLabel = activeLabel,
                    leadingIcon = Icons.Outlined.LocationOn,
                    onGrant = {
                        val missing = AppStartupPermissions.missingMediaLocation(context)
                        if (missing.isNotEmpty()) runtimePermissionLauncher.launch(missing)
                    },
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                item {
                    SettingsPermissionRow(
                        title = stringResource(R.string.settings_permission_notifications_title),
                        summaryGranted = stringResource(R.string.settings_permission_notifications_summary_granted),
                        summaryMissing = stringResource(R.string.settings_permission_notifications_summary_missing),
                        granted = notificationsGranted,
                        grantLabel = grantLabel,
                        activeLabel = activeLabel,
                        leadingIcon = Icons.Outlined.Notifications,
                        onGrant = {
                            val missing = AppStartupPermissions.missingNotifications(context)
                            if (missing.isNotEmpty()) runtimePermissionLauncher.launch(missing)
                        },
                    )
                }
            }
            item {
                SettingsPermissionRow(
                    title = stringResource(R.string.settings_permission_all_files_title),
                    summaryGranted = stringResource(R.string.settings_permission_all_files_summary_granted),
                    summaryMissing = stringResource(R.string.settings_permission_all_files_summary_missing),
                    granted = allFilesAccess,
                    grantLabel = grantLabel,
                    activeLabel = activeLabel,
                    leadingIcon = Icons.Outlined.Storage,
                    onGrant = { openAllFilesAccessFromSettings() },
                )
            }
            item {
                SettingsPermissionRow(
                    title = stringResource(R.string.settings_permission_device_location_title),
                    summaryGranted = stringResource(R.string.settings_permission_device_location_summary_granted),
                    summaryMissing = stringResource(R.string.settings_permission_device_location_summary_missing),
                    granted = deviceLocationGranted,
                    grantLabel = grantLabel,
                    activeLabel = activeLabel,
                    leadingIcon = Icons.Outlined.LocationOn,
                    onGrant = {
                        val missing = AppStartupPermissions.missingDeviceLocation(context)
                        if (missing.isNotEmpty()) runtimePermissionLauncher.launch(missing)
                    },
                )
            }
            item {
                val batteryInfoTitle = stringResource(R.string.settings_battery_optimization_info_title)
                val batteryInfoBody = stringResource(R.string.settings_battery_optimization_info_body) +
                    if (BatteryOptimization.isSamsungDevice()) {
                        "\n\n" + stringResource(R.string.settings_battery_optimization_samsung_hint)
                    } else {
                        ""
                    }
                ListItem(
                    headlineContent = {
                        SettingsHeadlineWithInfo(
                            title = stringResource(R.string.settings_battery_optimization_title),
                            onInfoClick = {
                                settingsInfo = SettingsInfoDialog(
                                    title = batteryInfoTitle,
                                    body = batteryInfoBody,
                                )
                            },
                        )
                    },
                    supportingContent = {
                        Column {
                            Text(
                                text = if (batteryOptimizationExempt) {
                                    stringResource(R.string.settings_battery_optimization_summary_exempt)
                                } else {
                                    stringResource(R.string.settings_battery_optimization_summary_restricted)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (!batteryOptimizationExempt && BatteryOptimization.isSamsungDevice()) {
                                Text(
                                    text = stringResource(R.string.settings_battery_optimization_samsung_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    },
                    leadingContent = {
                        Icon(Icons.Outlined.BatteryChargingFull, contentDescription = null)
                    },
                    trailingContent = {
                        if (batteryOptimizationExempt) {
                            Text(
                                activeLabel,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(end = 8.dp),
                            )
                        } else {
                            Button(onClick = { BatteryOptimization.launchExemptionRequest(context) }) {
                                Text(grantLabel)
                            }
                        }
                    },
                )
            }

            item {
                SettingsSectionTitle(title = "Laboratório", icon = Icons.Outlined.PhotoLibrary)
            }
            item {
                SettingsSwitchRow(
                    title = "Log de desempenho",
                    summary = "Registra prefetch e tempos no Logcat (tag OneGalleryPerf).",
                    info = SettingsInfoDialog(
                        title = "Log de desempenho",
                        body = "Útil para ver se prefetch de miniaturas e a grade estão rápidos. " +
                            "Filtre no Logcat por OneGalleryPerf.",
                    ),
                    checked = logPerformanceTraces,
                    onInfoClick = { settingsInfo = it },
                    onCheckedChange = { enabled ->
                        logPerformanceTraces = enabled
                        galleryPreferences.logPerformanceTraces = enabled
                        com.onegallery.sync.util.GalleryPerfLogger.enabled = enabled
                    },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Erros") },
                    supportingContent = {
                        Text(
                            "Fechamentos e outras falhas, como um erro da nuvem. Dá para abrir o texto e apagar.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    },
                    trailingContent = {
                        Button(onClick = { showCrashHistory = true }) {
                            Text("Ver")
                        }
                    },
                )
            }
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 20.dp, bottom = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Versão ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        textAlign = TextAlign.Center,
                    )
                }
            }
            }
            LazyColumnVerticalScrollbar(
                listState = listState,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .padding(end = 6.dp, top = 8.dp, bottom = 24.dp),
            )
        }
    }

    if (showReprocessConfirm) {
        AlertDialog(
            onDismissRequest = { showReprocessConfirm = false },
            title = { Text("Checagem completa da galeria?") },
            text = {
                Text(
                    "Percorre todos os arquivos e só completa o que ainda falta: data, GPS ou miniatura. " +
                        "Foto já conferida, inclusive sem GPS, não é reaberta. " +
                        "Não apaga fotos nem o índice de sincronismo.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReprocessConfirm = false
                        syncTasks.reprocessEntireGallery(userInitiated = true)
                    },
                ) {
                    Text("Conferir")
                }
            },
            dismissButton = {
                TextButton(onClick = { showReprocessConfirm = false }) {
                    Text("Cancelar")
                }
            },
        )
    }

    if (showResetIndexConfirm) {
        AlertDialog(
            onDismissRequest = { showResetIndexConfirm = false },
            title = { Text("Zerar índice e recomeçar?") },
            text = {
                Text(
                    "O app esquece o índice atual (pastas, estados de sync, miniaturas em cache) e " +
                        "sincroniza de novo com a galeria do aparelho e a pasta escolhida no $cloudName.\n\n" +
                        "Não apaga fotos ou vídeos na Samsung/Galeria nem arquivos na nuvem.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetIndexConfirm = false
                        syncTasks.resetSyncIndexAndResync(userInitiated = true)
                    },
                ) {
                    Text("Zerar e sincronizar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetIndexConfirm = false }) {
                    Text("Cancelar")
                }
            },
        )
    }
}

private data class SettingsInfoDialog(
    val title: String,
    val body: String,
)

@Composable
private fun SettingsHeadlineWithInfo(
    title: String,
    onInfoClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = onInfoClick,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                Icons.Outlined.Info,
                contentDescription = "Mais informações",
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    summary: String,
    info: SettingsInfoDialog,
    checked: Boolean,
    onInfoClick: (SettingsInfoDialog) -> Unit,
    onCheckedChange: (Boolean) -> Unit,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    ListItem(
        headlineContent = {
            SettingsHeadlineWithInfo(
                title = title,
                onInfoClick = { onInfoClick(info) },
            )
        },
        supportingContent = {
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = leadingContent,
        trailingContent = {
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        },
    )
}

private fun formatSyncIntervalMinutes(minutes: Int): String {
    if (minutes < 60) return "$minutes min"
    val hours = minutes / 60
    val rest = minutes % 60
    return if (rest == 0) "$hours h" else "$hours h $rest min"
}

@Composable
private fun SettingsSectionTitle(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    ListItem(
        headlineContent = {
            Text(title, style = MaterialTheme.typography.titleMedium)
        },
        leadingContent = {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        },
    )
}

@Composable
private fun SettingsPermissionRow(
    title: String,
    summaryGranted: String,
    summaryMissing: String,
    granted: Boolean,
    grantLabel: String,
    activeLabel: String,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector,
    onGrant: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(
                if (granted) summaryGranted else summaryMissing,
                style = MaterialTheme.typography.bodySmall,
            )
        },
        leadingContent = {
            Icon(leadingIcon, contentDescription = null)
        },
        trailingContent = {
            if (granted) {
                Text(
                    activeLabel,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(end = 8.dp),
                )
            } else {
                Button(onClick = onGrant) {
                    Text(grantLabel)
                }
            }
        },
    )
}
