package com.example.loopcam

import android.content.res.ColorStateList
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.example.loopcam.databinding.ItemClipBinding
import com.google.android.material.color.MaterialColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil

class ClipAdapter(
    private val onPlay: (Clip) -> Unit,
    private val onSave: (Clip) -> Unit,
    private val onStar: (Clip) -> Unit,
    private val onDelete: (Clip) -> Unit
) : RecyclerView.Adapter<ClipAdapter.VH>() {

    private var items: List<Clip> = emptyList()
    private val fmt = SimpleDateFormat("EEE, MMM d  ·  h:mm a", Locale.getDefault())

    class VH(val b: ItemClipBinding) : RecyclerView.ViewHolder(b.root)

    fun submit(list: List<Clip>, force: Boolean) {
        if (force || list != items) {
            items = list
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemClipBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    private fun timeLeft(c: Clip, b: ItemClipBinding): String {
        val ctx = b.root.context
        val leftMs = c.file.lastModified() + Prefs.keepMillis(ctx) - System.currentTimeMillis()
        val mins = ceil(leftMs / 60_000.0).toLong()
        return when {
            mins <= 0 -> ctx.getString(R.string.row_deletes_soon)
            mins < 60 -> ctx.getString(R.string.row_deletes_in_min, mins.toInt())
            mins < 48 * 60 -> ctx.getString(R.string.row_deletes_in_hours, ceil(mins / 60.0).toInt())
            else -> ctx.getString(R.string.row_deletes_in_days, ceil(mins / 1440.0).toInt())
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val c = items[position]
        val b = holder.b
        val ctx = b.root.context
        val size = Formatter.formatShortFileSize(ctx, c.size)
        val frontTag = if (c.front != null) "  •  " + ctx.getString(R.string.row_front) else ""
        b.tvTitle.text = fmt.format(Date(c.startTime))

        if (c.recording) {
            b.ivIcon.setImageResource(R.drawable.ic_rec_dot)
            b.ivIcon.imageTintList = null
            b.tvSub.text = ctx.getString(
                if (RecordingState.markImportant) R.string.row_recording_marked
                else R.string.row_recording
            )
            b.btnPlay.visibility = View.GONE
            b.btnSave.visibility = View.GONE
            b.btnStar.visibility = View.GONE
            b.btnDelete.visibility = View.GONE
            return
        }

        b.btnPlay.visibility = View.VISIBLE
        b.btnSave.visibility = View.VISIBLE
        b.btnStar.visibility = View.VISIBLE
        b.btnDelete.visibility = View.VISIBLE

        if (c.important) {
            b.ivIcon.setImageResource(R.drawable.ic_star)
            b.ivIcon.imageTintList = null
            b.tvSub.text = "$size$frontTag  •  " + ctx.getString(R.string.row_important)
            b.btnStar.setImageResource(R.drawable.ic_star)
        } else {
            b.ivIcon.setImageResource(R.drawable.ic_videocam)
            b.ivIcon.imageTintList = ColorStateList.valueOf(
                MaterialColors.getColor(b.root, androidx.appcompat.R.attr.colorPrimary)
            )
            b.tvSub.text = "$size$frontTag  •  " + timeLeft(c, b)
            b.btnStar.setImageResource(R.drawable.ic_star_border)
        }
        b.btnPlay.setOnClickListener { onPlay(c) }
        b.btnSave.setOnClickListener { onSave(c) }
        b.btnStar.setOnClickListener { onStar(c) }
        b.btnDelete.setOnClickListener { onDelete(c) }
    }
}
