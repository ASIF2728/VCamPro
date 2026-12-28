package com.vcampro

import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.vcampro.feed.V4l2Sink
import java.util.concurrent.Executors

/**
 * Setup screen: overlay permission, source files, screen consent, and start/stop
 * of the floating controller. Every row shows its own status so a missing
 * prerequisite is visible instead of silently producing a blank feed.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var deviceStatus: TextView
    private val io = Executors.newSingleThreadExecutor()

    private val pickVideo = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { addFile(VcamContract.MODE_VIDEO, it) } }

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { addFile(VcamContract.MODE_IMAGE, it) } }

    private val screenConsent = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == RESULT_OK && data != null) {
            // Only an Activity may obtain this consent; hand it to the service.
            VcamService.engine?.setScreenConsent(res.resultCode, data)
            runCatching {
                startService(Intent(this, VcamService::class.java).apply {
                    action = VcamService.ACTION_SCREEN_CONSENT
                    putExtra(VcamService.EXTRA_RESULT_CODE, res.resultCode)
                    putExtra(VcamService.EXTRA_RESULT_DATA, data)
                })
            }
            refresh()
        }
    }

    private fun addFile(mode: String, uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        VcamState.setFile(this, mode, VcamState.countFor(this, mode), uri)
        refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
            setTextColor(0xFF35D6F0.toInt())
        })

        status = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFE8E8E8.toInt())
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(status)

        deviceStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFFFC46B.toInt())
            setPadding(0, 0, 0, dp(14))
        }
        root.addView(deviceStatus)

        root.addView(btn("1. Overlay permission") {
            startActivity(Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        })
        root.addView(btn("2. Add video") { pickVideo.launch(arrayOf("video/*")) })
        root.addView(btn("3. Add image") { pickImage.launch(arrayOf("image/*")) })
        root.addView(btn("4. Clear video list") {
            VcamState.clearMode(this, VcamContract.MODE_VIDEO); refresh()
        })
        root.addView(btn("5. Screen consent (screen mode)") {
            val mgr = getSystemService(MediaProjectionManager::class.java)
            screenConsent.launch(mgr.createScreenCaptureIntent())
        })
        root.addView(btn("Start floating controls") {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            startForegroundService(Intent(this, VcamService::class.java))
            status.postDelayed({ refresh() }, 700)
        })
        root.addView(btn("Stop") {
            stopService(Intent(this, VcamService::class.java))
            status.postDelayed({ refresh() }, 500)
        })

        root.addView(TextView(this).apply {
            text = "\nRequires root + Magisk. The module creates /dev/video42, which " +
                "Android then exposes as a camera to every app.\n\n" +
                "Android 10\u201316. The kernel module must match this phone's kernel."
            textSize = 11f
            setTextColor(0xFF8A8F98.toInt())
            setPadding(0, dp(16), 0, 0)
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF0B0D10.toInt())
            addView(root)
        })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setOnClickListener { onClick() }
    }

    private fun refresh() {
        val overlay = Settings.canDrawOverlays(this)
        val v = VcamState.countFor(this, VcamContract.MODE_VIDEO)
        val i = VcamState.countFor(this, VcamContract.MODE_IMAGE)
        status.text = buildString {
            append(if (overlay) "\u2713 overlay ok" else "\u2717 grant overlay permission")
            append("   \u2022   videos: $v   \u2022   images: $i")
        }
        // Opening the device touches SELinux and the kernel module, so keep it
        // off the UI thread: a blocking open() must not freeze the screen.
        deviceStatus.text = "checking ${V4l2Sink.DEFAULT_DEVICE}\u2026"
        io.execute {
            val sink = V4l2Sink()
            val exists = runCatching { sink.deviceExists() }.getOrDefault(false)
            val opened = runCatching { sink.open(V4l2Sink.DEFAULT_DEVICE, 1280, 720) }
                .getOrDefault(false)
            sink.close()
            val text = when {
                opened -> "\u2713 ${V4l2Sink.DEFAULT_DEVICE} ready"
                exists -> "\u26A0 ${V4l2Sink.DEFAULT_DEVICE} exists but cannot open\n" +
                    "   apply magisk/sepolicy.rule, then reboot"
                else -> "\u2717 ${V4l2Sink.DEFAULT_DEVICE} missing\n" +
                    "   install the Magisk module (needs a matching v4l2loopback.ko)"
            }
            runOnUiThread { if (!isFinishing) deviceStatus.text = text }
        }
    }
}
