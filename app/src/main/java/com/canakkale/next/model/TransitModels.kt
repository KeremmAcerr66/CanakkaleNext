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

    val destinationLabel: String
        get() = formatDestinationLabel(startStopName, endStopName, headSign, dir)
}

fun formatDestinationLabel(
    startStop: String,
    endStop: String,
    headSign: String,
    dir: String
): String {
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
    val lineData = snapshot.lines.values.firstOrNull {
        normalizeTr(it.line) == normLine && it.dir == dir
    } ?: return null
    val start = lineData.stops.firstOrNull()?.name.orEmpty()
    val end = lineData.stops.lastOrNull()?.name.orEmpty()
    return formatDestinationLabel(start, end, lineData.headSign, dir)
}

fun remainingStopsToTerminus(snapshot: TransitSnapshot, bus: LiveBus): Int? {
    if (bus.stopId.isBlank()) return null
    val lineData = snapshot.lines["${bus.line}_${bus.dir}"]
        ?: snapshot.lines.values.firstOrNull { normalizeTr(it.line) == normalizeTr(bus.line) && it.dir == bus.dir }
        ?: return null
    if (lineData.stops.isEmpty()) return null
    val idx = lineData.stops.indexOfFirst { it.id == bus.stopId }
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
    val stopOffsetsSec: Map<String, Int> = emptyMap()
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
    val isSelected: Boolean
)

val TR_LOCALE: Locale = Locale.forLanguageTag("tr-TR")

private val FALLBACK_COLORS = mapOf(
    "11Ç" to "#0284C7",
    "960" to "#4F46E5",
    "Ç10" to "#9333EA",
    "ÇT1" to "#64748B",
    "ÇT2" to "#475569",
    "ÇT3" to "#57534E"
)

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
    FALLBACK_COLORS[lineCode]?.let { return Color.parseColor(it) }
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

fun findApproachingBuses(snapshot: TransitSnapshot, stop: BusStop): List<ApproachingBus> {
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
    return out.sortedWith(compareBy<ApproachingBus> { it.stopsAway }.thenBy { it.distanceMeters }).take(6)
}
