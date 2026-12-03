package com.canakkale.next.model

import android.content.Context
import android.graphics.Color
import com.canakkale.next.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.TimeUnit

enum class TimetableDayType {
    WEEKDAY,
    FRIDAY,
    WEEKEND
}

data class RouteScheduleDiff(
    val code: String,
    val name: String,
    val colorInt: Int,
    val items: List<String>
)

data class ScheduleChangeBatch(
    val id: String,
    val detectedAt: String,
    val dayType: String,
    val dayLabel: String,
    val fromPeriod: String,
    val toPeriod: String,
    val routes: List<RouteScheduleDiff>
)

data class TransitAnnouncement(
    val id: String,
    val text: String,
    val urgent: Boolean,
    val sourceUrl: String
)

data class TimetableDatabase(
    val schemaVersion: Int,
    val generatedAt: String,
    val weekday: DayTimetable,
    val friday: DayTimetable,
    val weekend: DayTimetable,
    val scheduleChanges: List<ScheduleChangeBatch> = emptyList(),
    val announcements: List<TransitAnnouncement> = emptyList(),
    val isFromRemoteCache: Boolean = false
)

data class DayTimetable(
    val title: String,
    val period: String,
    val sourceUrl: String,
    val pdfHash: String,
    val routes: List<TimetableRoute>
)

data class TimetableRoute(
    val code: String,
    val name: String,
    val colorInt: Int,
    val routeSummary: String,
    val routePaths: List<String>,
    val notes: List<String>,
    val directions: List<TimetableDirection>
) {
    val totalTripCount: Int
        get() = directions.sumOf { it.trips.size }
}

data class TimetableDirection(
    val title: String,
    val shortTitle: String,
    val columns: List<String>,
    val trips: List<TimetableTrip>
) {
    /**
     * OGR1, OGR2 ve 11Ç gibi 2 sütunlu olup 2. sütunu metin açıklaması içeren tabloları tespit eder.
     */
    val hasTextColumn: Boolean by lazy {
        columns.size == 2 && trips.any { trip ->
            val second = trip.times.getOrNull(1).orEmpty().trim()
            second.isNotEmpty() && second != "—" && !isClockTime(second)
        }
    }

    /**
     * En az bir seferde dosya numarası veya BLD bilgisi varsa sol dosya sütunu gösterilir.
     */
    val hasDosyaColumn: Boolean by lazy {
        trips.any { it.dosya.isNotBlank() || it.bld.isNotBlank() }
    }
}

data class TimetableTrip(
    val dosya: String,
    val bld: String,
    val times: List<String>,
    val note: String
) {
    fun firstClockMinutes(): Int? {
        for (raw in times) {
            val mins = parseClockMinutes(raw)
            if (mins != null) return mins
        }
        return null
    }

    fun firstClockText(): String? {
        for (raw in times) {
            if (isClockTime(raw)) return raw.trim()
        }
        return null
    }
}

data class NextTripInfo(
    val index: Int,
    val trip: TimetableTrip,
    val minutesUntil: Int,
    val isNextDay: Boolean
)

sealed class TimetableSyncResult {
    data object NotConfigured : TimetableSyncResult()
    data object UpToDate : TimetableSyncResult()
    data class Updated(val database: TimetableDatabase) : TimetableSyncResult()
    data class Failed(val message: String) : TimetableSyncResult()
}

private val CLOCK_REGEX = Regex("^\\d{1,2}:\\d{2}$")

fun isClockTime(raw: String): Boolean = CLOCK_REGEX.matches(raw.trim())

fun parseClockMinutes(raw: String): Int? {
    val s = raw.trim()
    if (!CLOCK_REGEX.matches(s)) return null
    val parts = s.split(":")
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return h * 60 + m
}

/**
 * Sütun adını ("Hüseyin Elbi Kalkış", "B.Üçok / E.Hst. Varış" vb.)
 * ana durak adı + ("KALKIŞ" / "VARIŞ" / "") alt etiketine böler.
 */
