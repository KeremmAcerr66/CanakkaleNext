package com.canakkale.next.data

import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.normalizeTr
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Haritadaki otobüs ikonlarının yön oklarını akıllı şekilde yönetir:
 * - Araç durakta veya kırmızı ışıkta durduğunda Kentkart `bearing=0` gönderse bile
 *   en son hareket ettiği yönü korur.
 * - Araç aynı noktada gereğinden uzun süre hareketsiz kalırsa (son durakta 90 sn,
 *   güzergâh ortasında 2,5 dk) yön okunu otomatik kaldırarak mola/bekleme durumunu belli eder.
 * - İlk açılışta son durakta `bearing=0` ile bekleyen araçlara sahte ok eklemez;
 *   güzergâh ortasında kırmızı ışıkta yakalanan araçlara ise güzergâh çizgisinden yön verir.
 */
class BusHeadingTracker {

    companion object {
        // GPS titremesini (2-10 m) yoksayıp gerçek hareketi yakalayan eşik
        private const val MOVE_THRESHOLD_METERS = 18

        // Aynı noktada hareketsiz kalınca yön okunun kaldırılma süreleri
        private const val IDLE_HIDE_MID_ROUTE_MS = 150_000L  // 2,5 dk (ışık/durak > mola)
        private const val IDLE_HIDE_TERMINUS_MS = 90_000L    // 1,5 dk (ilk/son durak molası)

        private const val TERMINUS_RADIUS_METERS = 140
        private const val POLYLINE_SNAP_MAX_METERS = 250
        private const val POLYLINE_LOOKAHEAD_METERS = 25
        private const val STALE_PRUNE_MS = 15 * 60 * 1000L
    }

    private data class TrackState(
        var lineKey: String,
        var anchorLat: Double,
        var anchorLng: Double,
        var lastMovedMs: Long,
        var lastSeenMs: Long,
        var lastHeading: Float?,
        var lastRawBearing: Float
    )

    private val lock = Any()
    private val states = HashMap<String, TrackState>()

    @Volatile
    private var activeArrowByKey: Map<String, Float> = emptyMap()

    /**
     * Araç için gösterilecek yön oku açısını [0, 360) döner;
     * araç uzun süredir mola/bekleme halindeyse `null` döner (ok gizlenir).
     */
    fun getArrowBearing(bus: LiveBus): Float? = activeArrowByKey[bus.stableKey]

    fun update(snapshot: TransitSnapshot, nowMs: Long = System.currentTimeMillis()) {
        if (snapshot.allBuses.isEmpty()) {
            activeArrowByKey = emptyMap()
            return
        }

        // Hızlı hat-yön indeksi
        val lineByNormDir = HashMap<String, LineDirectionData>(snapshot.lines.size * 2)
        for (ld in snapshot.lines.values) {
            lineByNormDir["${normalizeTr(ld.line)}_${ld.dir}"] = ld
        }

        val nextArrows = HashMap<String, Float>(snapshot.allBuses.size)

        synchronized(lock) {
            for (bus in snapshot.allBuses) {
                val key = bus.stableKey
                val lineKey = "${normalizeTr(bus.line)}_${bus.dir}"
                val lineData = snapshot.lines["${bus.line}_${bus.dir}"] ?: lineByNormDir[lineKey]
                val atTerminus = isNearTerminus(bus, lineData)
                val idleLimitMs = if (atTerminus) IDLE_HIDE_TERMINUS_MS else IDLE_HIDE_MID_ROUTE_MS
                val hasApiBearing = bus.bearing > 0.5f && bus.bearing <= 360.5f

                val existing = states[key]
                val st = if (existing == null) {
                    val initialHeading = when {
                        hasApiBearing -> normalizeAngle(bus.bearing)
                        atTerminus -> null // Son durakta zaten bearing=0 ile mola veriyor
                        else -> inferRouteHeading(lineData, bus.lat, bus.lng)
                    }
                    TrackState(
                        lineKey = lineKey,
                        anchorLat = bus.lat,
                        anchorLng = bus.lng,
                        lastMovedMs = nowMs,
                        lastSeenMs = nowMs,
                        lastHeading = initialHeading,
                        lastRawBearing = bus.bearing
                    ).also { states[key] = it }
                } else {
                    existing.lastSeenMs = nowMs
                    if (existing.lineKey != lineKey) {
                        existing.lineKey = lineKey
                        if (!hasApiBearing && atTerminus) {
                            existing.lastHeading = null
                        }
                    }

                    val movedMeters = haversineMeters(
                        existing.anchorLat,
                        existing.anchorLng,
                        bus.lat,
                        bus.lng
                    )
                    val bearingWokeUp = existing.lastRawBearing <= 0.5f && hasApiBearing

                    if (movedMeters >= MOVE_THRESHOLD_METERS) {
                        // Araç gerçekten yer değiştirdi -> yönü güncelle, bekleme sayacını sıfırla
                        existing.lastHeading = if (hasApiBearing) {
                            normalizeAngle(bus.bearing)
                        } else {
                            bearingDegrees(existing.anchorLat, existing.anchorLng, bus.lat, bus.lng)
                        }
                        existing.anchorLat = bus.lat
                        existing.anchorLng = bus.lng
                        existing.lastMovedMs = nowMs
                    } else if (bearingWokeUp) {
                        // Duruyorken Kentkart 0'dan geçerli açıya geçti (kalkışa başladı)
                        existing.lastHeading = normalizeAngle(bus.bearing)
                        existing.lastMovedMs = nowMs
                    } else if (existing.lastHeading == null && hasApiBearing && (nowMs - existing.lastMovedMs) < idleLimitMs) {
                        existing.lastHeading = normalizeAngle(bus.bearing)
                    }

                    existing.lastRawBearing = bus.bearing
                    existing
                }

                val heading = st.lastHeading
                if (heading != null && (nowMs - st.lastMovedMs) < idleLimitMs) {
                    nextArrows[key] = heading
                }
            }

            // Uzun süredir görünmeyen eski araç kayıtlarını temizle
            val it = states.entries.iterator()
            while (it.hasNext()) {
                if ((nowMs - it.next().value.lastSeenMs) > STALE_PRUNE_MS) {
                    it.remove()
                }
            }
        }

        activeArrowByKey = nextArrows
    }

