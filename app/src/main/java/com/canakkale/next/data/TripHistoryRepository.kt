package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.R
import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TR_LOCALE
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableDirection
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.TripHistoryDateMeta
import com.canakkale.next.model.TripHistoryDayData
import com.canakkale.next.model.TripHistoryEntry
import com.canakkale.next.model.TripHistoryIndex
import com.canakkale.next.model.haversineMeters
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
    /** Geçmiş sefer arşivi sınırsız saklanır (0 = silme yok). */
    private const val LOCAL_RETENTION_DAYS = 0
    /** İşletme günü 05:00'te başlar; 00:00-04:59 gece seferleri (Ç9 gece dahil) önceki güne yazılır. */
    private const val SERVICE_DAY_CUTOFF_HOURS = 5

    private val trLocale = TR_LOCALE
    private val trTimeZone = TimeZone.getTimeZone("Europe/Istanbul")
    private val explicitOhoPlateRe = Regex("^17HO?\\d+$")

    private fun isExplicitOhoPlate(plate: String, isBld: Boolean): Boolean =
        !isBld && explicitOhoPlateRe.matches(normalizeTr(plate))

    private fun isStrictBldCrossDosya(dosya: String): Boolean {
        val nd = normalizeTr(dosya)
        return nd.startsWith("C10") || nd.startsWith("C960")
    }

    private val stopAliases: Map<String, Set<String>> = mapOf(
        "ELBI" to setOf("ELBI", "HUSEYIN", "KAMPUS", "TERZIOGLU", "ARDES", "MUHENDISLIK"),
        "SSK" to setOf("SSK", "ESKISSK"),
        "GAZIMECLISI" to setOf("GAZIMECLISI", "MECLISI", "ESENLER"),
        "NUSRAT" to setOf("NUSRAT", "NUSRATYURDU", "BURSA"),
        "PARK17" to setOf("PARK", "PARK17", "960"),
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
    private var timetableRoutesByLine: Map<String, TimetableRoute> = emptyMap()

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
        if (norm.startsWith("ILAVE")) return "$clean Seferi"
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

        val routeByLine = HashMap<String, TimetableRoute?>()
        if (timetableDb != null) {
            for (normLine in byLine.keys) {
                routeByLine[normLine] = findRouteForDate(dateKey, normLine, timetableDb)
            }
        }

        // 1. Geçiş: Kaynak hatları (Ç10, 11K-E, Ç3EKS, 11K, 960) önce çözüp çapraz hat ipuçlarını topla
        val primaryLines = listOf("C10", "11KE", "C3EKS", "11K", "960")
        val sourceHints = HashMap<Pair<String, String>, String>()
        val firstPassSolved = HashMap<String, Map<String, String>>()
        for (pLine in primaryLines) {
            val tripsByPlate = byLine[pLine] ?: continue
            val route = routeByLine[pLine] ?: continue
            val solved = solveUniqueDosyasForLine(route, tripsByPlate)
            firstPassSolved[pLine] = solved
            for ((plate, rawDosya) in solved) {
                if ((tripsByPlate[plate]?.size ?: 0) >= 2 && rawDosya.isNotEmpty() && rawDosya.all { it.isDigit() }) {
                    sourceHints[plate to pLine] = rawDosya
                }
            }
        }

        // 2. Geçiş: Tüm hatları çapraz hat ipuçlarıyla birlikte nihai olarak çöz
        for ((normLine, tripsByPlate) in byLine) {
            val route = routeByLine[normLine]
            if (route != null) {
                val hasCrossDosyas = route.directions.any { d -> d.trips.any { '-' in it.dosya } }
                val solved = if (hasCrossDosyas && sourceHints.isNotEmpty()) {
                    solveUniqueDosyasForLine(route, tripsByPlate, sourceHints)
                } else {
                    firstPassSolved[normLine] ?: solveUniqueDosyasForLine(route, tripsByPlate)
                }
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

    private fun expandDirEndpointTokens(colText: String, titlePart: String): Set<String> {
        val toks = HashSet(expandStopTokens("$colText $titlePart"))
        val normCol = normalizeTr(colText)
        val normTitle = normalizeTr(titlePart)
        if (normCol.startsWith("CANAKKALE") || normTitle.startsWith("CANAKKALE")) {
            stopAliases["SSK"]?.let { toks.addAll(it) }
        }
        return toks
    }

    private fun matchDirectionIndices(route: TimetableRoute, startStop: String): List<Int> {
        val dirs = route.directions
        if (dirs.size <= 1) return if (dirs.isEmpty()) emptyList() else listOf(0)
        var sTok = expandStopTokens(startStop)
        if (sTok.isEmpty()) return emptyList()

        val dirPairs = ArrayList<Pair<Set<String>, Set<String>>>(dirs.size)
        for (d in dirs) {
            val colFirst = d.columns.firstOrNull().orEmpty()
            val colLast = d.columns.lastOrNull().orEmpty()
            val titleHead = d.title.substringBefore("→", colFirst)
            val titleTail = d.title.substringAfter("→", colLast)
            dirPairs.add(
                expandDirEndpointTokens(colFirst, titleHead) to
                    expandDirEndpointTokens(colLast, titleTail)
            )
        }
        val hasDardanos = dirPairs.any { (cs, ce) -> "DARDANOS" in cs || "DARDANOS" in ce }
        if (!hasDardanos && "DARDANOS" in sTok) {
            val ext = HashSet(sTok)
            stopAliases["TOKI"]?.let { ext.addAll(it) }
            sTok = ext
        }

        val scores = IntArray(dirs.size)
        for (idx in dirPairs.indices) {
            val (cStart, cEnd) = dirPairs[idx]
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

    private fun inferDosyaOperator(dosya: String, bldRatio: Double, kpzRatio: Double): String {
        val normD = normalizeTr(dosya)
        if (normD == "KPZBLD" || kpzRatio >= 0.5) return "KPZ_BLD"
        if (normD == "BLD" || bldRatio >= 0.5) return "BLD"
        if (normD.startsWith("C10") || normD.startsWith("C960")) return "BLD"
        return "OHO"
    }

    private fun isKepezBldPlate(plate: String): Boolean {
        val info = FleetRepository.lookup(plate) ?: return false
        return info.badge.contains("KPZ", ignoreCase = true) ||
            info.operator.contains("Kepez", ignoreCase = true)
    }

    private fun isBelediyePlate(plate: String): Boolean {
        val info = FleetRepository.lookup(plate) ?: return false
        return info.badge.contains("KPZ", ignoreCase = true) ||
            info.badge.contains("BLD", ignoreCase = true) ||
            info.operator.contains("Belediye", ignoreCase = true) ||
            info.operator.contains("Kepez", ignoreCase = true)
    }

    private fun firstDepartureMinutes(times: List<String>): Int? {
        var firstCol = -1
        var firstMin: Int? = null
        for (i in times.indices) {
            val m = parseClockMinutes(times[i])
            if (m != null) {
                firstCol = i
                firstMin = m
                break
            }
        }
        if (firstMin == null) return null
        if (times.size >= 2 && firstCol == times.lastIndex) return null
        return firstMin
    }

    private fun estimateRouteHeadwayMin(route: TimetableRoute): Int {
        val firstDir = route.directions.firstOrNull() ?: return 30
        val ordered = firstDir.trips
            .mapNotNull { it.firstClockMinutes() }
            .map { if (it < SERVICE_DAY_CUTOFF_HOURS * 60) it + 1440 else it }
            .distinct()
            .sorted()
        if (ordered.size < 3) return 30
        val gaps = ArrayList<Int>()
        for (i in 1 until ordered.size) {
            val g = ordered[i] - ordered[i - 1]
            if (g in 3..90) gaps.add(g)
        }
        if (gaps.isEmpty()) return 30
        gaps.sort()
        return gaps[gaps.size / 2]
    }

    private fun estimateRouteDurationMin(route: TimetableRoute?, dirIdx: Int? = null): Int {
        if (route == null) return 35
        val targets = if (dirIdx != null && dirIdx in route.directions.indices) {
            listOf(route.directions[dirIdx])
        } else {
            route.directions
        }
        val durs = ArrayList<Int>()
        for (d in targets) {
            for (tr in d.trips) {
                val valid = tr.times.mapNotNull { parseClockMinutes(it) }
                if (valid.size >= 2) {
                    val diff = ((valid.last() - valid.first()) % 1440 + 1440) % 1440
                    if (diff in 12..115) durs.add(diff)
                }
            }
        }
        if (durs.isEmpty()) return 35
        durs.sort()
        return durs[durs.size / 2]
    }

    private data class UniqueTripMatch(
        val matched: Int,
        val errSum: Double,
        val gainSum: Double,
        val slots: Set<Pair<Int, Int>>
    )

    private fun matchTripsUnique(
        resolved: List<Pair<Int, List<Int>>>,
        schedByDir: Map<Int, List<Int>>,
        maxDiff: Int
    ): UniqueTripMatch {
        data class CandPair(val diff: Int, val ti: Int, val di: Int, val si: Int)
        val pairs = ArrayList<CandPair>()
        for (ti in resolved.indices) {
            val (sm, dIdxs) = resolved[ti]
            val targetDirs = if (dIdxs.isNotEmpty()) dIdxs else schedByDir.keys.toList()
            for (di in targetDirs) {
                val cands = schedByDir[di].orEmpty()
                for (si in cands.indices) {
                    val diff = circularMinDiff(sm, cands[si])
                    if (diff <= maxDiff) {
                        pairs.add(CandPair(diff, ti, di, si))
                    }
                }
            }
        }
        if (pairs.isEmpty()) return UniqueTripMatch(0, 0.0, 0.0, emptySet())
        pairs.sortWith(compareBy<CandPair> { it.diff }.thenBy { it.ti }.thenBy { it.di }.thenBy { it.si })
        val usedT = HashSet<Int>()
        val usedS = HashSet<Pair<Int, Int>>()
        var matched = 0
        var errSum = 0.0
        var gainSum = 0.0
        for (p in pairs) {
            val slot = p.di to p.si
            if (p.ti in usedT || slot in usedS) continue
            usedT.add(p.ti)
            usedS.add(slot)
            matched++
            errSum += p.diff
            gainSum += maxOf(1.0, 12.5 - p.diff * 0.78 - 0.012 * p.diff * p.diff)
        }
        return UniqueTripMatch(matched, errSum, gainSum, usedS)
    }

    private fun parseCrossLineSource(dosya: String): Pair<String, String>? {
        val dash = dosya.lastIndexOf('-')
        if (dash <= 0 || dash >= dosya.lastIndex) return null
        val srcNorm = normalizeTr(dosya.substring(0, dash))
        val srcNum = dosya.substring(dash + 1).trim()
        if (srcNorm.isEmpty() || srcNum.isEmpty() || !srcNum.all { it.isDigit() }) return null
        val srcLine = when (srcNorm) {
            "C11KE", "11KE" -> "11KE"
            "C11K", "11K" -> "11K"
            "C3E" -> "C3EKS"
            "C960" -> "960"
            else -> srcNorm
        }
        return srcLine to srcNum
    }

    private fun solveUniqueDosyasForLine(
        route: TimetableRoute,
        tripsByPlate: Map<String, List<TripHistoryEntry>>,
        sourceHints: Map<Pair<String, String>, String> = emptyMap()
    ): Map<String, String> {
        val dirs = route.directions
        if (dirs.isEmpty() || tripsByPlate.isEmpty()) return emptyMap()

        val dosyaSched = LinkedHashMap<String, HashMap<Int, MutableList<Int>>>()
        val dosyaOpCount = HashMap<String, IntArray>() // [bldYes, kpzYes, total]
        val ilaveMins = ArrayList<Int>()

        for (dIdx in dirs.indices) {
            for (trip in dirs[dIdx].trips) {
                val rawDosya = trip.dosya.trim()
                val rawBld = trip.bld.trim()
                val firstMin = firstDepartureMinutes(trip.times) ?: continue

                val normD = normalizeTr(rawDosya)
                if (normD == "ILAVE") {
                    ilaveMins.add(firstMin)
                    continue
                }
                val key = rawDosya.ifEmpty { rawBld }
                if (key.isEmpty()) continue

                dosyaSched
                    .getOrPut(key) { HashMap() }
                    .getOrPut(dIdx) { ArrayList() }
                    .add(firstMin)
                val cnt = dosyaOpCount.getOrPut(key) { intArrayOf(0, 0, 0) }
                cnt[2]++
                val bu = rawBld.uppercase(Locale.US)
                if ("KPZ" in bu) {
                    cnt[1]++
                    cnt[0]++
                } else if ("BLD" in bu) {
                    cnt[0]++
                }
            }
        }
        ilaveMins.addAll(extractIlaveNoteMinutes(route))

        val plates = tripsByPlate.keys.sorted()
        if (dosyaSched.isEmpty() && ilaveMins.isEmpty()) return emptyMap()

        val dosyaList = dosyaSched.keys.sorted()
        val dosyaOp = HashMap<String, String>(dosyaList.size)
        for (d in dosyaList) {
            val cnt = dosyaOpCount[d] ?: intArrayOf(0, 0, 1)
            val tot = maxOf(1, cnt[2]).toDouble()
            dosyaOp[d] = inferDosyaOperator(d, cnt[0] / tot, cnt[1] / tot)
        }
        val hasKpzDosya = dosyaOp.values.any { it == "KPZ_BLD" }
        val hasBldDosya = dosyaOp.values.any { it == "BLD" }
        val hasOhoDosya = dosyaOp.values.any { it == "OHO" }
        val hasMixedBld = (hasBldDosya || hasKpzDosya) && hasOhoDosya

        val headway = estimateRouteHeadwayMin(route)
        val maxDiff = when {
            headway <= 10 -> 15
            headway <= 15 -> 17
            else -> 20
        }

        val nDirs = dirs.size
        val orientations = if (nDirs == 2) listOf(false, true) else listOf(false)
        val unassignedCost = 200.0
        val infCost = 1e6

        var bestMapping = HashMap<String, String>()
        var bestSlotsByDosya = HashMap<String, MutableSet<Pair<Int, Int>>>()
        var bestResolvedByPlate = HashMap<String, List<Pair<Int, List<Int>>>>()
        var bestTotalObj = Double.POSITIVE_INFINITY

        if (dosyaList.isNotEmpty()) {
            for (flipDir in orientations) {
                val costMatrix = Array(plates.size) { DoubleArray(dosyaList.size) { infCost } }
                val slotsMatrix = Array(plates.size) { Array<Set<Pair<Int, Int>>>(dosyaList.size) { emptySet() } }
                val resolvedByPlate = HashMap<String, List<Pair<Int, List<Int>>>>(plates.size)

                for (pi in plates.indices) {
                    val plate = plates[pi]
                    val pTrips = tripsByPlate[plate].orEmpty()
                    val pIsKpz = isKepezBldPlate(plate)
                    val pIsBld = isBelediyePlate(plate)
                    val pIsExplicitOho = isExplicitOhoPlate(plate, pIsBld)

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
                    resolvedByPlate[plate] = resolved
                    if (resolved.isEmpty()) continue

                    val isSingleDosya = dosyaList.size == 1
                    for (di in dosyaList.indices) {
                        val dosya = dosyaList[di]
                        val schedByDir = dosyaSched[dosya] ?: continue
                        val res = matchTripsUnique(resolved, schedByDir, maxDiff)
                        if (res.matched == 0) continue

                        val totalObs = resolved.size
                        val avgErr = res.errSum / res.matched
                        val unmatchedCnt = totalObs - res.matched
                        val unmatchedRatio = unmatchedCnt.toDouble() / totalObs.toDouble()

                        val crossSrc = if (sourceHints.isNotEmpty()) parseCrossLineSource(dosya) else null
                        val crossKnown = if (crossSrc != null) sourceHints[plate to crossSrc.first] else null
                        val crossMatches = crossKnown != null && crossSrc != null && crossKnown == crossSrc.second
                        val crossConflicts = crossKnown != null && !crossMatches

                        if (unmatchedRatio > 0.70 && !(res.matched >= 3 && avgErr <= 9.0) && !crossMatches) continue
                        val singleMatchMaxErr = if (isSingleDosya || crossMatches) 18.0 else minOf(10.0, maxDiff.toDouble())
                        if (res.matched == 1 && avgErr > singleMatchMaxErr) continue
                        val overallMaxErr = if (isSingleDosya || crossMatches) 18.0 else 14.5
                        if (avgErr > overallMaxErr) continue

                        val op = dosyaOp[dosya] ?: "OHO"
                        if (op == "KPZ_BLD" && !pIsKpz) continue
                        if (isStrictBldCrossDosya(dosya) && !pIsBld) continue
                        val opAdj = when {
                            hasKpzDosya && pIsKpz -> if (op == "KPZ_BLD") -14.0 else 35.0
                            hasMixedBld && pIsBld && op == "OHO" -> 22.0
                            pIsExplicitOho && (op == "BLD" || op == "KPZ_BLD") -> 40.0
                            hasMixedBld && !pIsBld && (op == "BLD" || op == "KPZ_BLD") -> 26.0
                            else -> 0.0
                        }
                        val crossAdj = when {
                            crossMatches -> -14.0
                            crossConflicts -> 18.0
                            else -> 0.0
                        }

                        val gain = if (res.matched == 1) {
                            if (isSingleDosya || crossMatches) maxOf(4.5, 14.0 - avgErr * 0.45) else maxOf(0.5, 6.0 - avgErr * 0.55)
                        } else {
                            res.gainSum
                        }
                        val unmatchedPen = if (isSingleDosya) {
                            unmatchedCnt * 0.8 + unmatchedRatio * 2.0
                        } else {
                            unmatchedCnt * 2.2 + unmatchedRatio * 8.0
                        }
                        val cost = unassignedCost - gain + unmatchedPen + opAdj + crossAdj

                        if (cost < unassignedCost - 0.5) {
                            costMatrix[pi][di] = cost
                            slotsMatrix[pi][di] = res.slots
                        }
                    }
                }

                val assigned = hungarianMinAssignment(costMatrix, unassignedCost)
                var totalObj = 0.0
                val mapping = HashMap<String, String>()
                val usedSlots = HashMap<String, MutableSet<Pair<Int, Int>>>()
                for (i in assigned.indices) {
                    val col = assigned[i]
                    if (col >= 0) {
                        totalObj += costMatrix[i][col]
                        val dName = dosyaList[col]
                        mapping[plates[i]] = dName
                        usedSlots.getOrPut(dName) { HashSet() }.addAll(slotsMatrix[i][col])
                    } else {
                        totalObj += unassignedCost
                    }
                }
                if (totalObj < bestTotalObj) {
                    bestTotalObj = totalObj
                    bestMapping = mapping
                    bestSlotsByDosya = usedSlots
                    bestResolvedByPlate = resolvedByPlate
                }
            }
        }

        // 2. Aşama (a): İlave seferler (trips içindeki 'İlave' + hat notları)
        if (ilaveMins.isNotEmpty()) {
            for (plate in plates) {
                if (plate in bestMapping) continue
                val pTrips = tripsByPlate[plate].orEmpty()
                val matchesIlave = pTrips.any { t ->
                    val sm = t.startMinutes
                    sm >= 0 && ilaveMins.any { im -> circularMinDiff(sm, im) <= 18 }
                }
                if (matchesIlave) {
                    bestMapping[plate] = "İlave"
                }
            }
        }

        // 2. Aşama (b): Çakışmayan saatlerde vardiya/arıza yedeği olarak çalışan araçlar
        if (dosyaList.isNotEmpty()) {
            for (plate in plates) {
                if (plate in bestMapping) continue
                val resolved = bestResolvedByPlate[plate].orEmpty()
                if (resolved.isEmpty()) continue
                val pIsKpz = isKepezBldPlate(plate)
                val pIsBld = isBelediyePlate(plate)
                val pIsExplicitOho = isExplicitOhoPlate(plate, pIsBld)

                var bestBackupDosya = ""
                var bestBackupScore = Double.POSITIVE_INFINITY
                var bestBackupSlots: Set<Pair<Int, Int>> = emptySet()

                for (dosya in dosyaList) {
                    val op = dosyaOp[dosya] ?: "OHO"
                    if (op == "KPZ_BLD" && !pIsKpz) continue
                    if (isStrictBldCrossDosya(dosya) && !pIsBld) continue
                    val crossSrc = if (sourceHints.isNotEmpty()) parseCrossLineSource(dosya) else null
                    val crossKnown = if (crossSrc != null) sourceHints[plate to crossSrc.first] else null
                    if (crossKnown != null && crossSrc != null && crossKnown != crossSrc.second) continue
                    val opMismatch = (hasMixedBld && pIsBld && op == "OHO") ||
                        (!pIsBld && (op == "BLD" || op == "KPZ_BLD") && (hasMixedBld || pIsExplicitOho))

                    val schedByDir = dosyaSched[dosya] ?: continue
                    val res = matchTripsUnique(resolved, schedByDir, minOf(maxDiff, 16))
                    if (res.matched == 0) continue

                    val takenSlots = bestSlotsByDosya[dosya].orEmpty()
                    val freeSlots = res.slots - takenSlots
                    if (freeSlots.isEmpty()) continue
                    if (freeSlots.size < maxOf(1, (res.matched + 1) / 2)) continue

                    val avgErr = res.errSum / res.matched
                    if (opMismatch) {
                        if (!(freeSlots.size >= 2 && avgErr <= 4.0 && res.matched.toDouble() / resolved.size >= 0.70)) {
                            continue
                        }
                    }
                    if (res.matched == 1 && avgErr > 5.0) continue
                    if (res.matched >= 2 && avgErr > 10.0) continue
                    if (resolved.size >= 3 && res.matched.toDouble() / resolved.size < 0.40 && !(freeSlots.size >= 2 && avgErr <= 3.0)) continue

                    val score = avgErr - freeSlots.size * 3.5 + if (opMismatch) 6.0 else 0.0
                    if (score < bestBackupScore) {
                        bestBackupScore = score
                        bestBackupDosya = dosya
                        bestBackupSlots = freeSlots
                    }
                }

                if (bestBackupDosya.isNotEmpty()) {
                    bestMapping[plate] = bestBackupDosya
                    bestSlotsByDosya.getOrPut(bestBackupDosya) { HashSet() }.addAll(bestBackupSlots)
                }
            }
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
                timetableRoutesByLine = buildTodayRouteMap(timetableDb)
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
                // Garaj sahası içindeki araçlar için sahte sefer kaydı oluşturma
                if (GarageRepository.isPhysicallyInGarage(plate) ||
                    GarageRepository.isInsideGarageZone(plate, bus, snapshot)
                ) {
                    continue
                }
                val stopCount = lineData.stops.size
                val stopIdx = resolveStopIndex(bus, lineData)
                val firstStop = lineData.stops.firstOrNull()
                val startStopName = firstStop?.name.orEmpty()
                val normLine = normalizeTr(bus.line)
                val ttRoute = resolveRouteFromMap(timetableRoutesByLine, normLine)
                val matchedDirIdx = if (ttRoute != null) matchDirectionIndices(ttRoute, startStopName).singleOrNull() else null
                val matchedTtDir = if (ttRoute != null && matchedDirIdx != null && matchedDirIdx in ttRoute.directions.indices) {
                    ttRoute.directions[matchedDirIdx]
                } else null
                val routeDurMin = estimateRouteDurationMin(ttRoute, matchedDirIdx)
                val offsetSec = resolveOffsetSec(bus, lineData, stopIdx, stopCount, routeDurMin, matchedTtDir)
                val distFromStart = if (firstStop != null) {
                    haversineMeters(bus.lat, bus.lng, firstStop.lat, firstStop.lng)
                } else {
                    999
                }
                val prev = busStates[plate]
                val isStagingBay = stopCount >= 6 &&
                    stopIdx == 1 &&
                    offsetSec <= 90 &&
                    distFromStart < 650 &&
                    (prev == null || prev.isParked || prev.line != bus.line || prev.dir != bus.dir || prev.maxStopIdx <= 1)
                val isParked = (stopIdx == 0 && offsetSec <= 60 && (distFromStart < 380 || (prev == null && distFromStart < 550))) ||
                    isStagingBay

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

                val prevAgeMs = if (prev != null) nowMs - prev.lastSeenMs else Long.MAX_VALUE
                val leftParked = prev != null &&
                    prev.line == bus.line &&
                    prev.dir == bus.dir &&
                    prev.isParked
                val justDeparted = leftParked && prevAgeMs in 1L..180_000L

                val effOffsetSec = if (justDeparted) {
                    offsetSec.coerceAtMost(maxOf(120, (prevAgeMs / 1000L).toInt() + 30))
                } else {
                    offsetSec.coerceAtMost(95 * 60)
                }
                val depMs = nowMs - effOffsetSec * 1000L
                val (tripDate, rawStartMin) = dateKeyAndMinutes(depMs)
                val headwayMin = if (ttRoute != null) estimateRouteHeadwayMin(ttRoute) else 30
                val snapTol = when {
                    headwayMin <= 10 -> if (justDeparted) 2 else 1
                    headwayMin <= 18 -> if (justDeparted) 2 else 3
                    else -> if (justDeparted) 3 else 4
                }
                val finalStartMin = snapToTimetable(ttRoute, matchedDirIdx, rawStartMin, snapTol)

                val isNewTrip = when {
                    prev == null -> true
                    leftParked -> true
                    prev.line != bus.line || prev.dir != bus.dir -> true
                    (nowMs - prev.lastSeenMs) > 25 * 60 * 1000L -> true
                    stopCount >= 6 &&
                        prev.maxStopIdx >= maxOf(3, (stopCount * 0.45).toInt()) &&
                        stopIdx <= maxOf(3, (stopCount * 0.22).toInt()) -> true
                    else -> false
                }

                if (isNewTrip) {
                    val dayList = getOrLoadLocalDayLocked(appCtx, tripDate)
                    if (!isDuplicate(dayList, plate, normLine, bus.dir, finalStartMin, routeDurMin)) {
                        val dosyaVal = dosyaProvider?.invoke(bus)?.trim().orEmpty()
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
        if (LOCAL_RETENTION_DAYS <= 0) return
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
        startMin: Int,
        routeDurMin: Int = 35
    ): Boolean {
        if (startMin < 0) return true
        val sameDirWindow = (routeDurMin * 0.72).roundToInt().coerceIn(22, 55)
        for (ex in existingList) {
            if (ex.plate != plate) continue
            if (ex.normalizedLine != normLine) continue
            if (ex.startMinutes < 0) continue
            val window = if (ex.dir.isEmpty() || dir.isEmpty() || ex.dir == dir) sameDirWindow else 8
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

    private fun buildClampedCumDist(lineData: LineDirectionData): Pair<DoubleArray, Double> {
        val stops = lineData.stops
        val n = stops.size
        val arr = DoubleArray(n)
        if (n < 2) return arr to 1.0
        val segs = DoubleArray(n - 1) { i ->
            haversineMeters(stops[i].lat, stops[i].lng, stops[i + 1].lat, stops[i + 1].lng).toDouble()
        }
        // Geometrik üçgen-sıçrama filtresi: hatalı durak koordinatlarını düzeltirken gerçek otoyol geçişlerini korur
        for (i in 1 until n - 1) {
            val dPrev = segs[i - 1]
            val dNext = segs[i]
            if (dPrev > 1200.0 && dNext > 1200.0) {
                val bypass = haversineMeters(stops[i - 1].lat, stops[i - 1].lng, stops[i + 1].lat, stops[i + 1].lng).toDouble()
                if (bypass < 0.45 * (dPrev + dNext)) {
                    val half = (bypass / 2.0).coerceAtLeast(30.0)
                    segs[i - 1] = half
                    segs[i] = half
                }
            }
        }
        for (i in 1 until n) {
            arr[i] = arr[i - 1] + segs[i - 1].coerceAtLeast(30.0)
        }
        val total = arr.lastOrNull()?.takeIf { it > 10.0 } ?: 1.0
        return arr to total
    }

    private fun resolveColumnStopIndex(
        lineData: LineDirectionData,
        colName: String
    ): Int {
        val stops = lineData.stops
        if (stops.size < 3 || colName.isBlank()) return -1
        val genericWords = setOf(
            "KALKIS", "VARIS", "DURAK", "DURAGI", "SON", "ILK", "SAAT", "SAATI",
            "HASTANE", "HASTANESI", "FAKULTESI", "CADDESI", "SOKAK", "MAHALLESI", "MEVKII"
        )
        val colWords = colName
            .split(Regex("[\\s/\\-.,()]+"))
            .map { normalizeTr(it) }
            .filter { it.length >= 2 && it !in genericWords }
        val colClean = colWords.joinToString("")
        val colAliases = expandStopTokens(colName)
        if (colClean.isEmpty() && colAliases.isEmpty()) return -1

        val specificColWords = colWords.filter { it != "KEPEZ" }
        var bestIdx = -1
        var bestScore = 0
        for (i in stops.indices) {
            val stopNorm = normalizeTr(stops[i].name)
            if (stopNorm.isEmpty()) continue
            var score = 0
            if (colClean.length >= 4 && stopNorm == colClean) {
                score += 120
            } else if (colClean.length >= 5 && (stopNorm.contains(colClean) || colClean.contains(stopNorm))) {
                score += 80
            }
            for (w in specificColWords) {
                if (w.length >= 3 && stopNorm.contains(w)) score += 35
            }
            if ("KEPEZ" in colWords && stopNorm.contains("KEPEZ")) {
                score += if (specificColWords.isEmpty()) 30 else 8
            }
            if (colClean == "KEPEZMEYDAN" && stopNorm.contains("KEPEZBELEDIYE")) {
                score += 45
            }
            if (score == 0 && (colClean.contains("ARASTIRMA") || colClean.contains("ARASTIMA"))) {
                if (stopNorm.contains("TIPFAK") || stopNorm.contains("ARASTIRMA")) score += 45
                else if (stopNorm.contains("KRES")) score += 30
            }
            if (score == 0 && colAliases.isNotEmpty()) {
                val sToks = expandStopTokens(stops[i].name)
                val aliasHits = colAliases.count { it in sToks }
                if (aliasHits > 0) score += aliasHits * 6
            }
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return if (bestScore >= 25) bestIdx else -1
    }

    private fun buildDirectionCheckpointAnchors(
        lineData: LineDirectionData,
        cumDist: DoubleArray,
        ttDir: TimetableDirection?
    ): List<Pair<Int, Double>> {
        val stops = lineData.stops
        if (ttDir == null || stops.size < 3 || cumDist.size != stops.size) return emptyList()
        val cols = ttDir.columns
        val trips = ttDir.trips
        if (cols.size < 3 || trips.isEmpty()) return emptyList()

        val colStopIdxs = IntArray(cols.size) { ci ->
            when (ci) {
                0 -> 0
                cols.lastIndex -> stops.lastIndex
                else -> resolveColumnStopIndex(lineData, cols[ci])
            }
        }
        val colDeltas = Array(cols.size) { ArrayList<Int>() }
        val cutoffMin = SERVICE_DAY_CUTOFF_HOURS * 60
        for (tr in trips) {
            if (tr.times.isEmpty()) continue
            val t0 = parseClockMinutes(tr.times[0]) ?: continue
            colDeltas[0].add(0)
            val t0Eff = if (t0 < cutoffMin) t0 + 1440 else t0
            var prevEff = t0Eff
            val limit = minOf(cols.size, tr.times.size)
            for (ci in 1 until limit) {
                val tm = parseClockMinutes(tr.times[ci]) ?: continue
                var eff = if (tm < cutoffMin) tm + 1440 else tm
                if (eff < prevEff - 720) eff += 1440
                val delta = eff - t0Eff
                if (delta in 1..120) {
                    colDeltas[ci].add(delta)
                    prevEff = eff
                }
            }
        }

        val rawAnchors = ArrayList<Pair<Int, Double>>(cols.size)
        for (ci in cols.indices) {
            val si = colStopIdxs[ci]
            val deltas = colDeltas[ci]
            if (si < 0 || deltas.isEmpty()) continue
            if (ci > 0 && deltas.size < 2 && trips.size >= 3) continue
            deltas.sort()
            val medMin = deltas[deltas.size / 2].toDouble()
            if (rawAnchors.isEmpty() || (si > rawAnchors.last().first && medMin > rawAnchors.last().second)) {
                rawAnchors.add(si to medMin)
            }
        }
        if (rawAnchors.size < 3) return emptyList()

        val cleaned = ArrayList<Pair<Int, Double>>(rawAnchors.size)
        cleaned.add(rawAnchors.first())
        for (k in 1 until rawAnchors.lastIndex) {
            val (si, tm) = rawAnchors[k]
            val (prevSi, prevTm) = cleaned.last()
            val segM = cumDist[si] - cumDist[prevSi]
            val dtMin = tm - prevTm
            val speedKmh = if (dtMin > 0.0) (segM / 1000.0) / (dtMin / 60.0) else 99.0
            if ((si - prevSi <= 2 && speedKmh < 10.0) || (segM < 1800.0 && speedKmh < 8.5)) {
                continue
            }
            cleaned.add(si to tm)
        }
        cleaned.add(rawAnchors.last())
        return if (cleaned.size >= 3) cleaned else emptyList()
    }

    private fun interpolateCheckpointOffsetSec(
        anchors: List<Pair<Int, Double>>,
        cumDist: DoubleArray,
        stopIdx: Int
    ): Int {
        if (anchors.isEmpty()) return 0
        if (stopIdx <= anchors.first().first) return (anchors.first().second * 60.0).roundToInt().coerceAtLeast(0)
        if (stopIdx >= anchors.last().first) return (anchors.last().second * 60.0).roundToInt().coerceAtLeast(60)
        for (ai in 0 until anchors.lastIndex) {
            val (s0, t0) = anchors[ai]
            val (s1, t1) = anchors[ai + 1]
            if (stopIdx in s0..s1) {
                val segD = cumDist[s1] - cumDist[s0]
                val fDist = if (segD > 10.0) {
                    ((cumDist[stopIdx] - cumDist[s0]) / segD).coerceIn(0.0, 1.0)
                } else {
                    ((stopIdx - s0).toDouble() / maxOf(1, s1 - s0).toDouble()).coerceIn(0.0, 1.0)
                }
                val fIdx = ((stopIdx - s0).toDouble() / maxOf(1, s1 - s0).toDouble()).coerceIn(0.0, 1.0)
                val frac = (0.70 * fDist + 0.30 * fIdx).coerceIn(0.0, 1.0)
                return ((t0 + frac * (t1 - t0)) * 60.0).roundToInt().coerceAtLeast(60)
            }
        }
        return 0
    }

    private fun resolveOffsetSec(
        bus: LiveBus,
        lineData: LineDirectionData,
        stopIdx: Int,
        stopCount: Int,
        routeDurMin: Int = 35,
        ttDir: TimetableDirection? = null
    ): Int {
        if (stopIdx <= 0) return 0
        val (cumDist, totalDist) = buildClampedCumDist(lineData)
        val lastSid = lineData.stops.lastOrNull()?.id.orEmpty()
        val lastOff = lineData.stopOffsetsSec[lastSid]
            ?: lineData.stopOffsetsSec.values.maxOrNull()
            ?: 0

        // Kentkart'ın bozuk arrival_offset eğrisini (örn. 11K-E, Ç8 dir=1, Ç9) kümülatif mesafeyle doğrula
        var offsetsValid = false
        if (lastOff > 120 && totalDist > 100.0 && stopCount >= 4) {
            var maxDev = 0.0
            var sampleCnt = 0
            for (i in 1 until lineData.stops.size) {
                val off = lineData.stopOffsetsSec[lineData.stops[i].id] ?: continue
                val offFrac = (off.toDouble() / lastOff.toDouble()).coerceIn(0.0, 1.0)
                val distFrac = (cumDist[i] / totalDist).coerceIn(0.0, 1.0)
                val dev = abs(offFrac - distFrac)
                if (dev > maxDev) maxDev = dev
                sampleCnt++
            }
            offsetsValid = sampleCnt >= 3 && maxDev <= 0.16
        }

        if (offsetsValid) {
            var rawOff: Int? = null
            if (stopIdx in 0 until stopCount) {
                val sid = lineData.stops[stopIdx].id
                lineData.stopOffsetsSec[sid]?.let { off ->
                    if (off > 0) rawOff = off
                }
            }
            if (rawOff == null) {
                lineData.stopOffsetsSec[bus.stopId]?.let { off ->
                    if (off > 0) rawOff = off
                }
            }
            if (rawOff != null) {
                val off = rawOff!!
                if (routeDurMin >= 15 && lastOff > 120) {
                    val ratio = (lastOff / 60.0) / routeDurMin.toDouble()
                    if (ratio < 0.75 || ratio > 1.15) {
                        return ((off.toDouble() / lastOff.toDouble()) * routeDurMin.toDouble() * 60.0)
                            .roundToInt()
                            .coerceAtLeast(60)
                    }
                }
                return off
            }
        }
        if (stopCount > 1 && stopIdx in cumDist.indices) {
            val anchors = buildDirectionCheckpointAnchors(lineData, cumDist, ttDir)
            if (anchors.size >= 3) {
                return interpolateCheckpointOffsetSec(anchors, cumDist, stopIdx)
            }
            val distFrac = (cumDist[stopIdx] / totalDist).coerceIn(0.0, 1.0)
            val idxFrac = (stopIdx.toDouble() / (stopCount - 1).toDouble()).coerceIn(0.0, 1.0)
            val progress = (0.70 * distFrac + 0.30 * idxFrac).coerceIn(0.0, 1.0)
            return (progress * routeDurMin.toDouble() * 60.0).roundToInt().coerceAtLeast(60)
        }
        return 0
    }

    private fun buildTodayRouteMap(db: TimetableDatabase): Map<String, TimetableRoute> {
        val routeMap = LinkedHashMap<String, TimetableRoute>()
        val serviceCal = Calendar.getInstance(trTimeZone).apply {
            add(Calendar.HOUR_OF_DAY, -SERVICE_DAY_CUTOFF_HOURS)
        }
        val dow = serviceCal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        val primary = if (isWeekend) db.weekend else db.weekday
        for (r in primary.routes) {
            routeMap[normalizeTr(r.code)] = r
        }
        if (dow == Calendar.FRIDAY) {
            for (r in db.friday.routes) {
                routeMap[normalizeTr(r.code)] = r
            }
        }
        DosyaEstimator.augmentCrossLineRoutes(routeMap)
        return routeMap
    }

    private fun resolveRouteFromMap(routeMap: Map<String, TimetableRoute>, normLine: String): TimetableRoute? {
        routeMap[normLine]?.let { return it }
        if (normLine.startsWith("C") && normLine.length >= 3 && normLine[1].isDigit()) {
            routeMap[normLine.substring(1)]?.let { return it }
        }
        if (normLine.isNotEmpty() && normLine[0].isDigit()) {
            routeMap["C$normLine"]?.let { return it }
        }
        return null
    }

    private fun snapToTimetable(route: TimetableRoute?, dirIdx: Int?, rawMin: Int, maxDiff: Int): Int {
        if (route == null || maxDiff <= 0) return rawMin
        val targets = if (dirIdx != null && dirIdx in route.directions.indices) {
            listOf(route.directions[dirIdx])
        } else {
            route.directions
        }
        var best = rawMin
        var bestAbs = maxDiff + 1
        for (d in targets) {
            for (trip in d.trips) {
                val m = firstDepartureMinutes(trip.times) ?: continue
                // Asimetrik hizalama: geç kalkışı (0..+maxDiff) tarife saatine oturt;
                // erken yönde en fazla 1 dk yuvarlama payı ver (rötarlı aracı sonraki dosyaya zıplatma!)
                val signedDiff = (((rawMin - m + 720) % 1440) + 1440) % 1440 - 720
                if (signedDiff in -1..maxDiff) {
                    val ad = abs(signedDiff)
                    if (ad < bestAbs) {
                        bestAbs = ad
                        best = m
                    }
                }
            }
        }
        return if (bestAbs <= maxDiff) best else rawMin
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
