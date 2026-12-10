package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.model.BusStop
import com.canakkale.next.model.LatLngPoint
import com.canakkale.next.model.LineDirectionData
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.RouteMeta
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.cleanRouteLongName
import com.canakkale.next.model.fixRouteColor
import com.canakkale.next.model.normalizeTr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LiveSyncResult(
    val snapshot: TransitSnapshot,
    val geoChanged: Boolean,
    val succeededRoutes: Int,
    val attemptedRoutes: Int
) {
    val hasAnySuccess: Boolean
        get() = succeededRoutes > 0 || attemptedRoutes == 0
}

class KentkartRepository(private val context: Context) {

    companion object {
        private const val REGION_ID = "007" // Çanakkale
        private const val API_BASE = "https://service.kentkart.com/rl1/api/v2.0"
        private const val MAX_CONCURRENCY = 5
    }

    // Kısa keep-alive (30 sn): arka planda Android/operatör NAT'ı tarafından düşürülen ölü soket birikmesini önler
    private val connectionPool = ConnectionPool(8, 30, TimeUnit.SECONDS)

    private val client = OkHttpClient.Builder()
        .connectionPool(connectionPool)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun evictIdleConnections() {
        runCatching { connectionPool.evictAll() }
    }

    private val stateLock = Any()
    private val routesMap = LinkedHashMap<String, RouteMeta>()
    private val stopsMap = LinkedHashMap<String, BusStop>()
    private val linesMap = LinkedHashMap<String, LineDirectionData>()
    private val activeRouteCodes = mutableSetOf<String>()
    private val geoLoadedRoutes = mutableSetOf<String>()

    private var geoLoaded = false
    private var cycleCount = 0

