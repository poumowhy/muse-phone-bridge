package com.musebridge.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.musebridge.agent.protocol.PressKeys
import com.musebridge.agent.service.FloatingStopOverlay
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
     * Falls back to `rootInActiveWindow?.packageName` only when [getWindows] succeeds with an empty
     * list. Fails closed with an empty list if accessing [getWindows] throws [RuntimeException].
     */
    @Suppress("DEPRECATION")
    fun visibleAppPackages(): List<String> {
        val windowList = try {
            windows
        } catch (ignored: RuntimeException) {
            return emptyList()
        }
        if (windowList.isEmpty()) {
            val fallback = readActiveRootPackage()
            return if (fallback != null) listOf(fallback) else emptyList()
        }

        val packages = LinkedHashSet<String>()
        for (window in windowList) {
            try {
                val windowType = try {
                    window.type
                } catch (ignored: RuntimeException) {
                    continue
                }
                if (windowType == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    continue
                }
                val root = try {
                    window.root
                } catch (ignored: RuntimeException) {
                    null
                } ?: continue
                try {
                    val pkg = try {
                        root.packageName?.toString()?.trim()
                    } catch (ignored: RuntimeException) {
                        null
                    }
                    if (pkg.isNullOrEmpty()) {
                        continue
                    }
                    if (windowType == AccessibilityWindowInfo.TYPE_SYSTEM && pkg == SYSTEM_UI_PACKAGE) {
                        continue
                    }
                    // Exclude only our own floating stop pill overlay; MainActivity stays protected.
                    if (windowType == AccessibilityWindowInfo.TYPE_SYSTEM && pkg == packageName) {
                        val windowTitle = try {
                            window.title?.toString()
                        } catch (ignored: RuntimeException) {
                            null
                        }
                        if (windowTitle == FloatingStopOverlay.WINDOW_TITLE) {
                            continue
                        }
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
     * Returns the default display size as `(width, height)` in physical pixels.
     *
     * Creates a visual window context via [DisplayManager] (API 30+) rather than accessing
     * `WindowManager.currentWindowMetrics` directly on a non-visual [AccessibilityService]
     * context, falling back to `Display.getRealMetrics` and `resources.displayMetrics`.
     */
    fun screenSize(): Pair<Int, Int> {
        val display = try {
            getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (ignored: RuntimeException) {
            null
        }

        if (display != null) {
            try {
                val windowContext = createDisplayContext(display).createWindowContext(
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    null,
                )
                val bounds = windowContext.getSystemService(WindowManager::class.java)
                    ?.currentWindowMetrics
                    ?.bounds
                if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                    return bounds.width() to bounds.height()
                }
            } catch (ignored: RuntimeException) {
                // Fall back to Display.getRealMetrics on OEM or early-lifecycle failures.
            }

            try {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return metrics.widthPixels to metrics.heightPixels
                }
            } catch (ignored: RuntimeException) {
                // Fall back to resources.displayMetrics below.
            }
        }

        val fallback = resources.displayMetrics
        return fallback.widthPixels.coerceAtLeast(0) to fallback.heightPixels.coerceAtLeast(0)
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
        } catch (ignored: RuntimeException) {
            null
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
