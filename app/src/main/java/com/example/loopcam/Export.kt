package com.example.loopcam

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/** Copies a clip into the phone's public Movies/PocketCam folder so it shows in the Gallery. */
object Export {
    fun saveToGallery(ctx: Context, src: File): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, src.name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PocketCam")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                val out = resolver.openOutputStream(uri)
                if (out == null) {
                    resolver.delete(uri, null, null)
                    return false
                }
                out.use { o -> src.inputStream().use { it.copyTo(o) } }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "PocketCam"
                ).also { it.mkdirs() }
                val dest = File(dir, src.name)
                src.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(
                    ctx, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null
                )
                true
            }
        } catch (e: Exception) {
            false
        }
    }
}

/** Can this phone use the front and back cameras at the same time? */
object DualCam {
    fun isSupported(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            fun facing(id: String) =
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            cm.concurrentCameraIds.any { set ->
                val f = set.mapNotNull { runCatching { facing(it) }.getOrNull() }
                f.contains(CameraCharacteristics.LENS_FACING_BACK) &&
                        f.contains(CameraCharacteristics.LENS_FACING_FRONT)
            }
        } catch (e: Exception) {
            false
        }
    }
}
