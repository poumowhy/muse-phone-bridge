package com.musebridge.agent

import com.musebridge.agent.protocol.BridgeErrorCodes
import com.musebridge.agent.safety.AuditEntry
import com.musebridge.agent.safety.AuditLogStore
import com.musebridge.agent.safety.DefaultProtectedPackages
import com.musebridge.agent.safety.GuardedAction
import com.musebridge.agent.safety.KeyValueStore
import com.musebridge.agent.safety.LockStateStore
import com.musebridge.agent.safety.SafetyPolicyManager
import com.musebridge.agent.safety.SafetyVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyPolicyManagerTest {

    private class InMemoryKeyValueStore : KeyValueStore {
        private val booleans = mutableMapOf<String, Boolean>()
        private val strings = mutableMapOf<String, String>()
        private val stringSets = mutableMapOf<String, Set<String>>()
        val syncCommits = mutableListOf<Pair<String, Boolean>>()

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            booleans[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }

        override fun putBooleanSync(key: String, value: Boolean): Boolean {
            booleans[key] = value
            syncCommits.add(key to value)
            return true
        }

        override fun getString(key: String, defaultValue: String?): String? =
            strings[key] ?: defaultValue

        override fun putString(key: String, value: String?) {
            if (value == null) {
                strings.remove(key)
            } else {
                strings[key] = value
            }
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

    @Test
    fun lockStatePersistsAcrossFreshInstancesAndOnlyUnlockClearsIt() {
        val store = InMemoryKeyValueStore()
        val initial = LockStateStore(store)

        assertFalse(initial.isLocked())
        assertFalse(initial.isLockedFlow.value)
        assertFalse(initial.isAborted.get())

        initial.triggerEmergencyLock()
        assertTrue(initial.isLocked())
        assertTrue(initial.isLockedFlow.value)
        assertTrue(initial.isAborted.get())
        assertEquals(
            listOf(LockStateStore.KEY_LOCKED_BY_USER to true),
            store.syncCommits,
        )

        val afterRestart = LockStateStore(store)
        assertTrue(afterRestart.isLocked())
        assertTrue(afterRestart.isLockedFlow.value)
        assertTrue(afterRestart.isAborted.get())

        afterRestart.clearAbortForManualUnlock()
        assertFalse(afterRestart.isAborted.get())
        assertTrue(afterRestart.isLocked())

        val stillLockedAfterRestart = LockStateStore(store)
        assertTrue(stillLockedAfterRestart.isLocked())

        stillLockedAfterRestart.unlockByUser()
        assertFalse(stillLockedAfterRestart.isLocked())
        assertFalse(stillLockedAfterRestart.isLockedFlow.value)
        assertFalse(stillLockedAfterRestart.isAborted.get())

        val afterUnlockRestart = LockStateStore(store)
        assertFalse(afterUnlockRestart.isLocked())
        assertFalse(afterUnlockRestart.isLockedFlow.value)
        assertFalse(afterUnlockRestart.isAborted.get())
        assertEquals(
            listOf(LockStateStore.KEY_LOCKED_BY_USER to true),
            store.syncCommits,
        )
    }

    @Test
    fun sharedLockStoreImmediatelyBlocksPolicyWithoutSplitBrain() {
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)
        val visible = listOf("com.example.music")

        assertEquals(
            SafetyVerdict.Allowed,
            policy.evaluateWindows(visible, GuardedAction.READ_UI),
        )

        lockStore.triggerEmergencyLock()
        val lockedVerdict = policy.evaluateWindows(visible, GuardedAction.READ_UI)
        assertTrue(lockedVerdict is SafetyVerdict.Blocked)
        assertEquals(
            BridgeErrorCodes.LOCKED_BY_USER,
            (lockedVerdict as SafetyVerdict.Blocked).code,
        )

        lockStore.unlockByUser()
        assertEquals(
            SafetyVerdict.Allowed,
            policy.evaluateWindows(visible, GuardedAction.READ_UI),
        )
    }

    @Test
    fun splitScreenProtectedWindowBlocksCaptureInputAndLaunchWhileAllowingNavExitWhenUnlocked() {
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)
        val visibleWindows = listOf("com.example.music", "com.eg.android.AlipayGphone")

        val blockedActions = listOf(
            GuardedAction.READ_UI,
            GuardedAction.SCREENSHOT,
            GuardedAction.TAP,
            GuardedAction.SWIPE,
            GuardedAction.INPUT_TEXT,
            GuardedAction.LAUNCH_APP,
        )

        for (action in blockedActions) {
            val verdict = policy.evaluateWindows(
                visibleAppPackages = visibleWindows,
                action = action,
                targetPackage = if (action == GuardedAction.LAUNCH_APP) "com.android.deskclock" else null,
            )
            assertTrue("Expected $action to be blocked", verdict is SafetyVerdict.Blocked)
            val blocked = verdict as SafetyVerdict.Blocked
            assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, blocked.code)
        }

        assertEquals(
            SafetyVerdict.Allowed,
            policy.evaluateWindows(visibleWindows, GuardedAction.GLOBAL_NAV_EXIT),
        )
        assertEquals(
            SafetyVerdict.Allowed,
            policy.evaluateWindows(visibleWindows, GuardedAction.STATUS),
        )

        lockStore.triggerEmergencyLock()

        for (action in blockedActions + GuardedAction.GLOBAL_NAV_EXIT) {
            val verdict = policy.evaluateWindows(
                visibleAppPackages = visibleWindows,
                action = action,
                targetPackage = if (action == GuardedAction.LAUNCH_APP) "com.android.deskclock" else null,
            )
            assertTrue("Expected $action to be locked", verdict is SafetyVerdict.Blocked)
            val blocked = verdict as SafetyVerdict.Blocked
            assertEquals(BridgeErrorCodes.LOCKED_BY_USER, blocked.code)
        }

        assertEquals(
            SafetyVerdict.Allowed,
            policy.evaluateWindows(visibleWindows, GuardedAction.STATUS),
        )
    }

    @Test
    fun launchAppBlocksProtectedTargetEvenWhenVisibleWindowIsUnprotected() {
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)
        val visible = listOf("com.example.launcher")

        val blockedTarget = policy.evaluateWindows(
            visibleAppPackages = visible,
            action = GuardedAction.LAUNCH_APP,
            targetPackage = "  com.tencent.mm  ",
        )
        assertTrue(blockedTarget is SafetyVerdict.Blocked)
        assertEquals(
            BridgeErrorCodes.PROTECTED_PACKAGE,
            (blockedTarget as SafetyVerdict.Blocked).code,
        )

        assertEquals(
            SafetyVerdict.Allowed,
            policy.evaluateWindows(
                visibleAppPackages = visible,
                action = GuardedAction.LAUNCH_APP,
                targetPackage = "com.android.deskclock",
            ),
        )
    }

    @Test
    fun selfPackageCannotBeRemovedWhileEditableDefaultsCanBeToggledAndPersisted() {
        val store = InMemoryKeyValueStore()
        val lockStore = LockStateStore(store)
        val policy = SafetyPolicyManager(store, lockStore)

        assertTrue(DefaultProtectedPackages.SELF_PACKAGE in policy.getProtectedPackages())
        assertTrue("com.android.settings" in policy.getProtectedPackages())

        assertFalse(policy.setPackageProtected(DefaultProtectedPackages.SELF_PACKAGE, false))
        assertFalse(policy.setPackageProtected("  ${DefaultProtectedPackages.SELF_PACKAGE}  ", false))
        assertFalse(policy.setPackageProtected(DefaultProtectedPackages.SELF_PACKAGE, true))
        assertFalse(policy.setPackageProtected("   ", true))
        assertTrue(DefaultProtectedPackages.SELF_PACKAGE in policy.getProtectedPackages())

        assertTrue(policy.setPackageProtected("com.android.settings", false))
        assertFalse("com.android.settings" in policy.getProtectedPackages())
        assertFalse("com.android.settings" in policy.protectedPackagesFlow.value)

        val reloaded = SafetyPolicyManager(store, LockStateStore(store))
        assertFalse("com.android.settings" in reloaded.getProtectedPackages())
        assertTrue(DefaultProtectedPackages.SELF_PACKAGE in reloaded.getProtectedPackages())
        assertTrue("com.eg.android.AlipayGphone" in reloaded.getProtectedPackages())
        assertEquals(
            SafetyVerdict.Allowed,
            reloaded.evaluateWindows(listOf("com.android.settings"), GuardedAction.READ_UI),
        )

        assertTrue(reloaded.setPackageProtected("com.android.settings", true))
        val reenabled = SafetyPolicyManager(store, LockStateStore(store))
        assertTrue("com.android.settings" in reenabled.getProtectedPackages())
        val blocked = reenabled.evaluateWindows(listOf("com.android.settings"), GuardedAction.READ_UI)
        assertTrue(blocked is SafetyVerdict.Blocked)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, (blocked as SafetyVerdict.Blocked).code)
    }

    @Test
    fun defaultProtectedPackagesCoverCriticalCategoriesAndKeepSelfProtectedIfPrefsTampered() {
        val requiredDefaults = setOf(
            "com.eg.android.AlipayGphone",
            "com.tencent.mm",
            "com.unionpay",
            "com.x8bit.bitwarden",
            "com.onepassword.android",
            "keepass2android.keepass2android",
            "com.android.settings",
            "com.google.android.packageinstaller",
            "com.android.packageinstaller",
            "com.miui.packageinstaller",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.lbe.security.miui",
        )
        assertTrue(DefaultProtectedPackages.EDITABLE_DEFAULTS.containsAll(requiredDefaults))

        val store = InMemoryKeyValueStore()
        store.putStringSet(SafetyPolicyManager.KEY_PROTECTED_PACKAGES, emptySet())
        val policy = SafetyPolicyManager(store, LockStateStore(store))

        assertEquals(setOf(DefaultProtectedPackages.SELF_PACKAGE), policy.getProtectedPackages())
        val verdict = policy.evaluateWindows(
            listOf(DefaultProtectedPackages.SELF_PACKAGE),
            GuardedAction.TAP,
        )
        assertTrue(verdict is SafetyVerdict.Blocked)
        assertEquals(BridgeErrorCodes.PROTECTED_PACKAGE, (verdict as SafetyVerdict.Blocked).code)
    }

    @Test
    fun auditLogTrimsOldestEntriesAboveMaxAndPersistsAcrossInstances() {
        val store = InMemoryKeyValueStore()
        val audit = AuditLogStore(store)

        for (i in 0 until 205) {
            audit.append(
                AuditEntry(
                    timestampMs = 1_000L + i,
                    method = "m-$i",
                    summary = "step $i",
                    outcome = "ok",
                    durationMs = i.toLong(),
                ),
            )
        }

        val entries = audit.list()
        assertEquals(200, entries.size)
        assertEquals(200, audit.entriesFlow.value.size)
        assertEquals("m-5", entries.first().method)
        assertEquals("m-204", entries.last().method)

        val reloaded = AuditLogStore(store)
        assertEquals(entries, reloaded.list())
        assertEquals(entries, reloaded.entriesFlow.value)

        reloaded.clear()
        assertTrue(reloaded.list().isEmpty())
        assertTrue(reloaded.entriesFlow.value.isEmpty())
        assertTrue(AuditLogStore(store).list().isEmpty())
    }

    @Test
    fun auditLogRecoversFromCorruptPersistedJson() {
        val store = InMemoryKeyValueStore()
        store.putString(AuditLogStore.KEY_AUDIT_LOG, "{corrupt-json")

        val audit = AuditLogStore(store)
        assertTrue(audit.list().isEmpty())

        val entry = AuditEntry(
            timestampMs = 42_000L,
            method = "tap",
            summary = "x=10, y=20",
            outcome = "ok",
            durationMs = 15L,
        )
        audit.append(entry)
        assertEquals(listOf(entry), AuditLogStore(store).list())
    }
}
