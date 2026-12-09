package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.R
import com.canakkale.next.model.GARAGE_LINE_CODE
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TR_LOCALE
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
import kotlin.math.hypot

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
    val bike: Boolean,
    val lastWorkedDate: String = "",
    val workedToday: Boolean = true,
    val restingDays: Int = 0
) {
    fun searchSummary(): String {
        val lineTxt = workedLines.joinToString(", ").ifBlank { lastLine }
        if (!workedToday) {
            val dayHint = when {
                restingDays == 1 -> "Dün"
                restingDays > 1 -> "$restingDays gündür"
                else -> ""
            }
            return buildList {
                if (lineTxt.isNotBlank()) add("Son: $lineTxt")
                if (dayHint.isNotBlank()) add(dayHint)
            }.joinToString(" • ")
        }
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
 * - Günün her saati (05:00–04:59): Gerçek GPS'i kendi garaj sahasına girip park eden
 *   (merkezde 35 sn, çeperde 90 sn) veya garaj içinde tableti kapatan araçlar `GRJ` olur.
 * - Gündüz/akşam 05:00–22:00 arası: Gün içinde çalışıp en az 1 saat 30 dakikadır (90 dk)
 *   tamamen çevrimdışı olan araçlar garaja çekilmiş kabul edilerek `GRJ` olur.
 * - Gece 22:00–05:00 arası: Gün içinde çalışıp en az 50 dakikadır tamamen çevrimdışı olan
 *   araçlar mesaisini bitirdiği için `GRJ` olarak görünür.
 * - Çanakkale Garajı'ndaki araçlarda garaj içi son konumdan bağımsız olarak ÖHO araçları
 *   garajın SOL (İskele / Batı) tarafına, Çanakkale Belediyesi araçları SAĞ (Doğu) tarafına dizilir.
 * - Araç tekrar herhangi bir hatta canlı sefere çıkınca `GRJ` anında kalkar; sabah 05:00'te yeni gün başlar.
 */
object GarageRepository {

    // Çanakkale Belediyesi & ÖHO Garajı: 40°08'42.03"N 26°25'28.30"E
    const val GARAGE_LAT = 40.1450083
    const val GARAGE_LNG = 26.4245278
    const val GARAGE_RADIUS_METERS = 135

    // Kepez Belediyesi Garajı: 40°05'38.47"N 26°23'21.62"E (yalnızca KPZ BLD araçları için)
    // 80 m yarıçapı garaj sahasını kapsar, 95.7 m mesafedeki KEPEZ TOKİ son durağını dışarıda bırakır.
    const val KEPEZ_GARAGE_LAT = 40.0940194
    const val KEPEZ_GARAGE_LNG = 26.3893389
    const val KEPEZ_GARAGE_RADIUS_METERS = 80

    private const val SERVICE_DAY_CUTOFF_HOURS = 5
    private const val GARAGE_CORE_RADIUS_METERS = 55                // Garaj merkez sahası (35 sn hareketsiz -> GRJ)
    private const val GARAGE_CORE_DWELL_MS = 35_000L
    private const val GARAGE_DWELL_MS = 90_000L                     // Dış garaj çeperi (90 sn hareketsiz -> GRJ)
    private const val GARAGE_STATIONARY_MOVE_METERS = 25
    private const val ACTIVE_ROUTE_ROAD_GUARD_METERS = 35
    private const val NIGHT_OFFLINE_START_MIN = 22 * 60             // 22:00 TRT
    private const val NIGHT_OFFLINE_END_MIN = 5 * 60                // 05:00 TRT
    private const val DAY_OFFLINE_TO_GARAGE_MS = 90 * 60 * 1000L    // 05:00-22:00 arası ≥ 1 sa 30 dk çevrimdışı -> GRJ
    private const val NIGHT_OFFLINE_TO_GARAGE_MS = 50 * 60 * 1000L  // 22:00-05:00 arası ≥ 50 dk çevrimdışı -> GRJ
    private const val REMOTE_SYNC_COOLDOWN_MS = 3 * 60 * 1000L      // 3 dk
    private const val LOCAL_FILE_PREFIX = "garage_state_"
    private const val PERSISTENT_LOCAL_FILE = "garage_state_v2.json"

    private val trTimeZone = TimeZone.getTimeZone("Europe/Istanbul")

    private data class MutableRecord(
        var plate: String,
        val workedLines: LinkedHashSet<String> = LinkedHashSet(),
        var lastLine: String = "",
        var lastWorkedDate: String = "",
        var rawDosya: String = "",
        var dosyaConfirmed: Boolean = false,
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
    private var persistentLoaded: Boolean = false
    private var lastRemoteSyncMs: Long = 0L
    private var lastDiskSaveMs: Long = 0L

    @Volatile
    private var detailByKey: Map<String, GarageBusDetail> = emptyMap()

    @Volatile
    private var physicallyInGaragePlates: Set<String> = emptySet()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun getDetail(bus: LiveBus): GarageBusDetail? = detailByKey[bus.stableKey]

    fun getDetailByKey(stableKey: String): GarageBusDetail? = detailByKey[stableKey]

    fun isPhysicallyInGarage(plate: String): Boolean {
        val norm = normalizeTr(plate)
        return norm.isNotEmpty() && norm in physicallyInGaragePlates
    }

    /**
     * İlk harita taramasından hemen önce kalıcı garaj önbelleğini yükleyerek
     * `isPhysicallyInGarage` kümesinin soğuk açılışta 1 kare geriden gelmesini önler.
     */
    fun ensurePreloaded(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        val serviceDate = currentServiceDateKey(nowMs)
        synchronized(lock) {
            ensureLoadedLocked(appCtx, serviceDate, nowMs)
        }
    }

    fun isInsideGarageZone(plate: String, bus: LiveBus, snapshot: TransitSnapshot): Boolean {
        val (targetLat, targetLng, targetRadius) = garageTargetFor(plate)
        val dist = haversineMeters(bus.lat, bus.lng, targetLat, targetLng)
        if (dist > targetRadius) return false
        val blockedOnOuterRoad = dist > GARAGE_CORE_RADIUS_METERS && isOnOwnRouteRoad(snapshot, bus)
        return !blockedOnOuterRoad
    }

    fun isKepezBelediyePlate(plate: String): Boolean {
        val info = FleetRepository.lookup(plate) ?: return false
        return info.badge.contains("KPZ", ignoreCase = true) ||
            info.operator.contains("Kepez", ignoreCase = true)
    }

    fun isBelediyePlate(plate: String): Boolean {
        val info = FleetRepository.lookup(plate) ?: return false
        return info.badge.contains("BLD", ignoreCase = true) ||
            info.operator.contains("Belediye", ignoreCase = true)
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
     * gün içinde çalışmış araçları, garaj girişlerini ve kesinleşmiş günlük dosya kilitlerini indirip birleştirir.
     */
    suspend fun syncRemoteIfNeeded(
        context: Context,
        timetableDb: TimetableDatabase?,
        dosyaEstimator: DosyaEstimator? = null,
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
        val garageFallbackLocks = LinkedHashMap<Pair<String, String>, Pair<String, Int>>()
        val daySolvedLocks = LinkedHashMap<Pair<String, String>, Pair<String, Int>>()

        // 1) Öncelik: 7/24 toplayıcının ürettiği çok günlü kalıcı history/garage.json
        //    (05:00-05:25 arası henüz önceki günün serviceDate'i olsa bile kabul et!)
        val garageBody = httpGetText("$baseUrl/garage.json?t=$nowMs")
        if (garageBody != null) {
            runCatching {
                val root = JSONObject(garageBody)
                val remoteServiceDate = root.optString("serviceDate").trim()
                val arr = root.optJSONArray("vehicles")
                if (arr != null && arr.length() > 0) {
                    synchronized(lock) {
                        ensureLoadedLocked(appCtx, serviceDate, nowMs)
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            mergeRemoteVehicleLocked(o, remoteServiceDate, serviceDate, nowMs)
                            val p = TripHistoryRepository.cleanPlate(o.optString("plate"))
                            val ll = o.optString("lastLine").trim()
                            val ds = o.optString("dosya").trim()
                            val lwd = o.optString("lastWorkedDate").trim().ifBlank { remoteServiceDate }
                            val linesArr = o.optJSONArray("lines")
                            // Yalnızca BUGÜN tek hatta çalışmışsa yedek kilit olarak tut; dün/önceki günlerin
                            // dosyası asla bugünün canlı dosya kilidine taşınmaz!
                            val singleLine = linesArr == null || linesArr.length() <= 1
                            if (lwd == serviceDate && p.isNotEmpty() && ll.isNotEmpty() && ds.isNotEmpty() && singleLine) {
                                garageFallbackLocks[p to ll] = ds to 2
                            }
                        }
                        refreshPhysicallyInGarageLocked()
                        saveLocalLocked(appCtx, serviceDate)
                    }
                    changed = true
                }
            }
        }

        // 2) Birincil dosya kilidi kaynağı: Günün history/YYYY-MM-DD.json dosyasındaki çalışmış araçlar & dosyalar
        var dayParsed = false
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
                    val tripCountByPlateLine = HashMap<Pair<String, String>, Int>()
                    for (e in entries) {
                        val k = e.plate to e.normalizedLine
                        tripCountByPlateLine[k] = (tripCountByPlateLine[k] ?: 0) + 1
                    }
                    synchronized(lock) {
                        ensureLoadedLocked(appCtx, serviceDate, nowMs)
                        for (e in entries) {
                            val norm = normalizeTr(e.plate)
                            if (norm.isEmpty()) continue
                            val rec = records.getOrPut(norm) {
                                MutableRecord(plate = e.plate, lastWorkedDate = serviceDate)
                            }
                            rec.plate = e.plate
                            val advancedDayFromTrips = rec.lastWorkedDate != serviceDate
                            if (advancedDayFromTrips) {
                                rec.lastWorkedDate = serviceDate
                                rec.workedLines.clear()
                                rec.rawDosya = ""
                                rec.dosyaConfirmed = false
                                rec.inGaragePhysically = false
                                rec.hasExactGarageGps = false
                                rec.enteredAt = ""
                                rec.pendingGarageSinceMs = 0L
                            }
                            rec.workedLines.add(e.line)
                            if (rec.lastLine.isBlank() || advancedDayFromTrips) rec.lastLine = e.line
                            val solvedLabel = uniqueDosyas[e.plate to e.normalizedLine]
                            // Tarife yüklüyse yalnızca yeni çözücü sonucunu kullan (bayat/hatalı JSON dosyasını kilitleme!)
                            val solvedRaw = if (timetableDb != null) {
                                extractRawDosyaFromLabel(solvedLabel)
                            } else {
                                extractRawDosyaFromLabel(solvedLabel).ifBlank { e.dosya }
                            }
                            val lineTripCount = tripCountByPlateLine[e.plate to e.normalizedLine] ?: 0
                            // Sık hatlarda en az 3 sefer, diğer hatlarda en az 2 sefer (veya özel sefer) ile kilitle
                            val isSpecial = normalizeTr(solvedRaw).let {
                                it == "ILAVE" || it == "KPZBLD" || it == "BLD"
                            }
                            val isDenseLine = e.normalizedLine in setOf("C3", "C3EKS", "C4", "C8", "11K", "11KE", "11G")
                            val minTripsForLock = if (isDenseLine) 3 else 2
                            if (solvedRaw.isNotEmpty() && (lineTripCount >= minTripsForLock || isSpecial)) {
                                daySolvedLocks[e.plate to e.line] = solvedRaw to maxOf(lineTripCount, if (isSpecial) 4 else lineTripCount)
                            }
                            val matchesLastLine = rec.lastLine.isBlank() ||
                                normalizeTr(rec.lastLine) == e.normalizedLine
                            val shouldRefreshDosya = solvedRaw.isNotEmpty() &&
                                matchesLastLine &&
                                (rec.rawDosya.isBlank() || !rec.dosyaConfirmed || (solvedLabel != null && (lineTripCount >= minTripsForLock || isSpecial)))
                            if (shouldRefreshDosya) {
                                rec.rawDosya = solvedRaw
                                rec.dosyaConfirmed = true
                            }
                            // Bugünün gerçek GPS lastSeenMs verisi varsa tahminî +45 dk ile ASLA ezme;
                            // yalnızca kayıt boşsa veya yeni güne geçtiyse tahminî saat ata.
                            if (rec.lastSeenMs == 0L || advancedDayFromTrips) {
                                val estEndMs = estimateTripFinishEpochMs(serviceDate, e.startTime, nowMs)
                                if (estEndMs > rec.lastSeenMs) {
                                    rec.lastSeenMs = estEndMs
                                    rec.lastSeenAt = formatClockTr(estEndMs)
                                }
                            } else if (rec.lastSeenAt.isBlank() && e.startTime.isNotBlank()) {
                                rec.lastSeenAt = e.startTime
                            }
                        }
                        refreshPhysicallyInGarageLocked()
                        saveLocalLocked(appCtx, serviceDate)
                    }
                    dayParsed = true
                    changed = true
                }
            }
        }

        val finalLocks = if (dayParsed) daySolvedLocks else garageFallbackLocks
        if (dosyaEstimator != null && finalLocks.isNotEmpty()) {
            if (dosyaEstimator.seedRemoteDailyLocksWithConfidence(finalLocks)) {
                changed = true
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
            ensureLoadedLocked(appCtx, serviceDate, nowMs)

            // 1) Canlı araçları güncelle
            var stateMutated = false
            for (bus in snapshot.allBuses) {
                if (bus.isGarage) continue
                val cleanPlate = TripHistoryRepository.cleanPlate(bus.plate)
                val normPlate = normalizeTr(cleanPlate)
                if (normPlate.isEmpty() || (bus.lat == 0.0 && bus.lng == 0.0)) continue

                val rec = records.getOrPut(normPlate) {
                    stateMutated = true
                    MutableRecord(plate = cleanPlate, lastWorkedDate = serviceDate)
                }
                rec.plate = cleanPlate
                val (targetGarageLat, targetGarageLng, targetRadius) = garageTargetFor(cleanPlate)
                val distToGarage = haversineMeters(bus.lat, bus.lng, targetGarageLat, targetGarageLng)
                // Kentkart park hâlindeki araçlarda bearing'i sıfırlamayıp son yönü (örn. 196.8°) tutabildiği için
                // hareket kontrolü bearing yerine gerçek GPS yer değiştirmesine (anchorMoved < 25m) dayanır.
                // Yol korumasını yalnızca dış çeperde (> 55m) uygula; merkez garaj sahasında (<= 55m) park eden
                // ÇT2/ÇT1 araçları (örn. 23.9m içerideki 17 FD 065) yan yoldan etkilenmeden GRJ olur.
                val blockedOnOuterRoad = distToGarage > GARAGE_CORE_RADIUS_METERS &&
                    isOnOwnRouteRoad(snapshot, bus)
                val inGarageZone = distToGarage <= targetRadius && !blockedOnOuterRoad
                val requiredDwellMs = if (distToGarage <= GARAGE_CORE_RADIUS_METERS) {
                    GARAGE_CORE_DWELL_MS
                } else {
                    GARAGE_DWELL_MS
                }
                if (bus.ac) rec.ac = true
                if (bus.bike) rec.bike = true

                if (inGarageZone) {
                    // Önceki günden beri garajda yatıp içeride bakım/test için kontak açan aracın
                    // lastWorkedDate, son hat ve dosya bilgisini bozma; anında GRJ tut!
                    val restingFromPrevDay = rec.lastWorkedDate.isNotEmpty() && rec.lastWorkedDate < serviceDate
                    if (rec.inGaragePhysically || restingFromPrevDay) {
                        rec.inGaragePhysically = true
                        rec.hasExactGarageGps = true
                        rec.garageLat = bus.lat
                        rec.garageLng = bus.lng
                        if (rec.enteredAt.isBlank()) {
                            rec.enteredAt = if (restingFromPrevDay) rec.lastSeenAt else nowClock
                        }
                        if (!restingFromPrevDay) {
                            rec.lastSeenMs = nowMs
                            rec.lastSeenAt = nowClock
                        }
                        suppressedLivePlates.add(normPlate)
                    } else {
                        rec.lastSeenMs = nowMs
                        rec.lastSeenAt = nowClock
                        if (rec.lastLine.isBlank() && bus.line.isNotBlank()) {
                            rec.lastLine = bus.line
                            rec.workedLines.add(bus.line)
                        }
                        val est = dosyaEstimator.getEstimate(bus)
                        val estDosya = est?.dosya?.trim().orEmpty()
                        if (est != null && estDosya.isNotEmpty() && rec.rawDosya.isBlank() && est.isConfirmed) {
                            rec.rawDosya = estDosya
                            rec.dosyaConfirmed = true
                            stateMutated = true
                        }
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
                        if ((nowMs - rec.pendingGarageSinceMs) >= requiredDwellMs) {
                            rec.inGaragePhysically = true
                            rec.hasExactGarageGps = true
                            rec.garageLat = bus.lat
                            rec.garageLng = bus.lng
                            if (rec.enteredAt.isBlank()) {
                            rec.enteredAt = if (restingFromPrevDay) rec.lastSeenAt else nowClock
                        }
                            suppressedLivePlates.add(normPlate)
                            stateMutated = true
                        } else {
                            // Henüz hareketsiz bekleme süresi dolmadı (geçiş olabilir) -> aktif hat yuvarlağını koru
                            activeOutsidePlates.add(normPlate)
                        }
                    }
                } else {
                    // Araç garaj dışında aktif seferde! Yeni bir günde ilk kez çıkıyorsa önceki günün
                    // hat/dosyasını temizle ve GRJ etiketini anında kaldır.
                    val newWorkingDay = rec.lastWorkedDate != serviceDate
                    if (newWorkingDay) {
                        rec.lastWorkedDate = serviceDate
                        rec.workedLines.clear()
                        rec.rawDosya = ""
                        rec.dosyaConfirmed = false
                        stateMutated = true
                    }
                    val lineChanged = !newWorkingDay && bus.line.isNotBlank() &&
                        rec.lastLine.isNotBlank() &&
                        normalizeTr(rec.lastLine) != normalizeTr(bus.line)
                    if (bus.line.isNotBlank()) {
                        if (rec.workedLines.add(bus.line)) stateMutated = true
                        if (rec.lastLine != bus.line) {
                            rec.lastLine = bus.line
                            if (lineChanged) {
                                rec.dosyaConfirmed = false
                                rec.rawDosya = ""
                            }
                            stateMutated = true
                        }
                    }
                    val est = dosyaEstimator.getEstimate(bus)
                    val estDosya = est?.dosya?.trim().orEmpty()
                    if (est != null && estDosya.isNotEmpty()) {
                        val canUpdateDosya = est.isConfirmed || !rec.dosyaConfirmed
                        if (canUpdateDosya && (rec.rawDosya != estDosya || (est.isConfirmed && !rec.dosyaConfirmed))) {
                            rec.rawDosya = estDosya
                            if (est.isConfirmed) rec.dosyaConfirmed = true
                            stateMutated = true
                        }
                    }
                    rec.lastSeenMs = nowMs
                    rec.lastSeenAt = nowClock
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

            physicallyInGaragePlates = records.entries
                .filter { it.value.inGaragePhysically && it.key !in activeOutsidePlates }
                .map { it.key }
                .toHashSet()

            if (stateMutated || (nowMs - lastDiskSaveMs) > 60_000L) {
                saveLocalLocked(appCtx, serviceDate)
                lastDiskSaveMs = nowMs
            }

            // 2) Gerçek GPS ile garajda park edenler + önceki günden/günlerden beri sefere çıkmayıp yatanlar
            //    + bugün çalışıp gündüz ≥ 90 dk / gece ≥ 50 dk çevrimdışı olan araçlar GRJ olarak listelenir
            val nowTrMin = currentTrMinutes(nowMs)
            val inNightOfflineWindow = nowTrMin >= NIGHT_OFFLINE_START_MIN || nowTrMin < NIGHT_OFFLINE_END_MIN
            val offlineLimitMs = if (inNightOfflineWindow) NIGHT_OFFLINE_TO_GARAGE_MS else DAY_OFFLINE_TO_GARAGE_MS
            val eligible = ArrayList<Pair<String, MutableRecord>>()
            for ((normPlate, rec) in records) {
                if (normPlate in activeOutsidePlates) continue
                val isPhysical = rec.inGaragePhysically || rec.hasExactGarageGps
                val isFromPrevDay = rec.lastWorkedDate.isNotEmpty() && rec.lastWorkedDate < serviceDate
                val reqOffline = if (isFromPrevDay) NIGHT_OFFLINE_TO_GARAGE_MS else offlineLimitMs
                val isOfflineLongEnough = if (rec.lastSeenMs > 0L) {
                    (nowMs - rec.lastSeenMs) >= reqOffline
                } else {
                    isFromPrevDay
                }
                if (isPhysical || isOfflineLongEnough) {
                    eligible.add(normPlate to rec)
                }
            }
            // Deterministik yerleşim için plakaya göre sırala
            eligible.sortBy { it.first }

            var canakkaleOhoSlot = 0
            var canakkaleBldSlot = 0
            var kepezSlot = 0
            for ((_, rec) in eligible) {
                val isKepez = isKepezBelediyePlate(rec.plate)
                val (posLat, posLng) = when {
                    isKepez -> {
                        // Kepez Belediyesi araçları: gerçek uydu görüntüsündeki yan yana park sıralarına göre diz
                        computeKepezGarageSlotCoords(kepezSlot++)
                    }
                    isBelediyePlate(rec.plate) -> {
                        // Çanakkale Belediyesi araçları: son garaj içi konumdan bağımsız SAĞ (Doğu) bölüm
                        computeCanakkaleSideSlotCoords(canakkaleBldSlot++, isRightBelediyeSide = true)
                    }
                    else -> {
                        // ÖHO araçları: son garaj içi konumdan bağımsız SOL (İskele / Batı) bölüm
                        computeCanakkaleSideSlotCoords(canakkaleOhoSlot++, isRightBelediyeSide = false)
                    }
                }
                val dosyaLabel = TripHistoryRepository.formatDosyaLabel(rec.rawDosya)
                val gName = garageLabelFor(rec.plate)
                val lwd = rec.lastWorkedDate.ifBlank { serviceDate }
                val workedToday = lwd == serviceDate
                val restingDays = if (workedToday) 0 else daysBetweenServiceDates(lwd, serviceDate).coerceAtLeast(1)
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
                        bike = rec.bike,
                        lastWorkedDate = lwd,
                        workedToday = workedToday,
                        restingDays = restingDays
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

    // Çanakkale Garajı uydu/OSM sınırlarına birebir oturmuş ÖHO (kırmızı çizgi solu, İskele yönü)
    // ve Belediye (kırmızı çizgi sağı) poligonları — (dx Doğu+, dy Kuzey+) metre cinsinden GARAGE_LAT/LNG referanslı.
    // Yollardan (Emek Cad., Ahi Evren Cad.) ve güneydeki garaj dışı gri kamyonet sahasından kesin ayrılmıştır.
    private val OHO_GARAGE_POLYGON: List<Pair<Double, Double>> = listOf(
        -66.0 to 77.0,
        -37.0 to 54.0,
        -41.0 to 44.0,
        -35.0 to 31.0,
        -31.0 to 18.0,
        -34.0 to 6.0,
        -41.0 to -1.0,
        -61.0 to 13.0,
        -88.0 to 36.0
    )

    private val BLD_GARAGE_POLYGON: List<Pair<Double, Double>> = listOf(
        -28.0 to 50.0,
        5.0 to 19.0,
        2.0 to 4.0,
        -8.0 to -12.0,
        -24.0 to -36.0,
        -47.0 to -37.0,
        -34.0 to -10.0,
        -27.0 to 5.0,
        -24.0 to 18.0,
        -28.0 to 32.0,
        -34.0 to 43.0
    )

    private val canakkaleOhoSlots: List<Pair<Double, Double>> by lazy {
        buildOrganicPolygonSlots(OHO_GARAGE_POLYGON, maxCount = 120, edgeMarginMeters = 3.5, gridStepMeters = 2.0)
    }

    private val canakkaleBldSlots: List<Pair<Double, Double>> by lazy {
        buildOrganicPolygonSlots(BLD_GARAGE_POLYGON, maxCount = 90, edgeMarginMeters = 3.5, gridStepMeters = 2.0)
    }

    /**
     * Çanakkale Garajı'ndaki araçları gerçek garaj şeklinin içine (yapay dikdörtgen oluşturmadan,
     * yollara ve garaj dışı gri alana asla taşmadan) doğal dolumla (en uzak nokta örneklemesi) yerleştirir:
     * - ÖHO araçları (`isRightBelediyeSide = false`): kırmızı ayırıcının SOLU (İskele / kuzeybatı bölümü)
     * - Belediye araçları (`isRightBelediyeSide = true`): kırmızı ayırıcının SAĞI (güneydoğu bölümü)
     */
    private fun computeCanakkaleSideSlotCoords(
        slotIndex: Int,
        isRightBelediyeSide: Boolean
    ): Pair<Double, Double> {
        val slots = if (isRightBelediyeSide) canakkaleBldSlots else canakkaleOhoSlots
        if (slots.isEmpty()) return GARAGE_LAT to GARAGE_LNG
        return slots[slotIndex % slots.size]
    }

    private fun buildOrganicPolygonSlots(
        polygon: List<Pair<Double, Double>>,
        maxCount: Int,
        edgeMarginMeters: Double,
        gridStepMeters: Double
    ): List<Pair<Double, Double>> {
        var minX = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        for ((x, y) in polygon) {
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }

        val candidates = ArrayList<Pair<Double, Double>>(512)
        var idx = 0
        var y = minY + edgeMarginMeters
        while (y <= maxY - edgeMarginMeters) {
            var x = minX + edgeMarginMeters
            while (x <= maxX - edgeMarginMeters) {
                // Katı yatay/dikey çizgi hissini kıran küçük deterministik kaydırma (±0.7m)
                val jx = (((idx * 73) % 100) / 100.0 - 0.5) * 1.4
                val jy = (((idx * 137) % 100) / 100.0 - 0.5) * 1.4
                val px = x + jx
                val py = y + jy
                if (isPointInPolygon(px, py, polygon) &&
                    distanceToPolygonEdges(px, py, polygon) >= edgeMarginMeters
                ) {
                    candidates.add(px to py)
                }
                idx++
                x += gridStepMeters
            }
            y += gridStepMeters
        }

        if (candidates.isEmpty()) return emptyList()

        // İlk nokta: sınır duvarlarından en derin iç nokta; sonraki her nokta mevcutlara en uzak iç nokta
        var firstIdx = 0
        var bestClearance = -1.0
        for (i in candidates.indices) {
            val c = distanceToPolygonEdges(candidates[i].first, candidates[i].second, polygon)
            if (c > bestClearance) {
                bestClearance = c
                firstIdx = i
            }
        }

        val chosen = ArrayList<Pair<Double, Double>>(maxCount.coerceAtMost(candidates.size))
        val first = candidates[firstIdx]
        chosen.add(first)

        val minDistSq = DoubleArray(candidates.size) { i ->
            val dx = candidates[i].first - first.first
            val dy = candidates[i].second - first.second
            dx * dx + dy * dy
        }

        while (chosen.size < maxCount && chosen.size < candidates.size) {
            var farthestIdx = 0
            var farthestDistSq = -1.0
            for (i in minDistSq.indices) {
                if (minDistSq[i] > farthestDistSq) {
                    farthestDistSq = minDistSq[i]
                    farthestIdx = i
                }
            }
            if (farthestDistSq <= 0.0) break
            val pt = candidates[farthestIdx]
            chosen.add(pt)
            for (i in candidates.indices) {
                val dx = candidates[i].first - pt.first
                val dy = candidates[i].second - pt.second
                val d2 = dx * dx + dy * dy
                if (d2 < minDistSq[i]) minDistSq[i] = d2
            }
        }

        val lngMetersPerDeg = 111320.0 * cos(Math.toRadians(GARAGE_LAT))
        return chosen.map { (dx, dy) ->
            (GARAGE_LAT + dy / 111320.0) to (GARAGE_LNG + dx / lngMetersPerDeg)
        }
    }

    private fun isPointInPolygon(x: Double, y: Double, poly: List<Pair<Double, Double>>): Boolean {
        var inside = false
        val n = poly.size
        var j = n - 1
        for (i in 0 until n) {
            val (xi, yi) = poly[i]
            val (xj, yj) = poly[j]
            val intersects = ((yi > y) != (yj > y)) &&
                (x < (xj - xi) * (y - yi) / (yj - yi) + xi)
            if (intersects) inside = !inside
            j = i
        }
        return inside
    }

    private fun distanceToPolygonEdges(x: Double, y: Double, poly: List<Pair<Double, Double>>): Double {
        var best = Double.MAX_VALUE
        val n = poly.size
        for (i in 0 until n) {
            val (ax, ay) = poly[i]
            val (bx, by) = poly[(i + 1) % n]
            val vx = bx - ax
            val vy = by - ay
            val len2 = vx * vx + vy * vy
            val t = if (len2 > 1e-9) {
                (((x - ax) * vx + (y - ay) * vy) / len2).coerceIn(0.0, 1.0)
            } else 0.0
            val d = hypot(x - (ax + t * vx), y - (ay + t * vy))
            if (d < best) best = d
        }
        return best
    }

    // Kepez Belediyesi Garajı gerçek uydu görüntüsüne göre kalibre edilmiş yan yana otobüs park yerleri
    // (dx Doğu+, dy Kuzey+ metre cinsinden KEPEZ_GARAGE_LAT / KEPEZ_GARAGE_LNG referanslı):
    // 1-5: Üst ana sıra (kırmızı koşu pisti yanından sağ çalı kenarına yan yana 5 büyük otobüs)
    // 6:   4-5 nolu otobüslerin hemen önündeki 6. otobüs park yeri
    // 7-9: Alt sol sıra (kırmızı pist ile garaj binası arası 3'lü yan yana sıra)
    // 10-12: Orta avlu yedek park yerleri (filo büyürse taşma olmadan yerleşim)
    private val KEPEZ_GARAGE_BAY_OFFSETS: List<Pair<Double, Double>> = listOf(
        -12.5 to 2.5,
        -8.0 to 1.8,
        -3.5 to 1.8,
        1.0 to 2.0,
        4.8 to 2.8,
        4.2 to -5.0,
        -10.5 to -22.5,
        -6.0 to -22.5,
        -1.8 to -22.5,
        -8.0 to -9.5,
        -2.5 to -9.5,
        3.0 to -11.5
    )

    private val kepezGarageSlots: List<Pair<Double, Double>> by lazy {
        val lngMetersPerDeg = 111320.0 * cos(Math.toRadians(KEPEZ_GARAGE_LAT))
        KEPEZ_GARAGE_BAY_OFFSETS.map { (dx, dy) ->
            (KEPEZ_GARAGE_LAT + dy / 111320.0) to (KEPEZ_GARAGE_LNG + dx / lngMetersPerDeg)
        }
    }

    /**
     * Kepez Belediyesi araçlarını son GPS sapmasından bağımsız olarak Kepez Garajı'ndaki
     * gerçek yan yana otobüs park yerlerine düzenli şekilde yerleştirir.
     */
    private fun computeKepezGarageSlotCoords(slotIndex: Int): Pair<Double, Double> {
        if (kepezGarageSlots.isEmpty()) return KEPEZ_GARAGE_LAT to KEPEZ_GARAGE_LNG
        return kepezGarageSlots[slotIndex % kepezGarageSlots.size]
    }

    private fun mergeRemoteVehicleLocked(
        o: JSONObject,
        remoteRootDate: String,
        currentServiceDate: String,
        nowMs: Long
    ) {
        val plate = TripHistoryRepository.cleanPlate(o.optString("plate"))
        val norm = normalizeTr(plate)
        if (norm.isEmpty()) return

        val remoteWorkedDate = o.optString("lastWorkedDate").trim().ifBlank { remoteRootDate }
        val rawRemoteTs = o.optLong("lastSeenTs", 0L) * 1000L
        val remoteLastSeenMs = rawRemoteTs.coerceAtMost(nowMs)

        val rec = records.getOrPut(norm) {
            MutableRecord(plate = plate, lastWorkedDate = remoteWorkedDate.ifBlank { currentServiceDate })
        }
        rec.plate = plate

        // Bulut verisi yerel kayıttan daha eski bir güne aitse (yerel cihaz aracı bugün canlı gördüyse) ezme!
        if (rec.lastWorkedDate.isNotEmpty() && remoteWorkedDate.isNotEmpty() && remoteWorkedDate < rec.lastWorkedDate) {
            return
        }

        val prevLocalMs = rec.lastSeenMs
        val remoteIsStrictlyNewer = remoteLastSeenMs > prevLocalMs + 30_000L
        val remoteIsAtLeastAsFresh = remoteLastSeenMs == 0L || remoteLastSeenMs >= prevLocalMs - 30_000L
        val remoteAdvancedDay = remoteWorkedDate.isNotEmpty() &&
            (rec.lastWorkedDate.isBlank() || remoteWorkedDate > rec.lastWorkedDate)

        if (remoteAdvancedDay) {
            rec.lastWorkedDate = remoteWorkedDate
            rec.workedLines.clear()
            rec.rawDosya = ""
            rec.dosyaConfirmed = false
        }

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
            if (rec.lastLine.isBlank() || remoteIsStrictlyNewer || remoteAdvancedDay) {
                rec.lastLine = lastLine
            }
        }
        val dosya = o.optString("dosya").trim()
        if (dosya.isNotEmpty() && (rec.rawDosya.isBlank() || remoteIsStrictlyNewer || remoteAdvancedDay)) {
            rec.rawDosya = dosya
        }
        val lastStop = o.optString("lastStop").trim()
        if (lastStop.isNotEmpty() && (rec.lastStopName.isBlank() || remoteIsStrictlyNewer)) {
            rec.lastStopName = lastStop
        }

        if (remoteLastSeenMs > rec.lastSeenMs) {
            rec.lastSeenMs = remoteLastSeenMs
            val at = o.optString("lastSeenAt").trim()
            if (at.isNotEmpty()) rec.lastSeenAt = at
        } else if (rec.lastSeenAt.isBlank()) {
            val at = o.optString("lastSeenAt").trim()
            if (at.isNotEmpty()) rec.lastSeenAt = at
        }

        val remoteInGarage = o.optBoolean("inGarageGps", false)
        if (remoteInGarage && remoteIsAtLeastAsFresh) {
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
        } else if (!remoteInGarage && remoteIsStrictlyNewer) {
            // Bulut aracın sonradan garajdan çıkıp hatta geçtiğini doğruladı -> eski yerel garaj GPS'ini temizle
            rec.hasExactGarageGps = false
            rec.inGaragePhysically = false
            rec.enteredAt = ""
            rec.pendingGarageSinceMs = 0L
        }

        if (o.optBoolean("ac", false)) rec.ac = true
        if (o.optBoolean("bike", false)) rec.bike = true
        if (rec.lastSeenMs > nowMs) rec.lastSeenMs = nowMs
    }

    private fun refreshPhysicallyInGarageLocked() {
        physicallyInGaragePlates = records.entries
            .filter { it.value.inGaragePhysically }
            .map { it.key }
            .toHashSet()
    }

    private fun ensureLoadedLocked(context: Context, serviceDate: String, nowMs: Long) {
        if (persistentLoaded) return
        persistentLoaded = true
        records.clear()

        val v2File = File(context.filesDir, PERSISTENT_LOCAL_FILE)
        val sourceFile = if (v2File.exists()) {
            v2File
        } else {
            // Eski tek-günlük `garage_state_YYYY-MM-DD.json` dosyalarının en yenisinden taşı (veri kaybı olmasın!)
            context.filesDir.listFiles { f ->
                f.name.startsWith(LOCAL_FILE_PREFIX) &&
                    f.name.endsWith(".json") &&
                    f.name != PERSISTENT_LOCAL_FILE
            }?.maxByOrNull { it.name }
        }

        if (sourceFile != null && sourceFile.exists()) {
            runCatching {
                val root = JSONObject(sourceFile.readText(Charsets.UTF_8))
                val fallbackDate = root.optString("serviceDate").trim().ifBlank { serviceDate }
                val arr = root.optJSONArray("vehicles") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val plate = TripHistoryRepository.cleanPlate(o.optString("plate"))
                    val norm = normalizeTr(plate)
                    if (norm.isEmpty()) continue
                    val lastSeenMs = o.optLong("lastSeenMs", 0L)
                    val rec = MutableRecord(
                        plate = plate,
                        lastLine = o.optString("lastLine").trim(),
                        lastWorkedDate = o.optString("lastWorkedDate").trim().ifBlank { fallbackDate },
                        rawDosya = o.optString("dosya").trim(),
                        dosyaConfirmed = o.optBoolean("dosyaConfirmed", false),
                        lastSeenMs = lastSeenMs,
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

        refreshPhysicallyInGarageLocked()

        // Eski tek-günlük önbellek dosyalarını temizle (kalıcı v2 dosyası hariç)
        runCatching {
            context.filesDir.listFiles { f ->
                f.name.startsWith(LOCAL_FILE_PREFIX) && f.name != PERSISTENT_LOCAL_FILE
            }?.forEach { it.delete() }
        }
    }

    private fun saveLocalLocked(context: Context, serviceDate: String) {
        val file = File(context.filesDir, PERSISTENT_LOCAL_FILE)
        runCatching {
            val arr = JSONArray()
            for (rec in records.values) {
                val linesArr = JSONArray()
                for (l in rec.workedLines) linesArr.put(l)
                val obj = JSONObject()
                    .put("plate", rec.plate)
                    .put("lines", linesArr)
                    .put("lastLine", rec.lastLine)
                    .put("lastWorkedDate", rec.lastWorkedDate.ifBlank { serviceDate })
                    .put("dosya", rec.rawDosya)
                    .put("dosyaConfirmed", rec.dosyaConfirmed)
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
                .put("schemaVersion", 2)
                .put("serviceDate", serviceDate)
                .put("vehicles", arr)
            val tmp = File(context.filesDir, "$PERSISTENT_LOCAL_FILE.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun daysBetweenServiceDates(olderDate: String, newerDate: String): Int {
        if (olderDate.length != 10 || newerDate.length != 10) return 0
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val d1 = runCatching { sdf.parse(olderDate) }.getOrNull() ?: return 0
        val d2 = runCatching { sdf.parse(newerDate) }.getOrNull() ?: return 0
        return ((d2.time - d1.time) / (24L * 60L * 60L * 1000L)).toInt().coerceAtLeast(0)
    }

    fun formatShortDateTr(serviceDate: String): String {
        if (serviceDate.length != 10) return serviceDate
        val sdfIn = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = trTimeZone }
        val sdfOut = SimpleDateFormat("d MMM", TR_LOCALE).apply { timeZone = trTimeZone }
        val parsed = runCatching { sdfIn.parse(serviceDate) }.getOrNull() ?: return serviceDate
        return sdfOut.format(parsed)
    }

    private fun extractRawDosyaFromLabel(label: String?): String {
        val s = label?.trim().orEmpty()
        if (s.isEmpty()) return ""
        if (s.endsWith(" Seferi", ignoreCase = true)) {
            return s.removeSuffix(" Seferi").trim()
        }
        val norm = normalizeTr(s)
        if (norm.startsWith("ILAVE")) return "İlave"
        val cleaned = s.removeSuffix(" nolu dosya").removeSuffix(" dosya").trim()
        return cleaned
            .replace("Ç11K-E ", "Ç11KE-")
            .replace("11K-E ", "11KE-")
            .replace(" ", "-")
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
