package com.canakkale.next

import android.content.Context
import android.graphics.Color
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
import com.canakkale.next.model.RouteScheduleDiff
import com.canakkale.next.model.ScheduleChangeBatch
import com.canakkale.next.model.TR_LOCALE
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableDayType
import com.canakkale.next.model.TimetableDirection
import com.canakkale.next.model.TimetableRepository
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.TimetableSyncResult
import com.canakkale.next.model.TransitAnnouncement
import com.canakkale.next.model.badgeTextColorFor
import com.canakkale.next.model.currentNowMinutes
import com.canakkale.next.model.findNextTrip
import com.canakkale.next.model.formatCountdownTr
import com.canakkale.next.model.isFridayToday
import com.canakkale.next.model.isScheduleActiveToday
import com.canakkale.next.model.isWeekdayToday
import com.canakkale.next.model.matchesRouteCodeQuery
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
    private var selectedDayType: TimetableDayType =
        if (isWeekdayToday()) TimetableDayType.WEEKDAY else TimetableDayType.WEEKEND
    private var searchQuery: String = ""

    private var selectedRoute: TimetableRoute? = null
    private var selectedDirectionIndex: Int = 0
    private var isRoutePathsExpanded: Boolean = false
    private var isAnnouncementsOpen: Boolean = false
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
                val rawNorm = normalizeTr(initialCode)
                val lookupNorm = when (rawNorm) {
                    "C14", "C13", "C1EKS" -> "C10"
                    else -> rawNorm
                }
                fun findInRoutes(routes: List<TimetableRoute>?): TimetableRoute? {
                    if (routes.isNullOrEmpty()) return null
                    routes.firstOrNull { normalizeTr(it.code) == lookupNorm }?.let { return it }
                    if (lookupNorm.startsWith("C") && lookupNorm.length >= 3 && lookupNorm[1].isDigit()) {
                        val stripped = lookupNorm.substring(1)
                        routes.firstOrNull { normalizeTr(it.code) == stripped }?.let { return it }
                    }
                    if (lookupNorm.isNotEmpty() && lookupNorm[0].isDigit()) {
                        routes.firstOrNull { normalizeTr(it.code) == "C$lookupNorm" }?.let { return it }
                    }
                    return null
                }

                if (isFridayToday() && (lookupNorm in fridayRouteCodes() || rawNorm in fridayRouteCodes())) {
                    selectedDayType = TimetableDayType.FRIDAY
                    updateDayTabsAppearance()
                }
                var match = findInRoutes(currentDayTimetable()?.routes)
                if (match == null && selectedDayType != TimetableDayType.WEEKDAY) {
                    val wdMatch = findInRoutes(db.weekday.routes)
                    if (wdMatch != null) {
                        selectedDayType = TimetableDayType.WEEKDAY
                        updateDayTabsAppearance()
                        match = wdMatch
                    }
                }
                if (match != null) {
                    if (rawNorm != lookupNorm) {
                        Toast.makeText(
                            this@TimetableActivity,
                            "$initialCode seferleri ${match.code} tarifesinde yer alır",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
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
            when {
                isAnnouncementsOpen -> renderAnnouncements()
                selectedRoute != null -> renderRouteDetail(scrollToNext = false)
                else -> renderRouteList()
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

        binding.btnAnnouncements.setOnClickListener {
            openAnnouncements()
        }

        binding.btnSyncTimetables.setOnClickListener {
            lifecycleScope.launch { checkRemoteUpdate(manual = true) }
        }

        binding.tabWeekday.setOnClickListener {
            if (selectedDayType != TimetableDayType.WEEKDAY) switchDayType(TimetableDayType.WEEKDAY)
        }

        binding.tabFriday.setOnClickListener {
            if (selectedDayType != TimetableDayType.FRIDAY) switchDayType(TimetableDayType.FRIDAY)
        }

        binding.tabWeekend.setOnClickListener {
            if (selectedDayType != TimetableDayType.WEEKEND) switchDayType(TimetableDayType.WEEKEND)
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
                    if (isAnnouncementsOpen) {
                        renderAnnouncements()
                    } else if (currentCode != null) {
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
                    Toast.makeText(this, "Sefer saatleri ve duyurular güncellendi", Toast.LENGTH_SHORT).show()
                }
                is TimetableSyncResult.UpToDate -> {
                    if (manual) {
                        Toast.makeText(this, "Sefer saatleri ve duyurular güncel", Toast.LENGTH_SHORT).show()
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
        when {
            isAnnouncementsOpen -> closeAnnouncements()
            selectedRoute != null -> closeRouteDetail()
            else -> finish()
        }
    }

    private fun switchDayType(dayType: TimetableDayType) {
        selectedDayType = dayType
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
                val dayLabel = when (dayType) {
                    TimetableDayType.WEEKDAY -> "hafta içi"
                    TimetableDayType.FRIDAY -> "Cuma özel"
                    TimetableDayType.WEEKEND -> "hafta sonu"
                }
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
        return when (selectedDayType) {
            TimetableDayType.WEEKDAY -> db.weekday
            TimetableDayType.FRIDAY -> db.friday
            TimetableDayType.WEEKEND -> db.weekend
        }
    }

    private fun fridayRouteCodes(): Set<String> {
        val db = database ?: return emptySet()
        return db.friday.routes.map { normalizeTr(it.code) }.toSet()
    }

    private fun updateDayTabsAppearance() {
        val db = database
        val activeRoute = selectedRoute

        if (activeRoute != null && db != null) {
            val normCode = normalizeTr(activeRoute.code)
            val hasWd = db.weekday.routes.any { normalizeTr(it.code) == normCode }
            val hasFri = db.friday.routes.any { normalizeTr(it.code) == normCode }
            val hasWe = db.weekend.routes.any { normalizeTr(it.code) == normCode }

            binding.tabWeekday.visibility = if (hasWd) View.VISIBLE else View.GONE
            binding.tabFriday.visibility = if (hasFri) View.VISIBLE else View.GONE
            binding.tabWeekend.visibility = if (hasWe) View.VISIBLE else View.GONE

            binding.tabWeekday.text = getString(R.string.weekday_label)
            binding.tabFriday.text = getString(R.string.friday_label)
            binding.tabWeekend.text = getString(R.string.weekend_label)
        } else {
            val wdCount = db?.weekday?.routes?.size ?: 0
            val friCount = db?.friday?.routes?.size ?: 0
            val weCount = db?.weekend?.routes?.size ?: 0

            binding.tabWeekday.visibility = View.VISIBLE
            binding.tabFriday.visibility = if (friCount > 0) View.VISIBLE else View.GONE
            binding.tabWeekend.visibility = View.VISIBLE

            binding.tabWeekday.text = if (wdCount > 0) "Hafta İçi ($wdCount)" else getString(R.string.weekday_label)
            binding.tabFriday.text = if (friCount > 0) "Cuma ($friCount)" else getString(R.string.friday_label)
            binding.tabWeekend.text = if (weCount > 0) "Hafta Sonu ($weCount)" else getString(R.string.weekend_label)
        }

        val accent = ContextCompat.getColor(this, R.color.accent)
        val muted = ContextCompat.getColor(this, R.color.text_muted)

        fun styleTab(tv: TextView, active: Boolean) {
            if (active) {
                tv.setBackgroundResource(R.drawable.bg_pill_active)
                tv.setTextColor(accent)
            } else {
                tv.background = null
                tv.setTextColor(muted)
            }
        }

        styleTab(binding.tabWeekday, selectedDayType == TimetableDayType.WEEKDAY)
        styleTab(binding.tabFriday, selectedDayType == TimetableDayType.FRIDAY)
        styleTab(binding.tabWeekend, selectedDayType == TimetableDayType.WEEKEND)
    }

    // =========================================================================
    // A) HAT LİSTESİ GÖRÜNÜMÜ
    // =========================================================================
    private fun renderRouteList() {
        val day = currentDayTimetable() ?: return
        isAnnouncementsOpen = false
        binding.dayTabsContainer.visibility = View.VISIBLE
        updateDayTabsAppearance()
        binding.routeListContainer.visibility = View.VISIBLE
        binding.routeDetailContainer.visibility = View.GONE
        binding.announcementsContainer.visibility = View.GONE

        binding.tvHeaderBadge.visibility = View.GONE
        binding.btnToggleRoutePaths.visibility = View.GONE
        binding.btnAnnouncements.visibility = View.VISIBLE
        binding.btnSyncTimetables.visibility = View.VISIBLE
        updateAnnouncementsButtonLabel()

        binding.tvHeaderTitle.text = getString(R.string.timetables_title)
        binding.tvHeaderSubtitle.text = day.period

        val q = normalizeTr(searchQuery)
        val filtered = if (q.isEmpty()) {
            day.routes
        } else {
            day.routes.filter { route ->
                matchesRouteCodeQuery(route.code, q) ||
                    normalizeTr(route.name).contains(q) ||
                    normalizeTr(route.routeSummary).contains(q) ||
                    route.routePaths.any { normalizeTr(it).contains(q) } ||
                    route.directions.any { dir -> dir.columns.any { normalizeTr(it).contains(q) } }
            }
        }

        val nowMins = currentNowMinutes()
        routeAdapter.submit(filtered, nowMins, selectedDayType, fridayRouteCodes())

        val dayName = when (selectedDayType) {
            TimetableDayType.WEEKDAY -> "hafta içi"
            TimetableDayType.FRIDAY -> "Cuma günü özel"
            TimetableDayType.WEEKEND -> "hafta sonu"
        }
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
        isAnnouncementsOpen = false
        binding.dayTabsContainer.visibility = View.VISIBLE
        updateDayTabsAppearance()

        binding.routeListContainer.visibility = View.GONE
        binding.routeDetailContainer.visibility = View.VISIBLE
        binding.announcementsContainer.visibility = View.GONE
        binding.btnAnnouncements.visibility = View.GONE
        binding.btnSyncTimetables.visibility = View.GONE

        // Üst başlıkta doğrudan hat rozeti + adı + dönem (çift kart karmaşası yok)
        binding.tvHeaderBadge.visibility = View.VISIBLE
        binding.tvHeaderBadge.text = route.code
        binding.tvHeaderBadge.setTextColor(badgeTextColorFor(route.colorInt))
        (binding.tvHeaderBadge.background.mutate() as? GradientDrawable)?.setColor(route.colorInt)

        val dayPrefix = when (selectedDayType) {
            TimetableDayType.WEEKDAY -> "Hafta İçi"
            TimetableDayType.FRIDAY -> "Cuma"
            TimetableDayType.WEEKEND -> "Hafta Sonu"
        }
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
        val isTodaySchedule = isScheduleActiveToday(selectedDayType, route.code, fridayRouteCodes())
        val nextInfo = if (isTodaySchedule) findNextTrip(direction.trips, nowMins) else null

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
        if (!isTodaySchedule || nextInfo == null) {
            binding.nextTripCard.visibility = View.GONE
            return
        }

        binding.nextTripCard.visibility = View.VISIBLE
        val trip = nextInfo.trip
        binding.tvNextLabel.text = "● SIRADAKİ"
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

    // =========================================================================
    // C) DUYURULAR SAYFASI (Sefer Saati Değişiklikleri + Ulaşım Duyuruları)
    // =========================================================================
    private fun updateAnnouncementsButtonLabel() {
        val db = database
        val total = (db?.scheduleChanges?.size ?: 0) + (db?.announcements?.size ?: 0)
        binding.btnAnnouncements.text = if (total > 0) {
            "${getString(R.string.announcements_title)} ($total)"
        } else {
            getString(R.string.announcements_title)
        }
    }

    private fun openAnnouncements() {
        hideKeyboard()
        isAnnouncementsOpen = true
        renderAnnouncements()
    }

    private fun closeAnnouncements() {
        isAnnouncementsOpen = false
        renderRouteList()
    }

    private fun renderAnnouncements() {
        val db = database ?: return
        binding.routeListContainer.visibility = View.GONE
        binding.routeDetailContainer.visibility = View.GONE
        binding.announcementsContainer.visibility = View.VISIBLE
        binding.dayTabsContainer.visibility = View.GONE

        binding.tvHeaderBadge.visibility = View.GONE
        binding.btnToggleRoutePaths.visibility = View.GONE
        binding.btnAnnouncements.visibility = View.GONE
        binding.btnSyncTimetables.visibility = View.VISIBLE

        binding.tvHeaderTitle.text = getString(R.string.announcements_title)
        binding.tvHeaderSubtitle.text = "Sefer değişiklikleri ve belediye duyuruları"

        // --- BÖLÜM 1: SEFER SAATİ DEĞİŞİKLİKLERİ ---
        val changes = db.scheduleChanges
        binding.tvScheduleChangesCount.text = if (changes.isEmpty()) "Yok" else "${changes.size} güncelleme"
        val changesContainer = binding.scheduleChangesList
        changesContainer.removeAllViews()

        if (changes.isEmpty()) {
            changesContainer.addView(
                buildEmptyInfoCard(
                    "Henüz kayıtlı sefer saati değişikliği yok. Yeni bir sefer PDF'i yayınlandığında önceki tarifeyle karşılaştırılıp farklar otomatik olarak burada gösterilir."
                )
            )
        } else {
            changes.forEachIndexed { idx, batch ->
                changesContainer.addView(buildScheduleChangeCard(batch, isLast = idx == changes.lastIndex))
            }
        }

        // --- BÖLÜM 2: ULAŞIM DUYURULARI (ulasim.canakkale.bel.tr) ---
        val anns = db.announcements
        binding.tvTransitAnnouncementsCount.text = if (anns.isEmpty()) "Yok" else "${anns.size} duyuru"
        val annsContainer = binding.transitAnnouncementsList
        annsContainer.removeAllViews()

        if (anns.isEmpty()) {
            annsContainer.addView(
                buildEmptyInfoCard("Belediye sayfasında şu an yayınlanmış aktif ulaşım duyurusu bulunmamaktadır.")
            )
        } else {
            anns.forEachIndexed { idx, ann ->
                annsContainer.addView(buildTransitAnnouncementCard(ann, isLast = idx == anns.lastIndex))
            }
        }

        binding.announcementsContainer.post { binding.announcementsContainer.scrollTo(0, 0) }
    }

    private fun buildEmptyInfoCard(message: String): View {
        return TextView(this).apply {
            setBackgroundResource(R.drawable.bg_trip_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            text = message
            setTextColor(ContextCompat.getColor(this@TimetableActivity, R.color.text_muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(3).toFloat(), 1f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun buildScheduleChangeCard(batch: ScheduleChangeBatch, isLast: Boolean): View {
        val primaryColor = ContextCompat.getColor(this, R.color.text_primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_muted)
        val accentColor = ContextCompat.getColor(this, R.color.accent)
        val borderColor = ContextCompat.getColor(this, R.color.border)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_trip_card)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = if (isLast) 0 else dp(10)
            }
        }

        // Üst bilgi satırı: Gün tipi etiketi + Tarih geçişi
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val dayPill = TextView(this).apply {
            setBackgroundResource(R.drawable.bg_bld_pill)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            text = batch.dayLabel
            setTextColor(Color.parseColor("#1D4ED8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(null, Typeface.BOLD)
        }
        val fromShort = batch.fromPeriod.substringAfterLast("•").trim().ifEmpty { batch.fromPeriod }
        val toShort = batch.toPeriod.substringAfterLast("•").trim().ifEmpty { batch.toPeriod }
        val periodText = if (fromShort.isNotBlank() && toShort.isNotBlank() && fromShort != toShort) {
            "$fromShort → $toShort"
        } else {
            toShort.ifBlank { fromShort }
        }
        val periodTv = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
            text = periodText
            setTextColor(mutedColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
        }
        metaRow.addView(dayPill)
        metaRow.addView(periodTv)
        card.addView(metaRow)

        val targetDayType = when (batch.dayType) {
            "friday" -> TimetableDayType.FRIDAY
            "weekend" -> TimetableDayType.WEEKEND
            else -> TimetableDayType.WEEKDAY
        }

        batch.routes.forEachIndexed { rIdx, routeDiff ->
            if (rIdx > 0) {
                card.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(1)
                    ).apply {
                        topMargin = dp(10)
                        bottomMargin = dp(2)
                    }
                    setBackgroundColor(borderColor)
                })
            }
            card.addView(buildRouteDiffBlock(routeDiff, targetDayType, primaryColor, mutedColor, accentColor))
        }

        return card
    }

    private fun buildRouteDiffBlock(
        routeDiff: RouteScheduleDiff,
        targetDayType: TimetableDayType,
        primaryColor: Int,
        mutedColor: Int,
        accentColor: Int
    ): View {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
        }

        // Hat başlığı (dokununca o hattın sefer saatlerine gider)
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { openRouteFromAnnouncement(routeDiff.code, targetDayType) }
        }
        val badge = TextView(this).apply {
            setBackgroundResource(R.drawable.bg_badge)
            (background.mutate() as? GradientDrawable)?.setColor(routeDiff.colorInt)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            text = routeDiff.code
            setTextColor(badgeTextColorFor(routeDiff.colorInt))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
        }
        val nameTv = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
            text = routeDiff.name
            setTextColor(primaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val goTv = TextView(this).apply {
            text = "Saatlere git ›"
            setTextColor(accentColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
        }
        headerRow.addView(badge)
        headerRow.addView(nameTv)
        headerRow.addView(goTv)
        block.addView(headerRow)

        val previewLimit = 6
        val items = routeDiff.items
        val itemsTv = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(7)
            }
            setTextColor(Color.parseColor("#334155"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(3).toFloat(), 1f)
            text = items.take(previewLimit).joinToString("\n") { "• $it" }
        }
        block.addView(itemsTv)

        if (items.size > previewLimit) {
            var expanded = false
            val extraCount = items.size - previewLimit
            val toggleTv = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(6)
                }
                text = "Tümünü gör (+$extraCount değişiklik)"
                setTextColor(accentColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(2), dp(8), dp(2))
                setOnClickListener {
                    expanded = !expanded
                    if (expanded) {
                        itemsTv.text = items.joinToString("\n") { "• $it" }
                        text = "Daha az göster"
                    } else {
                        itemsTv.text = items.take(previewLimit).joinToString("\n") { "• $it" }
                        text = "Tümünü gör (+$extraCount değişiklik)"
                    }
                }
            }
            block.addView(toggleTv)
        }

        return block
    }

    private fun openRouteFromAnnouncement(routeCode: String, dayType: TimetableDayType) {
        val db = database ?: return
        val day = when (dayType) {
            TimetableDayType.WEEKDAY -> db.weekday
            TimetableDayType.FRIDAY -> db.friday
            TimetableDayType.WEEKEND -> db.weekend
        }
        val match = day.routes.firstOrNull { normalizeTr(it.code) == normalizeTr(routeCode) }
        if (match != null) {
            selectedDayType = dayType
            isAnnouncementsOpen = false
            openRouteDetail(match)
        }
    }

    private fun buildTransitAnnouncementCard(ann: TransitAnnouncement, isLast: Boolean): View {
        val primaryColor = ContextCompat.getColor(this, R.color.text_primary)
        val redColor = ContextCompat.getColor(this, R.color.red)
        val accentColor = ContextCompat.getColor(this, R.color.accent)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            setBackgroundResource(R.drawable.bg_trip_card)
            setPadding(dp(10), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = if (isLast) 0 else dp(8)
            }
        }

        // Sol ince vurgu şeridi (acil uyarılar kırmızı, bilgi duyuruları mavi)
        val accentBar = View(this).apply {
            minimumHeight = dp(28)
            layoutParams = LinearLayout.LayoutParams(dp(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(10)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(if (ann.urgent) redColor else accentColor)
            }
        }
        card.addView(accentBar)

        val bodyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        if (ann.urgent) {
            bodyBox.addView(TextView(this).apply {
                text = "ÖNEMLİ DUYURU"
                setTextColor(redColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.04f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(4)
                }
            })
        }

        bodyBox.addView(TextView(this).apply {
            text = ann.text
            setTextColor(primaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(dp(3).toFloat(), 1f)
        })

        card.addView(bodyBox)
        return card
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etTimetableSearch.windowToken, 0)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
