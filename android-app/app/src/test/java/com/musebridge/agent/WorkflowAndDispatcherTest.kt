package com.musebridge.agent

import com.musebridge.agent.accessibility.ScreenshotResult
import com.musebridge.agent.accessibility.TapElementResult
import com.musebridge.agent.network.AppInfoDto
import com.musebridge.agent.network.EnvironmentWorkflowStepExecutor
import com.musebridge.agent.network.GatewayWebSocketClient
import com.musebridge.agent.network.PhoneEnvironment
import com.musebridge.agent.network.RpcDispatcher
import com.musebridge.agent.network.StepExecutionResult
import com.musebridge.agent.network.WorkflowRunner
import com.musebridge.agent.network.WorkflowStepExecutor
import com.musebridge.agent.service.FloatingStopOverlay
import com.musebridge.agent.protocol.BridgeErrorCodes
import com.musebridge.agent.protocol.BridgeJson
import com.musebridge.agent.protocol.DeviceStatusPayload
import com.musebridge.agent.protocol.PressKeys
import com.musebridge.agent.protocol.RpcRequest
import com.musebridge.agent.protocol.UiNodeDto
import com.musebridge.agent.protocol.WorkflowStatusDto
import com.musebridge.agent.protocol.WorkflowStep
import com.musebridge.agent.safety.AuditLogStore
import com.musebridge.agent.safety.KeyValueStore
import com.musebridge.agent.safety.LockStateStore
import com.musebridge.agent.safety.SafetyPolicyManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkflowAndDispatcherTest {

    private class InMemoryKeyValueStore : KeyValueStore {
        private val booleans = mutableMapOf<String, Boolean>()
        private val strings = mutableMapOf<String, String>()
        private val stringSets = mutableMapOf<String, Set<String>>()

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            booleans[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }

        override fun getString(key: String, defaultValue: String?): String? =
            strings[key] ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) strings.remove(key) else strings[key] = value
        }

        override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
            stringSets[key]?.toSet() ?: defaultValue?.toSet()

        override fun putStringSet(key: String, value: Set<String>) {
            stringSets[key] = value.toSet()
        }

        override fun remove(key: String) {
            booleans.remove(key)
            strings.remove(key)
            stringSets.remove(key)
        }
    }

    private class FakeStepExecutor(
        var visiblePackages: List<String> = listOf("com.example.music"),
        var size: Pair<Int, Int> = 1080 to 2400,
    ) : WorkflowStepExecutor {
        val executedActions = mutableListOf<String>()
        var onStep: suspend (String) -> StepExecutionResult = { StepExecutionResult(ok = true, message = "ok") }

        override fun visibleAppPackages(): List<String> = visiblePackages

        override fun screenSize(): Pair<Int, Int> = size

        override suspend fun launchApp(packageName: String?, appName: String?): StepExecutionResult {
            executedActions.add("launch_app:${packageName ?: appName}")
            return onStep("launch_app")
        }

        override suspend fun waitForText(text: String, timeoutMs: Long): StepExecutionResult {
            executedActions.add("wait_for_text:$text")
            return onStep("wait_for_text")
        }

        override suspend fun tapText(text: String, index: Int): StepExecutionResult {
            executedActions.add("tap_text:$text#$index")
            return onStep("tap_text")
        }

        override suspend fun tap(x: Double, y: Double, durationMs: Long): StepExecutionResult {
            executedActions.add("tap:$x,$y")
            return onStep("tap")
        }

        override suspend fun swipe(
            startX: Double,
            startY: Double,
            endX: Double,
            endY: Double,
            durationMs: Long,
        ): StepExecutionResult {
            executedActions.add("swipe:$startX,$startY->$endX,$endY")
            return onStep("swipe")
        }

        override suspend fun inputText(
            text: String,
            resourceId: String?,
            clearFirst: Boolean,
        ): StepExecutionResult {
            executedActions.add("input_text:${text.length}")
            return onStep("input_text")
        }

        override suspend fun pressKey(key: String): StepExecutionResult {
            executedActions.add("press_key:$key")
            return onStep("press_key")
        }

        override suspend fun sleep(durationMs: Long) {
            executedActions.add("sleep:$durationMs")
            super.sleep(durationMs)
        }
    }

    private class FakePhoneEnvironment(
        override val deviceId: String = "android-test-01",
        override val model: String = "Pixel 9 Test",
        override val androidVersion: String = "15",
        var accessibilityEnabled: Boolean = true,
        var visiblePackages: List<String> = listOf("com.example.music"),
        var currentForeground: String? = "com.example.music",
        var size: Pair<Int, Int> = 1080 to 2400,
    ) : PhoneEnvironment {
        val calledMethods = mutableListOf<String>()
        var onCaptureScreenshot: (suspend () -> Unit)? = null
        var onGetUiTree: (() -> List<UiNodeDto>)? = null

        override fun isAccessibilityEnabled(): Boolean = accessibilityEnabled
        override fun visibleAppPackages(): List<String> = visiblePackages
        override fun foregroundPackage(): String? = currentForeground
        override fun screenSize(): Pair<Int, Int> = size

        override fun listApps(query: String?, includeSystem: Boolean): List<AppInfoDto> {
            calledMethods.add("listApps")
            return listOf(
                AppInfoDto(packageName = "com.example.music", label = "Music", isSystem = false),
            )
        }

        override fun resolvePackageName(packageName: String?, appName: String?): String? {
            return packageName?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (appName.equals("Music", ignoreCase = true)) "com.example.music" else null
        }

        override fun launchApp(packageName: String): Boolean {
            calledMethods.add("launchApp:$packageName")
            return true
        }

        override fun getUiTree(
            maxDepth: Int,
            maxNodes: Int,
            onlyInteractiveOrText: Boolean,
        ): List<UiNodeDto> {
            calledMethods.add("getUiTree")
            return onGetUiTree?.invoke() ?: listOf(
                UiNodeDto(
                    nodeId = "n0",
                    text = "Play",
                    bounds = listOf(10, 20, 110, 120),
                    center = listOf(60, 70),
                    clickable = true,
                ),
            )
        }

        override suspend fun captureScreenshot(maxWidth: Int, quality: Int): ScreenshotResult {
            calledMethods.add("captureScreenshot")
            onCaptureScreenshot?.invoke()
            return ScreenshotResult(
                mimeType = "image/jpeg",
                data = "AAAA",
                screenWidth = size.first,
                screenHeight = size.second,
                imageWidth = maxWidth,
                imageHeight = 1600,
                scaleX = size.first.toDouble() / maxWidth.toDouble(),
                scaleY = size.second.toDouble() / 1600.0,
            )
        }

        override suspend fun tap(x: Float, y: Float, durationMs: Long): Boolean {
            calledMethods.add("tap:$x,$y")
            return true
        }

        override suspend fun tapElement(
            text: String?,
            desc: String?,
            resourceId: String?,
            index: Int,
        ): TapElementResult {
            calledMethods.add("tapElement")
            return TapElementResult(clicked = true, method = "action_click", bounds = listOf(0, 0, 100, 100))
        }

        override suspend fun swipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long,
        ): Boolean {
            calledMethods.add("swipe")
            return true
        }

        override fun inputText(text: String, resourceId: String?, clearFirst: Boolean): Boolean {
            calledMethods.add("inputText")
            return true
        }

        override fun pressKey(key: String): Boolean {
            calledMethods.add("pressKey:$key")
            return true
        }

        override suspend fun waitForText(text: String, timeoutMs: Long): Boolean {
            calledMethods.add("waitForText:$text")
            return true
        }
    }

    private fun createFixture(
        scope: kotlinx.coroutines.CoroutineScope,
        env: FakePhoneEnvironment = FakePhoneEnvironment(),
        stepExecutor: FakeStepExecutor = FakeStepExecutor(),
    ): Triple<LockStateStore, AuditLogStore, Pair<WorkflowRunner, RpcDispatcher>> {
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)
        val audit = AuditLogStore(store)
        var now = 1_000L
        val runner = WorkflowRunner(
            lockStore = lockStore,
            safetyPolicy = policy,
            executor = stepExecutor,
            scope = scope,
            clockMs = { now++ },
        )
        val dispatcher = RpcDispatcher(
            env = env,
            lockStore = lockStore,
            safetyPolicy = policy,
            auditLog = audit,
            workflowRunner = runner,
            clockMs = { now++ },
        )
        return Triple(lockStore, audit, runner to dispatcher)
    }

    @Test
    fun workflowRunnerRejectsZeroAndOverTwentySteps() = runTest {
        val (_, _, pair) = createFixture(backgroundScope)
        val runner = pair.first

        try {
            runner.startWorkflow(emptyList())
            fail("Expected IllegalArgumentException for 0 steps")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("between 1 and 20"))
        }

        val tooMany = List(21) { WorkflowStep.Tap(x = 10.0, y = 20.0) }
        try {
            runner.startWorkflow(tooMany)
            fail("Expected IllegalArgumentException for 21 steps")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("between 1 and 20"))
        }
    }

    @Test
    fun workflowRunnerReturnsRunningSnapshotOnWaitExpiryThenCompleted() = runTest {
        val stepExecutor = FakeStepExecutor()
        val releaseFirst = CompletableDeferred<Unit>()
        stepExecutor.onStep = { action ->
            if (action == "tap") {
                releaseFirst.await()
            }
            StepExecutionResult(ok = true, message = "done")
        }

        val (_, _, pair) = createFixture(backgroundScope, stepExecutor = stepExecutor)
        val runner = pair.first

        val workflowId = runner.startWorkflow(
            steps = listOf(
                WorkflowStep.Tap(x = 100.0, y = 200.0),
                WorkflowStep.PressKey(key = PressKeys.HOME),
            ),
            stopOnError = true,
        )

        val runningSnapshot = runner.awaitOrSnapshot(workflowId, waitMs = 200L)
        assertEquals(WorkflowRunner.STATUS_RUNNING, runningSnapshot.status)
        assertEquals(0, runningSnapshot.completedSteps)
        assertEquals(2, runningSnapshot.totalSteps)

        releaseFirst.complete(Unit)
        advanceUntilIdle()

        val completed = runner.awaitOrSnapshot(workflowId, waitMs = 5_000L)
        assertEquals(WorkflowRunner.STATUS_COMPLETED, completed.status)
        assertEquals(2, completed.completedSteps)
        assertEquals(2, completed.totalSteps)
        assertEquals(listOf("tap:100.0,200.0", "press_key:home"), stepExecutor.executedActions)
    }

    @Test
    fun emergencyLockMidWorkflowAbortsBeforeNextStep() = runTest {
        val stepExecutor = FakeStepExecutor()
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)
        stepExecutor.onStep = { action ->
            if (action == "tap") {
                lockStore.triggerEmergencyLock()
            }
            StepExecutionResult(ok = true, message = "ok")
        }

        val runner = WorkflowRunner(
            lockStore = lockStore,
            safetyPolicy = policy,
            executor = stepExecutor,
            scope = backgroundScope,
        )

        val workflowId = runner.startWorkflow(
            steps = listOf(
                WorkflowStep.Tap(x = 50.0, y = 60.0),
                WorkflowStep.PressKey(key = PressKeys.HOME),
                WorkflowStep.Tap(x = 70.0, y = 80.0),
            ),
            stopOnError = true,
        )
        advanceUntilIdle()

        val status = runner.getStatus(workflowId)
        assertNotNull(status)
        assertEquals(WorkflowRunner.STATUS_LOCKED, status!!.status)
        assertEquals(BridgeErrorCodes.LOCKED_BY_USER, status.errorCode)
        assertEquals(1, status.completedSteps)
        assertEquals(listOf("tap:50.0,60.0"), stepExecutor.executedActions)
    }

    @Test
    fun abortActiveWithoutLockMarksWorkflowAborted() = runTest {
        val releaseFirst = CompletableDeferred<Unit>()
        val stepExecutor = FakeStepExecutor()
        stepExecutor.onStep = {
            releaseFirst.await()
            StepExecutionResult(ok = true)
        }
        val (_, _, pair) = createFixture(backgroundScope, stepExecutor = stepExecutor)
        val runner = pair.first

        val workflowId = runner.startWorkflow(
            steps = listOf(WorkflowStep.Tap(x = 10.0, y = 20.0)),
        )
        runner.abortActive()
        advanceUntilIdle()

        val status = runner.getStatus(workflowId)
        assertNotNull(status)
        assertEquals(WorkflowRunner.STATUS_ABORTED, status!!.status)
        assertEquals(BridgeErrorCodes.ABORTED_BY_USER, status.errorCode)
    }

    @Test
    fun workflowRunnerFailsClosedWhenVisibleWindowsEmptyOrProtected() = runTest {
        val emptyExecutor = FakeStepExecutor(visiblePackages = emptyList())
        val (_, _, emptyPair) = createFixture(backgroundScope, stepExecutor = emptyExecutor)
        val emptyWf = emptyPair.first.startWorkflow(listOf(WorkflowStep.Tap(x = 10.0, y = 20.0)))
        advanceUntilIdle()
        val emptyStatus = emptyPair.first.getStatus(emptyWf)!!
        assertEquals(WorkflowRunner.STATUS_FAILED, emptyStatus.status)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, emptyStatus.errorCode)
        assertTrue(emptyExecutor.executedActions.isEmpty())

        val protectedExecutor = FakeStepExecutor(visiblePackages = listOf("com.example.music", "com.eg.android.AlipayGphone"))
        val (_, _, protectedPair) = createFixture(backgroundScope, stepExecutor = protectedExecutor)
        val protectedWf = protectedPair.first.startWorkflow(listOf(WorkflowStep.Tap(x = 10.0, y = 20.0)))
        advanceUntilIdle()
        val protectedStatus = protectedPair.first.getStatus(protectedWf)!!
        assertEquals(WorkflowRunner.STATUS_FAILED, protectedStatus.status)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, protectedStatus.errorCode)
        assertTrue(protectedExecutor.executedActions.isEmpty())
    }

    @Test
    fun rpcDispatcherBlocksAllActionsWhileLockedButAllowsStatusWorkflowStatusAndAbort() = runTest {
        val env = FakePhoneEnvironment(
            visiblePackages = listOf("com.eg.android.AlipayGphone"),
            currentForeground = "com.eg.android.AlipayGphone",
        )
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)
        val audit = AuditLogStore(store)
        var stateChangedCalls = 0
        val stepExecutor = FakeStepExecutor(visiblePackages = listOf("com.example.music"))
        val runner = WorkflowRunner(lockStore, policy, stepExecutor, backgroundScope)
        val dispatcher = RpcDispatcher(
            env = env,
            lockStore = lockStore,
            safetyPolicy = policy,
            auditLog = audit,
            workflowRunner = runner,
            onDeviceStateChanged = { stateChangedCalls++ },
        )

        val wfId = runner.startWorkflow(listOf(WorkflowStep.Tap(x = 10.0, y = 20.0)))
        advanceUntilIdle()

        lockStore.triggerEmergencyLock()

        val blockedRequests = mutableListOf(
            RpcRequest("r-tap", "tap", buildJsonObject { put("x", 10); put("y", 20) }),
            RpcRequest("r-shot", "screenshot", JsonObject(emptyMap())),
            RpcRequest("r-tree", "ui_tree", JsonObject(emptyMap())),
            RpcRequest("r-swipe", "swipe", buildJsonObject {
                put("startX", 10); put("startY", 20); put("endX", 100); put("endY", 200)
            }),
            RpcRequest("r-input", "input_text", buildJsonObject { put("text", "secret-pass") }),
            RpcRequest("r-launch", "launch_app", buildJsonObject { put("packageName", "com.example.music") }),
            RpcRequest("r-apps", "list_apps", JsonObject(emptyMap())),
            RpcRequest("r-start-wf", "start_workflow", buildJsonObject {
                put(
                    "steps",
                    BridgeJson.encodeToJsonElement<List<WorkflowStep>>(
                        listOf(WorkflowStep.Tap(x = 10.0, y = 20.0)),
                    ),
                )
            }),
        )
        for (key in PressKeys.ALL) {
            blockedRequests.add(RpcRequest("r-key-$key", "press_key", buildJsonObject { put("key", key) }))
        }

        for (req in blockedRequests) {
            val res = dispatcher.dispatch(req)
            assertFalse("Expected ${req.method} (${req.id}) to fail while locked", res.ok)
            assertEquals(BridgeErrorCodes.LOCKED_BY_USER, res.error?.code)
        }
        assertTrue(env.calledMethods.isEmpty())

        val statusRes = dispatcher.dispatch(RpcRequest("r-status", "status"))
        assertTrue(statusRes.ok)
        val status = BridgeJson.decodeFromJsonElement<DeviceStatusPayload>(statusRes.result!!)
        assertTrue(status.lockedByUser)
        assertTrue(status.isProtected)
        assertNull(status.foregroundPackage)

        val wfStatusRes = dispatcher.dispatch(
            RpcRequest("r-wf-status", "workflow_status", buildJsonObject { put("workflowId", wfId) }),
        )
        assertTrue(wfStatusRes.ok)
        val wfStatus = BridgeJson.decodeFromJsonElement<WorkflowStatusDto>(wfStatusRes.result!!)
        assertEquals(wfId, wfStatus.workflowId)

        val abortRes = dispatcher.dispatch(RpcRequest("r-abort", "abort"))
        assertTrue(abortRes.ok)
        val abortObj = abortRes.result!!.jsonObject
        assertTrue(abortObj["aborted"]!!.jsonPrimitive.boolean)
        assertTrue(abortObj["lockedByUser"]!!.jsonPrimitive.boolean)
        assertEquals(1, stateChangedCalls)

        val entries = audit.list()
        assertEquals(blockedRequests.size + 3, entries.size)
        val inputEntry = entries.first { it.method == "input_text" }
        assertFalse(inputEntry.summary.contains("secret-pass"))
        assertEquals(BridgeErrorCodes.LOCKED_BY_USER, inputEntry.outcome)
    }

    @Test
    fun rpcDispatcherFailsClosedOnEmptyOrProtectedWindowsWhileAllowingHomeAndBack() = runTest {
        val env = FakePhoneEnvironment(visiblePackages = emptyList())
        val (_, _, pair) = createFixture(backgroundScope, env = env)
        val dispatcher = pair.second

        for (windows in listOf(emptyList(), listOf("com.example.music", "com.tencent.mm"))) {
            env.visiblePackages = windows
            env.calledMethods.clear()

            for (req in listOf(
                RpcRequest("t1", "tap", buildJsonObject { put("x", 10); put("y", 20) }),
                RpcRequest("t2", "screenshot"),
                RpcRequest("t3", "ui_tree"),
                RpcRequest("t4", "press_key", buildJsonObject { put("key", PressKeys.NOTIFICATIONS) }),
                RpcRequest("t5", "press_key", buildJsonObject { put("key", PressKeys.RECENTS) }),
                RpcRequest("t6", "press_key", buildJsonObject { put("key", PressKeys.QUICK_SETTINGS) }),
            )) {
                val res = dispatcher.dispatch(req)
                assertFalse("Expected ${req.method} blocked for windows=$windows", res.ok)
                assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, res.error?.code)
            }
            assertTrue(env.calledMethods.isEmpty())

            val homeRes = dispatcher.dispatch(
                RpcRequest("h", "press_key", buildJsonObject { put("key", PressKeys.HOME) }),
            )
            assertTrue(homeRes.ok)
            val backRes = dispatcher.dispatch(
                RpcRequest("b", "press_key", buildJsonObject { put("key", PressKeys.BACK) }),
            )
            assertTrue(backRes.ok)
            assertEquals(listOf("pressKey:home", "pressKey:back"), env.calledMethods)
        }
    }

    @Test
    fun rpcDispatcherValidatesParamsAndMasksInputTextInAuditLog() = runTest {
        val env = FakePhoneEnvironment()
        val (_, audit, pair) = createFixture(backgroundScope, env = env)
        val dispatcher = pair.second

        val badTapElement = dispatcher.dispatch(RpcRequest("e1", "tap_element"))
        assertEquals(BridgeErrorCodes.INVALID_PARAMS, badTapElement.error?.code)

        val outOfBoundsTap = dispatcher.dispatch(
            RpcRequest("e2", "tap", buildJsonObject { put("x", 1080); put("y", 100) }),
        )
        assertEquals(BridgeErrorCodes.INVALID_PARAMS, outOfBoundsTap.error?.code)

        val unknownWf = dispatcher.dispatch(
            RpcRequest("e3", "workflow_status", buildJsonObject { put("workflowId", "missing") }),
        )
        assertEquals(BridgeErrorCodes.INVALID_PARAMS, unknownWf.error?.code)

        val emptyWf = dispatcher.dispatch(
            RpcRequest("e4", "start_workflow", buildJsonObject {
                put("steps", BridgeJson.encodeToJsonElement<List<WorkflowStep>>(emptyList()))
            }),
        )
        assertEquals(BridgeErrorCodes.INVALID_PARAMS, emptyWf.error?.code)

        val oversizedWf = dispatcher.dispatch(
            RpcRequest("e5", "start_workflow", buildJsonObject {
                put(
                    "steps",
                    BridgeJson.encodeToJsonElement<List<WorkflowStep>>(
                        List(21) { WorkflowStep.Tap(x = 1.0, y = 1.0) },
                    ),
                )
            }),
        )
        assertEquals(BridgeErrorCodes.INVALID_PARAMS, oversizedWf.error?.code)

        val secretValue = "MySuperSecretPassword123!"
        val inputRes = dispatcher.dispatch(
            RpcRequest("i1", "input_text", buildJsonObject { put("text", secretValue) }),
        )
        assertTrue(inputRes.ok)

        val wfInputRes = dispatcher.dispatch(
            RpcRequest("w1", "start_workflow", buildJsonObject {
                put(
                    "steps",
                    BridgeJson.encodeToJsonElement<List<WorkflowStep>>(
                        listOf(WorkflowStep.InputText(text = secretValue)),
                    ),
                )
            }),
        )
        assertTrue(wfInputRes.ok)

        val serializedAudit = BridgeJson.encodeToString(audit.list())
        assertFalse(serializedAudit.contains(secretValue))
        assertTrue(audit.list().any { it.method == "input_text" && it.summary.contains("len=${secretValue.length}") })
    }

    @Test
    fun screenshotRejectsWhenLockedOrProtectedOrEmptyWindowAppearsDuringCapture() = runTest {
        val env = FakePhoneEnvironment()
        val (lockStore, audit, pair) = createFixture(backgroundScope, env = env)
        val dispatcher = pair.second

        env.onCaptureScreenshot = {
            lockStore.triggerEmergencyLock()
        }
        val lockedRes = dispatcher.dispatch(RpcRequest("s-lock", "screenshot"))
        assertFalse(lockedRes.ok)
        assertNull(lockedRes.result)
        assertEquals(BridgeErrorCodes.LOCKED_BY_USER, lockedRes.error?.code)

        lockStore.unlockByUser()
        env.visiblePackages = listOf("com.example.music")
        env.onCaptureScreenshot = {
            env.visiblePackages = listOf("com.example.music", "com.eg.android.AlipayGphone")
        }
        val protectedRes = dispatcher.dispatch(RpcRequest("s-prot", "screenshot"))
        assertFalse(protectedRes.ok)
        assertNull(protectedRes.result)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, protectedRes.error?.code)

        env.visiblePackages = listOf("com.example.music")
        env.onCaptureScreenshot = {
            env.visiblePackages = emptyList()
        }
        val emptyRes = dispatcher.dispatch(RpcRequest("s-empty", "screenshot"))
        assertFalse(emptyRes.ok)
        assertNull(emptyRes.result)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, emptyRes.error?.code)

        val outcomes = audit.list().map { it.outcome }
        assertEquals(
            listOf(
                BridgeErrorCodes.LOCKED_BY_USER,
                BridgeErrorCodes.PROTECTED_PACKAGE,
                BridgeErrorCodes.PROTECTED_PACKAGE,
            ),
            outcomes,
        )
    }

    @Test
    fun waitForTextStopsImmediatelyWhenProtectedAppAppearsOrLockEngagesMidPoll() = runTest {
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)

        // Case 1: protected app appears before second poll
        val protectedEnv = FakePhoneEnvironment(visiblePackages = listOf("com.example.music"))
        var protectedPollCount = 0
        protectedEnv.onGetUiTree = {
            protectedPollCount++
            protectedEnv.visiblePackages = listOf("com.tencent.mm")
            emptyList()
        }
        val protectedExec = EnvironmentWorkflowStepExecutor(
            env = protectedEnv,
            lockStore = lockStore,
            safetyPolicy = policy,
            clockMs = { testScheduler.currentTime },
            delayFn = { delay(it) },
            pollIntervalMs = 200L,
        )
        val protectedRunner = WorkflowRunner(lockStore, policy, protectedExec, backgroundScope)
        val wfProt = protectedRunner.startWorkflow(
            steps = listOf(
                WorkflowStep.WaitForText(text = "Target", timeoutMs = 5_000L),
                WorkflowStep.Tap(x = 10.0, y = 20.0),
            ),
            stopOnError = false,
        )
        advanceUntilIdle()
        val protStatus = protectedRunner.getStatus(wfProt)!!
        assertEquals(WorkflowRunner.STATUS_FAILED, protStatus.status)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, protStatus.errorCode)
        assertEquals(1, protectedPollCount)
        assertEquals(listOf("getUiTree"), protectedEnv.calledMethods)

        // Case 2: emergency lock engages before second poll
        val lockedEnv = FakePhoneEnvironment(visiblePackages = listOf("com.example.music"))
        var lockedPollCount = 0
        lockedEnv.onGetUiTree = {
            lockedPollCount++
            lockStore.triggerEmergencyLock()
            emptyList()
        }
        val lockedExec = EnvironmentWorkflowStepExecutor(
            env = lockedEnv,
            lockStore = lockStore,
            safetyPolicy = policy,
            clockMs = { testScheduler.currentTime },
            delayFn = { delay(it) },
            pollIntervalMs = 200L,
        )
        val lockedRunner = WorkflowRunner(lockStore, policy, lockedExec, backgroundScope)
        val wfLock = lockedRunner.startWorkflow(
            steps = listOf(
                WorkflowStep.WaitForText(text = "Target", timeoutMs = 5_000L),
                WorkflowStep.Tap(x = 10.0, y = 20.0),
            ),
            stopOnError = false,
        )
        advanceUntilIdle()
        val lockStatus = lockedRunner.getStatus(wfLock)!!
        assertEquals(WorkflowRunner.STATUS_LOCKED, lockStatus.status)
        assertEquals(BridgeErrorCodes.LOCKED_BY_USER, lockStatus.errorCode)
        assertEquals(1, lockedPollCount)
        assertEquals(listOf("getUiTree"), lockedEnv.calledMethods)
    }

    @Test
    fun websocketBackoffFollowsExponentialScheduleCappedAt30Seconds() {
        assertEquals("MuseBridgeStopPill", FloatingStopOverlay.WINDOW_TITLE)
        assertEquals(1_000L, GatewayWebSocketClient.computeBackoffMs(0))
        assertEquals(2_000L, GatewayWebSocketClient.computeBackoffMs(1))
        assertEquals(4_000L, GatewayWebSocketClient.computeBackoffMs(2))
        assertEquals(8_000L, GatewayWebSocketClient.computeBackoffMs(3))
        assertEquals(16_000L, GatewayWebSocketClient.computeBackoffMs(4))
        assertEquals(30_000L, GatewayWebSocketClient.computeBackoffMs(5))
        assertEquals(30_000L, GatewayWebSocketClient.computeBackoffMs(10))
        assertEquals(1_000L, GatewayWebSocketClient.computeBackoffMs(-3))
    }

    @Test
    fun sanitizeHeaderValueStripsNonAsciiAndControlCharsWithFallback() {
        assertEquals(
            "15 Pro",
            GatewayWebSocketClient.sanitizeHeaderValue("小米 15 Pro", "Android Device"),
        )
        assertEquals(
            "Android Device",
            GatewayWebSocketClient.sanitizeHeaderValue("小米手机", "Android Device"),
        )
        assertEquals(
            "Pixel 9 Pro",
            GatewayWebSocketClient.sanitizeHeaderValue("Pixel\r\n9\tPro\u0000\u007F", "Android Device"),
        )
        assertEquals(
            "Pixel 9",
            GatewayWebSocketClient.sanitizeHeaderValue("  Pixel   9  ", "Android Device"),
        )
        assertEquals(
            "Android Device",
            GatewayWebSocketClient.sanitizeHeaderValue("", "Android Device"),
        )
        assertEquals(
            "Android Device",
            GatewayWebSocketClient.sanitizeHeaderValue("   \r\n\t\u0000  ", "Android Device"),
        )
        assertEquals(
            "android-01",
            GatewayWebSocketClient.sanitizeHeaderValue("android-01", "android-device"),
        )
    }
}
