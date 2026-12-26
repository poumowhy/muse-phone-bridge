package com.musebridge.agent.network

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.musebridge.agent.accessibility.GestureExecutor
import com.musebridge.agent.accessibility.MuseAccessibilityService
import com.musebridge.agent.accessibility.ScreenCapturer
import com.musebridge.agent.accessibility.ScreenshotResult
import com.musebridge.agent.accessibility.ScreenshotTooLargeException
import com.musebridge.agent.accessibility.TapElementResult
import com.musebridge.agent.accessibility.UiTreeExtractor
import com.musebridge.agent.protocol.BridgeErrorCodes
import com.musebridge.agent.protocol.BridgeJson
import com.musebridge.agent.protocol.DeviceStatusPayload
import com.musebridge.agent.protocol.PressKeys
import com.musebridge.agent.protocol.RpcRequest
import com.musebridge.agent.protocol.RpcResponse
import com.musebridge.agent.protocol.UiNodeDto
import com.musebridge.agent.protocol.WorkflowStatusDto
import com.musebridge.agent.protocol.WorkflowStep
import com.musebridge.agent.safety.AuditEntry
import com.musebridge.agent.safety.AuditLogStore
import com.musebridge.agent.safety.GuardedAction
import com.musebridge.agent.safety.LockStateStore
import com.musebridge.agent.safety.SafetyPolicyManager
import com.musebridge.agent.safety.SafetyVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.Locale

/**
 * Launchable application metadata returned by `list_apps`.
 */
@Serializable
data class AppInfoDto(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
)

/**
 * Pure-JVM seam over Android Accessibility, PackageManager, and device metadata so
 * [RpcDispatcher] can be unit-tested without Android framework stubs or Robolectric.
 */
interface PhoneEnvironment {
    val deviceId: String
    val model: String
    val androidVersion: String

    fun isAccessibilityEnabled(): Boolean
    fun visibleAppPackages(): List<String>
    fun foregroundPackage(): String?
    fun screenSize(): Pair<Int, Int>
    fun listApps(query: String?, includeSystem: Boolean): List<AppInfoDto>
    fun resolvePackageName(packageName: String?, appName: String?): String?
    fun launchApp(packageName: String): Boolean
    fun getUiTree(maxDepth: Int, maxNodes: Int, onlyInteractiveOrText: Boolean): List<UiNodeDto>
    suspend fun captureScreenshot(maxWidth: Int, quality: Int): ScreenshotResult
    suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean
    suspend fun tapElement(text: String?, desc: String?, resourceId: String?, index: Int): TapElementResult
    suspend fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long): Boolean
    fun inputText(text: String, resourceId: String?, clearFirst: Boolean): Boolean
    fun pressKey(key: String): Boolean
    suspend fun waitForText(text: String, timeoutMs: Long): Boolean
}

/**
 * Adapts a [PhoneEnvironment] to [WorkflowStepExecutor] for production and integration tests.
 */
