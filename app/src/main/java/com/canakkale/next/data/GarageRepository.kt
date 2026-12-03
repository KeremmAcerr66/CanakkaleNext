package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.R
import com.canakkale.next.model.GARAGE_LINE_CODE
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.normalizeTr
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
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class GarageBusDetail(
    val plate: String,
    val workedLines: List<String>,
    val lastLine: String,
    val rawDosya: String,
    val dosyaLabel: String,
    val garageName: String,
    val lat: Double,
    val lng: Double,
    val isExactGarageGps: Boolean,
    val enteredAt: String,
    val lastStopName: String,
    val ac: Boolean,
    val bike: Boolean
) {
    fun searchSummary(): String {
        val lineTxt = workedLines.joinToString(", ").ifBlank { lastLine }
        return buildList {
            if (lineTxt.isNotBlank()) add(lineTxt)
            if (dosyaLabel.isNotBlank()) add(dosyaLabel)
        }.joinToString(" • ")
    }
}

data class DisplayBusState(
    val allDisplayBuses: List<LiveBus>,
    val activeCount: Int,
    val garageCount: Int
)

/**
 * Çanakkale Garajı (40°08'42.03"N 26°25'28.30"E) ve Kepez Belediyesi Garajı'ndaki
 * (40°05'38.47"N 26°23'21.62"E) araçları `GRJ` etiketiyle haritada ve aramada tutar:
 * - Günün her saati (05:00–04:59): Yalnızca GERÇEK GPS'i kendi garaj sahasına girip 90 sn park eden
 *   veya garaj içinde tableti kapatan araçlar (aktif güzergâhtan geçen Ç14, 11K, 11K-E hariç)
 *   son garaj konumunda `GRJ` olur. Gündüz son durak molaları asla yanlışlıkla garaja düşmez.
 * - Gece 22:00–05:00 arası: Gün içinde çalışıp en az 50 dakikadır tamamen çevrimdışı olan araçlar
 *   mesaisini bitirdiği kesinleştiği için garajda `GRJ` olarak görünür.
 * - Araç tekrar herhangi bir hatta canlı sefere çıkınca `GRJ` anında kalkar; sabah 05:00'te yeni gün başlar.
 */
object GarageRepository {

    // Çanakkale Belediyesi & ÖHO Garajı: 40°08'42.03"N 26°25'28.30"E
    const val GARAGE_LAT = 40.1450083
    const val GARAGE_LNG = 26.4245278
    const val GARAGE_RADIUS_METERS = 135

    // Kepez Belediyesi Garajı: 40°05'38.47"N 26°23'21.62"E (yalnızca KPZ BLD araçları için)
    const val KEPEZ_GARAGE_LAT = 40.0940194
    const val KEPEZ_GARAGE_LNG = 26.3893389
    const val KEPEZ_GARAGE_RADIUS_METERS = 120

    private const val SERVICE_DAY_CUTOFF_HOURS = 5
    private const val GARAGE_DWELL_MS = 90_000L                     // 90 sn garaj içinde hareketsiz kalınca GRJ olur
    private const val GARAGE_STATIONARY_MOVE_METERS = 25
    private const val ACTIVE_ROUTE_ROAD_GUARD_METERS = 35
    private const val NIGHT_OFFLINE_START_MIN = 22 * 60             // 22:00 TRT
    private const val NIGHT_OFFLINE_END_MIN = 5 * 60                // 05:00 TRT
    private const val NIGHT_OFFLINE_TO_GARAGE_MS = 50 * 60 * 1000L  // Gece 22:00-05:00 arası ≥ 50 dk çevrimdışı -> garajda say
    private const val REMOTE_SYNC_COOLDOWN_MS = 3 * 60 * 1000L      // 3 dk
    private const val LOCAL_FILE_PREFIX = "garage_state_"

    private val trTimeZone = TimeZone.getTimeZone("Europe/Istanbul")

