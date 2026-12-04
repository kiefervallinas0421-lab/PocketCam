package com.example.loopcam

import android.content.Context
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

data class Clip(
    val file: File,
    val important: Boolean,
    val recording: Boolean,
    val startTime: Long,
    val size: Long
)

object ClipStorage {
    const val NAME_FORMAT = "yyyyMMdd_HHmmss"

    private const val GB = 1024L * 1024L * 1024L
    private const val MIN_FREE_BYTES = 2L * GB
    private const val RECENT_GUARD_MS = 30_000L // never touch files modified in the last 30s

    fun loopDir(ctx: Context): File = dir(ctx, "loop")
    fun importantDir(ctx: Context): File = dir(ctx, "important")

    private fun dir(ctx: Context, name: String): File {
        val base = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(ctx.filesDir, "Movies")
        return File(base, name).also { it.mkdirs() }
    }

    private fun mp4s(d: File): List<File> =
        d.listFiles { f -> f.isFile && f.extension.equals("mp4", ignoreCase = true) }?.toList()
            ?: emptyList()

    fun listClips(ctx: Context): List<Clip> {
        val current = RecordingState.currentFile?.absolutePath
        val all = mp4s(loopDir(ctx)).map { toClip(it, false, current) } +
                mp4s(importantDir(ctx)).map { toClip(it, true, current) }
        return all.sortedByDescending { it.startTime }
    }

    private fun toClip(f: File, important: Boolean, current: String?) =
        Clip(f, important, f.absolutePath == current, parseStart(f), f.length())

    fun parseStart(f: File): Long = try {
        SimpleDateFormat(NAME_FORMAT, Locale.US)
            .parse(f.nameWithoutExtension.removePrefix("clip_"))?.time ?: f.lastModified()
    } catch (e: Exception) {
        f.lastModified()
    }

    /**
     * Loop logic. Only touches /loop (important clips are never deleted).
     * Never deletes the clip currently being recorded.
     */
    @Synchronized
    fun cleanup(ctx: Context) {
        val loop = loopDir(ctx)
        val current = RecordingState.currentFile?.absolutePath
        val now = System.currentTimeMillis()
        fun deletable(f: File) =
            f.absolutePath != current && now - f.lastModified() > RECENT_GUARD_MS

        // 1) Older than N days
        val maxAgeMs = Prefs.keepDays(ctx) * 24L * 3600L * 1000L
        mp4s(loop).filter { deletable(it) && now - it.lastModified() > maxAgeMs }
            .forEach { it.delete() }

        // 2) Over max size or low free space: delete oldest first
        val maxBytes = (Prefs.maxGb(ctx) * GB).toLong()
        val files = mp4s(loop)
        var total = files.sumOf { it.length() }
        for (f in files.filter { deletable(it) }.sortedBy { it.lastModified() }) {
            if (total <= maxBytes && loop.usableSpace >= MIN_FREE_BYTES) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    fun markImportant(ctx: Context, f: File): File? = moveTo(f, importantDir(ctx))

    /** Moves back to /loop and restarts the N-day timer. */
    fun unmarkImportant(ctx: Context, f: File): File? {
        val dest = moveTo(f, loopDir(ctx))
        dest?.setLastModified(System.currentTimeMillis())
        return dest
    }

    private fun moveTo(f: File, dir: File): File? {
        dir.mkdirs()
        var dest = File(dir, f.name)
        var i = 1
        while (dest.exists()) {
            dest = File(dir, "${f.nameWithoutExtension}_$i.${f.extension}")
            i++
        }
        if (f.renameTo(dest)) return dest
        return try {
            f.copyTo(dest, overwrite = false)
            dest.setLastModified(f.lastModified())
            f.delete()
            dest
        } catch (e: Exception) {
            dest.delete()
            null
        }
    }
}
