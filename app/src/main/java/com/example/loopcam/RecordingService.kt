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
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.util.Range
import android.view.Surface
import android.widget.Toast
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.CompositionSettings
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.UseCaseGroup
import androidx.camera.effects.OverlayEffect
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

    @Volatile private var sensorRotation = 0
    @Volatile private var lastLoc: Location? = null
    @Volatile private var lastLocAt = 0L
    private var locationManager: LocationManager? = null
    private val locListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLoc = location
            lastLocAt = SystemClock.elapsedRealtime()
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
        }

        override fun onProviderEnabled(provider: String) {
        }

        override fun onProviderDisabled(provider: String) {
        }
    }
    private var gpsOn = false
    private var overlay: OverlayEffect? = null
    private var overlayThread: HandlerThread? = null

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
        gpsOn = Prefs.gps(this) && ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        try {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (gpsOn) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), types)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot start foreground", e)
            stopSelf()
            return
        }
        started = true
        RecordingState.isRunning = true
        RecordingState.notifyChanged()
        RecordWidget.refresh(applicationContext)

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketCam:recording").apply {
            setReferenceCounted(false)
            acquire()
        }
        if (gpsOn) startLocation()
        bindCameraAndRecord()
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            locationManager = lm
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper()
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Location failed", e)
        }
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

                val wantDual = false // front + back recording removed (not supported on this phone)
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

                fun newBack(stabilize: Boolean = false): VideoCapture<Recorder> {
                    val recorder = Recorder.Builder()
                        .setQualitySelector(qualitySelector(quality))
                        .setTargetVideoEncodingBitRate(bitrate)
                        .build()
                    return VideoCapture.Builder(recorder)
                        .setTargetRotation(rotation)
                        .setTargetFrameRate(Range(fps, fps))
                        .setVideoStabilizationEnabled(stabilize)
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
                val overlayWanted = Prefs.timestamp(this) || gpsOn
                if (wantDual && Build.VERSION.SDK_INT >= 30) {
                    try {
                        // One VideoCapture shared by both cameras: CameraX composes the
                        // front camera as a small picture in the corner of ONE video file.
                        val bc = newBack(false)
                        val group = UseCaseGroup.Builder().addUseCase(bc)
                        if (overlayWanted) group.addEffect(createStampEffect())
                        val ug = group.build()
                        val primary = ConcurrentCamera.SingleCameraConfig(
                            CameraSelector.DEFAULT_BACK_CAMERA, ug,
                            CompositionSettings.Builder()
                                .setAlpha(1.0f)
                                .setOffset(0.0f, 0.0f)
                                .setScale(1.0f, 1.0f)
                                .build(),
                            this
                        )
                        val secondary = ConcurrentCamera.SingleCameraConfig(
                            CameraSelector.DEFAULT_FRONT_CAMERA, ug,
                            CompositionSettings.Builder()
                                .setAlpha(1.0f)
                                .setOffset(0.65f, 0.65f)
                                .setScale(0.3f, 0.3f)
                                .build(),
                            this
                        )
                        val cc = provider.bindToLifecycle(listOf(primary, secondary))
                        sensorRotation = try {
                            cc.cameras.first().cameraInfo.getSensorRotationDegrees(rotation)
                        } catch (e: Exception) {
                            0
                        }
                        backCapture = bc
                        frontCapture = null
                        dualOk = true
                    } catch (e: Exception) {
                        Log.w(TAG, "Dual camera failed, using back camera only", e)
                        provider.unbindAll()
                        closeOverlay()
                        Toast.makeText(this, R.string.dual_failed, Toast.LENGTH_LONG).show()
                    }
                }
                if (!dualOk) {
                    // Try stabilization + timestamp first, then fall back step by step
                    // so recording always starts even if the phone can't do these.
                    val attempts = listOf(
                        Pair(Prefs.stabilize(this), overlayWanted),
                        Pair(false, overlayWanted),
                        Pair(false, false)
                    ).distinct()
                    var bound = false
                    for ((stab, stamp) in attempts) {
                        try {
                            provider.unbindAll()
                            closeOverlay()
                            val bc = newBack(stab)
                            val group = UseCaseGroup.Builder().addUseCase(bc)
                            if (stamp) group.addEffect(createStampEffect())
                            val camera = provider.bindToLifecycle(
                                this, CameraSelector.DEFAULT_BACK_CAMERA, group.build()
                            )
                            sensorRotation = try {
                                camera.cameraInfo.getSensorRotationDegrees(rotation)
                            } catch (e: Exception) {
                                0
                            }
                            backCapture = bc
                            frontCapture = null
                            bound = true
                            break
                        } catch (e: Exception) {
                            Log.w(TAG, "Bind failed (stabilize=$stab, stamp=$stamp)", e)
                        }
                    }
                    if (!bound) throw IllegalStateException("Camera bind failed")
                }
                startSegment()
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed", e)
                shutdown()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun closeOverlay() {
        try {
            overlay?.close()
        } catch (_: Exception) {
        }
        overlay = null
    }

    private fun gpsText(): String {
        val loc = lastLoc
        val fresh = loc != null && SystemClock.elapsedRealtime() - lastLocAt < 5000
        if (loc == null || !fresh) return "GPS: searching..."
        val kmh = if (loc.hasSpeed()) (loc.speed * 3.6f).toInt() else 0
        return String.format(Locale.US, "%d km/h  %.5f, %.5f", kmh, loc.latitude, loc.longitude)
    }

    /** Draws the current date and time into the video (bottom-left), upright. */
    private fun createStampEffect(): OverlayEffect {
        val thread = overlayThread ?: HandlerThread("stamp").also {
            it.start()
            overlayThread = it
        }
        val effect = OverlayEffect(CameraEffect.VIDEO_CAPTURE, 0, Handler(thread.looper)) {
            Log.w(TAG, "Overlay error", it)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(5f, 0f, 0f, Color.BLACK)
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd  HH:mm:ss", Locale.US)
        val m = Matrix()
        effect.setOnDrawListener { frame ->
            val canvas = frame.overlayCanvas
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val bw = canvas.width.toFloat()
            val bh = canvas.height.toFloat()
            val rot = sensorRotation
            // The camera buffer is in sensor orientation; draw in "upright" space and
            // map it into the buffer so the text reads correctly in the final video.
            val values = when (rot) {
                90 -> floatArrayOf(0f, 1f, 0f, -1f, 0f, bh, 0f, 0f, 1f)
                180 -> floatArrayOf(-1f, 0f, bw, 0f, -1f, bh, 0f, 0f, 1f)
                270 -> floatArrayOf(0f, -1f, bw, 1f, 0f, 0f, 0f, 0f, 1f)
                else -> floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            }
            m.setValues(values)
            val uw = if (rot == 90 || rot == 270) bh else bw
            val uh = if (rot == 90 || rot == 270) bw else bh
            canvas.save()
            canvas.concat(m)
            paint.textSize = (uh / 24f).coerceAtLeast(14f)
            val lines = ArrayList<String>()
            if (Prefs.timestamp(this@RecordingService)) lines.add(fmt.format(Date()))
            if (gpsOn) lines.add(gpsText())
            var y = uh - uh * 0.035f
            for (i in lines.indices.reversed()) {
                canvas.drawText(lines[i], uw * 0.02f, y, paint)
                y -= paint.textSize * 1.25f
            }
            canvas.restore()
            true
        }
        overlay = effect
        return effect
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
        try {
            locationManager?.removeUpdates(locListener)
        } catch (_: Exception) {
        }
        cameraProvider?.unbindAll()
        closeOverlay()
        overlayThread?.quitSafely()
        overlayThread = null
        wakeLock?.let { if (it.isHeld) it.release() }
        RecordingState.isRunning = false
        RecordingState.currentFile = null
        RecordingState.currentFrontFile = null
        RecordingState.notifyChanged()
        RecordWidget.refresh(applicationContext)
        super.onDestroy()
    }
}
