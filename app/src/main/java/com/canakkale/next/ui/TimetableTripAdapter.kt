package com.canakkale.next.ui

import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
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
import com.canakkale.next.databinding.ItemTimetableNotesBinding
import com.canakkale.next.databinding.ItemTimetableTripBinding
import com.canakkale.next.model.NextTripInfo
import com.canakkale.next.model.TimetableDirection
import com.canakkale.next.model.TimetableTrip
import com.canakkale.next.model.isTripPast

class TimetableTripAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val VIEW_TRIP = 0
        private const val VIEW_NOTES = 1
    }

    private var trips: List<TimetableTrip> = emptyList()
    private var columnCount: Int = 0
    private var hasTextColumn: Boolean = false
    private var hasDosyaColumn: Boolean = false
    private var nextTrip: NextTripInfo? = null
    private var isTodaySchedule: Boolean = true
    private var routeNotes: List<String> = emptyList()

    fun submit(
        direction: TimetableDirection,
        nextTripInfo: NextTripInfo?,
        todaySchedule: Boolean,
        notes: List<String>
    ) {
        trips = direction.trips
        columnCount = direction.columns.size
        hasTextColumn = direction.hasTextColumn
        hasDosyaColumn = direction.hasDosyaColumn
        nextTrip = nextTripInfo
        isTodaySchedule = todaySchedule
        routeNotes = notes
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int {
        return trips.size + if (routeNotes.isNotEmpty()) 1 else 0
    }

    override fun getItemViewType(position: Int): Int {
        return if (position < trips.size) VIEW_TRIP else VIEW_NOTES
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TRIP) {
            TripVH(ItemTimetableTripBinding.inflate(inflater, parent, false))
        } else {
            NotesVH(ItemTimetableNotesBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (holder) {
            is TripVH -> holder.bind(trips[position], position)
            is NotesVH -> holder.bind(routeNotes)
        }
    }

    inner class TripVH(private val b: ItemTimetableTripBinding) : RecyclerView.ViewHolder(b.root) {
        private var builtColCount = -1
        private var builtTextMode = false
        private val cellViews = mutableListOf<TextView>()

        private fun ensureCells(colCount: Int, textMode: Boolean) {
            if (builtColCount == colCount && builtTextMode == textMode) return
            builtColCount = colCount
            builtTextMode = textMode
            cellViews.clear()
            b.tripTimesRow.removeAllViews()

            val ctx = b.root.context
            val density = ctx.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()

            if (textMode && colCount == 2) {
                val timeTv = TextView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT)
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = 1
                    fontFeatureSettings = "tnum"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                }
                val descTv = TextView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(8)
                    }
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    maxLines = 3
                    setLineSpacing(dp(2).toFloat(), 1f)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                }
                b.tripTimesRow.addView(timeTv)
                b.tripTimesRow.addView(descTv)
                cellViews.add(timeTv)
                cellViews.add(descTv)
            } else {
                val textSp = when {
                    colCount >= 5 -> 12.5f
                    colCount == 4 -> 13.5f
                    else -> 14f
                }
                for (c in 0 until colCount) {
                    val tv = TextView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        gravity = Gravity.CENTER
                        maxLines = 1
                        fontFeatureSettings = "tnum"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
                    }
                    b.tripTimesRow.addView(tv)
                    cellViews.add(tv)
                }
            }
        }

        fun bind(trip: TimetableTrip, position: Int) {
            ensureCells(columnCount, hasTextColumn)

            val ctx = b.root.context
            val isNext = isTodaySchedule && nextTrip != null && nextTrip?.index == position
            val isPast = isTripPast(position, nextTrip, isTodaySchedule)

            // Dosya No & BLD (BLD yalnızca PDF'te varsa gösterilir)
            if (hasDosyaColumn) {
                b.dosyaSlot.visibility = View.VISIBLE
                b.dosyaDivider.visibility = View.VISIBLE

                if (trip.dosya.isNotBlank()) {
                    b.tvDosyaNo.visibility = View.VISIBLE
                    b.tvDosyaNo.text = trip.dosya
                    b.tvDosyaNo.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        if (trip.dosya.length >= 4) 9.5f else 11.5f
                    )
                } else {
                    b.tvDosyaNo.visibility = View.GONE
                }

                if (trip.bld.isNotBlank()) {
                    b.tvBldBadge.visibility = View.VISIBLE
                    b.tvBldBadge.text = trip.bld
                    b.tvBldBadge.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        if (trip.bld.length > 3) 7.5f else 8.5f
                    )
                } else {
                    b.tvBldBadge.visibility = View.GONE
                }
            } else {
                b.dosyaSlot.visibility = View.GONE
                b.dosyaDivider.visibility = View.GONE
            }

            val primaryColor = ContextCompat.getColor(ctx, R.color.text_primary)
            val secondaryColor = Color.parseColor("#334155")
            val mutedDotColor = Color.parseColor("#CBD5E1")
            val accentColor = ContextCompat.getColor(ctx, R.color.accent)

            val firstNonEmptyIdx = trip.times.indexOfFirst { it.isNotBlank() && it != "—" }

            for (c in cellViews.indices) {
                val raw = trip.times.getOrNull(c).orEmpty().trim()
                val tv = cellViews[c]
                if (raw.isEmpty() || raw == "—") {
                    tv.text = "·"
                    tv.setTextColor(mutedDotColor)
                    tv.setTypeface(null, Typeface.NORMAL)
                } else if (hasTextColumn && c == 1) {
                    tv.text = raw
                    tv.setTextColor(if (isNext) primaryColor else secondaryColor)
                    tv.setTypeface(null, if (isNext) Typeface.BOLD else Typeface.NORMAL)
                } else if (c == firstNonEmptyIdx) {
                    tv.text = raw
                    tv.setTextColor(if (isNext) accentColor else primaryColor)
                    tv.setTypeface(null, Typeface.BOLD)
                } else {
                    tv.text = raw
                    tv.setTextColor(if (isNext) primaryColor else secondaryColor)
                    tv.setTypeface(null, if (isNext) Typeface.BOLD else Typeface.NORMAL)
                }
            }

            if (isNext) {
                b.tripCardRoot.setBackgroundResource(R.drawable.bg_trip_card_next)
                b.tripCardRoot.alpha = 1f
                b.tvNextChip.visibility = View.VISIBLE
            } else {
                b.tripCardRoot.setBackgroundResource(R.drawable.bg_trip_card)
                b.tripCardRoot.alpha = if (isPast) 0.48f else 1f
                b.tvNextChip.visibility = View.GONE
            }

            if (trip.note.isNotBlank()) {
                b.tvTripNote.text = trip.note
                b.tvTripNote.visibility = View.VISIBLE
            } else {
                b.tvTripNote.visibility = View.GONE
            }

            b.tripMetaRow.visibility = if (isNext || trip.note.isNotBlank()) View.VISIBLE else View.GONE
        }
    }

    inner class NotesVH(private val b: ItemTimetableNotesBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(notes: List<String>) {
            val sb = SpannableStringBuilder()
            notes.forEachIndexed { idx, note ->
                if (idx > 0) sb.append("\n\n")
                val start = sb.length
                sb.append("• ").append(note)
                // "11 nolu dosya:" gibi başlangıç önekini kalın vurgula
                val colonPos = note.indexOf(':')
                if (colonPos in 1..30) {
                    sb.setSpan(
                        StyleSpan(Typeface.BOLD),
                        start + 2,
                        start + 2 + colonPos + 1,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            b.tvNotesBody.text = sb
        }
    }
}
