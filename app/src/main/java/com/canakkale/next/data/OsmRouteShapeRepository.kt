package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.model.BusStop
import com.canakkale.next.model.LatLngPoint
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.normalizeTr
import org.json.JSONObject
import kotlin.math.min

/**
 * OpenStreetMap (Valhalla bus map-matching) üzerinden ön-üretilmiş yol-oturmalı hat güzergâhlarını
 * (`assets/osm_route_shapes.json`) yükler ve canlı Kentkart verisiyle güvenli biçimde eşleştirir.
 *
 * Güvenlik koruması:
 * - Gömülü OSM güzergâhının başlangıç/bitiş noktaları canlı Kentkart durakları veya ham çizgisiyle
 *   <= 550 m içinde örtüşmüyorsa (ör. belediye hattı kökten değiştirdiyse) otomatik olarak canlı
 *   Kentkart çizgisine geri döner (`hasOsmShape = false`).
 */
object OsmRouteShapeRepository {

    private const val ASSET_NAME = "osm_route_shapes.json"
    private const val MAX_ENDPOINT_DRIFT_METERS = 550

    private val loadLock = Any()

    @Volatile
    private var loaded = false

    @Volatile
    private var shapesByKey: Map<String, List<LatLngPoint>> = emptyMap()

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            val parsed = HashMap<String, List<LatLngPoint>>(72)
            try {
                val raw = context.applicationContext.assets.open(ASSET_NAME)
                    .bufferedReader()
                    .use { it.readText() }
                val root = JSONObject(raw)
                val shapesObj = root.optJSONObject("shapes")
                if (shapesObj != null) {
                    val keys = shapesObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val item = shapesObj.optJSONObject(key) ?: continue
                        val poly6 = item.optString("poly6", "")
                        if (poly6.isEmpty()) continue
                        val pts = decodePolyline6(poly6)
                        if (pts.size >= 2 && isValidCanakkalePolyline(pts)) {
                            parsed[key] = pts
                        }
                    }
                }
            } catch (_: Exception) {
                // Varlık eksik/bozuksa uygulama canlı Kentkart çizgisiyle sorunsuz devam eder
            }
            shapesByKey = parsed
            loaded = true
        }
    }

    /**
     * Hat + yön için yol-oturmalı OSM güzergâhını döner; güzergâh bulunamazsa veya canlı
     * Kentkart uç noktalarıyla örtüşmezse ham Kentkart çizgisine güvenli geri dönüş yapar.
     */
    fun resolveRoutePoints(
        context: Context,
        line: String,
        dir: String,
        rawPoints: List<LatLngPoint>,
        stops: List<BusStop>
    ): Pair<List<LatLngPoint>, Boolean> {
        ensureLoaded(context)
        val key = "${normalizeTr(line)}_${dir.trim()}"
        val osmPts = shapesByKey[key]
        if (osmPts == null || osmPts.size < 2) {
            return rawPoints to false
        }
        if (!endpointsStillAlign(osmPts, rawPoints, stops)) {
            return rawPoints to false
        }
        return osmPts to true
    }

    private fun endpointsStillAlign(
        osmPts: List<LatLngPoint>,
        rawPoints: List<LatLngPoint>,
        stops: List<BusStop>
    ): Boolean {
        if (rawPoints.isEmpty() && stops.isEmpty()) return true
        val sPt = osmPts.first()
        val ePt = osmPts.last()

        if (rawPoints.size >= 2) {
            val rf = rawPoints.first()
            val rl = rawPoints.last()
            val rawForwardOk =
                haversineMeters(sPt.lat, sPt.lng, rf.lat, rf.lng) <= MAX_ENDPOINT_DRIFT_METERS &&
                    haversineMeters(ePt.lat, ePt.lng, rl.lat, rl.lng) <= MAX_ENDPOINT_DRIFT_METERS
            if (rawForwardOk) return true

            // Bazı hatlarda (ör. Ç14 gidiş) Kentkart ham pointList'i sondan başa gönderebiliyor
            val rawReverseOk =
                haversineMeters(sPt.lat, sPt.lng, rl.lat, rl.lng) <= MAX_ENDPOINT_DRIFT_METERS &&
                    haversineMeters(ePt.lat, ePt.lng, rf.lat, rf.lng) <= MAX_ENDPOINT_DRIFT_METERS
            if (rawReverseOk) return true
        }

        if (stops.size >= 2) {
            val sf = stops.first()
            val sl = stops.last()
            val stopsOk =
                haversineMeters(sPt.lat, sPt.lng, sf.lat, sf.lng) <= MAX_ENDPOINT_DRIFT_METERS &&
                    haversineMeters(ePt.lat, ePt.lng, sl.lat, sl.lng) <= MAX_ENDPOINT_DRIFT_METERS
            if (stopsOk) return true
        }

        // Karma ileri eşleşme: bir uç durakla, diğer uç ham çizgiyle örtüşüyorsa (ör. tek ucu uzatılmış/bozuk hatlar)
        val startMin = min(
            if (stops.isNotEmpty()) haversineMeters(sPt.lat, sPt.lng, stops.first().lat, stops.first().lng) else Int.MAX_VALUE,
            if (rawPoints.isNotEmpty()) haversineMeters(sPt.lat, sPt.lng, rawPoints.first().lat, rawPoints.first().lng) else Int.MAX_VALUE
        )
        val endMin = min(
            if (stops.isNotEmpty()) haversineMeters(ePt.lat, ePt.lng, stops.last().lat, stops.last().lng) else Int.MAX_VALUE,
            if (rawPoints.isNotEmpty()) haversineMeters(ePt.lat, ePt.lng, rawPoints.last().lat, rawPoints.last().lng) else Int.MAX_VALUE
        )
        return startMin <= MAX_ENDPOINT_DRIFT_METERS && endMin <= MAX_ENDPOINT_DRIFT_METERS
    }

    private fun isValidCanakkalePolyline(pts: List<LatLngPoint>): Boolean {
        for (p in pts) {
            if (!p.lat.isFinite() || !p.lng.isFinite()) return false
            if (p.lat !in 38.0..43.0 || p.lng !in 24.0..29.0) return false
        }
        return true
    }

    internal fun decodePolyline6(encoded: String): List<LatLngPoint> {
        val n = encoded.length
        if (n == 0) return emptyList()
        val out = ArrayList<LatLngPoint>((n / 4).coerceAtLeast(8))
        var index = 0
        var lat = 0L
        var lng = 0L

        while (index < n) {
            var shift = 0
            var result = 0L
            var terminated = false
            while (index < n) {
                if (shift > 60) return emptyList()
                val b = encoded[index++].code - 63
                if (b < 0) return emptyList()
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
                if (b < 0x20) {
                    terminated = true
                    break
                }
            }
            if (!terminated) return emptyList()
            val dLat = if ((result and 1L) != 0L) (result ushr 1).inv() else (result ushr 1)
            lat += dLat

            shift = 0
            result = 0L
            terminated = false
            while (index < n) {
                if (shift > 60) return emptyList()
                val b = encoded[index++].code - 63
                if (b < 0) return emptyList()
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
                if (b < 0x20) {
                    terminated = true
                    break
                }
            }
            if (!terminated) return emptyList()
            val dLng = if ((result and 1L) != 0L) (result ushr 1).inv() else (result ushr 1)
            lng += dLng

            out.add(LatLngPoint(lat / 1e6, lng / 1e6))
        }
        return out
    }
}
