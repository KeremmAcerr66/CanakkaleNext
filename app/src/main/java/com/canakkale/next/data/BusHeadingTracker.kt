package com.canakkale.next.data

import com.canakkale.next.model.LatLngPoint
import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.normalizeTr
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Haritadaki otobüs ikonlarının yön oklarını çoklu sinyal füzyonu ile yönetir:
 * 1. Kentkart'ın güzergâh çizgisine (hat + yön) dikey segment izdüşümü yapar;
 *    ters kayıtlı polyline'ları (ör. Ç14 gidiş) durak sırasına göre otomatik düzeltir.
 * 2. Gerçek GPS yer değiştirmesi (>= 8 m) ile yol eksenini çapraz doğrular;
 *    Kentkart API'sinin durakta/yavaşken/dönüşte gönderdiği sapmalı veya yan bakan
 *    `bearing` değerlerini reddederek okun her zaman aracın gittiği yol ve sonraki
 *    durak yönüne bakmasını sağlar.
 * 3. Kentkart'ın son durakta yön (`dir`) geçişini geciktirdiği anlarda karşı şerit
 *    çizgisini kontrol ederek ters yöne dönmüş araçları da doğru açıda gösterir.
 * 4. Uzun süre hareketsiz kalan (son durakta 90 sn, hat ortasında 2,5 dk) araçlarda
 *    yön okunu gizler.
 */
class BusHeadingTracker {

    companion object {
        // Mola/bekleme sayacını sıfırlamak için gerçek hareket eşiği (GPS titremesini yoksayar)
        private const val IDLE_MOVE_THRESHOLD_METERS = 16.0

        // Gerçek sürüş yönünü (GPS açısı) anlık yakalamak için hassas hareket eşiği
        private const val HEADING_MOVE_THRESHOLD_METERS = 8.0
        private const val MAX_VALID_GPS_JUMP_METERS = 1500.0
        private const val FRESH_GPS_WINDOW_MS = 18_000L

        // Aynı noktada hareketsiz kalınca yön okunun kaldırılma süreleri
        private const val IDLE_HIDE_MID_ROUTE_MS = 150_000L  // 2,5 dk (ışık/durak > mola)
        private const val IDLE_HIDE_TERMINUS_MS = 90_000L    // 1,5 dk (ilk/son durak molası)

        private const val TERMINUS_RADIUS_METERS = 140
        private const val TERMINUS_BAY_NO_SNAP_METERS = 75
        private const val ROAD_SNAP_MAX_METERS = 25.0
        private const val ROAD_SNAP_NO_HEADING_MAX_METERS = 20.0
        private const val ON_ROUTE_STRICT_METERS = 28.0
        private const val NEAR_ROUTE_METERS = 75.0
        private const val POLYLINE_SNAP_MAX_METERS = 120.0
        private const val CANDIDATE_TIE_MARGIN_METERS = 22.0
        private const val STOP_ANCHOR_MAX_BUS_DIST_METERS = 350.0
        private const val MIN_SEGMENT_METERS = 0.5
        private const val SHORT_SEGMENT_LOOKAHEAD_METERS = 18.0
        private const val STALE_PRUNE_MS = 15 * 60 * 1000L
    }

    private data class StopAnchor(
        val cumMeters: Double,
        val lat: Double,
        val lng: Double
    )

    private data class PolylineModel(
        val signature: Long,
        val points: List<LatLngPoint>,
        val cumMeters: DoubleArray,
        val stopAnchors: Map<String, StopAnchor>
    )

    private data class RouteSnap(
        val bearing: Float,
        val distMeters: Double,
        val projCumMeters: Double,
        val projLat: Double,
        val projLng: Double
    )

    private data class TrackState(
        var lineKey: String,
        var idleAnchorLat: Double,
        var idleAnchorLng: Double,
        var moveAnchorLat: Double,
        var moveAnchorLng: Double,
        var lastMovedMs: Long,
        var lastSeenMs: Long,
        var lastHeading: Float?,
        var lastRawBearing: Float,
        var lastGpsBearing: Float?,
        var lastGpsMoveMeters: Double,
        var lastGpsMoveMs: Long,
        var lastRouteCum: Double?
    )

