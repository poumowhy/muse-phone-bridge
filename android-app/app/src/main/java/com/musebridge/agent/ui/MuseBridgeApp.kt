package com.musebridge.agent.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.musebridge.agent.accessibility.MuseAccessibilityService
import com.musebridge.agent.network.ConnectionState
import com.musebridge.agent.safety.AuditEntry
import com.musebridge.agent.safety.AuditLogStore
import com.musebridge.agent.safety.DefaultProtectedPackages
import com.musebridge.agent.service.BridgeForegroundService
import com.musebridge.agent.service.MuseBridgeAppContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val BrandLightColors = lightColorScheme(
    primary = Color(0xFF0F5C6E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCDEAF1),
    onPrimaryContainer = Color(0xFF04262E),
    secondary = Color(0xFF2F6F7E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD6E9EE),
    onSecondaryContainer = Color(0xFF0C2A32),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFFDECEB),
    onErrorContainer = Color(0xFF5C110C),
    surface = Color(0xFFF7FAFB),
    onSurface = Color(0xFF142024),
    surfaceVariant = Color(0xFFE6EEF0),
    onSurfaceVariant = Color(0xFF42555B),
)

private val BrandDarkColors = darkColorScheme(
    primary = Color(0xFF72CBE0),
    onPrimary = Color(0xFF003642),
    primaryContainer = Color(0xFF0A4756),
    onPrimaryContainer = Color(0xFFCDEAF1),
    secondary = Color(0xFF9AC9D4),
    onSecondary = Color(0xFF0F3540),
    secondaryContainer = Color(0xFF244B55),
    onSecondaryContainer = Color(0xFFD6E9EE),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
    errorContainer = Color(0xFF7A1C16),
    onErrorContainer = Color(0xFFFDECEB),
    surface = Color(0xFF0E1517),
    onSurface = Color(0xFFDEEAED),
    surfaceVariant = Color(0xFF233035),
    onSurfaceVariant = Color(0xFFB5C6CB),
)

private val SuccessTint = Color(0xFF1B6E3F)
private val SuccessContainer = Color(0xFFE5F4EB)
private val WarningTint = Color(0xFF8C5300)
private val WarningContainer = Color(0xFFFFF3DC)

@Composable
fun MuseBridgeTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) BrandDarkColors else BrandLightColors,
        content = content,
    )
}

private enum class MuseTab(
    val label: String,
    val icon: ImageVector,
) {
    CONNECT("连接与控制", Icons.Default.Link),
    SAFETY("受保护应用", Icons.Default.Security),
    AUDIT("操作日志", Icons.Default.History),
}

private data class PermissionChecklistState(
    val accessibilityEnabled: Boolean = false,
    val overlayGranted: Boolean = false,
    val notificationGranted: Boolean = false,
    val ignoringBatteryOptimizations: Boolean = false,
) {
    val readyCount: Int
        get() = listOf(
            accessibilityEnabled,
            overlayGranted,
            notificationGranted,
            ignoringBatteryOptimizations,
        ).count { it }
}

