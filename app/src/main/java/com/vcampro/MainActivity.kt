package com.vcampro

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

/**
 * Controller screen, laid out the way a camera app is: a live preview at the top,
 * the active source under it, then the framing controls people actually reach for
 * (zoom, ratio, mirror, rotation, pan) and the playlist.
 *
 * A status card up top says whether the LSPosed module is really loaded — without
 * that, nothing else on this screen would have any visible effect, and silently
 * doing nothing is the worst possible feedback.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusBar: TextView
    private lateinit var deviceStatus: TextView
    private lateinit var zoomLabel: TextView
    private lateinit var playlistLabel: TextView
    private lateinit var preview: android.widget.ImageView
    private lateinit var previewBox: FrameLayout
    private lateinit var sourceName: TextView
    private lateinit var badge: TextView
    private lateinit var playBtn: TextView
    private lateinit var ratioRow: LinearLayout

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var previewBusy = false
    @Volatile private var probing = false

    private val accent = 0xFF35D6F0.toInt()
    private val ok = 0xFF4ADE80.toInt()
    private val warn = 0xFFFFB020.toInt()
    private val textMain = 0xFFE8EAED.toInt()
    private val textDim = 0xFF8A8F98.toInt()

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
            runCatching {
                startService(Intent(this, VcamService::class.java).apply {
                    action = VcamService.ACTION_SCREEN_CONSENT
                    putExtra(VcamService.EXTRA_RESULT_CODE, res.resultCode)
                    putExtra(VcamService.EXTRA_RESULT_DATA, data)
                })
            }
            refreshAll()
        }
    }

    private fun addFile(mode: String, uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        VcamState.setFile(this, mode, VcamState.countFor(this, mode), uri)
        refreshAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(28))
        }

        // --- header ---------------------------------------------------------
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(this@MainActivity).apply {
                text = "VCam"
                textSize = 26f
                setTextColor(accent)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            addView(TextView(this@MainActivity).apply {
                text = " PRO"
                textSize = 11f
                setTextColor(ok)
                setPadding(dp(8), dp(6), 0, 0)
            })
        })

        statusBar = TextView(this).apply {
            textSize = 11f
            setTextColor(textDim)
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(statusBar)

        // --- module status card ---------------------------------------------
        root.addView(card {
            addView(TextView(this@MainActivity).apply {
                text = "Virtual Camera"
                textSize = 17f
                setTextColor(textMain)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            badge = TextView(this@MainActivity).apply {
                textSize = 11f
                setPadding(dp(10), dp(4), dp(10), dp(4))
                setTextColor(Color.WHITE)
            }
            addView(badge, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            addView(TextView(this@MainActivity).apply {
                text = "When active, the apps you picked in LSPosed show this feed " +
                    "instead of the physical camera."
                textSize = 12f
                setTextColor(textDim)
                setPadding(0, dp(8), 0, 0)
            })
            deviceStatus = TextView(this@MainActivity).apply {
                textSize = 11f
                setTextColor(warn)
                setPadding(0, dp(8), 0, 0)
            }
            addView(deviceStatus)
        })

        // --- preview --------------------------------------------------------
        root.addView(section("Preview"))
        previewBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xFF000000.toInt())
                setStroke(dp(1), 0xFF1E2A2E.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(210))
        }
        preview = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT)
        }
        previewBox.addView(preview)
        playBtn = TextView(this).apply {
            text = "\u25B6"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(ok)
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                toggleCam()
                refreshAll()
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.BOTTOM).apply {
                setMargins(0, 0, dp(12), dp(12))
            }
        }
        previewBox.addView(playBtn)
        root.addView(previewBox)
        root.addView(btn("Refresh preview") { updatePreview() })

        // --- active media ---------------------------------------------------
        root.addView(section("Active media feed"))
        root.addView(card {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = "Selected source"
                    textSize = 11f
                    setTextColor(textDim)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(this@MainActivity).apply {
                    text = "LOADED"
                    textSize = 10f
                    setTextColor(ok)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    background = pill(0xFF123321.toInt(), ok)
                })
            })
            sourceName = TextView(this@MainActivity).apply {
                textSize = 14f
                setTextColor(textMain)
                setPadding(0, dp(8), 0, 0)
            }
            addView(sourceName)
        })

        // --- framing --------------------------------------------------------
        root.addView(section("Camera framing"))

        zoomLabel = TextView(this).apply { setTextColor(textMain); textSize = 12f }
        root.addView(zoomLabel)
        root.addView(SeekBar(this).apply {
            max = 300
            progress = VcamContract.zoom(this@MainActivity) - 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, u: Boolean) {
                    VcamContract.setZoom(this@MainActivity, p + 100)
                    updateLabels()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        ratioRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            VcamContract.SCALES.forEach { mode ->
                addView(segBtn(mode.uppercase(), mode) { VcamContract.setScale(this, mode); updateLabels() },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
        }
        root.addView(ratioRow)

        root.addView(row {
            addView(toggleBtn("\u2194  Mirror") {
                VcamState.toggleMirror(this@MainActivity); updateLabels(); updatePreview()
            })
            addView(toggleBtn("\u27F3  Rotate") {
                VcamState.rotate(this@MainActivity); updateLabels(); updatePreview()
            })
        })

        root.addView(section("Pan"))
        root.addView(row {
            addView(toggleBtn("\u25C0") { pan(-20, 0) })
            addView(toggleBtn("\u25B2") { pan(0, -20) })
            addView(toggleBtn("\u25BC") { pan(0, 20) })
            addView(toggleBtn("\u25B6") { pan(20, 0) })
            addView(toggleBtn("Reset") { VcamContract.setPan(this, 0, 0); updateLabels() })
        })

        // --- playlist -------------------------------------------------------
        root.addView(section("Media playlist"))
        playlistLabel = TextView(this).apply {
            setTextColor(textMain)
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        }
        root.addView(playlistLabel)
        root.addView(row {
            addView(toggleBtn("Add video") { pickVideo.launch(arrayOf("video/*")) })
            addView(toggleBtn("Add image") { pickImage.launch(arrayOf("image/*")) })
        })
        root.addView(row {
            addView(toggleBtn("\u25C0 Prev") {
                VcamState.shiftFile(this@MainActivity, -1); updateLabels(); updatePreview()
            })
            addView(toggleBtn("Next \u25B6") {
                VcamState.shiftFile(this@MainActivity, +1); updateLabels(); updatePreview()
            })
            addView(toggleBtn("Delete") {
                VcamState.removeAt(this@MainActivity,
                    VcamContract.mode(this@MainActivity),
                    VcamContract.index(this@MainActivity))
                updateLabels(); updatePreview()
            })
        })
        root.addView(row {
            addView(toggleBtn("Screen capture") {
                val mgr = getSystemService(MediaProjectionManager::class.java)
                screenConsent.launch(mgr.createScreenCaptureIntent())
            })
            addView(toggleBtn("Clear video list") {
                VcamState.clearMode(this@MainActivity, VcamContract.MODE_VIDEO)
                updateLabels(); updatePreview()
            })
        })

        root.addView(row {
            addView(toggleBtn("Start") { toggleCam() })
            addView(toggleBtn("Stop") {
                stopService(Intent(this@MainActivity, VcamService::class.java))
                previewBox.postDelayed({ refreshAll() }, 500)
            })
            if (Build.VERSION.SDK_INT >= 33) {
                addView(toggleBtn("Notifications") {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                })
            }
        })

        root.addView(TextView(this).apply {
            text = "\nWorks through LSPosed, not through /dev/video, so it does not " +
                "depend on the chipset or the kernel.\n\n" +
                "Android 10\u201316. Root + LSPosed required."
            textSize = 10f
            setTextColor(textDim)
            setPadding(0, dp(18), 0, 0)
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF0B0D10.toInt())
            addView(root)
        })
        refreshAll()
    }

    // --- helpers ------------------------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun section(title: String) = TextView(this).apply {
        text = title
        textSize = 13f
        setTextColor(accent)
        setPadding(0, dp(18), 0, dp(8))
    }

    private fun pill(fill: Int, stroke: Int) = GradientDrawable().apply {
        cornerRadius = dp(20).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    /** A rounded dark card, so sections read as separate blocks. */
    private inline fun card(build: LinearLayout.() -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF11161A.toInt())
                setStroke(dp(1), 0xFF1E2A2E.toInt())
            }
            build()
        }

    private fun row(build: LinearLayout.() -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, 0)
        build()
    }

    private fun toggleBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        minWidth = 0; minimumWidth = 0
        setTextColor(textMain)
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFF1A2228.toInt())
            setStroke(dp(1), 0xFF24303A.toInt())
        }
        layoutParams = LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(3), 0, dp(3), 0)
        }
        setOnClickListener { onClick() }
    }

    private fun segBtn(label: String, mode: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        minWidth = 0; minimumWidth = 0
        setOnClickListener { onClick() }
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        setTextColor(textMain)
        setOnClickListener { onClick() }
    }

    /** Starts or stops the service, which is the whole "virtual camera on" switch. */
    private fun toggleCam() {
        if (isRunning()) {
            stopService(Intent(this, VcamService::class.java))
        } else {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            startForegroundService(Intent(this, VcamService::class.java))
        }
        statusBar.postDelayed({ refreshAll() }, 700)
    }

    private fun isRunning(): Boolean {
        val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        return am.getRunningServices(200).any {
            it.service.className == VcamService::class.java.name
        }
    }

    private fun pan(dx: Int, dy: Int) {
        VcamContract.setPan(
            this,
            VcamContract.panX(this) + dx,
            VcamContract.panY(this) + dy)
        updateLabels()
    }

    private fun updateLabels() {
        if (::zoomLabel.isInitialized) {
            zoomLabel.text = "Zoom ${VcamContract.zoom(this)}%   " +
                "\u2022   ${VcamContract.scale(this).uppercase()}   " +
                "\u2022   pan ${VcamContract.panX(this)}, ${VcamContract.panY(this)}"
        }
        if (::ratioRow.isInitialized) {
            val cur = VcamContract.scale(this)
            for (i in 0 until ratioRow.childCount) {
                val b = ratioRow.getChildAt(i) as? Button ?: continue
                val mode = VcamContract.SCALES.getOrNull(i) ?: continue
                val on = mode == cur
                b.setTextColor(if (on) 0xFF04120A.toInt() else textDim)
                b.background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(if (on) ok else 0xFF1A2228.toInt())
                }
            }
        }
        if (::playlistLabel.isInitialized) {
            val m = VcamContract.mode(this)
            val n = VcamState.countFor(this, m)
            val idx = VcamContract.index(this)
            playlistLabel.text = if (n == 0) {
                "No files in ${m.uppercase()} mode yet."
            } else {
                "${m.uppercase()} \u2014 ${idx + 1} of $n"
            }
        }
        if (::sourceName.isInitialized) {
            val m = VcamContract.mode(this)
            sourceName.text = if (m == VcamContract.MODE_SCREEN) {
                "Screen capture"
            } else {
                VcamState.displayName(
                    VcamState.fileAt(this, m, VcamContract.index(this)))
            }
        }
        refreshAll()
    }

    /** Runs both the status refresh and the preview refresh. */
    private fun refreshAll() {
        refreshStatus()
        updatePreview()
    }

    private fun refreshStatus() {
        if (!::statusBar.isInitialized) return

        val running = isRunning()
        statusBar.text = if (running) "Service running" else "Service stopped"

        val overlay = Settings.canDrawOverlays(this)
        if (!overlay) {
            deviceStatus.text = "\u26A0 Overlay permission missing — the floating " +
                "panel cannot appear."
            deviceStatus.setTextColor(warn)
            deviceStatus.setOnClickListener {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
            }
            return
        }
        deviceStatus.setOnClickListener(null)

        if (probing) return
        probing = true
        // A run-as-root probe of LSPosed's own state would need root; instead the
        // honest signal is whether a hooked app ever connected to the feed socket.
        io.execute {
            val viewers = VcamService.engine?.clients ?: 0
            runOnUiThread {
                if (!isFinishing) {
                    if (running && viewers > 0) {
                        setBadge("Running \u2022 $viewers", 0xFF0E2A1A.toInt(), ok)
                        deviceStatus.text =
                            "\u2713 $viewers app${if (viewers == 1) "" else "s"} receiving the feed"
                        deviceStatus.setTextColor(ok)
                    } else if (running) {
                        setBadge("Waiting", 0xFF2A2410.toInt(), warn)
                        deviceStatus.text =
                            "Waiting for a scoped app. Open one of the apps you " +
                                "ticked in LSPosed, then reboot if you have not."
                        deviceStatus.setTextColor(warn)
                    } else {
                        setBadge("Idle", 0xFF1A2228.toInt(), textDim)
                        deviceStatus.text =
                            "Enable this module in LSPosed, tick the apps, reboot, " +
                                "then press Start."
                        deviceStatus.setTextColor(textDim)
                    }
                    playBtn.text = if (running) "\u23F8" else "\u25B6"
                }
                probing = false
            }
        }
    }

    private fun setBadge(text: String, fill: Int, stroke: Int) {
        if (!::badge.isInitialized) return
        badge.text = text
        badge.background = pill(fill, stroke)
        badge.setTextColor(stroke)
    }

    /**
     * Decodes the current file on the io thread and shows a thumbnail with the
     * framing applied, so the controls can be judged before opening another app.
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
                if (!app.isFinishing && !app.isDestroyed) {
                    if (framed != null) preview.setImageBitmap(framed)
                    else preview.setImageDrawable(null)
                }
                previewBusy = false
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateLabels()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }
}
