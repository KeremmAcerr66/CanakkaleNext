package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.R
import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TR_LOCALE
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.TripHistoryDateMeta
import com.canakkale.next.model.TripHistoryDayData
import com.canakkale.next.model.TripHistoryEntry
import com.canakkale.next.model.TripHistoryIndex
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.isFridayToday
import com.canakkale.next.model.isWeekdayToday
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.model.parseClockMinutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Geçmiş sefer verilerini yöneten depo:
 * - Yalnızca tamamlanmış geçmiş günleri (bugün hariç, date < today) sorgulamaya açar.
 * - Arka planda canlı harita oturumlarında bugünün kalkışlarını yerel dosyaya kaydetmeye devam eder,
 *   böylece ertesi gün "Dün" olarak sorgulanabilir; ayrıca GitHub `history-data` arşiviyle birleştirilir.
 */
object TripHistoryRepository {

    /** Geçmiş sefer kaydının başladığı ilk tarih; bundan öncesi seçilemez. */
    const val MIN_HISTORY_DATE = "2026-12-02"

    private const val INDEX_CACHE_FILE = "trip_history_index_cache.json"
    private const val REMOTE_PLATES_CACHE_FILE = "trip_history_remote_plates.json"
    private const val LOCAL_KNOWN_PLATES_FILE = "trip_history_known_plates.json"
    private const val REMOTE_DAY_PREFIX = "trip_history_remote_"
    private const val LOCAL_DAY_PREFIX = "trip_history_local_"
    private const val LOCAL_RETENTION_DAYS = 14
    /** İşletme günü 05:00'te başlar; 00:00-04:59 gece seferleri (Ç9 gece dahil) önceki güne yazılır. */
    private const val SERVICE_DAY_CUTOFF_HOURS = 5

    private val trLocale = TR_LOCALE
    private val trTimeZone = TimeZone.getTimeZone("Europe/Istanbul")