    private data class MutableRecord(
        var plate: String,
        val workedLines: LinkedHashSet<String> = LinkedHashSet(),
        var lastLine: String = "",
        var rawDosya: String = "",
        var lastSeenMs: Long = 0L,
        var lastSeenAt: String = "",
        var lastStopName: String = "",
        var hasExactGarageGps: Boolean = false,
        var garageLat: Double = GARAGE_LAT,
        var garageLng: Double = GARAGE_LNG,
        var enteredAt: String = "",
        var inGaragePhysically: Boolean = false,
        var pendingGarageSinceMs: Long = 0L,
        var pendingGarageLat: Double = 0.0,
        var pendingGarageLng: Double = 0.0,
        var ac: Boolean = false,
        var bike: Boolean = false
    )

    private val lock = Any()
    private val records = LinkedHashMap<String, MutableRecord>() // key: normalizeTr(plate)
    private var loadedServiceDate: String = ""
    private var lastRemoteSyncMs: Long = 0L
    private var lastDiskSaveMs: Long = 0L

    @Volatile
    private var detailByKey: Map<String, GarageBusDetail> = emptyMap()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun getDetail(bus: LiveBus): GarageBusDetail? = detailByKey[bus.stableKey]

    fun getDetailByKey(stableKey: String): GarageBusDetail? = detailByKey[stableKey]

    fun isKepezBelediyePlate(plate: String): Boolean {
        val info = FleetRepository.lookup(plate) ?: return false
        return info.badge.contains("KPZ", ignoreCase = true) ||
            info.operator.contains("Kepez", ignoreCase = true)
    }

    private fun garageTargetFor(plate: String): Triple<Double, Double, Int> =
        if (isKepezBelediyePlate(plate)) {
            Triple(KEPEZ_GARAGE_LAT, KEPEZ_GARAGE_LNG, KEPEZ_GARAGE_RADIUS_METERS)
        } else {
            Triple(GARAGE_LAT, GARAGE_LNG, GARAGE_RADIUS_METERS)
        }

    private fun garageLabelFor(plate: String): String =
        if (isKepezBelediyePlate(plate)) "Kepez Belediyesi Garajı" else "Çanakkale Garajı"

    /**
     * Bulut toplayıcısından (`history/garage.json`, yoksa günün `history/YYYY-MM-DD.json`)
     * gün içinde çalışmış araçları ve garaj girişlerini günün her saati indirip birleştirir.
     */
    suspend fun syncRemoteIfNeeded(
        context: Context,
        timetableDb: TimetableDatabase?,
        force: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val shouldSkip = synchronized(lock) {
            if (!force && (nowMs - lastRemoteSyncMs) < REMOTE_SYNC_COOLDOWN_MS) {
                true
            } else {
                lastRemoteSyncMs = nowMs
                false
            }
        }
        if (shouldSkip) return@withContext false

        val appCtx = context.applicationContext
        val baseUrl = appCtx.getString(R.string.history_remote_base_url).trim().trimEnd('/')
        if (!baseUrl.startsWith("https://")) return@withContext false

        val serviceDate = currentServiceDateKey(nowMs)
        var changed = false

        // 1) Öncelik: 7/24 toplayıcının ürettiği history/garage.json
        val garageBody = httpGetText("$baseUrl/garage.json?t=$nowMs")
        if (garageBody != null) {
            runCatching {
                val root = JSONObject(garageBody)
                if (root.optString("serviceDate").trim() == serviceDate) {
                    val arr = root.optJSONArray("vehicles")
                    if (arr != null && arr.length() > 0) {
                        synchronized(lock) {
                            ensureServiceDayLoadedLocked(appCtx, serviceDate)
                            for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                mergeRemoteVehicleLocked(o, nowMs)
                            }
                            saveLocalLocked(appCtx, serviceDate)
                        }
                        changed = true
                    }
                }
            }
        }

