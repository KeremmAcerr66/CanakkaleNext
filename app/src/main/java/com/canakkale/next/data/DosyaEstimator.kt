package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableDirection
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.TimetableTrip
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.currentNowMinutes
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.model.parseClockMinutes
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

data class DosyaEstimate(
    val dosya: String,
    val departureTime: String,
    val errorMinutes: Double,
    val isConfirmed: Boolean
) {
    fun formattedDosyaLabel(): String {
        val clean = dosya.trim()
        if (clean.isEmpty()) return ""
        val norm = normalizeTr(clean)
        if (norm == "ILAVE") {
            return if (departureTime.isNotBlank()) "İlave Sefer ($departureTime)" else "İlave Sefer"
        }
        if (norm == "KPZBLD" || norm == "BLD") {
            return if (departureTime.isNotBlank()) "$clean Seferi ($departureTime)" else "$clean Seferi"
        }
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

    fun formatDetailLine(): String {
        val prefix = if (isConfirmed || errorMinutes <= 7.0) "Çalıştığı Dosya" else "Tahmini Dosya"
        val label = formattedDosyaLabel()
        return "$prefix: $label"
    }
}

/**
 * Canlı haritadaki tüm araçlar için yüksek doğruluklu, hat-genelinde çakışmasız (bire-bir tekil)
 * dosya numarası tahmin ve kilit motoru:
 * - İki yönü birlikte (hat bazında) Macar (Hungarian) algoritmasıyla çözer -> aynı hatta iki araç
 *   asla aynı dosya numarasını almaz.
 * - İlk durakta kalkış bekleyen ve son durakta seferini tamamlayıp dinlenen araçları (17 HO 1030 vb.)
 *   doğru şekilde eşleştirir.
 * - `arrival_offset=0` dönen hatlarda (`11K`, `Ç4`, `Ç3EKS`, `Ç10`, `ÇT3E`) kalkış + varış zamanı
 *   ağırlıklı tahmin kullanır.
 * - `Ç10` gibi sabah/öğlen ayrı yön tablosu olan hatlarda aktif saat penceresine göre yön ayırır.
 */
class DosyaEstimator(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "dosya_daily_locks_prefs"
        private const val KEY_DATE = "lock_date"
        private const val KEY_LOCKS_JSON = "locks_json"
        private const val MAX_MATCH_ERROR_MIN = 28.0
        private const val UNASSIGNED_COST = 30.0
        private const val FALLBACK_MAX_ERR_MIN = 45.0
        private const val MAX_ROUTE_SNAP_METERS = 1500
        private const val STALE_STOP_ID_DIST_METERS = 400
        private const val STALE_STOP_ID_GAIN_METERS = 220
        private const val SERVICE_DAY_CUTOFF_HOURS = 5
        private const val SERVICE_DAY_CUTOFF_MIN = SERVICE_DAY_CUTOFF_HOURS * 60

        private val TR_TIME_ZONE = TimeZone.getTimeZone("Europe/Istanbul")

        private val NOTE_DOSYA_RE = Regex("^(\\d{1,2})\\s*nolu\\s*dosya", RegexOption.IGNORE_CASE)
        private val CROSS_C14_RE = Regex("(\\d{1,2}:\\d{2})(?:\\s*['’]?(?:da|de|ta|te))?(?:[^0-9\\n]{0,25})\\(?\\s*[ÇC]-?14\\s*\\)?", RegexOption.IGNORE_CASE)
        private val CROSS_C14_RANGE_RE = Regex("(\\d{1,2}:\\d{2})\\s*[-–]\\s*(\\d{1,2}:\\d{2})(?:\\s*['’]?(?:da|de|ta|te))?[^\\n]{0,30}[ÇC]-?14", RegexOption.IGNORE_CASE)
        private val CROSS_C13_RE = Regex("(\\d{1,2}:\\d{2})(?:\\s*['’]?(?:da|de|ta|te))?\\s*\\(?\\s*[ÇC]-?13\\s*\\)?", RegexOption.IGNORE_CASE)
        private val CROSS_C1EKS_RE = Regex("(\\d{1,2}:\\d{2})(?:\\s*['’]?(?:da|de|ta|te))?\\s*\\(?\\s*[ÇC]-?1\\s*EKS(?:PRES)?\\s*\\)?", RegexOption.IGNORE_CASE)
        private val CROSS_OGR2_RE = Regex("(\\d{1,2}:\\d{2})(?:[^0-9\\n]{0,50})\\(?\\s*OGR2\\s*\\)?", RegexOption.IGNORE_CASE)
        private val CROSS_11C_SRC_RE = Regex(
            "(?:[ÇC]-?)?11K\\s*-?\\s*(ESENLER|EKSPRES|EXPRES)\\s*-?\\s*(\\d{1,2})\\s*\\.?\\s*dosya",
            RegexOption.IGNORE_CASE
        )

        private fun fmtMin(totalMin: Int): String {
            val m = ((totalMin % 1440) + 1440) % 1440
            return String.format(Locale.US, "%02d:%02d", m / 60, m % 60)
        }

        /**
         * Ç10 PDF notlarından türeyen (Ç14, Ç13, Ç1EKS, OGR2) ve 11Ç tablosundaki
         * "Görevi Yapan Hat / Dosya" sütunundan türeyen (Ç11K X nolu dosya / Ç11K-E X nolu dosya)
         * çapraz hat eşleşmelerini dinamik olarak tarife haritasına ekler.
         */
        fun augmentCrossLineRoutes(routeMap: MutableMap<String, TimetableRoute>) {
            val c10 = routeMap["C10"]
            if (c10 != null) {
                // (kaynak dosya no, metin) çiftlerini hem sefer notlarından hem hat notlarından topla
                val taggedNotes = ArrayList<Pair<String, String>>()
                for (d in c10.directions) {
                    for (t in d.trips) {
                        val ds = t.dosya.trim()
                        val nt = t.note.trim()
                        if (ds.isNotEmpty() && nt.isNotEmpty()) {
                            taggedNotes.add(ds to nt)
                        }
                    }
                }
                for (n in c10.notes) {
                    val m = NOTE_DOSYA_RE.find(n.trim())
                    if (m != null) {
                        taggedNotes.add(m.groupValues[1] to n)
                    }
                }

                fun extractEntries(re: Regex): MutableList<Pair<Int, String>> {
                    val list = ArrayList<Pair<Int, String>>()
                    val seen = HashSet<String>()
                    for ((dosyaNum, text) in taggedNotes) {
                        for (m in re.findAll(text)) {
                            val mins = parseClockMinutes(m.groupValues[1]) ?: continue
                            val tag = "Ç10-$dosyaNum"
                            val key = "$mins|$tag"
                            if (seen.add(key)) {
                                list.add(mins to tag)
                            }
                        }
                    }
                    list.sortBy { it.first }
                    return list
                }

                // 1) Ç14 (Nusrat Yurdu <-> Elbi KYK) — Ç10 araçlarının devam seferleri
                if ("C14" !in routeMap) {
                    val c14Deps = extractEntries(CROSS_C14_RE)
                    val c14Seen = c14Deps.map { "${it.first}|${it.second}" }.toHashSet()
                    for ((dosyaNum, text) in taggedNotes) {
                        for (m in CROSS_C14_RANGE_RE.findAll(text)) {
                            val tag = "Ç10-$dosyaNum"
                            for (gIdx in 1..2) {
                                val mins = parseClockMinutes(m.groupValues[gIdx]) ?: continue
                                if (c14Seen.add("$mins|$tag")) c14Deps.add(mins to tag)
                            }
                        }
                    }
                    c14Deps.sortBy { it.first }
                    if (c14Deps.isNotEmpty()) {
                        val toElbi = c14Deps.map { (m, tag) ->
                            TimetableTrip(tag, "BLD", listOf(fmtMin(m), fmtMin(m + 35)), "")
                        }
                        val toNusrat = c14Deps.map { (m, tag) ->
                            TimetableTrip(tag, "BLD", listOf(fmtMin(m + 35), fmtMin(m + 70)), "")
                        }
                        routeMap["C14"] = TimetableRoute(
                            code = "Ç14",
                            name = "Ç-14 NUSRAT YURDU - ELBİ KYK",
                            colorInt = c10.colorInt,
                            routeSummary = "Nusrat Yurdu - Havaalanı - Elbi KYK",
                            routePaths = emptyList(),
                            notes = emptyList(),
                            directions = listOf(
                                TimetableDirection(
                                    title = "Nusrat Yurdu Kalkış → Elbi KYK Varış",
                                    shortTitle = "Nusrat → Elbi",
                                    columns = listOf("Nusrat Yurdu Kalkış", "Elbi KYK Varış"),
                                    trips = toElbi
                                ),
                                TimetableDirection(
                                    title = "Elbi KYK Kalkış → Nusrat Yurdu Varış",
                                    shortTitle = "Elbi → Nusrat",
                                    columns = listOf("Elbi KYK Kalkış", "Nusrat Yurdu Varış"),
                                    trips = toNusrat
                                )
                            )
                        )
                    }
                }

                // 2) Ç13 (Nusrat Yurdu <-> Dardanos) — Ç10 6 nolu dosya (08:30 & 11:30)
                if ("C13" !in routeMap) {
                    val c13Deps = extractEntries(CROSS_C13_RE)
                    val existingMins = c13Deps.map { it.first }.toHashSet()
                    if (8 * 60 + 30 !in existingMins) c13Deps.add((8 * 60 + 30) to "Ç10-6")
                    if (11 * 60 + 30 !in existingMins) c13Deps.add((11 * 60 + 30) to "Ç10-6")
                    c13Deps.sortBy { it.first }
                    val toDardanos = c13Deps.map { (m, tag) ->
                        TimetableTrip(tag, "BLD", listOf(fmtMin(m), fmtMin(m + 40)), "")
                    }
                    val toNusrat = c13Deps.map { (m, tag) ->
                        TimetableTrip(tag, "BLD", listOf(fmtMin(m + 40), fmtMin(m + 80)), "")
                    }
                    routeMap["C13"] = TimetableRoute(
                        code = "Ç13",
                        name = "Ç-13 NUSRAT YURDU - DARDANOS",
                        colorInt = c10.colorInt,
                        routeSummary = "Nusrat Yurdu - Dardanos Yerleşkesi",
                        routePaths = emptyList(),
                        notes = emptyList(),
                        directions = listOf(
                            TimetableDirection(
                                title = "Nusrat Yurdu Kalkış → Dardanos Varış",
                                shortTitle = "Nusrat → Dardanos",
                                columns = listOf("Nusrat Yurdu Kalkış", "Dardanos Varış"),
                                trips = toDardanos
                            ),
                            TimetableDirection(
                                title = "Dardanos Kalkış → Nusrat Yurdu Varış",
                                shortTitle = "Dardanos → Nusrat",
                                columns = listOf("Dardanos Kalkış", "Nusrat Yurdu Varış"),
                                trips = toNusrat
                            )
                        )
                    )
                }

                // 3) Ç1EKS (Ç10 1 nolu dosya 16:05 devam seferi)
                if ("C1EKS" !in routeMap) {
                    val c1EksDeps = extractEntries(CROSS_C1EKS_RE)
                    if (c1EksDeps.isNotEmpty()) {
                        val outTrips = c1EksDeps.map { (m, tag) ->
                            TimetableTrip(tag, "BLD", listOf(fmtMin(m), fmtMin(m + 30)), "")
                        }
                        val retTrips = c1EksDeps.map { (m, tag) ->
                            TimetableTrip(tag, "BLD", listOf(fmtMin(m + 30), fmtMin(m + 60)), "")
                        }
                        routeMap["C1EKS"] = TimetableRoute(
                            code = "Ç1EKS",
                            name = "Ç-1 EKSPRES",
                            colorInt = c10.colorInt,
                            routeSummary = "Halk Bahçesi - Ardes Yurdu",
                            routePaths = emptyList(),
                            notes = emptyList(),
                            directions = listOf(
                                TimetableDirection(
                                    title = "Halk Bahçesi Kalkış → Ardes Yurdu Varış",
                                    shortTitle = "Halk Bahçesi → Ardes",
                                    columns = listOf("Halk Bahçesi Kalkış", "Ardes Yurdu Varış"),
                                    trips = outTrips
                                ),
                                TimetableDirection(
                                    title = "Ardes Yurdu Kalkış → Halk Bahçesi Varış",
                                    shortTitle = "Ardes → Halk Bahçesi",
                                    columns = listOf("Ardes Yurdu Kalkış", "Halk Bahçesi Varış"),
                                    trips = retTrips
                                )
                            )
                        )
                    }
                }

                // 4) OGR2 (Ç10 2 nolu dosya 17:10 devam seferi)
                val ogr2Route = routeMap["OGR2"]
                if (ogr2Route != null) {
                    val ogr2Deps = extractEntries(CROSS_OGR2_RE).associate { it.first to it.second }
                    if (ogr2Deps.isNotEmpty()) {
                        val updatedDirs = ogr2Route.directions.map { dir ->
                            val updatedTrips = dir.trips.map { t ->
                                val fm = t.firstClockMinutes()
                                val mapped = if (fm != null && t.dosya.isBlank()) ogr2Deps[fm] else null
                                if (mapped != null) t.copy(dosya = mapped) else t
                            }
                            dir.copy(trips = updatedTrips)
                        }
                        routeMap["OGR2"] = ogr2Route.copy(directions = updatedDirs)
                    }
                }
            }

            // 5) 11Ç / Ç11Ç (Çınarlı & Kalabaklı) — hafta içi, cuma ve hafta sonu tüm seferlerde
            //    2. sütundaki "Ç-11K ESENLER - 1.dosya" / "Ç-11K EKSPRES - 7.dosya" bilgisini dosya sütununa işle
            val c11cRoute = routeMap["11C"]
            if (c11cRoute != null) {
                var anyParsed = false
                val updatedDirs = c11cRoute.directions.map { dir ->
                    val normTitle = normalizeTr(dir.title)
                    val isFromVillage = normTitle.startsWith("CINARLI") ||
                        normTitle.startsWith("KALABAKLI") ||
                        normalizeTr(dir.columns.firstOrNull().orEmpty()).contains("KOY")
                    val cleanCols = if (isFromVillage) {
                        listOf("Çınarlı Köyü Kalkış", "Eski SSK Varış")
                    } else {
                        listOf("Eski SSK Kalkış", "Çınarlı Varış")
                    }
                    val updatedTrips = dir.trips.map { t ->
                        val depMin = t.firstClockMinutes()
                        val srcText = t.times.getOrNull(1).orEmpty()
                        val m = CROSS_11C_SRC_RE.find(srcText)
                        if (depMin != null && m != null) {
                            val kind = normalizeTr(m.groupValues[1])
                            val num = m.groupValues[2]
                            val tag = if (kind.startsWith("EKS") || kind.startsWith("EXP")) {
                                "Ç11KE-$num"
                            } else {
                                "Ç11K-$num"
                            }
                            anyParsed = true
                            t.copy(
                                dosya = t.dosya.ifBlank { tag },
                                times = listOf(fmtMin(depMin), fmtMin(depMin + 55))
                            )
                        } else {
                            t
                        }
                    }
                    dir.copy(columns = cleanCols, trips = updatedTrips)
                }
                if (anyParsed) {
                    routeMap["11C"] = c11cRoute.copy(directions = updatedDirs)
                }
            }
        }

        private val STOP_ALIASES: Map<String, Set<String>> = mapOf(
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
    }

    private data class PrevBusPos(
        val normLine: String,
        val dir: String,
        val stopIdx: Int
    )

    private data class DailyLock(
        val dosya: String,
        val observedTime: String
    )

    private data class CandidateTrip(
        val trip: TimetableTrip,
        val depText: String,
        val startEffMin: Int,
        val endEffMin: Int,
        val hasExplicitEnd: Boolean,
        val startColIdx: Int
    ) {
        val durationMins: Int
            get() = (endEffMin - startEffMin).coerceIn(12, 110)
    }

    private data class BusFeature(
        val bus: LiveBus,
        val dirIdx: Int,
        val stopIdx: Int,
        val stopCount: Int,
        val progress: Double,
        val offsetElapsedMins: Double?,
        val isParkedAtStart: Boolean,
        val isAtTripEnd: Boolean,
        val isBld: Boolean,
        val lockedDosya: String?,
        val candidates: List<CandidateTrip>,
        val hasMixedBld: Boolean
    )

    private data class CachedLineGeom(
        val stopCount: Int,
        val cumDist: DoubleArray,
        val totalDist: Double,
        val stopIdToIdx: Map<String, Int>
    )

    private val lock = Any()
    private val prevPositions = HashMap<String, PrevBusPos>()
    private val dailyLocks = HashMap<String, DailyLock>()
    private val geomCache = HashMap<String, CachedLineGeom>()
    private var loadedDate: String = ""

    @Volatile
    private var estimatesByKey: Map<String, DosyaEstimate> = emptyMap()

    init {
        ensureTodayLocksLoaded()
    }

    fun getEstimate(bus: LiveBus): DosyaEstimate? = estimatesByKey[bus.stableKey]

    /**
     * Buluttaki gün içi sefer geçmişinden (`history/YYYY-MM-DD.json` ve `history/garage.json`)
     * kesinleşmiş (plaka, hat) -> dosya kilitlerini belleğe ve günlük önbelleğe aktarır.
     * Böylece uygulama günün geç saatlerinde yeni açılsa bile araç (örn. 17 ADY 505 -> Ç10-2)
     * başka bir aracın dosyasına (örn. 5. dosya) kaymaz.
     */
    fun seedRemoteDailyLocks(locks: Map<Pair<String, String>, String>): Boolean {
        if (locks.isEmpty()) return false
        var addedAny = false
        synchronized(lock) {
            ensureTodayLocksLoaded()
            for ((pair, rawDosya) in locks) {
                val normPlate = normalizeTr(pair.first)
                val normLine = normalizeTr(pair.second)
                val cleanDosya = rawDosya.trim()
                if (normPlate.isEmpty() || normLine.isEmpty() || cleanDosya.isEmpty()) continue
                val lockKey = "$normPlate|$normLine"
                if (lockKey !in dailyLocks) {
                    dailyLocks[lockKey] = DailyLock(cleanDosya, "")
                    addedAny = true
                }
            }
        }
        if (addedAny) {
            saveTodayLocks()
        }
        return addedAny
    }

    /**
     * Önbellekte varsa anında döner; ilk açılışta veya henüz hesaplanmadıysa
     * yalnızca ilgili hattın tüm yönlerini milisaniyeler içinde hesaplayıp döner.
     */
    fun getOrComputeEstimate(
        bus: LiveBus,
        snapshot: TransitSnapshot,
        timetableDb: TimetableDatabase?
    ): DosyaEstimate? {
        estimatesByKey[bus.stableKey]?.let { return it }
        if (timetableDb == null) return null

        val normLine = normalizeTr(bus.line)
        val routeDirs = snapshot.lines.values.filter {
            normalizeTr(it.line) == normLine && it.buses.isNotEmpty() && it.stops.size >= 2
        }
        if (routeDirs.isEmpty()) return null

        val nowRaw = currentNowMinutes()
        val nowEff = if (nowRaw < SERVICE_DAY_CUTOFF_MIN) nowRaw + 1440 else nowRaw
        val routeLookup = buildTodayRouteMap(timetableDb)
        val ttRoute = resolveTimetableRoute(routeLookup, bus.line) ?: return null

        val out = HashMap<String, DosyaEstimate>()
        computeWholeRoute(normLine, routeDirs, ttRoute, nowEff, out, recordObservation = false)
        if (out.isNotEmpty()) {
            val merged = HashMap(estimatesByKey)
            merged.putAll(out)
            estimatesByKey = merged
        }
        return out[bus.stableKey]
    }

    fun update(snapshot: TransitSnapshot, timetableDb: TimetableDatabase?, recordObservations: Boolean = true) {
        if (timetableDb == null || snapshot.allBuses.isEmpty()) return

        synchronized(lock) {
            ensureTodayLocksLoaded()
        }

        val nowRaw = currentNowMinutes()
        val nowEff = if (nowRaw < SERVICE_DAY_CUTOFF_MIN) nowRaw + 1440 else nowRaw
        val routeLookup = buildTodayRouteMap(timetableDb)
        if (routeLookup.isEmpty()) return

        val dirsByNormLine = LinkedHashMap<String, MutableList<LineDirectionData>>()
        for (lineData in snapshot.lines.values) {
            if (lineData.buses.isEmpty() || lineData.stops.size < 2) continue
            dirsByNormLine.getOrPut(normalizeTr(lineData.line)) { ArrayList() }.add(lineData)
        }

        val nextEstimates = HashMap<String, DosyaEstimate>(snapshot.allBuses.size)
        var locksDirty = false

        for ((normLine, routeDirs) in dirsByNormLine) {
            val ttRoute = resolveTimetableRoute(routeLookup, routeDirs.first().line) ?: continue
            if (computeWholeRoute(normLine, routeDirs, ttRoute, nowEff, nextEstimates, recordObservations)) {
                locksDirty = true
            }
        }

        estimatesByKey = nextEstimates
        if (locksDirty) {
            saveTodayLocks()
        }
    }

    private fun getOrBuildGeom(lineData: LineDirectionData): CachedLineGeom {
        synchronized(lock) {
            val existing = geomCache[lineData.key]
            if (existing != null && existing.stopCount == lineData.stops.size) {
                return existing
            }
        }
        val cumDist = buildCumulativeStopDistances(lineData)
        val totalDist = cumDist.lastOrNull()?.takeIf { it > 10.0 } ?: 1.0
        val stopIdToIdx = HashMap<String, Int>(lineData.stops.size * 2)
        for (i in lineData.stops.indices) {
            stopIdToIdx[lineData.stops[i].id] = i
        }
        val built = CachedLineGeom(lineData.stops.size, cumDist, totalDist, stopIdToIdx)
        synchronized(lock) {
            geomCache[lineData.key] = built
        }
        return built
    }

    /**
     * Bir hattın TÜM yönlerindeki canlı araçları aynı anda tek bir bire-bir Macar (Hungarian)
     * matrisinde çözer. Böylece hem ters yönler hem aynı yön içinde hiçbir araç aynı dosya
     * numarasını paylaşmaz ve son durakta bekleyen araçlar da eksiksiz eşleşir.
     */
    private fun computeWholeRoute(
        normLine: String,
        routeDirs: List<LineDirectionData>,
        ttRoute: TimetableRoute,
        nowEff: Int,
        outEstimates: MutableMap<String, DosyaEstimate>,
        recordObservation: Boolean
    ): Boolean {
        if (ttRoute.directions.isEmpty()) return false

        val features = ArrayList<BusFeature>()
        val allRouteDosyas = LinkedHashSet<String>()
        var locksDirty = false

        for (d in ttRoute.directions) {
            for (t in d.trips) {
                val ds = t.dosya.trim()
                if (ds.isNotEmpty()) allRouteDosyas.add(ds)
            }
        }
        if (allRouteDosyas.isEmpty()) return false

        // Aynı plaka iki yönde birden gelirse ilerlemiş olanı al
        val seenPlates = HashMap<String, BusFeature>()

        for (lineData in routeDirs) {
            val dirIdx = matchTimetableDirection(ttRoute, lineData, nowEff)
            val ttDir = ttRoute.directions[dirIdx]
            if (!ttDir.hasDosyaColumn || ttDir.trips.isEmpty()) continue

            val candidates = extractCandidateTrips(ttDir, nowEff)
            val hasMixedBld = ttDir.trips.any { it.bld.isNotBlank() } && ttDir.trips.any { it.bld.isBlank() }
            val geom = getOrBuildGeom(lineData)
            val lastOffsetSec = lineData.stops.lastOrNull()?.let { lineData.stopOffsetsSec[it.id] } ?: 0
            val hasOffsets = lastOffsetSec > 120

            for (bus in lineData.buses) {
                // Fiziksel olarak garajda park hâlinde olduğu kesinleşmiş araçları aktif hat atamasından çıkar:
                // hem kendi garaj dosyası bozulmaz hem yoldaki başka aracın dosyasını çalmaz.
                if (GarageRepository.isPhysicallyInGarage(bus.plate)) continue

                var sidx = if (bus.stopId.isNotBlank()) geom.stopIdToIdx[bus.stopId] ?: -1 else -1
                val gpsSnap = findNearestStopWithDist(lineData, bus.lat, bus.lng)
                if (sidx < 0) {
                    sidx = gpsSnap.first
                } else if (gpsSnap.first >= 0) {
                    val sidStop = lineData.stops[sidx]
                    val sidDist = haversineMeters(bus.lat, bus.lng, sidStop.lat, sidStop.lng)
                    // Kentkart stopId bayatladığında (örn. Dardanos'taki araçta 3 km gerideki Kepez TOKİ stopId kalması)
                    // gerçek GPS konumuna en yakın durağa geçiş yap
                    if (sidDist > STALE_STOP_ID_DIST_METERS &&
                        gpsSnap.second + STALE_STOP_ID_GAIN_METERS < sidDist
                    ) {
                        sidx = gpsSnap.first
                    }
                }
                if (sidx < 0) continue

                val offsetElapsed = if (hasOffsets) {
                    val sid = lineData.stops[sidx].id
                    val off = lineData.stopOffsetsSec[sid]
                    if (off != null && (off > 0 || sidx == 0)) off / 60.0 else null
                } else null

                val progress = if (offsetElapsed != null) {
                    (offsetElapsed / (lastOffsetSec / 60.0)).coerceIn(0.0, 1.0)
                } else {
                    (geom.cumDist[sidx] / geom.totalDist).coerceIn(0.0, 1.0)
                }

                val stopCount = lineData.stops.size
                val isParkedStart = sidx <= 1
                val isAtEnd = sidx >= (stopCount - 4).coerceAtLeast(2) || progress >= 0.88
                val fleetInfo = FleetRepository.lookup(bus.plate)
                val isBld = fleetInfo != null && (
                    fleetInfo.badge.contains("BLD", ignoreCase = true) ||
                        fleetInfo.operator.contains("Belediye", ignoreCase = true)
                    )
                val normPlate = normalizeTr(bus.plate)
                val lockKey = if (normPlate.isNotEmpty()) "$normPlate|$normLine" else ""

                // İlk duraktan canlı kalkış gözlemi -> gün boyu kilitle
                if (recordObservation && lockKey.isNotEmpty()) {
                    synchronized(lock) {
                        val prev = prevPositions[normPlate]
                        if (prev != null &&
                            prev.normLine == normLine &&
                            prev.dir == lineData.dir &&
                            prev.stopIdx in 0..1 &&
                            sidx in 2..5 &&
                            candidates.isNotEmpty()
                        ) {
                            val depTrip = findClosestDepartureTrip(candidates, nowEff, isBld, hasMixedBld)
                            if (depTrip != null && depTrip.trip.dosya.isNotBlank()) {
                                dailyLocks[lockKey] = DailyLock(depTrip.trip.dosya, depTrip.depText)
                                locksDirty = true
                            }
                        }
                        prevPositions[normPlate] = PrevBusPos(normLine, lineData.dir, sidx)
                    }
                }

                val locked = if (lockKey.isNotEmpty()) {
                    synchronized(lock) { dailyLocks[lockKey]?.dosya }
                } else null

                val feat = BusFeature(
                    bus = bus,
                    dirIdx = dirIdx,
                    stopIdx = sidx,
                    stopCount = stopCount,
                    progress = progress,
                    offsetElapsedMins = offsetElapsed,
                    isParkedAtStart = isParkedStart,
                    isAtTripEnd = isAtEnd,
                    isBld = isBld,
                    lockedDosya = locked,
                    candidates = candidates,
                    hasMixedBld = hasMixedBld
                )

                val dedupKey = bus.stableKey
                val prevFeat = seenPlates[dedupKey]
                if (prevFeat == null || feat.stopIdx > prevFeat.stopIdx) {
                    seenPlates[dedupKey] = feat
                }
            }
        }

        features.addAll(seenPlates.values)
        if (features.isEmpty()) return locksDirty
        features.sortBy { it.bus.stableKey }

        // Hattın aktif dosya sütun listesini oluştur
        val dosyaList = allRouteDosyas.toList()
        val nB = features.size
        val nD = dosyaList.size
        val activeIlave = findMatchingIlaveNote(ttRoute, nowEff)

        val costMatrix = Array(nB) { DoubleArray(nD) { 1e6 } }
        val rawErrMatrix = Array(nB) { DoubleArray(nD) { Double.POSITIVE_INFINITY } }
        val chosenTripMatrix = Array(nB) { arrayOfNulls<CandidateTrip>(nD) }

        for (bi in 0 until nB) {
            val bf = features[bi]
            val lockedIsIlave = normalizeTr(bf.lockedDosya.orEmpty()) == "ILAVE"
            val ilaveErr = if (activeIlave != null) {
                val estElapsed = bf.offsetElapsedMins ?: (bf.progress * 30.0)
                val estDep = nowEff - estElapsed
                if (bf.isParkedAtStart) abs(nowEff - activeIlave.second).toDouble()
                else minOf(abs(estDep - activeIlave.second), abs(nowEff - activeIlave.second).toDouble())
            } else {
                Double.POSITIVE_INFINITY
            }

            // Günlük kilidi "İlave" olan araç aktif ilave penceresinde veya sefer sonundaysa
            // normal dosyalara (örn. 1 nolu dosya) kaymasın!
            if (lockedIsIlave && (activeIlave != null || bf.isAtTripEnd)) {
                continue
            }

            val candsByDosya = HashMap<String, MutableList<CandidateTrip>>()
            for (c in bf.candidates) {
                val d = c.trip.dosya.trim()
                if (d.isNotEmpty()) candsByDosya.getOrPut(d) { ArrayList() }.add(c)
            }

            for (di in 0 until nD) {
                val dosya = dosyaList[di]
                val dCands = candsByDosya[dosya] ?: continue

                val lockedMatches = bf.lockedDosya != null && bf.lockedDosya == dosya
                if (bf.lockedDosya != null && !lockedMatches && (bf.isParkedAtStart || bf.isAtTripEnd)) {
                    // Günlük kilidi kesinleşmiş bir araç durakta beklerken / sefer sonunda / garaja dönerken
                    // başka bir aracın dosyasına (örn. 17 ADY 505'in Ç10-2 yerine 5. dosyaya) kaymasın!
                    continue
                }

                var bestCost = 1e6
                var bestErr = Double.POSITIVE_INFINITY
                var bestCand: CandidateTrip? = null

                for (cand in dCands) {
                    val timeErr = computeBusCandidateError(bf, cand, nowEff)
                    if (timeErr > MAX_MATCH_ERROR_MIN + 4.0) continue

                    var cost = timeErr
                    if (bf.hasMixedBld && bf.isBld != cand.trip.bld.isNotBlank()) {
                        cost += 9.5
                    }
                    if (bf.lockedDosya != null) {
                        if (lockedMatches) {
                            cost = (cost - 5.0).coerceAtLeast(0.0)
                        } else {
                            cost += 18.0
                        }
                    }
                    if (cost < bestCost) {
                        bestCost = cost
                        bestErr = timeErr
                        bestCand = cand
                    }
                }

                // Hat notundaki İLAVE sefer saati bu araca çok daha yakınsa (örn. 17:00 İlave vs 16:30 1. dosya)
                // normal dosyayı zorla atama; 2. aşamada İlave Sefer olarak eşleşsin!
                val ilaveClearlyBetter = activeIlave != null &&
                    bf.lockedDosya != dosya &&
                    ilaveErr <= 12.0 &&
                    bestErr > ilaveErr + 10.0

                if (bestCand != null && bestErr <= MAX_MATCH_ERROR_MIN && !ilaveClearlyBetter) {
                    costMatrix[bi][di] = bestCost
                    rawErrMatrix[bi][di] = bestErr
                    chosenTripMatrix[bi][di] = bestCand
                }
            }
        }

        // Bire-bir tekil Macar ataması (iki araç asla aynı dosyayı almaz)
        val assigned = hungarianMinAssignment(costMatrix, UNASSIGNED_COST)
        val usedDosyas = HashSet<String>()

        for (bi in 0 until nB) {
            val bf = features[bi]
            val di = assigned[bi]
            if (di >= 0) {
                val dosya = dosyaList[di]
                val cand = chosenTripMatrix[bi][di]
                val err = rawErrMatrix[bi][di]
                if (cand != null && err <= MAX_MATCH_ERROR_MIN) {
                    usedDosyas.add(dosya)
                    val isLockedMatch = bf.lockedDosya != null && bf.lockedDosya == dosya
                    val isExactDep = bf.isParkedAtStart && abs(cand.startEffMin - nowEff) <= 3
                    val confirmed = isLockedMatch || isExactDep || err <= 5.5

                    // Hareket halinde yüksek güvenli eşleşme -> günlük kilide kaydet (son durakta beklerken de korunsun!)
                    if (recordObservation && !bf.isParkedAtStart && !bf.isAtTripEnd && err <= 4.5) {
                        val normPlate = normalizeTr(bf.bus.plate)
                        if (normPlate.isNotEmpty()) {
                            val lockKey = "$normPlate|$normLine"
                            synchronized(lock) {
                                if (lockKey !in dailyLocks) {
                                    dailyLocks[lockKey] = DailyLock(dosya, cand.depText)
                                    locksDirty = true
                                }
                            }
                        }
                    }

                    outEstimates[bf.bus.stableKey] = DosyaEstimate(
                        dosya = dosya,
                        departureTime = cand.depText,
                        errorMinutes = err,
                        isConfirmed = confirmed
                    )
                }
            }
        }

        // 2. Aşama Güvenlik Ağı: Birincil pencerede eşleşmeyen araçlar için
        // (a) Günlük kilidi ("İlave" veya başka canlı araç tarafından alınmamış dosya)
        // (b) Dosya numarası olmayan BLD / KPZ BLD özel seferleri
        // (c) Hat notlarındaki İLAVE seferler (gevşek ±45 dk yedeğinden ÖNCE kontrol edilir!)
        // (d) Son çare: o yöndeki kullanılmamış en yakın aktif/yaklaşan dosya
        for (bi in 0 until nB) {
            val bf = features[bi]
            if (bf.bus.stableKey in outEstimates) continue

            val locked = bf.lockedDosya
            if (!locked.isNullOrBlank()) {
                val lockedIsSpecial = normalizeTr(locked) == "ILAVE" ||
                    normalizeTr(locked) == "KPZBLD" ||
                    normalizeTr(locked) == "BLD"
                if (lockedIsSpecial || locked !in usedDosyas) {
                    if (!lockedIsSpecial) usedDosyas.add(locked)
                    val depLabel = if (normalizeTr(locked) == "ILAVE") activeIlave?.first.orEmpty() else ""
                    outEstimates[bf.bus.stableKey] = DosyaEstimate(
                        dosya = locked,
                        departureTime = depLabel,
                        errorMinutes = 0.0,
                        isConfirmed = true
                    )
                    continue
                }
            }

            // (b) Dosya numarası olmayan BLD / KPZ BLD özel seferleri (örn. 11K-E KPZ BLD, 11G BLD)
            if (bf.isBld) {
                var bestBldTag = ""
                var bestBldDep = ""
                var bestBldErr = Double.POSITIVE_INFINITY
                for (cand in bf.candidates) {
                    if (cand.trip.dosya.isNotBlank() || cand.trip.bld.isBlank()) continue
                    val err = computeBusCandidateError(bf, cand, nowEff)
                    if (err <= 25.0 && err < bestBldErr) {
                        bestBldErr = err
                        bestBldTag = cand.trip.bld.trim()
                        bestBldDep = cand.depText
                    }
                }
                if (bestBldTag.isNotEmpty()) {
                    outEstimates[bf.bus.stableKey] = DosyaEstimate(
                        dosya = bestBldTag,
                        departureTime = bestBldDep,
                        errorMinutes = bestBldErr,
                        isConfirmed = bestBldErr <= 10.0
                    )
                    continue
                }
            }

            // (c) Hat notlarındaki İLAVE seferler (örn. ÇT1 "İLAVE 17:00 M.A.E. DEVLET HASTANESİ - 144 TOKİ KEPEZ")
            if (activeIlave != null) {
                if (recordObservation) {
                    val normPlate = normalizeTr(bf.bus.plate)
                    if (normPlate.isNotEmpty()) {
                        val lockKey = "$normPlate|$normLine"
                        synchronized(lock) {
                            if (lockKey !in dailyLocks) {
                                dailyLocks[lockKey] = DailyLock("İlave", activeIlave.first)
                                locksDirty = true
                            }
                        }
                    }
                }
                outEstimates[bf.bus.stableKey] = DosyaEstimate(
                    dosya = "İlave",
                    departureTime = activeIlave.first,
                    errorMinutes = 0.0,
                    isConfirmed = true
                )
                continue
            }

            // (d) Son çare: kullanılmamış en yakın aday (genişletilmiş ±45 dk pencere, isConfirmed = false)
            var bestDosya = ""
            var bestDep = ""
            var bestScore = Double.POSITIVE_INFINITY
            var bestRawErr = Double.POSITIVE_INFINITY

            for (cand in bf.candidates) {
                val d = cand.trip.dosya.trim()
                if (d.isEmpty() || d in usedDosyas) continue
                val err = computeBusCandidateError(bf, cand, nowEff)
                if (err > FALLBACK_MAX_ERR_MIN) continue
                var score = err
                if (bf.hasMixedBld && bf.isBld != cand.trip.bld.isNotBlank()) {
                    score += 12.0
                }
                if (score < bestScore) {
                    bestScore = score
                    bestRawErr = err
                    bestDosya = d
                    bestDep = cand.depText
                }
            }

            if (bestDosya.isNotEmpty()) {
                usedDosyas.add(bestDosya)
                outEstimates[bf.bus.stableKey] = DosyaEstimate(
                    dosya = bestDosya,
                    departureTime = bestDep,
                    errorMinutes = bestRawErr,
                    isConfirmed = false
                )
            }
        }

        return locksDirty
    }

    private fun findMatchingIlaveNote(ttRoute: TimetableRoute, nowEff: Int): Pair<String, Int>? {
        val timeRegex = Regex("\\b(\\d{1,2}:\\d{2})\\b")
        var bestClock: String? = null
        var bestEff = 0
        var bestDelta = Int.MAX_VALUE
        for (note in ttRoute.notes) {
            if (!normalizeTr(note).contains("ILAVE")) continue
            for (m in timeRegex.findAll(note)) {
                val clockStr = m.groupValues[1]
                val rawMin = parseClockMinutes(clockStr) ?: continue
                val noteEff = if (rawMin < SERVICE_DAY_CUTOFF_MIN) rawMin + 1440 else rawMin
                if (nowEff in (noteEff - 15)..(noteEff + 65)) {
                    val delta = abs(nowEff - noteEff)
                    if (delta < bestDelta) {
                        bestDelta = delta
                        bestClock = clockStr
                        bestEff = noteEff
                    }
                }
            }
        }
        return bestClock?.let { it to bestEff }
    }

    /**
     * Aracın güzergâhtaki konumuna göre (kalkış bekleyen, yolda, son durakta bekleyen)
     * aday seferle arasındaki dakika hatasını hesaplar.
     */
    private fun computeBusCandidateError(
        bf: BusFeature,
        cand: CandidateTrip,
        nowEff: Int
    ): Double {
        val effProgress = if (cand.startColIdx > 0 && bf.progress > 0.0) {
            ((bf.progress - 0.08) / 0.92).coerceIn(0.0, 1.0)
        } else {
            bf.progress
        }

        val elapsed = if (cand.startColIdx == 0 && bf.offsetElapsedMins != null) {
            bf.offsetElapsedMins
        } else {
            effProgress * cand.durationMins
        }

        val estDep = nowEff - elapsed
        val depErr = abs(estDep - cand.startEffMin)

        // Offset yoksa (11K, Ç4, Ç3EKS vb.) ve tarifede varış saati varsa kalkış+varış ağırlıklı hata
        var timeErr = if (bf.offsetElapsedMins == null && cand.hasExplicitEnd) {
            val remaining = (1.0 - effProgress) * cand.durationMins
            val estArr = nowEff + remaining
            val arrErr = abs(estArr - cand.endEffMin)
            val blended = (1.0 - effProgress) * depErr + effProgress * arrErr
            minOf(depErr, blended)
        } else {
            depErr
        }

        // İlk durakta (veya 144 TOKİ gibi ara kalkış noktasında) kalkış bekleyen araç
        val atTripStart = bf.isParkedAtStart || (cand.startColIdx > 0 && bf.stopIdx <= 5)
        if (atTripStart && cand.startEffMin in (nowEff - 10)..(nowEff + 75)) {
            val waitErr = abs(cand.startEffMin - nowEff).toDouble() * 0.42
            if (waitErr < timeErr) timeErr = waitErr
        }

        // Son durak civarında (seferini bitirip bekleyen araç — örn. 17 HO 1030 Kepez TOKİ'de)
        if (bf.isAtTripEnd && cand.endEffMin in (nowEff - 65)..(nowEff + 15)) {
            val endWaitErr = abs(nowEff - cand.endEffMin).toDouble() * 0.45
            if (endWaitErr < timeErr) timeErr = endWaitErr
        }

        return timeErr
    }

    private fun serviceDayCalendar(): Calendar =
        Calendar.getInstance(TR_TIME_ZONE).apply {
            add(Calendar.HOUR_OF_DAY, -SERVICE_DAY_CUTOFF_HOURS)
        }

    private fun buildTodayRouteMap(db: TimetableDatabase): Map<String, TimetableRoute> {
        val map = LinkedHashMap<String, TimetableRoute>()
        val dow = serviceDayCalendar().get(Calendar.DAY_OF_WEEK)
        val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        if (isWeekend) {
            for (r in db.weekend.routes) {
                map[normalizeTr(r.code)] = r
            }
            augmentCrossLineRoutes(map)
            return map
        }
        for (r in db.weekday.routes) {
            map[normalizeTr(r.code)] = r
        }
        if (dow == Calendar.FRIDAY) {
            for (r in db.friday.routes) {
                map[normalizeTr(r.code)] = r
            }
        }
        augmentCrossLineRoutes(map)
        return map
    }

    private fun resolveTimetableRoute(
        routeMap: Map<String, TimetableRoute>,
        kentkartLine: String
    ): TimetableRoute? {
        val norm = normalizeTr(kentkartLine)
        routeMap[norm]?.let { return it }
        if (norm.startsWith("C") && norm.length >= 3 && norm[1].isDigit()) {
            routeMap[norm.substring(1)]?.let { return it }
        }
        if (norm.isNotEmpty() && norm[0].isDigit()) {
            routeMap["C$norm"]?.let { return it }
        }
        return null
    }

    private fun expandStopTokens(raw: String): Set<String> {
        val u = normalizeTr(raw)
        if (u.isEmpty()) return emptySet()
        val toks = HashSet<String>()
        toks.add(u)
        for ((key, aliases) in STOP_ALIASES) {
            if (u.contains(key) || aliases.any { u.contains(it) }) {
                toks.addAll(aliases)
            }
        }
        return toks
    }

    /**
     * Durak adlarına göre yönü eşleştirir; Ç10 (Sabah / Öğlen) gibi aynı durak adına sahip
     * birden fazla yön varsa o an aktif seferi bulunan yönü tercih eder.
     */
    private fun matchTimetableDirection(
        ttRoute: TimetableRoute,
        lineData: LineDirectionData,
        nowEff: Int
    ): Int {
        val dirs = ttRoute.directions
        if (dirs.size <= 1) return 0

        val startName = lineData.stops.firstOrNull()?.name.orEmpty()
        val endName = lineData.stops.lastOrNull()?.name.orEmpty()
        val sTok = expandStopTokens(startName)
        val eTok = expandStopTokens(endName)

        var bestIdx = 0
        var bestScore = Int.MIN_VALUE
        for (idx in dirs.indices) {
            val d = dirs[idx]
            val colFirst = d.columns.firstOrNull().orEmpty()
            val colLast = d.columns.lastOrNull().orEmpty()
            val titleHead = d.title.substringBefore("→", colFirst)
            val titleTail = d.title.substringAfter("→", colLast)

            val cStart = expandStopTokens("$colFirst $titleHead")
            val cEnd = expandStopTokens("$colLast $titleTail")

            val matchStart = sTok.count { it in cStart }
            val matchEnd = eTok.count { it in cEnd }
            val wrongStart = sTok.count { it in cEnd }
            val wrongEnd = eTok.count { it in cStart }

            val activeBonus = if (extractCandidateTrips(d, nowEff).isNotEmpty()) 2 else 0
            val score = matchStart * 3 + matchEnd * 3 - wrongStart * 2 - wrongEnd * 2 + activeBonus
            if (score > bestScore) {
                bestScore = score
                bestIdx = idx
            }
        }
        return bestIdx
    }

    private fun extractCandidateTrips(dir: TimetableDirection, nowEff: Int): List<CandidateTrip> {
        val out = ArrayList<CandidateTrip>()
        for (trip in dir.trips) {
            var firstCol = -1
            var firstMin = -1
            var lastMin = -1
            var clockCount = 0
            var depText = ""

            for (i in trip.times.indices) {
                val m = parseClockMinutes(trip.times[i]) ?: continue
                clockCount++
                if (firstCol < 0) {
                    firstCol = i
                    firstMin = m
                    depText = trip.times[i].trim()
                }
                lastMin = m
            }
            if (firstCol < 0 || firstMin < 0) continue

            var sEff = firstMin
            var eEff = lastMin
            if (sEff < SERVICE_DAY_CUTOFF_MIN) sEff += 1440
            if (eEff < sEff) eEff += 1440
            val hasExplicitEnd = clockCount >= 2 && eEff > sEff
            if (!hasExplicitEnd) eEff = sEff + 32

            // Başlangıçtan 75 dk önce (uzun son durak molaları) ile varıştan 65 dk sonrasına kadar aday havuzunda tut
            if (nowEff in (sEff - 75)..(eEff + 65)) {
                out.add(CandidateTrip(trip, depText, sEff, eEff, hasExplicitEnd, firstCol))
            }
        }
        return out
    }

    private fun findClosestDepartureTrip(
        candidates: List<CandidateTrip>,
        nowEff: Int,
        isBld: Boolean,
        hasMixedBld: Boolean
    ): CandidateTrip? {
        var best: CandidateTrip? = null
        var bestScore = Double.POSITIVE_INFINITY
        for (c in candidates) {
            val diff = abs(nowEff - c.startEffMin).toDouble()
            if (diff > 9.0) continue
            var score = diff
            if (hasMixedBld && isBld != c.trip.bld.isNotBlank()) {
                score += 20.0
            }
            if (score < bestScore) {
                bestScore = score
                best = c
            }
        }
        return if (bestScore <= 10.0) best else null
    }

    private fun buildCumulativeStopDistances(lineData: LineDirectionData): DoubleArray {
        val stops = lineData.stops
        val arr = DoubleArray(stops.size)
        for (i in 1 until stops.size) {
            val d = haversineMeters(stops[i - 1].lat, stops[i - 1].lng, stops[i].lat, stops[i].lng)
            arr[i] = arr[i - 1] + d.coerceAtLeast(30)
        }
        return arr
    }

    private fun findNearestStopWithDist(lineData: LineDirectionData, lat: Double, lng: Double): Pair<Int, Int> {
        var bestIdx = -1
        var bestDist = MAX_ROUTE_SNAP_METERS
        for (i in lineData.stops.indices) {
            val s = lineData.stops[i]
            val d = haversineMeters(lat, lng, s.lat, s.lng)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx to bestDist
    }

    /**
     * O(N³) Kuhn-Munkres (Macar) algoritması ile hat genelinde bire-bir tekil dosya ataması.
     * 15+ araçlı hatlarda bile < 0.2 ms'de kesin optimal çözüm üretir.
     */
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

    private fun todayDateKey(): String {
        val cal = serviceDayCalendar()
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TR_TIME_ZONE }.format(cal.time)
    }

    private fun ensureTodayLocksLoaded() {
        val today = todayDateKey()
        if (loadedDate == today) return
        loadedDate = today
        dailyLocks.clear()
        prevPositions.clear()

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_DATE, null) != today) return
        val raw = prefs.getString(KEY_LOCKS_JSON, null) ?: return
        try {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = root.optJSONObject(k) ?: continue
                val d = obj.optString("d").trim()
                val t = obj.optString("t").trim()
                if (d.isNotEmpty()) {
                    dailyLocks[k] = DailyLock(d, t)
                }
            }
        } catch (_: Exception) {
            // Bozuk önbelleği yoksay
        }
    }

    private fun saveTodayLocks() {
        val today = todayDateKey()
        val root = JSONObject()
        synchronized(lock) {
            for ((k, v) in dailyLocks) {
                root.put(k, JSONObject().put("d", v.dosya).put("t", v.observedTime))
            }
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DATE, today)
            .putString(KEY_LOCKS_JSON, root.toString())
            .apply()
    }
}
