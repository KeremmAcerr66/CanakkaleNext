package com.canakkale.next.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.canakkale.next.R
import com.canakkale.next.databinding.ItemLineBinding
import com.canakkale.next.model.LineListRow
import com.canakkale.next.model.badgeTextColorFor

class LineListAdapter(
    private val onSelectLine: (String) -> Unit,
    private val onToggleFavorite: (String) -> Unit
) : RecyclerView.Adapter<LineListAdapter.VH>() {

    private var rows: List<LineListRow> = emptyList()

    fun submit(newRows: List<LineListRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemLineBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = rows[position]
        holder.bind(row, onToggleFavorite)
        holder.itemView.setOnClickListener { onSelectLine(row.route.line) }
    }

    override fun getItemCount(): Int = rows.size

    class VH(private val b: ItemLineBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(row: LineListRow, onToggleFavorite: (String) -> Unit) {
            val ctx = b.root.context
            b.tvLineBadge.text = row.route.line
            b.tvLineBadge.setTextColor(badgeTextColorFor(row.route.colorInt))
            (b.tvLineBadge.background.mutate() as? GradientDrawable)?.setColor(row.route.colorInt)

            b.tvLineName.text = row.route.longName.ifBlank { row.route.line }
            b.tvLineSub.text = if (row.activeBusCount > 0) {
                "${row.activeBusCount} aktif araç seferde"
            } else {
                "Şu an aktif araç yok"
            }

            b.tvBusCount.text = row.activeBusCount.toString()
            val cntBg = GradientDrawable().apply {
                cornerRadius = 999f
                setColor(
                    if (row.activeBusCount > 0) ContextCompat.getColor(ctx, R.color.green_soft)
                    else Color.parseColor("#F1F5F9")
                )
            }
            b.tvBusCount.background = cntBg
            b.tvBusCount.setTextColor(
                if (row.activeBusCount > 0) ContextCompat.getColor(ctx, R.color.green)
                else Color.parseColor("#94A3B8")
            )

            b.btnLineFavorite.setImageResource(
                if (row.isFavorite) R.drawable.ic_star_filled else R.drawable.ic_star_outline
            )
            b.btnLineFavorite.setOnClickListener { onToggleFavorite(row.route.line) }

            val cardBg = GradientDrawable().apply {
                cornerRadius = 10f * ctx.resources.displayMetrics.density
                setColor(
                    if (row.isSelected) ContextCompat.getColor(ctx, R.color.accent_soft)
                    else ContextCompat.getColor(ctx, R.color.surface_subtle)
                )
                setStroke(
                    (if (row.isSelected) 1.5f else 1f).let { (it * ctx.resources.displayMetrics.density).toInt() },
                    if (row.isSelected) ContextCompat.getColor(ctx, R.color.accent)
                    else ContextCompat.getColor(ctx, R.color.border)
                )
            }
            b.lineItemRoot.background = cardBg
        }
    }
}
