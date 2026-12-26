package com.musebridge.agent.service

import android.content.Context
import android.content.SharedPreferences
import com.musebridge.agent.accessibility.MuseAccessibilityService
import com.musebridge.agent.network.AndroidPhoneEnvironment
import com.musebridge.agent.network.EnvironmentWorkflowStepExecutor
import com.musebridge.agent.network.GatewayWebSocketClient
import com.musebridge.agent.network.RpcDispatcher
import com.musebridge.agent.network.WorkflowRunner
import com.musebridge.agent.protocol.DeviceInfoPayload
import com.musebridge.agent.safety.AuditLogStore
import com.musebridge.agent.safety.KeyValueStore
import com.musebridge.agent.safety.LockStateStore
import com.musebridge.agent.safety.SafetyPolicyManager
import com.musebridge.agent.safety.SharedPreferencesKeyValueStore
import com.musebridge.agent.ui.AppStateStore
import com.musebridge.agent.ui.PairingConfig
import java.time.Instant
import java.util.UUID

/**
 * Shared process-wide dependency container initialized from `applicationContext`.
 *
 * Both [BridgeForegroundService] and UI components (`MuseBridgeApplication` / `MainActivity`)
 * obtain safety stores, workflow runner, RPC dispatcher, and WebSocket client from this single
 * instance so lock state, audit logs, and connection telemetry never split-brain.
 */
class MuseBridgeAppContainer private constructor(context: Context) {

    val appContext: Context = context.applicationContext

    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val keyValueStore: KeyValueStore = SharedPreferencesKeyValueStore(prefs)
    val lockStore: LockStateStore = LockStateStore(keyValueStore)
    val safetyPolicy: SafetyPolicyManager = SafetyPolicyManager(keyValueStore, lockStore)
    val auditLog: AuditLogStore = AuditLogStore(keyValueStore)

    @Volatile
    private var _deviceId: String = loadOrCreateDeviceId()

    val deviceId: String
        get() = _deviceId

    val appStateStore: AppStateStore = AppStateStore(
        store = keyValueStore,
        deviceIdKey = KEY_DEVICE_ID,
    )

    val phoneEnvironment: AndroidPhoneEnvironment = AndroidPhoneEnvironment(
        context = appContext,
        deviceId = _deviceId,
        lockStore = lockStore,
        safetyPolicy = safetyPolicy,
        deviceIdProvider = { _deviceId },
    )

    val workflowRunner: WorkflowRunner = WorkflowRunner(
        lockStore = lockStore,
        safetyPolicy = safetyPolicy,
        executor = EnvironmentWorkflowStepExecutor(
            env = phoneEnvironment,
            lockStore = lockStore,
            safetyPolicy = safetyPolicy,
        ),
    )

    val rpcDispatcher: RpcDispatcher = RpcDispatcher(
        env = phoneEnvironment,
        lockStore = lockStore,
        safetyPolicy = safetyPolicy,
        auditLog = auditLog,
        workflowRunner = workflowRunner,
        onDeviceStateChanged = { pushDeviceState() },
    )

    val webSocketClient: GatewayWebSocketClient = GatewayWebSocketClient(
        dispatcher = rpcDispatcher,
        deviceInfoProvider = ::buildDeviceInfo,
        deviceModelProvider = { phoneEnvironment.model },
    )

    fun buildDeviceInfo(): DeviceInfoPayload {
        val (screenWidth, screenHeight) = phoneEnvironment.screenSize()
        return DeviceInfoPayload(
            deviceId = deviceId,
            model = phoneEnvironment.model,
            androidVersion = phoneEnvironment.androidVersion,
            screenWidth = screenWidth.coerceAtLeast(0),
            screenHeight = screenHeight.coerceAtLeast(0),
            accessibilityEnabled = MuseAccessibilityService.currentInstance.value != null,
            lockedByUser = lockStore.isLocked(),
            lastSeen = Instant.now().toString(),
        )
    }

    fun pushDeviceState(): Boolean = webSocketClient.sendDeviceState()

    fun triggerEmergencyLock() {
        lockStore.triggerEmergencyLock()
        workflowRunner.abortActive()
        pushDeviceState()
    }

    fun unlockByUser() {
        lockStore.unlockByUser()
        pushDeviceState()
    }

    fun toggleEmergencyLock(): Boolean {
        return if (lockStore.isLocked()) {
            unlockByUser()
            false
        } else {
            triggerEmergencyLock()
            true
        }
    }

    fun updateDeviceId(newDeviceId: String): Boolean {
        val normalized = newDeviceId.trim()
        if (normalized.isEmpty()) {
            return false
        }
        keyValueStore.putString(KEY_DEVICE_ID, normalized)
        _deviceId = normalized
        appStateStore.refreshFromStore()
        return true
    }

    fun applyPairingConfig(config: PairingConfig) {
        val normalizedId = config.deviceId.trim()
        if (normalizedId.isNotEmpty()) {
            _deviceId = normalizedId
        }
        appStateStore.saveConfig(config)
    }

    private fun loadOrCreateDeviceId(): String {
        val existing = keyValueStore.getString(KEY_DEVICE_ID, null)?.trim()
        if (!existing.isNullOrEmpty()) {
            return existing
        }
        val generated = "android-${UUID.randomUUID().toString().take(8)}"
        keyValueStore.putString(KEY_DEVICE_ID, generated)
        return generated
    }

    companion object {
        const val PREFS_NAME = "musebridge_prefs"
        const val KEY_DEVICE_ID = "device_id"

        @Volatile
        private var instance: MuseBridgeAppContainer? = null

        fun getInstance(context: Context): MuseBridgeAppContainer =
            instance ?: synchronized(this) {
                instance ?: MuseBridgeAppContainer(context.applicationContext).also { created ->
                    instance = created
                }
            }
    }
}
