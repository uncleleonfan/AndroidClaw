package com.androidclaw.execution.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import com.androidclaw.execution.api.DeviceExecutionEngine
import com.androidclaw.execution.api.ExecutionState

/** 悬浮球：停止/暂停/继续。无悬浮窗权限时静默降级，由通知栏与应用内按钮承担急停。 */
class FloatingBallController(
    private val context: Context,
    private val engine: DeviceExecutionEngine,
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var container: LinearLayout? = null

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f

    fun show() {
        if (!Settings.canDrawOverlays(context) || windowManager == null || container != null) return

        val ball = Button(context).apply {
            text = "爪"
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC3F51B5"))
            alpha = 0.9f
        }

        val stopButton = Button(context).apply {
            text = "停止"
            setBackgroundColor(Color.parseColor("#DDC62828"))
            setTextColor(Color.WHITE)
            setOnClickListener { engine.cancel(); hide() }
        }
        val pauseButton = Button(context).apply {
            text = "暂停/继续"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#DD37474F"))
            setOnClickListener {
                if (engine.state.value.state == ExecutionState.PAUSED) engine.resume() else engine.pause()
            }
        }

        val panelView = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(stopButton)
            addView(pauseButton)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(ball)
            addView(panelView)
            setOnTouchListener { view, event ->
                val params = view.layoutParams as WindowManager.LayoutParams
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        initialTouchX = event.rawX
                        initialTouchY = event.rawY
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initialX + (event.rawX - initialTouchX).toInt()
                        params.y = initialY + (event.rawY - initialTouchY).toInt()
                        runCatching { windowManager.updateViewLayout(view, params) }
                        true
                    }
                    else -> false
                }
            }
        }
        ball.setOnClickListener {
            panelView.visibility = if (panelView.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 240
        }

        runCatching {
            windowManager.addView(root, params)
            container = root
        }
    }

    fun hide() {
        val view = container ?: return
        runCatching { windowManager?.removeView(view) }
        container = null
    }

    fun isShowing(): Boolean = container != null
}
