package com.musebridge.agent.network

import com.musebridge.agent.accessibility.GestureExecutor
import com.musebridge.agent.protocol.BridgeErrorCodes
import com.musebridge.agent.protocol.PressKeys
import com.musebridge.agent.protocol.WorkflowStatusDto
import com.musebridge.agent.protocol.WorkflowStep
import com.musebridge.agent.protocol.WorkflowStepResultDto
import com.musebridge.agent.safety.GuardedAction
import com.musebridge.agent.safety.LockStateStore
import com.musebridge.agent.safety.SafetyPolicyManager
import com.musebridge.agent.safety.SafetyVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

/**
 * Outcome of executing a single [WorkflowStep].
 */
data class StepExecutionResult(
    val ok: Boolean,
    val message: String? = null,
    val errorCode: String? = null,
)

/**
 * Pure-JVM execution seam used by [WorkflowRunner] so multi-step execution, safety checks,
 * emergency lock aborts, and timeouts can be unit-tested without Android framework classes.
 */
interface WorkflowStepExecutor {
    fun visibleAppPackages(): List<String>
    fun screenSize(): Pair<Int, Int>

    fun resolvePackageName(packageName: String?, appName: String?): String? =
        packageName?.trim()?.takeIf { it.isNotEmpty() }

    suspend fun launchApp(packageName: String?, appName: String?): StepExecutionResult
    suspend fun waitForText(text: String, timeoutMs: Long): StepExecutionResult
    suspend fun tapText(text: String, index: Int): StepExecutionResult
    suspend fun tap(x: Double, y: Double, durationMs: Long): StepExecutionResult
    suspend fun swipe(
        startX: Double,
        startY: Double,
        endX: Double,
        endY: Double,
        durationMs: Long,
    ): StepExecutionResult
    suspend fun inputText(text: String, resourceId: String?, clearFirst: Boolean): StepExecutionResult
    suspend fun pressKey(key: String): StepExecutionResult
    suspend fun sleep(durationMs: Long) {
        delay(durationMs)
    }
}

/**
 * Bounded asynchronous executor for declarative [WorkflowStep] sequences (1..20 steps).
 *
 * Re-checks [LockStateStore] and [SafetyPolicyManager] before every step, fails closed when
 * visible windows cannot be determined (except `home`/`back` exit actions), enforces a total
 * wall-clock timeout, and keeps a bounded history of workflow status snapshots.
 */