        // 2) Ek güvence: Günün history/YYYY-MM-DD.json dosyasındaki çalışmış araçlar & dosyalar
        val dayBody = httpGetText("$baseUrl/$serviceDate.json?t=$nowMs")
        if (dayBody != null) {
            runCatching {
                val root = JSONObject(dayBody)
                val arr = root.optJSONArray("trips")
                if (arr != null && arr.length() > 0) {
                    val entries = ArrayList<com.canakkale.next.model.TripHistoryEntry>(arr.length())
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val plate = TripHistoryRepository.cleanPlate(o.optString("plate"))
                        val line = o.optString("line").trim()
                        val st = o.optString("startTime").trim()
                        if (plate.isEmpty() || line.isEmpty()) continue
                        entries.add(
                            com.canakkale.next.model.TripHistoryEntry(
                                plate = plate,
                                line = line,
                                startTime = st,
                                dir = o.optString("dir").trim(),
                                fromStop = o.optString("from").trim(),
                                dosya = o.optString("dosya").trim()
                            )
                        )
                    }
                    val uniqueDosyas = TripHistoryRepository.resolveUniqueDosyasForDay(
                        dateKey = serviceDate,
                        allTrips = entries,
                        timetableDb = timetableDb
                    )
                    synchronized(lock) {
                        ensureServiceDayLoadedLocked(appCtx, serviceDate)
                        for (e in entries) {
                            val norm = normalizeTr(e.plate)
                            if (norm.isEmpty()) continue
                            val rec = records.getOrPut(norm) { MutableRecord(plate = e.plate) }
                            rec.plate = e.plate
                            rec.workedLines.add(e.line)
                            if (rec.lastLine.isBlank()) rec.lastLine = e.line
                            val solvedLabel = uniqueDosyas[e.plate to e.normalizedLine]
                            if (rec.rawDosya.isBlank()) {
                                rec.rawDosya = e.dosya.ifBlank { extractRawDosyaFromLabel(solvedLabel) }
                            }
                            val estEndMs = estimateTripFinishEpochMs(serviceDate, e.startTime, nowMs)
                            if (estEndMs > rec.lastSeenMs) {
                                rec.lastSeenMs = estEndMs
                                rec.lastSeenAt = formatClockTr(estEndMs)
                            } else if (rec.lastSeenAt.isBlank() && e.startTime.isNotBlank()) {
                                rec.lastSeenAt = e.startTime
                            }
                        }
                        saveLocalLocked(appCtx, serviceDate)
                    }
                    changed = true
                }
            }
        }

        changed
    }

    /**
     * Canlı harita verisini gözlemler, garaja giren veya akşam seferini bitirip çevrimdışı olan
     * araçları `GRJ` olarak harita listesine ekler ve garaj içindeki eski hat yuvarlaklarını kaldırır.
     */
    fun observeAndMerge(
        context: Context,
        snapshot: TransitSnapshot,
        dosyaEstimator: DosyaEstimator,
        nowMs: Long = System.currentTimeMillis()
    ): DisplayBusState {
        val appCtx = context.applicationContext
        val serviceDate = currentServiceDateKey(nowMs)
        val nowClock = formatClockTr(nowMs)
        val suppressedLivePlates = HashSet<String>()
        val activeOutsidePlates = HashSet<String>()
        val garageDetails = ArrayList<GarageBusDetail>()

        synchronized(lock) {
            ensureServiceDayLoadedLocked(appCtx, serviceDate)

            // 1) Canlı araçları güncelle
            var stateMutated = false
            for (bus in snapshot.allBuses) {
                if (bus.isGarage) continue
                val cleanPlate = TripHistoryRepository.cleanPlate(bus.plate)
                val normPlate = normalizeTr(cleanPlate)
                if (normPlate.isEmpty() || (bus.lat == 0.0 && bus.lng == 0.0)) continue

                val rec = records.getOrPut(normPlate) {
                    stateMutated = true
                    MutableRecord(plate = cleanPlate)
                }
                rec.plate = cleanPlate
                if (bus.line.isNotBlank()) {
                    if (rec.workedLines.add(bus.line)) stateMutated = true
                    if (rec.lastLine != bus.line) {
                        rec.lastLine = bus.line
                        stateMutated = true
                    }
                }
                val estDosya = dosyaEstimator.getEstimate(bus)?.dosya?.trim().orEmpty()
                if (estDosya.isNotEmpty() && rec.rawDosya != estDosya) {
                    rec.rawDosya = estDosya
                    stateMutated = true
                }
                if (bus.ac) rec.ac = true
                if (bus.bike) rec.bike = true

                rec.lastSeenMs = nowMs
                rec.lastSeenAt = nowClock

                val (targetGarageLat, targetGarageLng, targetRadius) = garageTargetFor(cleanPlate)
                val distToGarage = haversineMeters(bus.lat, bus.lng, targetGarageLat, targetGarageLng)
                val passingOnOwnRoute = bus.bearing > 0.5f && isOnOwnRouteRoad(snapshot, bus)
                if (distToGarage <= targetRadius && !passingOnOwnRoute) {
                    // Garaj sahasında: hemen GRJ yapma — geçip giden Ç14 vb. araçları elemek için
                    // aynı yerde 90 sn hareketsiz kalmasını (veya garaj içinde tableti kapatmasını) bekle!
                    if (rec.inGaragePhysically) {
                        rec.hasExactGarageGps = true
                        rec.garageLat = bus.lat
                        rec.garageLng = bus.lng
                        suppressedLivePlates.add(normPlate)
                    } else {
                        val anchorMoved = if (rec.pendingGarageSinceMs > 0L) {
                            haversineMeters(rec.pendingGarageLat, rec.pendingGarageLng, bus.lat, bus.lng)
                        } else {
                            Int.MAX_VALUE
                        }
                        if (rec.pendingGarageSinceMs == 0L || anchorMoved >= GARAGE_STATIONARY_MOVE_METERS) {
                            rec.pendingGarageSinceMs = nowMs
                            rec.pendingGarageLat = bus.lat
                            rec.pendingGarageLng = bus.lng
                        }
                        if ((nowMs - rec.pendingGarageSinceMs) >= GARAGE_DWELL_MS) {
                            rec.inGaragePhysically = true
                            rec.hasExactGarageGps = true
                            rec.garageLat = bus.lat
                            rec.garageLng = bus.lng
                            if (rec.enteredAt.isBlank()) rec.enteredAt = nowClock
                            suppressedLivePlates.add(normPlate)
                            stateMutated = true
                        } else {
                            // Henüz 90 sn dolmadı (geçiş olabilir) -> aktif hat yuvarlağını koru
                            activeOutsidePlates.add(normPlate)
                        }
                    }
                } else {
                    // Araç garaj dışında aktif seferde (tekrar sefere çıktıysa eski garaj kaydını sıfırla)
                    if (bus.stopName.isNotBlank()) rec.lastStopName = bus.stopName
                    rec.pendingGarageSinceMs = 0L
                    if (rec.inGaragePhysically || rec.hasExactGarageGps) {
                        rec.inGaragePhysically = false
                        rec.hasExactGarageGps = false
                        rec.enteredAt = ""
                        stateMutated = true
                    }
                    activeOutsidePlates.add(normPlate)
                }
            }

            // Garaj içinde tableti anında kapatan (son GPS'i garajda kalıp 90 sn çevrimdışı olan) araçları kesinleştir
            for ((normPlate, rec) in records) {
                if (normPlate in activeOutsidePlates || normPlate in suppressedLivePlates) continue
                if (!rec.inGaragePhysically &&
                    rec.pendingGarageSinceMs > 0L &&
                    rec.lastSeenMs > 0L &&
                    (nowMs - rec.lastSeenMs) >= GARAGE_DWELL_MS
                ) {
                    rec.inGaragePhysically = true
                    rec.hasExactGarageGps = true
                    rec.garageLat = rec.pendingGarageLat
                    rec.garageLng = rec.pendingGarageLng
                    if (rec.enteredAt.isBlank()) rec.enteredAt = rec.lastSeenAt.ifBlank { nowClock }
                    rec.pendingGarageSinceMs = 0L
                    stateMutated = true
                }
            }

            if (stateMutated || (nowMs - lastDiskSaveMs) > 60_000L) {
                saveLocalLocked(appCtx, serviceDate)
                lastDiskSaveMs = nowMs
            }

            // 2) Gündüz yalnızca gerçek GPS ile garajda park edenler; gece 22:00-05:00 arası ayrıca
            //    en az 50 dk çevrimdışı kalan (mesaisini bitirdiği kesinleşen) araçlar GRJ olarak listelenir
            val nowTrMin = currentTrMinutes(nowMs)
            val inNightOfflineWindow = nowTrMin >= NIGHT_OFFLINE_START_MIN || nowTrMin < NIGHT_OFFLINE_END_MIN
            val eligible = ArrayList<Pair<String, MutableRecord>>()
            for ((normPlate, rec) in records) {
                if (normPlate in activeOutsidePlates) continue
                val isPhysical = rec.inGaragePhysically || rec.hasExactGarageGps
                val isNightOffline = inNightOfflineWindow &&
                    rec.lastSeenMs > 0L &&
                    (nowMs - rec.lastSeenMs) >= NIGHT_OFFLINE_TO_GARAGE_MS
                if (isPhysical || isNightOffline) {
                    eligible.add(normPlate to rec)
                }
            }
            // Deterministik yerleşim için plakaya göre sırala
            eligible.sortBy { it.first }

            var canakkaleSlot = 0
            var kepezSlot = 0
            for ((_, rec) in eligible) {
                val isKepez = isKepezBelediyePlate(rec.plate)
                val (posLat, posLng) = if (rec.hasExactGarageGps) {
                    rec.garageLat to rec.garageLng
                } else if (isKepez) {
                    computeGarageSlotCoords(kepezSlot++, KEPEZ_GARAGE_LAT, KEPEZ_GARAGE_LNG)
                } else {
                    computeGarageSlotCoords(canakkaleSlot++, GARAGE_LAT, GARAGE_LNG)
                }
                val dosyaLabel = TripHistoryRepository.formatDosyaLabel(rec.rawDosya)
                val gName = garageLabelFor(rec.plate)
                garageDetails.add(
                    GarageBusDetail(
                        plate = rec.plate,
                        workedLines = rec.workedLines.toList(),
                        lastLine = rec.lastLine,
                        rawDosya = rec.rawDosya,
                        dosyaLabel = dosyaLabel,
                        garageName = gName,
                        lat = posLat,
                        lng = posLng,
                        isExactGarageGps = rec.hasExactGarageGps,
                        enteredAt = rec.enteredAt.ifBlank { rec.lastSeenAt },
                        lastStopName = rec.lastStopName,
                        ac = rec.ac,
                        bike = rec.bike
                    )
                )
            }
        }

        // Aktif otobüslerden garaj içine girip GRJ'ye dönenleri çıkar
        val filteredLive = snapshot.allBuses.filter { bus ->
            val norm = normalizeTr(bus.plate)
            norm.isEmpty() || norm !in suppressedLivePlates
        }

        val nextDetailMap = HashMap<String, GarageBusDetail>(garageDetails.size)
        val garageLiveBuses = ArrayList<LiveBus>(garageDetails.size)
        for (detail in garageDetails) {
            val norm = normalizeTr(detail.plate)
            val bus = LiveBus(
                plate = detail.plate,
                busId = "grj_$norm",
                line = GARAGE_LINE_CODE,
                dir = "grj",
                headSign = detail.searchSummary(),
                longName = detail.garageName,
                lat = detail.lat,
                lng = detail.lng,
                bearing = 0f,
                stopId = "",
                stopName = "Garaj",
                startStopName = "",
                endStopName = "Garaj",
                disabledPerson = false,
                ac = detail.ac,
                bike = detail.bike,
                capacity = "",
                time = ""
            )
            nextDetailMap[bus.stableKey] = detail
            garageLiveBuses.add(bus)
        }

        detailByKey = nextDetailMap

        val merged = ArrayList<LiveBus>(filteredLive.size + garageLiveBuses.size)
        merged.addAll(filteredLive)
        merged.addAll(garageLiveBuses)

        return DisplayBusState(
            allDisplayBuses = merged,
            activeCount = filteredLive.size,
            garageCount = garageLiveBuses.size
        )
    }

    /**
     * Garaj arka yolundan geçen aktif hatların (özellikle Ç14) kendi güzergâh çizgisi üzerindeyken
     * yanlışlıkla garajda sayılmasını engeller.
     */
    private fun isOnOwnRouteRoad(snapshot: TransitSnapshot, bus: LiveBus): Boolean {
        val lineData = snapshot.lines["${bus.line}_${bus.dir}"]
            ?: snapshot.lines.values.firstOrNull {
                normalizeTr(it.line) == normalizeTr(bus.line) && it.dir == bus.dir
            }
            ?: return false
        val pts = lineData.points
        if (pts.isEmpty()) return false
        for (i in pts.indices) {
            if (haversineMeters(bus.lat, bus.lng, pts[i].lat, pts[i].lng) <= ACTIVE_ROUTE_ROAD_GUARD_METERS) {
                return true
            }
        }
        return false
    }

    /**
     * Garaj GPS'i olmadan (son durakta tableti kapatıp garaja giden) araçları
     * kendi garaj sahası içinde üst üste binmeden dizer.
     */
    private fun computeGarageSlotCoords(
        slotIndex: Int,
        centerLat: Double,
        centerLng: Double
    ): Pair<Double, Double> {
        if (slotIndex == 0) return centerLat to centerLng
        val goldenAngle = 2.399963229728653
        val angle = slotIndex * goldenAngle
        val radiusMeters = (7.5 + sqrt(slotIndex.toDouble()) * 6.8).coerceAtMost(56.0)
        val dx = radiusMeters * cos(angle)
        val dy = radiusMeters * sin(angle)
        val dLat = dy / 111320.0
        val dLng = dx / (111320.0 * cos(Math.toRadians(centerLat)))
        return (centerLat + dLat) to (centerLng + dLng)
    }

    private fun mergeRemoteVehicleLocked(o: JSONObject, nowMs: Long) {
        val plate = TripHistoryRepository.cleanPlate(o.optString("plate"))
        val norm = normalizeTr(plate)
        if (norm.isEmpty()) return

        val rec = records.getOrPut(norm) { MutableRecord(plate = plate) }
        rec.plate = plate

        val linesArr = o.optJSONArray("lines")
        if (linesArr != null) {
            for (j in 0 until linesArr.length()) {
                val l = linesArr.optString(j).trim()
                if (l.isNotEmpty()) rec.workedLines.add(l)
            }
        }
        val lastLine = o.optString("lastLine").trim()
        if (lastLine.isNotEmpty()) {
            rec.workedLines.add(lastLine)
            if (rec.lastLine.isBlank()) rec.lastLine = lastLine
        }
        val dosya = o.optString("dosya").trim()
        if (dosya.isNotEmpty() && rec.rawDosya.isBlank()) {
            rec.rawDosya = dosya
        }
        val lastStop = o.optString("lastStop").trim()
        if (lastStop.isNotEmpty() && rec.lastStopName.isBlank()) {
            rec.lastStopName = lastStop
        }
        val remoteLastSeenMs = o.optLong("lastSeenTs", 0L) * 1000L
        if (remoteLastSeenMs > rec.lastSeenMs) {
            rec.lastSeenMs = remoteLastSeenMs
            val at = o.optString("lastSeenAt").trim()
            if (at.isNotEmpty()) rec.lastSeenAt = at
        } else if (rec.lastSeenAt.isBlank()) {
            val at = o.optString("lastSeenAt").trim()
            if (at.isNotEmpty()) rec.lastSeenAt = at
        }
        if (o.optBoolean("inGarageGps", false) && !rec.hasExactGarageGps) {
            val glat = o.optDouble("garageLat", 0.0)
            val glng = o.optDouble("garageLng", 0.0)
            if (glat != 0.0 && glng != 0.0) {
                rec.hasExactGarageGps = true
                rec.inGaragePhysically = true
                rec.garageLat = glat
                rec.garageLng = glng
                val gAt = o.optString("garageAt").trim()
                if (gAt.isNotEmpty()) rec.enteredAt = gAt
            }
        }
        if (o.optBoolean("ac", false)) rec.ac = true
        if (o.optBoolean("bike", false)) rec.bike = true
        if (rec.lastSeenMs > nowMs) rec.lastSeenMs = nowMs
    }

    private fun ensureServiceDayLoadedLocked(context: Context, serviceDate: String) {
        if (loadedServiceDate == serviceDate) return
        loadedServiceDate = serviceDate
        records.clear()

        val file = File(context.filesDir, "$LOCAL_FILE_PREFIX$serviceDate.json")
        if (file.exists()) {
            runCatching {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("vehicles") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val plate = TripHistoryRepository.cleanPlate(o.optString("plate"))
                    val norm = normalizeTr(plate)
                    if (norm.isEmpty()) continue
                    val rec = MutableRecord(
                        plate = plate,
                        lastLine = o.optString("lastLine").trim(),
                        rawDosya = o.optString("dosya").trim(),
                        lastSeenMs = o.optLong("lastSeenMs", 0L),
                        lastSeenAt = o.optString("lastSeenAt").trim(),
                        lastStopName = o.optString("lastStop").trim(),
                        hasExactGarageGps = o.optBoolean("hasExactGarageGps", false),
                        garageLat = o.optDouble("garageLat", GARAGE_LAT),
                        garageLng = o.optDouble("garageLng", GARAGE_LNG),
                        enteredAt = o.optString("enteredAt").trim(),
                        inGaragePhysically = o.optBoolean("inGaragePhysically", false),
                        ac = o.optBoolean("ac", false),
                        bike = o.optBoolean("bike", false)
                    )
                    val linesArr = o.optJSONArray("lines")
                    if (linesArr != null) {
                        for (j in 0 until linesArr.length()) {
                            val l = linesArr.optString(j).trim()
                            if (l.isNotEmpty()) rec.workedLines.add(l)
                        }
                    }
                    records[norm] = rec
                }
            }
        }

        // Eski günlere ait yerel garaj önbellek dosyalarını temizle
        runCatching {
            val keepName = "$LOCAL_FILE_PREFIX$serviceDate.json"
            context.filesDir.listFiles { f ->
                f.name.startsWith(LOCAL_FILE_PREFIX) && f.name != keepName
            }?.forEach { it.delete() }
        }
    }

    private fun saveLocalLocked(context: Context, serviceDate: String) {
        val file = File(context.filesDir, "$LOCAL_FILE_PREFIX$serviceDate.json")
        runCatching {
            val arr = JSONArray()
            for (rec in records.values) {
                val linesArr = JSONArray()
                for (l in rec.workedLines) linesArr.put(l)
                val obj = JSONObject()
                    .put("plate", rec.plate)
                    .put("lines", linesArr)
                    .put("lastLine", rec.lastLine)
                    .put("dosya", rec.rawDosya)
                    .put("lastSeenMs", rec.lastSeenMs)
                    .put("lastSeenAt", rec.lastSeenAt)
                    .put("lastStop", rec.lastStopName)
                    .put("hasExactGarageGps", rec.hasExactGarageGps)
                    .put("garageLat", rec.garageLat)
                    .put("garageLng", rec.garageLng)
                    .put("enteredAt", rec.enteredAt)
                    .put("inGaragePhysically", rec.inGaragePhysically)
                    .put("ac", rec.ac)
                    .put("bike", rec.bike)
                arr.put(obj)
            }
            val root = JSONObject()
                .put("serviceDate", serviceDate)
                .put("vehicles", arr)
            val tmp = File(context.filesDir, "$LOCAL_FILE_PREFIX$serviceDate.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun extractRawDosyaFromLabel(label: String?): String {
        val s = label?.trim().orEmpty()
        if (s.isEmpty()) return ""
        val cleaned = s.removeSuffix(" nolu dosya").removeSuffix(" dosya").trim()
        return cleaned.replace("11K-E ", "11KE-").replace(" ", "-")
    }

    private fun currentServiceDateKey(nowMs: Long): String {
        val cal = Calendar.getInstance(trTimeZone).apply {
            timeInMillis = nowMs
            add(Calendar.HOUR_OF_DAY, -SERVICE_DAY_CUTOFF_HOURS)
        }
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }.format(cal.time)
    }

    private fun currentTrMinutes(nowMs: Long): Int {
        val cal = Calendar.getInstance(trTimeZone).apply { timeInMillis = nowMs }
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    }

    private fun estimateTripFinishEpochMs(serviceDate: String, startClock: String, capNowMs: Long): Long {
        val parts = startClock.trim().split(":")
        if (parts.size != 2) return 0L
        val hh = parts[0].toIntOrNull() ?: return 0L
        val mm = parts[1].toIntOrNull() ?: return 0L
        if (hh !in 0..23 || mm !in 0..59) return 0L
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val baseDate = runCatching { sdf.parse(serviceDate) }.getOrNull() ?: return 0L
        val cal = Calendar.getInstance(trTimeZone).apply {
            time = baseDate
            if (hh < SERVICE_DAY_CUTOFF_HOURS) add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, hh)
            set(Calendar.MINUTE, mm)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 45)
        }
        return cal.timeInMillis.coerceAtMost(capNowMs)
    }

    private fun formatClockTr(nowMs: Long): String =
        SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = trTimeZone }.format(Date(nowMs))

    private fun httpGetText(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CanakkaleNext/1.2 (Android)")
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
}
