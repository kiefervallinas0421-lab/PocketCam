package com.example.loopcam

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Home-screen widget: tap to start (opens the app and starts recording) or stop. */
class RecordWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, mgr: AppWidgetManager, ids: IntArray) {
        mgr.updateAppWidget(ids, build(context))
    }

    companion object {
        fun refresh(context: Context) {
            try {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, RecordWidget::class.java))
                if (ids.isNotEmpty()) mgr.updateAppWidget(ids, build(context))
            } catch (_: Exception) {
            }
        }

        private fun build(context: Context): RemoteViews {
            val running = RecordingState.isRunning
            val views = RemoteViews(context.packageName, R.layout.widget_record)
            views.setInt(
                R.id.widgetRoot, "setBackgroundResource",
                if (running) R.drawable.widget_bg_rec else R.drawable.widget_bg_idle
            )
            views.setTextViewText(
                R.id.widgetState,
                context.getString(if (running) R.string.widget_recording else R.string.widget_idle)
            )
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = if (running) {
                PendingIntent.getService(
                    context, 2,
                    Intent(context, RecordingService::class.java)
                        .setAction(RecordingService.ACTION_STOP),
                    flags
                )
            } else {
                PendingIntent.getActivity(
                    context, 3,
                    Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(MainActivity.EXTRA_AUTOSTART, true),
                    flags
                )
            }
            views.setOnClickPendingIntent(R.id.widgetRoot, pi)
            return views
        }
    }
}
