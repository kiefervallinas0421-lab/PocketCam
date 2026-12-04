package com.example.loopcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import android.os.Bundle
import androidx.core.content.ContextCompat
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

    private val tick = object : Runnable {
        override fun run() {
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
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        // Load saved settings, then attach watchers (so loading doesn't re-save).
        b.etSegment.setText(Prefs.segmentMinutes(this).toString())
        b.etDays.setText(Prefs.keepDays(this).toString())
        val gb = Prefs.maxGb(this)
        b.etMaxGb.setText(if (gb % 1f == 0f) gb.toInt().toString() else gb.toString())
        b.cbLandscape.isChecked = Prefs.landscape(this)

        b.etSegment.doAfterTextChanged {
            it?.toString()?.toIntOrNull()?.takeIf { v -> v > 0 }
                ?.let { v -> Prefs.setSegmentMinutes(this, v) }
        }
        b.etDays.doAfterTextChanged {
            it?.toString()?.toIntOrNull()?.takeIf { v -> v > 0 }
                ?.let { v -> Prefs.setKeepDays(this, v) }
        }
        b.etMaxGb.doAfterTextChanged {
            it?.toString()?.toFloatOrNull()?.takeIf { v -> v > 0f }
                ?.let { v -> Prefs.setMaxGb(this, v) }
        }
        b.cbLandscape.setOnCheckedChangeListener { _, checked -> Prefs.setLandscape(this, checked) }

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
                    updateStatus()
                }
            }
        }
    }

    private fun updateStatus() {
        val running = RecordingState.isRunning
        b.tvStatus.text = if (running)
            getString(R.string.status_recording, RecordingState.currentFile?.name ?: "…")
        else getString(R.string.status_idle)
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