private data class ManagedAppItem(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MuseBridgeApp(container: MuseBridgeAppContainer) {
    val snackbarHostState = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()
    var selectedTab by rememberSaveable { mutableStateOf(MuseTab.CONNECT) }

    val isLocked by container.lockStore.isLockedFlow.collectAsStateWithLifecycle()
    val connectionState by container.webSocketClient.connectionState.collectAsStateWithLifecycle()
    val appState by container.appStateStore.stateFlow.collectAsStateWithLifecycle()
    val protectedPackages by container.safetyPolicy.protectedPackagesFlow.collectAsStateWithLifecycle()
    val auditEntries by container.auditLog.entriesFlow.collectAsStateWithLifecycle()

    val showMessage: (String) -> Unit = { message ->
        uiScope.launch {
            snackbarHostState.showSnackbar(message)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "MuseBridge",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = selectedTab.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    if (isLocked) {
                        StatusBadge(
                            text = "已锁定",
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                    } else {
                        ConnectionStatusBadge(
                            state = connectionState,
                            modifier = Modifier.padding(end = 12.dp),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        bottomBar = {
            NavigationBar {
                MuseTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = { Icon(imageVector = tab.icon, contentDescription = tab.label) },
                        label = { Text(text = tab.label, maxLines = 1) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedTab) {
                MuseTab.CONNECT -> ConnectControlTab(
                    container = container,
                    isLocked = isLocked,
                    connectionState = connectionState,
                    appState = appState,
                    onMessage = showMessage,
                )

                MuseTab.SAFETY -> ProtectedAppsTab(
                    container = container,
                    protectedPackages = protectedPackages,
                    onMessage = showMessage,
                )

                MuseTab.AUDIT -> AuditLogTab(
                    entries = auditEntries,
                    onClear = {
                        container.auditLog.clear()
                        showMessage("操作日志已清空")
                    },
                )
            }
        }
    }
}

@Composable
private fun ConnectControlTab(
    container: MuseBridgeAppContainer,
    isLocked: Boolean,
    connectionState: ConnectionState,
    appState: AppConnectionState,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val accessibilityService by MuseAccessibilityService.currentInstance.collectAsStateWithLifecycle()

    var wsUrlInput by remember { mutableStateOf(appState.wsUrl) }
    var deviceIdInput by remember { mutableStateOf(appState.deviceId.ifBlank { container.deviceId }) }
    var deviceTokenInput by remember { mutableStateOf(appState.deviceToken) }
    var showToken by rememberSaveable { mutableStateOf(false) }

    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteDraft by remember { mutableStateOf("") }
    var pasteError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(appState.wsUrl, appState.deviceId, appState.deviceToken) {
        if (appState.wsUrl != wsUrlInput && appState.wsUrl.isNotEmpty()) {
            wsUrlInput = appState.wsUrl
        }
        if (appState.deviceId != deviceIdInput && appState.deviceId.isNotEmpty()) {
            deviceIdInput = appState.deviceId
        }
        if (appState.deviceToken != deviceTokenInput && appState.deviceToken.isNotEmpty()) {
            deviceTokenInput = appState.deviceToken
        }
    }

    var permissions by remember {
        mutableStateOf(readPermissionChecklist(context, accessibilityService != null))
    }

    LaunchedEffect(accessibilityService) {
        permissions = readPermissionChecklist(context, accessibilityService != null)
    }

    DisposableEffect(lifecycleOwner, context, accessibilityService) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissions = readPermissionChecklist(
                    context,
                    MuseAccessibilityService.currentInstance.value != null,
                )
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissions = readPermissionChecklist(
            context,
            MuseAccessibilityService.currentInstance.value != null,
        )
        if (!granted) {
            val permanentlyDenied = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                (context as? Activity)?.let { activity ->
                    !ActivityCompat.shouldShowRequestPermissionRationale(
                        activity,
                        Manifest.permission.POST_NOTIFICATIONS,
                    )
                } == true
            if (permanentlyDenied) {
                onMessage("通知权限已被永久拒绝，请在系统设置中手动开启")
                openNotificationSettings(
                    context = context,
                    onError = { onMessage("无法打开通知权限设置") },
                )
            } else {
                onMessage("通知权限未授予，前台服务状态可能不会显示")
            }
        }
    }

    val applyImportedConfig: (PairingConfig) -> Unit = { config ->
        container.applyPairingConfig(config)
        wsUrlInput = config.wsUrl
        deviceIdInput = config.deviceId
        deviceTokenInput = config.deviceToken
        onMessage("已导入配对配置")
    }

    val isActiveLink = connectionState is ConnectionState.Connected ||
        connectionState is ConnectionState.Connecting

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        EmergencyLockBanner(
            isLocked = isLocked,
            onUnlock = {
                container.unlockByUser()
                onMessage("已恢复远程控制")
            },
            onTriggerLock = {
                container.triggerEmergencyLock()
                onMessage("已触发急停锁定")
            },
        )

        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "网关连接与配对",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    ConnectionStatusBadge(state = connectionState)
                }

                if (connectionState is ConnectionState.Error) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = connectionState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }

                OutlinedTextField(
                    value = wsUrlInput,
                    onValueChange = { wsUrlInput = it },
                    label = { Text("网关 WebSocket 地址 (wsUrl)") },
                    placeholder = { Text("wss://your-gateway.example/ws/device") },
                    singleLine = true,
                    supportingText = if (wsUrlInput.trim().startsWith("ws://")) {
                        { Text("提示：Android 默认禁止明文流量，正式环境请使用 wss://") }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = deviceIdInput,
                    onValueChange = { deviceIdInput = it },
                    label = { Text("设备 ID (deviceId)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = deviceTokenInput,
                    onValueChange = { deviceTokenInput = it },
                    label = { Text("设备令牌 (deviceToken)") },
                    singleLine = true,
                    visualTransformation = if (showToken) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                imageVector = if (showToken) {
                                    Icons.Default.VisibilityOff
                                } else {
                                    Icons.Default.Visibility
                                },
                                contentDescription = if (showToken) "隐藏令牌" else "显示令牌",
                            )
                        }
                    },
                    supportingText = {
                        Text("仅保存在本机 SharedPreferences，不会写入任何日志")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            val clipText = readClipboardText(context).orEmpty().trim()
                            if (clipText.isNotEmpty()) {
                                val parsed = PairingConfigParser.parse(clipText)
                                if (parsed is PairingParseResult.Success) {
                                    applyImportedConfig(parsed.config)
                                    return@FilledTonalButton
                                }
                            }
                            pasteDraft = clipText
                            pasteError = null
                            showPasteDialog = true
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentPaste,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "粘贴配对 JSON",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Button(
                        onClick = {
                            if (isActiveLink) {
                                disconnectFromGateway(context, container, onMessage)
                            } else {
                                val wsUrl = wsUrlInput.trim()
                                val deviceId = deviceIdInput.trim()
                                val deviceToken = deviceTokenInput.trim()
                                val urlError = PairingConfigParser.validateWsUrl(wsUrl)
                                if (urlError != null) {
                                    onMessage(urlError)
                                    return@Button
                                }
                                if (deviceId.isEmpty() || deviceToken.isEmpty()) {
                                    onMessage("请先填写完整的 deviceId 和 deviceToken")
                                    return@Button
                                }
                                val config = PairingConfig(
                                    wsUrl = wsUrl,
                                    deviceId = deviceId,
                                    deviceToken = deviceToken,
                                )
                                container.applyPairingConfig(config)
                                connectToGateway(context, config, onMessage)
                            }
                        },
                        colors = if (isActiveLink) {
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            )
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = if (isActiveLink) "断开连接" else "连接网关",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        PermissionChecklistCard(
            permissions = permissions,
            onOpenAccessibility = {
                openIntentSafely(
                    context = context,
                    intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    onError = { onMessage("无法打开无障碍设置页") },
                )
            },
            onOpenOverlay = {
                val packageUri = Uri.parse("package:${context.packageName}")
                openIntentSafely(
                    context = context,
                    intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri),
                    fallbackIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
                    onError = { onMessage("无法打开悬浮窗权限设置") },
                )
            },
            onRequestNotifications = {
                val hasRuntimeGrant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) == PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasRuntimeGrant) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    openNotificationSettings(
                        context = context,
                        onError = { onMessage("无法打开通知权限设置") },
                    )
                }
            },
            onRequestBatteryOptimization = {
                val packageUri = Uri.parse("package:${context.packageName}")
                openIntentSafely(
                    context = context,
                    intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri),
                    fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    onError = { onMessage("无法打开电池优化设置") },
                )
            },
        )
    }

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("导入配对 JSON") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "粘贴 npm run pair 输出的 androidAppConfig JSON 或完整 --json 配置。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val errorText = pasteError
                    OutlinedTextField(
                        value = pasteDraft,
                        onValueChange = {
                            pasteDraft = it
                            pasteError = null
                        },
                        placeholder = { Text("{\"wsUrl\":\"wss://...\",\"deviceId\":\"...\",\"deviceToken\":\"...\"}") },
                        minLines = 4,
                        maxLines = 8,
                        isError = errorText != null,
                        supportingText = if (errorText != null) {
                            { Text(errorText) }
                        } else {
                            null
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        when (val parsed = PairingConfigParser.parse(pasteDraft)) {
                            is PairingParseResult.Success -> {
                                showPasteDialog = false
                                applyImportedConfig(parsed.config)
                            }
                            is PairingParseResult.Error -> {
                                pasteError = parsed.message
                            }
                        }
                    },
                ) {
                    Text("导入")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun EmergencyLockBanner(
    isLocked: Boolean,
    onUnlock: () -> Unit,
    onTriggerLock: () -> Unit,
) {
    if (isLocked) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(28.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "已急停锁定：所有远程控制已禁用",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = "锁定状态已持久化，仅可由你在本机手动点击恢复。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
                Button(
                    onClick = onUnlock,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Default.LockOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("恢复控制")
                }
            }
        }
    } else {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Default.LockOpen,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = "控制已解锁",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "异常时可立即锁定阻断全部远程操作",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = onTriggerLock,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("立即急停锁定", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun PermissionChecklistCard(
    permissions: PermissionChecklistState,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "权限与电池优化自检",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                StatusBadge(
                    text = "${permissions.readyCount} / 4 已就绪",
                    containerColor = if (permissions.readyCount == 4) SuccessContainer else WarningContainer,
                    contentColor = if (permissions.readyCount == 4) SuccessTint else WarningTint,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            PermissionRow(
                title = "无障碍服务",
                subtitle = if (permissions.accessibilityEnabled) "已连接，可执行界面读取与手势操作" else "未启用，请在系统设置中开启 MuseBridge",
                granted = permissions.accessibilityEnabled,
                actionLabel = if (permissions.accessibilityEnabled) "管理" else "去开启",
                onAction = onOpenAccessibility,
            )
            HorizontalDivider()
            PermissionRow(
                title = "悬浮急停球权限",
                subtitle = if (permissions.overlayGranted) "已授权，连接期间显示可拖动急停球" else "未授权，建议开启以便随时一键急停",
                granted = permissions.overlayGranted,
                actionLabel = if (permissions.overlayGranted) "管理" else "去授权",
                onAction = onOpenOverlay,
            )
            HorizontalDivider()
            PermissionRow(
                title = "通知权限",
                subtitle = if (permissions.notificationGranted) "已授权，状态栏可快速锁定或断开" else "未授权，Android 13+ 需要此权限显示前台通知",
                granted = permissions.notificationGranted,
                actionLabel = if (permissions.notificationGranted) "管理" else "去授权",
                onAction = onRequestNotifications,
            )
            HorizontalDivider()
            PermissionRow(
                title = "忽略电池优化",
                subtitle = if (permissions.ignoringBatteryOptimizations) "已加入白名单，降低后台断连概率" else "未加入，系统休眠可能会中断长连接",
                granted = permissions.ignoringBatteryOptimizations,
                actionLabel = if (permissions.ignoringBatteryOptimizations) "查看" else "去设置",
                onAction = onRequestBatteryOptimization,
            )
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = null,
            tint = if (granted) SuccessTint else WarningTint,
            modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onAction) {
            Text(actionLabel)
        }
    }
}

@Composable
private fun ProtectedAppsTab(
    container: MuseBridgeAppContainer,
    protectedPackages: Set<String>,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var onlyProtected by rememberSaveable { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(true) }
    var installedApps by remember { mutableStateOf<List<ManagedAppItem>>(emptyList()) }

    LaunchedEffect(context) {
        isLoading = true
        installedApps = withContext(Dispatchers.IO) {
            loadManagedApps(context.packageManager, protectedPackages)
        }
        isLoading = false
    }

    val selfApp = remember(installedApps) {
        installedApps.firstOrNull { it.packageName == DefaultProtectedPackages.SELF_PACKAGE }
            ?: ManagedAppItem(
                packageName = DefaultProtectedPackages.SELF_PACKAGE,
                label = "MuseBridge",
                isSystem = false,
            )
    }

    val filteredApps = remember(installedApps, protectedPackages, searchQuery, onlyProtected) {
        val needle = searchQuery.trim().lowercase(Locale.ROOT)
        installedApps
            .asSequence()
            .filter { it.packageName != DefaultProtectedPackages.SELF_PACKAGE }
            .filter { !onlyProtected || it.packageName in protectedPackages }
            .filter { item ->
                needle.isEmpty() ||
                    item.label.lowercase(Locale.ROOT).contains(needle) ||
                    item.packageName.lowercase(Locale.ROOT).contains(needle)
            }
            .toList()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("搜索应用名或包名") },
            leadingIcon = { Icon(imageVector = Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(imageVector = Icons.Default.Close, contentDescription = "清除搜索")
                    }
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            FilterChip(
                selected = onlyProtected,
                onClick = { onlyProtected = !onlyProtected },
                label = { Text("仅显示已保护") },
            )
            Text(
                text = "已保护 ${protectedPackages.size} 个应用",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = selfApp.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${selfApp.packageName} · 永久受保护（防远程篡改）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(
                    checked = true,
                    onCheckedChange = null,
                    enabled = false,
                )
            }
        }

        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        } else if (filteredApps.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "没有匹配的应用",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(
                    items = filteredApps,
                    key = { it.packageName },
                ) { app ->
                    val isProtected = app.packageName in protectedPackages
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (app.isSystem) "${app.packageName} · 系统" else app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Switch(
                                checked = isProtected,
                                onCheckedChange = { checked ->
                                    val updated = container.safetyPolicy.setPackageProtected(
                                        app.packageName,
                                        checked,
                                    )
                                    if (!updated) {
                                        onMessage("无法修改该应用的保护状态")
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AuditLogTab(
    entries: List<AuditEntry>,
    onClear: () -> Unit,
) {
    val keyedEntries = remember(entries) {
        entries.mapIndexed { idx, entry -> idx to entry }.asReversed()
    }
    val timeFormatter = remember {
        DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "最近 ${keyedEntries.size} / ${AuditLogStore.DEFAULT_MAX_ENTRIES} 条记录",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = onClear,
                enabled = keyedEntries.isNotEmpty(),
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("清空日志")
            }
        }

        if (keyedEntries.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = "暂无操作记录",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(
                    items = keyedEntries,
                    key = { (idx, entry) -> "$idx-${entry.timestampMs}-${entry.method}" },
                ) { (_, entry) ->
                    val outcomeKind = classifyAuditOutcome(entry.outcome)
                    val badgeBg = when (outcomeKind) {
                        AuditOutcomeKind.ERROR -> MaterialTheme.colorScheme.errorContainer
                        AuditOutcomeKind.SUCCESS -> SuccessContainer
                        AuditOutcomeKind.NEUTRAL -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    val badgeFg = when (outcomeKind) {
                        AuditOutcomeKind.ERROR -> MaterialTheme.colorScheme.error
                        AuditOutcomeKind.SUCCESS -> SuccessTint
                        AuditOutcomeKind.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    val timestampText = remember(entry.timestampMs, timeFormatter) {
                        try {
                            timeFormatter.format(Instant.ofEpochMilli(entry.timestampMs))
                        } catch (ignored: RuntimeException) {
                            entry.timestampMs.toString()
                        }
                    }

                    Card(
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = entry.method,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                StatusBadge(
                                    text = entry.outcome,
                                    containerColor = badgeBg,
                                    contentColor = badgeFg,
                                )
                            }
                            if (entry.summary.isNotBlank()) {
                                Text(
                                    text = entry.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = timestampText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "${entry.durationMs} ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusBadge(
    state: ConnectionState,
    modifier: Modifier = Modifier,
) {
    val (label, bg, fg) = when (state) {
        is ConnectionState.Connected -> Triple("已连接", SuccessContainer, SuccessTint)
        is ConnectionState.Connecting -> Triple("连接中…", WarningContainer, WarningTint)
        is ConnectionState.Error -> Triple(
            "连接异常",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.error,
        )
        is ConnectionState.Disconnected -> Triple(
            "未连接",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    StatusBadge(
        text = label,
        containerColor = bg,
        contentColor = fg,
        modifier = modifier,
    )
}

@Composable
private fun StatusBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(999.dp),
        modifier = modifier,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

private fun readPermissionChecklist(
    context: Context,
    accessibilityEnabled: Boolean,
): PermissionChecklistState {
    val overlayGranted = try {
        Settings.canDrawOverlays(context)
    } catch (ignored: RuntimeException) {
        false
    }
    val runtimeNotificationGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
    val notificationsEnabled = try {
        NotificationManagerCompat.from(context).areNotificationsEnabled()
    } catch (ignored: RuntimeException) {
        false
    }
    val ignoringBattery = try {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    } catch (ignored: RuntimeException) {
        false
    }
    return PermissionChecklistState(
        accessibilityEnabled = accessibilityEnabled,
        overlayGranted = overlayGranted,
        notificationGranted = runtimeNotificationGranted && notificationsEnabled,
        ignoringBatteryOptimizations = ignoringBattery,
    )
}

private fun readClipboardText(context: Context): String? {
    return try {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount == 0) {
            return null
        }
        clip.getItemAt(0)?.coerceToText(context)?.toString()
    } catch (ignored: RuntimeException) {
        null
    }
}

private fun connectToGateway(
    context: Context,
    config: PairingConfig,
    onMessage: (String) -> Unit,
) {
    val intent = BridgeForegroundService.connectIntent(
        context = context,
        wsUrl = config.wsUrl,
        deviceToken = config.deviceToken,
    )
    try {
        ContextCompat.startForegroundService(context, intent)
    } catch (err: RuntimeException) {
        onMessage("启动连接服务失败：${err.message ?: "请检查后台与通知权限"}")
    }
}

private fun disconnectFromGateway(
    context: Context,
    container: MuseBridgeAppContainer,
    onMessage: (String) -> Unit,
) {
    try {
        context.startService(BridgeForegroundService.disconnectIntent(context))
    } catch (err: RuntimeException) {
        container.workflowRunner.abortActive()
        container.webSocketClient.disconnect()
        onMessage("已断开连接")
    }
}

private fun openNotificationSettings(
    context: Context,
    onError: () -> Unit,
) {
    val appSettingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    }
    val detailsIntent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    )
    openIntentSafely(
        context = context,
        intent = appSettingsIntent,
        fallbackIntent = detailsIntent,
        onError = onError,
    )
}

private fun openIntentSafely(
    context: Context,
    intent: Intent,
    fallbackIntent: Intent? = null,
    onError: () -> Unit,
) {
    try {
        context.startActivity(intent)
        return
    } catch (ignored: ActivityNotFoundException) {
        // Try fallback below.
    } catch (ignored: SecurityException) {
        // Try fallback below.
    }
    if (fallbackIntent != null) {
        try {
            context.startActivity(fallbackIntent)
            return
        } catch (ignored: ActivityNotFoundException) {
            // Fall through to error message.
        } catch (ignored: SecurityException) {
            // Fall through to error message.
        }
    }
    onError()
}

@Suppress("DEPRECATION")
private fun loadManagedApps(
    packageManager: PackageManager,
    protectedPackages: Set<String>,
): List<ManagedAppItem> {
    val byPackage = LinkedHashMap<String, ManagedAppItem>()
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(0L),
            )
        } else {
            packageManager.queryIntentActivities(launcherIntent, 0)
        }
    } catch (ignored: RuntimeException) {
        emptyList()
    }

    for (info in resolved) {
        val activityInfo = info.activityInfo ?: continue
        val pkg = activityInfo.packageName?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        if (byPackage.containsKey(pkg)) {
            continue
        }
        val isSystem = ((activityInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
        val label = try {
            info.loadLabel(packageManager)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: pkg
        } catch (ignored: RuntimeException) {
            pkg
        }
        byPackage[pkg] = ManagedAppItem(
            packageName = pkg,
            label = label,
            isSystem = isSystem,
        )
    }

    for (pkg in protectedPackages) {
        val normalized = pkg.trim()
        if (normalized.isEmpty() || byPackage.containsKey(normalized)) {
            continue
        }
        val appInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(
                    normalized,
                    PackageManager.ApplicationInfoFlags.of(0L),
                )
            } else {
                packageManager.getApplicationInfo(normalized, 0)
            }
        } catch (ignored: PackageManager.NameNotFoundException) {
            null
        } catch (ignored: RuntimeException) {
            null
        } ?: continue
        val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        val label = try {
            packageManager.getApplicationLabel(appInfo).toString().trim()
                .takeIf { it.isNotEmpty() } ?: normalized
        } catch (ignored: RuntimeException) {
            normalized
        }
        byPackage[normalized] = ManagedAppItem(
            packageName = normalized,
            label = label,
            isSystem = isSystem,
        )
    }

    return byPackage.values.sortedWith(
        compareBy<ManagedAppItem> { it.label.lowercase(Locale.ROOT) }
            .thenBy { it.packageName },
    )
}