fun splitColumnRole(columnName: String): Pair<String, String> {
    val s = columnName.trim()
    return when {
        s.endsWith(" Kalkış", ignoreCase = true) -> {
            s.removeSuffix(" Kalkış").trim() to "KALKIŞ"
        }
        s.endsWith(" Varış", ignoreCase = true) -> {
            s.removeSuffix(" Varış").trim() to "VARIŞ"
        }
        else -> s to ""
    }
}

/**
 * PDF sırasındaki seferlerin gün-içi sürekliliğini (gece yarısını aşan 00:00–03:59 seferleri dahil)
 * tekdüze dakika dizisine dönüştürür.
 */
fun computeEffectiveMinutes(trips: List<TimetableTrip>): List<Int?> {
    var maxSoFar = -1
    var wrapped = false
    return trips.map { trip ->
        val raw = trip.firstClockMinutes()
        if (raw == null) {
            null
        } else {
            val eff = when {
                wrapped -> if (raw < 360) raw + 1440 else raw
                maxSoFar >= 0 && raw < maxSoFar - 180 -> {
                    wrapped = true
                    raw + 1440
                }
                else -> raw
            }
            if (eff > maxSoFar) maxSoFar = eff
            eff
        }
    }
}

fun findNextTrip(trips: List<TimetableTrip>, nowMinutes: Int): NextTripInfo? {
    if (trips.isEmpty()) return null
    val effList = computeEffectiveMinutes(trips)

    if (nowMinutes < 300) {
        val lateNow = nowMinutes + 1440
        for (i in effList.indices) {
            val eff = effList[i] ?: continue
            if (eff >= 1440 && eff >= lateNow) {
                return NextTripInfo(i, trips[i], eff - lateNow, isNextDay = false)
            }
        }
    }

    for (i in effList.indices) {
        val eff = effList[i] ?: continue
        if (eff >= nowMinutes) {
            return NextTripInfo(i, trips[i], eff - nowMinutes, isNextDay = false)
        }
    }

    for (i in effList.indices) {
        val raw = trips[i].firstClockMinutes() ?: continue
        val wait = (1440 - nowMinutes) + raw
        return NextTripInfo(i, trips[i], wait, isNextDay = true)
    }

    return null
}

fun isTripPast(
    tripIndex: Int,
    nextTrip: NextTripInfo?,
    isTodaySchedule: Boolean
): Boolean {
    if (!isTodaySchedule || nextTrip == null) return false
    if (nextTrip.isNextDay) return true
    return tripIndex < nextTrip.index
}

fun formatCountdownTr(minutesUntil: Int, isNextDay: Boolean): String {
    if (isNextDay) {
        val h = minutesUntil / 60
        val m = minutesUntil % 60
        return when {
            h > 0 && m > 0 -> "Yarın • $h sa $m dk"
            h > 0 -> "Yarın • $h sa"
            else -> "Yarın • $m dk"
        }
    }
    if (minutesUntil <= 0) return "Şimdi kalkıyor"
    val h = minutesUntil / 60
    val m = minutesUntil % 60
    return when {
        h > 0 && m > 0 -> "$h sa $m dk sonra"
        h > 0 -> "$h sa sonra"
        else -> "$m dk sonra"
    }
}

fun currentNowMinutes(): Int {
    val cal = Calendar.getInstance()
    return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
}

fun isWeekdayToday(): Boolean {
    val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
    return dow != Calendar.SATURDAY && dow != Calendar.SUNDAY
}

fun isFridayToday(): Boolean {
    return Calendar.getInstance().get(Calendar.DAY_OF_WEEK) == Calendar.FRIDAY
}

/**
 * Seçili tarife sekmesinin (Hafta İçi / Cuma / Hafta Sonu) bugünün gün tipinde aktif olup olmadığını döner.
 * Cuma günleri Cuma özel tarifesi bulunan hatlar için yalnızca Cuma sekmesi aktif sayılır.
 */
fun isScheduleActiveToday(
    dayType: TimetableDayType,
    routeCode: String? = null,
    fridayRouteCodes: Set<String> = emptySet()
): Boolean {
    val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
    val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
    val isFriday = dow == Calendar.FRIDAY

    return when (dayType) {
        TimetableDayType.WEEKEND -> isWeekend
        TimetableDayType.FRIDAY -> isFriday
        TimetableDayType.WEEKDAY -> {
            if (isWeekend) false
            else if (isFriday && !routeCode.isNullOrBlank() && normalizeTr(routeCode) in fridayRouteCodes) false
            else true
        }
    }
}

