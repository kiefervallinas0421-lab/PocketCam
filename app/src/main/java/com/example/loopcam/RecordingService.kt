package com.example.loopcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.util.Range
import android.view.Surface
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class RecordingService : LifecycleService() {

    companion object {
        const val ACTION_START = "com.example.loopcam.START"
        const val ACTION_STOP = "com.example.loopcam.STOP"
        const val ACTION_MARK = "com.example.loopcam.MARK"
        private const val CHANNEL_ID = "pocketcam_recording"
        private const val NOTIF_ID = 1001
        private const val TAG = "RecordingService"
    }

    /** One recorded segment: main (back) file and an optional front camera file. */
    private class Segment(val back: File, val front: File?) {
        var backRec: Recording? = null
        var frontRec: Recording? = null
        var backDone = false
        var frontDone = front == null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var cameraProvider: ProcessCameraProvider? = null
    private var backCapture: VideoCapture<Recorder>? = null
    private var frontCapture: VideoCapture<Recorder>? = null
    private var segment: Segment? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var started = false
    private var stopRequested = false
    private var destroyed = false
    private var failures = 0

    private val segmentEnd = Runnable { stopRecordings() }

    override fun onCreate() {
        super.onCreate()
        val ch = NotificationChannel(
            CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW
        )
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_START -> if (!started) beginRecordingSession()
            ACTION_STOP -> {
                if (!started) {
                    stopSelf()
                } else {
                    stopRequested = true
                    handler.removeCallbacks(segmentEnd)
                    if (segment?.backRec != null) stopRecordings() else shutdown()
                }
            }
            ACTION_MARK -> {
                if (!started) {
                    stopSelf()
                } else if (segment?.backRec != null) {
                    RecordingState.markImportant = true
                    updateNotification()
                    RecordingState.notifyChanged()
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun stopRecordings() {
        try {
            segment?.backRec?.stop()
            segment?.frontRec?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "stopRecordings", e)
        }
    }

    private fun beginRecordingSession() {
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start foreground", e)
            stopSelf()
            return
        }
        started = true
        RecordingState.isRunning = true
        RecordingState.notifyChanged()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCam:recording").apply {
            setReferenceCounted(false)
            acquire()
        }
        bindCameraAndRecord()
    }

    private fun qualitySelector(q: Quality): QualitySelector =
        if (q == Quality.LOWEST) QualitySelector.from(Quality.LOWEST)
        else QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q))

    private fun bindCameraAndRecord() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider

                val wantDual = Prefs.dualCam(this) && DualCam.isSupported(this)
                var quality = when (Prefs.quality(this)) {
                    "lowest" -> Quality.LOWEST
                    "sd" -> Quality.SD
                    "fhd" -> Quality.FHD
                    "uhd" -> Quality.UHD
                    else -> Quality.HD
                }
                // Two cameras at once is limited to 720p by most phones.
                if (wantDual && (quality == Quality.FHD || quality == Quality.UHD)) {
                    quality = Quality.HD
                }
                val bitrate = (Prefs.bitrateMbps(this) * 1_000_000f).toInt()
                val rotation =
                    if (Prefs.landscape(this)) Surface.ROTATION_90 else Surface.ROTATION_0
                val fps = Prefs.fps(this)

                fun newBack(): VideoCapture<Recorder> {
                    val recorder = Recorder.Builder()
                        .setQualitySelector(qualitySelector(quality))
                        .setTargetVideoEncodingBitRate(bitrate)
                        .build()
                    return VideoCapture.Builder(recorder)
                        .setTargetRotation(rotation)
                        .setTargetFrameRate(Range(fps, fps))
                        .build()
                }

                fun newFront(): VideoCapture<Recorder> {
                    val recorder = Recorder.Builder()
                        .setQualitySelector(qualitySelector(quality))
                        .setTargetVideoEncodingBitRate((bitrate / 2).coerceAtLeast(500_000))
                        .build()
                    return VideoCapture.Builder(recorder)
                        .setTargetRotation(rotation)
                        .build()
                }

                provider.unbindAll()
                var dualOk = false
                if (wantDual && Build.VERSION.SDK_INT >= 30) {
                    try {
                        val bc = newBack()
                        val fc = newFront()
                        provider.bindToLifecycle(
                            listOf(
                                ConcurrentCamera.SingleCameraConfig(
                                    CameraSelector.DEFAULT_BACK_CAMERA,
                                    UseCaseGroup.Builder().addUseCase(bc).build(), this
                                ),
                                ConcurrentCamera.SingleCameraConfig(
                                    CameraSelector.DEFAULT_FRONT_CAMERA,
                                    UseCaseGroup.Builder().addUseCase(fc).build(), this
                                )
                            )
                        )
                        backCapture = bc
                        frontCapture = fc
                        dualOk = true
                    } catch (e: Exception) {
                        Log.w(TAG, "Dual camera failed, using back camera only", e)
                        provider.unbindAll()
                        Toast.makeText(this, R.string.dual_failed, Toast.LENGTH_LONG).show()
                    }
                }
                if (!dualOk) {
                    val bc = newBack()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, bc)
                    backCapture = bc
                    frontCapture = null
                }
                startSegment()
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                shutdown()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("MissingPermission")
    private fun startSegment() {
        if (stopRequested || destroyed) {
            shutdown()
            return
        }
        val bc = backCapture
        if (bc == null) {
            shutdown()
            return
        }

        // Cleanup at the start of every segment (nothing is being recorded right now).
        ClipStorage.cleanup(this)

        val base = "clip_" + SimpleDateFormat(ClipStorage.NAME_FORMAT, Locale.US).format(Date())
        val backFile = File(ClipStorage.loopDir(this), "$base.mp4")
        val fc = frontCapture
        val frontFile = if (fc != null) ClipStorage.frontOf(backFile) else null
        val seg = Segment(backFile, frontFile)
        segment = seg
        RecordingState.currentFile = backFile
        RecordingState.currentFrontFile = frontFile
        val exec = ContextCompat.getMainExecutor(this)

        try {
            var pb = bc.output.prepareRecording(this, FileOutputOptions.Builder(backFile).build())
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                pb = pb.withAudioEnabled() // only the main recording has audio
            }
            seg.backRec = pb.start(exec) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    if (event.hasError()) Log.w(TAG, "Back finalize error ${event.error}", event.cause)
                    seg.backDone = true
                    finishSegment(seg)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Start recording failed", e)
            segment = null
            RecordingState.currentFile = null
            RecordingState.currentFrontFile = null
            failures++
            if (failures >= 3) shutdown() else handler.postDelayed({ startSegment() }, 2000)
            return
        }

        if (fc != null && frontFile != null) {
            try {
                seg.frontRec = fc.output
                    .prepareRecording(this, FileOutputOptions.Builder(frontFile).build())
                    .start(exec) { event ->
                        if (event is VideoRecordEvent.Finalize) {
                            if (event.hasError()) Log.w(TAG, "Front finalize error ${event.error}", event.cause)
                            seg.frontDone = true
                            finishSegment(seg)
                        }
                    }
            } catch (e: Exception) {
                Log.w(TAG, "Front recording failed to start", e)
                seg.frontDone = true
            }
        }

        handler.postDelayed(segmentEnd, Prefs.segmentMinutes(this) * 60_000L)
        updateNotification()
        RecordingState.notifyChanged()
    }

    private fun finishSegment(seg: Segment) {
        if (!(seg.backDone && seg.frontDone)) return
        handler.removeCallbacks(segmentEnd)

        var ok = true
        if (!seg.back.exists() || seg.back.length() < 1024) {
            seg.back.delete()
            ok = false
        }
        seg.front?.let { if (it.exists() && (it.length() < 1024 || !ok)) it.delete() }
        if (ok && RecordingState.markImportant) {
            ClipStorage.markImportant(this, seg.back)
        }
        RecordingState.markImportant = false
        segment = null
        RecordingState.currentFile = null
        RecordingState.currentFrontFile = null
        RecordingState.notifyChanged()

        failures = if (ok) 0 else failures + 1
        when {
            stopRequested || destroyed || failures >= 3 -> shutdown()
            ok -> startSegment()
            else -> handler.postDelayed({ startSegment() }, 2000)
        }
    }

    private fun shutdown() {
        if (destroyed) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun updateNotification() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val file = segment?.back?.name
        val text = when {
            file == null -> getString(R.string.notif_starting)
            RecordingState.markImportant -> getString(R.string.notif_text_important, file)
            else -> getString(R.string.notif_text, file)
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP), flags
        )
        val mark = PendingIntent.getService(
            this, 2,
            Intent(this, RecordingService::class.java).setAction(ACTION_MARK), flags
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rec)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_mark), mark)
            .addAction(0, getString(R.string.notif_stop), stop)
            .build()
    }

    override fun onDestroy() {
        destroyed = true
        stopRequested = true
        handler.removeCallbacksAndMessages(null)
        stopRecordings()
        segment = null
        cameraProvider?.unbindAll()
        wakeLock?.let { if (it.isHeld) it.release() }
        RecordingState.isRunning = false
        RecordingState.currentFile = null
        RecordingState.currentFrontFile = null
        RecordingState.notifyChanged()
        super.onDestroy()
    }
}
