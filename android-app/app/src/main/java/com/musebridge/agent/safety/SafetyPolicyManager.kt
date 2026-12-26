package com.musebridge.agent.safety

import com.musebridge.agent.protocol.BridgeErrorCodes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections

/**
 * Default protected package rules for on-device automation safety.
 *
 * [SELF_PACKAGE] is permanently protected so automation cannot alter its own lock,
 * policy, or permissions. [EDITABLE_DEFAULTS] are enabled out of the box and can be
 * toggled by the user in the MuseBridge UI.
 */
object DefaultProtectedPackages {
    const val SELF_PACKAGE = "com.musebridge.agent"

    val EDITABLE_DEFAULTS: Set<String> = Collections.unmodifiableSet(
        linkedSetOf(
            // Payment, wallet, and major banking apps
            "com.eg.android.AlipayGphone",
            "com.tencent.mm",
            "com.unionpay",
            "com.icbc",
            "com.chinamworld.main",
            "com.android.bankabc",
            "com.chinamworld.bocmbci",
            "cmb.pb",
            "com.bankcomm.Bankcomm",
            "com.yitong.mbank.psbc",
            "com.pingan.paces.ccms",
            "cn.com.spdb.mobilebank.per",
            "com.ecitic.bank.mobile",
            "com.google.android.apps.walletnfcrel",
            "com.paypal.android.p2pmobile",
            // Password managers
            "com.x8bit.bitwarden",
            "com.onepassword.android",
            "keepass2android.keepass2android",
            // System settings
            "com.android.settings",
            // Package installers
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.miui.packageinstaller",
            // Permission controllers
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.lbe.security.miui",
        ),
    )
}

/**
 * Categories of RPC/automation operations evaluated by [SafetyPolicyManager].
 */
enum class GuardedAction {
    STATUS,
    READ_UI,
    SCREENSHOT,
    TAP,
    SWIPE,
    INPUT_TEXT,
    LAUNCH_APP,
    GLOBAL_NAV_EXIT,
}

/**
 * Policy decision returned by [SafetyPolicyManager.evaluateWindows].
 */
sealed class SafetyVerdict {
    data object Allowed : SafetyVerdict()
    data class Blocked(val code: String, val reason: String) : SafetyVerdict()
}

/**
 * Fail-closed multi-window safety policy combining [LockStateStore] and protected packages.
 *
 * Callers must inject the shared [LockStateStore] instance so emergency lock transitions
 * take effect immediately without a split-brain cache.
 *
 * If ANY visible window belongs to a protected package (including split-screen, PiP,
 * or floating overlays), all inspection, screenshot, input, and launch actions are blocked.
 */
class SafetyPolicyManager(
    private val store: KeyValueStore,
    private val lockStore: LockStateStore,
) {
    private val lock = Any()
    private val _protectedPackagesFlow = MutableStateFlow(loadProtectedPackages())

    val protectedPackagesFlow: StateFlow<Set<String>> = _protectedPackagesFlow.asStateFlow()

    fun getProtectedPackages(): Set<String> = _protectedPackagesFlow.value

    /**
     * Enables or disables protection for [pkg] and persists the updated set.
     *
     * Returns `false` without mutating state when [pkg] is blank or equals
     * [DefaultProtectedPackages.SELF_PACKAGE].
     */
    fun setPackageProtected(pkg: String, isProtected: Boolean): Boolean {
        val normalized = pkg.trim()
        if (normalized.isEmpty() || normalized == DefaultProtectedPackages.SELF_PACKAGE) {
            return false
        }

        synchronized(lock) {
            val mutable = LinkedHashSet(_protectedPackagesFlow.value)
            if (isProtected) {
                mutable.add(normalized)
            } else {
                mutable.remove(normalized)
            }
            mutable.add(DefaultProtectedPackages.SELF_PACKAGE)

            val updated: Set<String> = Collections.unmodifiableSet(mutable)
            store.putStringSet(KEY_PROTECTED_PACKAGES, updated)
            _protectedPackagesFlow.value = updated
        }
        return true
    }

    /**
     * Evaluates whether [action] is permitted given all currently visible app packages
     * and the optional [targetPackage] for [GuardedAction.LAUNCH_APP].
     */
    fun evaluateWindows(
        visibleAppPackages: List<String>,
        action: GuardedAction,
        targetPackage: String? = null,
    ): SafetyVerdict {
        if (lockStore.isLocked() && action != GuardedAction.STATUS) {
            return SafetyVerdict.Blocked(
                code = BridgeErrorCodes.LOCKED_BY_USER,
                reason = "Emergency lock is active. Unlock inside MuseBridge to resume control.",
            )
        }

        if (action == GuardedAction.STATUS || action == GuardedAction.GLOBAL_NAV_EXIT) {
            return SafetyVerdict.Allowed
        }

        val protectedSet = _protectedPackagesFlow.value

        if (action == GuardedAction.LAUNCH_APP) {
            val normalizedTarget = targetPackage?.trim()
            if (!normalizedTarget.isNullOrEmpty() && normalizedTarget in protectedSet) {
                return SafetyVerdict.Blocked(
                    code = BridgeErrorCodes.PROTECTED_PACKAGE,
                    reason = "Target package '$normalizedTarget' is protected.",
                )
            }
        }

        val blockedPackage = visibleAppPackages
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && it in protectedSet }

        if (blockedPackage != null) {
            return SafetyVerdict.Blocked(
                code = BridgeErrorCodes.PROTECTED_PACKAGE,
                reason = "Protected package '$blockedPackage' is visible on screen.",
            )
        }

        return SafetyVerdict.Allowed
    }

    private fun loadProtectedPackages(): Set<String> {
        val persisted = store.getStringSet(KEY_PROTECTED_PACKAGES, null)
        val base = persisted ?: DefaultProtectedPackages.EDITABLE_DEFAULTS
        val normalized = LinkedHashSet<String>()
        for (entry in base) {
            val trimmed = entry.trim()
            if (trimmed.isNotEmpty()) {
                normalized.add(trimmed)
            }
        }
        normalized.add(DefaultProtectedPackages.SELF_PACKAGE)
        return Collections.unmodifiableSet(normalized)
    }

    companion object {
        const val KEY_PROTECTED_PACKAGES = "protected_packages"
    }
}