class WorkflowRunner(
    private val lockStore: LockStateStore,
    private val safetyPolicy: SafetyPolicyManager,
    private val executor: WorkflowStepExecutor,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxHistory: Int = DEFAULT_MAX_HISTORY,
) {
    init {
        require(maxHistory > 0) { "maxHistory must be positive" }
    }

    private data class WorkflowRecord(
        var status: WorkflowStatusDto,
        val completion: CompletableDeferred<WorkflowStatusDto> = CompletableDeferred(),
        var job: Job? = null,
    )

    private val stateLock = Any()
    private val records = LinkedHashMap<String, WorkflowRecord>()
    private var activeWorkflowId: String? = null

    /**
     * Starts a new workflow asynchronously and returns its unique `workflowId`.
     *
     * Throws [IllegalArgumentException] when [steps] is empty or exceeds [MAX_STEPS] (20).
     * Any previously active workflow is aborted before the new workflow starts so only one
     * sequence drives the device at a time.
     */
    fun startWorkflow(
        steps: List<WorkflowStep>,
        stopOnError: Boolean = true,
        totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
    ): String {
        require(steps.size in MIN_STEPS..MAX_STEPS) {
            "steps must contain between $MIN_STEPS and $MAX_STEPS items (got ${steps.size})"
        }
        require(totalTimeoutMs > 0L) { "totalTimeoutMs must be positive" }

        val effectiveTimeoutMs = totalTimeoutMs.coerceAtMost(MAX_TOTAL_TIMEOUT_MS)
        val copiedSteps = steps.toList()
        val workflowId = "wf-${UUID.randomUUID()}"
        val now = clockMs()
        val initialStatus = WorkflowStatusDto(
            workflowId = workflowId,
            status = STATUS_RUNNING,
            completedSteps = 0,
            totalSteps = copiedSteps.size,
            results = emptyList(),
            startedAtMs = now,
            updatedAtMs = now,
        )
        val record = WorkflowRecord(status = initialStatus)

        val previousJob: Job?
        synchronized(stateLock) {
            previousJob = cancelActiveLocked(
                status = STATUS_ABORTED,
                errorCode = BridgeErrorCodes.ABORTED_BY_USER,
                errorMessage = "Superseded by new workflow '$workflowId'.",
            )
            records[workflowId] = record
            activeWorkflowId = workflowId
            trimHistoryLocked()
        }
        previousJob?.cancel()

        val job = scope.launch {
            executeWorkflow(record, copiedSteps, stopOnError, effectiveTimeoutMs)
        }
        val shouldCancel = synchronized(stateLock) {
            if (record.completion.isActive) {
                record.job = job
                false
            } else {
                true
            }
        }
        if (shouldCancel) {
            job.cancel()
        }
        return workflowId
    }

    /**
     * Awaits completion of [workflowId] up to `waitMs.coerceIn(0L, 15_000L)` milliseconds,
     * returning the final snapshot if completed or the latest `"running"` snapshot on expiry.
     */
    suspend fun awaitOrSnapshot(workflowId: String, waitMs: Long): WorkflowStatusDto {
        val record = synchronized(stateLock) {
            records[workflowId]
        } ?: throw NoSuchElementException("Unknown workflowId '$workflowId'")

        val clampedWaitMs = waitMs.coerceIn(0L, MAX_WAIT_MS)
        if (clampedWaitMs == 0L) {
            return synchronized(stateLock) { record.status }
        }

        val completed = withTimeoutOrNull(clampedWaitMs) {
            record.completion.await()
        }
        return completed ?: synchronized(stateLock) { record.status }
    }

    /**
     * Returns the latest status snapshot for [workflowId], or `null` if unknown/evicted.
     */
    fun getStatus(workflowId: String): WorkflowStatusDto? =
        synchronized(stateLock) {
            records[workflowId]?.status
        }

    /**
     * Cancels the currently active workflow (if any) and transitions its snapshot immediately.
     */
    fun abortActive() {
        val isLocked = lockStore.isLocked()
        val jobToCancel = synchronized(stateLock) {
            cancelActiveLocked(
                status = if (isLocked) STATUS_LOCKED else STATUS_ABORTED,
                errorCode = if (isLocked) BridgeErrorCodes.LOCKED_BY_USER else BridgeErrorCodes.ABORTED_BY_USER,
                errorMessage = if (isLocked) {
                    "Emergency lock is active. Workflow halted."
                } else {
                    "Workflow aborted by user."
                },
            )
        }
        jobToCancel?.cancel()
    }

    private suspend fun executeWorkflow(
        record: WorkflowRecord,
        steps: List<WorkflowStep>,
        stopOnError: Boolean,
        totalTimeoutMs: Long,
    ) {
        val results = mutableListOf<WorkflowStepResultDto>()
        var firstFailure: WorkflowStepResultDto? = null
        var haltedEarly = false

        try {
            withTimeout(totalTimeoutMs) {
                for ((index, step) in steps.withIndex()) {
                    if (!record.completion.isActive) {
                        haltedEarly = true
                        break
                    }
                    val halt = checkPreStepGuards(step)
                    if (halt != null) {
                        val (terminalStatus, code, message) = halt
                        finishRecord(
                            record = record,
                            status = terminalStatus,
                            results = results,
                            errorCode = code,
                            errorMessage = message,
                        )
                        haltedEarly = true
                        break
                    }

                    val stepStartMs = clockMs()
                    val stepOutcome = try {
                        runSingleStep(step)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (err: Exception) {
                        StepExecutionResult(
                            ok = false,
                            message = err.message ?: err::class.simpleName ?: "Step execution failed",
                            errorCode = BridgeErrorCodes.INTERNAL,
                        )
                    }
                    val stepDurationMs = (clockMs() - stepStartMs).coerceAtLeast(0L)
                    val stepResult = WorkflowStepResultDto(
                        index = index,
                        action = actionName(step),
                        ok = stepOutcome.ok,
                        message = stepOutcome.message,
                        errorCode = stepOutcome.errorCode,
                        durationMs = stepDurationMs,
                    )
                    results.add(stepResult)
                    updateRunningRecord(record, results)

                    if (!stepOutcome.ok) {
                        if (stepResult.errorCode == BridgeErrorCodes.LOCKED_BY_USER) {
                            finishRecord(
                                record = record,
                                status = STATUS_LOCKED,
                                results = results,
                                errorCode = BridgeErrorCodes.LOCKED_BY_USER,
                                errorMessage = stepResult.message ?: "Emergency lock is active. Workflow halted.",
                            )
                            haltedEarly = true
                            break
                        }
                        if (stepResult.errorCode == BridgeErrorCodes.ABORTED_BY_USER) {
                            finishRecord(
                                record = record,
                                status = STATUS_ABORTED,
                                results = results,
                                errorCode = BridgeErrorCodes.ABORTED_BY_USER,
                                errorMessage = stepResult.message ?: "Workflow aborted by user.",
                            )
                            haltedEarly = true
                            break
                        }
                        if (stepResult.errorCode == BridgeErrorCodes.PROTECTED_PACKAGE) {
                            finishRecord(
                                record = record,
                                status = STATUS_FAILED,
                                results = results,
                                errorCode = BridgeErrorCodes.PROTECTED_PACKAGE,
                                errorMessage = stepResult.message ?: "Protected package visible. Workflow halted.",
                            )
                            haltedEarly = true
                            break
                        }
                        if (firstFailure == null) {
                            firstFailure = stepResult
                        }
                        if (stopOnError) {
                            finishRecord(
                                record = record,
                                status = STATUS_FAILED,
                                results = results,
                                errorCode = stepResult.errorCode ?: BridgeErrorCodes.INTERNAL,
                                errorMessage = stepResult.message ?: "Step $index (${stepResult.action}) failed",
                            )
                            haltedEarly = true
                            break
                        }
                    }
                }
            }

            if (!haltedEarly) {
                val failure = firstFailure
                if (failure != null) {
                    finishRecord(
                        record = record,
                        status = STATUS_FAILED,
                        results = results,
                        errorCode = failure.errorCode ?: BridgeErrorCodes.INTERNAL,
                        errorMessage = failure.message ?: "Workflow finished with step failures",
                    )
                } else {
                    finishRecord(
                        record = record,
                        status = STATUS_COMPLETED,
                        results = results,
                        errorCode = null,
                        errorMessage = null,
                    )
                }
            }
        } catch (ignored: TimeoutCancellationException) {
            finishRecord(
                record = record,
                status = STATUS_FAILED,
                results = results,
                errorCode = BridgeErrorCodes.TIMEOUT,
                errorMessage = "Workflow exceeded total timeout of ${totalTimeoutMs}ms",
            )
        } catch (cancel: CancellationException) {
            val isLocked = lockStore.isLocked()
            finishRecord(
                record = record,
                status = if (isLocked) STATUS_LOCKED else STATUS_ABORTED,
                results = results,
                errorCode = if (isLocked) BridgeErrorCodes.LOCKED_BY_USER else BridgeErrorCodes.ABORTED_BY_USER,
                errorMessage = if (isLocked) {
                    "Emergency lock is active. Workflow halted."
                } else {
                    "Workflow aborted by user."
                },
            )
            throw cancel
        }
    }

    private data class GuardHalt(
        val status: String,
        val errorCode: String,
        val errorMessage: String,
    )

    private fun checkPreStepGuards(step: WorkflowStep): GuardHalt? {
        if (lockStore.isLocked()) {
            return GuardHalt(
                status = STATUS_LOCKED,
                errorCode = BridgeErrorCodes.LOCKED_BY_USER,
                errorMessage = "Emergency lock is active. Workflow halted.",
            )
        }
        if (lockStore.isAborted.get()) {
            return GuardHalt(
                status = STATUS_ABORTED,
                errorCode = BridgeErrorCodes.ABORTED_BY_USER,
                errorMessage = "Workflow aborted by user.",
            )
        }

        val action = guardedActionForStep(step)
        val visiblePackages = try {
            executor.visibleAppPackages()
        } catch (ignored: RuntimeException) {
            emptyList()
        }

        if (action != GuardedAction.GLOBAL_NAV_EXIT && visiblePackages.isEmpty()) {
            return GuardHalt(
                status = STATUS_FAILED,
                errorCode = BridgeErrorCodes.PROTECTED_PACKAGE,
                errorMessage = "Unable to verify visible windows; failing closed.",
            )
        }

        val targetPackage = if (step is WorkflowStep.LaunchApp) {
            executor.resolvePackageName(step.packageName, step.appName)
        } else {
            null
        }
        val verdict = safetyPolicy.evaluateWindows(
            visibleAppPackages = visiblePackages,
            action = action,
            targetPackage = targetPackage,
        )
        if (verdict is SafetyVerdict.Blocked) {
            val status = if (verdict.code == BridgeErrorCodes.LOCKED_BY_USER) {
                STATUS_LOCKED
            } else {
                STATUS_FAILED
            }
            return GuardHalt(
                status = status,
                errorCode = verdict.code,
                errorMessage = verdict.reason,
            )
        }
        return null
    }

    private suspend fun runSingleStep(step: WorkflowStep): StepExecutionResult =
        when (step) {
            is WorkflowStep.LaunchApp -> {
                val pkg = step.packageName?.trim()?.takeIf { it.isNotEmpty() }
                val app = step.appName?.trim()?.takeIf { it.isNotEmpty() }
                if (pkg == null && app == null) {
                    StepExecutionResult(
                        ok = false,
                        message = "launch_app requires packageName or appName",
                        errorCode = BridgeErrorCodes.INVALID_PARAMS,
                    )
                } else {
                    executor.launchApp(pkg, app)
                }
            }

            is WorkflowStep.WaitForText -> {
                val timeoutMs = (step.timeoutMs ?: DEFAULT_WAIT_FOR_TEXT_TIMEOUT_MS)
                    .coerceIn(MIN_WAIT_FOR_TEXT_TIMEOUT_MS, MAX_WAIT_FOR_TEXT_TIMEOUT_MS)
                executor.waitForText(step.text, timeoutMs)
            }

            is WorkflowStep.TapText -> {
                val index = (step.index ?: 0)
                if (index < 0) {
                    StepExecutionResult(
                        ok = false,
                        message = "tap_text index must be >= 0",
                        errorCode = BridgeErrorCodes.INVALID_PARAMS,
                    )
                } else {
                    executor.tapText(step.text, index)
                }
            }

            is WorkflowStep.Tap -> {
                val (width, height) = executor.screenSize()
                if (!GestureExecutor.isWithinBounds(step.x.toFloat(), step.y.toFloat(), width, height)) {
                    StepExecutionResult(
                        ok = false,
                        message = "Tap coordinates (${step.x}, ${step.y}) are outside screen bounds ${width}x${height}",
                        errorCode = BridgeErrorCodes.INVALID_PARAMS,
                    )
                } else {
                    val durationMs = (step.durationMs ?: GestureExecutor.DEFAULT_TAP_DURATION_MS)
                        .coerceIn(GestureExecutor.MIN_TAP_DURATION_MS, GestureExecutor.MAX_TAP_DURATION_MS)
                    executor.tap(step.x, step.y, durationMs)
                }
            }

            is WorkflowStep.Swipe -> {
                val (width, height) = executor.screenSize()
                val startValid = GestureExecutor.isWithinBounds(step.startX.toFloat(), step.startY.toFloat(), width, height)
                val endValid = GestureExecutor.isWithinBounds(step.endX.toFloat(), step.endY.toFloat(), width, height)
                if (!startValid || !endValid) {
                    StepExecutionResult(
                        ok = false,
                        message = "Swipe coordinates are outside screen bounds ${width}x${height}",
                        errorCode = BridgeErrorCodes.INVALID_PARAMS,
                    )
                } else {
                    val durationMs = GestureExecutor.clampSwipeDuration(
                        step.durationMs ?: GestureExecutor.DEFAULT_SWIPE_DURATION_MS,
                    )
                    executor.swipe(step.startX, step.startY, step.endX, step.endY, durationMs)
                }
            }

            is WorkflowStep.InputText -> {
                executor.inputText(step.text, step.resourceId, step.clearFirst ?: false)
            }

            is WorkflowStep.PressKey -> {
                val normalized = step.key.trim().lowercase(Locale.US)
                if (normalized !in PressKeys.ALL) {
                    StepExecutionResult(
                        ok = false,
                        message = "Unsupported key '$normalized'",
                        errorCode = BridgeErrorCodes.INVALID_PARAMS,
                    )
                } else {
                    executor.pressKey(normalized)
                }
            }

            is WorkflowStep.Sleep -> {
                val durationMs = step.durationMs.coerceIn(0L, MAX_SLEEP_MS)
                executor.sleep(durationMs)
                StepExecutionResult(ok = true, message = "slept ${durationMs}ms")
            }
        }

    private fun guardedActionForStep(step: WorkflowStep): GuardedAction =
        when (step) {
            is WorkflowStep.LaunchApp -> GuardedAction.LAUNCH_APP
            is WorkflowStep.WaitForText -> GuardedAction.READ_UI
            is WorkflowStep.TapText -> GuardedAction.TAP
            is WorkflowStep.Tap -> GuardedAction.TAP
            is WorkflowStep.Swipe -> GuardedAction.SWIPE
            is WorkflowStep.InputText -> GuardedAction.INPUT_TEXT
            is WorkflowStep.PressKey -> {
                val normalized = step.key.trim().lowercase(Locale.US)
                if (normalized == PressKeys.HOME || normalized == PressKeys.BACK) {
                    GuardedAction.GLOBAL_NAV_EXIT
                } else {
                    GuardedAction.TAP
                }
            }
            is WorkflowStep.Sleep -> GuardedAction.READ_UI
        }

    private fun actionName(step: WorkflowStep): String =
        when (step) {
            is WorkflowStep.LaunchApp -> "launch_app"
            is WorkflowStep.WaitForText -> "wait_for_text"
            is WorkflowStep.TapText -> "tap_text"
            is WorkflowStep.Tap -> "tap"
            is WorkflowStep.Swipe -> "swipe"
            is WorkflowStep.InputText -> "input_text"
            is WorkflowStep.PressKey -> "press_key"
            is WorkflowStep.Sleep -> "sleep"
        }

    private fun updateRunningRecord(
        record: WorkflowRecord,
        results: List<WorkflowStepResultDto>,
    ) {
        synchronized(stateLock) {
            if (!record.completion.isActive) {
                return
            }
            record.status = record.status.copy(
                completedSteps = results.count { it.ok },
                results = results.toList(),
                updatedAtMs = clockMs(),
            )
        }
    }

    private fun finishRecord(
        record: WorkflowRecord,
        status: String,
        results: List<WorkflowStepResultDto>,
        errorCode: String?,
        errorMessage: String?,
    ) {
        val finalSnapshot: WorkflowStatusDto? = synchronized(stateLock) {
            if (!record.completion.isActive) {
                null
            } else {
                val updated = record.status.copy(
                    status = status,
                    completedSteps = results.count { it.ok },
                    results = results.toList(),
                    errorCode = errorCode,
                    errorMessage = errorMessage,
                    updatedAtMs = clockMs(),
                )
                record.status = updated
                if (activeWorkflowId == updated.workflowId) {
                    activeWorkflowId = null
                }
                record.job = null
                updated
            }
        }
        if (finalSnapshot != null) {
            record.completion.complete(finalSnapshot)
        }
    }

    private fun cancelActiveLocked(
        status: String,
        errorCode: String,
        errorMessage: String,
    ): Job? {
        val currentId = activeWorkflowId ?: return null
        val record = records[currentId] ?: run {
            activeWorkflowId = null
            return null
        }
        val jobToCancel = record.job
        record.job = null
        activeWorkflowId = null
        if (record.completion.isActive) {
            val finalSnapshot = record.status.copy(
                status = status,
                errorCode = errorCode,
                errorMessage = errorMessage,
                updatedAtMs = clockMs(),
            )
            record.status = finalSnapshot
            record.completion.complete(finalSnapshot)
        }
        return jobToCancel
    }

    private fun trimHistoryLocked() {
        while (records.size > maxHistory) {
            val oldestEvictable = records.entries.firstOrNull { it.key != activeWorkflowId }?.key ?: break
            records.remove(oldestEvictable)
        }
    }

    companion object {
        const val MIN_STEPS = 1
        const val MAX_STEPS = 20
        const val DEFAULT_TOTAL_TIMEOUT_MS = 90_000L
        const val MAX_TOTAL_TIMEOUT_MS = 90_000L
        const val MAX_WAIT_MS = 15_000L
        const val DEFAULT_MAX_HISTORY = 50

        const val STATUS_RUNNING = "running"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_ABORTED = "aborted"
        const val STATUS_LOCKED = "locked"

        private const val DEFAULT_WAIT_FOR_TEXT_TIMEOUT_MS = 5_000L
        private const val MIN_WAIT_FOR_TEXT_TIMEOUT_MS = 100L
        private const val MAX_WAIT_FOR_TEXT_TIMEOUT_MS = 30_000L
        private const val MAX_SLEEP_MS = 15_000L
    }
}
