package com.canakkale.next.model

import android.graphics.Color
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLngPoint(
    val lat: Double,
    val lng: Double
)

data class RouteMeta(
    val line: String,
    val routeCode: String,
    val longName: String,
    val colorInt: Int
)

data class BusStop(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    val routes: String
) {
    fun routeList(): List<String> =
        routes.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

data class LiveBus(
    val plate: String,
    val busId: String,
    val line: String,
    val dir: String,
    val headSign: String,
    val longName: String,
    val lat: Double,
    val lng: Double,
    val bearing: Float,
    val stopId: String,
    val stopName: String,
    val startStopName: String = "",
    val endStopName: String = "",
    val disabledPerson: Boolean,
    val ac: Boolean,
    val bike: Boolean,
    val capacity: String,
    val time: String
) {
    val stableKey: String
        get() = if (plate.isNotBlank()) normalizeTr(plate) else "${normalizeTr(line)}_${dir}_${busId}"

    val isGarage: Boolean
        get() = line.equals(GARAGE_LINE_CODE, ignoreCase = true)

    val destinationLabel: String
        get() = formatDestinationLabel(startStopName, endStopName, headSign, dir, line)
}

fun formatDestinationLabel(
    startStop: String,
    endStop: String,
    headSign: String,
    dir: String,
    line: String = ""
): String {
    val normLine = normalizeTr(line)
    if (normLine == "C14") {
        return if (dir == "1") "ELBİ KYK" else "NUSRAT YURDU"
    }
    if (normLine == "C13") {
        return if (dir == "1") "ÇOMÜ DARDANOS" else "NUSRAT YURDU"
    }
    val end = endStop.trim()
    val start = startStop.trim()
    if (end.isNotEmpty()) {
        return if (start.isNotEmpty() && start.equals(end, ignoreCase = true)) {
            "$end (Ring)"
        } else {
            end
        }
    }
    val hs = headSign.trim()
    if (hs.contains("-")) {
        val tail = hs.substringAfterLast("-").trim()
        if (tail.isNotEmpty() && tail.length > 2) return tail
    }
    return if (dir == "1") "Dönüş" else "Gidiş"
}

fun resolveDirectionDestination(snapshot: TransitSnapshot, normLine: String, dir: String): String? {
    if (normLine == "C14") {
        return if (dir == "1") "ELBİ KYK" else "NUSRAT YURDU"
    }
    if (normLine == "C13") {
        return if (dir == "1") "ÇOMÜ DARDANOS" else "NUSRAT YURDU"
    }
    val lineData = snapshot.lines.values.firstOrNull {
        normalizeTr(it.line) == normLine && it.dir == dir
    } ?: return null
    val start = lineData.stops.firstOrNull()?.name.orEmpty()
    val end = lineData.stops.lastOrNull()?.name.orEmpty()
    return formatDestinationLabel(start, end, lineData.headSign, dir, lineData.line)
}

fun remainingStopsToTerminus(snapshot: TransitSnapshot, bus: LiveBus): Int? {
    val lineData = snapshot.lines["${bus.line}_${bus.dir}"]
        ?: snapshot.lines.values.firstOrNull { normalizeTr(it.line) == normalizeTr(bus.line) && it.dir == bus.dir }
        ?: return null
    if (lineData.stops.isEmpty()) return null
    var idx = if (bus.stopId.isNotBlank()) lineData.stops.indexOfFirst { it.id == bus.stopId } else -1
    if (bus.lat != 0.0 || bus.lng != 0.0) {
        var bestIdx = -1
        var bestDist = 700
        for (i in lineData.stops.indices) {
            val s = lineData.stops[i]
            val d = haversineMeters(bus.lat, bus.lng, s.lat, s.lng)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        if (idx < 0) {
            idx = bestIdx
        } else if (bestIdx >= 0) {
            val sidStop = lineData.stops[idx]
            val sidDist = haversineMeters(bus.lat, bus.lng, sidStop.lat, sidStop.lng)
            if (sidDist > 450 && bestDist + 220 < sidDist) {
                idx = bestIdx
            }
        }
    }
    if (idx < 0) return null
    return (lineData.stops.lastIndex - idx).coerceAtLeast(0)
}

data class LineDirectionData(
    val key: String,
    val line: String,
    val dir: String,
    val longName: String,
    val headSign: String,
    val colorInt: Int,
    val points: List<LatLngPoint>,
    val stops: List<BusStop>,
    val buses: List<LiveBus>,
    val time: String,
    val stopOffsetsSec: Map<String, Int> = emptyMap(),
    val hasOsmShape: Boolean = false
)

data class TransitSnapshot(
    val updated: String,
    val routes: Map<String, RouteMeta>,      // key: normalizeTr(line)
    val stops: Map<String, BusStop>,         // key: stopId
    val lines: Map<String, LineDirectionData>,
    val allBuses: List<LiveBus>
)

data class ApproachingBus(
    val bus: LiveBus,
    val stopsAway: Int,
    val distanceMeters: Int
)

sealed class SearchResultItem {
    data class BusItem(
        val bus: LiveBus,
        val colorInt: Int,
        val vehicleLabel: String = ""
    ) : SearchResultItem()
    data class LineItem(val route: RouteMeta, val activeCount: Int) : SearchResultItem()
    data class StopItem(val stop: BusStop) : SearchResultItem()
}

data class LineListRow(
    val route: RouteMeta,
    val activeBusCount: Int,
    val isSelected: Boolean,
    val isFavorite: Boolean = false
)

const val GARAGE_LINE_CODE = "GRJ"

val TR_LOCALE: Locale = Locale.forLanguageTag("tr-TR")

private val FALLBACK_COLORS = mapOf(
    "GRJ" to "#334155",
    "11C" to "#0284C7",
    "960" to "#4F46E5",
    "C8" to "#D99B00",
    "C8EKS" to "#D99B00",
    "C10" to "#9333EA",
    "CT1" to "#64748B",
    "CT2" to "#475569",
    "CT3" to "#57534E"
)

private val ROUTE_COLOR_WORDS =
    "(?:K[Iİıi]RM[Iİıi]Z[Iİıi]|MAV[Iİıi]|MOR|SAR[Iİıi]|YE[Şş][Iİıi]L|TURUNCU|S[Iİıi]YAH|PEMBE|LAC[Iİıi]VERT|BORDO|TURKUAZ|GR[Iİıi]|BEYAZ)"
private val ROUTE_COLOR_PARENS_REGEX = Regex("\\(\\s*$ROUTE_COLOR_WORDS\\s*\\)", RegexOption.IGNORE_CASE)
private val ROUTE_COLOR_WORD_REGEX =
    Regex("(^|[\\s\\-/])$ROUTE_COLOR_WORDS(?=$|[\\s\\-/])[\\s\\-/]*", RegexOption.IGNORE_CASE)
private val ROUTE_CODE_PREFIX_REGEX = Regex(
    "^(?:BLD[\\s\\-]+)?(?:(?:[ÇCçc][Tt]?|OGR)[\\s\\-]*\\d+(?:[\\s\\-/]*(?:EKS(?!PRES)|[A-ZÇĞİÖŞÜa-zçğıöşü](?=[\\s\\-])))?|\\d+[\\s\\-/]*(?:[ÇCçcGKgk]|K[\\s\\-]*E))(?=[\\s\\-]+)(?:[\\s\\-]+EKS(?!PRES)(?=[\\s\\-]+))?[\\s\\-]+",
    RegexOption.IGNORE_CASE
)
private val MULTI_DASH_REGEX = Regex("\\s*-\\s*-+\\s*")
private val SPACE_DASH_REGEX = Regex("\\s+-\\s+")
private val MULTI_SPACE_REGEX = Regex("\\s{2,}")

/**
 * Hat uzun adlarındaki tekrar eden baş hat kodlarını (Ç-1, Ç11/K, ÇT-1, BLD-OGR1 vb.)
 * ve KIRMIZI, MAVİ, MOR, SARI, YEŞİL vb. renk etiketlerini temizler;
 * SARICAELİ veya YEŞİLYURT gibi yer adlarına dokunmaz.
 */
fun cleanRouteLongName(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    var out = ROUTE_CODE_PREFIX_REGEX.replace(raw.trim(), "")
    out = ROUTE_COLOR_PARENS_REGEX.replace(out, " ")
    out = ROUTE_COLOR_WORD_REGEX.replace(out) { m -> m.groupValues[1] }
    out = MULTI_DASH_REGEX.replace(out, "-")
    out = SPACE_DASH_REGEX.replace(out, "-")
    out = MULTI_SPACE_REGEX.replace(out, " ")
    val cleaned = out.trim(' ', '-')
    return cleaned.ifEmpty { raw.trim() }
}

/**
 * Bir hat kodunun aramada eşleşeceği baş-Ç'li ve baş-Ç'siz tüm doğal varyantları üretir:
 * - "960" -> ["960", "C960"]
 * - "11K" -> ["11K", "C11K"]
 * - "11K-E" -> ["11KE", "C11KE", "11KEKS", "C11KEKS"]
 * - "11G" -> ["11G", "C11G"]
 * - "11Ç" -> ["11C", "C11C"]
 * - "Ç10" -> ["C10", "10"]
 * - "Ç8EKS" -> ["C8EKS", "8EKS", "C8E", "8E"]
 * - "ÇT1" -> ["CT1", "T1"]
 */
fun routeSearchAliases(routeCode: String?): List<String> {
    val norm = normalizeTr(routeCode)
    if (norm.isEmpty()) return emptyList()
    val out = ArrayList<String>(4)
    out.add(norm)
    when {
        norm[0].isDigit() -> {
            out.add("C$norm")
            if (norm.endsWith("KE")) {
                out.add("${norm}KS")
                out.add("C${norm}KS")
            }
        }
        norm.startsWith("C") && norm.length >= 2 && norm[1].isDigit() -> {
            out.add(norm.substring(1))
        }
        norm.startsWith("CT") && norm.length >= 3 && norm[2].isDigit() -> {
            out.add(norm.substring(1))
        }
        norm.startsWith("OGR") -> {
            out.add("BLD$norm")
        }
    }
    if (norm.endsWith("EKS") && norm.length > 3) {
        val shortForm = norm.dropLast(2)
        out.add(shortForm)
        if (shortForm.startsWith("C") && shortForm.length >= 2 && shortForm[1].isDigit()) {
            out.add(shortForm.substring(1))
        }
    }
    return out
}

fun matchesRouteCodeQuery(routeCode: String?, normQuery: String): Boolean {
    if (normQuery.isEmpty()) return true
    return routeSearchAliases(routeCode).any { it.contains(normQuery) }
}

fun normalizeTr(input: String?): String {
    if (input.isNullOrBlank()) return ""
    val upper = input.uppercase(TR_LOCALE)
    val sb = StringBuilder(upper.length)
    for (ch in upper) {
        when (ch) {
            'Ç' -> sb.append('C')
            'Ğ' -> sb.append('G')
            'İ', 'I' -> sb.append('I')
            'Ö' -> sb.append('O')
            'Ş' -> sb.append('S')
            'Ü' -> sb.append('U')
            in 'A'..'Z', in '0'..'9' -> sb.append(ch)
        }
    }
    return sb.toString()
}

fun fixRouteColor(hex: String?, lineCode: String = ""): Int {
    val normCode = normalizeTr(lineCode)
    if (normCode.isNotEmpty()) {
        FALLBACK_COLORS[normCode]?.let { return Color.parseColor(it) }
    }
    val clean = (hex ?: "").trim().removePrefix("#").uppercase(Locale.US)
    if (clean.length != 6 || clean in setOf("FFFFFF", "000000", "060606", "D2D2D2")) {
        return Color.parseColor("#2563EB")
    }
    return try {
        Color.parseColor("#$clean")
    } catch (_: Exception) {
        Color.parseColor("#2563EB")
    }
}

fun colorToHex(colorInt: Int): String =
    String.format(Locale.US, "#%06X", 0xFFFFFF and colorInt)

fun formatKentkartTime(dt: String?): String {
    if (dt == null || dt.length < 14) return "-"
    return "${dt.substring(8, 10)}:${dt.substring(10, 12)}:${dt.substring(12, 14)}"
}

fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Int {
    val r = 6371000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLng = Math.toRadians(lng2 - lng1)
    val a = sin(dLat / 2).pow(2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
    return (r * 2 * atan2(sqrt(a), sqrt(1 - a))).toInt()
}

fun findApproachingBuses(snapshot: TransitSnapshot, stop: BusStop, limit: Int = 6): List<ApproachingBus> {
    val out = mutableListOf<ApproachingBus>()
    for (lineData in snapshot.lines.values) {
        if (lineData.stops.isEmpty() || lineData.buses.isEmpty()) continue
        val targetIdx = lineData.stops.indexOfFirst { it.id == stop.id }
        if (targetIdx == -1) continue
        for (bus in lineData.buses) {
            val busIdx = if (bus.stopId.isNotEmpty()) {
                lineData.stops.indexOfFirst { it.id == bus.stopId }
            } else -1
            if (busIdx in 0..targetIdx) {
                out.add(
                    ApproachingBus(
                        bus = bus,
                        stopsAway = targetIdx - busIdx,
                        distanceMeters = haversineMeters(bus.lat, bus.lng, stop.lat, stop.lng)
                    )
                )
            }
        }
    }
    return out.sortedWith(compareBy<ApproachingBus> { it.stopsAway }.thenBy { it.distanceMeters }).take(limit)
}
