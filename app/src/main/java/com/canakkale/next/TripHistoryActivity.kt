package com.canakkale.next

import android.app.DatePickerDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.canakkale.next.data.FleetRepository
import com.canakkale.next.data.TripHistoryRepository
import com.canakkale.next.databinding.ActivityTripHistoryBinding
import com.canakkale.next.databinding.SheetHistoryPickerBinding
import com.canakkale.next.model.HistoryGroupMode
import com.canakkale.next.model.TR_LOCALE
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableRepository
import com.canakkale.next.model.TripHistoryDateMeta
import com.canakkale.next.model.TripHistoryDayData
import com.canakkale.next.model.TripHistoryEntry
import com.canakkale.next.model.TripHistoryGroupItem
import com.canakkale.next.model.badgeTextColorFor
import com.canakkale.next.model.fixRouteColor
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.ui.HistoryPickerAdapter
import com.canakkale.next.ui.HistoryPickerOption
import com.canakkale.next.ui.TripHistoryAdapter
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class TripHistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTripHistoryBinding
    private lateinit var adapter: TripHistoryAdapter

    private val routeColorsByNorm = HashMap<String, Int>()
    private val routeDisplayByNorm = LinkedHashMap<String, String>()
    private val routeNameByNorm = HashMap<String, String>()
    private var timetableDb: TimetableDatabase? = null

    private var availableDates: List<TripHistoryDateMeta> = emptyList()
    private var knownPlates: List<String> = emptyList()
    // Aynı gün gösterilmez, 02.12.2026 öncesi seçilemez
    private var selectedDate: String = TripHistoryRepository.defaultSelectedDate()
    private var currentDayData: TripHistoryDayData? = null

    private var selectedLineNorm: String? = null
    private var selectedPlate: String? = null
    private var isLoading: Boolean = false

    private val trTimeZone = TimeZone.getTimeZone("Europe/Istanbul")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTripHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupList()
        setupControls()
        updateDateBar()
        updateSelectorTiles()

        lifecycleScope.launch {
            FleetRepository.load(applicationContext)
            loadRoutesAndTimetables()
            loadIndexAndDay(forceRefresh = false)
        }
    }

    private fun setupList() {
        adapter = TripHistoryAdapter(
            routeColorProvider = { line -> resolveRouteColor(line) }
        )
        binding.rvHistoryGroups.layoutManager = LinearLayoutManager(this)
        binding.rvHistoryGroups.adapter = adapter
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnRefreshHistory.setOnClickListener {
            if (!isLoading) {
                lifecycleScope.launch {
                    loadIndexAndDay(forceRefresh = true)
                    Toast.makeText(
                        this@TripHistoryActivity,
                        "Geçmiş seferler güncellendi",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        binding.btnPrevDate.setOnClickListener {
            if (selectedDate > TripHistoryRepository.MIN_HISTORY_DATE) {
                selectedDate = TripHistoryRepository.shiftDateKey(selectedDate, -1)
                updateDateBar()
                lifecycleScope.launch { loadSelectedDay(forceRefresh = false) }
            }
        }

        binding.btnNextDate.setOnClickListener {
            val maxPast = TripHistoryRepository.yesterdayDateKey()
            if (selectedDate < maxPast) {
                selectedDate = TripHistoryRepository.shiftDateKey(selectedDate, 1)
                updateDateBar()
                lifecycleScope.launch { loadSelectedDay(forceRefresh = false) }
            }
        }

        binding.btnPickDate.setOnClickListener { showDatePickerSheet() }

        binding.btnSelectLine.setOnClickListener { showLinePickerSheet() }

        binding.btnClearLine.setOnClickListener {
            selectedLineNorm = null
            updateSelectorTiles()
            renderQuickLineChips()
            renderResults()
        }

        binding.btnSelectPlate.setOnClickListener { showPlatePickerSheet() }

        binding.btnClearPlate.setOnClickListener {
            selectedPlate = null
            updateSelectorTiles()
            renderResults()
        }

        binding.btnResetFilters.setOnClickListener {
            selectedLineNorm = null
            selectedPlate = null
            updateSelectorTiles()
            renderQuickLineChips()
            renderResults()
        }
    }

    private suspend fun loadRoutesAndTimetables() = withContext(Dispatchers.IO) {
        // 1) Bundled static_gtfs.json hatları ve renkleri
        runCatching {
            val raw = assets.open("static_gtfs.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val arr = JSONObject(raw).optJSONArray("routes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val r = arr.optJSONObject(i) ?: continue
                    val line = r.optString("line").trim()
                    if (line.isNotEmpty()) {
                        val norm = normalizeTr(line)
                        routeDisplayByNorm.putIfAbsent(norm, line)
                        routeColorsByNorm[norm] = fixRouteColor(r.optString("color"), line)
                        val longName = com.canakkale.next.model.cleanRouteLongName(r.optString("longName"))
                        if (longName.isNotEmpty()) routeNameByNorm.putIfAbsent(norm, longName)
                    }
                }
            }
        }
        // 2) Sefer saatleri veritabanı (dosya eşleştirme + güncel hat renkleri ve özet adları)
        runCatching {
            val db = TimetableRepository.load(applicationContext)
            timetableDb = db
            for (section in listOf(db.weekend, db.friday, db.weekday)) {
                for (r in section.routes) {
                    val norm = normalizeTr(r.code)
                    routeDisplayByNorm[norm] = r.code
                    routeColorsByNorm[norm] = r.colorInt
                    val summary = r.routeSummary.ifBlank { r.name }.trim()
                    if (summary.isNotEmpty()) routeNameByNorm[norm] = summary
                }
            }
        }
    }

    private fun resolveRouteColor(line: String): Int {
        val norm = normalizeTr(line)
        return routeColorsByNorm[norm] ?: fixRouteColor(null, line)
    }

    private suspend fun loadIndexAndDay(forceRefresh: Boolean) {
        setLoading(true)
        val idx = TripHistoryRepository.fetchIndex(applicationContext, forceRefresh)
        availableDates = idx.dates
        knownPlates = TripHistoryRepository.fetchKnownPlates(applicationContext, forceRefresh)

        if (!TripHistoryRepository.isSelectableHistoryDate(selectedDate)) {
            selectedDate = TripHistoryRepository.defaultSelectedDate()
        }
        val firstWithData = availableDates.firstOrNull { it.count > 0 }
        if (firstWithData != null && availableDates.none { it.date == selectedDate && it.count > 0 }) {
            selectedDate = firstWithData.date
        }

        loadSelectedDay(forceRefresh)
    }

    private suspend fun loadSelectedDay(forceRefresh: Boolean) {
        setLoading(true)
        val day = TripHistoryRepository.fetchDay(applicationContext, selectedDate, forceRefresh)
        currentDayData = day
        setLoading(false)
        updateDateBar()
        updateSelectorTiles()
        renderQuickLineChips()
        renderResults()
    }

    private fun setLoading(loading: Boolean) {
        isLoading = loading
        binding.loadingBox.visibility = if (loading) View.VISIBLE else View.GONE
        if (loading) {
            binding.emptyBox.visibility = View.GONE
            binding.rvHistoryGroups.visibility = View.GONE
            binding.resultHeaderBar.visibility = View.GONE
        }
        binding.btnRefreshHistory.alpha = if (loading) 0.4f else 1.0f
    }

    private fun updateDateBar() {
        val maxPast = TripHistoryRepository.yesterdayDateKey()
        val (primary, secondary) = formatDateParts(selectedDate)
        binding.tvDatePrimary.text = primary
        binding.tvDateSecondary.text = secondary

        val canGoPrev = selectedDate > TripHistoryRepository.MIN_HISTORY_DATE
        binding.btnPrevDate.isEnabled = canGoPrev
        binding.btnPrevDate.alpha = if (canGoPrev) 1.0f else 0.28f

        val canGoNext = selectedDate < maxPast
        binding.btnNextDate.isEnabled = canGoNext
        binding.btnNextDate.alpha = if (canGoNext) 1.0f else 0.28f
    }

    private fun formatDateParts(dateKey: String): Pair<String, String> {
        val sdfIn = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val sdfFull = SimpleDateFormat("d MMMM yyyy", TR_LOCALE).apply { timeZone = trTimeZone }
        val sdfWeekday = SimpleDateFormat("EEEE", TR_LOCALE).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdfIn.parse(dateKey) }.getOrNull()
        val fullDate = if (parsed != null) sdfFull.format(parsed) else dateKey
        val dayName = if (parsed != null) {
            sdfWeekday.format(parsed).replaceFirstChar { it.titlecase(TR_LOCALE) }
        } else {
            ""
        }
        return if (dateKey == TripHistoryRepository.yesterdayDateKey()) {
            "Dün • $fullDate" to dayName
        } else {
            fullDate to dayName
        }
    }

    private fun updateSelectorTiles() {
        val normLine = selectedLineNorm
        if (normLine == null) {
            binding.btnSelectLine.setBackgroundResource(R.drawable.bg_selector_tile)
            binding.tvSelectedLineBadge.visibility = View.GONE
            binding.tvSelectedLineLabel.visibility = View.VISIBLE
            binding.tvSelectedLineLabel.text = "Hat seç"
            binding.tvSelectedLineLabel.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            binding.tvSelectedLineLabel.setTypeface(null, Typeface.NORMAL)
            binding.btnClearLine.visibility = View.GONE
            binding.tvLineDropdownArrow.visibility = View.VISIBLE
        } else {
            val display = resolveLineDisplay(normLine)
            val color = resolveRouteColor(display)
            binding.btnSelectLine.setBackgroundResource(R.drawable.bg_selector_tile_active)
            binding.tvSelectedLineBadge.visibility = View.VISIBLE
            binding.tvSelectedLineBadge.text = display
            binding.tvSelectedLineBadge.backgroundTintList = ColorStateList.valueOf(color)
            binding.tvSelectedLineBadge.setTextColor(badgeTextColorFor(color))
            binding.tvSelectedLineLabel.visibility = View.GONE
            binding.btnClearLine.visibility = View.VISIBLE
            binding.tvLineDropdownArrow.visibility = View.GONE
        }

        val plate = selectedPlate
        if (plate.isNullOrBlank()) {
            binding.btnSelectPlate.setBackgroundResource(R.drawable.bg_selector_tile)
            binding.tvSelectedPlateLabel.text = "Plaka seç"
            binding.tvSelectedPlateLabel.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            binding.tvSelectedPlateLabel.setTypeface(null, Typeface.NORMAL)
            binding.btnClearPlate.visibility = View.GONE
            binding.tvPlateDropdownArrow.visibility = View.VISIBLE
        } else {
            binding.btnSelectPlate.setBackgroundResource(R.drawable.bg_selector_tile_active)
            binding.tvSelectedPlateLabel.text = plate
            binding.tvSelectedPlateLabel.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            binding.tvSelectedPlateLabel.setTypeface(null, Typeface.BOLD)
            binding.btnClearPlate.visibility = View.VISIBLE
            binding.tvPlateDropdownArrow.visibility = View.GONE
        }
    }

    private fun resolveLineDisplay(normLine: String): String {
        currentDayData?.trips?.firstOrNull { it.normalizedLine == normLine }?.let { return it.line }
        return routeDisplayByNorm[normLine] ?: normLine
    }

    // =========================================================================
    // MODERN SEÇİCİ ALT PENCERELERİ (TARİH / HAT / PLAKA)
    // =========================================================================
    private fun showDatePickerSheet() {
        val options = availableDates.take(30).map { meta ->
            val (primary, secondary) = formatDateParts(meta.date)
            HistoryPickerOption(
                key = meta.date,
                title = primary,
                subtitle = secondary,
                meta = if (meta.count > 0) "${meta.count} sefer" else "Kayıt yok",
                isSelected = meta.date == selectedDate
            )
        }

        openPickerSheet(
            title = "Geçmiş Tarih Seç",
            searchHint = null,
            showClear = false,
            footerButtonText = "Takvimden Başka Tarih Seç",
            emptyMessage = "Kayıtlı geçmiş gün bulunmuyor.",
            options = options,
            onClear = null,
            onFooterAction = { openCalendarDialog() }
        ) { chosen ->
            if (chosen.key != selectedDate && TripHistoryRepository.isSelectableHistoryDate(chosen.key)) {
                selectedDate = chosen.key
                updateDateBar()
                lifecycleScope.launch { loadSelectedDay(forceRefresh = false) }
            }
        }
    }

    private fun showLinePickerSheet() {
        val allTrips = currentDayData?.trips.orEmpty()
        val countsByNorm = LinkedHashMap<String, Pair<String, Int>>()
        val vehiclesByNorm = HashMap<String, MutableSet<String>>()

        for (t in allTrips) {
            val cur = countsByNorm[t.normalizedLine]
            countsByNorm[t.normalizedLine] = (cur?.first ?: t.line) to ((cur?.second ?: 0) + 1)
            vehiclesByNorm.getOrPut(t.normalizedLine) { HashSet() }.add(t.plate)
        }

        // Tüm bilinen hatları + o gün çalışan hatları birleştir (o gün çalışmayan hatlar da seçilebilir)
        val allLinesMap = LinkedHashMap<String, String>()
        for ((norm, display) in routeDisplayByNorm) {
            allLinesMap[norm] = display
        }
        for ((norm, pair) in countsByNorm) {
            allLinesMap[norm] = pair.first
        }

        val lineEntries = allLinesMap.entries
            .map { it.key to it.value }
            .sortedWith(
                compareBy<Pair<String, String>> { lineSortTuple(it.second).first }
                    .thenBy { lineSortTuple(it.second).second }
                    .thenBy { it.second.lowercase(TR_LOCALE) }
            )

        val options = lineEntries.map { (norm, display) ->
            val vCount = vehiclesByNorm[norm]?.size ?: 0
            val tCount = countsByNorm[norm]?.second ?: 0
            val routeDesc = routeNameByNorm[norm].orEmpty()
            val metaText = if (tCount > 0) "$vCount araç • $tCount sefer" else ""
            HistoryPickerOption(
                key = norm,
                title = "$display Hattı",
                subtitle = routeDesc,
                meta = metaText,
                badgeText = display,
                badgeColor = resolveRouteColor(display),
                isSelected = selectedLineNorm == norm,
                searchKey = normalizeTr("${com.canakkale.next.model.routeSearchAliases(display).joinToString(" ")} $display $routeDesc")
            )
        }

        openPickerSheet(
            title = "Hat Seç",
            searchHint = "Hat kodu veya güzergâh ara (Ç3, 11K, Kepez...)",
            showClear = selectedLineNorm != null,
            footerButtonText = null,
            emptyMessage = "Aramaya uygun hat bulunamadı.",
            options = options,
            onClear = {
                selectedLineNorm = null
                updateSelectorTiles()
                renderQuickLineChips()
                renderResults()
            },
            onFooterAction = null
        ) { chosen ->
            selectedLineNorm = chosen.key
            // Eğer seçili plaka yeni seçilen hatta çalışmamışsa plaka seçimini temizle
            val curPlate = selectedPlate
            if (curPlate != null && allTrips.none { it.plate == curPlate && it.normalizedLine == chosen.key }) {
                selectedPlate = null
            }
            updateSelectorTiles()
            renderQuickLineChips()
            renderResults()
        }
    }

    private fun showPlatePickerSheet() {
        val allTrips = currentDayData?.trips.orEmpty()
        val tripsByNormPlate = HashMap<String, MutableList<TripHistoryEntry>>()
        for (t in allTrips) {
            tripsByNormPlate.getOrPut(t.normalizedPlate) { ArrayList() }.add(t)
        }

        // O gün çalışmayan araçlar dahil TÜM bilinen plakaları birleştir
        val allPlatesByNorm = LinkedHashMap<String, String>()
        for (p in knownPlates) {
            val norm = normalizeTr(p)
            if (norm.isNotEmpty()) allPlatesByNorm.putIfAbsent(norm, p)
        }
        for (p in FleetRepository.allPlates()) {
            val norm = normalizeTr(p)
            if (norm.isNotEmpty()) allPlatesByNorm.putIfAbsent(norm, p)
        }
        for (t in allTrips) {
            if (t.normalizedPlate.isNotEmpty()) {
                allPlatesByNorm.putIfAbsent(t.normalizedPlate, t.plate)
            }
        }

        val sortedPlates = allPlatesByNorm.entries
            .map { it.key to it.value }
            .sortedWith(
                compareBy<Pair<String, String>> { plateOperatorOrder(it.second) }
                    .thenBy { it.second }
            )

        val options = sortedPlates.map { (normPlate, plate) ->
            val entries = tripsByNormPlate[normPlate].orEmpty()
            val vehicle = FleetRepository.lookup(plate)
            val model = vehicle?.fullModelName.orEmpty()
            val operator = vehicle?.operator.orEmpty()
            val isOho = vehicle == null && (plate.startsWith("17 H ") || plate.startsWith("17 HO "))
            val subtitle = buildString {
                if (model.isNotEmpty()) append(model)
                if (operator.isNotEmpty()) {
                    if (isNotEmpty()) append(" • ")
                    append(operator)
                } else if (isOho) {
                    append("ÖHO")
                }
            }
            val linesText = entries.flatMap { com.canakkale.next.model.routeSearchAliases(it.line) }.distinct().joinToString(" ")
            val searchCombined = buildString {
                append(plate).append(' ')
                if (linesText.isNotEmpty()) append(linesText).append(' ')
                if (vehicle != null) append(vehicle.searchText)
                else if (isOho) append("ÖHO OHO")
            }
            HistoryPickerOption(
                key = plate,
                title = plate,
                subtitle = subtitle,
                meta = if (entries.isNotEmpty()) "${entries.size} sefer" else "",
                isSelected = selectedPlate != null && normalizeTr(selectedPlate) == normPlate,
                searchKey = normalizeTr(searchCombined)
            )
        }

        openPickerSheet(
            title = "Plaka Seç (${options.size} araç)",
            searchHint = "Plaka veya araç modeli ara (203, AJE, Otokar...)",
            showClear = selectedPlate != null,
            footerButtonText = null,
            emptyMessage = "Aramaya uygun plaka bulunamadı.",
            options = options,
            onClear = {
                selectedPlate = null
                updateSelectorTiles()
                renderResults()
            },
            onFooterAction = null
        ) { chosen ->
            selectedPlate = chosen.key
            updateSelectorTiles()
            renderResults()
        }
    }

    private fun openPickerSheet(
        title: String,
        searchHint: String?,
        showClear: Boolean,
        footerButtonText: String?,
        emptyMessage: String,
        options: List<HistoryPickerOption>,
        onClear: (() -> Unit)?,
        onFooterAction: (() -> Unit)?,
        onPick: (HistoryPickerOption) -> Unit
    ) {
        val dialog = BottomSheetDialog(this)
        val sb = SheetHistoryPickerBinding.inflate(layoutInflater)
        dialog.setContentView(sb.root)

        sb.tvPickerTitle.text = title

        if (showClear && onClear != null) {
            sb.btnPickerClear.visibility = View.VISIBLE
            sb.btnPickerClear.setOnClickListener {
                dialog.dismiss()
                onClear()
            }
        } else {
            sb.btnPickerClear.visibility = View.GONE
        }

        val pickerAdapter = HistoryPickerAdapter { picked ->
            dialog.dismiss()
            onPick(picked)
        }
        sb.rvPickerItems.layoutManager = LinearLayoutManager(this)
        sb.rvPickerItems.adapter = pickerAdapter

        fun renderFiltered(queryRaw: String) {
            val q = normalizeTr(queryRaw)
            val filtered = if (q.isEmpty()) {
                options
            } else {
                options.filter { opt ->
                    val hay = opt.searchKey.ifBlank { normalizeTr("${opt.title} ${opt.subtitle}") }
                    hay.contains(q)
                }
            }
            pickerAdapter.submit(filtered)
            if (filtered.isEmpty()) {
                sb.tvPickerEmpty.text = emptyMessage
                sb.tvPickerEmpty.visibility = View.VISIBLE
                sb.rvPickerItems.visibility = View.GONE
            } else {
                sb.tvPickerEmpty.visibility = View.GONE
                sb.rvPickerItems.visibility = View.VISIBLE
            }
        }

        if (searchHint != null) {
            sb.pickerSearchRow.visibility = View.VISIBLE
            sb.etPickerSearch.hint = searchHint
            sb.etPickerSearch.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val txt = s?.toString().orEmpty()
                    sb.btnPickerSearchClear.visibility =
                        if (txt.isNotBlank()) View.VISIBLE else View.GONE
                    renderFiltered(txt)
                }
            })
            sb.btnPickerSearchClear.setOnClickListener {
                sb.etPickerSearch.setText("")
            }
        } else {
            sb.pickerSearchRow.visibility = View.GONE
        }

        if (footerButtonText != null && onFooterAction != null) {
            sb.btnPickerFooterAction.visibility = View.VISIBLE
            sb.btnPickerFooterAction.text = footerButtonText
            sb.btnPickerFooterAction.setOnClickListener {
                dialog.dismiss()
                onFooterAction()
            }
        } else {
            sb.btnPickerFooterAction.visibility = View.GONE
        }

        renderFiltered("")
        dialog.show()
    }

    private fun openCalendarDialog() {
        val maxPast = TripHistoryRepository.yesterdayDateKey()
        if (maxPast < TripHistoryRepository.MIN_HISTORY_DATE) {
            Toast.makeText(
                this,
                "İlk geçmiş seferler yarın sabah 05:00'ten itibaren seçilebilir",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val parts = selectedDate.split("-")
        val cal = Calendar.getInstance(trTimeZone).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val initY = parts.getOrNull(0)?.toIntOrNull() ?: cal.get(Calendar.YEAR)
        val initM = (parts.getOrNull(1)?.toIntOrNull() ?: (cal.get(Calendar.MONTH) + 1)) - 1
        val initD = parts.getOrNull(2)?.toIntOrNull() ?: cal.get(Calendar.DAY_OF_MONTH)

        val dlg = DatePickerDialog(
            this,
            { _, year, month, dayOfMonth ->
                val key = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, dayOfMonth)
                if (!TripHistoryRepository.isSelectableHistoryDate(key)) {
                    val msg = if (key < TripHistoryRepository.MIN_HISTORY_DATE) {
                        "02.12.2026 tarihinden önceki seferler kayıtlı değil"
                    } else {
                        "Bugünün seferleri gün sonunda geçmişe eklenir"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    return@DatePickerDialog
                }
                if (key != selectedDate) {
                    selectedDate = key
                    updateDateBar()
                    lifecycleScope.launch { loadSelectedDay(forceRefresh = false) }
                }
            },
            initY,
            initM,
            initD
        )
        // Takvimde 02.12.2026 öncesi ve bugün seçilemez
        val minMs = TripHistoryRepository.minHistoryStartMillis()
        val maxMs = TripHistoryRepository.yesterdayEndMillis()
        if (minMs <= maxMs) {
            dlg.datePicker.minDate = minMs
            dlg.datePicker.maxDate = maxMs
        }
        dlg.show()
    }

    // =========================================================================
    // HIZLI HAT ŞERİDİ & SONUÇ LİSTESİ
    // =========================================================================
    private fun renderQuickLineChips() {
        val container = binding.lineFilterContainer
        container.removeAllViews()

        val allTrips = currentDayData?.trips.orEmpty()
        if (allTrips.isEmpty()) {
            binding.lineFilterScroll.visibility = View.GONE
            return
        }
        binding.lineFilterScroll.visibility = View.VISIBLE

        val uniqueLines = LinkedHashMap<String, String>()
        for (t in allTrips) {
            uniqueLines.putIfAbsent(t.normalizedLine, t.line)
        }
        val sortedLines = uniqueLines.entries.sortedWith(
            compareBy<Map.Entry<String, String>> { lineSortTuple(it.value).first }
                .thenBy { lineSortTuple(it.value).second }
                .thenBy { it.value.lowercase(TR_LOCALE) }
        )

        for ((norm, display) in sortedLines) {
            val routeColor = resolveRouteColor(display)
            val isSelected = selectedLineNorm == norm
            val tv = TextView(this).apply {
                text = display
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(11), dp(5), dp(11), dp(5))
                minHeight = dp(30)
                setTextColor(
                    if (isSelected) badgeTextColorFor(routeColor)
                    else ContextCompat.getColor(this@TripHistoryActivity, R.color.text_primary)
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(15).toFloat()
                    if (isSelected) {
                        setColor(routeColor)
                    } else {
                        setColor(ContextCompat.getColor(this@TripHistoryActivity, R.color.pill_track))
                        setStroke(dp(1), ContextCompat.getColor(this@TripHistoryActivity, R.color.border))
                    }
                }
                setOnClickListener {
                    val nextLine = if (selectedLineNorm == norm) null else norm
                    selectedLineNorm = nextLine
                    val curPlate = selectedPlate
                    if (nextLine != null && curPlate != null &&
                        allTrips.none { it.plate == curPlate && it.normalizedLine == nextLine }
                    ) {
                        selectedPlate = null
                    }
                    updateSelectorTiles()
                    renderQuickLineChips()
                    renderResults()
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            container.addView(tv, lp)
        }
    }

    private fun renderResults() {
        val day = currentDayData
        val allTrips = day?.trips.orEmpty()
        val totalLines = allTrips.map { it.normalizedLine }.distinct().size
        val totalVehicles = allTrips.map { it.plate }.distinct().size

        binding.tvHeaderSubtitle.text = if (allTrips.isNotEmpty()) {
            "$totalLines hat • $totalVehicles araç • ${allTrips.size} sefer"
        } else {
            "Seçili günde kayıt yok"
        }

        if (isLoading) return

        // Güvenlik: 02.12.2026 öncesi ve aynı gün kesinlikle gösterilmez
        if (!TripHistoryRepository.isSelectableHistoryDate(selectedDate)) {
            binding.resultHeaderBar.visibility = View.GONE
            if (TripHistoryRepository.yesterdayDateKey() < TripHistoryRepository.MIN_HISTORY_DATE) {
                showEmptyState(
                    title = "İlk geçmiş seferler yarın sabah hazır olacak",
                    subtitle = "2 Aralık 2026 seferleri şu an otomatik olarak kaydediliyor. İşletme günü tamamlandığında (yarın sabah 05:00'ten itibaren) burada görüntülenecek."
                )
            } else {
                showEmptyState(
                    title = "Aynı günün geçmiş seferleri gösterilemez",
                    subtitle = "Geçmiş seferler yalnızca 02.12.2026 sonrası tamamlanmış günler için görüntülenir."
                )
            }
            return
        }

        val activeLine = selectedLineNorm
        val activePlate = selectedPlate?.takeIf { it.isNotBlank() }
        val hasQuery = activeLine != null || activePlate != null
        val prettyDate = formatDateParts(selectedDate).first

        if (!hasQuery) {
            binding.resultHeaderBar.visibility = View.GONE
            if (allTrips.isEmpty()) {
                showEmptyState(
                    title = "Bu tarih için sefer kaydı yok",
                    subtitle = "Seferler gün içinde otomatik olarak kaydedilir ve ertesi günden itibaren geçmiş seferlerde listelenir."
                )
            } else {
                showEmptyState(
                    title = "Hat veya plaka seçin",
                    subtitle = "Hat seçtiğinizde o gün o hatta çalışan tüm araçlar listelenir.\nPlaka seçtiğinizde o aracın çalıştığı tüm hatlar, dosyası ve sefer saatleri görünür."
                )
            }
            return
        }

        binding.resultHeaderBar.visibility = View.VISIBLE
        binding.btnResetFilters.visibility = View.VISIBLE

        val uniqueDosyas = TripHistoryRepository.resolveUniqueDosyasForDay(
            dateKey = selectedDate,
            allTrips = allTrips,
            timetableDb = timetableDb
        )

        if (activeLine != null && activePlate == null) {
            // MOD 1: Sadece HAT seçildi -> o gün o hatta çalışmış tüm araçlar (açılır-kapanır)
            val lineTrips = allTrips.filter { it.normalizedLine == activeLine }
            if (lineTrips.isEmpty()) {
                val disp = resolveLineDisplay(activeLine)
                binding.tvStatsSummary.text = "$disp • 0 araç"
                showEmptyState(
                    title = "$disp hattı bu tarihte çalışmamış",
                    subtitle = "$prettyDate tarihinde $disp hattına ait herhangi bir sefer kaydı bulunmuyor."
                )
                return
            }

            val byPlate = LinkedHashMap<String, MutableList<TripHistoryEntry>>()
            for (t in lineTrips) {
                byPlate.getOrPut(t.plate) { ArrayList() }.add(t)
            }

            val groups = byPlate.entries.map { (plate, entries) ->
                val lineDisplay = entries.first().line
                val times = entries
                    .sortedBy { it.serviceSortMinutes }
                    .map { it.startTime }
                    .distinct()
                val dosyaLabel = uniqueDosyas[plate to activeLine].orEmpty()
                val model = FleetRepository.lookup(plate)?.fullModelName.orEmpty()
                TripHistoryGroupItem(
                    id = "$plate|$activeLine",
                    mode = HistoryGroupMode.BY_LINE,
                    plate = plate,
                    line = lineDisplay,
                    dosyaLabel = dosyaLabel,
                    tripTimes = times,
                    vehicleModel = model,
                    showPlateInHeader = true
                )
            }.sortedWith(
                compareBy<TripHistoryGroupItem> { dosyaSortNumber(it.dosyaLabel) }
                    .thenBy { it.plate }
            )

            val disp = resolveLineDisplay(activeLine)
            binding.tvStatsSummary.text = "$disp • ${groups.size} araç • ${lineTrips.size} sefer"
            showGroups(groups, defaultExpandAll = false)
        } else {
            // MOD 2: Plaka seçildi (hat boşsa tüm hatları, hat doluysa o hattı göster)
            val targetPlate = activePlate.orEmpty()
            val targetPlateNorm = normalizeTr(targetPlate)
            val plateAllTrips = allTrips.filter { it.normalizedPlate == targetPlateNorm }
            val matchingTrips = if (activeLine != null) {
                plateAllTrips.filter { it.normalizedLine == activeLine }
            } else {
                plateAllTrips
            }

            if (matchingTrips.isEmpty()) {
                binding.tvStatsSummary.text = "$targetPlate • 0 sefer"
                if (activeLine != null && plateAllTrips.isNotEmpty()) {
                    val otherLines = plateAllTrips.map { it.line }.distinct().joinToString(", ")
                    showEmptyState(
                        title = "$targetPlate bu tarihte ${resolveLineDisplay(activeLine)} hattında çalışmamış",
                        subtitle = "$prettyDate tarihinde bu araç $otherLines hattında çalışmış. Hat seçimini kaldırarak görebilirsiniz.",
                        errorBadge = "Bu Hatta Çalışmadı"
                    )
                } else {
                    showEmptyState(
                        title = "$targetPlate bu tarihte çalışmamış",
                        subtitle = "$prettyDate tarihinde bu araca ait herhangi bir sefer kaydı bulunmuyor."
                    )
                }
                return
            }

            val byLine = LinkedHashMap<String, MutableList<TripHistoryEntry>>()
            for (t in matchingTrips) {
                byLine.getOrPut(t.normalizedLine) { ArrayList() }.add(t)
            }

            val groups = byLine.entries.map { (normLine, entries) ->
                val lineDisplay = entries.first().line
                val times = entries
                    .sortedBy { it.serviceSortMinutes }
                    .map { it.startTime }
                    .distinct()
                val actualPlate = entries.first().plate
                val dosyaLabel = uniqueDosyas[actualPlate to normLine].orEmpty()
                val model = FleetRepository.lookup(targetPlate)?.fullModelName.orEmpty()
                TripHistoryGroupItem(
                    id = "$targetPlate|$normLine",
                    mode = HistoryGroupMode.BY_PLATE,
                    plate = targetPlate,
                    line = lineDisplay,
                    dosyaLabel = dosyaLabel,
                    tripTimes = times,
                    vehicleModel = model,
                    showPlateInHeader = true
                )
            }.sortedWith(
                compareBy<TripHistoryGroupItem> { lineSortTuple(it.line).first }
                    .thenBy { lineSortTuple(it.line).second }
                    .thenBy { it.line.lowercase(TR_LOCALE) }
            )

            binding.tvStatsSummary.text = "$targetPlate • ${groups.size} hat • ${matchingTrips.size} sefer"
            showGroups(groups, defaultExpandAll = true)
        }
    }

    private fun showGroups(groups: List<TripHistoryGroupItem>, defaultExpandAll: Boolean) {
        binding.emptyBox.visibility = View.GONE
        binding.rvHistoryGroups.visibility = View.VISIBLE
        adapter.submit(groups, defaultExpandAll = defaultExpandAll)
    }

    private fun showEmptyState(title: String, subtitle: String, errorBadge: String? = null) {
        adapter.submit(emptyList())
        binding.rvHistoryGroups.visibility = View.GONE
        binding.emptyBox.visibility = View.VISIBLE
        if (!errorBadge.isNullOrBlank()) {
            binding.tvEmptyBadge.visibility = View.VISIBLE
            binding.tvEmptyBadge.text = errorBadge
            binding.tvEmptyBadge.setTextColor(ContextCompat.getColor(this, R.color.red))
            binding.tvEmptyBadge.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(android.graphics.Color.parseColor("#FEE2E2"))
            }
        } else {
            binding.tvEmptyBadge.visibility = View.GONE
        }
        binding.tvEmptyTitle.text = title
        binding.tvEmptySubtitle.text = subtitle
    }

    private fun plateOperatorOrder(plate: String): Int {
        val vehicle = FleetRepository.lookup(plate) ?: return 2
        val badge = vehicle.badge.trim().uppercase(Locale.US)
        val op = normalizeTr(vehicle.operator)
        return when {
            badge == "BLD" || op.contains("CANAKKALE") -> 0
            badge == "KPZ BLD" || op.contains("KEPEZ") -> 1
            else -> 2
        }
    }

    private fun dosyaSortNumber(dosyaLabel: String): Int {
        val clean = dosyaLabel.trim()
        if (clean.isEmpty()) return 9999
        val norm = normalizeTr(clean)
        if (norm.startsWith("KPZBLD")) return 200
        if (norm.startsWith("BLD")) return 201
        if (norm.startsWith("ILAVE")) return 210
        val regularMatch = Regex("^(\\d+)\\s*nolu\\s*dosya$", RegexOption.IGNORE_CASE).find(clean)
        if (regularMatch != null) {
            return regularMatch.groupValues[1].toIntOrNull() ?: 99
        }
        val crossNum = Regex("(\\d+)\\s*nolu\\s*dosya", RegexOption.IGNORE_CASE).find(clean)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (crossNum != null) return 100 + crossNum
        return Regex("\\d+").findAll(clean).lastOrNull()?.value?.toIntOrNull()?.let { 300 + it } ?: 9998
    }

    private fun lineSortTuple(line: String): Pair<Int, Int> {
        val clean = line.trim().uppercase(TR_LOCALE)
        val num = Regex("\\d+").find(clean)?.value?.toIntOrNull() ?: 999
        val group = when {
            clean.startsWith("ÇT") -> 2
            clean.startsWith("Ç") -> 1
            clean.firstOrNull()?.isDigit() == true -> 3
            else -> 4
        }
        return group to num
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
