package com.example.loopcam

import android.content.Context
import kotlin.math.roundToInt

object Prefs {
    private fun sp(ctx: Context) =
        ctx.applicationContext.getSharedPreferences("pocketcam", Context.MODE_PRIVATE)

    // ---- Clip length: value + unit ("min" | "hr") ----
    fun segmentValue(ctx: Context): Float =
        sp(ctx).getFloat("seg_val", sp(ctx).getInt("segment_min", 60).toFloat())
    fun segmentUnit(ctx: Context): String = sp(ctx).getString("seg_unit", "min") ?: "min"
    fun setSegmentValue(ctx: Context, v: Float) = sp(ctx).edit().putFloat("seg_val", v).apply()
    fun setSegmentUnit(ctx: Context, u: String) = sp(ctx).edit().putString("seg_unit", u).apply()
    fun segmentMinutes(ctx: Context): Int {
        val mult = if (segmentUnit(ctx) == "hr") 60f else 1f
        return (segmentValue(ctx) * mult).roundToInt().coerceAtLeast(1)
    }

    // ---- Auto-delete after: value + unit ("hr" | "day") ----
    fun keepValue(ctx: Context): Float =
        sp(ctx).getFloat("keep_val", sp(ctx).getInt("keep_days", 2).toFloat())
    fun keepUnit(ctx: Context): String = sp(ctx).getString("keep_unit", "day") ?: "day"
    fun setKeepValue(ctx: Context, v: Float) = sp(ctx).edit().putFloat("keep_val", v).apply()
    fun setKeepUnit(ctx: Context, u: String) = sp(ctx).edit().putString("keep_unit", u).apply()
    fun keepMillis(ctx: Context): Long {
        val unitMs = if (keepUnit(ctx) == "hr") 3_600_000.0 else 86_400_000.0
        return (keepValue(ctx) * unitMs).toLong().coerceAtLeast(1_000L)
    }

    // ---- Storage limit: value + unit ("mb" | "gb") ----
    fun maxValue(ctx: Context): Float =
        sp(ctx).getFloat("max_val", sp(ctx).getFloat("max_gb", 30f))
    fun maxUnit(ctx: Context): String = sp(ctx).getString("max_unit", "gb") ?: "gb"
    fun setMaxValue(ctx: Context, v: Float) = sp(ctx).edit().putFloat("max_val", v).apply()
    fun setMaxUnit(ctx: Context, u: String) = sp(ctx).edit().putString("max_unit", u).apply()
    fun maxBytes(ctx: Context): Long {
        val unit = if (maxUnit(ctx) == "mb") 1024.0 * 1024.0 else 1024.0 * 1024.0 * 1024.0
        return (maxValue(ctx) * unit).toLong()
    }

    fun landscape(ctx: Context): Boolean = sp(ctx).getBoolean("landscape", true)
    fun setLandscape(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("landscape", v).apply()

    /** One of: lowest, sd, hd, fhd, uhd */
    fun quality(ctx: Context): String = sp(ctx).getString("quality", "hd") ?: "hd"
    fun setQuality(ctx: Context, v: String) = sp(ctx).edit().putString("quality", v).apply()

    fun fps(ctx: Context): Int = sp(ctx).getInt("fps", 30)
    fun setFps(ctx: Context, v: Int) = sp(ctx).edit().putInt("fps", v).apply()

    fun bitrateMbps(ctx: Context): Float = sp(ctx).getFloat("bitrate_mbps", 3f)
    fun setBitrateMbps(ctx: Context, v: Float) = sp(ctx).edit().putFloat("bitrate_mbps", v).apply()

    fun dualCam(ctx: Context): Boolean = sp(ctx).getBoolean("dual_cam", false)
    fun setDualCam(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("dual_cam", v).apply()

    fun timestamp(ctx: Context): Boolean = sp(ctx).getBoolean("timestamp", true)
    fun setTimestamp(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("timestamp", v).apply()

    fun gps(ctx: Context): Boolean = sp(ctx).getBoolean("gps", true)
    fun setGps(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("gps", v).apply()

    fun stabilize(ctx: Context): Boolean = sp(ctx).getBoolean("stabilize", true)
    fun setStabilize(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("stabilize", v).apply()

    /** One of: auto, light, dark */
    fun theme(ctx: Context): String = sp(ctx).getString("theme", "auto") ?: "auto"
    fun setTheme(ctx: Context, v: String) = sp(ctx).edit().putString("theme", v).apply()
}