    private val lock = Any()
    private val states = HashMap<String, TrackState>()
    private val polylineCache = HashMap<String, PolylineModel>()

    @Volatile
    private var activeArrowByKey: Map<String, Float> = emptyMap()

    @Volatile
    private var displayPosByKey: Map<String, LatLngPoint> = emptyMap()

    /**
     * Araç için gösterilecek yön oku açısını [0, 360) döner;
     * araç uzun süredir mola/bekleme halindeyse `null` döner (ok gizlenir).
     */
    fun getArrowBearing(bus: LiveBus): Float? = activeArrowByKey[bus.stableKey]

    /**
     * Haritada çizim için güzergâha (<= 25m) hizalanmış görsel koordinatı döner;
     * araç güzergâh dışındaysa, sapma/garaj manevrasındaysa veya son durak cebinde bekliyorsa
     * `null` döner (çağıran taraf ham GPS koordinatını korur).
     */
    fun getDisplayPosition(bus: LiveBus): LatLngPoint? = displayPosByKey[bus.stableKey]

    fun update(snapshot: TransitSnapshot, nowMs: Long = System.currentTimeMillis()) {
        if (snapshot.allBuses.isEmpty()) {
            activeArrowByKey = emptyMap()
            displayPosByKey = emptyMap()
            return
        }

        // Hızlı hat-yön indeksi
        val lineByNormDir = HashMap<String, LineDirectionData>(snapshot.lines.size * 2)
        for (ld in snapshot.lines.values) {
            lineByNormDir["${normalizeTr(ld.line)}_${ld.dir}"] = ld
        }

        val nextArrows = HashMap<String, Float>(snapshot.allBuses.size)
        val nextDisplayPos = HashMap<String, LatLngPoint>(snapshot.allBuses.size)

        synchronized(lock) {
            for (bus in snapshot.allBuses) {
                if (!bus.lat.isFinite() || !bus.lng.isFinite()) continue
                val key = bus.stableKey
                val normLine = normalizeTr(bus.line)
                val lineKey = "${normLine}_${bus.dir}"
                val lineData = snapshot.lines["${bus.line}_${bus.dir}"] ?: lineByNormDir[lineKey]
                val otherDir = when (bus.dir) {
                    "0" -> "1"
                    "1" -> "0"
                    else -> null
                }
                val otherLineData = if (otherDir != null) {
                    snapshot.lines["${bus.line}_$otherDir"] ?: lineByNormDir["${normLine}_$otherDir"]
                } else null

                val model = getOrBuildPolylineModel(lineKey, lineData)
                val otherModel = if (otherDir != null) {
                    getOrBuildPolylineModel("${normLine}_$otherDir", otherLineData)
                } else null

                val atTerminus = isNearTerminus(bus, lineData)
                val inTerminusBay = isNearTerminus(bus, lineData, TERMINUS_BAY_NO_SNAP_METERS)
                val idleLimitMs = if (atTerminus) IDLE_HIDE_TERMINUS_MS else IDLE_HIDE_MID_ROUTE_MS
                val rawBearing = if (bus.bearing.isFinite()) bus.bearing else 0f
                val hasApiBearing = rawBearing > 0.5f && rawBearing <= 360.5f
                val apiBearing = if (hasApiBearing) normalizeAngle(rawBearing) else null

                var snapPrimary: RouteSnap? = null
                var snapOther: RouteSnap? = null
                var snapFreshGps: Float? = null

                val existing = states[key]
                val st = if (existing == null) {
                    val primarySnap = snapToRoute(
                        model = model,
                        lat = bus.lat,
                        lng = bus.lng,
                        stopId = bus.stopId,
                        gpsBearing = null,
                        prevHeading = null,
                        apiBearing = apiBearing,
                        prevCum = null
                    )
                    snapPrimary = primarySnap
                    val initialHeading = if (atTerminus && apiBearing == null) {
                        null // İlk açılışta son durakta bearing=0 ile mola veriyor
                    } else {
                        val otherSnap = if (shouldCheckOpposite(primarySnap, null, apiBearing, null)) {
                            snapToRoute(
                                model = otherModel,
                                lat = bus.lat,
                                lng = bus.lng,
                                stopId = null,
                                gpsBearing = null,
                                prevHeading = null,
                                apiBearing = apiBearing,
                                prevCum = null
                            )
                        } else null
                        snapOther = otherSnap
                        resolveHeading(
                            primarySnap = primarySnap,
                            otherSnap = otherSnap,
                            apiBearing = apiBearing,
                            freshGpsBearing = null,
                            gpsMoveMeters = 0.0,
                            prevHeading = null,
                            atTerminus = atTerminus,
                            allowRouteFallback = !atTerminus
                        )
                    }
                    TrackState(
                        lineKey = lineKey,
                        idleAnchorLat = bus.lat,
                        idleAnchorLng = bus.lng,
                        moveAnchorLat = bus.lat,
                        moveAnchorLng = bus.lng,
                        lastMovedMs = nowMs,
                        lastSeenMs = nowMs,
                        lastHeading = initialHeading,
                        lastRawBearing = rawBearing,
                        lastGpsBearing = null,
                        lastGpsMoveMeters = 0.0,
                        lastGpsMoveMs = 0L,
                        lastRouteCum = primarySnap?.projCumMeters
                    ).also { states[key] = it }
                } else {
                    existing.lastSeenMs = nowMs

                    // Hat veya gidiş/dönüş yönü değiştiyse eski yön izini temizle
                    if (existing.lineKey != lineKey) {
                        existing.lineKey = lineKey
                        existing.lastRouteCum = null
                        existing.lastGpsBearing = null
                        existing.lastGpsMoveMeters = 0.0
                        existing.lastGpsMoveMs = 0L
                        existing.moveAnchorLat = bus.lat
                        existing.moveAnchorLng = bus.lng
                        existing.lastHeading = null
                    }

                    // 1) Mola/hareketsizlik sayacı için 16m eşikli kontrol
                    val idleMovedMeters = haversineMeters(
                        existing.idleAnchorLat,
                        existing.idleAnchorLng,
                        bus.lat,
                        bus.lng
                    ).toDouble()
                    val bearingWokeUp = existing.lastRawBearing <= 0.5f && hasApiBearing

                    if (idleMovedMeters >= IDLE_MOVE_THRESHOLD_METERS) {
                        existing.idleAnchorLat = bus.lat
                        existing.idleAnchorLng = bus.lng
                        existing.lastMovedMs = nowMs
                    } else if (bearingWokeUp) {
                        existing.lastMovedMs = nowMs
                    }

                    // 2) Anlık sürüş yönü için 8m eşikli hassas GPS yer değiştirme ölçümü
                    val stepMovedMeters = haversineMeters(
                        existing.moveAnchorLat,
                        existing.moveAnchorLng,
                        bus.lat,
                        bus.lng
                    ).toDouble()
                    var currentTickGpsBearing: Float? = null
                    var currentTickMoveMeters = 0.0
                    if (stepMovedMeters >= HEADING_MOVE_THRESHOLD_METERS) {
                        if (stepMovedMeters <= MAX_VALID_GPS_JUMP_METERS) {
                            val gpsBrg = bearingDegrees(
                                existing.moveAnchorLat,
                                existing.moveAnchorLng,
                                bus.lat,
                                bus.lng
                            )
                            currentTickGpsBearing = gpsBrg
                            currentTickMoveMeters = stepMovedMeters
                            existing.lastGpsBearing = gpsBrg
                            existing.lastGpsMoveMeters = stepMovedMeters
                            existing.lastGpsMoveMs = nowMs
                        }
                        existing.moveAnchorLat = bus.lat
                        existing.moveAnchorLng = bus.lng
                    }

                    val freshGpsBearing = currentTickGpsBearing ?: if (
                        existing.lastGpsBearing != null &&
                        (nowMs - existing.lastGpsMoveMs) <= FRESH_GPS_WINDOW_MS
                    ) existing.lastGpsBearing else null

                    val freshGpsMoveMeters = if (currentTickGpsBearing != null) {
                        currentTickMoveMeters
                    } else if (freshGpsBearing != null) {
                        existing.lastGpsMoveMeters
                    } else 0.0
                    snapFreshGps = freshGpsBearing

                    // 3) Her güncellemede güzergâh segmenti + GPS + API füzyonu ile açıyı doğrula
                    val keepHiddenAtTerminus = existing.lastHeading == null &&
                        atTerminus &&
                        apiBearing == null &&
                        freshGpsBearing == null

                    if (!keepHiddenAtTerminus) {
                        val primarySnap = snapToRoute(
                            model = model,
                            lat = bus.lat,
                            lng = bus.lng,
                            stopId = bus.stopId,
                            gpsBearing = freshGpsBearing,
                            prevHeading = existing.lastHeading,
                            apiBearing = apiBearing,
                            prevCum = existing.lastRouteCum
                        )
                        val otherSnap = if (shouldCheckOpposite(primarySnap, freshGpsBearing, apiBearing, existing.lastHeading)) {
                            snapToRoute(
                                model = otherModel,
                                lat = bus.lat,
                                lng = bus.lng,
                                stopId = null,
                                gpsBearing = freshGpsBearing,
                                prevHeading = existing.lastHeading,
                                apiBearing = apiBearing,
                                prevCum = null
                            )
                        } else null
                        snapPrimary = primarySnap
                        snapOther = otherSnap

                        val resolved = resolveHeading(
                            primarySnap = primarySnap,
                            otherSnap = otherSnap,
                            apiBearing = apiBearing,
                            freshGpsBearing = freshGpsBearing,
                            gpsMoveMeters = freshGpsMoveMeters,
                            prevHeading = existing.lastHeading,
                            atTerminus = atTerminus,
                            allowRouteFallback = !atTerminus || freshGpsBearing != null || hasApiBearing
                        )
                        if (resolved != null) {
                            existing.lastHeading = resolved
                        }
                        if (primarySnap != null && primarySnap.distMeters <= NEAR_ROUTE_METERS) {
                            existing.lastRouteCum = primarySnap.projCumMeters
                        }
                    }

                    existing.lastRawBearing = rawBearing
                    existing
                }

                val heading = st.lastHeading
                if (heading != null && heading.isFinite() && (nowMs - st.lastMovedMs) < idleLimitMs) {
                    nextArrows[key] = normalizeAngle(heading)
                }

                // Haritada görsel yol-oturtma (ham GPS'e dokunmaz; yalnızca doğrulanmış OSM yol
                // çizgisi olan hatlarda çalışır ve son durak bekleme cebinde yığılmayı önler)
                val isStationaryInBay = inTerminusBay &&
                    snapFreshGps == null &&
                    (apiBearing == null || (nowMs - st.lastMovedMs) >= 12_000L)
                if (!isStationaryInBay) {
                    resolveDisplayPoint(
                        primarySnap = snapPrimary,
                        otherSnap = snapOther,
                        primaryHasOsmShape = lineData?.hasOsmShape == true,
                        otherHasOsmShape = otherLineData?.hasOsmShape == true,
                        resolvedHeading = heading,
                        freshGpsBearing = snapFreshGps,
                        apiBearing = apiBearing,
                        atTerminus = atTerminus
                    )?.let { nextDisplayPos[key] = it }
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
        displayPosByKey = nextDisplayPos
    }

    private fun resolveDisplayPoint(
        primarySnap: RouteSnap?,
        otherSnap: RouteSnap?,
        primaryHasOsmShape: Boolean,
        otherHasOsmShape: Boolean,
        resolvedHeading: Float?,
        freshGpsBearing: Float?,
        apiBearing: Float?,
        atTerminus: Boolean
    ): LatLngPoint? {
        val primaryNear = primaryHasOsmShape && primarySnap != null && primarySnap.distMeters <= ROAD_SNAP_MAX_METERS
        val otherNear = otherHasOsmShape && otherSnap != null && otherSnap.distMeters <= ROAD_SNAP_MAX_METERS

        if (primaryNear && primarySnap != null) {
            if (resolvedHeading == null) {
                return if (!atTerminus && primarySnap.distMeters <= ROAD_SNAP_NO_HEADING_MAX_METERS) {
                    LatLngPoint(primarySnap.projLat, primarySnap.projLng)
                } else null
            }
            if (angleDiff(resolvedHeading, primarySnap.bearing) <= 50f) {
                return LatLngPoint(primarySnap.projLat, primarySnap.projLng)
            }
            // Araç karşı şeride döndüyse ve gidiş açısı karşı şerit çizgisiyle örtüşüyorsa karşı şeride oturt
            if (otherNear && otherSnap != null && angleDiff(resolvedHeading, otherSnap.bearing) <= 45f) {
                return LatLngPoint(otherSnap.projLat, otherSnap.projLng)
            }
            // Araç tali sokağa/sapmaya döndüyse zorla yola çekme -> ham GPS'te bırak
            return null
        }

        // Geniş bölünmüş bulvarda Kentkart dir geçişi geciktiyse karşı şerit çizgisine güvenli oturt
        if (otherNear && otherSnap != null &&
            resolvedHeading != null &&
            (freshGpsBearing != null || apiBearing != null) &&
            angleDiff(resolvedHeading, otherSnap.bearing) <= 35f
        ) {
            return LatLngPoint(otherSnap.projLat, otherSnap.projLng)
        }

        return null
    }

    private fun shouldCheckOpposite(
        primarySnap: RouteSnap?,
        freshGpsBearing: Float?,
        apiBearing: Float?,
        prevHeading: Float?
    ): Boolean {
        if (primarySnap == null) return true
        if (primarySnap.distMeters > ROAD_SNAP_MAX_METERS) return true
        if (freshGpsBearing != null && angleDiff(freshGpsBearing, primarySnap.bearing) > 45f) {
            return true
        }
        if (freshGpsBearing == null && apiBearing != null && angleDiff(apiBearing, primarySnap.bearing) > 45f) {
            return true
        }
        if (prevHeading != null && angleDiff(prevHeading, primarySnap.bearing) > 100f) {
            return true
        }
        return false
    }

    /**
     * Çoklu sinyal füzyonu:
     * - Araç güzergâh çizgisinin üstündeyse (<= 28m) yol ekseninden sapan/yan bakan
     *   bozuk API açılarını reddedip yol yönüne (veya karşı şerit kanıtlandıysa karşı şeride) hizalar.
     * - Gerçek GPS yer değiştirmesi virajlarda ve güzergâh dışı manevralarda en güvenilir referanstır.
     */
    private fun resolveHeading(
        primarySnap: RouteSnap?,
        otherSnap: RouteSnap?,
        apiBearing: Float?,
        freshGpsBearing: Float?,
        gpsMoveMeters: Double,
        prevHeading: Float?,
        atTerminus: Boolean,
        allowRouteFallback: Boolean
    ): Float? {
        val onPrimary = primarySnap != null && primarySnap.distMeters <= ON_ROUTE_STRICT_METERS
        val onOther = otherSnap != null && otherSnap.distMeters <= ON_ROUTE_STRICT_METERS

        if (onPrimary && primarySnap != null) {
            val segB = primarySnap.bearing

            if (freshGpsBearing != null) {
                val diffPrimary = angleDiff(freshGpsBearing, segB)
                if (diffPrimary <= 22f) {
                    // Düz yolda GPS zikzağını sıfırlayıp tam yol çizgisine kilitle
                    return segB
                }
                if (diffPrimary <= 48f) {
                    // Gerçek viraj / şerit kavisinde GPS yönünü koru (API de doğruluyorsa ince açı al)
                    if (apiBearing != null &&
                        angleDiff(apiBearing, freshGpsBearing) <= 22f &&
                        angleDiff(apiBearing, segB) <= 45f
                    ) {
                        return apiBearing
                    }
                    return freshGpsBearing
                }

                // Araç Kentkart'ın dir geçişi geciktiği için karşı şeritte gidiyor mu?
                if (onOther && otherSnap != null && gpsMoveMeters >= 12.0) {
                    val diffOther = angleDiff(freshGpsBearing, otherSnap.bearing)
                    if (diffOther <= 25f) {
                        return otherSnap.bearing
                    }
                    if (diffOther <= 48f) {
                        return freshGpsBearing
                    }
                }

                // Gerçekten yan sokağa / garaja dönüş (>= 22m net yer değiştirme)
                if (gpsMoveMeters >= 22.0) {
                    return freshGpsBearing
                }

                // Kısa GPS sıçraması / durağa yanaşma: mevcut yol yönünü koru
                if (prevHeading != null && onOther && otherSnap != null &&
                    angleDiff(prevHeading, otherSnap.bearing) <= 25f
                ) {
                    return otherSnap.bearing
                }
                return segB
            }

            // Araç durakta veya yavaş (henüz taze GPS hareketi yok):
            // 1) Daha önce karşı şeritte gittiği gözlemlendiyse yönünü bozma
            if (prevHeading != null && onOther && otherSnap != null &&
                angleDiff(prevHeading, otherSnap.bearing) <= 25f &&
                angleDiff(prevHeading, segB) > 100f
            ) {
                return otherSnap.bearing
            }

            // 2) API açısı kendi yönümüzle uyumluysa yol çizgisine temiz hizala
            if (apiBearing != null && angleDiff(apiBearing, segB) <= 30f) {
                return if (primarySnap.distMeters <= 18.0) segB else apiBearing
            }

            // 3) Kentkart'ın dir geçişi geciktiyse (ör. son durakta/karşı şeritte dönmüş araç):
            //    API açısı tam karşı yön çizgisiyle (<= 20°) örtüşüyorsa karşı şerit yönünü kullan
            if (apiBearing != null && onOther && otherSnap != null &&
                angleDiff(apiBearing, otherSnap.bearing) <= 20f &&
                angleDiff(otherSnap.bearing, segB) >= 120f
            ) {
                return otherSnap.bearing
            }

            // 4) API açısı 0 veya yoldan/binalara doğru sapmışsa (ör. 55. Sokak'ta kuzeye bakan ok):
            //    KESİN OLARAK güzergâh segment yönüne (bir sonraki durağa doğru) düzelt!
            return if (allowRouteFallback) segB else prevHeading
        }

        // Araç güzergâh çizgisinin dışındaysa (> 28m: kavşak, sapma, tali yol veya eksik çizgi)
        if (freshGpsBearing != null) {
            if (onOther && otherSnap != null && angleDiff(freshGpsBearing, otherSnap.bearing) <= 22f) {
                return otherSnap.bearing
            }
            if (apiBearing != null && angleDiff(apiBearing, freshGpsBearing) <= 35f) {
                return apiBearing
            }
            return freshGpsBearing
        }

        if (primarySnap != null && primarySnap.distMeters <= NEAR_ROUTE_METERS) {
            if (apiBearing != null && angleDiff(apiBearing, primarySnap.bearing) <= 50f) {
                return apiBearing
            }
            if (prevHeading != null && angleDiff(prevHeading, primarySnap.bearing) <= 50f) {
                return prevHeading
            }
            if (!atTerminus) {
                return primarySnap.bearing
            }
        }

        if (prevHeading != null) return prevHeading
        if (apiBearing != null) return apiBearing
        return if (!atTerminus) primarySnap?.bearing else null
    }

    private fun getOrBuildPolylineModel(lineKey: String, lineData: LineDirectionData?): PolylineModel? {
        if (lineData == null || lineData.points.size < 2) return null
        val rawPts = lineData.points
        val first = rawPts.first()
        val last = rawPts.last()
        val sig = (rawPts.size.toLong() shl 32) xor
            (lineData.stops.size.toLong() shl 16) xor
            (if (lineData.hasOsmShape) (1L shl 62) else 0L) xor
            first.lat.toBits() xor
            last.lng.toBits()

        val cached = polylineCache[lineKey]
        if (cached != null && cached.signature == sig) return cached

        // Gömülü OSM güzergâhları zaten baştan sona ileri yönlüdür; yalnızca ham Kentkart
        // pointList'inde (ör. Ç14 gidiş) ters kayıt varsa durak sırasına göre otomatik düzelt.
        val orientedPts = if (!lineData.hasOsmShape && isPolylineReversed(rawPts, lineData)) {
            rawPts.asReversed()
        } else {
            rawPts
        }

        val cum = DoubleArray(orientedPts.size)
        var acc = 0.0
        for (i in 0 until orientedPts.lastIndex) {
            acc += exactMeters(
                orientedPts[i].lat,
                orientedPts[i].lng,
                orientedPts[i + 1].lat,
                orientedPts[i + 1].lng
            )
            cum[i + 1] = acc
        }

        val stopAnchors = HashMap<String, StopAnchor>(lineData.stops.size)
        for (s in lineData.stops) {
            if (s.id.isBlank()) continue
            var bestD = Double.MAX_VALUE
            var bestCum = -1.0
            for (i in 0 until orientedPts.lastIndex) {
                val segLen = cum[i + 1] - cum[i]
                if (segLen < MIN_SEGMENT_METERS) continue
                val proj = projectPointToSegment(
                    s.lat, s.lng,
                    orientedPts[i].lat, orientedPts[i].lng,
                    orientedPts[i + 1].lat, orientedPts[i + 1].lng
                )
                if (proj.distMeters < bestD) {
                    bestD = proj.distMeters
                    bestCum = cum[i] + proj.t * segLen
                }
            }
            if (bestD <= POLYLINE_SNAP_MAX_METERS && bestCum >= 0.0) {
                stopAnchors[s.id] = StopAnchor(bestCum, s.lat, s.lng)
            }
        }

        return PolylineModel(sig, orientedPts, cum, stopAnchors).also {
            polylineCache[lineKey] = it
        }
    }

    private fun isPolylineReversed(pts: List<LatLngPoint>, lineData: LineDirectionData): Boolean {
        val stops = lineData.stops
        if (stops.size < 2 || pts.size < 2) return false
        var prevIdx = -1
        var inc = 0
        var dec = 0
        for (s in stops) {
            var bestIdx = 0
            var bestD = Int.MAX_VALUE
            for (i in pts.indices) {
                val d = haversineMeters(s.lat, s.lng, pts[i].lat, pts[i].lng)
                if (d < bestD) {
                    bestD = d
                    bestIdx = i
                }
            }
            if (prevIdx >= 0) {
                if (bestIdx >= prevIdx) inc++ else dec++
            }
            prevIdx = bestIdx
        }
        return dec > inc
    }

    private fun exactMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val mLat = 111_320.0
        val mLng = 111_320.0 * cos(Math.toRadians((lat1 + lat2) * 0.5))
        return hypot((lng2 - lng1) * mLng, (lat2 - lat1) * mLat)
    }

    private data class SegProj(val distMeters: Double, val t: Double)

    private fun projectPointToSegment(
        lat: Double,
        lng: Double,
        aLat: Double,
        aLng: Double,
        bLat: Double,
        bLng: Double
    ): SegProj {
        val mLat = 111_320.0
        val mLng = 111_320.0 * cos(Math.toRadians(lat))
        val ax = (aLng - lng) * mLng
        val ay = (aLat - lat) * mLat
        val bx = (bLng - lng) * mLng
        val by = (bLat - lat) * mLat
        val vx = bx - ax
        val vy = by - ay
        val len2 = vx * vx + vy * vy
        if (len2 < 1e-6) {
            return SegProj(hypot(ax, ay), 0.0)
        }
        val t = (-(ax * vx + ay * vy) / len2).coerceIn(0.0, 1.0)
        val px = ax + t * vx
        val py = ay + t * vy
        return SegProj(hypot(px, py), t)
    }

    private fun segmentTangentBearing(
        pts: List<LatLngPoint>,
        cum: DoubleArray,
        segIdx: Int,
        t: Double
    ): Float {
        val segLen = cum[segIdx + 1] - cum[segIdx]
        if (segLen >= 15.0) {
            return bearingDegrees(
                pts[segIdx].lat, pts[segIdx].lng,
                pts[segIdx + 1].lat, pts[segIdx + 1].lng
            )
        }
        val startLat = pts[segIdx].lat + t * (pts[segIdx + 1].lat - pts[segIdx].lat)
        val startLng = pts[segIdx].lng + t * (pts[segIdx + 1].lng - pts[segIdx].lng)
        var j = segIdx + 1
        while (j < pts.lastIndex &&
            haversineMeters(startLat, startLng, pts[j].lat, pts[j].lng) < SHORT_SEGMENT_LOOKAHEAD_METERS
        ) {
            j++
        }
        if (haversineMeters(startLat, startLng, pts[j].lat, pts[j].lng) >= 4) {
            return bearingDegrees(startLat, startLng, pts[j].lat, pts[j].lng)
        }
        var k = segIdx
        while (k > 0 &&
            haversineMeters(pts[k].lat, pts[k].lng, startLat, startLng) < SHORT_SEGMENT_LOOKAHEAD_METERS
        ) {
            k--
        }
        if (haversineMeters(pts[k].lat, pts[k].lng, startLat, startLng) >= 4) {
            return bearingDegrees(pts[k].lat, pts[k].lng, startLat, startLng)
        }
        return bearingDegrees(
            pts[segIdx].lat, pts[segIdx].lng,
            pts[segIdx + 1].lat, pts[segIdx + 1].lng
        )
    }

    private fun snapToRoute(
        model: PolylineModel?,
        lat: Double,
        lng: Double,
        stopId: String?,
        gpsBearing: Float?,
        prevHeading: Float?,
        apiBearing: Float?,
        prevCum: Double?
    ): RouteSnap? {
        if (model == null) return null
        val pts = model.points
        val cum = model.cumMeters

        var minDist = Double.MAX_VALUE
        val candidates = ArrayList<RouteSnap>(6)
        for (i in 0 until pts.lastIndex) {
            val segLen = cum[i + 1] - cum[i]
            if (segLen < MIN_SEGMENT_METERS) continue
            val proj = projectPointToSegment(
                lat, lng,
                pts[i].lat, pts[i].lng,
                pts[i + 1].lat, pts[i + 1].lng
            )
            if (proj.distMeters <= POLYLINE_SNAP_MAX_METERS) {
                if (proj.distMeters < minDist) minDist = proj.distMeters
                val brg = segmentTangentBearing(pts, cum, i, proj.t)
                val projLat = pts[i].lat + proj.t * (pts[i + 1].lat - pts[i].lat)
                val projLng = pts[i].lng + proj.t * (pts[i + 1].lng - pts[i].lng)
                candidates.add(RouteSnap(brg, proj.distMeters, cum[i] + proj.t * segLen, projLat, projLng))
            }
        }
        if (candidates.isEmpty()) return null

        // Durak kodu yalnızca araç o durağa gerçekten yakınsa (<= 350m) referans alınır
        val stopAnchor = if (!stopId.isNullOrBlank()) {
            model.stopAnchors[stopId]?.takeIf {
                haversineMeters(lat, lng, it.lat, it.lng) <= STOP_ANCHOR_MAX_BUS_DIST_METERS
            }
        } else null

        val maxAcceptableDist = minDist + CANDIDATE_TIE_MARGIN_METERS
        var best: RouteSnap? = null
        var bestScore = Double.MAX_VALUE

        for (c in candidates) {
            if (c.distMeters > maxAcceptableDist) continue
            var score = c.distMeters

            if (prevCum != null) {
                val delta = c.projCumMeters - prevCum
                if (delta in -30.0..900.0) {
                    score -= 10.0
                } else if (abs(delta) > 1200.0) {
                    score += 25.0
                }
            }

            if (stopAnchor != null) {
                score += min(abs(c.projCumMeters - stopAnchor.cumMeters), 800.0) * 0.035
            }

            when {
                gpsBearing != null -> score += (angleDiff(c.bearing, gpsBearing) / 180.0) * 65.0
                prevHeading != null -> score += (angleDiff(c.bearing, prevHeading) / 180.0) * 32.0
                apiBearing != null -> score += (angleDiff(c.bearing, apiBearing) / 180.0) * 24.0
            }

            if (score < bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    private fun isNearTerminus(
        bus: LiveBus,
        lineData: LineDirectionData?,
        radiusMeters: Int = TERMINUS_RADIUS_METERS
    ): Boolean {
        val stops = lineData?.stops ?: return false
        if (stops.isEmpty()) return false
        val first = stops.first()
        if (haversineMeters(bus.lat, bus.lng, first.lat, first.lng) <= radiusMeters) {
            return true
        }
        val last = stops.last()
        return haversineMeters(bus.lat, bus.lng, last.lat, last.lng) <= radiusMeters
    }

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(normalizeAngle(a) - normalizeAngle(b))
        return if (d > 180f) 360f - d else d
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