class EnvironmentWorkflowStepExecutor(
    private val env: PhoneEnvironment,
    private val lockStore: LockStateStore,
    private val safetyPolicy: SafetyPolicyManager,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val pollIntervalMs: Long = DEFAULT_WAIT_POLL_INTERVAL_MS,
) : WorkflowStepExecutor {
    override fun visibleAppPackages(): List<String> = env.visibleAppPackages()

    override fun screenSize(): Pair<Int, Int> = env.screenSize()

    override fun resolvePackageName(packageName: String?, appName: String?): String? =
        env.resolvePackageName(packageName, appName)

    override suspend fun launchApp(packageName: String?, appName: String?): StepExecutionResult {
        val target = env.resolvePackageName(packageName, appName)
            ?: return StepExecutionResult(
                ok = false,
                message = "Unable to resolve package for launch_app",
                errorCode = BridgeErrorCodes.INVALID_PARAMS,
            )
        val launched = env.launchApp(target)
        return if (launched) {
            StepExecutionResult(ok = true, message = "Launched $target")
        } else {
            StepExecutionResult(
                ok = false,
                message = "Failed to launch '$target'",
                errorCode = BridgeErrorCodes.INTERNAL,
            )
        }
    }

    override suspend fun waitForText(text: String, timeoutMs: Long): StepExecutionResult {
        val needle = text.trim()
        if (needle.isEmpty()) {
            return StepExecutionResult(
                ok = false,
                message = "wait_for_text requires non-blank text",
                errorCode = BridgeErrorCodes.INVALID_PARAMS,
            )
        }
        val deadlineMs = clockMs() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            if (lockStore.isLocked()) {
                return StepExecutionResult(
                    ok = false,
                    message = "Emergency lock is active. Stopped waiting for text.",
                    errorCode = BridgeErrorCodes.LOCKED_BY_USER,
                )
            }
            if (lockStore.isAborted.get()) {
                return StepExecutionResult(
                    ok = false,
                    message = "Workflow aborted by user while waiting for text.",
                    errorCode = BridgeErrorCodes.ABORTED_BY_USER,
                )
            }
            val visiblePackages = try {
                env.visibleAppPackages().map { it.trim() }.filter { it.isNotEmpty() }
            } catch (ignored: RuntimeException) {
                emptyList()
            }
            if (visiblePackages.isEmpty()) {
                return StepExecutionResult(
                    ok = false,
                    message = "Unable to verify visible windows; failing closed while waiting for text.",
                    errorCode = BridgeErrorCodes.PROTECTED_PACKAGE,
                )
            }
            val verdict = safetyPolicy.evaluateWindows(visiblePackages, GuardedAction.READ_UI)
            if (verdict is SafetyVerdict.Blocked) {
                return StepExecutionResult(
                    ok = false,
                    message = verdict.reason,
                    errorCode = verdict.code,
                )
            }

            val nodes = env.getUiTree(
                maxDepth = UiTreeExtractor.DEFAULT_MAX_DEPTH,
                maxNodes = UiTreeExtractor.DEFAULT_MAX_NODES,
                onlyInteractiveOrText = true,
            )
            val found = nodes.any { node ->
                node.text?.contains(needle, ignoreCase = true) == true ||
                    node.desc?.contains(needle, ignoreCase = true) == true
            }
            if (found) {
                return StepExecutionResult(ok = true, message = "Found text")
            }
            val remainingMs = deadlineMs - clockMs()
            if (remainingMs <= 0L) {
                return StepExecutionResult(
                    ok = false,
                    message = "Timed out after ${timeoutMs}ms waiting for text",
                    errorCode = BridgeErrorCodes.TIMEOUT,
                )
            }
            delayFn(minOf(pollIntervalMs, remainingMs))
        }
    }

    override suspend fun tapText(text: String, index: Int): StepExecutionResult {
        val result = env.tapElement(text = text, desc = null, resourceId = null, index = index)
        return if (result.clicked) {
            StepExecutionResult(ok = true, message = "Clicked via ${result.method}")
        } else {
            StepExecutionResult(
                ok = false,
                message = "Element matching text was not found or click failed (${result.method})",
                errorCode = BridgeErrorCodes.INTERNAL,
            )
        }
    }

    override suspend fun tap(x: Double, y: Double, durationMs: Long): StepExecutionResult {
        val ok = env.tap(x.toFloat(), y.toFloat(), durationMs)
        return if (ok) {
            StepExecutionResult(ok = true, message = "Tapped ($x, $y)")
        } else {
            StepExecutionResult(
                ok = false,
                message = "Tap gesture failed or was cancelled",
                errorCode = BridgeErrorCodes.INTERNAL,
            )
        }
    }

    override suspend fun swipe(
        startX: Double,
        startY: Double,
        endX: Double,
        endY: Double,
        durationMs: Long,
    ): StepExecutionResult {
        val ok = env.swipe(startX.toFloat(), startY.toFloat(), endX.toFloat(), endY.toFloat(), durationMs)
        return if (ok) {
            StepExecutionResult(ok = true, message = "Swiped ($startX,$startY)->($endX,$endY)")
        } else {
            StepExecutionResult(
                ok = false,
                message = "Swipe gesture failed or was cancelled",
                errorCode = BridgeErrorCodes.INTERNAL,
            )
        }
    }

    override suspend fun inputText(
        text: String,
        resourceId: String?,
        clearFirst: Boolean,
    ): StepExecutionResult {
        val ok = env.inputText(text, resourceId, clearFirst)
        return if (ok) {
            StepExecutionResult(ok = true, message = "Entered text (len=${text.length})")
        } else {
            StepExecutionResult(
                ok = false,
                message = "No editable field found or ACTION_SET_TEXT failed",
                errorCode = BridgeErrorCodes.INTERNAL,
            )
        }
    }

    override suspend fun pressKey(key: String): StepExecutionResult {
        val ok = env.pressKey(key)
        return if (ok) {
            StepExecutionResult(ok = true, message = "Pressed $key")
        } else {
            StepExecutionResult(
                ok = false,
                message = "Global navigation action '$key' failed",
                errorCode = BridgeErrorCodes.INTERNAL,
            )
        }
    }

    companion object {
        const val DEFAULT_WAIT_POLL_INTERVAL_MS = 200L
    }
}

/**
 * Dispatches all 13 device-side JSON-RPC methods matching `gateway/src/mcpServer.ts`.
 *
 * Enforces [LockStateStore] and fail-closed [SafetyPolicyManager] checks before every
 * guarded action and records every RPC attempt to [AuditLogStore] without persisting raw
 * `input_text` content.
 */
