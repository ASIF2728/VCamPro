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
    private lateinit var zoomLabel: TextView
    private lateinit var playlistLabel: TextView
    private lateinit var preview: android.widget.ImageView
    @Volatile private var previewBusy = false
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

        root.addView(section("Playlist"))

        playlistLabel = TextView(this).apply {
            setTextColor(0xFFE8E8E8.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(playlistLabel)
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("Prev \u25C0") {
                VcamState.shiftFile(this@MainActivity, -1); updateLabels(); updatePreview()
            })
            addView(btn("Next \u25B6") {
                VcamState.shiftFile(this@MainActivity, +1); updateLabels(); updatePreview()
            })
            addView(btn("Delete current") {
                VcamState.removeAt(this@MainActivity,
                    VcamContract.mode(this@MainActivity),
                    VcamContract.index(this@MainActivity))
                updateLabels()
            })
        })

        root.addView(section("Live preview"))

        // Shows the file the feed is actually using, with the same rotation and
        // mirror applied, so the framing controls can be judged before opening
        // another app. This is a preview of the source, not a copy of the feed.
        preview = android.widget.ImageView(this).apply {
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF000000.toInt())
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(200))
        }
        root.addView(preview)
        root.addView(btn("Refresh preview") { updatePreview() })

        root.addView(section("Framing"))

        zoomLabel = TextView(this).apply { setTextColor(0xFFE8E8E8.toInt()); textSize = 13f }
        root.addView(zoomLabel)
        root.addView(android.widget.SeekBar(this).apply {
            max = 300                      // 100..400 percent
            progress = VcamContract.zoom(this@MainActivity) - 100
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, u: Boolean) {
                    VcamContract.setZoom(this@MainActivity, p + 100)
                    updateLabels()
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
            })
        })

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("RATIO: ${VcamContract.scale(this@MainActivity).uppercase()}") {
                val cur = VcamContract.scale(this@MainActivity)
                VcamContract.setScale(this@MainActivity, VcamContract.SCALES[
                    (VcamContract.SCALES.indexOf(cur) + 1) % VcamContract.SCALES.size])
                updateLabels()
            })
            addView(btn("\u2194 Mirror") {
                VcamState.toggleMirror(this@MainActivity); updateLabels(); updatePreview()
            })
            addView(btn("\u27F3 Rotate") {
                VcamState.rotate(this@MainActivity); updateLabels(); updatePreview()
            })
        })

        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(btn("\u25C0 Pan") { VcamContract.setPan(this@MainActivity,
                VcamContract.panX(this@MainActivity) - 20,
                VcamContract.panY(this@MainActivity)); updateLabels() })
            addView(btn("\u25B6 Pan") { VcamContract.setPan(this@MainActivity,
                VcamContract.panX(this@MainActivity) + 20,
                VcamContract.panY(this@MainActivity)); updateLabels() })
            addView(btn("Pan \u25B2") { VcamContract.setPan(this@MainActivity,
                VcamContract.panX(this@MainActivity),
                VcamContract.panY(this@MainActivity) - 20); updateLabels() })
            addView(btn("Pan \u25BC") { VcamContract.setPan(this@MainActivity,
                VcamContract.panX(this@MainActivity),
                VcamContract.panY(this@MainActivity) + 20); updateLabels() })
            addView(btn("Reset") { VcamContract.setPan(this@MainActivity, 0, 0); updateLabels() })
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
        updateLabels()
    }

    override fun onResume() {
        super.onResume()
        updateLabels()
        updatePreview()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun section(title: String) = TextView(this).apply {
        text = "\n$title"
        textSize = 15f
        setTextColor(0xFF35D6F0.toInt())
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun updateLabels() {
        if (::zoomLabel.isInitialized) {
            zoomLabel.text = "Zoom ${VcamContract.zoom(this)}%" +
                "   \u2022   ${VcamContract.scale(this).uppercase()}" +
                "   \u2022   pan ${VcamContract.panX(this)},${VcamContract.panY(this)}" +
                (if (VcamContract.mirror(this)) "   \u2022   mirrored" else "")
        }
        if (::playlistLabel.isInitialized) {
            val m = VcamContract.mode(this)
            val n = VcamState.countFor(this, m)
            val idx = VcamContract.index(this)
            playlistLabel.text = if (n == 0) {
                "No files in ${m.uppercase()} mode \u2014 add one above."
            } else {
                "Mode ${m.uppercase()} \u2014 ${idx + 1} of $n\n" +
                    "Now: ${VcamState.displayName(VcamState.fileAt(this, m, idx))}"
            }
        }
        refresh()
    }

    /**
     * Decodes the current file on the io thread and shows a thumbnail.
     *
     * Kept off the UI thread (a 4K still or a video's first frame takes long
     * enough to jank), and guarded so repeated taps do not queue up work.
     */
    private fun updatePreview() {
        if (previewBusy || !::preview.isInitialized) return
        previewBusy = true
        val m = VcamContract.mode(this)
        val raw = VcamState.fileAt(this, m, VcamContract.index(this))
        if (raw == null || m == VcamContract.MODE_SCREEN) {
            preview.setImageDrawable(null)
            previewBusy = false
            return
        }
        val app = this
        io.execute {
            val bmp = runCatching {
                val uri = Uri.parse(raw)
                if (m == VcamContract.MODE_IMAGE) {
                    app.contentResolver.openInputStream(uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it)
                    }
                } else {
                    val mmr = android.media.MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(app, uri)
                        mmr.getFrameAtTime(0)
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
            }.getOrNull()

            // Apply the same framing the feed applies, so the preview is honest.
            val framed = bmp?.let { src ->
                val rot = VcamContract.rotation(app)
                val mirror = VcamContract.mirror(app)
                runCatching {
                    val mtx = android.graphics.Matrix()
                    if (rot != 0) mtx.postRotate(rot.toFloat())
                    if (mirror) mtx.postScale(-1f, 1f)
                    if (mtx.isIdentity) src else
                        android.graphics.Bitmap.createBitmap(
                            src, 0, 0, src.width, src.height, mtx, true)
                }.getOrDefault(src)
            }

            runOnUiThread {
                if (!isFinishing && !app.isDestroyed) {
                    if (framed != null) preview.setImageBitmap(framed)
                    else preview.setImageDrawable(null)
                }
                previewBusy = false
            }
        }
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setOnClickListener { onClick() }
    }

    /**
     * Status only. Updates from the service's 500 ms label tick arrive through
     * this method, and a blocking device probe on every call would open the
     * camera node continuously — so the probe is skipped while it is running.
     */
    @Volatile private var probing = false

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
        if (probing) return
        probing = true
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
            runOnUiThread {
                if (!isFinishing) deviceStatus.text = text
                probing = false
            }
        }
    }
}
