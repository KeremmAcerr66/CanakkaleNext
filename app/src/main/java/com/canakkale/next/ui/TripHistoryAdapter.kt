package com.canakkale.next.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.canakkale.next.R
import com.canakkale.next.databinding.ItemTripHistoryRowBinding
import com.canakkale.next.model.HistoryGroupMode
import com.canakkale.next.model.TripHistoryGroupItem
import com.canakkale.next.model.badgeTextColorFor

class TripHistoryAdapter(
    private val routeColorProvider: (String) -> Int
) : RecyclerView.Adapter<TripHistoryAdapter.VH>() {

    private var items: List<TripHistoryGroupItem> = emptyList()
    private val expandedIds = HashSet<String>()

    fun submit(list: List<TripHistoryGroupItem>, defaultExpandAll: Boolean = false) {
        items = list
        if (defaultExpandAll) {
            expandedIds.clear()
            for (item in list) expandedIds.add(item.id)
        } else {
            // Artık listede olmayan eski açık id'leri temizle
            val validIds = list.mapTo(HashSet()) { it.id }
            expandedIds.retainAll(validIds)
        }
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemTripHistoryRowBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(b)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val b = holder.binding
        val ctx = holder.itemView.context
        val isExpanded = item.id in expandedIds

        if (item.mode == HistoryGroupMode.BY_PLATE) {
            val lineColor = routeColorProvider(item.line)
            b.tvCardLineBadge.visibility = View.VISIBLE
            b.tvCardLineBadge.text = item.line
            b.tvCardLineBadge.backgroundTintList = ColorStateList.valueOf(lineColor)
            b.tvCardLineBadge.setTextColor(badgeTextColorFor(lineColor))
            b.tvCardTitle.text = if (item.showPlateInHeader) {
                item.plate
            } else {
                "${item.line} Hattı"
            }
        } else {
            b.tvCardLineBadge.visibility = View.GONE
            b.tvCardTitle.text = item.plate
        }

        if (item.vehicleModel.isNotBlank()) {
            b.tvCardSubtitle.text = item.vehicleModel
            b.tvCardSubtitle.visibility = View.VISIBLE
        } else {
            b.tvCardSubtitle.visibility = View.GONE
        }

        if (item.dosyaLabel.isNotBlank()) {
            b.tvCardDosya.text = item.dosyaLabel
            b.tvCardDosya.visibility = View.VISIBLE
            b.tvExpandedDosya.text = "Dosya: ${item.dosyaLabel}"
            b.tvExpandedDosya.visibility = View.VISIBLE
        } else {
            b.tvCardDosya.visibility = View.GONE
            b.tvExpandedDosya.visibility = View.GONE
        }

        b.tvCardTripCount.text = "${item.tripTimes.size} sefer"

        b.tvExpandArrow.text = if (isExpanded) "▴" else "▾"
        b.tvExpandArrow.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (isExpanded) R.color.accent else R.color.text_muted
            )
        )

        if (isExpanded) {
            b.expandedContent.visibility = View.VISIBLE
            bindTimesGrid(b.timesGridContainer, item.tripTimes)
        } else {
            b.expandedContent.visibility = View.GONE
            b.timesGridContainer.removeAllViews()
        }

        b.cardHeader.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
            val clicked = items[pos]
            if (clicked.id in expandedIds) {
                expandedIds.remove(clicked.id)
            } else {
                expandedIds.add(clicked.id)
            }
            notifyItemChanged(pos)
        }
    }

    private fun bindTimesGrid(container: LinearLayout, times: List<String>) {
        container.removeAllViews()
        if (times.isEmpty()) return

        val ctx = container.context
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val cols = 4
        val textColor = ContextCompat.getColor(ctx, R.color.text_primary)

        var idx = 0
        while (idx < times.size) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(6)
                }
            }

            for (c in 0 until cols) {
                val cellLp = LinearLayout.LayoutParams(
                    0,
                    dp(34),
                    1f
                ).apply {
                    if (c < cols - 1) marginEnd = dp(6)
                }

                if (idx + c < times.size) {
                    val tv = TextView(ctx).apply {
                        text = times[idx + c]
                        gravity = Gravity.CENTER
                        setTextColor(textColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTypeface(null, Typeface.BOLD)
                        fontFeatureSettings = "tnum"
                        setBackgroundResource(R.drawable.bg_history_time_pill)
                    }
                    row.addView(tv, cellLp)
                } else {
                    row.addView(View(ctx), cellLp)
                }
            }

            container.addView(row)
            idx += cols
        }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemTripHistoryRowBinding) : RecyclerView.ViewHolder(binding.root)
}
