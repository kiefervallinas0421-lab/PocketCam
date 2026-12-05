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
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.util.Range
import android.view.Surface
import androidx.camera.core.CameraSelector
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

    private val handler = Handler(Looper.getMainLooper())
    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var currentFile: File? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var started = false
    private var stopRequested = false
    private var destroyed = false
    private var failures = 0

    private val segmentEnd = Runnable { recording?.stop() }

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
                    val r = recording
                    if (r != null) r.stop() else shutdown()
                }
            }
            ACTION_MARK -> {
                if (!started) {
                    stopSelf()
                } else if (recording != null) {
                    RecordingState.markImportant = true
                    updateNotification()
                    RecordingState.notifyChanged()
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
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

    private fun bindCameraAndRecord() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val quality = when (Prefs.quality(this)) {
                    "lowest" -> Quality.LOWEST
                    "sd" -> Quality.SD
                    "fhd" -> Quality.FHD
                    "uhd" -> Quality.UHD
                    else -> Quality.HD
                }
                val selector = if (quality == Quality.LOWEST) {
                    QualitySelector.from(Quality.LOWEST)
                } else {
                    QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(quality))
                }
                val bitrate = (Prefs.bitrateMbps(this) * 1_000_000f).toInt()
                val recorder = Recorder.Builder()
                    .setQualitySelector(selector)
                    .setTargetVideoEncodingBitRate(bitrate)
                    .build()
                val rotation =
                    if (Prefs.landscape(this)) Surface.ROTATION_90 else Surface.ROTATION_0
                val fps = Prefs.fps(this)
                val vc = VideoCapture.Builder(recorder)
                    .setTargetRotation(rotation)
                    .setTargetFrameRate(Range(fps, fps))
                    .build()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, vc)
                cameraProvider = provider
                videoCapture = vc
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
        val vc = videoCapture
        if (vc == null) {
            shutdown()
            return
        }

        // Cleanup at the start of every segment (nothing is being recorded right now).
        ClipStorage.cleanup(this)

        val name = "clip_" +
                SimpleDateFormat(ClipStorage.NAME_FORMAT, Locale.US).format(Date()) + ".mp4"
        val file = File(ClipStorage.loopDir(this), name)
        currentFile = file
        RecordingState.currentFile = file

        try {
            var pending = vc.output.prepareRecording(this, FileOutputOptions.Builder(file).build())
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED
            ) {
                pending = pending.withAudioEnabled()
            }
            recording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
                if (event is VideoRecordEvent.Finalize) onFinalize(event)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Start recording failed", e)
            currentFile = null
            RecordingState.currentFile = null
            failures++
            if (failures >= 3) shutdown() else handler.postDelayed({ startSegment() }, 2000)
            return
        }

        handler.postDelayed(segmentEnd, Prefs.segmentMinutes(this) * 60_000L)
        updateNotification()
        RecordingState.notifyChanged()
    }

    private fun onFinalize(event: VideoRecordEvent.Finalize) {
        handler.removeCallbacks(segmentEnd)
        recording = null
        if (event.hasError()) Log.w(TAG, "Finalize error code=${event.error}", event.cause)

        val f = currentFile
        var ok = true
        if (f != null) {
            if (!f.exists() || f.length() < 1024) {
                f.delete()
                ok = false
            } else if (RecordingState.markImportant) {
                ClipStorage.markImportant(this, f)
            }
        }
        RecordingState.markImportant = false
        currentFile = null
        RecordingState.currentFile = null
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
        val file = currentFile?.name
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
        try {
            recording?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "stop in onDestroy", e)
        }
        recording = null
        cameraProvider?.unbindAll()
        wakeLock?.let { if (it.isHeld) it.release() }
        RecordingState.isRunning = false
        RecordingState.currentFile = null
        RecordingState.notifyChanged()
        super.onDestroy()
    }
}
