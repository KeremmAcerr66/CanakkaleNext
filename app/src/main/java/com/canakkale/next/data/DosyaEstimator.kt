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
import com.canakkale.next.model.isFridayToday
import com.canakkale.next.model.isWeekdayToday
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.model.parseClockMinutes
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
        if (clean.all { it.isDigit() }) return "$clean nolu dosya"
        val dashIdx = clean.lastIndexOf('-')
        if (dashIdx > 0 && dashIdx < clean.lastIndex) {
            val left = clean.substring(0, dashIdx)
            val right = clean.substring(dashIdx + 1)
            if (right.all { it.isDigit() }) {
                val prettyLeft = if (left.equals("11KE", ignoreCase = true)) "11K-E" else left
                return "$prettyLeft $right nolu dosya"
            }
        }
        return "$clean dosya"
    }

    fun formatDetailLine(): String {
        val prefix = if (isConfirmed || errorMinutes <= 6.5) "Çalıştığı Dosya" else "Tahmini Dosya"
        val label = formattedDosyaLabel()
        return "$prefix: $label"
    }
}

class DosyaEstimator(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "dosya_daily_locks_prefs"
        private const val KEY_DATE = "lock_date"
        private const val KEY_LOCKS_JSON = "locks_json"
        private const val MAX_MATCH_ERROR_MIN = 20.0
        private const val UNASSIGNED_COST = 21.0
        private const val MAX_ROUTE_SNAP_METERS = 420

        private val STOP_ALIASES: Map<String, Set<String>> = mapOf(
            "ELBI" to setOf("ELBI", "HUSEYIN", "KAMPUS", "TERZIOGLU", "ARDES", "MUHENDISLIK"),
            "SSK" to setOf("SSK", "ESKISSK"),
            "GAZIMECLISI" to setOf("GAZI", "MECLISI", "ESENLER"),
            "NUSRAT" to setOf("NUSRAT", "YURDU", "BURSA"),
            "PARK17" to setOf("PARK", "PARK17", "960", "TOKI"),
            "DARDANOS" to setOf("DARDANOS", "YERLESKE"),
            "TOKI" to setOf("TOKI", "144", "KEPEZ"),
            "GUZELYALI" to setOf("GUZELYALI", "HALKPLAJ", "PLAJ"),
            "OTOGAR" to setOf("OTOGAR"),
            "DEVLET" to setOf("DEVLET", "MAE", "DHASTANESI"),
            "ESKIHASTANE" to setOf("ESKIHASTANE", "ESKIHST", "EHST", "HALKBAHCE"),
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
        val startColIdx: Int
    ) {
        val durationMins: Int
            get() = (endEffMin - startEffMin).coerceIn(12, 110)
    }

    private data class BusFeature(
        val bus: LiveBus,
        val stopIdx: Int,
        val progress: Double,
        val offsetElapsedMins: Double?,
        val isParkedAtTerminus: Boolean,
        val isBld: Boolean,
        val lockedDosya: String?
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
     * Önbellekte varsa anında döner; ilk açılışta kısmi yükleme sırasında tıklandıysa
     * yalnızca ilgili hattı milisaniyeler içinde anlık hesaplayıp sonucu hemen döner.
     */
    fun getOrComputeEstimate(
        bus: LiveBus,
        snapshot: TransitSnapshot,
        timetableDb: TimetableDatabase?
    ): DosyaEstimate? {
        estimatesByKey[bus.stableKey]?.let { return it }
        if (timetableDb == null) return null

        val lineData = snapshot.lines["${bus.line}_${bus.dir}"]
            ?: snapshot.lines.values.firstOrNull {
                normalizeTr(it.line) == normalizeTr(bus.line) && it.dir == bus.dir
            }
            ?: return null

        val nowRaw = currentNowMinutes()
        val nowEff = if (nowRaw < 240) nowRaw + 1440 else nowRaw
        val routeLookup = buildTodayRouteMap(timetableDb)
        val ttRoute = resolveTimetableRoute(routeLookup, lineData.line) ?: return null

        val out = HashMap<String, DosyaEstimate>(lineData.buses.size)
        computeLineDirection(lineData, ttRoute, nowEff, out, recordObservation = false)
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
        val nowEff = if (nowRaw < 240) nowRaw + 1440 else nowRaw
        val routeLookup = buildTodayRouteMap(timetableDb)
        if (routeLookup.isEmpty()) return

        val nextEstimates = HashMap<String, DosyaEstimate>(snapshot.allBuses.size)
        var locksDirty = false

        for (lineData in snapshot.lines.values) {
            if (lineData.buses.isEmpty() || lineData.stops.size < 2) continue
            val ttRoute = resolveTimetableRoute(routeLookup, lineData.line) ?: continue
            if (computeLineDirection(lineData, ttRoute, nowEff, nextEstimates, recordObservations)) {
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

    private fun computeLineDirection(
        lineData: LineDirectionData,
        ttRoute: TimetableRoute,
        nowEff: Int,
        outEstimates: MutableMap<String, DosyaEstimate>,
        recordObservation: Boolean
    ): Boolean {
        if (lineData.buses.isEmpty() || lineData.stops.size < 2 || ttRoute.directions.isEmpty()) return false
        val dirIdx = matchTimetableDirection(ttRoute, lineData)
        val ttDir = ttRoute.directions[dirIdx]
        if (!ttDir.hasDosyaColumn || ttDir.trips.isEmpty()) return false

        val candidates = extractCandidateTrips(ttDir, nowEff)
        val hasMixedBld = ttDir.trips.any { it.bld.isNotBlank() } && ttDir.trips.any { it.bld.isBlank() }
        val normLine = normalizeTr(lineData.line)
        val geom = getOrBuildGeom(lineData)
        val lastOffsetSec = lineData.stops.lastOrNull()?.let { lineData.stopOffsetsSec[it.id] } ?: 0
        val hasOffsets = lastOffsetSec > 120
        var locksDirty = false

        val features = ArrayList<BusFeature>(lineData.buses.size)
        for (bus in lineData.buses) {
            var sidx = if (bus.stopId.isNotBlank()) geom.stopIdToIdx[bus.stopId] ?: -1 else -1
            if (sidx < 0) {
                sidx = findNearestStopIdx(lineData, bus.lat, bus.lng)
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

            val isParked = sidx <= 1
            val isBld = FleetRepository.lookup(bus.plate) != null
            val normPlate = normalizeTr(bus.plate)
            val lockKey = if (normPlate.isNotEmpty()) "$normPlate|$normLine" else ""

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

            features.add(
                BusFeature(
                    bus = bus,
                    stopIdx = sidx,
                    progress = progress,
                    offsetElapsedMins = offsetElapsed,
                    isParkedAtTerminus = isParked,
                    isBld = isBld,
                    lockedDosya = locked
                )
            )
        }

        if (features.isEmpty()) return locksDirty

        val validCandidates = candidates.filter { it.trip.dosya.isNotBlank() }
        if (validCandidates.isNotEmpty()) {
            val nB = features.size
            val nC = validCandidates.size
            val costMatrix = Array(nB) { DoubleArray(nC) { Double.POSITIVE_INFINITY } }
            val rawErrMatrix = Array(nB) { DoubleArray(nC) { Double.POSITIVE_INFINITY } }

            for (bi in 0 until nB) {
                val bf = features[bi]
                for (ci in 0 until nC) {
                    val cand = validCandidates[ci]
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
                    var timeErr = abs(estDep - cand.startEffMin)

                    // İlk durakta (veya 144 TOKİ gibi ara kalkış noktasında) kalkış bekleyen araç
                    val atTripStart = bf.isParkedAtTerminus || (cand.startColIdx > 0 && bf.stopIdx <= 5)
                    if (atTripStart && cand.startEffMin in (nowEff - 6)..(nowEff + 32)) {
                        val waitDiff = abs(cand.startEffMin - nowEff).toDouble() * 0.55
                        if (waitDiff < timeErr) {
                            timeErr = waitDiff
                        }
                    }

                    if (timeErr > MAX_MATCH_ERROR_MIN + 2.0) continue

                    var cost = timeErr
                    if (hasMixedBld && bf.isBld != cand.trip.bld.isNotBlank()) {
                        cost += 7.5
                    }
                    if (bf.lockedDosya != null && bf.lockedDosya == cand.trip.dosya) {
                        cost = (cost - 4.0).coerceAtLeast(0.0)
                    }

                    costMatrix[bi][ci] = cost
                    rawErrMatrix[bi][ci] = timeErr
                }
            }

            val assigned = solveOneToOneAssignment(costMatrix, UNASSIGNED_COST)
            for (bi in 0 until nB) {
                val bf = features[bi]
                val ci = assigned[bi]
                if (ci >= 0) {
                    val cand = validCandidates[ci]
                    val err = rawErrMatrix[bi][ci]
                    if (err <= MAX_MATCH_ERROR_MIN) {
                        val isLockedMatch = bf.lockedDosya != null && bf.lockedDosya == cand.trip.dosya
                        val isExactTerminusDep = bf.isParkedAtTerminus && abs(cand.startEffMin - nowEff) <= 3
                        outEstimates[bf.bus.stableKey] = DosyaEstimate(
                            dosya = cand.trip.dosya,
                            departureTime = cand.depText,
                            errorMinutes = err,
                            isConfirmed = isLockedMatch || isExactTerminusDep
                        )
                        continue
                    }
                }

                val normPlate = normalizeTr(bf.bus.plate)
                if (normPlate.isNotEmpty()) {
                    val saved = synchronized(lock) { dailyLocks["$normPlate|$normLine"] }
                    if (saved != null) {
                        outEstimates[bf.bus.stableKey] = DosyaEstimate(
                            dosya = saved.dosya,
                            departureTime = "",
                            errorMinutes = 0.0,
                            isConfirmed = true
                        )
                    }
                }
            }
        }
        return locksDirty
    }

    private fun buildTodayRouteMap(db: TimetableDatabase): Map<String, TimetableRoute> {
        val map = LinkedHashMap<String, TimetableRoute>()
        if (!isWeekdayToday()) {
            for (r in db.weekend.routes) {
                map[normalizeTr(r.code)] = r
            }
            return map
        }
        for (r in db.weekday.routes) {
            map[normalizeTr(r.code)] = r
        }
        if (isFridayToday()) {
            for (r in db.friday.routes) {
                map[normalizeTr(r.code)] = r
            }
        }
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

    private fun matchTimetableDirection(ttRoute: TimetableRoute, lineData: LineDirectionData): Int {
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

            val score = matchStart * 3 + matchEnd * 3 - wrongStart * 2 - wrongEnd * 2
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
            var depText = ""

            for (i in trip.times.indices) {
                val m = parseClockMinutes(trip.times[i]) ?: continue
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
            if (sEff < 240) sEff += 1440
            if (eEff < sEff) eEff += 1440
            if (eEff == sEff) eEff = sEff + 30

            if (nowEff in (sEff - 35)..(eEff + 25)) {
                out.add(CandidateTrip(trip, depText, sEff, eEff, firstCol))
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

    private fun findNearestStopIdx(lineData: LineDirectionData, lat: Double, lng: Double): Int {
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
        return bestIdx
    }

    /**
     * Aynı hat/yöndeki araçları aday seferlere birebir (çakışmasız) minimum maliyetle eşleştirir.
     * Küçük matrislerde (nBuses <= 8) kesin optimal çözüm, daha büyüklerde açgözlü eşleştirme kullanır.
     */
    private fun solveOneToOneAssignment(costMatrix: Array<DoubleArray>, unassignedCost: Double): IntArray {
        val nB = costMatrix.size
        val nC = if (nB > 0) costMatrix[0].size else 0
        val result = IntArray(nB) { -1 }
        if (nB == 0 || nC == 0) return result

        if (nB <= 8 && nC <= 12) {
            var bestTotal = Double.POSITIVE_INFINITY
            val bestAssign = IntArray(nB) { -1 }
            val curAssign = IntArray(nB) { -1 }
            val usedCol = BooleanArray(nC)

            fun dfs(bi: Int, curCost: Double) {
                if (curCost >= bestTotal) return
                if (bi == nB) {
                    bestTotal = curCost
                    curAssign.copyInto(bestAssign)
                    return
                }
                // Aday seferlere atama dene (düşük maliyetten başla -> hızlı budama)
                val validCols = (0 until nC)
                    .filter { !usedCol[it] && costMatrix[bi][it] < unassignedCost }
                    .sortedBy { costMatrix[bi][it] }

                for (ci in validCols) {
                    usedCol[ci] = true
                    curAssign[bi] = ci
                    dfs(bi + 1, curCost + costMatrix[bi][ci])
                    usedCol[ci] = false
                }
                // Eşleştirmeme seçeneği
                curAssign[bi] = -1
                dfs(bi + 1, curCost + unassignedCost)
            }

            dfs(0, 0.0)
            return bestAssign
        }

        // Geniş gruplar için açgözlü birebir eşleştirme
        val pairs = ArrayList<Triple<Double, Int, Int>>()
        for (bi in 0 until nB) {
            for (ci in 0 until nC) {
                val c = costMatrix[bi][ci]
                if (c < unassignedCost) pairs.add(Triple(c, bi, ci))
            }
        }
        pairs.sortBy { it.first }
        val usedB = BooleanArray(nB)
        val usedC = BooleanArray(nC)
        for ((_, bi, ci) in pairs) {
            if (!usedB[bi] && !usedC[ci]) {
                usedB[bi] = true
                usedC[ci] = true
                result[bi] = ci
            }
        }
        return result
    }

    private fun todayDateKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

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
