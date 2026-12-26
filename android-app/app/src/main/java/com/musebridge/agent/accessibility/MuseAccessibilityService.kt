package com.musebridge.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.musebridge.agent.protocol.PressKeys
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * AccessibilityService providing window inspection, UI tree capture, screenshots, gesture
 * execution, and global navigation actions for MuseBridge.
 */
class MuseAccessibilityService : AccessibilityService() {

    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    val screenCapturer: ScreenCapturer by lazy {
        ScreenCapturer.forAccessibilityService(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        _currentInstance.value = this
        _foregroundPackage.value = readActiveRootPackage()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (pkg != null) {
                _foregroundPackage.value = pkg
            }
        }
    }

    override fun onInterrupt() {
        // No continuous feedback streams to interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        _currentInstance.compareAndSet(this, null)
        _foregroundPackage.value = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        _currentInstance.compareAndSet(this, null)
        _foregroundPackage.value = null
        super.onDestroy()
    }

    /**
     * Returns distinct package names across all currently visible interactive windows,
     * excluding input methods (`TYPE_INPUT_METHOD`) and `com.android.systemui` system windows.
     *
     * Falls back to `rootInActiveWindow?.packageName` only when [getWindows] returns empty.
     */
    @Suppress("DEPRECATION")
    fun visibleAppPackages(): List<String> {
        val windowList = try {
            windows
        } catch (ignored: RuntimeException) {
            emptyList()
        }
        if (windowList.isEmpty()) {
            val fallback = readActiveRootPackage()
            return if (fallback != null) listOf(fallback) else emptyList()
        }

        val packages = LinkedHashSet<String>()
        for (window in windowList) {
            try {
                if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    continue
                }
                val root = try {
                    window.root
                } catch (ignored: RuntimeException) {
                    null
                } ?: continue
                try {
                    val pkg = root.packageName?.toString()?.trim()
                    if (pkg.isNullOrEmpty()) {
                        continue
                    }
                    if (window.type == AccessibilityWindowInfo.TYPE_SYSTEM && pkg == SYSTEM_UI_PACKAGE) {
                        continue
                    }
                    packages.add(pkg)
                } finally {
                    try {
                        root.recycle()
                    } catch (ignored: RuntimeException) {
                        // Ignore already-recycled root nodes.
                    }
                }
            } finally {
                try {
                    window.recycle()
                } catch (ignored: RuntimeException) {
                    // Ignore already-recycled window handles.
                }
            }
        }
        return packages.toList()
    }

    /**
     * Returns the current window metrics size as `(width, height)` in physical pixels.
     */
    fun screenSize(): Pair<Int, Int> {
        val windowManager = getSystemService(WindowManager::class.java) ?: return 0 to 0
        val bounds = windowManager.currentWindowMetrics.bounds
        return bounds.width().coerceAtLeast(0) to bounds.height().coerceAtLeast(0)
    }

    /**
     * Executes a supported global navigation key action from [PressKeys].
     */
    fun performGlobalNavigation(key: String): Boolean {
        val action = when (key.trim().lowercase(Locale.US)) {
            PressKeys.BACK -> GLOBAL_ACTION_BACK
            PressKeys.HOME -> GLOBAL_ACTION_HOME
            PressKeys.RECENTS -> GLOBAL_ACTION_RECENTS
            PressKeys.NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
            PressKeys.QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(action)
    }

    @Suppress("DEPRECATION")
    private fun readActiveRootPackage(): String? {
        val root = try {
            rootInActiveWindow
        } catch (ignored: RuntimeException) {
            null
        } ?: return null
        return try {
            root.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        } finally {
            try {
                root.recycle()
            } catch (ignored: RuntimeException) {
                // Ignore already-recycled root nodes.
            }
        }
    }

    companion object {
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"

        private val _currentInstance = MutableStateFlow<MuseAccessibilityService?>(null)
        val currentInstance: StateFlow<MuseAccessibilityService?> = _currentInstance.asStateFlow()
    }
}
