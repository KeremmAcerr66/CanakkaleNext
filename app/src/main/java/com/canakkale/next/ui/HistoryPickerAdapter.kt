package com.canakkale.next.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.canakkale.next.R
import com.canakkale.next.databinding.ItemHistoryPickerRowBinding
import com.canakkale.next.model.badgeTextColorFor

data class HistoryPickerOption(
    val key: String,
    val title: String,
    val subtitle: String = "",
    val meta: String = "",
    val badgeText: String = "",
    val badgeColor: Int? = null,
    val isSelected: Boolean = false,
    val searchKey: String = ""
)

class HistoryPickerAdapter(
    private val onPick: (HistoryPickerOption) -> Unit
) : RecyclerView.Adapter<HistoryPickerAdapter.VH>() {

    private var items: List<HistoryPickerOption> = emptyList()

    fun submit(list: List<HistoryPickerOption>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val b = ItemHistoryPickerRowBinding.inflate(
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

        b.pickerRowRoot.setBackgroundResource(
            if (item.isSelected) R.drawable.bg_selector_tile_active
            else R.drawable.bg_selector_tile
        )

        val badgeColor = item.badgeColor
        if (item.badgeText.isNotBlank() && badgeColor != null) {
            b.tvPickerBadge.visibility = View.VISIBLE
            b.tvPickerBadge.text = item.badgeText
            b.tvPickerBadge.backgroundTintList = ColorStateList.valueOf(badgeColor)
            b.tvPickerBadge.setTextColor(badgeTextColorFor(badgeColor))
        } else {
            b.tvPickerBadge.visibility = View.GONE
        }

        b.tvPickerRowTitle.text = item.title
        b.tvPickerRowTitle.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (item.isSelected) R.color.accent else R.color.text_primary
            )
        )

        if (item.subtitle.isNotBlank()) {
            b.tvPickerRowSubtitle.text = item.subtitle
            b.tvPickerRowSubtitle.visibility = View.VISIBLE
        } else {
            b.tvPickerRowSubtitle.visibility = View.GONE
        }

        if (item.meta.isNotBlank()) {
            b.tvPickerRowMeta.text = item.meta
            b.tvPickerRowMeta.visibility = View.VISIBLE
            b.tvPickerRowMeta.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (item.isSelected) R.color.accent else R.color.text_muted
                )
            )
        } else {
            b.tvPickerRowMeta.visibility = View.GONE
        }

        b.pickerRowRoot.setOnClickListener { onPick(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(val binding: ItemHistoryPickerRowBinding) : RecyclerView.ViewHolder(binding.root)
}