fun badgeTextColorFor(bgColor: Int): Int {
    val r = Color.red(bgColor)
    val g = Color.green(bgColor)
    val b = Color.blue(bgColor)
    val luminance = (0.299 * r + 0.587 * g + 0.114 * b)
    return if (luminance > 168) Color.parseColor("#0F172A") else Color.WHITE
}

object TimetableRepository {
    private const val CACHE_FILE = "timetables_cache.json"
    private const val PREFS_NAME = "timetables_sync_prefs"
    private const val KEY_ETAG = "etag"
    private const val KEY_LAST_SYNC = "last_sync_ms"
    private const val MIN_SCHEMA_VERSION = 4
    private const val AUTO_SYNC_COOLDOWN_MS = 15 * 60 * 1000L // 15 dakika

    @Volatile
    private var cached: TimetableDatabase? = null

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Önce cihaz hafızasındaki güncel GitHub önbelleğini (varsa ve APK içindeki gömülü dosyadan
     * daha yeni veya eşit şema sürümündeyse) okur; yoksa anında gömülü assets/timetables.json'ı yükler.
     */
    suspend fun load(context: Context): TimetableDatabase = withContext(Dispatchers.IO) {
        cached?.let { return@withContext it }

        val bundledRaw = context.assets.open("timetables.json").bufferedReader(Charsets.UTF_8).use {
            it.readText()
        }
        val bundledDb = parseRoot(JSONObject(bundledRaw), fromCache = false)

        val cacheFile = File(context.filesDir, CACHE_FILE)
        val chosen = if (cacheFile.exists()) {
            try {
                val cachedRaw = cacheFile.readText(Charsets.UTF_8)
                val cachedDb = parseRoot(JSONObject(cachedRaw), fromCache = true)
                if (cachedDb.schemaVersion >= MIN_SCHEMA_VERSION &&
                    cachedDb.weekday.routes.isNotEmpty() &&
                    cachedDb.weekend.routes.isNotEmpty() &&
                    cachedDb.generatedAt >= bundledDb.generatedAt
                ) {
                    cachedDb
                } else {
                    bundledDb
                }
            } catch (_: Exception) {
                bundledDb
            }
        } else {
            bundledDb
        }

        cached = chosen
        chosen
    }

    /**
     * GitHub Actions tarafından yayınlanan güncel timetables.json dosyasını kontrol eder.
     * Yeni PDF yayınlanmışsa indirip yerel önbelleğe kaydeder ve APK güncellemeden UI'ı yeniler.
     */
    suspend fun syncFromRemote(context: Context, force: Boolean = false): TimetableSyncResult =
        withContext(Dispatchers.IO) {
            val url = context.getString(R.string.timetables_remote_url).trim()
            if (url.isBlank() || url.contains("KULLANICI_ADIN")) {
                return@withContext TimetableSyncResult.NotConfigured
            }

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val nowMs = System.currentTimeMillis()
            if (!force) {
                val lastSync = prefs.getLong(KEY_LAST_SYNC, 0L)
                if (nowMs - lastSync < AUTO_SYNC_COOLDOWN_MS) {
                    return@withContext TimetableSyncResult.UpToDate
                }
            }

            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "CanakkaleNext/1.2 (Android)")