class RpcDispatcher(
    private val env: PhoneEnvironment,
    private val lockStore: LockStateStore,
    private val safetyPolicy: SafetyPolicyManager,
    private val auditLog: AuditLogStore,
    private val workflowRunner: WorkflowRunner,
    private val onDeviceStateChanged: (() -> Unit)? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun dispatch(request: RpcRequest): RpcResponse {
        val startMs = clockMs()
        val response = try {
            routeRequest(request)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (err: Exception) {
            RpcResponse.failure(
                id = request.id,
                code = BridgeErrorCodes.INTERNAL,
                message = err.message ?: err::class.simpleName ?: "Internal error",
            )
        }

        val endMs = clockMs()
        val outcome = if (response.ok) {
            "ok"
        } else {
            response.error?.code ?: BridgeErrorCodes.INTERNAL
        }
        auditLog.append(
            AuditEntry(
                timestampMs = endMs,
                method = request.method,
                summary = summarizeRequest(request),
                outcome = outcome,
                durationMs = (endMs - startMs).coerceAtLeast(0L),
            ),
        )
        return response
    }

    private suspend fun routeRequest(request: RpcRequest): RpcResponse =
        when (request.method) {
            METHOD_STATUS -> handleStatus(request)
            METHOD_LIST_APPS -> handleListApps(request)
            METHOD_LAUNCH_APP -> handleLaunchApp(request)
            METHOD_UI_TREE -> handleUiTree(request)
            METHOD_SCREENSHOT -> handleScreenshot(request)
            METHOD_TAP -> handleTap(request)
            METHOD_TAP_ELEMENT -> handleTapElement(request)
            METHOD_SWIPE -> handleSwipe(request)
            METHOD_INPUT_TEXT -> handleInputText(request)
            METHOD_PRESS_KEY -> handlePressKey(request)
            METHOD_START_WORKFLOW -> handleStartWorkflow(request)
            METHOD_WORKFLOW_STATUS -> handleWorkflowStatus(request)
            METHOD_ABORT -> handleAbort(request)
            else -> RpcResponse.failure(
                id = request.id,
                code = BridgeErrorCodes.INVALID_PARAMS,
                message = "Unknown RPC method: ${request.method}",
            )
        }

    private fun handleStatus(request: RpcRequest): RpcResponse {
        val accessibilityEnabled = env.isAccessibilityEnabled()
        val visible = if (accessibilityEnabled) safeVisiblePackages() else emptyList()
        val rawForeground = if (accessibilityEnabled) {
            env.foregroundPackage()?.trim()?.takeIf { it.isNotEmpty() } ?: visible.firstOrNull()
        } else {
            null
        }
        val protectedSet = safetyPolicy.getProtectedPackages()
        val isProtected = visible.any { it.trim() in protectedSet } ||
            (rawForeground != null && rawForeground in protectedSet)
        val (screenWidth, screenHeight) = env.screenSize()

        val payload = DeviceStatusPayload(
            deviceId = env.deviceId,
            model = env.model,
            androidVersion = env.androidVersion,
            foregroundPackage = if (isProtected) null else rawForeground,
            isProtected = isProtected,
            screenWidth = screenWidth.coerceAtLeast(0),
            screenHeight = screenHeight.coerceAtLeast(0),
            accessibilityEnabled = accessibilityEnabled,
            lockedByUser = lockStore.isLocked(),
            lastSeen = Instant.ofEpochMilli(clockMs()).toString(),
        )
        return RpcResponse.success(
            request.id,
            BridgeJson.encodeToJsonElement(DeviceStatusPayload.serializer(), payload),
        )
    }

    private fun handleListApps(request: RpcRequest): RpcResponse {
        if (lockStore.isLocked()) {
            return lockedFailure(request.id)
        }
        val query = request.params.stringParam("query")
        val includeSystem = request.params.booleanParam("includeSystem") ?: false
        val apps = env.listApps(query = query, includeSystem = includeSystem)
        val result = buildJsonObject {
            put(
                "apps",
                buildJsonArray {
                    for (app in apps) {
                        add(BridgeJson.encodeToJsonElement(AppInfoDto.serializer(), app))
                    }
                },
            )
            put("count", apps.size)
        }
        return RpcResponse.success(request.id, result)
    }

    private fun handleLaunchApp(request: RpcRequest): RpcResponse {
        if (lockStore.isLocked()) {
            return lockedFailure(request.id)
        }
        if (!env.isAccessibilityEnabled()) {
            return serviceDisabledFailure(request.id)
        }

        val packageName = request.params.stringParam("packageName")?.trim()?.takeIf { it.isNotEmpty() }
        val appName = request.params.stringParam("appName")?.trim()?.takeIf { it.isNotEmpty() }
        if (packageName == null && appName == null) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "At least one of packageName or appName is required",
            )
        }

        val visiblePackages = safeVisiblePackages()
        if (visiblePackages.isEmpty()) {
            return unknownWindowsFailure(request.id)
        }

        val resolvedPackage = env.resolvePackageName(packageName, appName)
        val verdict = safetyPolicy.evaluateWindows(
            visibleAppPackages = visiblePackages,
            action = GuardedAction.LAUNCH_APP,
            targetPackage = resolvedPackage ?: packageName,
        )
        if (verdict is SafetyVerdict.Blocked) {
            return RpcResponse.failure(request.id, verdict.code, verdict.reason)
        }
        if (resolvedPackage == null) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "No launchable app matched the provided packageName/appName",
            )
        }

        val launched = env.launchApp(resolvedPackage)
        if (!launched) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INTERNAL,
                "Failed to launch package '$resolvedPackage'",
            )
        }

        return RpcResponse.success(
            request.id,
            buildJsonObject {
                put("launched", true)
                put("packageName", resolvedPackage)
            },
        )
    }

    private fun handleUiTree(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.READ_UI)?.let { return it }

        val maxDepth = (request.params.intParam("maxDepth") ?: UiTreeExtractor.DEFAULT_MAX_DEPTH)
            .coerceIn(UiTreeExtractor.MIN_DEPTH, UiTreeExtractor.MAX_DEPTH_LIMIT)
        val maxNodes = (request.params.intParam("maxNodes") ?: UiTreeExtractor.DEFAULT_MAX_NODES)
            .coerceIn(UiTreeExtractor.MIN_NODES, UiTreeExtractor.MAX_NODES_LIMIT)
        val onlyInteractiveOrText = request.params.booleanParam("onlyInteractiveOrText") ?: true

        val nodes = env.getUiTree(maxDepth, maxNodes, onlyInteractiveOrText)
        val (screenWidth, screenHeight) = env.screenSize()
        val result = buildJsonObject {
            put(
                "nodes",
                buildJsonArray {
                    for (node in nodes) {
                        add(BridgeJson.encodeToJsonElement(UiNodeDto.serializer(), node))
                    }
                },
            )
            put("count", nodes.size)
            put("screenWidth", screenWidth.coerceAtLeast(0))
            put("screenHeight", screenHeight.coerceAtLeast(0))
        }
        return RpcResponse.success(request.id, result)
    }

    private suspend fun handleScreenshot(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.SCREENSHOT)?.let { return it }

        val maxWidth = request.params.intParam("maxWidth") ?: ScreenCapturer.DEFAULT_MAX_WIDTH
        val quality = request.params.intParam("quality") ?: ScreenCapturer.DEFAULT_QUALITY
        val captured = try {
            env.captureScreenshot(maxWidth, quality)
        } catch (err: ScreenshotTooLargeException) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INTERNAL,
                err.message ?: "Screenshot exceeded base64 limit",
            )
        }
        // Re-check lock, accessibility, and visible windows after async capture/throttle delay.
        guardWindowAction(request.id, GuardedAction.SCREENSHOT)?.let { return it }
        return RpcResponse.success(
            request.id,
            BridgeJson.encodeToJsonElement(ScreenshotResult.serializer(), captured),
        )
    }

    private suspend fun handleTap(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.TAP)?.let { return it }

        val x = request.params.doubleParam("x")
        val y = request.params.doubleParam("y")
        if (x == null || y == null || !x.isFinite() || !y.isFinite()) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Numeric parameters x and y are required",
            )
        }
        val (screenWidth, screenHeight) = env.screenSize()
        if (!GestureExecutor.isWithinBounds(x.toFloat(), y.toFloat(), screenWidth, screenHeight)) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Tap coordinates ($x, $y) are outside screen bounds ${screenWidth}x${screenHeight}",
            )
        }
        val durationMs = (request.params.longParam("durationMs") ?: GestureExecutor.DEFAULT_TAP_DURATION_MS)
            .coerceIn(GestureExecutor.MIN_TAP_DURATION_MS, GestureExecutor.MAX_TAP_DURATION_MS)

        val tapped = env.tap(x.toFloat(), y.toFloat(), durationMs)
        if (!tapped) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INTERNAL,
                "Tap gesture failed or was cancelled",
            )
        }
        return RpcResponse.success(
            request.id,
            buildJsonObject {
                put("tapped", true)
                put("x", x)
                put("y", y)
                put("durationMs", durationMs)
            },
        )
    }

    private suspend fun handleTapElement(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.TAP)?.let { return it }

        val text = request.params.stringParam("text")?.trim()?.takeIf { it.isNotEmpty() }
        val desc = request.params.stringParam("desc")?.trim()?.takeIf { it.isNotEmpty() }
        val resourceId = request.params.stringParam("resourceId")?.trim()?.takeIf { it.isNotEmpty() }
        if (text == null && desc == null && resourceId == null) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "At least one of text, desc, or resourceId is required",
            )
        }
        val index = request.params.intParam("index") ?: 0
        if (index < 0) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "index must be >= 0",
            )
        }

        val outcome = env.tapElement(text = text, desc = desc, resourceId = resourceId, index = index)
        val result = buildJsonObject {
            put("clicked", outcome.clicked)
            put("method", outcome.method)
            val bounds = outcome.bounds
            if (bounds != null) {
                put(
                    "bounds",
                    buildJsonArray {
                        for (value in bounds) {
                            add(JsonPrimitive(value))
                        }
                    },
                )
            }
        }
        return RpcResponse.success(request.id, result)
    }

    private suspend fun handleSwipe(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.SWIPE)?.let { return it }

        val startX = request.params.doubleParam("startX")
        val startY = request.params.doubleParam("startY")
        val endX = request.params.doubleParam("endX")
        val endY = request.params.doubleParam("endY")
        if (startX == null || startY == null || endX == null || endY == null) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Numeric parameters startX, startY, endX, and endY are required",
            )
        }
        val (screenWidth, screenHeight) = env.screenSize()
        val startValid = GestureExecutor.isWithinBounds(startX.toFloat(), startY.toFloat(), screenWidth, screenHeight)
        val endValid = GestureExecutor.isWithinBounds(endX.toFloat(), endY.toFloat(), screenWidth, screenHeight)
        if (!startValid || !endValid) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Swipe coordinates are outside screen bounds ${screenWidth}x${screenHeight}",
            )
        }
        val durationMs = GestureExecutor.clampSwipeDuration(
            request.params.longParam("durationMs") ?: GestureExecutor.DEFAULT_SWIPE_DURATION_MS,
        )

        val swiped = env.swipe(startX.toFloat(), startY.toFloat(), endX.toFloat(), endY.toFloat(), durationMs)
        if (!swiped) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INTERNAL,
                "Swipe gesture failed or was cancelled",
            )
        }
        return RpcResponse.success(
            request.id,
            buildJsonObject {
                put("swiped", true)
                put("startX", startX)
                put("startY", startY)
                put("endX", endX)
                put("endY", endY)
                put("durationMs", durationMs)
            },
        )
    }

    private fun handleInputText(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.INPUT_TEXT)?.let { return it }

        val text = request.params.stringParam("text")
            ?: return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "String parameter 'text' is required",
            )
        val resourceId = request.params.stringParam("resourceId")?.trim()?.takeIf { it.isNotEmpty() }
        val clearFirst = request.params.booleanParam("clearFirst") ?: false

        val ok = env.inputText(text, resourceId, clearFirst)
        if (!ok) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INTERNAL,
                "No editable field found or ACTION_SET_TEXT failed",
            )
        }
        return RpcResponse.success(
            request.id,
            buildJsonObject {
                put("entered", true)
                put("length", text.length)
            },
        )
    }

    private fun handlePressKey(request: RpcRequest): RpcResponse {
        // Locked users block all 5 global keys (including home/back) before checking anything else.
        if (lockStore.isLocked()) {
            return lockedFailure(request.id)
        }

        val key = request.params.stringParam("key")?.trim()?.lowercase(Locale.US)
        if (key == null || key !in PressKeys.ALL) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Parameter 'key' must be one of ${PressKeys.ALL.sorted().joinToString(", ")}",
            )
        }

        if (!env.isAccessibilityEnabled()) {
            return serviceDisabledFailure(request.id)
        }

        // Only home/back are permitted as exit escapes on protected windows while unlocked.
        if (key != PressKeys.HOME && key != PressKeys.BACK) {
            val visiblePackages = safeVisiblePackages()
            if (visiblePackages.isEmpty()) {
                return unknownWindowsFailure(request.id)
            }
            val verdict = safetyPolicy.evaluateWindows(visiblePackages, GuardedAction.TAP)
            if (verdict is SafetyVerdict.Blocked) {
                return RpcResponse.failure(request.id, verdict.code, verdict.reason)
            }
        }

        val pressed = env.pressKey(key)
        if (!pressed) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INTERNAL,
                "performGlobalAction failed for key '$key'",
            )
        }
        return RpcResponse.success(
            request.id,
            buildJsonObject {
                put("pressed", true)
                put("key", key)
            },
        )
    }

    private suspend fun handleStartWorkflow(request: RpcRequest): RpcResponse {
        guardWindowAction(request.id, GuardedAction.TAP)?.let { return it }

        val stepsElement = request.params["steps"]
            ?: return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Parameter 'steps' is required",
            )
        val steps: List<WorkflowStep> = try {
            BridgeJson.decodeFromJsonElement<List<WorkflowStep>>(stepsElement)
        } catch (err: SerializationException) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Invalid workflow steps: ${err.message}",
            )
        } catch (err: IllegalArgumentException) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Invalid workflow steps: ${err.message}",
            )
        }

        if (steps.size !in WorkflowRunner.MIN_STEPS..WorkflowRunner.MAX_STEPS) {
            return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "steps must contain between ${WorkflowRunner.MIN_STEPS} and ${WorkflowRunner.MAX_STEPS} items",
            )
        }

        val stopOnError = request.params.booleanParam("stopOnError") ?: true
        val waitMs = (request.params.longParam("waitMs") ?: DEFAULT_WORKFLOW_WAIT_MS)
            .coerceIn(0L, WorkflowRunner.MAX_WAIT_MS)

        val workflowId = workflowRunner.startWorkflow(steps, stopOnError)
        val snapshot = workflowRunner.awaitOrSnapshot(workflowId, waitMs)
        return RpcResponse.success(
            request.id,
            BridgeJson.encodeToJsonElement(WorkflowStatusDto.serializer(), snapshot),
        )
    }

    private fun handleWorkflowStatus(request: RpcRequest): RpcResponse {
        val workflowId = request.params.stringParam("workflowId")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "String parameter 'workflowId' is required",
            )
        val status = workflowRunner.getStatus(workflowId)
            ?: return RpcResponse.failure(
                request.id,
                BridgeErrorCodes.INVALID_PARAMS,
                "Unknown workflowId '$workflowId'",
            )
        return RpcResponse.success(
            request.id,
            BridgeJson.encodeToJsonElement(WorkflowStatusDto.serializer(), status),
        )
    }

    private fun handleAbort(request: RpcRequest): RpcResponse {
        lockStore.triggerEmergencyLock()
        workflowRunner.abortActive()
        onDeviceStateChanged?.invoke()
        return RpcResponse.success(
            request.id,
            buildJsonObject {
                put("aborted", true)
                put("lockedByUser", true)
            },
        )
    }

    private fun guardWindowAction(requestId: String, action: GuardedAction): RpcResponse? {
        if (lockStore.isLocked()) {
            return lockedFailure(requestId)
        }
        if (!env.isAccessibilityEnabled()) {
            return serviceDisabledFailure(requestId)
        }
        val visiblePackages = safeVisiblePackages()
        if (visiblePackages.isEmpty()) {
            return unknownWindowsFailure(requestId)
        }
        val verdict = safetyPolicy.evaluateWindows(visiblePackages, action)
        if (verdict is SafetyVerdict.Blocked) {
            return RpcResponse.failure(requestId, verdict.code, verdict.reason)
        }
        return null
    }

    private fun safeVisiblePackages(): List<String> =
        try {
            env.visibleAppPackages()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } catch (ignored: RuntimeException) {
            emptyList()
        }

    private fun lockedFailure(requestId: String): RpcResponse =
        RpcResponse.failure(
            requestId,
            BridgeErrorCodes.LOCKED_BY_USER,
            "Emergency lock is active. Unlock inside MuseBridge to resume control.",
        )

    private fun serviceDisabledFailure(requestId: String): RpcResponse =
        RpcResponse.failure(
            requestId,
            BridgeErrorCodes.SERVICE_DISABLED,
            "MuseBridge AccessibilityService is not enabled.",
        )

    private fun unknownWindowsFailure(requestId: String): RpcResponse =
        RpcResponse.failure(
            requestId,
            BridgeErrorCodes.PROTECTED_PACKAGE,
            "Unable to verify visible windows; failing closed.",
        )

    private fun summarizeRequest(request: RpcRequest): String {
        val params = request.params
        return when (request.method) {
            METHOD_STATUS -> ""
            METHOD_ABORT -> "trigger_lock=true"
            METHOD_LIST_APPS -> {
                val includeSystem = params.booleanParam("includeSystem") ?: false
                val queryLen = params.stringParam("query")?.length ?: 0
                "includeSystem=$includeSystem, queryLen=$queryLen"
            }
            METHOD_LAUNCH_APP -> {
                val pkg = params.stringParam("packageName")?.trim()?.takeIf { it.isNotEmpty() }
                val app = params.stringParam("appName")?.trim()?.takeIf { it.isNotEmpty() }
                if (pkg != null) "pkg=$pkg" else "app=${app ?: "?"}"
            }
            METHOD_UI_TREE -> {
                val depth = params.intParam("maxDepth") ?: UiTreeExtractor.DEFAULT_MAX_DEPTH
                val nodes = params.intParam("maxNodes") ?: UiTreeExtractor.DEFAULT_MAX_NODES
                "maxDepth=$depth, maxNodes=$nodes"
            }
            METHOD_SCREENSHOT -> {
                val width = params.intParam("maxWidth") ?: ScreenCapturer.DEFAULT_MAX_WIDTH
                val quality = params.intParam("quality") ?: ScreenCapturer.DEFAULT_QUALITY
                "maxWidth=$width, quality=$quality"
            }
            METHOD_TAP -> {
                val x = params.doubleParam("x")
                val y = params.doubleParam("y")
                "x=${x ?: "?"}, y=${y ?: "?"}"
            }
            METHOD_TAP_ELEMENT -> {
                val hasText = !params.stringParam("text").isNullOrBlank()
                val hasDesc = !params.stringParam("desc").isNullOrBlank()
                val hasResId = !params.stringParam("resourceId").isNullOrBlank()
                val index = params.intParam("index") ?: 0
                "text=$hasText, desc=$hasDesc, resId=$hasResId, idx=$index"
            }
            METHOD_SWIPE -> {
                val sx = params.doubleParam("startX")
                val sy = params.doubleParam("startY")
                val ex = params.doubleParam("endX")
                val ey = params.doubleParam("endY")
                "(${sx ?: "?"},${sy ?: "?"})->(${ex ?: "?"},${ey ?: "?"})"
            }
            METHOD_INPUT_TEXT -> {
                // Intentionally omit raw text so passwords/sensitive inputs never enter audit history.
                val textLen = params.stringParam("text")?.length ?: 0
                val clearFirst = params.booleanParam("clearFirst") ?: false
                val resId = params.stringParam("resourceId")?.trim()?.takeIf { it.isNotEmpty() }
                if (resId != null) {
                    "len=$textLen, clearFirst=$clearFirst, resId=$resId"
                } else {
                    "len=$textLen, clearFirst=$clearFirst"
                }
            }
            METHOD_PRESS_KEY -> "key=${params.stringParam("key") ?: "?"}"
            METHOD_START_WORKFLOW -> {
                val stepCount = (params["steps"] as? JsonArray)?.size ?: 0
                val stopOnError = params.booleanParam("stopOnError") ?: true
                "steps=$stepCount, stopOnError=$stopOnError"
            }
            METHOD_WORKFLOW_STATUS -> "workflowId=${params.stringParam("workflowId") ?: "?"}"
            else -> ""
        }
    }

    private fun JsonObject.stringParam(key: String): String? {
        val element: JsonElement = this[key] ?: return null
        val primitive = element as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun JsonObject.booleanParam(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) null else primitive.booleanOrNull
    }

    private fun JsonObject.intParam(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) null else primitive.intOrNull
    }

    private fun JsonObject.longParam(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return if (primitive.isString) null else primitive.longOrNull
    }

    private fun JsonObject.doubleParam(key: String): Double? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val value = primitive.doubleOrNull ?: return null
        return if (value.isFinite()) value else null
    }

    companion object {
        const val METHOD_STATUS = "status"
        const val METHOD_LIST_APPS = "list_apps"
        const val METHOD_LAUNCH_APP = "launch_app"
        const val METHOD_UI_TREE = "ui_tree"
        const val METHOD_SCREENSHOT = "screenshot"
        const val METHOD_TAP = "tap"
        const val METHOD_TAP_ELEMENT = "tap_element"
        const val METHOD_SWIPE = "swipe"
        const val METHOD_INPUT_TEXT = "input_text"
        const val METHOD_PRESS_KEY = "press_key"
        const val METHOD_START_WORKFLOW = "start_workflow"
        const val METHOD_WORKFLOW_STATUS = "workflow_status"
        const val METHOD_ABORT = "abort"

        private const val DEFAULT_WORKFLOW_WAIT_MS = 10_000L
    }
}