    private val stopAliases: Map<String, Set<String>> = mapOf(
        "ELBI" to setOf("ELBI", "HUSEYIN", "KAMPUS", "TERZIOGLU", "ARDES", "MUHENDISLIK"),
        "SSK" to setOf("SSK", "ESKISSK"),
        "GAZIMECLISI" to setOf("GAZI", "MECLISI", "ESENLER"),
        "NUSRAT" to setOf("NUSRAT", "NUSRATYURDU", "BURSA"),
        "PARK17" to setOf("PARK", "PARK17", "960", "TOKI"),
        "DARDANOS" to setOf("DARDANOS", "YERLESKE"),
        "CINARLI" to setOf("CINARLI", "KALABAKLI", "KOY"),
        "TOKI" to setOf("TOKI", "144", "KEPEZ"),
        "GUZELYALI" to setOf("GUZELYALI", "HALKPLAJ", "PLAJ"),
        "OTOGAR" to setOf("OTOGAR"),
        "DEVLET" to setOf("DEVLET", "MAE", "DHASTANESI"),
        "ESKIHASTANE" to setOf("ESKIHASTANE", "ESKIHST", "EHST", "HALKBAHCE", "HALKBAHCESI"),
        "BAHRIYE" to setOf("BAHRIYE", "UCOK", "BUCOK", "BADEMLI"),
        "GAZIOKULU" to setOf("GAZIOKULU"),
        "KALECENTER" to setOf("KALECENTER")
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private data class BusTrackState(
        val line: String,
        val dir: String,
        val stopIdx: Int,
        val maxStopIdx: Int,
        val isParked: Boolean,
        val lastSeenMs: Long
    )

    private val lock = Any()
    private val busStates = HashMap<String, BusTrackState>()
    private val localDayMemory = HashMap<String, MutableList<TripHistoryEntry>>()
    private var localKnownPlatesLoaded = false
    private val localKnownPlates = LinkedHashSet<String>()
    private var timetableCacheDate: String = ""
    private var timetableDeparturesByLine: Map<String, List<Int>> = emptyMap()

    /**
     * Aktif işletme günü (05:00 sınırı):
     * Gece 00:00-04:59 arasında önceki günün gece seferleri (ör. Ç9) devam ettiği için
     * işletme günü sabah 05:00'te yeni güne geçer ve önceki gün "Dün" olarak açılır.
     */
    fun todayDateKey(): String {
        val cal = Calendar.getInstance(trTimeZone).apply {
            add(Calendar.HOUR_OF_DAY, -SERVICE_DAY_CUTOFF_HOURS)
        }
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        return sdf.format(cal.time)
    }

    fun yesterdayDateKey(): String = shiftDateKey(todayDateKey(), -1)

    fun defaultSelectedDate(): String {
        val y = yesterdayDateKey()
        return if (y < MIN_HISTORY_DATE) MIN_HISTORY_DATE else y
    }

    fun isPastDate(dateKey: String): Boolean = dateKey.length == 10 && dateKey < todayDateKey()

    fun isSelectableHistoryDate(dateKey: String): Boolean =
        dateKey.length == 10 && dateKey >= MIN_HISTORY_DATE && dateKey < todayDateKey()

    fun minHistoryStartMillis(): Long {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdf.parse(MIN_HISTORY_DATE) }.getOrNull() ?: Date()
        val cal = Calendar.getInstance(trTimeZone).apply {
            time = parsed
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    fun yesterdayEndMillis(): Long {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdf.parse(yesterdayDateKey()) }.getOrNull() ?: Date()
        val cal = Calendar.getInstance(trTimeZone).apply {
            time = parsed
            set(Calendar.HOUR_OF_DAY, 23)
            set(Calendar.MINUTE, 59)
            set(Calendar.SECOND, 59)
            set(Calendar.MILLISECOND, 999)
        }
        return cal.timeInMillis
    }

    fun shiftDateKey(dateKey: String, deltaDays: Int): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdf.parse(dateKey) }.getOrNull() ?: Date()
        val cal = Calendar.getInstance(trTimeZone).apply {
            time = parsed
            add(Calendar.DAY_OF_YEAR, deltaDays)
        }
        return sdf.format(cal.time)
    }

    fun formatDateChipLabel(dateKey: String): String {
        val yesterday = yesterdayDateKey()
        val sdfIn = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val sdfShort = SimpleDateFormat("d MMM yyyy", trLocale).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdfIn.parse(dateKey) }.getOrNull()
        val pretty = if (parsed != null) sdfShort.format(parsed) else dateKey
        return if (dateKey == yesterday) {
            "Dün • $pretty"
        } else {
            val sdfDay = SimpleDateFormat("d MMM yyyy, EEE", trLocale).apply { timeZone = trTimeZone }
            if (parsed != null) sdfDay.format(parsed) else dateKey
        }
    }

    fun formatDosyaLabel(rawDosya: String): String {
        val clean = rawDosya.trim()
        if (clean.isEmpty()) return ""
        val norm = normalizeTr(clean)
        if (norm == "ILAVE") return "İlave Sefer"
        if (norm == "KPZBLD" || norm == "BLD") return "$clean Seferi"
        if (clean.all { it.isDigit() }) return "$clean nolu dosya"
        val dashIdx = clean.lastIndexOf('-')
        if (dashIdx > 0 && dashIdx < clean.lastIndex) {
            val left = clean.substring(0, dashIdx)
            val right = clean.substring(dashIdx + 1)
            if (right.all { it.isDigit() }) {
                val prettyLeft = when {
                    left.equals("11KE", ignoreCase = true) -> "11K-E"
                    left.equals("Ç11KE", ignoreCase = true) || left.equals("C11KE", ignoreCase = true) -> "Ç11K-E"
                    else -> left
                }
                return "$prettyLeft $right nolu dosya"
            }
        }
        return "$clean dosya"
    }

    /**
     * Seçili günün TÜM seferlerini hat bazında toplu değerlendirerek her araca
     * benzersiz (bire-bir tekil) dosya numarası atar:
     * - Yön bazlı tarife eşleştirmesi (`fromStop` varsa doğrudan, yoksa 0/1 yön eşlemesini
     *   hattın tamamı için en düşük toplam maliyetle otomatik seçer)
     * - BLD / ÖHO filo uyumu (`FleetRepository`)
     * - Kuhn-Munkres (Macar) algoritması ile farklı araçlara asla aynı dosya no verilmez.
     *
     * Dönüş: `(plate to normLine) -> formatlı dosya etiketi ("3 nolu dosya" vb.)`
     */
    fun resolveUniqueDosyasForDay(
        dateKey: String,
        allTrips: List<TripHistoryEntry>,
        timetableDb: TimetableDatabase?
    ): Map<Pair<String, String>, String> {
        if (allTrips.isEmpty()) return emptyMap()
        val out = HashMap<Pair<String, String>, String>()

        val byLine = LinkedHashMap<String, LinkedHashMap<String, MutableList<TripHistoryEntry>>>()
        for (t in allTrips) {
            if (t.normalizedLine.isEmpty() || t.plate.isEmpty()) continue
            byLine
                .getOrPut(t.normalizedLine) { LinkedHashMap() }
                .getOrPut(t.plate) { ArrayList() }
                .add(t)
        }

        for ((normLine, tripsByPlate) in byLine) {
            val route = if (timetableDb != null) findRouteForDate(dateKey, normLine, timetableDb) else null
            if (route != null) {
                val solved = solveUniqueDosyasForLine(route, tripsByPlate)
                for ((plate, rawDosya) in solved) {
                    val label = formatDosyaLabel(rawDosya)
                    if (label.isNotEmpty()) out[plate to normLine] = label
                }
            } else {
                // Tarife bulunamadıysa JSON'daki kayıtlı dosyaları tekillik koruyarak kullan
                val usedDosyas = HashSet<String>()
                for ((plate, entries) in tripsByPlate) {
                    val stored = entries
                        .map { it.dosya.trim() }
                        .filter { it.isNotEmpty() && it !in usedDosyas }
                        .groupingBy { it }
                        .eachCount()
                        .maxByOrNull { it.value }
                        ?.key
                    if (stored != null) {
                        usedDosyas.add(stored)
                        val label = formatDosyaLabel(stored)
                        if (label.isNotEmpty()) out[plate to normLine] = label
                    }
                }
            }
        }
        return out
    }

    private fun expandStopTokens(raw: String): Set<String> {
        val u = normalizeTr(raw)
        if (u.isEmpty()) return emptySet()
        val toks = HashSet<String>()
        toks.add(u)
        for ((key, aliases) in stopAliases) {
            if (u.contains(key) || aliases.any { u.contains(it) }) {
                toks.addAll(aliases)
            }
        }
        return toks
    }

    private fun matchDirectionIndices(route: TimetableRoute, startStop: String): List<Int> {
        val dirs = route.directions
        if (dirs.size <= 1) return if (dirs.isEmpty()) emptyList() else listOf(0)
        val sTok = expandStopTokens(startStop)
        if (sTok.isEmpty()) return emptyList()

        val scores = IntArray(dirs.size)
        for (idx in dirs.indices) {
            val d = dirs[idx]
            val colFirst = d.columns.firstOrNull().orEmpty()
            val colLast = d.columns.lastOrNull().orEmpty()
            val titleHead = d.title.substringBefore("→", colFirst)
            val titleTail = d.title.substringAfter("→", colLast)

            val cStart = expandStopTokens("$colFirst $titleHead")
            val cEnd = expandStopTokens("$colLast $titleTail")

            val matchStart = sTok.count { it in cStart }
            val wrongStart = sTok.count { it in cEnd }
            scores[idx] = matchStart * 3 - wrongStart * 2
        }

        val bestScore = scores.maxOrNull() ?: return emptyList()
        if (bestScore <= 0) return emptyList()
        val matched = ArrayList<Int>(dirs.size)
        for (i in scores.indices) {
            if (scores[i] == bestScore) matched.add(i)
        }
        return if (matched.size < dirs.size) matched else emptyList()
    }

    private fun solveUniqueDosyasForLine(
        route: TimetableRoute,
        tripsByPlate: Map<String, List<TripHistoryEntry>>
    ): Map<String, String> {
        val dirs = route.directions
        if (dirs.isEmpty() || tripsByPlate.isEmpty()) return emptyMap()

        val dosyaSched = LinkedHashMap<String, HashMap<Int, MutableList<Int>>>()
        val dosyaBldCount = HashMap<String, IntArray>() // [bldYes, total]

        for (dIdx in dirs.indices) {
            for (trip in dirs[dIdx].trips) {
                val dosya = trip.dosya.trim()
                if (dosya.isEmpty()) continue
                val firstMin = trip.firstClockMinutes() ?: continue
                dosyaSched
                    .getOrPut(dosya) { HashMap() }
                    .getOrPut(dIdx) { ArrayList() }
                    .add(firstMin)
                val cnt = dosyaBldCount.getOrPut(dosya) { intArrayOf(0, 0) }
                cnt[1]++
                if (trip.bld.isNotBlank()) cnt[0]++
            }
        }
        if (dosyaSched.isEmpty()) return emptyMap()

        val dosyaList = dosyaSched.keys.sorted()
        val dosyaIsBld = HashMap<String, Boolean>(dosyaList.size)
        for (d in dosyaList) {
            val cnt = dosyaBldCount[d] ?: intArrayOf(0, 1)
            dosyaIsBld[d] = cnt[0] * 2 >= cnt[1]
        }
        val hasMixedBld = dosyaIsBld.values.any { it } && dosyaIsBld.values.any { !it }

        val plates = tripsByPlate.keys.sorted()
        val nDirs = dirs.size
        val orientations = if (nDirs == 2) listOf(false, true) else listOf(false)
        val unassignedCost = 24.0

        var bestMapping: Map<String, String> = emptyMap()
        var bestMatched = -1
        var bestTotalCost = Double.POSITIVE_INFINITY

        for (flipDir in orientations) {
            val costMatrix = Array(plates.size) { DoubleArray(dosyaList.size) { 1e6 } }

            for (pi in plates.indices) {
                val plate = plates[pi]
                val pTrips = tripsByPlate[plate].orEmpty()
                val pIsBld = FleetRepository.lookup(plate) != null

                val resolved = ArrayList<Pair<Int, List<Int>>>(pTrips.size)
                for (t in pTrips) {
                    val sm = t.startMinutes
                    if (sm < 0) continue
                    var dIdxs = matchDirectionIndices(route, t.fromStop)
                    if (dIdxs.isEmpty() && nDirs == 2) {
                        val mapped = when (t.dir.trim()) {
                            "0" -> if (flipDir) 1 else 0
                            "1" -> if (flipDir) 0 else 1
                            else -> null
                        }
                        if (mapped != null) dIdxs = listOf(mapped)
                    } else if (dIdxs.isEmpty() && nDirs == 1) {
                        dIdxs = listOf(0)
                    }
                    resolved.add(sm to dIdxs)
                }
                if (resolved.isEmpty()) continue

                for (di in dosyaList.indices) {
                    val dosya = dosyaList[di]
                    val schedByDir = dosyaSched[dosya] ?: continue
                    var matched = 0
                    var errSum = 0.0

                    for ((sm, dIdxs) in resolved) {
                        val cands: List<Int> = if (dIdxs.isNotEmpty()) {
                            dIdxs.flatMap { schedByDir[it].orEmpty() }
                        } else {
                            schedByDir.values.flatten()
                        }
                        if (cands.isEmpty()) continue
                        var minDiff = Int.MAX_VALUE
                        for (c in cands) {
                            val diff = circularMinDiff(sm, c)
                            if (diff < minDiff) minDiff = diff
                        }
                        if (minDiff <= 22) {
                            matched++
                            errSum += minDiff
                        }
                    }
                    if (matched == 0) continue

                    val avgErr = errSum / matched
                    val unmatchedRatio = (resolved.size - matched).toDouble() / resolved.size.toDouble()
                    if (unmatchedRatio > 0.65 && !(matched >= 3 && avgErr <= 10.0)) continue
                    if (matched == 1 && avgErr > 14.0) continue

                    // Oransal ceza: gün boyu 6-12 sefer yapan araçta 2-3 boş dönüş / yoğunluk gecikmesi
                    // yüzünden doğru dosyanın reddedilmesini engeller (örn. Ç10, Ç1, Ç3)
                    var cost = avgErr + unmatchedRatio * 14.0 - minOf(matched, 8) * 1.1
                    if (hasMixedBld && pIsBld != (dosyaIsBld[dosya] == true)) {
                        cost += 12.0
                    }
                    if (avgErr <= 16.5 && cost < unassignedCost) {
                        costMatrix[pi][di] = cost.coerceAtLeast(0.0)
                    }
                }
            }

            val assigned = hungarianMinAssignment(costMatrix, unassignedCost)
            var matchedCount = 0
            var totalCost = 0.0
            val mapping = HashMap<String, String>()
            for (i in assigned.indices) {
                val col = assigned[i]
                if (col >= 0) {
                    matchedCount++
                    totalCost += costMatrix[i][col]
                    mapping[plates[i]] = dosyaList[col]
                }
            }
            if (matchedCount > bestMatched || (matchedCount == bestMatched && totalCost < bestTotalCost)) {
                bestMatched = matchedCount
                bestTotalCost = totalCost
                bestMapping = mapping
            }
        }

        // Normal dosyalara atanmamış araçlar için hat notlarındaki İLAVE seferleri kontrol et
        // (örn. ÇT1 "İLAVE 17:00 M.A.E. DEVLET HASTANESİ - 144 TOKİ KEPEZ" -> 17 AEK 778)
        val ilaveMins = extractIlaveNoteMinutes(route)
        if (ilaveMins.isNotEmpty()) {
            val outWithIlave = HashMap(bestMapping)
            for (plate in plates) {
                if (plate in outWithIlave) continue
                val pTrips = tripsByPlate[plate].orEmpty()
                val matchesIlave = pTrips.any { t ->
                    val sm = t.startMinutes
                    sm >= 0 && ilaveMins.any { im -> circularMinDiff(sm, im) <= 22 }
                }
                if (matchesIlave) {
                    outWithIlave[plate] = "İlave"
                }
            }
            return outWithIlave
        }

        return bestMapping
    }

    private fun extractIlaveNoteMinutes(route: TimetableRoute): List<Int> {
        val timeRegex = Regex("\\b(\\d{1,2}:\\d{2})\\b")
        val out = ArrayList<Int>()
        for (note in route.notes) {
            if (!normalizeTr(note).contains("ILAVE")) continue
            for (m in timeRegex.findAll(note)) {
                val mins = parseClockMinutes(m.groupValues[1]) ?: continue
                out.add(mins)
            }
        }
        return out
    }

    private fun hungarianMinAssignment(
        costMatrix: Array<DoubleArray>,
        unassignedCost: Double
    ): IntArray {
        val nRows = costMatrix.size
        if (nRows == 0) return IntArray(0)
        val nCols = costMatrix[0].size
        val totalCols = nCols + nRows
        val inf = 1e9

        val u = DoubleArray(nRows + 1)
        val v = DoubleArray(totalCols + 1)
        val p = IntArray(totalCols + 1)
        val way = IntArray(totalCols + 1)

        for (i in 1..nRows) {
            p[0] = i
            var j0 = 0
            val minv = DoubleArray(totalCols + 1) { inf }
            val used = BooleanArray(totalCols + 1)
            while (true) {
                used[j0] = true
                val i0 = p[j0]
                var delta = inf
                var j1 = 0
                val rowCosts = costMatrix[i0 - 1]
                for (j in 1..totalCols) {
                    if (used[j]) continue
                    val cij = if (j <= nCols) {
                        rowCosts[j - 1]
                    } else {
                        if (j - nCols == i0) unassignedCost else unassignedCost + 0.01
                    }
                    val cur = cij - u[i0] - v[j]
                    if (cur < minv[j]) {
                        minv[j] = cur
                        way[j] = j0
                    }
                    if (minv[j] < delta) {
                        delta = minv[j]
                        j1 = j
                    }
                }
                for (j in 0..totalCols) {
                    if (used[j]) {
                        u[p[j]] += delta
                        v[j] -= delta
                    } else {
                        minv[j] -= delta
                    }
                }
                j0 = j1
                if (p[j0] == 0) break
            }
            while (true) {
                val j1 = way[j0]
                p[j0] = p[j1]
                j0 = j1
                if (j0 == 0) break
            }
        }

        val assigned = IntArray(nRows) { -1 }
        for (j in 1..nCols) {
            val row = p[j]
            if (row > 0 && costMatrix[row - 1][j - 1] < unassignedCost) {
                assigned[row - 1] = j - 1
            }
        }
        return assigned
    }

    private fun findRouteForDate(
        dateKey: String,
        normLine: String,
        db: TimetableDatabase
    ): TimetableRoute? {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdf.parse(dateKey) }.getOrNull() ?: return null
        val cal = Calendar.getInstance(trTimeZone).apply { time = parsed }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        val isFriday = dow == Calendar.FRIDAY

        val routeMap = LinkedHashMap<String, TimetableRoute>()
        val primary = if (isWeekend) db.weekend else db.weekday
        for (r in primary.routes) {
            routeMap[normalizeTr(r.code)] = r
        }
        if (isFriday) {
            for (r in db.friday.routes) {
                routeMap[normalizeTr(r.code)] = r
            }
        }
        DosyaEstimator.augmentCrossLineRoutes(routeMap)

        routeMap[normLine]?.let { return it }
        if (normLine.startsWith("C") && normLine.length >= 3 && normLine[1].isDigit()) {
            routeMap[normLine.substring(1)]?.let { return it }
        }
        if (normLine.isNotEmpty() && normLine[0].isDigit()) {
            routeMap["C$normLine"]?.let { return it }
        }
        return null
    }

    /**
     * Harita canlı güncellendikçe çağrılır; hareket halindeki araçların kalkışlarını
     * ertesi gün "Geçmiş Seferler"de görünmek üzere yerel günlük dosyaya kaydeder.
     */
    fun observeLiveSnapshot(
        context: Context,
        snapshot: TransitSnapshot,
        timetableDb: TimetableDatabase?,
        dosyaProvider: ((LiveBus) -> String?)? = null
    ) {
        if (snapshot.lines.isEmpty()) return
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val nowKey = todayDateKey()

        synchronized(lock) {
            if (timetableDb != null && timetableCacheDate != nowKey) {
                timetableDeparturesByLine = extractTodayDepartures(timetableDb)
                timetableCacheDate = nowKey
            }

            val activeByPlate = HashMap<String, Pair<LiveBus, LineDirectionData>>()
            for (lineData in snapshot.lines.values) {
                for (bus in lineData.buses) {
                    val plate = cleanPlate(bus.plate)
                    if (plate.isEmpty() || (bus.lat == 0.0 && bus.lng == 0.0)) continue
                    val prev = activeByPlate[plate]
                    if (prev == null) {
                        activeByPlate[plate] = bus to lineData
                    } else {
                        val curIdx = resolveStopIndex(bus, lineData)
                        val oldIdx = resolveStopIndex(prev.first, prev.second)
                        if (curIdx > oldIdx) {
                            activeByPlate[plate] = bus to lineData
                        }
                    }
                }
            }

            val dirtyDates = HashSet<String>()
            var newKnownPlateAdded = false
            ensureLocalKnownPlatesLoadedLocked(appCtx)

            for ((plate, pair) in activeByPlate) {
                if (localKnownPlates.add(plate)) {
                    newKnownPlateAdded = true
                }
                val (bus, lineData) = pair
                val stopCount = lineData.stops.size
                val stopIdx = resolveStopIndex(bus, lineData)
                val offsetSec = resolveOffsetSec(bus, lineData, stopIdx, stopCount)
                val firstStop = lineData.stops.firstOrNull()
                val distFromStart = if (firstStop != null) {
                    haversineMeters(bus.lat, bus.lng, firstStop.lat, firstStop.lng)
                } else {
                    999
                }
                val isParked = stopIdx == 0 && offsetSec <= 30 && distFromStart < 140
                val prev = busStates[plate]

                if (isParked) {
                    val sameLineDir = prev != null && prev.line == bus.line && prev.dir == bus.dir
                    val prevMax = prev?.maxStopIdx ?: 0
                    val prevWasFar = sameLineDir && stopCount >= 6 &&
                        prevMax >= maxOf(3, (stopCount * 0.45).toInt())
                    busStates[plate] = BusTrackState(
                        line = bus.line,
                        dir = bus.dir,
                        stopIdx = 0,
                        maxStopIdx = if (!sameLineDir || prevWasFar) 0 else prevMax,
                        isParked = true,
                        lastSeenMs = nowMs
                    )
                    continue
                }

                val justDeparted = prev != null &&
                    prev.line == bus.line &&
                    prev.dir == bus.dir &&
                    prev.isParked

                val effOffsetSec = if (justDeparted) {
                    offsetSec.coerceAtMost(180)
                } else {
                    offsetSec.coerceAtMost(95 * 60)
                }
                val depMs = nowMs - effOffsetSec * 1000L
                val (tripDate, rawStartMin) = dateKeyAndMinutes(depMs)
                val normLine = normalizeTr(bus.line)
                val snapTol = if (justDeparted) 3 else 5
                val finalStartMin = snapToTimetable(normLine, rawStartMin, snapTol)

                val isNewTrip = when {
                    prev == null -> true
                    justDeparted -> true
                    prev.line != bus.line || prev.dir != bus.dir -> true
                    (nowMs - prev.lastSeenMs) > 25 * 60 * 1000L -> true
                    stopCount >= 6 &&
                        prev.maxStopIdx >= maxOf(3, (stopCount * 0.45).toInt()) &&
                        stopIdx <= maxOf(3, (stopCount * 0.22).toInt()) -> true
                    else -> false
                }

                if (isNewTrip) {
                    val dayList = getOrLoadLocalDayLocked(appCtx, tripDate)
                    if (!isDuplicate(dayList, plate, normLine, bus.dir, finalStartMin)) {
                        val dosyaVal = dosyaProvider?.invoke(bus)?.trim().orEmpty()
                        val startStopName = firstStop?.name.orEmpty()
                        dayList.add(
                            TripHistoryEntry(
                                plate = plate,
                                line = bus.line,
                                startTime = formatClockMin(finalStartMin),
                                dir = bus.dir,
                                fromStop = startStopName,
                                dosya = dosyaVal,
                                isLocalLive = true
                            )
                        )
                        dirtyDates.add(tripDate)
                    }
                    busStates[plate] = BusTrackState(
                        line = bus.line,
                        dir = bus.dir,
                        stopIdx = stopIdx,
                        maxStopIdx = stopIdx,
                        isParked = false,
                        lastSeenMs = nowMs
                    )
                } else {
                    busStates[plate] = BusTrackState(
                        line = bus.line,
                        dir = bus.dir,
                        stopIdx = stopIdx,
                        maxStopIdx = maxOf(prev?.maxStopIdx ?: stopIdx, stopIdx),
                        isParked = false,
                        lastSeenMs = nowMs
                    )
                }
            }

            for (dateStr in dirtyDates) {
                saveLocalDayLocked(appCtx, dateStr)
            }
            if (dirtyDates.isNotEmpty()) {
                pruneOldLocalDaysLocked(appCtx)
            }
            if (newKnownPlateAdded) {
                saveLocalKnownPlatesLocked(appCtx)
            }
        }
    }

    /**
     * Sistemde bilinen tüm araç plakalarını döndürür (o gün çalışmayanlar dahil):
     * 1) FleetRepository'deki tüm Belediye & Kepez araçları
     * 2) GitHub `history/plates.json` arşivindeki tüm gözlemlenmiş plakalar (ÖHO dahil)
     * 3) Telefonda canlı haritada veya önbelleklenen günlerde görülmüş tüm plakalar
     */
    suspend fun fetchKnownPlates(context: Context, forceRefresh: Boolean = false): List<String> =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val baseUrl = appCtx.getString(R.string.history_remote_base_url).trim().trimEnd('/')
            val cacheFile = File(appCtx.filesDir, REMOTE_PLATES_CACHE_FILE)

            var remoteJson: JSONObject? = null
            if (baseUrl.startsWith("https://")) {
                val url = if (forceRefresh) {
                    "$baseUrl/plates.json?t=${System.currentTimeMillis()}"
                } else {
                    "$baseUrl/plates.json"
                }
                val fetched = httpGetText(url)
                if (fetched != null) {
                    remoteJson = runCatching { JSONObject(fetched) }.getOrNull()
                    if (remoteJson != null) {
                        runCatching { cacheFile.writeText(fetched) }
                    }
                }
            }
            if (remoteJson == null && cacheFile.exists()) {
                remoteJson = runCatching { JSONObject(cacheFile.readText()) }.getOrNull()
            }

            // normalizeTr(plate) -> temiz gösterim plakası
            val byNorm = LinkedHashMap<String, String>()
            fun addPlate(raw: String) {
                val clean = cleanPlate(raw)
                val norm = normalizeTr(clean)
                if (clean.isNotEmpty() && norm.isNotEmpty()) {
                    byNorm.putIfAbsent(norm, clean)
                }
            }

            // 1) Bundled/remote filo veritabanı (46+ belediye aracı)
            for (p in FleetRepository.allPlates()) {
                addPlate(p)
            }

            // 2) GitHub `plates.json`
            val rJson = remoteJson
            if (rJson != null) {
                val arr = rJson.optJSONArray("plates")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        addPlate(arr.optString(i))
                    }
                }
            }

            // 3) Yerelde görülen canlı plakalar + önbellekli günlük dosyalar
            synchronized(lock) {
                ensureLocalKnownPlatesLoadedLocked(appCtx)
                for (p in localKnownPlates) {
                    addPlate(p)
                }
                val dayFiles = appCtx.filesDir.listFiles { f ->
                    (f.name.startsWith(LOCAL_DAY_PREFIX) || f.name.startsWith(REMOTE_DAY_PREFIX)) &&
                        f.name.endsWith(".json")
                }.orEmpty()
                for (f in dayFiles) {
                    runCatching {
                        val arr = JSONObject(f.readText()).optJSONArray("trips") ?: return@runCatching
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            addPlate(o.optString("plate"))
                        }
                    }
                }
            }

            byNorm.values.sorted()
        }

    private fun ensureLocalKnownPlatesLoadedLocked(context: Context) {
        if (localKnownPlatesLoaded) return
        localKnownPlatesLoaded = true
        val file = File(context.filesDir, LOCAL_KNOWN_PLATES_FILE)
        if (!file.exists()) return
        runCatching {
            val arr = JSONObject(file.readText()).optJSONArray("plates") ?: return
            for (i in 0 until arr.length()) {
                val p = cleanPlate(arr.optString(i))
                if (p.isNotEmpty()) localKnownPlates.add(p)
            }
        }
    }

    private fun saveLocalKnownPlatesLocked(context: Context) {
        val file = File(context.filesDir, LOCAL_KNOWN_PLATES_FILE)
        runCatching {
            val arr = JSONArray()
            for (p in localKnownPlates.sorted()) {
                arr.put(p)
            }
            file.writeText(JSONObject().put("plates", arr).toString())
        }
    }

    /**
     * Yalnızca tamamlanmış geçmiş günlerin (bugün hariç, date < today) indeksini döner.
     */
    suspend fun fetchIndex(context: Context, forceRefresh: Boolean = false): TripHistoryIndex =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val baseUrl = appCtx.getString(R.string.history_remote_base_url).trim().trimEnd('/')
            val cacheFile = File(appCtx.filesDir, INDEX_CACHE_FILE)
            val today = todayDateKey()

            var remoteJson: JSONObject? = null
            var fromRemote = false

            if (baseUrl.startsWith("https://")) {
                val url = if (forceRefresh) {
                    "$baseUrl/index.json?t=${System.currentTimeMillis()}"
                } else {
                    "$baseUrl/index.json"
                }
                val fetched = httpGetText(url)
                if (fetched != null) {
                    remoteJson = runCatching { JSONObject(fetched) }.getOrNull()
                    if (remoteJson != null) {
                        fromRemote = true
                        runCatching { cacheFile.writeText(fetched) }
                    }
                }
            }

            if (remoteJson == null && cacheFile.exists()) {
                remoteJson = runCatching { JSONObject(cacheFile.readText()) }.getOrNull()
            }

            val dateMap = LinkedHashMap<String, TripHistoryDateMeta>()
            var updatedAt = ""

            val jsonObj = remoteJson
            if (jsonObj != null) {
                updatedAt = jsonObj.optString("updatedAt").trim()
                val arr = jsonObj.optJSONArray("dates")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val d = obj.optString("date").trim()
                        // 02.12.2026 öncesi, aynı gün (bugün) ve gelecek günler hariç!
                        if (d.length != 10 || d < MIN_HISTORY_DATE || d >= today) continue
                        dateMap[d] = TripHistoryDateMeta(
                            date = d,
                            count = obj.optInt("count", 0),
                            updatedAt = obj.optString("updatedAt").trim()
                        )
                    }
                }
            }

            // Yerelde birikmiş geçmiş günleri de (bugün hariç) indekse ekle
            synchronized(lock) {
                val localFiles = appCtx.filesDir.listFiles { f ->
                    f.name.startsWith(LOCAL_DAY_PREFIX) && f.name.endsWith(".json")
                }.orEmpty()
                for (f in localFiles) {
                    val d = f.name.removePrefix(LOCAL_DAY_PREFIX).removeSuffix(".json")
                    if (d.length != 10 || d < MIN_HISTORY_DATE || d >= today) continue
                    val localCount = getOrLoadLocalDayLocked(appCtx, d).size
                    if (localCount <= 0) continue
                    val existing = dateMap[d]
                    if (existing == null || localCount > existing.count) {
                        dateMap[d] = TripHistoryDateMeta(
                            date = d,
                            count = maxOf(localCount, existing?.count ?: 0),
                            updatedAt = existing?.updatedAt.orEmpty()
                        )
                    }
                }
            }

            val yesterday = yesterdayDateKey()
            if (yesterday >= MIN_HISTORY_DATE && yesterday !in dateMap) {
                dateMap[yesterday] = TripHistoryDateMeta(
                    date = yesterday,
                    count = 0,
                    updatedAt = updatedAt
                )
            }

            val sorted = dateMap.values.sortedByDescending { it.date }
            TripHistoryIndex(dates = sorted, updatedAt = updatedAt, fromRemote = fromRemote)
        }

    /**
     * Verilen geçmiş günün seferlerini getirir. Aynı gün (bugün) veya gelecek tarih
     * verilirse mantıken boş sonuç döner.
     */
    suspend fun fetchDay(
        context: Context,
        dateKey: String,
        forceRefresh: Boolean = false
    ): TripHistoryDayData = withContext(Dispatchers.IO) {
        if (!isSelectableHistoryDate(dateKey)) {
            return@withContext TripHistoryDayData(
                date = dateKey,
                updatedAt = "",
                trips = emptyList(),
                fromRemote = false,
                hasLocalMerge = false
            )
        }

        val appCtx = context.applicationContext
        val baseUrl = appCtx.getString(R.string.history_remote_base_url).trim().trimEnd('/')
        val remoteCache = File(appCtx.filesDir, "$REMOTE_DAY_PREFIX$dateKey.json")

        var remoteJson: JSONObject? = null
        var fromRemote = false

        val shouldFetchNetwork = forceRefresh || !remoteCache.exists()
        if (shouldFetchNetwork && baseUrl.startsWith("https://")) {
            val url = if (forceRefresh) {
                "$baseUrl/$dateKey.json?t=${System.currentTimeMillis()}"
            } else {
                "$baseUrl/$dateKey.json"
            }
            val fetched = httpGetText(url)
            if (fetched != null) {
                remoteJson = runCatching { JSONObject(fetched) }.getOrNull()
                if (remoteJson != null) {
                    fromRemote = true
                    runCatching { remoteCache.writeText(fetched) }
                }
            }
        }

        if (remoteJson == null && remoteCache.exists()) {
            remoteJson = runCatching { JSONObject(remoteCache.readText()) }.getOrNull()
        }

        val remoteTrips = ArrayList<TripHistoryEntry>()
        var updatedAt = ""
        val jsonObj = remoteJson
        if (jsonObj != null) {
            updatedAt = jsonObj.optString("updatedAt").trim()
            val arr = jsonObj.optJSONArray("trips")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val plate = cleanPlate(o.optString("plate"))
                    val line = o.optString("line").trim()
                    val st = o.optString("startTime").trim()
                    val dir = o.optString("dir").trim()
                    val fromStop = o.optString("from").trim()
                    val dosya = o.optString("dosya").trim()
                    if (plate.isNotEmpty() && line.isNotEmpty() && parseClockMinutes(st) != null) {
                        remoteTrips.add(
                            TripHistoryEntry(
                                plate = plate,
                                line = line,
                                startTime = st,
                                dir = dir,
                                fromStop = fromStop,
                                dosya = dosya,
                                isLocalLive = false
                            )
                        )
                    }
                }
            }
        }

        val localTrips: List<TripHistoryEntry> = synchronized(lock) {
            getOrLoadLocalDayLocked(appCtx, dateKey).toList()
        }

        val merged = ArrayList<TripHistoryEntry>(remoteTrips.size + localTrips.size)
        merged.addAll(remoteTrips)
        var hasLocalMerge = false

        for (local in localTrips) {
            if (!isDuplicate(merged, local.plate, local.normalizedLine, local.dir, local.startMinutes)) {
                merged.add(local)
                hasLocalMerge = true
            }
        }

        TripHistoryDayData(
            date = dateKey,
            updatedAt = updatedAt,
            trips = merged,
            fromRemote = fromRemote || remoteTrips.isNotEmpty(),
            hasLocalMerge = hasLocalMerge
        )
    }

    private fun httpGetText(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CanakkaleNext/1.1 (Android)")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()
        return try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrLoadLocalDayLocked(context: Context, dateKey: String): MutableList<TripHistoryEntry> {
        localDayMemory[dateKey]?.let { return it }
        val file = File(context.filesDir, "$LOCAL_DAY_PREFIX$dateKey.json")
        val list = ArrayList<TripHistoryEntry>()
        if (file.exists()) {
            runCatching {
                val root = JSONObject(file.readText())
                val arr = root.optJSONArray("trips")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val plate = cleanPlate(o.optString("plate"))
                        val line = o.optString("line").trim()
                        val st = o.optString("startTime").trim()
                        val dir = o.optString("dir").trim()
                        val fromStop = o.optString("from").trim()
                        val dosya = o.optString("dosya").trim()
                        if (plate.isNotEmpty() && line.isNotEmpty() && parseClockMinutes(st) != null) {
                            list.add(
                                TripHistoryEntry(
                                    plate = plate,
                                    line = line,
                                    startTime = st,
                                    dir = dir,
                                    fromStop = fromStop,
                                    dosya = dosya,
                                    isLocalLive = true
                                )
                            )
                        }
                    }
                }
            }
        }
        localDayMemory[dateKey] = list
        return list
    }

    private fun saveLocalDayLocked(context: Context, dateKey: String) {
        val list = localDayMemory[dateKey] ?: return
        val file = File(context.filesDir, "$LOCAL_DAY_PREFIX$dateKey.json")
        runCatching {
            val arr = JSONArray()
            for (t in list) {
                val obj = JSONObject()
                    .put("plate", t.plate)
                    .put("line", t.line)
                    .put("startTime", t.startTime)
                    .put("dir", t.dir)
                if (t.fromStop.isNotEmpty()) obj.put("from", t.fromStop)
                if (t.dosya.isNotEmpty()) obj.put("dosya", t.dosya)
                arr.put(obj)
            }
            val root = JSONObject()
                .put("date", dateKey)
                .put("trips", arr)
            file.writeText(root.toString())
        }
    }

    private fun pruneOldLocalDaysLocked(context: Context) {
        val cutoff = shiftDateKey(todayDateKey(), -LOCAL_RETENTION_DAYS)
        val files = context.filesDir.listFiles { f ->
            (f.name.startsWith(LOCAL_DAY_PREFIX) || f.name.startsWith(REMOTE_DAY_PREFIX)) &&
                f.name.endsWith(".json")
        }.orEmpty()
        for (f in files) {
            val stem = f.name
                .removePrefix(LOCAL_DAY_PREFIX)
                .removePrefix(REMOTE_DAY_PREFIX)
                .removeSuffix(".json")
            if (stem.length == 10 && stem < cutoff) {
                runCatching { f.delete() }
                localDayMemory.remove(stem)
            }
        }
    }

    private fun isDuplicate(
        existingList: List<TripHistoryEntry>,
        plate: String,
        normLine: String,
        dir: String,
        startMin: Int
    ): Boolean {
        if (startMin < 0) return true
        for (ex in existingList) {
            if (ex.plate != plate) continue
            if (ex.normalizedLine != normLine) continue
            if (ex.startMinutes < 0) continue
            val window = if (ex.dir.isEmpty() || dir.isEmpty() || ex.dir == dir) 22 else 8
            if (circularMinDiff(ex.startMinutes, startMin) <= window) return true
        }
        return false
    }

    private fun resolveStopIndex(bus: LiveBus, lineData: LineDirectionData): Int {
        val stops = lineData.stops
        if (stops.isEmpty()) return 1
        val byId = if (bus.stopId.isNotEmpty()) stops.indexOfFirst { it.id == bus.stopId } else -1
        var bestIdx = 0
        var bestDist = Int.MAX_VALUE
        for (i in stops.indices) {
            val d = haversineMeters(bus.lat, bus.lng, stops[i].lat, stops[i].lng)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        if (byId >= 0) {
            val sidDist = haversineMeters(bus.lat, bus.lng, stops[byId].lat, stops[byId].lng)
            if (sidDist > 400 && bestDist + 220 < sidDist) {
                return bestIdx
            }
            return byId
        }
        return if (bestDist <= 1500) bestIdx else 1
    }

    private fun resolveOffsetSec(
        bus: LiveBus,
        lineData: LineDirectionData,
        stopIdx: Int,
        stopCount: Int
    ): Int {
        if (stopIdx in 0 until stopCount) {
            val sid = lineData.stops[stopIdx].id
            lineData.stopOffsetsSec[sid]?.let { off ->
                if (stopIdx == 0 || off > 0) return off.coerceAtLeast(0)
            }
        }
        lineData.stopOffsetsSec[bus.stopId]?.let { off ->
            if (stopIdx == 0 || off > 0) return off.coerceAtLeast(0)
        }
        if (stopIdx <= 0) return 0
        if (stopCount > 1) {
            val progress = (stopIdx.toDouble() / (stopCount - 1).toDouble()).coerceIn(0.0, 1.0)
            return (progress * 28.0 * 60.0).roundToInt().coerceAtLeast(60)
        }
        return 0
    }

    private fun extractTodayDepartures(db: TimetableDatabase): Map<String, List<Int>> {
        val routeMap = LinkedHashMap<String, TimetableRoute>()
        val primary = if (isWeekdayToday()) db.weekday else db.weekend
        for (r in primary.routes) {
            routeMap[normalizeTr(r.code)] = r
        }
        if (isFridayToday()) {
            for (r in db.friday.routes) {
                routeMap[normalizeTr(r.code)] = r
            }
        }
        DosyaEstimator.augmentCrossLineRoutes(routeMap)

        val map = HashMap<String, List<Int>>()
        for ((code, r) in routeMap) {
            if (code.isEmpty()) continue
            val mins = HashSet<Int>()
            for (d in r.directions) {
                for (trip in d.trips) {
                    for (t in trip.times) {
                        val m = parseClockMinutes(t)
                        if (m != null) {
                            mins.add(m)
                            break
                        }
                    }
                }
            }
            if (mins.isNotEmpty()) map[code] = mins.sorted()
        }
        return map
    }

    private fun snapToTimetable(normLine: String, rawMin: Int, maxDiff: Int): Int {
        val candidates = timetableDeparturesByLine[normLine] ?: return rawMin
        var best = rawMin
        var bestDiff = maxDiff + 1
        for (m in candidates) {
            val diff = circularMinDiff(m, rawMin)
            if (diff < bestDiff) {
                bestDiff = diff
                best = m
            }
        }
        return if (bestDiff <= maxDiff) best else rawMin
    }

    private fun circularMinDiff(a: Int, b: Int): Int {
        val d = abs(a - b)
        return minOf(d, 1440 - d)
    }

    private fun dateKeyAndMinutes(epochMs: Long): Pair<String, Int> {
        val clockCal = Calendar.getInstance(trTimeZone).apply { timeInMillis = epochMs }
        val hh = clockCal.get(Calendar.HOUR_OF_DAY)
        val mm = clockCal.get(Calendar.MINUTE)

        val serviceCal = Calendar.getInstance(trTimeZone).apply {
            timeInMillis = epochMs
            add(Calendar.HOUR_OF_DAY, -SERVICE_DAY_CUTOFF_HOURS)
        }
        val y = serviceCal.get(Calendar.YEAR)
        val m = serviceCal.get(Calendar.MONTH) + 1
        val d = serviceCal.get(Calendar.DAY_OF_MONTH)
        val key = String.format(Locale.US, "%04d-%02d-%02d", y, m, d)
        return key to (hh * 60 + mm)
    }

    private fun formatClockMin(totalMin: Int): String {
        val m = ((totalMin % 1440) + 1440) % 1440
        return String.format(Locale.US, "%02d:%02d", m / 60, m % 60)
    }

    fun cleanPlate(raw: String): String =
        raw.trim().replace(Regex("[-\\s]+"), " ").uppercase(Locale.US)
}
