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
import android.widget.AutoCompleteTextView
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.loopcam.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var adapter: ClipAdapter
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    companion object {
        const val EXTRA_AUTOSTART = "autostart"
    }

    private val fpsOptions = listOf(15, 24, 30, 60)
    private var autoStartPending = false
    private val preview = Preview.Builder().build()

    private val tick = object : Runnable {
        override fun run() {
            ThemeHelper.apply(this@MainActivity) // auto dark/light switch by time
            refresh(cleanup = false)
            ui.postDelayed(this, 15_000)
        }
    }
    private val stateListener: () -> Unit = {
        refresh(cleanup = false)
        bindPreview()
    }

    private val previewPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { bindPreview() }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (has(Manifest.permission.CAMERA) && has(Manifest.permission.RECORD_AUDIO)) {
                if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)) {
                    toast(R.string.notif_denied)
                }
                if (Prefs.gps(this) && !has(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    toast(R.string.gps_denied)
                }
                launchService()
            } else {
                toast(R.string.perm_needed)
            }
        }

    private var pendingSave: Clip? = null
    private val storageLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val c = pendingSave
            pendingSave = null
            if (granted && c != null) doSave(c) else toast(R.string.save_perm_needed)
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
        handleIntent(intent)

        adapter = ClipAdapter(::playClip, ::saveClip, ::toggleImportant, ::confirmDelete)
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_AUTOSTART, false) == true) {
            i.removeExtra(EXTRA_AUTOSTART)
            autoStartPending = true
            ui.post { onStartClicked() } // from the tile or widget
        }
    }

    // ---------- camera preview (only while not recording) ----------

    private fun bindPreview() {
        if (isDestroyed) return
        val running = RecordingState.isRunning
        b.tvPreviewMsg.visibility = if (running) View.VISIBLE else View.GONE
        b.tvPreviewMsg.setText(R.string.preview_off)
        if (running) return
        if (!has(Manifest.permission.CAMERA)) {
            b.tvPreviewMsg.visibility = View.VISIBLE
            b.tvPreviewMsg.setText(R.string.preview_perm)
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                if (isDestroyed || RecordingState.isRunning) return@addListener
                val provider = future.get()
                preview.setSurfaceProvider(b.previewView.surfaceProvider)
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview)
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun setupSettings() {
        // Load saved values first, attach watchers after (so loading doesn't re-save).
        b.etSegVal.setText(trimNum(Prefs.segmentValue(this)))
        b.etKeepVal.setText(trimNum(Prefs.keepValue(this)))
        b.etMaxVal.setText(trimNum(Prefs.maxValue(this)))
        b.etBitrate.setText(trimNum(Prefs.bitrateMbps(this)))
        b.cbLandscape.isChecked = Prefs.landscape(this)

        setupUnit(b.acSegUnit, R.array.unit_seg_labels, listOf("min", "hr"), Prefs.segmentUnit(this)) {
            Prefs.setSegmentUnit(this, it); updateEstimate()
        }
        setupUnit(b.acKeepUnit, R.array.unit_keep_labels, listOf("hr", "day"), Prefs.keepUnit(this)) {
            Prefs.setKeepUnit(this, it)
        }
        setupUnit(b.acMaxUnit, R.array.unit_max_labels, listOf("mb", "gb"), Prefs.maxUnit(this)) {
            Prefs.setMaxUnit(this, it)
        }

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

        b.etSegVal.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v > 0f }
                ?.let { v -> Prefs.setSegmentValue(this, v) }
            updateEstimate()
        }
        b.etKeepVal.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v > 0f }
                ?.let { v -> Prefs.setKeepValue(this, v) }
        }
        b.etMaxVal.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v > 0f }
                ?.let { v -> Prefs.setMaxValue(this, v) }
        }
        b.etBitrate.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v in 0.1f..60f }
                ?.let { v -> Prefs.setBitrateMbps(this, v) }
            updateEstimate()
        }
        b.cbLandscape.setOnCheckedChangeListener { _, checked -> Prefs.setLandscape(this, checked) }

        val dualSupported = DualCam.isSupported(this)
        if (dualSupported) {
            b.swDual.isChecked = Prefs.dualCam(this)
            b.tvDualNote.setText(R.string.dual_note)
        } else {
            b.swDual.isChecked = false
            b.swDual.isEnabled = false
            b.tvDualNote.setText(R.string.dual_unsupported)
        }
        b.swStamp.isChecked = Prefs.timestamp(this)
        b.swStamp.setOnCheckedChangeListener { _, checked -> Prefs.setTimestamp(this, checked) }
        b.swStab.isChecked = Prefs.stabilize(this)
        b.swStab.setOnCheckedChangeListener { _, checked -> Prefs.setStabilize(this, checked) }
        b.swGps.isChecked = Prefs.gps(this)
        b.swGps.setOnCheckedChangeListener { _, checked -> Prefs.setGps(this, checked) }
        b.swDual.setOnCheckedChangeListener { _, checked -> Prefs.setDualCam(this, checked) }

        b.settingsHeader.setOnClickListener {
            val show = b.settingsBody.visibility != View.VISIBLE
            b.settingsBody.visibility = if (show) View.VISIBLE else View.GONE
            b.ivChevron.animate().rotation(if (show) 180f else 0f).setDuration(150).start()
        }
        updateEstimate()
    }

    private fun setupUnit(
        view: AutoCompleteTextView, labelsRes: Int, keys: List<String>,
        current: String, onPick: (String) -> Unit
    ) {
        val labels = resources.getStringArray(labelsRes)
        view.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, labels))
        view.setText(labels[keys.indexOf(current).let { if (it < 0) 0 else it }], false)
        view.setOnItemClickListener { _, _, pos, _ -> onPick(keys[pos]) }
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
        if (!has(Manifest.permission.CAMERA) && !autoStartPending) {
            previewPermLauncher.launch(Manifest.permission.CAMERA)
        } else {
            bindPreview()
        }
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
            if (Prefs.gps(this@MainActivity)) add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter { !has(it) }
        if (missing.isEmpty()) launchService() else permLauncher.launch(missing.toTypedArray())
    }

    private fun launchService() {
        if (autoStartPending) {
            // Started from the tile or widget: go back to what you were doing.
            autoStartPending = false
            ui.postDelayed({ moveTaskToBack(true) }, 900)
        }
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
                        ClipStorage.deleteClip(c)
                    }
                    refresh(cleanup = false)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveClip(c: Clip) {
        if (Build.VERSION.SDK_INT < 29 &&
            !has(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ) {
            pendingSave = c
            storageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        doSave(c)
    }

    private fun doSave(c: Clip) {
        toast(R.string.saving)
        io.execute {
            val files = listOfNotNull(c.file, c.front)
            val ok = files.count { Export.saveToGallery(this, it) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (ok == files.size) toast(R.string.saved_ok) else toast(R.string.saved_fail)
            }
        }
    }

    private fun playClip(c: Clip) {
        val view = layoutInflater.inflate(R.layout.dialog_player, null)
        val vv = view.findViewById<VideoView>(R.id.videoView)
        val pip = view.findViewById<VideoView>(R.id.videoViewFront)
        val pipBox = view.findViewById<View>(R.id.pipBox)
        val mc = MediaController(this)
        mc.setAnchorView(vv)
        vv.setMediaController(mc)
        vv.setOnPreparedListener { vv.start() }
        vv.setOnErrorListener { _, _, _ ->
            toast(R.string.play_error)
            true
        }
        vv.setVideoURI(Uri.fromFile(c.file))

        val syncHandler = Handler(Looper.getMainLooper())
        val syncer = object : Runnable {
            override fun run() {
                try {
                    val d = pip.duration
                    if (d > 0 && vv.currentPosition < d - 300) {
                        if (vv.isPlaying && !pip.isPlaying) pip.start()
                        else if (!vv.isPlaying && pip.isPlaying) pip.pause()
                        if (abs(pip.currentPosition - vv.currentPosition) > 500) {
                            pip.seekTo(vv.currentPosition)
                        }
                    } else if (pip.isPlaying) {
                        pip.pause()
                    }
                } catch (_: Exception) {
                }
                syncHandler.postDelayed(this, 500)
            }
        }
        if (c.front != null) {
            pipBox.visibility = View.VISIBLE
            pip.setOnPreparedListener { it.setVolume(0f, 0f) }
            pip.setOnErrorListener { _, _, _ ->
                pipBox.visibility = View.GONE
                true
            }
            pip.setVideoURI(Uri.fromFile(c.front))
            syncHandler.postDelayed(syncer, 500)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(c.file.name)
            .setView(view)
            .setPositiveButton(R.string.close, null)
            .setOnDismissListener {
                syncHandler.removeCallbacks(syncer)
                vv.stopPlayback()
                pip.stopPlayback()
            }
            .show()
    }

    private fun toast(resId: Int) = Toast.makeText(this, resId, Toast.LENGTH_LONG).show()
}
