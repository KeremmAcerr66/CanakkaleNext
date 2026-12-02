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

    fun isPastDate(dateKey: String): Boolean = dateKey.length == 10 && dateKey < todayDateKey()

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

    /**
     * Bir aracın belirli bir geçmiş günde belirli bir hatta yaptığı tüm sefer saatlerini
     * o günün (Hafta İçi / Cuma / Hafta Sonu) tarifesiyle karşılaştırarak çalıştığı dosya
     * numarasını belirler; tarife eşleşmezse JSON'daki kayıtlı dosya değerine düşer.
     */
    fun resolveDosyaForGroup(
        dateKey: String,
        line: String,
        entries: List<TripHistoryEntry>,
        timetableDb: TimetableDatabase?
    ): String {
        val normLine = normalizeTr(line)
        val startMins = entries.mapNotNull { it.startMinutes.takeIf { m -> m >= 0 } }

        if (timetableDb != null && startMins.isNotEmpty()) {
            val route = findRouteForDate(dateKey, normLine, timetableDb)
            if (route != null) {
                val timesByDosya = LinkedHashMap<String, MutableList<Int>>()
                for (dir in route.directions) {
                    for (trip in dir.trips) {
                        val d = trip.dosya.trim()
                        if (d.isEmpty()) continue
                        val firstMin = trip.firstClockMinutes() ?: continue
                        timesByDosya.getOrPut(d) { ArrayList() }.add(firstMin)
                    }
                }
                var bestDosya = ""
                var bestMatched = 0
                var bestAvgErr = Double.MAX_VALUE

                for ((dosya, schedMins) in timesByDosya) {
                    if (schedMins.isEmpty()) continue
                    var matched = 0
                    var errSum = 0.0
                    for (sm in startMins) {
                        var minDiff = Int.MAX_VALUE
                        for (t in schedMins) {
                            val diff = circularMinDiff(sm, t)
                            if (diff < minDiff) minDiff = diff
                        }
                        if (minDiff <= 8) {
                            matched++
                            errSum += minDiff
                        }
                    }
                    if (matched > 0) {
                        val avgErr = errSum / matched
                        if (matched > bestMatched || (matched == bestMatched && avgErr < bestAvgErr)) {
                            bestMatched = matched
                            bestAvgErr = avgErr
                            bestDosya = dosya
                        }
                    }
                }
                if (bestDosya.isNotEmpty()) {
                    return formatDosyaLabel(bestDosya)
                }
            }
        }

        // Tarife eşleşmediyse JSON'da kayıtlı en sık dosya numarasını kullan
        val stored = entries
            .map { it.dosya.trim() }
            .filter { it.isNotEmpty() }
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
            .orEmpty()
        return formatDosyaLabel(stored)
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

        if (isFriday) {
            db.friday.routes.firstOrNull { normalizeTr(it.code) == normLine }?.let { return it }
        }
        val primary = if (isWeekend) db.weekend else db.weekday
        return primary.routes.firstOrNull { normalizeTr(it.code) == normLine }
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
                        dayList.add(
                            TripHistoryEntry(
                                plate = plate,
                                line = bus.line,
                                startTime = formatClockMin(finalStartMin),
                                dir = bus.dir,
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
                        // Aynı gün (bugün) ve gelecek günler kesinlikle hariç!
                        if (d.length != 10 || d >= today) continue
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
                    if (d.length != 10 || d >= today) continue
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
            if (yesterday !in dateMap) {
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
        if (!isPastDate(dateKey)) {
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
                    val dosya = o.optString("dosya").trim()
                    if (plate.isNotEmpty() && line.isNotEmpty() && parseClockMinutes(st) != null) {
                        remoteTrips.add(
                            TripHistoryEntry(
                                plate = plate,
                                line = line,
                                startTime = st,
                                dir = dir,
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
                        val dosya = o.optString("dosya").trim()
                        if (plate.isNotEmpty() && line.isNotEmpty() && parseClockMinutes(st) != null) {
                            list.add(
                                TripHistoryEntry(
                                    plate = plate,
                                    line = line,
                                    startTime = st,
                                    dir = dir,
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
        if (bus.stopId.isNotEmpty()) {
            val byId = stops.indexOfFirst { it.id == bus.stopId }
            if (byId >= 0) return byId
        }
        var bestIdx = 0
        var bestDist = Int.MAX_VALUE
        for (i in stops.indices) {
            val d = haversineMeters(bus.lat, bus.lng, stops[i].lat, stops[i].lng)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return if (bestDist <= 450) bestIdx else 1
    }

    private fun resolveOffsetSec(
        bus: LiveBus,
        lineData: LineDirectionData,
        stopIdx: Int,
        stopCount: Int
    ): Int {
        lineData.stopOffsetsSec[bus.stopId]?.let { off ->
            if (stopIdx == 0 || off > 0) return off.coerceAtLeast(0)
        }
        if (stopIdx in 0 until stopCount) {
            val sid = lineData.stops[stopIdx].id
            lineData.stopOffsetsSec[sid]?.let { off ->
                if (stopIdx == 0 || off > 0) return off.coerceAtLeast(0)
            }
        }
        if (stopIdx <= 0) return 0
        if (stopCount > 1) {
            val progress = (stopIdx.toDouble() / (stopCount - 1).toDouble()).coerceIn(0.0, 1.0)
            return (progress * 28.0 * 60.0).roundToInt().coerceAtLeast(60)
        }
        return 0
    }

    private fun extractTodayDepartures(db: TimetableDatabase): Map<String, List<Int>> {
        val map = HashMap<String, List<Int>>()
        fun addSection(routes: List<TimetableRoute>) {
            for (r in routes) {
                val code = normalizeTr(r.code)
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
        }
        val primary = if (isWeekdayToday()) db.weekday else db.weekend
        addSection(primary.routes)
        if (isFridayToday()) {
            addSection(db.friday.routes)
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

    private fun cleanPlate(raw: String): String =
        raw.trim().replace(Regex("[-\\s]+"), " ").uppercase(Locale.US)
}
