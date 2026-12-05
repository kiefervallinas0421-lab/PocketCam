package com.example.loopcam

import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** In-process state shared between the service and the UI. */
object RecordingState {
    @Volatile var isRunning: Boolean = false
    @Volatile var currentFile: File? = null
    @Volatile var currentFrontFile: File? = null
    @Volatile var markImportant: Boolean = false

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(l: () -> Unit) {
        listeners.addIfAbsent(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun notifyChanged() {
        main.post { listeners.forEach { it() } }
    }
}