    private fun isNearTerminus(bus: LiveBus, lineData: LineDirectionData?): Boolean {
        val stops = lineData?.stops ?: return false
        if (stops.isEmpty()) return false
        val first = stops.first()
        if (haversineMeters(bus.lat, bus.lng, first.lat, first.lng) <= TERMINUS_RADIUS_METERS) {
            return true
        }
        val last = stops.last()
        return haversineMeters(bus.lat, bus.lng, last.lat, last.lng) <= TERMINUS_RADIUS_METERS
    }

    private fun inferRouteHeading(lineData: LineDirectionData?, lat: Double, lng: Double): Float? {
        if (lineData == null) return null
        val pts = lineData.points
        if (pts.size >= 2) {
            var bestIdx = -1
            var bestDist = POLYLINE_SNAP_MAX_METERS
            for (i in pts.indices) {
                val d = haversineMeters(lat, lng, pts[i].lat, pts[i].lng)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestIdx >= 0) {
                var aheadIdx = bestIdx + 1
                while (aheadIdx < pts.size &&
                    haversineMeters(pts[bestIdx].lat, pts[bestIdx].lng, pts[aheadIdx].lat, pts[aheadIdx].lng) < POLYLINE_LOOKAHEAD_METERS
                ) {
                    aheadIdx++
                }
                if (aheadIdx < pts.size) {
                    return bearingDegrees(pts[bestIdx].lat, pts[bestIdx].lng, pts[aheadIdx].lat, pts[aheadIdx].lng)
                }
                var backIdx = bestIdx - 1
                while (backIdx >= 0 &&
                    haversineMeters(pts[backIdx].lat, pts[backIdx].lng, pts[bestIdx].lat, pts[bestIdx].lng) < POLYLINE_LOOKAHEAD_METERS
                ) {
                    backIdx--
                }
                if (backIdx >= 0) {
                    return bearingDegrees(pts[backIdx].lat, pts[backIdx].lng, pts[bestIdx].lat, pts[bestIdx].lng)
                }
            }
        }

        val stops = lineData.stops
        if (stops.size >= 2) {
            var bestIdx = -1
            var bestDist = POLYLINE_SNAP_MAX_METERS
            for (i in stops.indices) {
                val d = haversineMeters(lat, lng, stops[i].lat, stops[i].lng)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            if (bestIdx in 0 until stops.lastIndex) {
                return bearingDegrees(
                    stops[bestIdx].lat,
                    stops[bestIdx].lng,
                    stops[bestIdx + 1].lat,
                    stops[bestIdx + 1].lng
                )
            }
        }
        return null
    }

    private fun normalizeAngle(deg: Float): Float {
        val m = deg % 360f
        return if (m < 0f) m + 360f else m
    }

    private fun bearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lng2 - lng1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val deg = Math.toDegrees(atan2(y, x))
        return (((deg % 360.0) + 360.0) % 360.0).toFloat()
    }
}
