package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.R
import com.canakkale.next.model.normalizeTr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class VehicleInfo(
    val brand: String,
    val model: String,
    val year: Int? = null,
    val operator: String = "",
    val badge: String = ""
) {
    val fullModelName: String
        get() = buildString {
            if (year != null && year > 0) append("$year ")
            if (brand.isNotBlank()) append(brand)
            if (model.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(model)
            }
        }.trim()

    val searchText: String
        get() = listOfNotNull(
            year?.toString(),
            brand.takeIf { it.isNotBlank() },
            model.takeIf { it.isNotBlank() },
            operator.takeIf { it.isNotBlank() },
            badge.takeIf { it.isNotBlank() }
        ).joinToString(" ")
}

class FleetDatabase(
    val schemaVersion: Int,
    val updatedAt: String,
    private val exactPlates: Map<String, VehicleInfo>,
    private val canonicalPlates: Map<String, VehicleInfo>,
    private val prefixes: Map<String, VehicleInfo>,
    val displayPlates: List<String> = emptyList()
) {
    companion object {
        val EMPTY = FleetDatabase(0, "", emptyMap(), emptyMap(), emptyMap(), emptyList())
        private val PLATE_PARTS_REGEX = Regex("^(\\d{2})([A-Z]{1,4})0*(\\d+)$")

        fun canonicalPlateKey(normPlate: String): String? {
            val m = PLATE_PARTS_REGEX.matchEntire(normPlate) ?: return null
            return "${m.groupValues[1]}${m.groupValues[2]}${m.groupValues[3]}"
        }
    }

    val entryCount: Int
        get() = exactPlates.size + prefixes.size

    fun lookup(plate: String?): VehicleInfo? {
        val norm = normalizeTr(plate)
        if (norm.isEmpty()) return null
        exactPlates[norm]?.let { return it }

        val match = PLATE_PARTS_REGEX.matchEntire(norm)
        if (match != null) {
            val city = match.groupValues[1]
            val letters = match.groupValues[2]
            val digits = match.groupValues[3]
            canonicalPlates["$city$letters$digits"]?.let { return it }
            prefixes["$city$letters"]?.let { return it }
        }

        for ((pref, info) in prefixes) {
            if (norm.startsWith(pref) && (norm.length == pref.length || norm[pref.length].isDigit())) {
                return info
            }
        }
        return null
    }
}

object FleetRepository {
    private const val CACHE_FILE = "fleet_cache.json"
    private const val PREFS_NAME = "fleet_sync_prefs"
    private const val KEY_ETAG = "etag"
    private const val KEY_LAST_SYNC = "last_sync_ms"
    private const val AUTO_SYNC_COOLDOWN_MS = 15 * 60 * 1000L // 15 dakika

    @Volatile
    private var cached: FleetDatabase = FleetDatabase.EMPTY

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun lookup(plate: String?): VehicleInfo? = cached.lookup(plate)

    fun allPlates(): List<String> = cached.displayPlates

    suspend fun load(context: Context): FleetDatabase = withContext(Dispatchers.IO) {
        if (cached.entryCount > 0) return@withContext cached

        val bundledDb = try {
            val raw = context.assets.open("fleet.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseRoot(JSONObject(raw))
        } catch (_: Exception) {
            FleetDatabase.EMPTY
        }

        val cacheFile = File(context.filesDir, CACHE_FILE)
        val chosen = if (cacheFile.exists()) {
            try {
                val cachedDb = parseRoot(JSONObject(cacheFile.readText(Charsets.UTF_8)))
                if (cachedDb.entryCount > 0 && cachedDb.updatedAt >= bundledDb.updatedAt) {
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

    suspend fun syncFromRemote(context: Context, force: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val url = context.getString(R.string.fleet_remote_url).trim()
            if (url.isBlank() || url.contains("KULLANICI_ADIN")) {
                return@withContext false
            }

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val nowMs = System.currentTimeMillis()
            if (!force) {
                val lastSync = prefs.getLong(KEY_LAST_SYNC, 0L)
                if (nowMs - lastSync < AUTO_SYNC_COOLDOWN_MS) {
                    return@withContext false
                }
            }

            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "CanakkaleNext/1.3 (Android)")

            val savedEtag = prefs.getString(KEY_ETAG, null)
            if (!force && !savedEtag.isNullOrBlank()) {
                reqBuilder.header("If-None-Match", savedEtag)
            }

            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 304) {
                        prefs.edit().putLong(KEY_LAST_SYNC, nowMs).apply()
                        return@withContext false
                    }
                    if (!resp.isSuccessful) return@withContext false

                    val body = resp.body?.string().orEmpty()
                    if (body.isBlank()) return@withContext false

                    val remoteDb = parseRoot(JSONObject(body))
                    if (remoteDb.entryCount <= 0) return@withContext false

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

                    val changed = remoteDb.updatedAt != cached.updatedAt || remoteDb.entryCount != cached.entryCount
                    cached = remoteDb
                    changed
                }
            } catch (_: Exception) {
                false
            }
        }

    private fun parseRoot(root: JSONObject): FleetDatabase {
        val exact = HashMap<String, VehicleInfo>()
        val canonical = HashMap<String, VehicleInfo>()
        val prefixes = HashMap<String, VehicleInfo>()
        val displayPlates = ArrayList<String>()

        val platesObj = root.optJSONObject("plates")
        if (platesObj != null) {
            val keys = platesObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val obj = platesObj.optJSONObject(rawKey) ?: continue
                val info = parseVehicle(obj) ?: continue
                val norm = normalizeTr(rawKey)
                if (norm.isNotEmpty()) {
                    exact[norm] = info
                    FleetDatabase.canonicalPlateKey(norm)?.let { canonical[it] = info }
                    displayPlates.add(rawKey.trim().replace(Regex("[-\\s]+"), " ").uppercase())
                }
            }
        }

        val prefixesObj = root.optJSONObject("prefixes")
        if (prefixesObj != null) {
            val keys = prefixesObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val obj = prefixesObj.optJSONObject(rawKey) ?: continue
                val info = parseVehicle(obj) ?: continue
                val norm = normalizeTr(rawKey)
                if (norm.isNotEmpty()) {
                    prefixes[norm] = info
                }
            }
        }

        return FleetDatabase(
            schemaVersion = root.optInt("schemaVersion", 1),
            updatedAt = root.optString("updatedAt", ""),
            exactPlates = exact,
            canonicalPlates = canonical,
            prefixes = prefixes,
            displayPlates = displayPlates.distinct().sorted()
        )
    }

    private fun parseVehicle(obj: JSONObject): VehicleInfo? {
        val brand = obj.optString("brand", "").trim()
        val model = obj.optString("model", "").trim()
        val yearVal = obj.optInt("year", 0).takeIf { it > 0 }
        val operator = obj.optString("operator", "").trim()
        val badge = obj.optString("badge", "").trim()
        if (brand.isEmpty() && model.isEmpty() && operator.isEmpty()) return null
        return VehicleInfo(
            brand = brand,
            model = model,
            year = yearVal,
            operator = operator,
            badge = badge
        )
    }
}
