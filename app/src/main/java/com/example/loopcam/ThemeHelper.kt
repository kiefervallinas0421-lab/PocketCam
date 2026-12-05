package com.example.loopcam

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import java.util.Calendar

/**
 * Automatic dark mode. In "auto" the app is dark at night and light during the day.
 * Change these two numbers (24-hour clock) to move the switch times.
 */
object ThemeHelper {
    const val DARK_START_HOUR = 18 // 6:00 PM -> dark mode starts
    const val DARK_END_HOUR = 6    // 6:00 AM -> light mode starts

    fun isNightNow(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h >= DARK_START_HOUR || h < DARK_END_HOUR
    }

    fun apply(ctx: Context) {
        val mode = when (Prefs.theme(ctx)) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> if (isNightNow()) AppCompatDelegate.MODE_NIGHT_YES
            else AppCompatDelegate.MODE_NIGHT_NO
        }
        AppCompatDelegate.setDefaultNightMode(mode)
    }
}