    suspend fun loadBundledGtfs(): TransitSnapshot = withContext(Dispatchers.IO) {
        OsmRouteShapeRepository.ensureLoaded(context)
        try {
            val raw = context.assets.open("static_gtfs.json").bufferedReader().use { it.readText() }
            val root = JSONObject(raw)

            synchronized(stateLock) {
                val routesArr = root.optJSONArray("routes")
                if (routesArr != null) {
                    for (i in 0 until routesArr.length()) {
                        val r = routesArr.getJSONObject(i)
                        val line = r.optString("line").trim()
                        if (line.isEmpty()) continue
                        routesMap[normalizeTr(line)] = RouteMeta(
                            line = line,
                            routeCode = r.optString("routeId"),
                            longName = cleanRouteLongName(r.optString("longName")),
                            colorInt = fixRouteColor(r.optString("color"), line)
                        )
                    }
                }

                val stopsArr = root.optJSONArray("stops")
                if (stopsArr != null) {
                    for (i in 0 until stopsArr.length()) {
                        val s = stopsArr.getJSONObject(i)
                        val id = s.optString("id").trim()
                        if (id.isEmpty()) continue
                        stopsMap[id] = BusStop(
                            id = id,
                            name = s.optString("name").trim(),
                            lat = s.optDouble("lat", 0.0),
                            lng = s.optDouble("lng", 0.0),
                            routes = s.optString("routes").trim()
                        )
                    }
                }

                val linesObj = root.optJSONObject("lines")
                if (linesObj != null) {
                    val keys = linesObj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val l = linesObj.getJSONObject(key)
                        val line = l.optString("line").trim()
                        val dir = l.optString("dir", "0").trim()
                        val pts = mutableListOf<LatLngPoint>()
                        val ptsArr = l.optJSONArray("points")
                        if (ptsArr != null) {
                            for (i in 0 until ptsArr.length()) {
                                val pair = ptsArr.getJSONArray(i)
                                pts.add(LatLngPoint(pair.getDouble(0), pair.getDouble(1)))
                            }
                        }
                        val stopList = mutableListOf<BusStop>()
                        val stopIdsArr = l.optJSONArray("stopIds")
                        if (stopIdsArr != null) {
                            for (i in 0 until stopIdsArr.length()) {
                                stopsMap[stopIdsArr.getString(i)]?.let { stopList.add(it) }
                            }
                        }
                        val bundledOffsets = HashMap<String, Int>()
                        val offObj = l.optJSONObject("stopOffsets")
                        if (offObj != null) {
                            val offKeys = offObj.keys()
                            while (offKeys.hasNext()) {
                                val sid = offKeys.next()
                                val v = offObj.optInt(sid, 0)
                                if (v > 0) bundledOffsets[sid] = v
                            }
                        }
                        val (resolvedPts, hasOsmShape) = OsmRouteShapeRepository.resolveRoutePoints(
                            context = context,
                            line = line,
                            dir = dir,
                            rawPoints = pts,
                            stops = stopList
                        )
                        linesMap[key] = LineDirectionData(
                            key = key,
                            line = line,
                            dir = dir,
                            longName = cleanRouteLongName(l.optString("longName")),
                            headSign = cleanRouteLongName(l.optString("headSign")),
                            colorInt = fixRouteColor(l.optString("color"), line),
                            points = resolvedPts,
                            stops = stopList,
                            buses = emptyList(),
                            time = "",
                            stopOffsetsSec = bundledOffsets,
                            hasOsmShape = hasOsmShape
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Bundled GTFS opsiyonel tohum verisi
        }
        buildSnapshot("")
    }

    suspend fun syncLive(
        forceFullGeo: Boolean = false,
        forceAllRoutes: Boolean = false,
        resetSockets: Boolean = false,
        onProgress: ((done: Int, total: Int, partial: TransitSnapshot) -> Unit)? = null
    ): LiveSyncResult = withContext(Dispatchers.IO) {
        if (resetSockets) {
            runCatching { connectionPool.evictAll() }
        }

        val includeGeo = forceFullGeo || !geoLoaded

        if (includeGeo || routesMap.isEmpty()) {
            fetchRouteList()
        }

        val allRoutes = synchronized(stateLock) { routesMap.values.toList() }
        if (allRoutes.isEmpty()) {
            return@withContext LiveSyncResult(
                snapshot = buildSnapshot(nowTimestamp()),
                geoChanged = false,
                succeededRoutes = 0,
                attemptedRoutes = 1
            )
        }

        val sweepAll = includeGeo || forceAllRoutes || activeRouteCodes.isEmpty() || (cycleCount % 3 == 0)
        val targets = if (sweepAll) {
            allRoutes
        } else {
            val activeCopy = synchronized(stateLock) { activeRouteCodes.toSet() }
            allRoutes.filter { it.line in activeCopy }.ifEmpty { allRoutes }
        }

        val semaphore = Semaphore(MAX_CONCURRENCY)
        var completed = 0
        var succeeded = 0
        var anyGeoUpdated = false
        val progressLock = Any()

        coroutineScope {
            targets.map { route ->
                async {
                    semaphore.withPermit {
                        // Hat bazlı kendi kendini onarma: ilk açılışta zaman aşımına uğrayan bir hattın
                        // durak/güzergâh verisi eksik kaldıysa sonraki taramada otomatik "111000" çeker!
                        val routeNeedsGeo = includeGeo || synchronized(stateLock) {
                            val missingFromLive = route.line !in geoLoadedRoutes
                            val hasEmptyStops = linesMap.values.any { it.line == route.line && it.stops.size < 2 }
                            missingFromLive || hasEmptyStops
                        }
                        val rt = if (routeNeedsGeo) "111000" else "010000"
                        val json = fetchRouteInfo(route.line, rt)
                        if (json != null) {
                            val loadedGeo = mergeRouteInfo(route, json, routeNeedsGeo, sweepAll)
                            synchronized(progressLock) {
                                succeeded++
                                if (loadedGeo) anyGeoUpdated = true
                            }
                        }
                    }
                    val snapForProgress: Pair<Int, TransitSnapshot>? = synchronized(progressLock) {
                        completed++
                        if (includeGeo && succeeded > 0 && (completed % 8 == 0 || completed == targets.size)) {
                            completed to buildSnapshot(nowTimestamp())
                        } else null
                    }
                    if (snapForProgress != null && onProgress != null) {
                        onProgress(snapForProgress.first, targets.size, snapForProgress.second)
                    }
                }
            }.awaitAll()
        }

        if (includeGeo && succeeded > 0) geoLoaded = true
        if (succeeded > 0) cycleCount++

        LiveSyncResult(
            snapshot = buildSnapshot(nowTimestamp()),
            geoChanged = anyGeoUpdated,
            succeededRoutes = succeeded,
            attemptedRoutes = targets.size
        )
    }

    private suspend fun fetchRouteList() {
        val url = "$API_BASE/route/list".toHttpUrl().newBuilder()
            .addQueryParameter("region", REGION_ID)
            .addQueryParameter("lang", "tr")
            .build()

        val json = executeGetJson(url.toString()) ?: return
        val list = json.optJSONArray("routeList") ?: return

        synchronized(stateLock) {
            for (i in 0 until list.length()) {
                val r = list.getJSONObject(i)
                val code = r.optString("displayRouteCode").trim()
                if (code.isEmpty()) continue
                routesMap[normalizeTr(code)] = RouteMeta(
                    line = code,
                    routeCode = r.optString("routeCode"),
                    longName = cleanRouteLongName(r.optString("name")),
                    colorInt = fixRouteColor(r.optString("routeColor"), code)
                )
            }
        }
    }

    private suspend fun fetchRouteInfo(displayRouteCode: String, resultType: String): JSONObject? {
        val url = "$API_BASE/route/info".toHttpUrl().newBuilder()
            .addQueryParameter("region", REGION_ID)
            .addQueryParameter("lang", "tr")
            .addQueryParameter("displayRouteCode", displayRouteCode)
            .addQueryParameter("resultType", resultType)
            .build()

        return executeGetJson(url.toString())
    }

    private suspend fun executeGetJson(url: String): JSONObject? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CanakkaleNext/1.1 (Android)")
            .header("Accept", "application/json")
            .build()

        repeat(2) { attempt ->
            try {
                val body = awaitCallBody(req)
                if (body != null) {
                    return JSONObject(body)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                if (attempt == 0) {
                    // Arka plandan dönüşte ölü soket denk geldiyse havuzu temizleyip yeni soketle hemen tekrar dene
                    runCatching { connectionPool.evictAll() }
                    delay(180)
                }
            }
        }
        return null
    }

    private suspend fun awaitCallBody(req: Request): String? = suspendCancellableCoroutine { cont ->
        val call = client.newCall(req)
        cont.invokeOnCancellation {
            runCatching {
                client.dispatcher.executorService.execute {
                    runCatching { call.cancel() }
                }
            }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) {
                    cont.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            if (cont.isActive) cont.resume(null)
                            return
                        }
                        val body = resp.body?.string()
                        if (cont.isActive) cont.resume(body)
                    }
                } catch (e: Exception) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }
            }
        })
    }

    private fun mergeRouteInfo(meta: RouteMeta, json: JSONObject, includeGeo: Boolean, isFullSweep: Boolean): Boolean {
        val dateTime = json.optJSONObject("result")?.optString("dateTime").orEmpty()
        val pathList = json.optJSONArray("pathList") ?: return false

        var geoSucceededAllDirs = includeGeo && pathList.length() > 0

        synchronized(stateLock) {
            val seenKeys = mutableSetOf<String>()
            var routeBusCount = 0
            val platesByKey = mutableMapOf<String, Set<String>>()

            for (i in 0 until pathList.length()) {
                val p = pathList.getJSONObject(i)
                val dir = p.optString("direction", "0").trim()
                val key = "${meta.line}_$dir"
                seenKeys.add(key)

                val existing = linesMap[key]
                val headSign = cleanRouteLongName(p.optString("headSign"))
                    .ifEmpty { existing?.headSign.orEmpty() }
                    .ifEmpty { meta.longName }

                val stopOffsets = HashMap<String, Int>()
                val stops = if (includeGeo) {
                    val stopsArr = p.optJSONArray("busStopList")
                    if (stopsArr != null && stopsArr.length() > 0) {
                        val list = ArrayList<BusStop>(stopsArr.length())
                        for (j in 0 until stopsArr.length()) {
                            val s = stopsArr.getJSONObject(j)
                            val sid = s.optString("stopId").trim()
                            val lat = s.optString("lat").toDoubleOrNull() ?: continue
                            val lng = s.optString("lng").toDoubleOrNull() ?: continue
                            if (sid.isEmpty()) continue
                            s.optString("arrival_offset").trim().toIntOrNull()?.let { off ->
                                stopOffsets[sid] = off
                            }
                            val stopObj = BusStop(
                                id = sid,
                                name = s.optString("stopName").trim(),
                                lat = lat,
                                lng = lng,
                                routes = s.optString("routes").trim()
                            )
                            list.add(stopObj)
                            val prev = stopsMap[sid]
                            if (prev == null || stopObj.routes.length >= prev.routes.length) {
                                stopsMap[sid] = stopObj
                            }
                        }
                        list
                    } else existing?.stops.orEmpty()
                } else existing?.stops.orEmpty()
                val finalOffsets = if (stopOffsets.isNotEmpty()) stopOffsets else existing?.stopOffsetsSec.orEmpty()

                val (points, hasOsmShape) = if (includeGeo) {
                    val ptsArr = p.optJSONArray("pointList")
                    val rawList = if (ptsArr != null && ptsArr.length() > 0) {
                        val list = ArrayList<LatLngPoint>(ptsArr.length())
                        for (j in 0 until ptsArr.length()) {
                            val pt = ptsArr.getJSONObject(j)
                            val lat = pt.optString("lat").toDoubleOrNull()
                            val lng = pt.optString("lng").toDoubleOrNull()
                            if (lat != null && lng != null) list.add(LatLngPoint(lat, lng))
                        }
                        list
                    } else null
                    when {
                        rawList != null -> OsmRouteShapeRepository.resolveRoutePoints(
                            context = context,
                            line = meta.line,
                            dir = dir,
                            rawPoints = rawList,
                            stops = stops
                        )
                        (existing == null || existing.points.size < 2) && stops.size >= 2 ->
                            OsmRouteShapeRepository.resolveRoutePoints(
                                context = context,
                                line = meta.line,
                                dir = dir,
                                rawPoints = emptyList(),
                                stops = stops
                            )
                        else -> existing?.points.orEmpty() to (existing?.hasOsmShape == true)
                    }
                } else {
                    existing?.points.orEmpty() to (existing?.hasOsmShape == true)
                }

                val localStopNames = stops.associate { it.id to it.name }
                if (includeGeo && stops.size < 2) {
                    geoSucceededAllDirs = false
                }
                val normLine = normalizeTr(meta.line)
                val startStopName = when (normLine) {
                    "C14" -> if (dir == "1") "NUSRAT YURDU" else "ELBİ KYK"
                    "C13" -> if (dir == "1") "NUSRAT YURDU" else "ÇOMÜ DARDANOS"
                    else -> stops.firstOrNull()?.name.orEmpty()
                }
                val endStopName = when (normLine) {
                    "C14" -> if (dir == "1") "ELBİ KYK" else "NUSRAT YURDU"
                    "C13" -> if (dir == "1") "ÇOMÜ DARDANOS" else "NUSRAT YURDU"
                    else -> stops.lastOrNull()?.name.orEmpty()
                }
                val buses = mutableListOf<LiveBus>()
                val plates = mutableSetOf<String>()
                val busArr = p.optJSONArray("busList")
                if (busArr != null) {
                    for (j in 0 until busArr.length()) {
                        val b = busArr.getJSONObject(j)
                        val lat = b.optString("lat").toDoubleOrNull() ?: continue
                        val lng = b.optString("lng").toDoubleOrNull() ?: continue
                        if (lat == 0.0 && lng == 0.0) continue
                        val plate = b.optString("plateNumber").trim()
                        val stopId = b.optString("stopId").trim()
                        val stopName = localStopNames[stopId] ?: stopsMap[stopId]?.name.orEmpty()
                        if (plate.isNotEmpty()) plates.add(plate)

                        buses.add(
                            LiveBus(
                                plate = plate,
                                busId = b.optString("busId").trim(),
                                line = meta.line,
                                dir = dir,
                                headSign = headSign,
                                longName = meta.longName,
                                lat = lat,
                                lng = lng,
                                bearing = b.optString("bearing").toFloatOrNull() ?: 0f,
                                stopId = stopId,
                                stopName = stopName,
                                startStopName = startStopName,
                                endStopName = endStopName,
                                disabledPerson = b.optString("disabledPerson") == "1",
                                ac = b.optString("ac") == "1",
                                bike = b.optString("bike") == "1",
                                capacity = b.optString("busCapacity").trim(),
                                time = dateTime
                            )
                        )
                    }
                }

                linesMap[key] = LineDirectionData(
                    key = key,
                    line = meta.line,
                    dir = dir,
                    longName = meta.longName,
                    headSign = headSign,
                    colorInt = meta.colorInt,
                    points = points,
                    stops = stops,
                    buses = buses,
                    time = dateTime,
                    stopOffsetsSec = finalOffsets,
                    hasOsmShape = hasOsmShape
                )
                routeBusCount += buses.size
                if (plates.isNotEmpty()) platesByKey[key] = plates
            }

            for ((k, data) in linesMap.entries.toList()) {
                if (data.line == meta.line && k !in seenKeys && data.buses.isNotEmpty()) {
                    linesMap[k] = data.copy(buses = emptyList())
                }
            }

            for ((currKey, plates) in platesByKey) {
                for ((otherKey, otherData) in linesMap.entries.toList()) {
                    if (otherKey == currKey || otherData.buses.isEmpty()) continue
                    val filtered = otherData.buses.filter { it.plate.isEmpty() || it.plate !in plates }
                    if (filtered.size != otherData.buses.size) {
                        linesMap[otherKey] = otherData.copy(buses = filtered)
                    }
                }
            }

            if (geoSucceededAllDirs) {
                geoLoadedRoutes.add(meta.line)
            }

            if (routeBusCount > 0) {
                activeRouteCodes.add(meta.line)
            } else if (isFullSweep) {
                activeRouteCodes.remove(meta.line)
            }
        }
        return geoSucceededAllDirs
    }

    private fun buildSnapshot(updated: String): TransitSnapshot = synchronized(stateLock) {
        val allBuses = linesMap.values.flatMap { it.buses }
        TransitSnapshot(
            updated = updated,
            routes = LinkedHashMap(routesMap),
            stops = LinkedHashMap(stopsMap),
            lines = LinkedHashMap(linesMap),
            allBuses = allBuses
        )
    }

    private fun nowTimestamp(): String =
        SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())
}