/**
 * Production [PhoneEnvironment] backed by Android `PackageManager` and
 * [MuseAccessibilityService.currentInstance].
 */
class AndroidPhoneEnvironment(
    context: Context,
    deviceId: String,
    private val lockStore: LockStateStore? = null,
    private val safetyPolicy: SafetyPolicyManager? = null,
    private val deviceIdProvider: (() -> String)? = null,
) : PhoneEnvironment {
    private val appContext: Context = context.applicationContext
    private val packageManager: PackageManager = appContext.packageManager
    private val staticDeviceId: String = deviceId

    override val deviceId: String
        get() = deviceIdProvider?.invoke() ?: staticDeviceId

    override val model: String
        get() = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"

    override val androidVersion: String
        get() = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: Build.VERSION.SDK_INT.toString()

    override fun isAccessibilityEnabled(): Boolean =
        MuseAccessibilityService.currentInstance.value != null

    override fun visibleAppPackages(): List<String> =
        MuseAccessibilityService.currentInstance.value?.visibleAppPackages() ?: emptyList()

    override fun foregroundPackage(): String? =
        MuseAccessibilityService.currentInstance.value?.foregroundPackage?.value

    override fun screenSize(): Pair<Int, Int> =
        MuseAccessibilityService.currentInstance.value?.screenSize() ?: (0 to 0)

    @Suppress("DEPRECATION")
    override fun listApps(query: String?, includeSystem: Boolean): List<AppInfoDto> {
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
            return emptyList()
        }

        val normalizedQuery = query?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val byPackage = LinkedHashMap<String, AppInfoDto>()
        for (info in resolved) {
            val activityInfo = info.activityInfo ?: continue
            val pkg = activityInfo.packageName?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (byPackage.containsKey(pkg)) {
                continue
            }
            val isSystem = ((activityInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSystem) {
                continue
            }
            val label = try {
                info.loadLabel(packageManager)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: pkg
            } catch (ignored: RuntimeException) {
                pkg
            }
            if (normalizedQuery != null) {
                val matches = pkg.lowercase(Locale.ROOT).contains(normalizedQuery) ||
                    label.lowercase(Locale.ROOT).contains(normalizedQuery)
                if (!matches) {
                    continue
                }
            }
            byPackage[pkg] = AppInfoDto(packageName = pkg, label = label, isSystem = isSystem)
        }
        return byPackage.values.sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    override fun resolvePackageName(packageName: String?, appName: String?): String? {
        val explicitPkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitPkg != null) {
            return explicitPkg
        }
        val targetName = appName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: return null
        val allApps = listApps(query = null, includeSystem = true)
        return allApps.firstOrNull { it.label.lowercase(Locale.ROOT) == targetName }?.packageName
            ?: allApps.firstOrNull { it.label.lowercase(Locale.ROOT).contains(targetName) }?.packageName
    }

    override fun launchApp(packageName: String): Boolean {
        val intent = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (ignored: RuntimeException) {
            null
        } ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            appContext.startActivity(intent)
            true
        } catch (ignored: RuntimeException) {
            false
        }
    }

    @Suppress("DEPRECATION")
    override fun getUiTree(
        maxDepth: Int,
        maxNodes: Int,
        onlyInteractiveOrText: Boolean,
    ): List<UiNodeDto> {
        val service = MuseAccessibilityService.currentInstance.value ?: return emptyList()
        val root = try {
            service.rootInActiveWindow
        } catch (ignored: RuntimeException) {
            null
        } ?: return emptyList()
        return try {
            val raw = UiTreeExtractor.fromAccessibilityNodeInfo(root, maxDepth)
            UiTreeExtractor.extract(raw, maxDepth, maxNodes, onlyInteractiveOrText)
        } finally {
            try {
                root.recycle()
            } catch (ignored: RuntimeException) {
                // Node already recycled or detached during window transition.
            }
        }
    }

    override suspend fun captureScreenshot(maxWidth: Int, quality: Int): ScreenshotResult {
        val service = MuseAccessibilityService.currentInstance.value
            ?: throw IllegalStateException("AccessibilityService is not enabled")
        return service.screenCapturer.captureJpegBase64(maxWidth, quality)
    }

    override suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean {
        val service = MuseAccessibilityService.currentInstance.value ?: return false
        val (width, height) = service.screenSize()
        return GestureExecutor.tap(
            service = service,
            x = x,
            y = y,
            durationMs = durationMs,
            screenWidth = width,
            screenHeight = height,
        )
    }

    @Suppress("DEPRECATION")
    override suspend fun tapElement(
        text: String?,
        desc: String?,
        resourceId: String?,
        index: Int,
    ): TapElementResult {
        val service = MuseAccessibilityService.currentInstance.value
            ?: return TapElementResult(clicked = false, method = "service_disabled", bounds = null)
        val root = try {
            service.rootInActiveWindow
        } catch (ignored: RuntimeException) {
            null
        } ?: return TapElementResult(clicked = false, method = "not_found", bounds = null)
        return try {
            GestureExecutor.tapElement(service, root, text, desc, resourceId, index)
        } finally {
            try {
                root.recycle()
            } catch (ignored: RuntimeException) {
                // Node already recycled or detached during window transition.
            }
        }
    }

    override suspend fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
    ): Boolean {
        val service = MuseAccessibilityService.currentInstance.value ?: return false
        val (width, height) = service.screenSize()
        return GestureExecutor.swipe(
            service = service,
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = durationMs,
            screenWidth = width,
            screenHeight = height,
        )
    }

    @Suppress("DEPRECATION")
    override fun inputText(text: String, resourceId: String?, clearFirst: Boolean): Boolean {
        val service = MuseAccessibilityService.currentInstance.value ?: return false
        val root = try {
            service.rootInActiveWindow
        } catch (ignored: RuntimeException) {
            null
        } ?: return false
        return try {
            GestureExecutor.inputText(root, text, resourceId, clearFirst)
        } finally {
            try {
                root.recycle()
            } catch (ignored: RuntimeException) {
                // Node already recycled or detached during window transition.
            }
        }
    }

    override fun pressKey(key: String): Boolean =
        MuseAccessibilityService.currentInstance.value?.performGlobalNavigation(key) ?: false

    override suspend fun waitForText(text: String, timeoutMs: Long): Boolean {
        val needle = text.trim()
        if (needle.isEmpty()) {
            return false
        }
        val deadlineMs = System.nanoTime() / 1_000_000L + timeoutMs.coerceAtLeast(0L)
        while (true) {
            if (lockStore != null && (lockStore.isLocked() || lockStore.isAborted.get())) {
                return false
            }
            val visible = visibleAppPackages().map { it.trim() }.filter { it.isNotEmpty() }
            if (visible.isEmpty()) {
                return false
            }
            if (safetyPolicy != null && safetyPolicy.evaluateWindows(visible, GuardedAction.READ_UI) is SafetyVerdict.Blocked) {
                return false
            }
            val nodes = getUiTree(
                maxDepth = UiTreeExtractor.DEFAULT_MAX_DEPTH,
                maxNodes = UiTreeExtractor.DEFAULT_MAX_NODES,
                onlyInteractiveOrText = true,
            )
            val found = nodes.any { node ->
                node.text?.contains(needle, ignoreCase = true) == true ||
                    node.desc?.contains(needle, ignoreCase = true) == true
            }
            if (found) {
                return true
            }
            val remainingMs = deadlineMs - (System.nanoTime() / 1_000_000L)
            if (remainingMs <= 0L) {
                return false
            }
            delay(minOf(WAIT_POLL_INTERVAL_MS, remainingMs))
        }
    }

    companion object {
        private const val WAIT_POLL_INTERVAL_MS = 200L
    }
}
