package com.canakkale.next

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.canakkale.next.databinding.ActivityTimetableBinding
import com.canakkale.next.model.DayTimetable
import com.canakkale.next.model.NextTripInfo
import com.canakkale.next.model.TR_LOCALE
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableDirection
import com.canakkale.next.model.TimetableRepository
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.TimetableSyncResult
import com.canakkale.next.model.badgeTextColorFor
import com.canakkale.next.model.currentNowMinutes
import com.canakkale.next.model.findNextTrip
import com.canakkale.next.model.formatCountdownTr
import com.canakkale.next.model.isWeekdayToday
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.model.splitColumnRole
import com.canakkale.next.ui.TimetableRouteAdapter
import com.canakkale.next.ui.TimetableTripAdapter
import kotlinx.coroutines.launch

class TimetableActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROUTE_CODE = "extra_route_code"
    }

    private lateinit var binding: ActivityTimetableBinding
    private lateinit var routeAdapter: TimetableRouteAdapter
    private lateinit var tripAdapter: TimetableTripAdapter

    private var database: TimetableDatabase? = null
    private var isWeekdaySelected: Boolean = isWeekdayToday()
    private var searchQuery: String = ""

    private var selectedRoute: TimetableRoute? = null
    private var selectedDirectionIndex: Int = 0
    private var isRoutePathsExpanded: Boolean = false
    private var isSyncingRemote: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTimetableBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupLists()
        setupControls()

        lifecycleScope.launch {
            val db = TimetableRepository.load(applicationContext)
            database = db
            updateDayTabsAppearance()

            val initialCode = intent.getStringExtra(EXTRA_ROUTE_CODE)
            if (!initialCode.isNullOrBlank()) {
                val match = currentDayTimetable()?.routes?.firstOrNull {
                    normalizeTr(it.code) == normalizeTr(initialCode)
                }
                if (match != null) {
                    openRouteDetail(match)
                } else {
                    renderRouteList()
                }
            } else {
                renderRouteList()
            }

            // Arka planda GitHub üzerinden güncel PDF sefer saatlerini sessizce kontrol et
            checkRemoteUpdate(manual = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (database != null) {
            if (selectedRoute != null) {
                renderRouteDetail(scrollToNext = false)
            } else {
                renderRouteList()
            }
        }
    }

    private fun setupLists() {
        routeAdapter = TimetableRouteAdapter { route -> openRouteDetail(route) }
        binding.rvTimetableRoutes.layoutManager = LinearLayoutManager(this)
        binding.rvTimetableRoutes.adapter = routeAdapter

        tripAdapter = TimetableTripAdapter()
        binding.rvTrips.layoutManager = LinearLayoutManager(this)
        binding.rvTrips.adapter = tripAdapter
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { handleBackAction() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackAction()
            }
        })

        binding.btnSyncTimetables.setOnClickListener {
            lifecycleScope.launch { checkRemoteUpdate(manual = true) }
        }

        binding.tabWeekday.setOnClickListener {
            if (!isWeekdaySelected) switchDayType(true)
        }

        binding.tabWeekend.setOnClickListener {
            if (isWeekdaySelected) switchDayType(false)
        }

        binding.etTimetableSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                binding.btnClearTimetableSearch.visibility =
                    if (searchQuery.isNotBlank()) View.VISIBLE else View.GONE
                renderRouteList()
            }
        })

        binding.btnClearTimetableSearch.setOnClickListener {
            binding.etTimetableSearch.setText("")
            hideKeyboard()
        }

        binding.btnToggleRoutePaths.setOnClickListener {
            isRoutePathsExpanded = !isRoutePathsExpanded
            updateRoutePathsVisibility()
        }
    }

    private suspend fun checkRemoteUpdate(manual: Boolean) {
        if (isSyncingRemote) return
        isSyncingRemote = true
        binding.btnSyncTimetables.alpha = 0.4f
        try {
            when (val res = TimetableRepository.syncFromRemote(applicationContext, force = manual)) {
                is TimetableSyncResult.Updated -> {
                    database = res.database
                    updateDayTabsAppearance()
                    val currentCode = selectedRoute?.code
                    if (currentCode != null) {
                        val refreshed = currentDayTimetable()?.routes?.firstOrNull {
                            normalizeTr(it.code) == normalizeTr(currentCode)
                        }
                        if (refreshed != null) {
                            selectedRoute = refreshed
                            if (selectedDirectionIndex >= refreshed.directions.size) {
                                selectedDirectionIndex = 0
                            }
                            renderRouteDetail(scrollToNext = false)
                        } else {
                            closeRouteDetail()
                        }
                    } else {
                        renderRouteList()
                    }
                    Toast.makeText(this, "Sefer saatleri güncellendi", Toast.LENGTH_SHORT).show()
                }
                is TimetableSyncResult.UpToDate -> {
                    if (manual) {
                        Toast.makeText(this, "Sefer saatleri zaten güncel", Toast.LENGTH_SHORT).show()
                    }
                }
                is TimetableSyncResult.NotConfigured -> {
                    if (manual) {
                        Toast.makeText(
                            this,
                            "Otomatik güncelleme için GitHub bağlantısı henüz tanımlanmadı",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is TimetableSyncResult.Failed -> {
                    if (manual) {
                        Toast.makeText(
                            this,
                            "Güncelleme kontrol edilemedi (${res.message})",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } finally {
            isSyncingRemote = false
            binding.btnSyncTimetables.alpha = 1f
        }
    }

    private fun handleBackAction() {
        if (selectedRoute != null) {
            closeRouteDetail()
        } else {
            finish()
        }
    }

    private fun switchDayType(weekday: Boolean) {
        isWeekdaySelected = weekday
        updateDayTabsAppearance()

        val activeRoute = selectedRoute
        if (activeRoute != null) {
            val match = currentDayTimetable()?.routes?.firstOrNull {
                normalizeTr(it.code) == normalizeTr(activeRoute.code)
            }
            if (match != null) {
                selectedRoute = match
                if (selectedDirectionIndex >= match.directions.size) {
                    selectedDirectionIndex = 0
                }
                renderRouteDetail(scrollToNext = true)
            } else {
                val dayLabel = if (weekday) "hafta içi" else "hafta sonu"
                Toast.makeText(
                    this,
                    "${activeRoute.code} hattı $dayLabel tarifesinde bulunmamaktadır.",
                    Toast.LENGTH_SHORT
                ).show()
                closeRouteDetail()
            }
        } else {
            renderRouteList()
        }
    }

    private fun currentDayTimetable(): DayTimetable? {
        val db = database ?: return null
        return if (isWeekdaySelected) db.weekday else db.weekend
    }

    private fun updateDayTabsAppearance() {
        val db = database
        val wdCount = db?.weekday?.routes?.size ?: 0
        val weCount = db?.weekend?.routes?.size ?: 0

        binding.tabWeekday.text = if (wdCount > 0) "Hafta İçi ($wdCount)" else getString(R.string.weekday_label)
        binding.tabWeekend.text = if (weCount > 0) "Hafta Sonu ($weCount)" else getString(R.string.weekend_label)

        val accent = ContextCompat.getColor(this, R.color.accent)
        val muted = ContextCompat.getColor(this, R.color.text_muted)

        if (isWeekdaySelected) {
            binding.tabWeekday.setBackgroundResource(R.drawable.bg_pill_active)
            binding.tabWeekday.setTextColor(accent)
            binding.tabWeekend.background = null
            binding.tabWeekend.setTextColor(muted)
        } else {
            binding.tabWeekend.setBackgroundResource(R.drawable.bg_pill_active)
            binding.tabWeekend.setTextColor(accent)
            binding.tabWeekday.background = null
            binding.tabWeekday.setTextColor(muted)
        }
    }

    // =========================================================================
    // A) HAT LİSTESİ GÖRÜNÜMÜ
    // =========================================================================
    private fun renderRouteList() {
        val day = currentDayTimetable() ?: return
        binding.routeListContainer.visibility = View.VISIBLE
        binding.routeDetailContainer.visibility = View.GONE

        binding.tvHeaderBadge.visibility = View.GONE
        binding.btnToggleRoutePaths.visibility = View.GONE
        binding.btnSyncTimetables.visibility = View.VISIBLE

        binding.tvHeaderTitle.text = getString(R.string.timetables_title)
        binding.tvHeaderSubtitle.text = day.period

        val q = normalizeTr(searchQuery)
        val filtered = if (q.isEmpty()) {
            day.routes
        } else {
            day.routes.filter { route ->
                normalizeTr(route.code).contains(q) ||
                    normalizeTr(route.name).contains(q) ||
                    normalizeTr(route.routeSummary).contains(q) ||
                    route.routePaths.any { normalizeTr(it).contains(q) } ||
                    route.directions.any { dir -> dir.columns.any { normalizeTr(it).contains(q) } }
            }
        }

        val nowMins = currentNowMinutes()
        routeAdapter.submit(filtered, nowMins)

        val dayName = if (isWeekdaySelected) "hafta içi" else "hafta sonu"
        binding.tvListSummary.text = if (q.isEmpty()) {
            "${filtered.size} $dayName hattı • Durak geçiş saatleri için hatta dokunun"
        } else {
            "${filtered.size} hat bulundu"
        }
        binding.tvEmptyRoutes.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    // =========================================================================
    // B) SEÇİLİ HAT SEFER DETAYI GÖRÜNÜMÜ (Sadeleştirilmiş)
    // =========================================================================
    private fun openRouteDetail(route: TimetableRoute) {
        hideKeyboard()
        selectedRoute = route
        selectedDirectionIndex = 0
        isRoutePathsExpanded = false
        renderRouteDetail(scrollToNext = true)
    }

    private fun closeRouteDetail() {
        selectedRoute = null
        selectedDirectionIndex = 0
        isRoutePathsExpanded = false
        renderRouteList()
    }

    private fun renderRouteDetail(scrollToNext: Boolean) {
        val day = currentDayTimetable() ?: return
        val route = selectedRoute ?: return

        binding.routeListContainer.visibility = View.GONE
        binding.routeDetailContainer.visibility = View.VISIBLE
        binding.btnSyncTimetables.visibility = View.GONE

        // Üst başlıkta doğrudan hat rozeti + adı + dönem (çift kart karmaşası yok)
        binding.tvHeaderBadge.visibility = View.VISIBLE
        binding.tvHeaderBadge.text = route.code
        binding.tvHeaderBadge.setTextColor(badgeTextColorFor(route.colorInt))
        (binding.tvHeaderBadge.background.mutate() as? GradientDrawable)?.setColor(route.colorInt)

        val dayPrefix = if (isWeekdaySelected) "Hafta İçi" else "Hafta Sonu"
        binding.tvHeaderTitle.text = route.name
        binding.tvHeaderSubtitle.text = "$dayPrefix • ${day.period}"

        binding.tvDetailSummary.text = route.routeSummary
        if (route.routePaths.isNotEmpty()) {
            binding.btnToggleRoutePaths.visibility = View.VISIBLE
            binding.tvDetailRoutePaths.text = route.routePaths.mapIndexed { idx, path ->
                if (route.routePaths.size > 1) "${idx + 1}. Güzergâh: $path" else path
            }.joinToString("\n\n")
        } else {
            binding.btnToggleRoutePaths.visibility = View.GONE
            isRoutePathsExpanded = false
        }
        updateRoutePathsVisibility()

        renderDirectionTabs(route)

        val direction = route.directions.getOrNull(selectedDirectionIndex) ?: return
        val nowMins = currentNowMinutes()
        val isTodaySchedule = (isWeekdaySelected == isWeekdayToday())
        val nextInfo = findNextTrip(direction.trips, nowMins)

        renderNextTripSpotlight(direction, nextInfo, isTodaySchedule)
        renderColumnHeaders(direction)

        tripAdapter.submit(
            direction = direction,
            nextTripInfo = nextInfo,
            todaySchedule = isTodaySchedule,
            notes = route.notes
        )

        if (scrollToNext && nextInfo != null && !nextInfo.isNextDay) {
            val targetPos = (nextInfo.index - 1).coerceAtLeast(0)
            binding.rvTrips.post {
                (binding.rvTrips.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(targetPos, dp(6))
            }
        } else if (scrollToNext) {
            binding.rvTrips.post { binding.rvTrips.scrollToPosition(0) }
        }
    }

    private fun updateRoutePathsVisibility() {
        binding.routePathsBox.visibility = if (isRoutePathsExpanded) View.VISIBLE else View.GONE
        binding.btnToggleRoutePaths.text = if (isRoutePathsExpanded) "Güzergâh ▴" else "Güzergâh ▾"
    }

    private fun renderDirectionTabs(route: TimetableRoute) {
        val track = binding.directionTabsTrack
        track.removeAllViews()

        if (route.directions.size <= 1) {
            track.visibility = View.GONE
            return
        }

        track.visibility = View.VISIBLE
        val accent = ContextCompat.getColor(this, R.color.accent)
        val muted = ContextCompat.getColor(this, R.color.text_muted)

        route.directions.forEachIndexed { idx, dir ->
            val isSelected = idx == selectedDirectionIndex
            val tab = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), 0, dp(8), 0)
                text = dir.shortTitle.ifBlank { dir.title }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                if (isSelected) {
                    setBackgroundResource(R.drawable.bg_pill_active)
                    setTextColor(accent)
                } else {
                    background = null
                    setTextColor(muted)
                }
                setOnClickListener {
                    if (selectedDirectionIndex != idx) {
                        selectedDirectionIndex = idx
                        renderRouteDetail(scrollToNext = true)
                    }
                }
            }
            track.addView(tab)
        }
    }

    private fun renderNextTripSpotlight(
        direction: TimetableDirection,
        nextInfo: NextTripInfo?,
        isTodaySchedule: Boolean
    ) {
        if (nextInfo == null) {
            binding.nextTripCard.visibility = View.GONE
            return
        }

        binding.nextTripCard.visibility = View.VISIBLE
        val trip = nextInfo.trip
        val dayHint = if (!isTodaySchedule) {
            if (isWeekdaySelected) " (Hafta İçi)" else " (Hafta Sonu)"
        } else {
            ""
        }
        binding.tvNextLabel.text = "● SIRADAKİ$dayHint"
        binding.tvNextCountdown.text = formatCountdownTr(nextInfo.minutesUntil, nextInfo.isNextDay)

        if (trip.dosya.isNotBlank()) {
            binding.tvNextDosyaPill.visibility = View.VISIBLE
            binding.tvNextDosyaPill.text = "Dosya ${trip.dosya}"
        } else {
            binding.tvNextDosyaPill.visibility = View.GONE
        }

        if (trip.bld.isNotBlank()) {
            binding.tvNextBldPill.visibility = View.VISIBLE
            binding.tvNextBldPill.text = trip.bld
        } else {
            binding.tvNextBldPill.visibility = View.GONE
        }

        val row = binding.nextTripTimelineRow
        row.removeAllViews()

        val primaryColor = ContextCompat.getColor(this, R.color.text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_muted)
        val accentColor = ContextCompat.getColor(this, R.color.accent)

        if (direction.hasTextColumn && direction.columns.size == 2) {
            val timeBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            timeBox.addView(TextView(this).apply {
                text = direction.columns[0]
                setTextColor(mutedColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            })
            timeBox.addView(TextView(this).apply {
                text = trip.times.getOrNull(0).orEmpty()
                setTextColor(accentColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
                setTypeface(null, Typeface.BOLD)
                fontFeatureSettings = "tnum"
            })

            val descTv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                }
                text = trip.times.getOrNull(1).orEmpty()
                setTextColor(primaryColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }

            row.addView(timeBox)
            row.addView(descTv)
        } else {
            val validPoints = direction.columns.indices.mapNotNull { i ->
                val t = trip.times.getOrNull(i).orEmpty().trim()
                if (t.isNotEmpty() && t != "—") direction.columns[i] to t else null
            }
            val timeSp = if (validPoints.size >= 4) 13.5f else 15f

            validPoints.forEachIndexed { idx, (colLabel, timeStr) ->
                if (idx > 0) {
                    val arrow = TextView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginStart = dp(3)
                            marginEnd = dp(3)
                        }
                        text = "→"
                        setTextColor(accentColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTypeface(null, Typeface.BOLD)
                    }
                    row.addView(arrow)
                }

                val (stopName, _) = splitColumnRole(colLabel)
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                cell.addView(TextView(this).apply {
                    text = stopName
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(mutedColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                })
                cell.addView(TextView(this).apply {
                    text = timeStr
                    gravity = Gravity.CENTER
                    maxLines = 1
                    fontFeatureSettings = "tnum"
                    setTextColor(if (idx == 0) accentColor else primaryColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, timeSp)
                    setTypeface(null, Typeface.BOLD)
                })
                row.addView(cell)
            }
        }

        if (trip.note.isNotBlank()) {
            binding.tvNextNote.text = trip.note
            binding.tvNextNote.visibility = View.VISIBLE
        } else {
            binding.tvNextNote.visibility = View.GONE
        }
    }

    private fun renderColumnHeaders(direction: TimetableDirection) {
        val headerRow = binding.columnHeaderRow
        headerRow.removeAllViews()

        val primaryColor = ContextCompat.getColor(this, R.color.text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_muted)
        val greenColor = ContextCompat.getColor(this, R.color.green)
        val accentColor = ContextCompat.getColor(this, R.color.accent)

        // Sol Dosya sütunu başlığı (TimetableTripAdapter ile birebir 48dp + 9dp hizalı)
        if (direction.hasDosyaColumn) {
            val dosyaHdr = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(9)
                }
                gravity = Gravity.CENTER
                text = "Dosya"
                setTextColor(mutedColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTypeface(null, Typeface.BOLD)
            }
            headerRow.addView(dosyaHdr)
        }

        val colCount = direction.columns.size
        if (direction.hasTextColumn && colCount == 2) {
            val left = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT)
                gravity = Gravity.START
                text = direction.columns[0].uppercase(TR_LOCALE)
                setTextColor(primaryColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTypeface(null, Typeface.BOLD)
            }
            val right = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
                gravity = Gravity.START
                text = direction.columns[1].uppercase(TR_LOCALE)
                setTextColor(mutedColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTypeface(null, Typeface.BOLD)
            }
            headerRow.addView(left)
            headerRow.addView(right)
            return
        }

        val nameSp = if (colCount >= 5) 9.5f else 10.5f
        for (c in 0 until colCount) {
            val (stopName, role) = splitColumnRole(direction.columns[c])
            val box = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            box.addView(TextView(this).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                text = stopName
                setTextColor(if (role.isNotEmpty()) primaryColor else mutedColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, nameSp)
                setTypeface(null, Typeface.BOLD)
            })
            if (role.isNotEmpty()) {
                box.addView(TextView(this).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    letterSpacing = 0.04f
                    text = role
                    setTextColor(if (role == "KALKIŞ") greenColor else accentColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
                    setTypeface(null, Typeface.BOLD)
                })
            }
            headerRow.addView(box)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etTimetableSearch.windowToken, 0)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
