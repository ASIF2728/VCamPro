package com.vcampro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.vcampro.feed.FeedEngine

/**
 * Foreground service owning the feed and the floating control panel.
 *
 * The panel is the control surface: arrows change the file, MODE cycles
 * video/image/screen, and mirror / rotate / collapse are one tap away from any
 * app, which is the point of a virtual camera.
 */
class VcamService : Service() {

    companion object {
        const val ACTION_SCREEN_CONSENT = "com.vcampro.SCREEN_CONSENT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var engine: FeedEngine? = null
            private set
    }

    private lateinit var wm: WindowManager
    private lateinit var panel: LinearLayout
    private lateinit var status: TextView
    private var collapsed = false
    @Volatile private var destroyed = false
    private val feed by lazy { FeedEngine(this) }

    /** True once screen capture consent arrived, so the FGS may declare it. */
    private var projectionReady = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.let {
            if (it.action == ACTION_SCREEN_CONSENT) {
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    it.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    it.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val code = it.getIntExtra(EXTRA_RESULT_CODE, 0)
                if (data != null) {
                    // Android 14+ refuses getMediaProjection() unless a foreground
                    // service already declares the mediaProjection type, so the
                    // type is upgraded before the engine ever touches it.
                    projectionReady = true
                    startForegroundCompat()
                    feed.setScreenConsent(code, data)
                }
            }
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
        startForegroundCompat()
        VcamContract.setEnabled(this, true)
        engine = feed
        addPanel()
        feed.start()
        tickStatus()
    }

    /**
     * SPECIAL_USE exists only from API 34; passing it on Android 10-13 makes the
     * platform reject the call and kill the service.
     */
    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 34) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (projectionReady) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(1, buildNotification(), type)
        } else {
            startForeground(1, buildNotification())
        }
    }

    private fun createChannel() {
        val ch = NotificationChannel("vcam", "Virtual Camera", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification =
        Notification.Builder(this, "vcam")
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Virtual camera running")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun tickStatus() {
        status.postDelayed({
            if (!destroyed) {
                val err = feed.lastError
                status.text = if (err != null) "OFFLINE" else {
                    val m = VcamContract.mode(this)
                    val idx = VcamContract.index(this)
                    val n = VcamState.countFor(this, m).coerceAtLeast(1)
                    "${label(m)} ${idx + 1}/$n"
                }
                tickStatus()
            }
        }, 500)
    }

    private fun label(m: String) = when (m) {
        VcamContract.MODE_IMAGE -> "IMG"
        VcamContract.MODE_SCREEN -> "SCR"
        else -> "VID"
    }

    private fun addPanel() {
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#E6101010"))
                setStroke(dp(1), Color.parseColor("#40FFFFFF"))
            }
        }

        val handle = TextView(this).apply {
            text = "\u22EE\u22EE"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(dp(6), 0, dp(8), 0)
        }
        status = TextView(this).apply {
            text = "VID"
            textSize = 11f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            setPadding(dp(4), 0, dp(8), 0)
        }

        panel.addView(handle)
        panel.addView(status)
        panel.addView(mkBtn("\u25C0") { VcamState.shiftFile(this, -1) })
        panel.addView(mkBtn("\u25B6") { VcamState.shiftFile(this, +1) })
        panel.addView(mkBtn("MODE") { VcamState.cycleMode(this) })
        panel.addView(mkBtn("\u2194") { VcamState.toggleMirror(this) })
        panel.addView(mkBtn("\u27F3") { VcamState.rotate(this) })
        panel.addView(mkBtn("\u2715") { collapsed = !collapsed; updateCollapsed() })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12); y = dp(120)
        }

        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = lp.x; startY = lp.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - downX).toInt()
                    lp.y = startY + (e.rawY - downY).toInt()
                    runCatching { wm.updateViewLayout(panel, lp) }
                    true
                }
                else -> false
            }
        }

        if (android.provider.Settings.canDrawOverlays(this)) {
            runCatching { wm.addView(panel, lp) }
        }
    }

    private fun mkBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            minWidth = 0; minimumWidth = 0
            setPadding(dp(6), dp(2), dp(6), dp(2))
            setOnClickListener { onClick() }
        }

    private fun updateCollapsed() {
        for (i in 1 until panel.childCount) {
            panel.getChildAt(i).visibility = if (collapsed) View.GONE else View.VISIBLE
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        destroyed = true
        VcamContract.setEnabled(this, false)
        engine = null
        feed.stop()
        runCatching { wm.removeView(panel) }
    }
}