            val savedEtag = prefs.getString(KEY_ETAG, null)
            if (!force && !savedEtag.isNullOrBlank()) {
                reqBuilder.header("If-None-Match", savedEtag)
            }

            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 304) {
                        prefs.edit().putLong(KEY_LAST_SYNC, nowMs).apply()
                        return@withContext TimetableSyncResult.UpToDate
                    }
                    if (!resp.isSuccessful) {
                        return@withContext TimetableSyncResult.Failed("HTTP ${resp.code}")
                    }
                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) {
                        return@withContext TimetableSyncResult.Failed("Boş yanıt")
                    }

                    val remoteDb = parseRoot(JSONObject(body), fromCache = true)
                    if (remoteDb.schemaVersion < MIN_SCHEMA_VERSION ||
                        remoteDb.weekday.routes.size < 10 ||
                        remoteDb.weekend.routes.size < 8
                    ) {
                        return@withContext TimetableSyncResult.Failed("Geçersiz tarife formatı")
                    }

                    val current = cached
                    val changed = current == null ||
                        current.weekday.pdfHash != remoteDb.weekday.pdfHash ||
                        current.friday.pdfHash != remoteDb.friday.pdfHash ||
                        current.weekend.pdfHash != remoteDb.weekend.pdfHash ||
                        current.scheduleChanges != remoteDb.scheduleChanges ||
                        current.announcements != remoteDb.announcements ||
                        current.generatedAt != remoteDb.generatedAt

                    // Atomik olarak yerel önbelleğe yaz
                    val tmpFile = File(context.filesDir, "$CACHE_FILE.tmp")
                    val finalFile = File(context.filesDir, CACHE_FILE)
                    tmpFile.writeText(body, Charsets.UTF_8)
                    if (!tmpFile.renameTo(finalFile)) {
                        finalFile.writeText(body, Charsets.UTF_8)
                        tmpFile.delete()
                    }

                    prefs.edit()
                        .putLong(KEY_LAST_SYNC, nowMs)
                        .putString(KEY_ETAG, resp.header("ETag"))
                        .apply()

                    cached = remoteDb
                    if (changed) {
                        TimetableSyncResult.Updated(remoteDb)
                    } else {
                        TimetableSyncResult.UpToDate
                    }
                }
            } catch (e: Exception) {
                TimetableSyncResult.Failed(e.localizedMessage ?: "Bağlantı hatası")
            }
        }

    private fun parseRoot(root: JSONObject, fromCache: Boolean): TimetableDatabase {
        val fridayObj = root.optJSONObject("friday")
        val fridayDay = if (fridayObj != null) {
            parseDay(fridayObj)
        } else {
            DayTimetable("Cuma Günü Sefer Saatleri", "", "", "", emptyList())
        }

        val changesList = mutableListOf<ScheduleChangeBatch>()
        val changesArr = root.optJSONArray("scheduleChanges")
        if (changesArr != null) {
            for (i in 0 until changesArr.length()) {
                val b = changesArr.optJSONObject(i) ?: continue
                val routesList = mutableListOf<RouteScheduleDiff>()
                val rArr = b.optJSONArray("routes")
                if (rArr != null) {
                    for (j in 0 until rArr.length()) {
                        val r = rArr.optJSONObject(j) ?: continue
                        val code = r.optString("code")
                        val colorStr = r.optString("color")
                        val colorInt = try {
                            if (colorStr.isNotBlank()) Color.parseColor(colorStr) else fixRouteColor(null, code)
                        } catch (_: Exception) {
                            fixRouteColor(null, code)
                        }
                        val items = mutableListOf<String>()
                        val itemsArr = r.optJSONArray("items")
                        if (itemsArr != null) {
                            for (k in 0 until itemsArr.length()) {
                                val line = itemsArr.optString(k).trim()
                                if (line.isNotEmpty()) items.add(line)
                            }
                        }
                        if (items.isNotEmpty()) {
                            routesList.add(
                                RouteScheduleDiff(
                                    code = code,
                                    name = r.optString("name", code),
                                    colorInt = colorInt,
                                    items = items
                                )
                            )
                        }
                    }
                }
                if (routesList.isNotEmpty()) {
                    changesList.add(
                        ScheduleChangeBatch(
                            id = b.optString("id"),
                            detectedAt = b.optString("detectedAt"),
                            dayType = b.optString("dayType", "weekday"),
                            dayLabel = b.optString("dayLabel", "Hafta İçi"),
                            fromPeriod = b.optString("fromPeriod"),
                            toPeriod = b.optString("toPeriod"),
                            routes = routesList
                        )
                    )
                }
            }
        }

        val annList = mutableListOf<TransitAnnouncement>()
        val annArr = root.optJSONArray("announcements")
        if (annArr != null) {
            for (i in 0 until annArr.length()) {
                val a = annArr.optJSONObject(i) ?: continue
                val text = a.optString("text").trim()
                if (text.isNotEmpty()) {
                    annList.add(
                        TransitAnnouncement(
                            id = a.optString("id"),
                            text = text,
                            urgent = a.optBoolean("urgent", false),
                            sourceUrl = a.optString("sourceUrl")
                        )
                    )
                }
            }
        }

        return TimetableDatabase(
            schemaVersion = root.optInt("schemaVersion", 1),
            generatedAt = root.optString("generatedAt", ""),
            weekday = parseDay(root.getJSONObject("weekday")),
            friday = fridayDay,
            weekend = parseDay(root.getJSONObject("weekend")),
            scheduleChanges = changesList,
            announcements = annList,
            isFromRemoteCache = fromCache
        )
    }

    private fun parseDay(obj: JSONObject): DayTimetable {
        val routesArr = obj.optJSONArray("routes")
        val routes = ArrayList<TimetableRoute>(routesArr?.length() ?: 0)
        if (routesArr != null) {
            for (i in 0 until routesArr.length()) {
                val r = routesArr.getJSONObject(i)
                val code = r.optString("code")
                val colorStr = r.optString("color")
                val normCode = normalizeTr(code)
                val colorInt = if (normCode == "C8" || normCode == "C8EKS") {
                    fixRouteColor(null, code)
                } else try {
                    if (colorStr.isNotBlank()) Color.parseColor(colorStr) else fixRouteColor(null, code)
                } catch (_: Exception) {
                    fixRouteColor(null, code)
                }

                val paths = mutableListOf<String>()
                val pathsArr = r.optJSONArray("routePaths")
                if (pathsArr != null) {
                    for (j in 0 until pathsArr.length()) {
                        val p = pathsArr.optString(j).trim()
                        if (p.isNotEmpty()) paths.add(p)
                    }
                }

                val notes = mutableListOf<String>()
                val notesArr = r.optJSONArray("notes")
                if (notesArr != null) {
                    for (j in 0 until notesArr.length()) {
                        val n = notesArr.optString(j).trim()
                        if (n.isNotEmpty()) notes.add(n)
                    }
                }

                val dirs = mutableListOf<TimetableDirection>()
                val dirsArr = r.optJSONArray("directions")
                if (dirsArr != null) {
                    for (j in 0 until dirsArr.length()) {
                        val d = dirsArr.getJSONObject(j)
                        val cols = mutableListOf<String>()
                        val colsArr = d.optJSONArray("columns")
                        if (colsArr != null) {
                            for (k in 0 until colsArr.length()) {
                                cols.add(colsArr.optString(k))
                            }
                        }

                        val trips = mutableListOf<TimetableTrip>()
                        val tripsArr = d.optJSONArray("trips")
                        if (tripsArr != null) {
                            for (k in 0 until tripsArr.length()) {
                                val t = tripsArr.getJSONObject(k)
                                val times = mutableListOf<String>()
                                val timesArr = t.optJSONArray("times")
                                if (timesArr != null) {
                                    for (m in 0 until timesArr.length()) {
                                        times.add(timesArr.optString(m))
                                    }
                                }
                                trips.add(
                                    TimetableTrip(
                                        dosya = t.optString("dosya", ""),
                                        bld = t.optString("bld", ""),
                                        times = times,
                                        note = t.optString("note", "")
                                    )
                                )
                            }
                        }

                        dirs.add(
                            TimetableDirection(
                                title = d.optString("title"),
                                shortTitle = d.optString("shortTitle"),
                                columns = cols,
                                trips = trips
                            )
                        )
                    }
                }

                routes.add(
                    TimetableRoute(
                        code = code,
                        name = cleanRouteLongName(r.optString("name")),
                        colorInt = colorInt,
                        routeSummary = cleanRouteLongName(r.optString("routeSummary")),
                        routePaths = paths,
                        notes = notes,
                        directions = dirs
                    )
                )
            }
        }

        return DayTimetable(
            title = obj.optString("title"),
            period = obj.optString("period"),
            sourceUrl = obj.optString("sourceUrl"),
            pdfHash = obj.optString("pdfHash", ""),
            routes = routes
        )
    }
}
