package com.example.loopcam

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: tap to start (opens the app, which starts recording) or stop. */
class RecordTileService : TileService() {

    private val listener: () -> Unit = { refresh() }

    override fun onStartListening() {
        super.onStartListening()
        RecordingState.addListener(listener)
        refresh()
    }

    override fun onStopListening() {
        RecordingState.removeListener(listener)
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (RecordingState.isRunning) {
            startService(
                Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_STOP)
            )
            return
        }
        // Camera recording must start from a visible app, so open it with auto-start.
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_AUTOSTART, true)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 1, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val running = RecordingState.isRunning
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = getString(if (running) R.string.tile_recording else R.string.tile_idle)
        }
        tile.updateTile()
    }
}
