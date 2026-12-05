package com.example.loopcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.loopcam.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var adapter: ClipAdapter
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private val fpsOptions = listOf(15, 24, 30, 60)

    private val tick = object : Runnable {
        override fun run() {
            ThemeHelper.apply(this@MainActivity) // auto dark/light switch by time
            refresh(cleanup = false)
            ui.postDelayed(this, 15_000)
        }
    }
    private val stateListener: () -> Unit = { refresh(cleanup = false) }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (has(Manifest.permission.CAMERA) && has(Manifest.permission.RECORD_AUDIO)) {
                if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) {
                    toast(R.string.notif_denied)
                }
                launchService()
            } else {
                toast(R.string.perm_needed)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.apply(this)
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, b.root).isAppearanceLightStatusBars = !night

        setupSettings()

        adapter = ClipAdapter(::playClip, ::toggleImportant, ::confirmDelete)
        b.rvClips.layoutManager = LinearLayoutManager(this)
        b.rvClips.adapter = adapter

        b.btnStart.setOnClickListener { onStartClicked() }
        b.btnStop.setOnClickListener {
            if (RecordingState.isRunning) {
                startService(
                    Intent(this, RecordingService::class.java)
                        .setAction(RecordingService.ACTION_STOP)
                )
            }
        }
        b.btnRefresh.setOnClickListener { refresh(cleanup = true) }
        b.btnMark.setOnClickListener {
            if (!RecordingState.isRunning || RecordingState.currentFile == null) {
                toast(R.string.mark_none)
            } else {
                startService(
                    Intent(this, RecordingService::class.java)
                        .setAction(RecordingService.ACTION_MARK)
                )
                toast(R.string.mark_ok)
            }
        }
        b.btnTheme.setOnClickListener {
            val next = when (Prefs.theme(this)) {
                "auto" -> "light"
                "light" -> "dark"
                else -> "auto"
            }
            Prefs.setTheme(this, next)
            toast(
                when (next) {
                    "light" -> R.string.theme_light
                    "dark" -> R.string.theme_dark
                    else -> R.string.theme_auto
                }
            )
            ThemeHelper.apply(this)
        }
    }

    private fun setupSettings() {
        // Load saved values first, attach watchers after (so loading doesn't re-save).
        b.etSegment.setText(Prefs.segmentMinutes(this).toString())
        b.etDays.setText(Prefs.keepDays(this).toString())
        b.etMaxGb.setText(trimNum(Prefs.maxGb(this)))
        b.etBitrate.setText(trimNum(Prefs.bitrateMbps(this)))
        b.cbLandscape.isChecked = Prefs.landscape(this)

        val resKeys = resources.getStringArray(R.array.resolution_keys)
        val resLabels = resources.getStringArray(R.array.resolution_labels)
        b.acRes.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, resLabels))
        val resIdx = resKeys.indexOf(Prefs.quality(this)).let { if (it < 0) 2 else it }
        b.acRes.setText(resLabels[resIdx], false)
        b.acRes.setOnItemClickListener { _, _, pos, _ -> Prefs.setQuality(this, resKeys[pos]) }

        val fpsLabels = fpsOptions.map { "$it fps" }
        b.acFps.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, fpsLabels))
        val fpsIdx = fpsOptions.indexOf(Prefs.fps(this)).let { if (it < 0) 2 else it }
        b.acFps.setText(fpsLabels[fpsIdx], false)
        b.acFps.setOnItemClickListener { _, _, pos, _ -> Prefs.setFps(this, fpsOptions[pos]) }

        b.etSegment.doAfterTextChanged {
            it?.toString()?.toIntOrNull()?.takeIf { v -> v > 0 }
                ?.let { v -> Prefs.setSegmentMinutes(this, v) }
            updateEstimate()
        }
        b.etDays.doAfterTextChanged {
            it?.toString()?.toIntOrNull()?.takeIf { v -> v > 0 }
                ?.let { v -> Prefs.setKeepDays(this, v) }
        }
        b.etMaxGb.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v > 0f }
                ?.let { v -> Prefs.setMaxGb(this, v) }
        }
        b.etBitrate.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v in 0.1f..60f }
                ?.let { v -> Prefs.setBitrateMbps(this, v) }
            updateEstimate()
        }
        b.cbLandscape.setOnCheckedChangeListener { _, checked -> Prefs.setLandscape(this, checked) }

        b.settingsHeader.setOnClickListener {
            val show = b.settingsBody.visibility != View.VISIBLE
            b.settingsBody.visibility = if (show) View.VISIBLE else View.GONE
            b.ivChevron.animate().rotation(if (show) 180f else 0f).setDuration(150).start()
        }
        updateEstimate()
    }

    private fun trimNum(v: Float): String =
        if (v % 1f == 0f) v.toInt().toString() else v.toString()

    private fun updateEstimate() {
        val mbps = Prefs.bitrateMbps(this)
        val seg = Prefs.segmentMinutes(this)
        val gbPerHour = (mbps + 0.13f) * 3600f / 8f / 1000f // video + ~128 kbps audio
        val gbPerClip = gbPerHour * seg / 60f
        b.tvEstimate.text = getString(R.string.estimate, gbPerHour, gbPerClip)
    }

    override fun onResume() {
        super.onResume()
        RecordingState.addListener(stateListener)
        refresh(cleanup = true) // cleanup whenever the app opens
        ui.postDelayed(tick, 15_000)
    }

    override fun onPause() {
        super.onPause()
        RecordingState.removeListener(stateListener)
        ui.removeCallbacks(tick)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    // ---------- permissions / service ----------

    private fun has(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun onStartClicked() {
        if (RecordingState.isRunning) return
        val needed = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter { !has(it) }
        if (missing.isEmpty()) launchService() else permLauncher.launch(missing.toTypedArray())
    }

    private fun launchService() {
        ContextCompat.startForegroundService(
            this,
            Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_START)
        )
    }

    // ---------- list ----------

    private fun refresh(cleanup: Boolean) {
        if (io.isShutdown) return
        io.execute {
            if (cleanup) ClipStorage.cleanup(this)
            val clips = ClipStorage.listClips(this)
            runOnUiThread {
                if (!isDestroyed) {
                    adapter.submit(clips, force = cleanup)
                    b.tvEmpty.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
                    updateStatus()
                }
            }
        }
    }

    private fun updateStatus() {
        val running = RecordingState.isRunning
        b.tvStatus.text = getString(if (running) R.string.status_recording else R.string.status_idle)
        b.tvStatusSub.text = if (running)
            (RecordingState.currentFile?.name ?: getString(R.string.notif_starting))
        else getString(R.string.status_idle_sub)
        b.cardStatus.setCardBackgroundColor(
            ContextCompat.getColor(this, if (running) R.color.status_rec_bg else R.color.status_idle_bg)
        )
        b.statusDot.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (running) R.color.rec_red else R.color.md_outline)
        )
        b.btnStart.isEnabled = !running
        b.btnStop.isEnabled = running
        b.btnMark.isEnabled = running
    }

    private fun toggleImportant(c: Clip) {
        io.execute {
            if (c.important) ClipStorage.unmarkImportant(this, c.file)
            else ClipStorage.markImportant(this, c.file)
            refresh(cleanup = false)
        }
    }

    private fun confirmDelete(c: Clip) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(c.file.name)
            .setPositiveButton(R.string.delete_yes) { _, _ ->
                io.execute {
                    if (c.file.absolutePath != RecordingState.currentFile?.absolutePath) {
                        c.file.delete()
                    }
                    refresh(cleanup = false)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun playClip(c: Clip) {
        val view = layoutInflater.inflate(R.layout.dialog_player, null)
        val vv = view.findViewById<VideoView>(R.id.videoView)
        val mc = MediaController(this)
        mc.setAnchorView(vv)
        vv.setMediaController(mc)
        vv.setOnPreparedListener { vv.start() }
        vv.setOnErrorListener { _, _, _ ->
            toast(R.string.play_error)
            true
        }
        vv.setVideoURI(Uri.fromFile(c.file))
        MaterialAlertDialogBuilder(this)
            .setTitle(c.file.name)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .setOnDismissListener { vv.stopPlayback() }
            .show()
    }

    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_LONG).show()
}
