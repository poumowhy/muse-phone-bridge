package com.musebridge.agent.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Shared JSON serializer configured to match `gateway/src/protocol.ts`.
 *
 * `explicitNulls = false` omits unset nullable properties on encode so Zod `.optional()`
 * fields on the gateway accept serialized frames cleanly, while `encodeDefaults = true`
 * retains non-null protocol defaults such as `DeviceStateEvent.type = "device_state"`.
 */
@OptIn(ExperimentalSerializationApi::class)
val BridgeJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    classDiscriminator = "action"
}

/**
 * Canonical error codes exchanged between the Android companion app and the MCP gateway.
 */
object BridgeErrorCodes {
    const val LOCKED_BY_USER = "LOCKED_BY_USER"
    const val ABORTED_BY_USER = "ABORTED_BY_USER"
    const val PROTECTED_PACKAGE = "PROTECTED_PACKAGE"
    const val SERVICE_DISABLED = "SERVICE_DISABLED"
    const val TIMEOUT = "TIMEOUT"
    const val INVALID_PARAMS = "INVALID_PARAMS"
    const val INTERNAL = "INTERNAL"
    const val DEVICE_OFFLINE = "DEVICE_OFFLINE"

    val ALL: Set<String> = setOf(
        LOCKED_BY_USER,
        ABORTED_BY_USER,
        PROTECTED_PACKAGE,
        SERVICE_DISABLED,
        TIMEOUT,
        INVALID_PARAMS,
        INTERNAL,
        DEVICE_OFFLINE,
    )
}

/**
 * Supported global navigation keys for `press_key` RPCs and workflow steps.
 */
object PressKeys {
    const val BACK = "back"
    const val HOME = "home"
    const val RECENTS = "recents"
    const val NOTIFICATIONS = "notifications"
    const val QUICK_SETTINGS = "quick_settings"

    val ALL: Set<String> = setOf(BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS)
}

/**
 * Live device metadata reported by the Android companion app.
 */
@Serializable
data class DeviceInfoPayload(
    val deviceId: String,
    val model: String,
    val androidVersion: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val accessibilityEnabled: Boolean,
    val lockedByUser: Boolean,
    val lastSeen: String,
)

/**
 * Unsolicited device state event pushed from the phone to the gateway over WebSocket.
 */
@Serializable
data class DeviceStateEvent(
    val type: String = "device_state",
    val payload: DeviceInfoPayload,
)

/**
 * Payload returned by `phone_status` (accessible even while locked).
 */
@Serializable
data class DeviceStatusPayload(
    val deviceId: String,
    val model: String,
    val androidVersion: String,
    val foregroundPackage: String? = null,
    @SerialName("protected")
    val isProtected: Boolean,
    val screenWidth: Int,
    val screenHeight: Int,
    val accessibilityEnabled: Boolean,
    val lockedByUser: Boolean,
    val lastSeen: String? = null,
)

/**
 * Structured error returned inside a failed JSON-RPC response frame.
 */
@Serializable
data class RpcErrorPayload(
    val code: String,
    val message: String,
)

/**
 * Gateway -> Phone JSON-RPC request frame.
 */
@Serializable
data class RpcRequest(
    val id: String,
    val method: String,
    val params: JsonObject = JsonObject(emptyMap()),
    val timeoutMs: Long? = null,
)

/**
 * Phone -> Gateway JSON-RPC response frame.
 */
@Serializable
data class RpcResponse(
    val id: String,
    val ok: Boolean,
    val result: JsonElement? = null,
    val error: RpcErrorPayload? = null,
) {
    companion object {
        fun success(id: String, result: JsonElement? = null): RpcResponse =
            RpcResponse(id = id, ok = true, result = result)

        fun failure(id: String, code: String, message: String): RpcResponse =
            RpcResponse(id = id, ok = false, error = RpcErrorPayload(code = code, message = message))
    }
}

/**
 * Declarative step hierarchy for `start_workflow` (discriminated on `"action"`).
 *
 * Always encode with static type [WorkflowStep] (e.g., `BridgeJson.encodeToString<WorkflowStep>(step)`)
 * so `kotlinx.serialization` emits the `"action"` discriminator.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("action")
sealed interface WorkflowStep {

    @Serializable
    @SerialName("launch_app")
    data class LaunchApp(
        val packageName: String? = null,
        val appName: String? = null,
    ) : WorkflowStep

    @Serializable
    @SerialName("wait_for_text")
    data class WaitForText(
        val text: String,
        val timeoutMs: Long? = null,
    ) : WorkflowStep

    @Serializable
    @SerialName("tap_text")
    data class TapText(
        val text: String,
        val index: Int? = null,
    ) : WorkflowStep

    @Serializable
    @SerialName("tap")
    data class Tap(
        val x: Double,
        val y: Double,
        val durationMs: Long? = null,
    ) : WorkflowStep

    @Serializable
    @SerialName("swipe")
    data class Swipe(
        val startX: Double,
        val startY: Double,
        val endX: Double,
        val endY: Double,
        val durationMs: Long? = null,
    ) : WorkflowStep

    @Serializable
    @SerialName("input_text")
    data class InputText(
        val text: String,
        val resourceId: String? = null,
        val clearFirst: Boolean? = null,
    ) : WorkflowStep

    @Serializable
    @SerialName("press_key")
    data class PressKey(
        val key: String,
    ) : WorkflowStep

    @Serializable
    @SerialName("sleep")
    data class Sleep(
        val durationMs: Long,
    ) : WorkflowStep
}

/**
 * Pruned Accessibility UI node returned by `ui_tree`.
 */
@Serializable
data class UiNodeDto(
    val nodeId: String,
    val text: String? = null,
    val desc: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val bounds: List<Int> = emptyList(),
    val center: List<Int> = emptyList(),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
)

/**
 * Execution record for a single workflow step.
 */
@Serializable
data class WorkflowStepResultDto(
    val index: Int,
    val action: String,
    val ok: Boolean,
    val message: String? = null,
    val errorCode: String? = null,
    val durationMs: Long = 0L,
)

/**
 * Snapshot returned by `start_workflow` and `workflow_status`.
 *
 * `status` values: `"running"`, `"completed"`, `"failed"`, `"aborted"`, `"locked"`.
 */
@Serializable
data class WorkflowStatusDto(
    val workflowId: String,
    val status: String,
    val completedSteps: Int,
    val totalSteps: Int,
    val results: List<WorkflowStepResultDto> = emptyList(),
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val startedAtMs: Long,
    val updatedAtMs: Long,
)
