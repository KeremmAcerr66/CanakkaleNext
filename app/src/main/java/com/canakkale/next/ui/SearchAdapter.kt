package com.canakkale.next.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.canakkale.next.databinding.ItemSearchResultBinding
import com.canakkale.next.model.SearchResultItem
import com.canakkale.next.model.badgeTextColorFor

class SearchAdapter(
    private val onClick: (SearchResultItem) -> Unit
) : RecyclerView.Adapter<SearchAdapter.VH>() {

    private var items: List<SearchResultItem> = emptyList()

    fun submit(newItems: List<SearchResultItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemSearchResultBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.bind(item)
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size

    class VH(private val b: ItemSearchResultBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(item: SearchResultItem) {
            val badgeBg = (b.tvSrBadge.background.mutate() as? GradientDrawable)
            when (item) {
                is SearchResultItem.BusItem -> {
                    b.tvSrTitle.text = item.bus.plate.ifBlank { "${item.bus.line} Aracı" }
                    val parts = mutableListOf<String>()
                    if (item.vehicleLabel.isNotBlank()) parts.add(item.vehicleLabel)
                    if (item.bus.isGarage) {
                        parts.add("Garajda")
                        if (item.bus.headSign.isNotBlank()) parts.add(item.bus.headSign)
                    } else {
                        val dest = item.bus.destinationLabel
                        val stopTxt = item.bus.stopName
                        parts.add("→ $dest Yönü")
                        if (stopTxt.isNotBlank()) parts.add(stopTxt)
                    }
                    b.tvSrSub.text = parts.joinToString(" • ")
                    b.tvSrBadge.text = item.bus.line
                    b.tvSrBadge.setTextColor(badgeTextColorFor(item.colorInt))
                    badgeBg?.setColor(item.colorInt)
                }
                is SearchResultItem.LineItem -> {
                    b.tvSrTitle.text = item.route.longName.ifBlank { item.route.line }
                    b.tvSrSub.text = if (item.activeCount > 0) "${item.activeCount} aktif araç" else "Otobüs Hattı"
                    b.tvSrBadge.text = item.route.line
                    b.tvSrBadge.setTextColor(badgeTextColorFor(item.route.colorInt))
                    badgeBg?.setColor(item.route.colorInt)
                }
                is SearchResultItem.StopItem -> {
                    b.tvSrTitle.text = item.stop.name
                    val routePart = if (item.stop.routes.isNotBlank()) " • ${item.stop.routes}" else ""
                    b.tvSrSub.text = "Durak #${item.stop.id}$routePart"
                    b.tvSrBadge.text = "DURAK"
                    b.tvSrBadge.setTextColor(Color.WHITE)
                    badgeBg?.setColor(Color.parseColor("#0284C7"))
                }
            }
        }
    }
}
