package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableDirection
import com.canakkale.next.model.TimetableRoute
import com.canakkale.next.model.TimetableTrip
import com.canakkale.next.model.TransitSnapshot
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
        if (norm.startsWith("ILAVE")) {
            return if (departureTime.isNotBlank()) "$clean Seferi ($departureTime)" else "$clean Seferi"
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
        private const val MAX_LOCKED_MATCH_ERROR_MIN = 38.0
        private const val BASE_MATCH_COST = 30.0
        private const val UNASSIGNED_COST = BASE_MATCH_COST + MAX_MATCH_ERROR_MIN + 15.0
        private const val FALLBACK_MAX_ERR_MIN = 45.0
        private const val MAX_ROUTE_SNAP_METERS = 1500
        private const val STALE_STOP_ID_DIST_METERS = 400
        private const val STALE_STOP_ID_GAIN_METERS = 220
        private const val SERVICE_DAY_CUTOFF_HOURS = 5
        private const val SERVICE_DAY_CUTOFF_MIN = SERVICE_DAY_CUTOFF_HOURS * 60

        private val TR_TIME_ZONE = TimeZone.getTimeZone("Europe/Istanbul")
        private val EXPLICIT_OHO_PLATE_RE = Regex("^17HO?\\d+$")

        private fun isExplicitOhoPlate(normPlate: String, isBld: Boolean): Boolean =
            !isBld && EXPLICIT_OHO_PLATE_RE.matches(normPlate)

        private fun isStrictBldCrossDosya(dosyaKey: String): Boolean {
            val nd = normalizeTr(dosyaKey)
            return nd.startsWith("C10") || nd.startsWith("C960")
        }

        private fun isForbiddenOpForBus(
            isBld: Boolean,
            isKepezBld: Boolean,
            isExplicitOho: Boolean,
            hasKpzDosya: Boolean,
            dosyaKey: String,
            op: String,
            isVerifiedRemoteLock: Boolean
        ): Boolean {
            if (op == "KPZ_BLD" && !isKepezBld) return true
            if (isStrictBldCrossDosya(dosyaKey) && !isBld) return true
            if (hasKpzDosya && isKepezBld && op != "KPZ_BLD" && !isVerifiedRemoteLock) return true
            if (isExplicitOho && op == "BLD" && !isVerifiedRemoteLock) return true
            return false
        }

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
            var c10 = routeMap["C10"]
            if (c10 != null) {
                // 0) Ç10 sabah 07:45-10:15 arası Ardes/Mühendislik dönüş seferleri 2. yönde (10:45'ten başlar)
                //    listelenmediği için gidiş varış saatlerinden otomatik türetilir.
                if (c10.directions.size >= 2) {
                    val d0Trips = c10.directions[0].trips
                    val d1Trips = ArrayList(c10.directions[1].trips)
                    val existingD1 = HashMap<String, MutableList<Int>>()
                    for (tr in d1Trips) {
                        val ds = tr.dosya.trim()
                        val fm = tr.firstClockMinutes()
                        if (ds.isNotEmpty() && fm != null) {
                            existingD1.getOrPut(ds) { ArrayList() }.add(fm)
                        }
                    }
                    var addedRet = false
                    for (tr in d0Trips) {
                        val ds = tr.dosya.trim()
                        if (ds.isEmpty() || tr.times.size < 2) continue
                        val depM = parseClockMinutes(tr.times[0]) ?: continue
                        val arrM = tr.times.drop(1).firstNotNullOfOrNull { parseClockMinutes(it) } ?: continue
                        val depOrd = if (depM < SERVICE_DAY_CUTOFF_MIN) depM + 1440 else depM
                        if (depOrd >= 10 * 60 + 45) continue
                        val already = existingD1[ds].orEmpty().any { em ->
                            val diff = abs(arrM - em)
                            minOf(diff, 1440 - diff) <= 18
                        }
                        if (already) continue
                        d1Trips.add(
                            TimetableTrip(
                                dosya = ds,
                                bld = tr.bld.ifBlank { "BLD" },
                                times = listOf(fmtMin(arrM), fmtMin(arrM + 25)),
                                note = ""
                            )
                        )
                        existingD1.getOrPut(ds) { ArrayList() }.add(arrM)
                        addedRet = true
                    }
                    if (addedRet) {
                        d1Trips.sortBy { tr ->
                            val fm = tr.firstClockMinutes() ?: 0
                            if (fm < SERVICE_DAY_CUTOFF_MIN) fm + 1440 else fm
                        }
                        val updatedDirs = c10.directions.mapIndexed { idx, dir ->
                            if (idx == 1) dir.copy(trips = d1Trips) else dir
                        }
                        c10 = c10.copy(directions = updatedDirs)
                        routeMap["C10"] = c10
                    }
                }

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
    }

    private data class PrevBusPos(
        val normLine: String,
        val dir: String,
        val stopIdx: Int,
        val observedMs: Long
    )

    private data class DailyLock(
        val dosya: String,
        val observedTime: String,
        val fromRemote: Boolean = false,
        val remoteTrips: Int = 0
    )

    private data class QuadLockState(
        val dosya: String?,
        val fromRemote: Boolean,
        val remoteTrips: Int,
        val prevConfirmed: String?
    )

    private data class MidRouteVote(
        val dosya: String,
        val streak: Int
    )

    private data class CandidateTrip(
        val trip: TimetableTrip,
        val effectiveKey: String,
        val depText: String,
        val startEffMin: Int,
        val endEffMin: Int,
        val hasExplicitEnd: Boolean,
        val startColIdx: Int,
        val startColName: String,
        val checkpoints: List<Pair<Int, Int>>
    ) {
        val durationMins: Int
            get() = (endEffMin - startEffMin).coerceIn(12, 110)
    }

    private data class BusFeature(
        val bus: LiveBus,
        val lineData: LineDirectionData,
        val geom: CachedLineGeom,
        val colStopIndices: List<Int>,
        val dirIdx: Int,
        val stopIdx: Int,
        val stopCount: Int,
        val progress: Double,
        val offsetElapsedMins: Double?,
        val lastOffsetMins: Double?,
        val typicalDurMins: Double,
        val isParkedAtStart: Boolean,
        val isAtTripEnd: Boolean,
        val isBld: Boolean,
        val isKepezBld: Boolean,
        val isExplicitOho: Boolean,
        val lockedDosya: String?,
        val lockedFromRemote: Boolean,
        val lockedRemoteTrips: Int,
        val prevConfirmedDosya: String?,
        val candidates: List<CandidateTrip>,
        val hasMixedBld: Boolean,
        val hasKpzDosya: Boolean
    )

    private data class CachedLineGeom(
        val stopCount: Int,
        val cumDist: DoubleArray,
        val totalDist: Double,
        val stopIdToIdx: Map<String, Int>,
        val offsetsValid: Boolean,
        val offsetSampleCount: Int,
        val lastOffsetSec: Int
    )

    private val lock = Any()
    private val prevPositions = HashMap<String, PrevBusPos>()
    private val dailyLocks = HashMap<String, DailyLock>()
    private val midRouteVotes = HashMap<String, MidRouteVote>()
    private val lockMismatchStreaks = HashMap<String, Int>()
    private val lastConfirmedByKey = HashMap<String, Pair<String, String>>() // plateNorm -> (normLine, dosya)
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
    fun seedRemoteDailyLocks(locks: Map<Pair<String, String>, String>): Boolean =
        seedRemoteDailyLocksWithConfidence(locks.mapValues { it.value to 2 })

    fun seedRemoteDailyLocksWithConfidence(locks: Map<Pair<String, String>, Pair<String, Int>>): Boolean {
        if (locks.isEmpty()) return false
        var addedAny = false
        synchronized(lock) {
            ensureTodayLocksLoaded()
            for ((pair, dosyaAndCount) in locks) {
                val normPlate = normalizeTr(pair.first)
                val normLine = normalizeTr(pair.second)
                val cleanDosya = dosyaAndCount.first.trim()
                val tripCount = dosyaAndCount.second.coerceAtLeast(1)
                if (normPlate.isEmpty() || normLine.isEmpty() || cleanDosya.isEmpty()) continue
                val lockKey = "$normPlate|$normLine"
                val existing = dailyLocks[lockKey]
                // Buluttan yeni/daha yüksek sefer sayılı doğrulama gelirse eski yerel veya erken sabah kilidini güncelle!
                val shouldUpdate = when {
                    existing == null -> true
                    !existing.fromRemote -> true
                    tripCount > existing.remoteTrips -> true
                    tripCount == existing.remoteTrips && existing.dosya != cleanDosya -> true
                    else -> false
                }
                if (shouldUpdate && (existing == null || existing.dosya != cleanDosya || !existing.fromRemote || tripCount > existing.remoteTrips)) {
                    dailyLocks[lockKey] = DailyLock(cleanDosya, "", fromRemote = true, remoteTrips = tripCount)
                    lockMismatchStreaks.remove(lockKey)
                    midRouteVotes.remove(lockKey)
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

        GarageRepository.ensurePreloaded(context)

        val normLine = normalizeTr(bus.line)
        val routeDirs = snapshot.lines.values.filter {
            normalizeTr(it.line) == normLine && it.buses.isNotEmpty() && it.stops.size >= 2
        }
        if (routeDirs.isEmpty()) return null

        val nowRaw = currentTrNowMinutes()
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

        GarageRepository.ensurePreloaded(context)

        synchronized(lock) {
            ensureTodayLocksLoaded()
        }

        val nowRaw = currentTrNowMinutes()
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
        val curLastOff = lineData.stops.lastOrNull()?.let { lineData.stopOffsetsSec[it.id] } ?: 0
        val curOffCount = lineData.stopOffsetsSec.size
        synchronized(lock) {
            val existing = geomCache[lineData.key]
            if (existing != null &&
                existing.stopCount == lineData.stops.size &&
                existing.offsetSampleCount == curOffCount &&
                existing.lastOffsetSec == curLastOff
            ) {
                return existing
            }
        }
        val cumDist = buildCumulativeStopDistances(lineData)
        val totalDist = cumDist.lastOrNull()?.takeIf { it > 10.0 } ?: 1.0
        val stopIdToIdx = HashMap<String, Int>(lineData.stops.size * 2)
        for (i in lineData.stops.indices) {
            stopIdToIdx[lineData.stops[i].id] = i
        }
        // Kentkart'ın bozuk arrival_offset eğrisini (örn. 11K-E, Ç8 dir=1, Ç9) kümülatif mesafeyle doğrula
        var offsetsValid = false
        if (curLastOff > 120 && totalDist > 100.0 && lineData.stops.size >= 4) {
            var maxDev = 0.0
            var sampleCnt = 0
            for (i in 1 until lineData.stops.size) {
                val off = lineData.stopOffsetsSec[lineData.stops[i].id] ?: continue
                val offFrac = (off.toDouble() / curLastOff.toDouble()).coerceIn(0.0, 1.0)
                val distFrac = (cumDist[i] / totalDist).coerceIn(0.0, 1.0)
                val dev = abs(offFrac - distFrac)
                if (dev > maxDev) maxDev = dev
                sampleCnt++
            }
            offsetsValid = sampleCnt >= 3 && maxDev <= 0.16
        }
        val built = CachedLineGeom(
            stopCount = lineData.stops.size,
            cumDist = cumDist,
            totalDist = totalDist,
            stopIdToIdx = stopIdToIdx,
            offsetsValid = offsetsValid,
            offsetSampleCount = curOffCount,
            lastOffsetSec = curLastOff
        )
        synchronized(lock) {
            geomCache[lineData.key] = built
        }
        return built
    }

    private fun effectiveDosyaKey(trip: TimetableTrip): String {
        val d = trip.dosya.trim()
        if (d.isNotEmpty()) return d
        return trip.bld.trim()
    }

    private fun inferDosyaOperator(dosyaKey: String, bldRatio: Double, kpzRatio: Double): String {
        val normD = normalizeTr(dosyaKey)
        if (normD == "KPZBLD" || kpzRatio >= 0.5) return "KPZ_BLD"
        if (normD == "BLD" || bldRatio >= 0.5) return "BLD"
        if (normD.startsWith("C10") || normD.startsWith("C960")) return "BLD"
        return "OHO"
    }

    private fun estimateRouteHeadwayMin(ttRoute: TimetableRoute): Int {
        val firstDir = ttRoute.directions.firstOrNull() ?: return 30
        val ordered = firstDir.trips
            .mapNotNull { it.firstClockMinutes() }
            .map { if (it < SERVICE_DAY_CUTOFF_MIN) it + 1440 else it }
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

    /**
     * Bir hattın TÜM yönlerindeki canlı araçları aynı anda tek bir bire-bir Macar (Hungarian)
     * matrisinde çözer. Numaralı dosyalar + KPZ BLD / BLD özel seferleri aynı 1. aşamada
     * sıkı işletmeci disipliniyle yarışır; böylece Kepez BLD araçları asla ÖHO dosyasına kaymaz.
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
        val dosyaOpCounts = HashMap<String, IntArray>() // [bldYes, kpzYes, total]
        var locksDirty = false

        for (d in ttRoute.directions) {
            for (t in d.trips) {
                val key = effectiveDosyaKey(t)
                if (key.isEmpty() || normalizeTr(key) == "ILAVE") continue
                allRouteDosyas.add(key)
                val cnt = dosyaOpCounts.getOrPut(key) { intArrayOf(0, 0, 0) }
                cnt[2]++
                val bu = t.bld.trim().uppercase(Locale.US)
                if ("KPZ" in bu) {
                    cnt[1]++
                    cnt[0]++
                } else if ("BLD" in bu) {
                    cnt[0]++
                }
            }
        }
        val activeIlave = findMatchingIlave(ttRoute, nowEff)
        if (allRouteDosyas.isEmpty() && activeIlave == null) return false

        val dosyaOpMap = HashMap<String, String>(allRouteDosyas.size)
        for (key in allRouteDosyas) {
            val cnt = dosyaOpCounts[key] ?: intArrayOf(0, 0, 1)
            val tot = maxOf(1, cnt[2]).toDouble()
            dosyaOpMap[key] = inferDosyaOperator(key, cnt[0] / tot, cnt[1] / tot)
        }
        val hasKpzDosya = dosyaOpMap.values.any { it == "KPZ_BLD" }
        val hasBldDosya = dosyaOpMap.values.any { it == "BLD" }
        val hasOhoDosya = dosyaOpMap.values.any { it == "OHO" }
        val hasMixedBld = (hasBldDosya || hasKpzDosya) && hasOhoDosya
        val routeHeadway = estimateRouteHeadwayMin(ttRoute)

        // Aynı plaka iki yönde birden gelirse ilerlemiş olanı al
        val seenPlates = HashMap<String, BusFeature>()
        val nowMs = System.currentTimeMillis()

        for (lineData in routeDirs) {
            val dirIdx = matchTimetableDirection(ttRoute, lineData, nowEff)
            val ttDir = ttRoute.directions[dirIdx]
            if (!ttDir.hasDosyaColumn || ttDir.trips.isEmpty()) continue

            val candidates = extractCandidateTrips(ttDir, nowEff)
            val explicitDurs = candidates.filter { it.hasExplicitEnd }.map { it.durationMins }.sorted()
            val dirTypicalDur = if (explicitDurs.isNotEmpty()) explicitDurs[explicitDurs.size / 2].toDouble() else 35.0
            val geom = getOrBuildGeom(lineData)
            val colStopIndices = resolveDirectionColumnStops(lineData, ttDir.columns)
            val lastOffsetSec = geom.lastOffsetSec
            val hasOffsets = geom.offsetsValid && lastOffsetSec > 120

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

                val stopCount = lineData.stops.size
                val distFrac = (geom.cumDist[sidx] / geom.totalDist).coerceIn(0.0, 1.0)
                val idxFrac = if (stopCount > 1) (sidx.toDouble() / (stopCount - 1).toDouble()).coerceIn(0.0, 1.0) else 0.0
                val progress = if (offsetElapsed != null) {
                    (offsetElapsed / (lastOffsetSec / 60.0)).coerceIn(0.0, 1.0)
                } else {
                    (0.70 * distFrac + 0.30 * idxFrac).coerceIn(0.0, 1.0)
                }

                val firstStop = lineData.stops[0]
                val distFromStart = haversineMeters(bus.lat, bus.lng, firstStop.lat, firstStop.lng)
                val isParkedStart = (sidx == 0) || (sidx == 1 && distFromStart < 200)
                val isAtEnd = sidx >= (stopCount - 4).coerceAtLeast(2) || progress >= 0.88
                val fleetInfo = FleetRepository.lookup(bus.plate)
                val isKepezBld = fleetInfo != null && (
                    fleetInfo.badge.contains("KPZ", ignoreCase = true) ||
                        fleetInfo.operator.contains("Kepez", ignoreCase = true)
                    )
                val isBld = fleetInfo != null && (
                    isKepezBld ||
                        fleetInfo.badge.contains("BLD", ignoreCase = true) ||
                        fleetInfo.operator.contains("Belediye", ignoreCase = true)
                    )
                val normPlate = normalizeTr(bus.plate)
                val isExplicitOho = isExplicitOhoPlate(normPlate, isBld)
                val lockKey = if (normPlate.isNotEmpty()) "$normPlate|$normLine" else ""

                // İlk duraktan net ve çakışmasız canlı kalkış gözlemi -> gün boyu kilitle
                if (recordObservation && lockKey.isNotEmpty()) {
                    synchronized(lock) {
                        val prev = prevPositions[normPlate]
                        val curLock = dailyLocks[lockKey]
                        val prevAgeMs = if (prev != null) nowMs - prev.observedMs else Long.MAX_VALUE
                        if (prev != null &&
                            prevAgeMs in 1_000L..180_000L &&
                            prev.normLine == normLine &&
                            prev.dir == lineData.dir &&
                            prev.stopIdx in 0..1 &&
                            sidx in 2..4 &&
                            candidates.isNotEmpty() &&
                            (curLock == null || !curLock.fromRemote)
                        ) {
                            val rawElapsed = if (offsetElapsed != null && (lastOffsetSec / 60.0) / dirTypicalDur in 0.75..1.15) {
                                offsetElapsed
                            } else {
                                progress * dirTypicalDur
                            }
                            val estElapsed = rawElapsed.coerceIn(0.0, (prevAgeMs / 60_000.0) + 1.5)
                            val estDepEff = nowEff.toDouble() - estElapsed
                            val depTrip = findUnambiguousDepartureTrip(
                                candidates,
                                estDepEff,
                                isBld,
                                isKepezBld,
                                isExplicitOho,
                                hasMixedBld,
                                hasKpzDosya,
                                dosyaOpMap
                            )
                            if (depTrip != null && depTrip.effectiveKey.isNotBlank() && normalizeTr(depTrip.effectiveKey) != "ILAVE") {
                                dailyLocks[lockKey] = DailyLock(depTrip.effectiveKey, depTrip.depText, fromRemote = false)
                                lockMismatchStreaks.remove(lockKey)
                                locksDirty = true
                            }
                        }
                        prevPositions[normPlate] = PrevBusPos(normLine, lineData.dir, sidx, nowMs)
                    }
                }

                val (locked, lockedRemote, lockedRemoteTrips, prevConfirmed) = if (lockKey.isNotEmpty()) {
                    synchronized(lock) {
                        val rawDl = dailyLocks[lockKey]
                        val dl = if (rawDl != null) {
                            val dlOp = dosyaOpMap[rawDl.dosya]
                            if (dlOp != null && isForbiddenOpForBus(isBld, isKepezBld, isExplicitOho, hasKpzDosya, rawDl.dosya, dlOp, rawDl.fromRemote)) {
                                dailyLocks.remove(lockKey)
                                locksDirty = true
                                null
                            } else rawDl
                        } else null
                        val lastPair = lastConfirmedByKey[normPlate]
                        val prevC = if (lastPair != null && lastPair.first == normLine) {
                            val pOp = dosyaOpMap[lastPair.second]
                            if (pOp != null && isForbiddenOpForBus(isBld, isKepezBld, isExplicitOho, hasKpzDosya, lastPair.second, pOp, false)) {
                                null
                            } else lastPair.second
                        } else null
                        if (dl != null) {
                            QuadLockState(dl.dosya, dl.fromRemote, dl.remoteTrips, prevC)
                        } else {
                            // Çapraz hat kilit mirası (örn. sabah Ç10-4 çalışan araç öğleden sonra Ç14/Ç8'e geçince!)
                            var inherited: QuadLockState? = null
                            for (rd in allRouteDosyas) {
                                val dash = rd.lastIndexOf('-')
                                if (dash <= 0 || dash >= rd.lastIndex) continue
                                val srcNorm = normalizeTr(rd.substring(0, dash))
                                val srcNum = rd.substring(dash + 1)
                                if (srcNorm.isEmpty() || srcNum.isEmpty()) continue
                                val srcLineKey = when (srcNorm) {
                                    "C11KE", "11KE" -> "11KE"
                                    "C11K", "11K" -> "11K"
                                    "C3E" -> "C3EKS"
                                    "C960" -> "960"
                                    else -> srcNorm
                                }
                                val srcLock = dailyLocks["$normPlate|$srcLineKey"] ?: continue
                                if (srcLock.dosya == srcNum) {
                                    val hasActiveCrossTrip = candidates.any { c ->
                                        c.effectiveKey == rd && nowEff in (c.startEffMin - 45)..(c.endEffMin + 35)
                                    }
                                    if (hasActiveCrossTrip) {
                                        // Miras kilit yumuşak tutulur (fromRemote=false): çapraz sefer uyuyorsa kilitlenir,
                                        // araç hedef hatta başka dosyaya verildiyse kendi kendini onarabilir.
                                        inherited = QuadLockState(rd, false, 0, prevC)
                                        break
                                    }
                                }
                            }
                            inherited ?: QuadLockState(null, false, 0, prevC)
                        }
                    }
                } else QuadLockState(null, false, 0, null)

                val feat = BusFeature(
                    bus = bus,
                    lineData = lineData,
                    geom = geom,
                    colStopIndices = colStopIndices,
                    dirIdx = dirIdx,
                    stopIdx = sidx,
                    stopCount = stopCount,
                    progress = progress,
                    offsetElapsedMins = offsetElapsed,
                    lastOffsetMins = if (hasOffsets) lastOffsetSec / 60.0 else null,
                    typicalDurMins = dirTypicalDur,
                    isParkedAtStart = isParkedStart,
                    isAtTripEnd = isAtEnd,
                    isBld = isBld,
                    isKepezBld = isKepezBld,
                    isExplicitOho = isExplicitOho,
                    lockedDosya = locked,
                    lockedFromRemote = lockedRemote,
                    lockedRemoteTrips = lockedRemoteTrips,
                    prevConfirmedDosya = prevConfirmed,
                    candidates = candidates,
                    hasMixedBld = hasMixedBld,
                    hasKpzDosya = hasKpzDosya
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

        // Hattın aktif dosya sütun listesini oluştur (KPZ BLD ve BLD dahil!)
        val dosyaList = allRouteDosyas.toList()
        val nB = features.size
        val nD = dosyaList.size

        val costMatrix = Array(nB) { DoubleArray(nD) { 1e6 } }
        val rawErrMatrix = Array(nB) { DoubleArray(nD) { Double.POSITIVE_INFINITY } }
        val chosenTripMatrix = Array(nB) { arrayOfNulls<CandidateTrip>(nD) }
        val effectiveLocks = Array(nB) { features[it].lockedDosya }
        val autoUnlocked = BooleanArray(nB)
        val secondBestErrByBus = DoubleArray(nB) { Double.POSITIVE_INFINITY }
        val ilaveErrByBus = DoubleArray(nB) { Double.POSITIVE_INFINITY }

        val candsByDosyaPerBus = Array(nB) { bi ->
            val map = HashMap<String, MutableList<CandidateTrip>>()
            for (c in features[bi].candidates) {
                val d = c.effectiveKey
                if (d.isNotEmpty() && normalizeTr(d) != "ILAVE") {
                    map.getOrPut(d) { ArrayList() }.add(c)
                }
            }
            map
        }

        // Canlı kilidin (ve erken sabah düşük-seferli bulut kilidinin) kendi kendini onarması
        // (lockedByValidOwner oluşturulmadan önce çalışır; böylece açılan kilitler anında serbest kalır)
        for (bi in 0 until nB) {
            val bf = features[bi]
            val lockedKey = effectiveLocks[bi]
            val canHealLock = !bf.lockedFromRemote || bf.lockedRemoteTrips < 3
            if (recordObservation &&
                !lockedKey.isNullOrBlank() &&
                normalizeTr(lockedKey) != "ILAVE" &&
                canHealLock &&
                !bf.isParkedAtStart &&
                !bf.isAtTripEnd
            ) {
                val candsByDosya = candsByDosyaPerBus[bi]
                val lockedErrNow = candsByDosya[lockedKey]
                    ?.minOfOrNull { computeBusCandidateError(bf, it, nowEff, lockedKey) }
                    ?: Double.POSITIVE_INFINITY
                var bestOtherErr = Double.POSITIVE_INFINITY
                for ((otherKey, otherCands) in candsByDosya) {
                    if (otherKey == lockedKey) continue
                    val op = dosyaOpMap[otherKey] ?: "OHO"
                    if (isForbiddenOpForBus(bf.isBld, bf.isKepezBld, bf.isExplicitOho, bf.hasKpzDosya, otherKey, op, false)) continue
                    if (bf.hasMixedBld && bf.isBld != (op == "BLD" || op == "KPZ_BLD")) continue
                    val err = otherCands.minOfOrNull { computeBusCandidateError(bf, it, nowEff, lockedKey) } ?: continue
                    if (err < bestOtherErr) bestOtherErr = err
                }
                val normPlate = normalizeTr(bf.bus.plate)
                val lockKey = "$normPlate|$normLine"
                val isDenseRoute = routeHeadway <= 15
                val healErrThreshold = if (isDenseRoute) 24.0 else 20.0
                val healOtherMaxErr = 3.0
                val reqHealPolls = when {
                    isDenseRoute && bf.lockedFromRemote -> 7
                    isDenseRoute -> 6
                    bf.lockedFromRemote -> 5
                    else -> 4
                }
                synchronized(lock) {
                    if (lockedErrNow > healErrThreshold && bestOtherErr <= healOtherMaxErr) {
                        val streak = (lockMismatchStreaks[lockKey] ?: 0) + 1
                        if (streak >= reqHealPolls) {
                            dailyLocks.remove(lockKey)
                            lockMismatchStreaks.remove(lockKey)
                            midRouteVotes.remove(lockKey)
                            lastConfirmedByKey.remove(normPlate)
                            effectiveLocks[bi] = null
                            autoUnlocked[bi] = true
                            locksDirty = true
                        } else {
                            lockMismatchStreaks[lockKey] = streak
                        }
                    } else if (lockedErrNow <= 12.0) {
                        lockMismatchStreaks.remove(lockKey)
                    }
                }
            }
        }

        // Doğru işletmecili aktif araçların kilitli olduğu dosyaları topla (farklı işletmecili kilitsiz araç çalamasın!)
        val lockedByValidOwner = HashSet<String>()
        for (bi in 0 until nB) {
            val bf = features[bi]
            val lk = effectiveLocks[bi] ?: continue
            val op = dosyaOpMap[lk] ?: continue
            val matchesOp = !isForbiddenOpForBus(bf.isBld, bf.isKepezBld, bf.isExplicitOho, bf.hasKpzDosya, lk, op, false) && when {
                bf.hasKpzDosya && bf.isKepezBld -> op == "KPZ_BLD"
                op == "KPZ_BLD" -> bf.isKepezBld
                bf.hasMixedBld -> bf.isBld == (op == "BLD" || op == "KPZ_BLD")
                else -> true
            }
            if (matchesOp) lockedByValidOwner.add(lk)
        }

        for (bi in 0 until nB) {
            val bf = features[bi]
            val effectiveLocked = effectiveLocks[bi]
            val lockedIsIlave = normalizeTr(effectiveLocked.orEmpty()) == "ILAVE"
            val ilaveErr = if (activeIlave != null) {
                val useScaledOff = bf.offsetElapsedMins != null &&
                    bf.lastOffsetMins != null &&
                    bf.lastOffsetMins > 2.0 &&
                    (bf.lastOffsetMins / bf.typicalDurMins) in 0.75..1.15
                val estElapsed = if (useScaledOff) bf.offsetElapsedMins!! else (bf.progress * bf.typicalDurMins)
                val estDep = nowEff - estElapsed
                if (bf.isParkedAtStart) abs(nowEff - activeIlave.second).toDouble()
                else minOf(abs(estDep - activeIlave.second), abs(nowEff - activeIlave.second).toDouble())
            } else {
                Double.POSITIVE_INFINITY
            }
            ilaveErrByBus[bi] = ilaveErr

            if (lockedIsIlave && (activeIlave != null || bf.isAtTripEnd)) {
                continue
            }

            val candsByDosya = candsByDosyaPerBus[bi]

            var bestValidRawErr = Double.POSITIVE_INFINITY
            var secondValidRawErr = Double.POSITIVE_INFINITY

            for (di in 0 until nD) {
                val dosya = dosyaList[di]
                val op = dosyaOpMap[dosya] ?: "OHO"
                val lockedMatches = effectiveLocked != null && effectiveLocked == dosya
                // İşletmeci katı sınırları:
                // - ÖHO (17 H / 17 HO) asla KPZ BLD, Ç10-x, Ç960-x veya BLD dosyasını çalamaz
                //   (yalnızca buluttan doğrulanmış takviye kilidi varsa normal BLD dosyasına izin ver)
                // - Kepez BLD kendi KPZ BLD seferleri varken ÖHO dosyasını çalamaz
                if (isForbiddenOpForBus(bf.isBld, bf.isKepezBld, bf.isExplicitOho, bf.hasKpzDosya, dosya, op, lockedMatches && bf.lockedFromRemote)) {
                    continue
                }

                val opMatchesBus = when {
                    bf.hasKpzDosya && bf.isKepezBld -> op == "KPZ_BLD"
                    bf.hasMixedBld -> bf.isBld == (op == "BLD" || op == "KPZ_BLD")
                    bf.isExplicitOho && (op == "BLD" || op == "KPZ_BLD") -> false
                    else -> true
                }
                // Başka bir doğru-işletmecili aracın kilitli olduğu dosyayı yanlış-işletmecili kilitsiz araç çalamaz!
                if (bf.hasMixedBld && !opMatchesBus && !lockedMatches && dosya in lockedByValidOwner) {
                    continue
                }

                val dCands = candsByDosya[dosya] ?: continue

                if (effectiveLocked != null && !lockedMatches) {
                    // Kesinleşmiş kilidi olan araç son durakta/kalkışta beklerken veya >=3 seferlik
                    // güçlü bulut kilidi varken (yoğun trafik rötarında bile) başka dosyaya kaymasın!
                    if (bf.isParkedAtStart || bf.isAtTripEnd || (bf.lockedFromRemote && bf.lockedRemoteTrips >= 3)) {
                        continue
                    }
                }

                var bestCost = 1e6
                var bestErr = Double.POSITIVE_INFINITY
                var bestCand: CandidateTrip? = null
                val candMaxErr = if (lockedMatches) MAX_LOCKED_MATCH_ERROR_MIN else MAX_MATCH_ERROR_MIN

                for (cand in dCands) {
                    val timeErr = computeBusCandidateError(bf, cand, nowEff, effectiveLocked)
                    if (timeErr > candMaxErr + 4.0) continue

                    // 0'a kırpma YOK: BASE_MATCH_COST (30.0) üzerinden kaydırılmış pozitif maliyet
                    var cost = BASE_MATCH_COST + (if (lockedMatches) minOf(timeErr, MAX_MATCH_ERROR_MIN) else timeErr)
                    // Sıkı işletmeci disiplini: Kepez BLD -> KPZ BLD öncelikli, BLD/ÖHO ayrımı net
                    when {
                        bf.hasKpzDosya && bf.isKepezBld -> {
                            cost += if (op == "KPZ_BLD") -7.0 else 26.0
                        }
                        bf.hasMixedBld -> {
                            // BLD <-> ÖHO çapraz takviye yalnızca takvime gerçekten oturuyorsa (< 8 dk hata) kabul edilsin
                            if (bf.isBld && op == "OHO") cost += 35.0
                            else if (!bf.isBld && (op == "BLD" || op == "KPZ_BLD")) cost += 35.0
                        }
                    }
                    if (effectiveLocked != null) {
                        cost += if (lockedMatches) -7.0 else 18.0
                    } else if (!autoUnlocked[bi] && bf.prevConfirmedDosya != null && bf.prevConfirmedDosya == dosya) {
                        // Son durak dönüşünde az önce doğrulanan dosyasını koru (4 -> 3 -> 4 zıplamasını önler)
                        cost -= 4.5
                    }
                    if (cost < bestCost) {
                        bestCost = cost
                        bestErr = timeErr
                        bestCand = cand
                    }
                }

                if (opMatchesBus && bestErr < bestValidRawErr) {
                    secondValidRawErr = bestValidRawErr
                    bestValidRawErr = bestErr
                } else if (opMatchesBus && bestErr < secondValidRawErr) {
                    secondValidRawErr = bestErr
                }

                val ilaveClearlyBetter = activeIlave != null &&
                    effectiveLocked != dosya &&
                    ilaveErr <= 12.0 &&
                    bestErr > ilaveErr + 10.0

                if (bestCand != null && bestErr <= candMaxErr && !ilaveClearlyBetter) {
                    costMatrix[bi][di] = bestCost
                    rawErrMatrix[bi][di] = bestErr
                    chosenTripMatrix[bi][di] = bestCand
                }
            }
            secondBestErrByBus[bi] = secondValidRawErr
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
                val isLockedMatch = effectiveLocks[bi] != null && effectiveLocks[bi] == dosya
                val acceptErrLimit = if (isLockedMatch) MAX_LOCKED_MATCH_ERROR_MIN else MAX_MATCH_ERROR_MIN
                if (cand != null && err <= acceptErrLimit) {
                    usedDosyas.add(dosya)
                    val isPrevMatch = !autoUnlocked[bi] && bf.prevConfirmedDosya != null && bf.prevConfirmedDosya == dosya
                    val isExactDep = bf.isParkedAtStart && abs(cand.startEffMin - nowEff) <= 3
                    val rivalMargin = secondBestErrByBus[bi] - err
                    val isDenseRoute = routeHeadway <= 12
                    val clearMidRouteHit = if (isDenseRoute) {
                        err <= 3.0 && rivalMargin >= 2.5
                    } else {
                        err <= 5.5 && rivalMargin >= 2.0
                    }
                    val confirmed = isLockedMatch || isExactDep || clearMidRouteHit || (isPrevMatch && (bf.isParkedAtStart || bf.isAtTripEnd))

                    val normPlate = normalizeTr(bf.bus.plate)
                    if (recordObservation && normPlate.isNotEmpty()) {
                        val lockKey = "$normPlate|$normLine"
                        synchronized(lock) {
                            if (confirmed && !bf.isParkedAtStart) {
                                lastConfirmedByKey[normPlate] = normLine to dosya
                            }
                            // Yoldayken ardışık net oylarla kilitle (Ç4/11K-E sık hatlarda komşu farkı + 5 ardışık oy şartı!)
                            val voteErrLimit = if (isDenseRoute) 3.0 else 5.0
                            val voteMarginMin = if (isDenseRoute) 2.5 else 2.0
                            if (!bf.isParkedAtStart && !bf.isAtTripEnd && err <= voteErrLimit && rivalMargin >= voteMarginMin && lockKey !in dailyLocks) {
                                val requiredVotes = when {
                                    isDenseRoute -> 5
                                    routeHeadway >= 20 && err <= 3.5 -> 2
                                    else -> 3
                                }
                                val curVote = midRouteVotes[lockKey]
                                val nextStreak = if (curVote != null && curVote.dosya == dosya) curVote.streak + 1 else 1
                                if (nextStreak >= requiredVotes) {
                                    dailyLocks[lockKey] = DailyLock(dosya, cand.depText, fromRemote = false, remoteTrips = 0)
                                    midRouteVotes.remove(lockKey)
                                    locksDirty = true
                                } else {
                                    midRouteVotes[lockKey] = MidRouteVote(dosya, nextStreak)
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
        // (a) Günlük kilidi veya son durakta az önce doğrulanan dosyası
        // (b) Kepez BLD / BLD özel seferleri (geniş pencere)
        // (c) İlave seferler (trips içindeki 'İlave' + hat notları)
        // (d) Son çare: kullanılmamış en yakın dosya (sıkı işletmeci kuralıyla)
        for (bi in 0 until nB) {
            val bf = features[bi]
            if (bf.bus.stableKey in outEstimates) continue

            val sticky = effectiveLocks[bi] ?: if (autoUnlocked[bi]) null else bf.prevConfirmedDosya
            if (!sticky.isNullOrBlank()) {
                val stickyNorm = normalizeTr(sticky)
                val stickyIsPool = stickyNorm == "ILAVE" ||
                    stickyNorm == "KPZBLD" ||
                    stickyNorm == "BLD"
                if (stickyIsPool || sticky !in usedDosyas) {
                    if (!stickyIsPool) usedDosyas.add(sticky)
                    val depLabel = if (stickyNorm == "ILAVE") activeIlave?.first.orEmpty() else ""
                    outEstimates[bf.bus.stableKey] = DosyaEstimate(
                        dosya = sticky,
                        departureTime = depLabel,
                        errorMinutes = 0.0,
                        isConfirmed = effectiveLocks[bi] != null || bf.isParkedAtStart || bf.isAtTripEnd
                    )
                    continue
                }
            }

            // (b) Kepez BLD / BLD özel seferleri (ör. 11K-E KPZ BLD, 11G BLD, OGR1)
            if (bf.isBld) {
                var bestBldTag = ""
                var bestBldDep = ""
                var bestBldErr = Double.POSITIVE_INFINITY
                for (cand in bf.candidates) {
                    if (cand.trip.dosya.isNotBlank() || cand.trip.bld.isBlank()) continue
                    val tag = cand.trip.bld.trim()
                    val isKpzTag = normalizeTr(tag) == "KPZBLD"
                    if (isKpzTag && !bf.isKepezBld) continue
                    val err = computeBusCandidateError(bf, cand, nowEff, effectiveLocks[bi])
                    val maxBldErr = if (isKpzTag && bf.isKepezBld) 55.0 else 40.0
                    if (err <= maxBldErr && err < bestBldErr) {
                        bestBldErr = err
                        bestBldTag = tag
                        bestBldDep = cand.depText
                    }
                }
                if (bestBldTag.isNotEmpty()) {
                    outEstimates[bf.bus.stableKey] = DosyaEstimate(
                        dosya = bestBldTag,
                        departureTime = bestBldDep,
                        errorMinutes = bestBldErr,
                        isConfirmed = bestBldErr <= 12.0
                    )
                    continue
                }
            }

            // (c) Hat tablosu veya notlarındaki İLAVE seferler (örn. ÇT1 08:10 / 08:40 / 17:00)
            if (activeIlave != null && ilaveErrByBus[bi] <= 22.0) {
                if (recordObservation && ilaveErrByBus[bi] <= 10.0) {
                    val normPlate = normalizeTr(bf.bus.plate)
                    if (normPlate.isNotEmpty()) {
                        val lockKey = "$normPlate|$normLine"
                        synchronized(lock) {
                            if (lockKey !in dailyLocks) {
                                dailyLocks[lockKey] = DailyLock("İlave", activeIlave.first, fromRemote = false)
                                locksDirty = true
                            }
                        }
                    }
                }
                outEstimates[bf.bus.stableKey] = DosyaEstimate(
                    dosya = "İlave",
                    departureTime = activeIlave.first,
                    errorMinutes = ilaveErrByBus[bi],
                    isConfirmed = ilaveErrByBus[bi] <= 10.0
                )
                continue
            }

            // (d) Son çare: kullanılmamış en yakın aday (genişletilmiş ±45 dk pencere, isConfirmed = false)
            var bestDosya = ""
            var bestDep = ""
            var bestScore = Double.POSITIVE_INFINITY
            var bestRawErr = Double.POSITIVE_INFINITY

            for (cand in bf.candidates) {
                val d = cand.effectiveKey
                if (d.isEmpty() || normalizeTr(d) == "ILAVE" || d in usedDosyas) continue
                val op = dosyaOpMap[d] ?: "OHO"
                if (isForbiddenOpForBus(bf.isBld, bf.isKepezBld, bf.isExplicitOho, bf.hasKpzDosya, d, op, false)) continue

                val err = computeBusCandidateError(bf, cand, nowEff, effectiveLocks[bi])
                if (err > FALLBACK_MAX_ERR_MIN) continue
                val opMismatch = (bf.hasMixedBld && bf.isBld != (op == "BLD" || op == "KPZ_BLD")) ||
                    (bf.isExplicitOho && (op == "BLD" || op == "KPZ_BLD"))
                if (opMismatch && err > 8.0) continue
                var score = err + if (opMismatch) 20.0 else 0.0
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

    private fun findMatchingIlave(ttRoute: TimetableRoute, nowEff: Int): Pair<String, Int>? {
        val timeRegex = Regex("\\b(\\d{1,2}:\\d{2})\\b")
        var bestClock: String? = null
        var bestEff = 0
        var bestDelta = Int.MAX_VALUE

        fun consider(clockStr: String) {
            val rawMin = parseClockMinutes(clockStr) ?: return
            val eff = if (rawMin < SERVICE_DAY_CUTOFF_MIN) rawMin + 1440 else rawMin
            if (nowEff in (eff - 15)..(eff + 65)) {
                val delta = abs(nowEff - eff)
                if (delta < bestDelta) {
                    bestDelta = delta
                    bestClock = clockStr
                    bestEff = eff
                }
            }
        }

        // 1) Yeni sitede ÇT1 vb. hatların doğrudan tablo satırlarındaki 'İlave' seferleri
        for (dir in ttRoute.directions) {
            for (trip in dir.trips) {
                if (normalizeTr(trip.dosya) == "ILAVE") {
                    trip.firstClockText()?.let { consider(it) }
                }
            }
        }
        // 2) Hat notlarındaki İLAVE saatleri
        for (note in ttRoute.notes) {
            if (!normalizeTr(note).contains("ILAVE")) continue
            for (m in timeRegex.findAll(note)) {
                consider(m.groupValues[1])
            }
        }
        return bestClock?.let { it to bestEff }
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
                // ÇOMÜ Araştırma Hastanesi durağı Kentkart Ç1/Ç3/Ç4/Ç8 güzergâhlarında "KREŞ" olarak geçer
                // (TIPFAK kullan -> "İMAM HATİP" kelimesindeki "TIP" ile yanlış eşleşmez!)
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

    private fun resolveDirectionColumnStops(
        lineData: LineDirectionData,
        columns: List<String>
    ): List<Int> {
        val nStops = lineData.stops.size
        if (columns.isEmpty() || nStops < 2) return emptyList()
        return List(columns.size) { ci ->
            when (ci) {
                0 -> 0
                columns.lastIndex -> nStops - 1
                else -> resolveColumnStopIndex(lineData, columns[ci])
            }
        }
    }

    /**
     * Aracın güzergâhtaki konumuna göre (kalkış bekleyen, yolda, son durakta bekleyen)
     * aday seferle arasındaki dakika hatasını hesaplar.
     * Geçerli Kentkart offseti olmayan hatlarda İskele / Kepez Meydan / Cuma Pazarı gibi
     * tarife ara kontrol noktaları arasında parçalı doğrusal enterpolasyon kullanır.
     */
    private fun computeBusCandidateError(
        bf: BusFeature,
        cand: CandidateTrip,
        nowEff: Int,
        effectiveLocked: String? = bf.lockedDosya
    ): Double {
        var interStartIdx = 0
        var startFrac = 0.0
        if (cand.startColIdx > 0) {
            val resolvedIdx = bf.colStopIndices.getOrNull(cand.startColIdx)?.takeIf { it >= 0 }
                ?: resolveColumnStopIndex(bf.lineData, cand.startColName)
            if (resolvedIdx >= 0 && resolvedIdx < bf.geom.cumDist.size && bf.stopCount > 1) {
                interStartIdx = resolvedIdx
                val df = (bf.geom.cumDist[resolvedIdx] / bf.geom.totalDist).coerceIn(0.0, 1.0)
                val idf = (resolvedIdx.toDouble() / (bf.stopCount - 1).toDouble()).coerceIn(0.0, 1.0)
                startFrac = (0.70 * df + 0.30 * idf).coerceIn(0.0, 0.75)
            } else {
                startFrac = 0.08
            }
        }

        val effProgress = if (cand.startColIdx > 0 && bf.progress > 0.0) {
            val denom = (1.0 - startFrac).coerceAtLeast(0.20)
            ((bf.progress - startFrac) / denom).coerceIn(0.0, 1.0)
        } else {
            bf.progress
        }

        // Kentkart'ın bozuk arrival_offset ölçeğini (örn. Ç7 dir=1: 22 dk vs gerçek 60 dk, ÇT3: 45 vs 70)
        // tarife süresine göre orantılı düzelt — Kentkart'ın şehir içi/otoyol hız profili korunur!
        val offsetRatio = if (bf.lastOffsetMins != null && bf.lastOffsetMins > 2.0) {
            bf.lastOffsetMins / cand.durationMins.toDouble()
        } else null
        val useRawOffset = cand.startColIdx == 0 &&
            bf.offsetElapsedMins != null &&
            offsetRatio != null &&
            offsetRatio in 0.75..1.15

        // Geçerli Kentkart offseti yoksa (veya ara sütundan kalkışlı seferse) ve tarifede >=3 çözülmüş
        // durak sütunu varsa (örn. Ç4, 11K, 11K-E, 11G, Ç8 dir=1, ÇT3 dir=1) ara kontrol noktaları
        // arasında parçalı doğrusal zaman hesabı yap; geçerli 40 noktalı Kentkart GPS eğrisini koru!
        var checkpointErr: Double? = null
        if ((bf.offsetElapsedMins == null || cand.startColIdx > 0) &&
            cand.checkpoints.size >= 3 &&
            bf.colStopIndices.isNotEmpty()
        ) {
            val rawAnchors = ArrayList<Pair<Int, Int>>(cand.checkpoints.size)
            for ((colIdx, effMin) in cand.checkpoints) {
                val si = bf.colStopIndices.getOrNull(colIdx) ?: -1
                if (si >= 0 && si < bf.geom.cumDist.size &&
                    (rawAnchors.isEmpty() || (si > rawAnchors.last().first && effMin > rawAnchors.last().second))
                ) {
                    rawAnchors.add(si to effMin)
                }
            }
            val anchors = ArrayList<Pair<Int, Int>>(rawAnchors.size)
            if (rawAnchors.size >= 3) {
                anchors.add(rawAnchors.first())
                for (k in 1 until rawAnchors.lastIndex) {
                    val (si, tm) = rawAnchors[k]
                    val (prevSi, prevTm) = anchors.last()
                    val segM = bf.geom.cumDist[si] - bf.geom.cumDist[prevSi]
                    val dtMin = (tm - prevTm).toDouble()
                    val speedKmh = if (dtMin > 0.0) (segM / 1000.0) / (dtMin / 60.0) else 99.0
                    if ((si - prevSi <= 2 && speedKmh < 10.0) || (segM < 1800.0 && speedKmh < 8.5)) {
                        continue
                    }
                    anchors.add(si to tm)
                }
                anchors.add(rawAnchors.last())
            }
            if (anchors.size >= 3) {
                val s = bf.stopIdx
                val expectedNow = when {
                    s <= anchors.first().first -> anchors.first().second.toDouble()
                    s >= anchors.last().first -> anchors.last().second.toDouble()
                    else -> {
                        var interp = cand.startEffMin + effProgress * cand.durationMins
                        for (ai in 0 until anchors.lastIndex) {
                            val (s0, t0) = anchors[ai]
                            val (s1, t1) = anchors[ai + 1]
                            if (s in s0..s1) {
                                val segDist = bf.geom.cumDist[s1] - bf.geom.cumDist[s0]
                                val fDist = if (segDist > 10.0) {
                                    ((bf.geom.cumDist[s] - bf.geom.cumDist[s0]) / segDist).coerceIn(0.0, 1.0)
                                } else {
                                    ((s - s0).toDouble() / maxOf(1, s1 - s0).toDouble()).coerceIn(0.0, 1.0)
                                }
                                val fIdx = ((s - s0).toDouble() / maxOf(1, s1 - s0).toDouble()).coerceIn(0.0, 1.0)
                                val frac = (0.70 * fDist + 0.30 * fIdx).coerceIn(0.0, 1.0)
                                interp = t0 + frac * (t1 - t0)
                                break
                            }
                        }
                        interp
                    }
                }
                checkpointErr = abs(nowEff.toDouble() - expectedNow)
            }
        }

        var timeErr = if (checkpointErr != null) {
            checkpointErr
        } else {
            val elapsed = if (useRawOffset) {
                bf.offsetElapsedMins!!
            } else {
                effProgress * cand.durationMins
            }
            val estDep = nowEff - elapsed
            val depErr = abs(estDep - cand.startEffMin)

            // Offset yoksa veya ölçeği düzeltildiyse ve tarifede varış saati varsa kalkış+varış ağırlıklı hata
            if (!useRawOffset && cand.hasExplicitEnd) {
                val remaining = (1.0 - effProgress) * cand.durationMins
                val estArr = nowEff + remaining
                val arrErr = abs(estArr - cand.endEffMin)
                val blended = (1.0 - effProgress) * depErr + effProgress * arrErr
                minOf(depErr, blended)
            } else {
                depErr
            }
        }

        // İlk durakta (veya kilitli aracın son durak bekleme cebinde / ara kalkış durağında) bekleyen araç:
        // Yalnızca YAKLAŞAN (veya en fazla 2 dk geçmiş) kalkışa indirim ver — 5-10 dk önce
        // kalkmış olan komşu dosyanın seferi asla yaklaşan kendi seferini yenemesin!
        val atTripStart = bf.isParkedAtStart ||
            (bf.stopIdx == 1 && effectiveLocked != null && effectiveLocked == cand.effectiveKey) ||
            (cand.startColIdx > 0 && abs(bf.stopIdx - interStartIdx) <= 2)
        if (atTripStart && cand.startEffMin in (nowEff - 2)..(nowEff + 75)) {
            val deltaFuture = (cand.startEffMin - nowEff).coerceAtLeast(0)
            val deltaPast = (nowEff - cand.startEffMin).coerceAtLeast(0)
            val waitErr = deltaFuture * 0.35 + deltaPast * 1.1
            if (waitErr < timeErr) timeErr = waitErr
        }

        // Son durak civarında (seferini bitirip bekleyen araç)
        if (bf.isAtTripEnd && cand.endEffMin in (nowEff - 65)..(nowEff + 15)) {
            val endWaitErr = abs(nowEff - cand.endEffMin).toDouble() * 0.45
            if (endWaitErr < timeErr) timeErr = endWaitErr
        }

        return timeErr
    }

    private fun currentTrNowMinutes(): Int {
        val cal = Calendar.getInstance(TR_TIME_ZONE)
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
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

    private fun expandDirEndpointTokens(colText: String, titlePart: String): Set<String> {
        val toks = HashSet(expandStopTokens("$colText $titlePart"))
        val normCol = normalizeTr(colText)
        val normTitle = normalizeTr(titlePart)
        if (normCol.startsWith("CANAKKALE") || normTitle.startsWith("CANAKKALE")) {
            STOP_ALIASES["SSK"]?.let { toks.addAll(it) }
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
        var sTok = expandStopTokens(startName)
        var eTok = expandStopTokens(endName)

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
        if (!hasDardanos) {
            if ("DARDANOS" in sTok) {
                sTok = HashSet(sTok).apply { STOP_ALIASES["TOKI"]?.let { addAll(it) } }
            }
            if ("DARDANOS" in eTok) {
                eTok = HashSet(eTok).apply { STOP_ALIASES["TOKI"]?.let { addAll(it) } }
            }
        }

        var bestIdx = 0
        var bestScore = Int.MIN_VALUE
        for (idx in dirs.indices) {
            val d = dirs[idx]
            val (cStart, cEnd) = dirPairs[idx]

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
            var depText = ""
            val checkpoints = ArrayList<Pair<Int, Int>>(trip.times.size)

            for (i in trip.times.indices) {
                val m = parseClockMinutes(trip.times[i]) ?: continue
                var eff = if (m < SERVICE_DAY_CUTOFF_MIN) m + 1440 else m
                if (checkpoints.isNotEmpty() && eff < checkpoints.last().second - 720) {
                    eff += 1440
                }
                if (firstCol < 0) {
                    firstCol = i
                    depText = trip.times[i].trim()
                }
                if (checkpoints.isEmpty() || eff >= checkpoints.last().second) {
                    checkpoints.add(i to eff)
                }
            }
            if (checkpoints.isEmpty() || firstCol < 0) continue
            // Sadece son sütunda (Varış) tek saat olan satırlar (örn. Ç4 ['','','08:00']) kalkış değildir
            if (trip.times.size >= 2 && firstCol == trip.times.lastIndex && checkpoints.size == 1) continue

            val sEff = checkpoints.first().second
            val hasExplicitEnd = checkpoints.size >= 2 && checkpoints.last().second > sEff
            val eEff = if (hasExplicitEnd) checkpoints.last().second else sEff + 32

            // Başlangıçtan 75 dk önce (uzun son durak molaları) ile varıştan 65 dk sonrasına kadar aday havuzunda tut
            if (nowEff in (sEff - 75)..(eEff + 65)) {
                val effKey = effectiveDosyaKey(trip)
                val colName = dir.columns.getOrNull(firstCol).orEmpty()
                out.add(CandidateTrip(trip, effKey, depText, sEff, eEff, hasExplicitEnd, firstCol, colName, checkpoints))
            }
        }
        return out
    }

    private fun findUnambiguousDepartureTrip(
        candidates: List<CandidateTrip>,
        estDepEff: Double,
        isBld: Boolean,
        isKepezBld: Boolean,
        isExplicitOho: Boolean,
        hasMixedBld: Boolean,
        hasKpzDosya: Boolean,
        dosyaOpMap: Map<String, String>
    ): CandidateTrip? {
        var best: CandidateTrip? = null
        var bestScore = Double.POSITIVE_INFINITY
        var secondBestScore = Double.POSITIVE_INFINITY
        for (c in candidates) {
            if (c.effectiveKey.isEmpty()) continue
            val op = dosyaOpMap[c.effectiveKey] ?: "OHO"
            if (isForbiddenOpForBus(isBld, isKepezBld, isExplicitOho, hasKpzDosya, c.effectiveKey, op, false)) continue

            val diff = abs(estDepEff - c.startEffMin.toDouble())
            if (diff > 4.5) continue
            var score = diff
            if (hasMixedBld && isBld != (op == "BLD" || op == "KPZ_BLD")) {
                score += 20.0
            }
            if (score < bestScore) {
                secondBestScore = bestScore
                bestScore = score
                best = c
            } else if (score < secondBestScore) {
                secondBestScore = score
            }
        }
        // Yalnızca tek net kalkış varsa (rakip dosya >= 2.5 dk daha uzaktaysa) kilitle
        return if (best != null && bestScore <= 4.5 && (secondBestScore - bestScore) >= 2.5) best else null
    }

    private fun buildCumulativeStopDistances(lineData: LineDirectionData): DoubleArray {
        val stops = lineData.stops
        val n = stops.size
        val arr = DoubleArray(n)
        if (n < 2) return arr
        val segs = DoubleArray(n - 1) { i ->
            haversineMeters(stops[i].lat, stops[i].lng, stops[i + 1].lat, stops[i + 1].lng).toDouble()
        }
        // Geometrik üçgen-sıçrama filtresi: Kentkart'ın yanlış koordinatlı duraklarını
        // (Ç4 dir=1 ANAFARTALAR KAMPÜSÜ, ÇT2 DARDANOS CAMİİ, Ç5 CEZAEVİ, 11Ç AHMET PİRİŞTİNA)
        // gerçek komşu mesafesine indirger; Ç10/Ç13/Ç14/11K-E gerçek otoyol geçişlerini korur!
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
        midRouteVotes.clear()
        lockMismatchStreaks.clear()
        lastConfirmedByKey.clear()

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
                val r = obj.optBoolean("r", false)
                val n = obj.optInt("n", if (r) 2 else 0)
                if (d.isNotEmpty()) {
                    dailyLocks[k] = DailyLock(d, t, fromRemote = r, remoteTrips = n)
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
                root.put(k, JSONObject().put("d", v.dosya).put("t", v.observedTime).put("r", v.fromRemote).put("n", v.remoteTrips))
            }
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DATE, today)
            .putString(KEY_LOCKS_JSON, root.toString())
            .apply()
    }
}
