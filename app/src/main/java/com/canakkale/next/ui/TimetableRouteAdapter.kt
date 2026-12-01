package com.canakkale.next.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.canakkale.next.R
import com.canakkale.next.databinding.ItemTimetableRouteBinding
import com.canakkale.next.model.NextTripInfo
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.badgeTextColorFor
import com.canakkale.next.model.findNextTrip

class TimetableRouteAdapter(
    private val onClick: (TimetableRoute) -> Unit
) : RecyclerView.Adapter<TimetableRouteAdapter.VH>() {

    private val items = mutableListOf<TimetableRoute>()
    private var nowMinutes: Int = 0

    fun submit(routes: List<TimetableRoute>, currentMinutes: Int) {
        items.clear()
        items.addAll(routes)
        nowMinutes = currentMinutes
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemTimetableRouteBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class VH(private val b: ItemTimetableRouteBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(route: TimetableRoute) {
            val ctx = b.root.context

            b.tvRouteBadge.text = route.code
            b.tvRouteBadge.textSize = if (route.code.length >= 5) 11f else 13f
            b.tvRouteBadge.setTextColor(badgeTextColorFor(route.colorInt))
            (b.tvRouteBadge.background.mutate() as? GradientDrawable)?.setColor(route.colorInt)

            b.tvRouteName.text = route.name
            b.tvRouteSummary.text = route.routeSummary

            // Tüm yönler arasında en yakın sıradaki kalkış saatini bul
            val earliestNext = findEarliestNextAcrossDirections(route, nowMinutes)
            val nextTimeText = earliestNext?.trip?.firstClockText()
            if (nextTimeText != null) {
                b.tvRouteNextTime.visibility = View.VISIBLE
                if (earliestNext.isNextDay) {
                    b.tvRouteNextTime.text = "İlk $nextTimeText"
                    b.tvRouteNextTime.setBackgroundResource(R.drawable.bg_next_spotlight)
                    b.tvRouteNextTime.setTextColor(ContextCompat.getColor(ctx, R.color.accent))
                } else {
                    b.tvRouteNextTime.text = nextTimeText
                    b.tvRouteNextTime.setBackgroundResource(R.drawable.bg_green_pill)
                    b.tvRouteNextTime.setTextColor(ContextCompat.getColor(ctx, R.color.green))
                }
            } else {
                b.tvRouteNextTime.visibility = View.GONE
            }

            b.tvRouteTripCount.text = "${route.totalTripCount} sefer"
            b.root.setOnClickListener { onClick(route) }
        }
    }

    private fun findEarliestNextAcrossDirections(
        route: TimetableRoute,
        nowMinutes: Int
    ): NextTripInfo? {
        var best: NextTripInfo? = null
        for (dir in route.directions) {
            val candidate = findNextTrip(dir.trips, nowMinutes) ?: continue
            if (best == null || candidate.minutesUntil < best.minutesUntil) {
                best = candidate
            }
        }
        return best
    }
}
