package com.example.loopcam

import android.content.Context

object Prefs {
    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("pocketcam", Context.MODE_PRIVATE)

    fun segmentMinutes(ctx: Context): Int = sp(ctx).getInt("segment_min", 60)
    fun setSegmentMinutes(ctx: Context, v: Int) = sp(ctx).edit().putInt("segment_min", v).apply()

    fun keepDays(ctx: Context): Int = sp(ctx).getInt("keep_days", 2)
    fun setKeepDays(ctx: Context, v: Int) = sp(ctx).edit().putInt("keep_days", v).apply()

    fun maxGb(ctx: Context): Float = sp(ctx).getFloat("max_gb", 30f)
    fun setMaxGb(ctx: Context, v: Float) = sp(ctx).edit().putFloat("max_gb", v).apply()

    fun landscape(ctx: Context): Boolean = sp(ctx).getBoolean("landscape", true)
    fun setLandscape(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("landscape", v).apply()

    /** One of: lowest, sd, hd, fhd, uhd */
    fun quality(ctx: Context): String = sp(ctx).getString("quality", "hd") ?: "hd"
    fun setQuality(ctx: Context, v: String) = sp(ctx).edit().putString("quality", v).apply()

    fun fps(ctx: Context): Int = sp(ctx).getInt("fps", 30)
    fun setFps(ctx: Context, v: Int) = sp(ctx).edit().putInt("fps", v).apply()

    fun bitrateMbps(ctx: Context): Float = sp(ctx).getFloat("bitrate_mbps", 3f)
    fun setBitrateMbps(ctx: Context, v: Float) = sp(ctx).edit().putFloat("bitrate_mbps", v).apply()

    /** One of: auto, light, dark */
    fun theme(ctx: Context): String = sp(ctx).getString("theme", "auto") ?: "auto"
    fun setTheme(ctx: Context, v: String) = sp(ctx).edit().putString("theme", v).apply()
}
