package com.musebridge.agent.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

/**
 * Draggable `TYPE_APPLICATION_OVERLAY` emergency-stop pill.
 *
 * Displays a high-contrast red/amber pill (`"Muse 控制中 · 急停"`) when unlocked and a
 * green/blue pill (`"已急停锁定 · 点此恢复"`) when locked. Tapping invokes [onToggleLock].
 * Gracefully no-ops if overlay permission (`Settings.canDrawOverlays`) has not been granted.
 */
class FloatingStopOverlay(
    context: Context,
    private val onToggleLock: () -> Unit,
) {
    private val appContext: Context = context.applicationContext
    private val windowManager: WindowManager? = appContext.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(appContext).scaledTouchSlop

    private var pillView: TextView? = null
    @Volatile
    private var lastLocked: Boolean = false
    @Volatile
    private var lastConnected: Boolean = false

    fun show(isLocked: Boolean, isConnected: Boolean) {
        lastLocked = isLocked
        lastConnected = isConnected
        runOnMain {
            if (!Settings.canDrawOverlays(appContext)) {
                return@runOnMain
            }
            val wm = windowManager ?: return@runOnMain
            val existing = pillView
            if (existing != null) {
                applyVisualState(existing, lastLocked, lastConnected)
                return@runOnMain
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = WINDOW_TITLE
                gravity = Gravity.TOP or Gravity.END
                x = dpToPx(16)
                y = dpToPx(120)
            }

            val view = createPillView(params)
            applyVisualState(view, lastLocked, lastConnected)

            try {
                wm.addView(view, params)
                pillView = view
            } catch (ignored: WindowManager.BadTokenException) {
                // Permission revoked or display unavailable.
            } catch (ignored: SecurityException) {
                // SYSTEM_ALERT_WINDOW denied at runtime.
            } catch (ignored: IllegalArgumentException) {
                // Window attachment rejected by framework.
            }
        }
    }

    fun update(isLocked: Boolean, isConnected: Boolean) {
        lastLocked = isLocked
        lastConnected = isConnected
        runOnMain {
            val view = pillView ?: return@runOnMain
            applyVisualState(view, lastLocked, lastConnected)
        }
    }

    fun hide() {
        runOnMain {
            val view = pillView ?: return@runOnMain
            pillView = null
            try {
                windowManager?.removeViewImmediate(view)
            } catch (ignored: IllegalArgumentException) {
                // Already detached.
            } catch (ignored: RuntimeException) {
                // Ignore window teardown races.
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createPillView(params: WindowManager.LayoutParams): TextView {
        val view = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            val hPad = dpToPx(14)
            val vPad = dpToPx(8)
            setPadding(hPad, vPad, hPad, vPad)
            elevation = dpToPx(6).toFloat()
            isClickable = true
            isFocusable = true
            setOnClickListener {
                onToggleLock()
            }
        }

        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false

        view.setOnTouchListener(object : View.OnTouchListener {
            override fun onTouch(v: View, event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        downRawX = event.rawX
                        downRawY = event.rawY
                        dragging = false
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            // Gravity.END measures `x` inward from the right edge.
                            params.x = (initialX - dx.toInt()).coerceAtLeast(0)
                            params.y = (initialY + dy.toInt()).coerceAtLeast(0)
                            try {
                                windowManager?.updateViewLayout(v, params)
                            } catch (ignored: RuntimeException) {
                                // Ignore layout update race during removal.
                            }
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!dragging) {
                            v.performClick()
                        }
                        return true
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        return true
                    }

                    else -> return false
                }
            }
        })
        return view
    }

    private fun applyVisualState(view: TextView, isLocked: Boolean, isConnected: Boolean) {
        val (label, bgColor) = when {
            isLocked -> "已急停锁定 · 点此恢复" to COLOR_LOCKED
            isConnected -> "Muse 控制中 · 急停" to COLOR_ACTIVE
            else -> "Muse 待命 · 急停" to COLOR_IDLE
        }
        view.text = label
        view.contentDescription = label
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(24).toFloat()
            setColor(bgColor)
            setStroke(dpToPx(1), Color.argb(90, 255, 255, 255))
        }
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            appContext.resources.displayMetrics,
        ).toInt()

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        const val WINDOW_TITLE = "MuseBridgeStopPill"
        private val COLOR_ACTIVE = Color.rgb(198, 40, 40)
        private val COLOR_IDLE = Color.rgb(239, 108, 0)
        private val COLOR_LOCKED = Color.rgb(30, 142, 62)
    }
}
