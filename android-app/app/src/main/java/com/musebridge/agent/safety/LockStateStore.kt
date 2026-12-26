package com.musebridge.agent.safety

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal key-value persistence abstraction over [SharedPreferences] so safety
 * state machines and stores can be exercised in pure JVM unit tests.
 */
interface KeyValueStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun putBooleanSync(key: String, value: Boolean): Boolean {
        putBoolean(key, value)
        return true
    }
    fun getString(key: String, defaultValue: String?): String?
    fun putString(key: String, value: String?)
    fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>?
    fun putStringSet(key: String, value: Set<String>)
    fun remove(key: String)
}

/**
 * [KeyValueStore] backed by Android [SharedPreferences].
 *
 * Always copies [Set] instances on read and write to avoid Android's documented
 * `getStringSet`/`putStringSet` mutation hazard.
 */
class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun putBooleanSync(key: String, value: Boolean): Boolean =
        prefs.edit().putBoolean(key, value).commit()

    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun putString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) {
            editor.remove(key)
        } else {
            editor.putString(key, value)
        }
        editor.apply()
    }

    override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? {
        val stored = prefs.getStringSet(key, null) ?: return defaultValue?.toSet()
        return stored.toSet()
    }

    override fun putStringSet(key: String, value: Set<String>) {
        prefs.edit().putStringSet(key, HashSet(value)).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * Persisted emergency-stop lock and in-flight workflow abort flag.
 *
 * Once [triggerEmergencyLock] runs, the lock remains persisted across process restarts
 * until the user explicitly calls [unlockByUser] inside the MuseBridge app.
 */
class LockStateStore(
    private val store: KeyValueStore,
) {
    private val lock = Any()
    private val _isLockedFlow = MutableStateFlow(store.getBoolean(KEY_LOCKED_BY_USER, false))

    val isLockedFlow: StateFlow<Boolean> = _isLockedFlow.asStateFlow()
    val isAborted: AtomicBoolean = AtomicBoolean(_isLockedFlow.value)

    fun isLocked(): Boolean = _isLockedFlow.value

    fun triggerEmergencyLock() {
        synchronized(lock) {
            isAborted.set(true)
            // Synchronous commit ensures lock state survives immediate process death/crash.
            store.putBooleanSync(KEY_LOCKED_BY_USER, true)
            _isLockedFlow.value = true
        }
    }

    fun unlockByUser() {
        synchronized(lock) {
            store.putBoolean(KEY_LOCKED_BY_USER, false)
            isAborted.set(false)
            _isLockedFlow.value = false
        }
    }

    fun clearAbortForManualUnlock() {
        isAborted.set(false)
    }

    companion object {
        const val KEY_LOCKED_BY_USER = "locked_by_user"
    }
}
