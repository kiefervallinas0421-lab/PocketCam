package com.example.loopcam

import android.content.Context
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/** A clip = the main (back camera) file plus an optional front camera file. */
data class Clip(
    val file: File,
    val front: File?,
    val important: Boolean,
    val recording: Boolean,
    val startTime: Long,
    val size: Long
)

object ClipStorage {
    const val NAME_FORMAT = "yyyyMMdd_HHmmss"
    private const val FRONT_SUFFIX = "_front.mp4"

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

    fun isFront(f: File) = f.name.endsWith(FRONT_SUFFIX)

    fun frontOf(back: File) = File(back.parentFile, back.nameWithoutExtension + FRONT_SUFFIX)

    private fun existingFront(back: File): File? = frontOf(back).takeIf { it.exists() }

    fun listClips(ctx: Context): List<Clip> {
        val current = RecordingState.currentFile?.absolutePath
        val all = mp4s(loopDir(ctx)).filter { !isFront(it) }.map { toClip(it, false, current) } +
                mp4s(importantDir(ctx)).filter { !isFront(it) }.map { toClip(it, true, current) }
        return all.sortedByDescending { it.startTime }
    }

    private fun toClip(f: File, important: Boolean, current: String?): Clip {
        val front = existingFront(f)
        return Clip(
            f, front, important, f.absolutePath == current,
            parseStart(f), f.length() + (front?.length() ?: 0L)
        )
    }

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
        val currentFront = RecordingState.currentFrontFile?.absolutePath
        val now = System.currentTimeMillis()
        fun deletable(f: File) =
            f.absolutePath != current && f.absolutePath != currentFront &&
                    now - f.lastModified() > RECENT_GUARD_MS

        fun deleteUnit(back: File) {
            frontOf(back).delete()
            back.delete()
        }

        // Front files whose main file is gone
        mp4s(loop).filter { isFront(it) }.forEach { fr ->
            val back = File(loop, fr.name.removeSuffix(FRONT_SUFFIX) + ".mp4")
            if (!back.exists() && deletable(fr)) fr.delete()
        }

        // 1) Older than the keep time
        val maxAgeMs = Prefs.keepMillis(ctx)
        mp4s(loop).filter { !isFront(it) }
            .filter { deletable(it) && now - it.lastModified() > maxAgeMs }
            .forEach { deleteUnit(it) }

        // 2) Over the storage limit or low free space: delete oldest first
        val maxBytes = Prefs.maxBytes(ctx)
        val backs = mp4s(loop).filter { !isFront(it) }
        fun unitSize(b: File) = b.length() + (existingFront(b)?.length() ?: 0L)
        var total = backs.sumOf { unitSize(it) }
        for (b in backs.filter { deletable(it) }.sortedBy { it.lastModified() }) {
            if (total <= maxBytes && loop.usableSpace >= MIN_FREE_BYTES) break
            val len = unitSize(b)
            deleteUnit(b)
            total -= len
        }
    }

    fun deleteClip(c: Clip) {
        c.front?.delete()
        c.file.delete()
    }

    fun markImportant(ctx: Context, f: File): File? = moveClip(f, importantDir(ctx), false)

    /** Moves back to /loop and restarts the keep timer. */
    fun unmarkImportant(ctx: Context, f: File): File? = moveClip(f, loopDir(ctx), true)

    private fun moveClip(back: File, dir: File, resetTimer: Boolean): File? {
        val front = existingFront(back)
        val dest = moveTo(back, dir, null) ?: return null
        if (front != null) {
            moveTo(front, dir, dest.nameWithoutExtension + FRONT_SUFFIX)?.let {
                if (resetTimer) it.setLastModified(System.currentTimeMillis())
            }
        }
        if (resetTimer) dest.setLastModified(System.currentTimeMillis())
        return dest
    }

    private fun moveTo(f: File, dir: File, newName: String?): File? {
        dir.mkdirs()
        var dest = File(dir, newName ?: f.name)
        var i = 1
        while (dest.exists()) {
            dest = File(dir, "${dest.nameWithoutExtension}_$i.${dest.extension}")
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
