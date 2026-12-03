package com.canakkale.next.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.RecyclerView
import com.canakkale.next.R
import com.canakkale.next.databinding.ItemRouteStopBinding
import com.canakkale.next.model.BusStop

class RouteStopAdapter(
    private val onStopClick: (BusStop) -> Unit
) : RecyclerView.Adapter<RouteStopAdapter.VH>() {

    private var stops: List<BusStop> = emptyList()
    private var routeColorInt: Int = Color.parseColor("#2563EB")
    private var activeBusesByStopIdx: Map<Int, List<String>> = emptyMap()

    fun submit(
        newStops: List<BusStop>,
        colorInt: Int,
        busesByStopIdx: Map<Int, List<String>> = emptyMap()
    ) {
        stops = newStops
        routeColorInt = colorInt
        activeBusesByStopIdx = busesByStopIdx
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemRouteStopBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val stop = stops[position]
        val busesHere = activeBusesByStopIdx[position].orEmpty()
        holder.bind(stop, position, stops.size, routeColorInt, busesHere)
        holder.itemView.setOnClickListener { onStopClick(stop) }
    }

    override fun getItemCount(): Int = stops.size

    class VH(private val b: ItemRouteStopBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(
            stop: BusStop,
            index: Int,
            total: Int,
            colorInt: Int,
            busesHere: List<String>
        ) {
            val ctx = b.root.context
            val density = b.root.resources.displayMetrics.density
            val isFirst = index == 0
            val isLast = index == total - 1
            val hasBusHere = busesHere.isNotEmpty()

            b.viewLineTop.visibility = if (isFirst) View.INVISIBLE else View.VISIBLE
            b.viewLineBottom.visibility = if (isLast) View.INVISIBLE else View.VISIBLE
            val capR = 1.25f * density
            b.viewLineTop.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(colorInt)
                cornerRadii = floatArrayOf(0f, 0f, 0f, 0f, capR, capR, capR, capR)
            }
            b.viewLineBottom.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(colorInt)
                cornerRadii = floatArrayOf(capR, capR, capR, capR, 0f, 0f, 0f, 0f)
            }

            // Yalnızca o an bu durakta aktif otobüs varsa içi dolu yuvarlak olur;
            // ilk ve son durak dâhil otobüs yoksa içi boş (beyaz) halka kalır.
            val ringBg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (hasBusHere) colorInt else Color.WHITE)
                setStroke((2.2f * density).toInt(), colorInt)
            }
            b.stopIconRing.background = ringBg

            val iconTint = if (hasBusHere) {
                val lum = 0.299 * Color.red(colorInt) + 0.587 * Color.green(colorInt) + 0.114 * Color.blue(colorInt)
                if (lum > 175) Color.parseColor("#0F172A") else Color.WHITE
            } else {
                colorInt
            }
            ImageViewCompat.setImageTintList(b.ivStopBusIcon, ColorStateList.valueOf(iconTint))

            b.tvStopCode.text = stop.id
            b.tvStopName.text = stop.name

            val baseOrder = when {
                isFirst -> "${index + 1}. durak • Başlangıç durağı"
                isLast -> "${index + 1}. durak • Son durak"
                else -> "${index + 1}. durak"
            }
            if (hasBusHere) {
                b.tvStopOrder.text = "$baseOrder • Araç burada (${busesHere.joinToString(", ")})"
                b.tvStopOrder.setTextColor(ContextCompat.getColor(ctx, R.color.accent))
                b.tvStopOrder.setTypeface(null, Typeface.BOLD)
            } else {
                b.tvStopOrder.text = baseOrder
                b.tvStopOrder.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                b.tvStopOrder.setTypeface(null, Typeface.NORMAL)
            }
        }
    }
}
