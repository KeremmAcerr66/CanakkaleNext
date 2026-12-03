package com.canakkale.next

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.canakkale.next.data.BusHeadingTracker
import com.canakkale.next.data.DisplayBusState
import com.canakkale.next.data.DosyaEstimator
import com.canakkale.next.data.FleetRepository
import com.canakkale.next.data.GarageRepository
import com.canakkale.next.data.KentkartRepository
import com.canakkale.next.data.TripHistoryRepository
import com.canakkale.next.databinding.ActivityMainBinding
import com.canakkale.next.databinding.SheetBusDetailBinding
import com.canakkale.next.databinding.SheetLinesBinding
import com.canakkale.next.databinding.SheetStopDetailBinding
import com.canakkale.next.model.BusStop
import com.canakkale.next.model.LineListRow
import com.canakkale.next.model.LiveBus
import com.canakkale.next.model.SearchResultItem
import com.canakkale.next.model.TR_LOCALE
import com.canakkale.next.model.TimetableDatabase
import com.canakkale.next.model.TimetableRepository
import com.canakkale.next.model.TimetableSyncResult
import com.canakkale.next.model.TransitSnapshot
import com.canakkale.next.model.badgeTextColorFor
import com.canakkale.next.model.colorToHex
import com.canakkale.next.model.findApproachingBuses
import com.canakkale.next.model.fixRouteColor
import com.canakkale.next.model.formatKentkartTime
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.model.remainingStopsToTerminus
import com.canakkale.next.model.resolveDirectionDestination
import com.canakkale.next.ui.LineListAdapter
import com.canakkale.next.ui.MarkerFactory
import com.canakkale.next.ui.SearchAdapter
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    companion object {
        private val CANAKKALE_CENTER = LatLng(40.1467, 26.4086)

        // Kamera sınırları (harita Çanakkale bölgesine odaklı kalır)
        private val CANAKKALE_CAMERA_BOUNDS = LatLngBounds.Builder()
            .include(LatLng(39.96, 26.20))
            .include(LatLng(40.28, 26.62))
            .build()

        // İlk açılışta cihaza kalıcı indirilecek Çanakkale vektör harita alanı (~2-4 MB)
        private val CANAKKALE_OFFLINE_BOUNDS = LatLngBounds.Builder()
            .include(LatLng(40.02, 26.28))
            .include(LatLng(40.23, 26.55))
            .build()

        // Saf OpenStreetMap verisi kullanan ücretsiz vektör stil (API anahtarı gerektirmez)
        private const val OSM_VECTOR_STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"
        private const val OFFLINE_REGION_KEY = "canakkale_osm_v1"
        private const val POLL_INTERVAL_MS = 6500L
        private const val HIGHLIGHT_DURATION_MS = 4500L

        // MapLibre kaynak ve katman kimlikleri
        private const val SRC_ROUTES = "routes-source"
        private const val SRC_STOPS = "stops-source"
        private const val SRC_BUSES = "buses-source"
        private const val SRC_GARAGE_BUSES = "garage-buses-source"
        private const val SRC_HIGHLIGHT_BUS = "highlight-bus-source"

        private const val LYR_ROUTES_SOLID = "routes-solid-layer"
        private const val LYR_ROUTES_DASHED = "routes-dashed-layer"
        private const val LYR_STOPS = "stops-layer"
        private const val LYR_GARAGE_BUSES = "garage-buses-layer"
        private const val LYR_GARAGE_CLUSTERS = "garage-clusters-layer"
        private const val LYR_GARAGE_CLUSTER_COUNT = "garage-cluster-count-layer"
        private const val LYR_BUS_ARROWS = "bus-arrows-layer"
        private const val LYR_BUSES = "buses-layer"
        private const val LYR_CLUSTERS = "bus-clusters-layer"
        private const val LYR_CLUSTER_COUNT = "bus-cluster-count-layer"
        private const val LYR_HL_ARROW = "hl-bus-arrow-layer"
        private const val LYR_HL_BUS = "hl-bus-layer"

        private const val ICON_ARROW = "bus-arrow-icon"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: KentkartRepository
    private lateinit var dosyaEstimator: DosyaEstimator
    private val headingTracker = BusHeadingTracker()
    private lateinit var markerFactory: MarkerFactory
    private lateinit var searchAdapter: SearchAdapter
    private var timetableDb: TimetableDatabase? = null

    private var mapLibreMap: MapLibreMap? = null
    private var mapStyle: Style? = null
    private var layersReady = false
    private val registeredRouteIcons = HashSet<String>()

    // Uygulama durumu
    private var snapshot = TransitSnapshot("", emptyMap(), emptyMap(), emptyMap(), emptyList())
    private var displayBusState = DisplayBusState(emptyList(), 0, 0)
    private var busByStableKey: Map<String, LiveBus> = emptyMap()
    private val selectedLines = LinkedHashSet<String>()
    private var selectedDir = "all" // "all" | "0" | "1"
    private var showStops = true
    private var activeOnlyInSheet = false
    private var lineFilterQuery = ""
    private var followedPlateNorm: String? = null
    private var highlightedPlateNorm: String? = null
    private var currentSearchResults: List<SearchResultItem> = emptyList()

    private var pollingJob: Job? = null
    private var highlightClearJob: Job? = null
    private var isSyncing = false
    private var openLinesAdapter: LineListAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // MapLibre.getInstance(this) MUTLAKA HttpRequestUtil.setOkHttpClient ve setContentView'dan ÖNCE çağrılmalıdır
        MapLibre.getInstance(this)

        // OpenFreeMap kullanım politikasına uygun User-Agent ve paralel istek sınırı (max 4)
        val tileDispatcher = Dispatcher().apply { maxRequestsPerHost = 4 }
        val mapHttpClient = OkHttpClient.Builder()
            .dispatcher(tileDispatcher)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", "CanakkaleNext/1.1 (Android)")
                    .build()
                chain.proceed(req)
            }
            .build()
        HttpRequestUtil.setOkHttpClient(mapHttpClient)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.mapView.onCreate(savedInstanceState)

        repository = KentkartRepository(applicationContext)
        dosyaEstimator = DosyaEstimator(applicationContext)
        markerFactory = MarkerFactory(this)

        setupMap()
        setupSearch()
        setupControls()
        setupDrawer()

        // Önce gömülü GTFS, filo ve sefer saatleri verisini anında yükle, ardından canlı veriyi başlat
        lifecycleScope.launch {
            FleetRepository.load(applicationContext)
            timetableDb = TimetableRepository.load(applicationContext)
            snapshot = repository.loadBundledGtfs()
            rebuildBusIndex()
            updateHeaderAndChips()
            pushRoutesAndStopsToGpu()
            binding.tvStatus.text = "Canlı veriler çekiliyor..."
            triggerSync(forceFullGeo = true, forceAllRoutes = true)
        }
        lifecycleScope.launch {
            FleetRepository.syncFromRemote(applicationContext)
            val ttSync = TimetableRepository.syncFromRemote(applicationContext)
            if (ttSync is TimetableSyncResult.Updated) {
                timetableDb = ttSync.database
                withContext(Dispatchers.Default) {
                    dosyaEstimator.update(snapshot, timetableDb)
                }
            }
            val garageUpdated = GarageRepository.syncRemoteIfNeeded(applicationContext, timetableDb)
            if (garageUpdated) {
                refreshDisplayBusesFromSnapshot()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        binding.navigationView.setCheckedItem(R.id.nav_map)
        startPolling()
    }

    override fun onPause() {
        super.onPause()
        pollingJob?.cancel()
        binding.mapView.onPause()
    }

    override fun onStop() {
        super.onStop()
        binding.mapView.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.mapView.onSaveInstanceState(outState)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        binding.mapView.onLowMemory()
    }

    override fun onDestroy() {
        super.onDestroy()
        binding.mapView.onDestroy()
    }

    // =========================================================================
    // MAPLIBRE GPU HARİTA & ÇANAKKALE OFFLINE ÖNBELLEK
    // =========================================================================
    private fun setupMap() {
        binding.mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setMinZoomPreference(10.5)
            map.setMaxZoomPreference(19.0)
            map.setLatLngBoundsForCameraTarget(CANAKKALE_CAMERA_BOUNDS)
            map.uiSettings.apply {
                isTiltGesturesEnabled = false
                isRotateGesturesEnabled = false
                isCompassEnabled = false
                isLogoEnabled = false
                isAttributionEnabled = false
            }
            map.cameraPosition = CameraPosition.Builder()
                .target(CANAKKALE_CENTER)
                .zoom(13.2)
                .build()

            map.setStyle(Style.Builder().fromUri(OSM_VECTOR_STYLE_URL)) { style ->
                mapStyle = style
                setupGpuLayers(style)
                ensureCanakkaleOfflineCache()
            }

            map.addOnMapClickListener { latLng ->
                handleMapTap(map, latLng)
            }
        }
    }

    private fun setupGpuLayers(style: Style) {
        registeredRouteIcons.clear()
        style.addImage(ICON_ARROW, markerFactory.createDirectionArrowBitmap())

        // 1. GeoJSON Kaynakları
        style.addSource(GeoJsonSource(SRC_ROUTES))
        style.addSource(GeoJsonSource(SRC_STOPS))
        style.addSource(
            GeoJsonSource(
                SRC_BUSES,
                GeoJsonOptions()
                    .withCluster(true)
                    .withClusterMaxZoom(13) // Zoom >= 14 olduğunda tüm araçlar ayrı ayrı hat koduyla görünür
                    .withClusterRadius(42)
            )
        )
        style.addSource(
            GeoJsonSource(
                SRC_GARAGE_BUSES,
                GeoJsonOptions()
                    .withCluster(true)
                    .withClusterMaxZoom(14)
                    .withClusterRadius(46)
            )
        )
        style.addSource(GeoJsonSource(SRC_HIGHLIGHT_BUS))

        // 2. Güzergâh Çizgileri (GPU LineLayer)
        style.addLayer(
            LineLayer(LYR_ROUTES_SOLID, SRC_ROUTES)
                .withFilter(Expression.eq(Expression.get("dir"), Expression.literal("0")))
                .withProperties(
                    PropertyFactory.lineColor(Expression.get("color")),
                    PropertyFactory.lineWidth(4.5f),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    PropertyFactory.lineOpacity(0.88f)
                )
        )
        style.addLayer(
            LineLayer(LYR_ROUTES_DASHED, SRC_ROUTES)
                .withFilter(Expression.eq(Expression.get("dir"), Expression.literal("1")))
                .withProperties(
                    PropertyFactory.lineColor(Expression.get("color")),
                    PropertyFactory.lineWidth(4.0f),
                    PropertyFactory.lineDasharray(arrayOf(2.5f, 2.0f)),
                    PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                    PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                    PropertyFactory.lineOpacity(0.85f)
                )
        )

        // 3. Duraklar Katmanı (Tek GPU CircleLayer -> 0 ms aç/kapa!)
        style.addLayer(
            CircleLayer(LYR_STOPS, SRC_STOPS)
                .withProperties(
                    PropertyFactory.visibility(if (showStops) Property.VISIBLE else Property.NONE),
                    PropertyFactory.circleColor(Expression.get("color")),
                    PropertyFactory.circleStrokeColor("#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(1.5f),
                    PropertyFactory.circleRadius(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(10.5, 2.6f),
                            Expression.stop(13.5, 4.3f),
                            Expression.stop(16.5, 6.2f)
                        )
                    )
                )
        )

        // 3b. Garaj (GRJ) Araçları ve Sabit GRJ Renginde (#334155) Garaj Kümesi
        style.addLayer(
            SymbolLayer(LYR_GARAGE_BUSES, SRC_GARAGE_BUSES)
                .withFilter(Expression.not(Expression.has("point_count")))
                .withProperties(
                    PropertyFactory.iconImage(Expression.get("iconId")),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                    PropertyFactory.iconSize(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(11.0, 0.82f),
                            Expression.stop(15.0, 1.0f)
                        )
                    )
                )
        )
        style.addLayer(
            CircleLayer(LYR_GARAGE_CLUSTERS, SRC_GARAGE_BUSES)
                .withFilter(Expression.has("point_count"))
                .withProperties(
                    PropertyFactory.circleColor("#334155"),
                    PropertyFactory.circleRadius(
                        Expression.step(
                            Expression.get("point_count"),
                            Expression.literal(16.5f),
                            Expression.stop(5, Expression.literal(19.5f)),
                            Expression.stop(10, Expression.literal(22.5f))
                        )
                    ),
                    PropertyFactory.circleStrokeColor("#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(2.5f)
                )
        )
        style.addLayer(
            SymbolLayer(LYR_GARAGE_CLUSTER_COUNT, SRC_GARAGE_BUSES)
                .withFilter(Expression.has("point_count"))
                .withProperties(
                    PropertyFactory.textField(Expression.toString(Expression.get("point_count"))),
                    PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
                    PropertyFactory.textSize(12.5f),
                    PropertyFactory.textColor(Color.WHITE),
                    PropertyFactory.textAllowOverlap(true),
                    PropertyFactory.textIgnorePlacement(true)
                )
        )

        // 4. Tekil Otobüs Yön Okları (Hareket halindeki veya kısa duraklamadaki kümelenmemiş araçlar;
        //    uzun süre bekleyen/mola veren araçlarda gizlenir)
        style.addLayer(
            SymbolLayer(LYR_BUS_ARROWS, SRC_BUSES)
                .withFilter(
                    Expression.all(
                        Expression.not(Expression.has("point_count")),
                        Expression.gt(Expression.get("showArrow"), Expression.literal(0.5))
                    )
                )
                .withProperties(
                    PropertyFactory.iconImage(ICON_ARROW),
                    PropertyFactory.iconRotate(Expression.get("bearing")),
                    PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                    PropertyFactory.iconSize(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(11.0, 0.82f),
                            Expression.stop(15.0, 1.0f)
                        )
                    )
                )
        )

        // 5. Tekil Otobüsler (Daire içinde sadece hat kodu — altta plaka karmaşası yok!)
        style.addLayer(
            SymbolLayer(LYR_BUSES, SRC_BUSES)
                .withFilter(Expression.not(Expression.has("point_count")))
                .withProperties(
                    PropertyFactory.iconImage(Expression.get("iconId")),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                    PropertyFactory.iconSize(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(11.0, 0.82f),
                            Expression.stop(15.0, 1.0f)
                        )
                    )
                )
        )

        // 6. Geniş Görünümde Üst Üste Binen Otobüs Kümeleri (Cluster)
        style.addLayer(
            CircleLayer(LYR_CLUSTERS, SRC_BUSES)
                .withFilter(Expression.has("point_count"))
                .withProperties(
                    PropertyFactory.circleColor(
                        Expression.step(
                            Expression.get("point_count"),
                            Expression.color(Color.parseColor("#16A34A")),
                            Expression.stop(5, Expression.color(Color.parseColor("#F97316"))),
                            Expression.stop(10, Expression.color(Color.parseColor("#DC2626")))
                        )
                    ),
                    PropertyFactory.circleRadius(
                        Expression.step(
                            Expression.get("point_count"),
                            Expression.literal(16.5f),
                            Expression.stop(5, Expression.literal(19.5f)),
                            Expression.stop(10, Expression.literal(22.5f))
                        )
                    ),
                    PropertyFactory.circleStrokeColor("#FFFFFF"),
                    PropertyFactory.circleStrokeWidth(2.5f)
                )
        )

        style.addLayer(
            SymbolLayer(LYR_CLUSTER_COUNT, SRC_BUSES)
                .withFilter(Expression.has("point_count"))
                .withProperties(
                    PropertyFactory.textField(Expression.toString(Expression.get("point_count"))),
                    PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
                    PropertyFactory.textSize(12.5f),
                    PropertyFactory.textColor(Color.WHITE),
                    PropertyFactory.textAllowOverlap(true),
                    PropertyFactory.textIgnorePlacement(true)
                )
        )

        // 7. Aranan / Takip Edilen Vurgulu Otobüs (Asla küme içinde kaybolmaz, en üstte durur)
        style.addLayer(
            SymbolLayer(LYR_HL_ARROW, SRC_HIGHLIGHT_BUS)
                .withFilter(Expression.gt(Expression.get("showArrow"), Expression.literal(0.5)))
                .withProperties(
                    PropertyFactory.iconImage(ICON_ARROW),
                    PropertyFactory.iconRotate(Expression.get("bearing")),
                    PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                    PropertyFactory.iconSize(1.12f)
                )
        )
        style.addLayer(
            SymbolLayer(LYR_HL_BUS, SRC_HIGHLIGHT_BUS)
                .withProperties(
                    PropertyFactory.iconImage(Expression.get("iconId")),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true)
                )
        )

        layersReady = true
        ensureRouteIcons(style)
        pushRoutesAndStopsToGpu()
        pushBusesToGpu()
    }

    /**
     * İlk açılışta Çanakkale vektör haritasını (~55 vektör karo, ~2-4 MB) cihazın yerel SQLite
     * önbelleğine kalıcı olarak indirir. Bir kez indikten sonra yakınlaştırmada sıfır bekleme olur.
     */
    private fun ensureCanakkaleOfflineCache() {
        val offlineManager = try {
            OfflineManager.getInstance(applicationContext)
        } catch (_: Exception) {
            return
        }

        offlineManager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                val existing = offlineRegions?.firstOrNull { region ->
                    try {
                        val json = JSONObject(String(region.metadata, Charsets.UTF_8))
                        json.optString("id") == OFFLINE_REGION_KEY
                    } catch (_: Exception) {
                        false
                    }
                }

                if (existing != null) {
                    existing.getStatus(object : OfflineRegion.OfflineRegionStatusCallback {
                        override fun onStatus(status: OfflineRegionStatus?) {
                            if (status != null && !status.isComplete) {
                                existing.setDownloadState(OfflineRegion.STATE_ACTIVE)
                            }
                        }
                        override fun onError(error: String?) = Unit
                    })
                    return
                }

                val definition = OfflineTilePyramidRegionDefinition(
                    OSM_VECTOR_STYLE_URL,
                    CANAKKALE_OFFLINE_BOUNDS,
                    10.0,
                    14.0, // OpenFreeMap vektör karoları z14'te z20'ye kadar tüm sokak detayını içerir
                    resources.displayMetrics.density
                )
                val metadata = JSONObject().put("id", OFFLINE_REGION_KEY).toString().toByteArray(Charsets.UTF_8)

                offlineManager.createOfflineRegion(
                    definition,
                    metadata,
                    object : OfflineManager.CreateOfflineRegionCallback {
                        override fun onCreate(offlineRegion: OfflineRegion) {
                            offlineRegion.setObserver(object : OfflineRegion.OfflineRegionObserver {
                                override fun onStatusChanged(status: OfflineRegionStatus) {
                                    if (status.isComplete) {
                                        offlineRegion.setObserver(null)
                                    }
                                }
                                override fun onError(error: OfflineRegionError) = Unit
                                override fun mapboxTileCountLimitExceeded(limit: Long) = Unit
                            })
                            offlineRegion.setDownloadState(OfflineRegion.STATE_ACTIVE)
                        }
                        override fun onError(error: String) = Unit
                    }
                )
            }

            override fun onError(error: String) = Unit
        })
    }

    private fun ensureRouteIcons(style: Style) {
        for ((normCode, meta) in snapshot.routes) {
            val normalId = "route_$normCode"
            if (registeredRouteIcons.add(normalId)) {
                style.addImage(normalId, markerFactory.createRouteCircleBitmap(meta.line, meta.colorInt, false))
            }
            val hlId = "hl_$normCode"
            if (registeredRouteIcons.add(hlId)) {
                style.addImage(hlId, markerFactory.createRouteCircleBitmap(meta.line, meta.colorInt, true))
            }
        }
        // Snapshot.routes'ta olmayan anlık bir hat veya GRJ ikonu varsa ekle
        for (bus in displayBusState.allDisplayBuses) {
            val normCode = normalizeTr(bus.line)
            val normalId = "route_$normCode"
            if (registeredRouteIcons.add(normalId)) {
                val color = snapshot.routes[normCode]?.colorInt ?: fixRouteColor(null, bus.line)
                style.addImage(normalId, markerFactory.createRouteCircleBitmap(bus.line, color, false))
            }
            val hlId = "hl_$normCode"
            if (registeredRouteIcons.add(hlId)) {
                val color = snapshot.routes[normCode]?.colorInt ?: fixRouteColor(null, bus.line)
                style.addImage(hlId, markerFactory.createRouteCircleBitmap(bus.line, color, true))
            }
        }
    }

    private fun handleMapTap(map: MapLibreMap, latLng: LatLng): Boolean {
        if (binding.searchResultsCard.visibility == View.VISIBLE) {
            binding.searchResultsCard.visibility = View.GONE
            hideKeyboard()
            return true
        }

        val screenPt = map.projection.toScreenLocation(latLng)
        val pad = dp(18).toFloat()
        val tapBox = RectF(screenPt.x - pad, screenPt.y - pad, screenPt.x + pad, screenPt.y + pad)

        // 1. Öncelik: Vurgulu, aktif veya garaj (GRJ) otobüsleri (plaka/hat detayı sadece tıklayınca açılır)
        val busHits = map.queryRenderedFeatures(tapBox, LYR_HL_BUS, LYR_BUSES, LYR_GARAGE_BUSES)
        if (busHits.isNotEmpty()) {
            val key = busHits.first().getStringProperty("busKey")
            val bus = busByStableKey[key]
            if (bus != null) {
                if (bus.plate.isNotBlank()) {
                    highlightBusTemporarily(bus.plate)
                    pushBusesToGpu()
                }
                showBusDetailSheet(bus)
                return true
            }
        }

        // 2. Öncelik: Küme (cluster — aktif veya garaj) -> dokununca yaklaşıp araçları ayır
        val clusterHits = map.queryRenderedFeatures(tapBox, LYR_CLUSTERS, LYR_GARAGE_CLUSTERS)
        if (clusterHits.isNotEmpty()) {
            val geom = clusterHits.first().geometry() as? Point
            if (geom != null) {
                val targetZoom = max(map.cameraPosition.zoom + 2.5, 15.8).coerceAtMost(17.5)
                map.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(LatLng(geom.latitude(), geom.longitude()), targetZoom),
                    420
                )
                return true
            }
        }

        // 3. Öncelik: Duraklar
        if (showStops) {
            val stopHits = map.queryRenderedFeatures(tapBox, LYR_STOPS)
            if (stopHits.isNotEmpty()) {
                val stopId = stopHits.first().getStringProperty("stopId")
                val stop = snapshot.stops[stopId]
                if (stop != null) {
                    showStopDetailSheet(stop)
                    return true
                }
            }
        }

        return false
    }

    // =========================================================================
    // ARKA PLANDA GEOJSON HAZIRLAMA & GPU KAYNAKLARINI GÜNCELLEME (SIFIR KASMA)
    // =========================================================================
    private fun pushRoutesAndStopsToGpu() {
        val style = mapStyle ?: return
        if (!layersReady) return

        val snap = snapshot
        val selLines = selectedLines.toSet()
        val selDir = selectedDir

        lifecycleScope.launch {
            val (routesFc, stopsFc) = withContext(Dispatchers.Default) {
                // Güzergâh çizgileri
                val routeFeatures = mutableListOf<Feature>()
                val selectedStopColors = HashMap<String, String>()

                if (selLines.isNotEmpty()) {
                    for (lineData in snap.lines.values) {
                        if (normalizeTr(lineData.line) !in selLines) continue
                        if (selDir != "all" && lineData.dir != selDir) continue

                        val hex = colorToHex(lineData.colorInt)
                        for (s in lineData.stops) {
                            selectedStopColors[s.id] = hex
                        }

                        if (lineData.points.size >= 2) {
                            val pts = lineData.points.map { Point.fromLngLat(it.lng, it.lat) }
                            val f = Feature.fromGeometry(LineString.fromLngLats(pts))
                            f.addStringProperty("dir", lineData.dir)
                            f.addStringProperty("color", hex)
                            routeFeatures.add(f)
                        }
                    }
                }

                // Duraklar (tüm 348 durak veya seçili hattın durakları)
                val stopFeatures = ArrayList<Feature>(snap.stops.size)
                val filterToSelected = selLines.isNotEmpty() && selectedStopColors.isNotEmpty()
                for (stop in snap.stops.values) {
                    if (stop.lat == 0.0 && stop.lng == 0.0) continue
                    val lineHex = selectedStopColors[stop.id]
                    if (filterToSelected && lineHex == null) continue

                    val f = Feature.fromGeometry(Point.fromLngLat(stop.lng, stop.lat))
                    f.addStringProperty("stopId", stop.id)
                    f.addStringProperty("color", lineHex ?: "#0284C7")
                    stopFeatures.add(f)
                }

                FeatureCollection.fromFeatures(routeFeatures) to FeatureCollection.fromFeatures(stopFeatures)
            }

            if (mapStyle !== style) return@launch
            style.getSourceAs<GeoJsonSource>(SRC_ROUTES)?.setGeoJson(routesFc)
            style.getSourceAs<GeoJsonSource>(SRC_STOPS)?.setGeoJson(stopsFc)
        }
    }

    private fun pushBusesToGpu() {
        val style = mapStyle ?: return
        if (!layersReady) return

        ensureRouteIcons(style)

        val busesToShow = displayBusState.allDisplayBuses
        val selLines = selectedLines.toSet()
        val selDir = selectedDir
        val hlPlate = highlightedPlateNorm
        val folPlate = followedPlateNorm

        lifecycleScope.launch {
            val renderData = withContext(Dispatchers.Default) {
                val normalFeatures = ArrayList<Feature>(busesToShow.size)
                val garageFeatures = ArrayList<Feature>()
                val hlFeatures = ArrayList<Feature>(2)
                var followed: LiveBus? = null

                for (bus in busesToShow) {
                    val normPlate = normalizeTr(bus.plate)
                    val isFollowed = folPlate != null && normPlate == folPlate
                    val isHighlighted = isFollowed || (hlPlate != null && normPlate == hlPlate)

                    val normLine = normalizeTr(bus.line)
                    if (bus.isGarage) {
                        if (selLines.isNotEmpty() && !isHighlighted) continue
                    } else {
                        if (selLines.isNotEmpty() && normLine !in selLines) continue
                        if (selDir != "all" && bus.dir != selDir) continue
                    }
                    if (isFollowed) followed = bus

                    val f = Feature.fromGeometry(Point.fromLngLat(bus.lng, bus.lat))
                    val arrowBearing = if (bus.isGarage) null else headingTracker.getArrowBearing(bus)
                    f.addStringProperty("busKey", bus.stableKey)
                    f.addNumberProperty("showArrow", if (arrowBearing != null) 1.0 else 0.0)
                    f.addNumberProperty("bearing", (arrowBearing ?: 0f).toDouble())
                    f.addStringProperty("iconId", if (isHighlighted) "hl_$normLine" else "route_$normLine")

                    when {
                        isHighlighted -> hlFeatures.add(f)
                        bus.isGarage -> garageFeatures.add(f)
                        else -> normalFeatures.add(f)
                    }
                }

                QuadrupleRender(
                    normal = FeatureCollection.fromFeatures(normalFeatures),
                    garage = FeatureCollection.fromFeatures(garageFeatures),
                    highlighted = FeatureCollection.fromFeatures(hlFeatures),
                    followed = followed
                )
            }

            if (mapStyle !== style) return@launch
            style.getSourceAs<GeoJsonSource>(SRC_BUSES)?.setGeoJson(renderData.normal)
            style.getSourceAs<GeoJsonSource>(SRC_GARAGE_BUSES)?.setGeoJson(renderData.garage)
            style.getSourceAs<GeoJsonSource>(SRC_HIGHLIGHT_BUS)?.setGeoJson(renderData.highlighted)

            val followedBus = renderData.followed
            if (followedBus != null) {
                mapLibreMap?.animateCamera(
                    CameraUpdateFactory.newLatLng(LatLng(followedBus.lat, followedBus.lng)),
                    500
                )
            }
        }
    }

    private data class QuadrupleRender(
        val normal: FeatureCollection,
        val garage: FeatureCollection,
        val highlighted: FeatureCollection,
        val followed: LiveBus?
    )

    // =========================================================================
    // VERİ SENKRONİZASYONU
    // =========================================================================
    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = lifecycleScope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                triggerSync(forceFullGeo = false, forceAllRoutes = false)
            }
        }
    }

    private suspend fun triggerSync(forceFullGeo: Boolean, forceAllRoutes: Boolean) {
        if (isSyncing) return
        isSyncing = true
        binding.btnRefresh.alpha = 0.45f
        try {
            val (newSnap, geoChanged) = repository.syncLive(
                forceFullGeo = forceFullGeo,
                forceAllRoutes = forceAllRoutes,
                onProgress = { done, total, partial ->
                    headingTracker.update(partial)
                    dosyaEstimator.update(partial, timetableDb, recordObservations = false)
                    runOnUiThread {
                        snapshot = partial
                        displayBusState = DisplayBusState(partial.allBuses, partial.allBuses.size, 0)
                        rebuildBusIndex()
                        binding.tvStatus.text = "Yükleniyor ($done/$total hat)..."
                        pushBusesToGpu()
                    }
                }
            )
            snapshot = newSnap
            val mergedDisplay = withContext(Dispatchers.Default) {
                headingTracker.update(newSnap)
                dosyaEstimator.update(newSnap, timetableDb)
                GarageRepository.observeAndMerge(applicationContext, newSnap, dosyaEstimator)
            }
            displayBusState = mergedDisplay
            lifecycleScope.launch(Dispatchers.IO) {
                TripHistoryRepository.observeLiveSnapshot(
                    context = applicationContext,
                    snapshot = newSnap,
                    timetableDb = timetableDb,
                    dosyaProvider = { bus -> dosyaEstimator.getEstimate(bus)?.dosya }
                )
                val remoteGarageChanged = GarageRepository.syncRemoteIfNeeded(applicationContext, timetableDb)
                if (remoteGarageChanged) {
                    withContext(Dispatchers.Main) {
                        refreshDisplayBusesFromSnapshot()
                    }
                }
            }
            rebuildBusIndex()
            updateHeaderAndChips()
            if (geoChanged) {
                pushRoutesAndStopsToGpu()
            }
            pushBusesToGpu()
            refreshOpenLinesSheet()
            updateStatusText()
        } catch (_: Exception) {
            binding.tvStatus.text = "Bağlantı hatası — yeniden deneniyor"
        } finally {
            isSyncing = false
            binding.btnRefresh.alpha = 1f
        }
    }

    private fun refreshDisplayBusesFromSnapshot() {
        val snap = snapshot
        lifecycleScope.launch {
            val merged = withContext(Dispatchers.Default) {
                GarageRepository.observeAndMerge(applicationContext, snap, dosyaEstimator)
            }
            displayBusState = merged
            rebuildBusIndex()
            pushBusesToGpu()
            if (snap.updated.isNotBlank()) {
                updateStatusText()
            }
        }
    }

    private fun updateStatusText() {
        val timeStr = formatKentkartTime(snapshot.updated)
        binding.tvStatus.text = if (displayBusState.garageCount > 0) {
            "${displayBusState.activeCount} aktif • ${displayBusState.garageCount} garaj • $timeStr"
        } else {
            "${displayBusState.activeCount} araç • ${snapshot.stops.size} durak • $timeStr"
        }
    }

    private fun rebuildBusIndex() {
        val list = displayBusState.allDisplayBuses
        val map = HashMap<String, LiveBus>(list.size)
        for (b in list) {
            map[b.stableKey] = b
        }
        busByStableKey = map
    }

    // =========================================================================
    // KONTROLLER & ARAMA
    // =========================================================================
    private fun setupSearch() {
        searchAdapter = SearchAdapter { item -> handleSearchPick(item) }
        binding.rvSearchResults.layoutManager = LinearLayoutManager(this)
        binding.rvSearchResults.adapter = searchAdapter

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                runSearch(s?.toString().orEmpty())
            }
        })

        binding.etSearch.setOnEditorActionListener { _, actionId, event ->
            val isSearch = actionId == EditorInfo.IME_ACTION_SEARCH ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isSearch && currentSearchResults.isNotEmpty()) {
                handleSearchPick(currentSearchResults.first())
                true
            } else {
                false
            }
        }

        binding.btnClearSearch.setOnClickListener {
            binding.etSearch.setText("")
            binding.searchResultsCard.visibility = View.GONE
            highlightClearJob?.cancel()
            highlightedPlateNorm = null
            pushBusesToGpu()
            hideKeyboard()
        }
    }

    private fun setupControls() {
        binding.btnRefresh.setOnClickListener {
            lifecycleScope.launch {
                triggerSync(forceFullGeo = false, forceAllRoutes = true)
            }
        }

        binding.chipLines.setOnClickListener {
            binding.searchResultsCard.visibility = View.GONE
            hideKeyboard()
            showLinesSheet()
        }

        // ANLIK (0 ms) GPU Durak Görünürlüğü Değiştirme!
        binding.chipStops.setOnCheckedChangeListener { _, isChecked ->
            showStops = isChecked
            mapStyle?.getLayer(LYR_STOPS)?.setProperties(
                PropertyFactory.visibility(if (showStops) Property.VISIBLE else Property.NONE)
            )
        }

        binding.chipDir.setOnClickListener {
            selectedDir = when (selectedDir) {
                "all" -> "0"
                "0" -> "1"
                else -> "all"
            }
            updateDirChipLabel()
            pushRoutesAndStopsToGpu()
            pushBusesToGpu()
        }

        binding.btnStopFollow.setOnClickListener { stopFollow() }

        binding.btnCenterCity.setOnClickListener {
            mapLibreMap?.animateCamera(
                CameraUpdateFactory.newLatLngZoom(CANAKKALE_CENTER, 13.2),
                450
            )
        }
    }

    private fun setupDrawer() {
        binding.navigationView.setCheckedItem(R.id.nav_map)

        binding.btnMenu.setOnClickListener {
            binding.searchResultsCard.visibility = View.GONE
            hideKeyboard()
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }

        binding.navigationView.setNavigationItemSelectedListener { item ->
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            when (item.itemId) {
                R.id.nav_map -> true
                R.id.nav_timetables -> {
                    startActivity(Intent(this, TimetableActivity::class.java))
                    true
                }
                R.id.nav_history -> {
                    startActivity(Intent(this, TripHistoryActivity::class.java))
                    true
                }
                else -> false
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.drawerLayout.isDrawerOpen(GravityCompat.START) -> {
                        binding.drawerLayout.closeDrawer(GravityCompat.START)
                    }
                    binding.searchResultsCard.visibility == View.VISIBLE -> {
                        binding.searchResultsCard.visibility = View.GONE
                        hideKeyboard()
                    }
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun updateHeaderAndChips() {
        binding.chipLines.text = "Hatlar (${snapshot.routes.size})"
        updateDirChipLabel()
        renderSelectedLineChips()
    }

    private fun renderSelectedLineChips() {
        val container = binding.selectedLinesContainer
        container.removeAllViews()
        if (selectedLines.isEmpty()) {
            binding.selectedLinesScroll.visibility = View.GONE
            return
        }
        binding.selectedLinesScroll.visibility = View.VISIBLE

        for (normCode in selectedLines) {
            val meta = snapshot.routes[normCode]
            val label = meta?.line ?: normCode
            val color = meta?.colorInt ?: fixRouteColor(null, label)
            val chip = Chip(this).apply {
                text = "$label ×"
                setTextColor(badgeTextColorFor(color))
                chipBackgroundColor = ColorStateList.valueOf(color)
                setOnClickListener { toggleLine(label) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            container.addView(chip, lp)
        }

        binding.selectedLinesScroll.scrollTo(0, 0)
    }

    private fun runSearch(raw: String) {
        val trimmed = raw.trim()
        binding.btnClearSearch.visibility = if (trimmed.isNotEmpty()) View.VISIBLE else View.GONE
        val q = normalizeTr(trimmed)
        if (q.isEmpty()) {
            currentSearchResults = emptyList()
            binding.searchResultsCard.visibility = View.GONE
            return
        }

        val buses = displayBusState.allDisplayBuses
            .filter { bus ->
                val vehicle = FleetRepository.lookup(bus.plate)
                val gDetail = if (bus.isGarage) GarageRepository.getDetail(bus) else null
                normalizeTr(bus.plate).contains(q) ||
                    normalizeTr(bus.line).contains(q) ||
                    (bus.isGarage && q.length >= 2 && "GARAJ".contains(q)) ||
                    (vehicle != null && normalizeTr(vehicle.searchText).contains(q)) ||
                    (gDetail != null && (
                        gDetail.workedLines.any { normalizeTr(it).contains(q) } ||
                            normalizeTr(gDetail.dosyaLabel).contains(q)
                        ))
            }
            .sortedWith(
                compareBy<LiveBus> { if (normalizeTr(it.plate).startsWith(q)) 0 else 1 }
                    .thenBy { if (it.isGarage) 1 else 0 }
                    .thenBy { it.plate }
            )
            .take(8)
            .map { bus ->
                val color = snapshot.routes[normalizeTr(bus.line)]?.colorInt ?: fixRouteColor(null, bus.line)
                val vehicle = FleetRepository.lookup(bus.plate)
                val vehicleLabel = when {
                    vehicle != null -> vehicle.fullModelName
                    isOhoPlate(bus.plate) -> "Özel Halk Otobüsü"
                    else -> ""
                }
                SearchResultItem.BusItem(bus, color, vehicleLabel)
            }

        val busCounts = snapshot.allBuses.groupingBy { normalizeTr(it.line) }.eachCount()
        val lines = snapshot.routes.values
            .filter { normalizeTr(it.line).contains(q) || normalizeTr(it.longName).contains(q) }
            .take(4)
            .map { r -> SearchResultItem.LineItem(r, busCounts[normalizeTr(r.line)] ?: 0) }

        val stops = snapshot.stops.values
            .filter { normalizeTr(it.name).contains(q) || normalizeTr(it.id) == q }
            .take(5)
            .map { SearchResultItem.StopItem(it) }

        currentSearchResults = buses + lines + stops
        if (currentSearchResults.isEmpty()) {
            binding.searchResultsCard.visibility = View.GONE
        } else {
            searchAdapter.submit(currentSearchResults)
            binding.searchResultsCard.visibility = View.VISIBLE
        }
    }

    private fun handleSearchPick(item: SearchResultItem) {
        binding.searchResultsCard.visibility = View.GONE
        hideKeyboard()
        when (item) {
            is SearchResultItem.BusItem -> {
                binding.etSearch.setText(item.bus.plate.ifBlank { item.bus.line })
                binding.etSearch.setSelection(binding.etSearch.text.length)
                binding.searchResultsCard.visibility = View.GONE
                focusBus(item.bus)
            }
            is SearchResultItem.LineItem -> filterSingleLine(item.route.line)
            is SearchResultItem.StopItem -> focusStop(item.stop)
        }
    }

    private fun focusBus(bus: LiveBus) {
        var filterChanged = false
        val normLine = normalizeTr(bus.line)
        if (selectedLines.isNotEmpty() && normLine !in selectedLines) {
            selectedLines.clear()
            filterChanged = true
        }
        if (selectedDir != "all" && selectedDir != bus.dir) {
            selectedDir = "all"
            updateDirChipLabel()
            filterChanged = true
        }
        highlightBusTemporarily(bus.plate)

        if (filterChanged) {
            updateHeaderAndChips()
            pushRoutesAndStopsToGpu()
            refreshOpenLinesSheet()
        }
        pushBusesToGpu()

        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(bus.lat, bus.lng), 16.0),
            550
        )
        showBusDetailSheet(bus)
    }

    private fun focusStop(stop: BusStop) {
        if (!showStops) {
            showStops = true
            binding.chipStops.isChecked = true
            mapStyle?.getLayer(LYR_STOPS)?.setProperties(PropertyFactory.visibility(Property.VISIBLE))
        }
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(stop.lat, stop.lng), 16.5),
            500
        )
        showStopDetailSheet(stop)
    }

    // =========================================================================
    // ALT SAYFALAR (HATLAR, OTOBÜS DETAYI, DURAK DETAYI)
    // =========================================================================
    private fun showLinesSheet() {
        val dialog = BottomSheetDialog(this)
        val sb = SheetLinesBinding.inflate(layoutInflater)
        dialog.setContentView(sb.root)

        val adapter = LineListAdapter { lineCode -> toggleLine(lineCode) }
        openLinesAdapter = adapter
        sb.rvLines.layoutManager = LinearLayoutManager(this)
        sb.rvLines.adapter = adapter

        sb.etLineFilter.setText(lineFilterQuery)
        sb.switchActiveOnly.isChecked = activeOnlyInSheet

        sb.etLineFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                lineFilterQuery = s?.toString().orEmpty()
                refreshOpenLinesSheet()
            }
        })

        sb.switchActiveOnly.setOnCheckedChangeListener { _, isChecked ->
            activeOnlyInSheet = isChecked
            refreshOpenLinesSheet()
        }

        sb.btnSheetShowAll.setOnClickListener {
            selectedLines.clear()
            onLineFilterChanged()
            dialog.dismiss()
        }

        dialog.setOnDismissListener { openLinesAdapter = null }

        refreshOpenLinesSheet()
        dialog.show()
    }

    private fun refreshOpenLinesSheet() {
        val adapter = openLinesAdapter ?: return
        val counts = snapshot.allBuses.groupingBy { normalizeTr(it.line) }.eachCount()
        val q = normalizeTr(lineFilterQuery)

        val rows = snapshot.routes.values
            .map { r ->
                val normCode = normalizeTr(r.line)
                LineListRow(
                    route = r,
                    activeBusCount = counts[normCode] ?: 0,
                    isSelected = normCode in selectedLines
                )
            }
            .filter { !activeOnlyInSheet || it.activeBusCount > 0 }
            .filter { q.isEmpty() || normalizeTr(it.route.line).contains(q) || normalizeTr(it.route.longName).contains(q) }
            .sortedWith(
                compareByDescending<LineListRow> { it.activeBusCount }
                    .thenBy { it.route.line.lowercase(TR_LOCALE) }
            )

        adapter.submit(rows)
    }

    private fun showBusDetailSheet(bus: LiveBus) {
        val dialog = BottomSheetDialog(this)
        val b = SheetBusDetailBinding.inflate(layoutInflater)
        dialog.setContentView(b.root)

        val color = snapshot.routes[normalizeTr(bus.line)]?.colorInt ?: fixRouteColor(null, bus.line)
        val vehicle = FleetRepository.lookup(bus.plate)
        val features = buildList {
            if (bus.ac) add("Klimalı")
            if (bus.bike) add("Bisiklet")
        }

        b.tvBusPlate.text = bus.plate.ifBlank { "Plaka Yok" }
        b.tvBusLinePill.text = bus.line
        b.tvBusLinePill.setTextColor(badgeTextColorFor(color))
        (b.tvBusLinePill.background.mutate() as? GradientDrawable)?.setColor(color)

        val vehicleMeta = when {
            vehicle != null -> listOf(vehicle.fullModelName, vehicle.operator)
                .filter { it.isNotBlank() }
                .joinToString(" • ")
            isOhoPlate(bus.plate) -> "Özel Halk Otobüsü (ÖHO)"
            else -> ""
        }
        if (vehicleMeta.isNotEmpty()) {
            b.tvBusVehicleMeta.visibility = View.VISIBLE
            b.tvBusVehicleMeta.text = vehicleMeta
        } else {
            b.tvBusVehicleMeta.visibility = View.GONE
        }

        val gDetail = if (bus.isGarage) GarageRepository.getDetail(bus) else null
        if (bus.isGarage) {
            b.tvBusDirection.text = "Garajda"
            b.tvBusDetails.text = buildString {
                val linesList = gDetail?.workedLines.orEmpty().ifEmpty {
                    listOfNotNull(gDetail?.lastLine?.takeIf { it.isNotBlank() })
                }
                if (linesList.isNotEmpty()) {
                    val label = if (linesList.size > 1) "Bugün Çalıştığı Hatlar" else "Bugün Çalıştığı Hat"
                    append("$label: ${linesList.joinToString(", ")}\n")
                }
                val dosyaTxt = gDetail?.dosyaLabel.orEmpty()
                if (dosyaTxt.isNotEmpty()) {
                    append("Çalıştığı Dosya: $dosyaTxt\n")
                }
                val baseGarageName = gDetail?.garageName.orEmpty().ifBlank { "Çanakkale Garajı" }
                val locLabel = if (gDetail?.isExactGarageGps == true) {
                    "$baseGarageName (Son GPS)"
                } else {
                    baseGarageName
                }
                append("Konum: $locLabel")
                val enteredAt = gDetail?.enteredAt.orEmpty()
                if (enteredAt.isNotEmpty()) {
                    val timeTitle = if (gDetail?.isExactGarageGps == true) "Garaja Giriş" else "Son Görülme"
                    append("\n$timeTitle: $enteredAt")
                }
                val lastStop = gDetail?.lastStopName.orEmpty()
                if (lastStop.isNotEmpty() && gDetail?.isExactGarageGps != true) {
                    append("\nSon Durak: $lastStop")
                }
                if (features.isNotEmpty()) append("\nÖzellik: ${features.joinToString(" • ")}")
            }
        } else {
            val destStop = bus.destinationLabel
            val remStops = remainingStopsToTerminus(snapshot, bus)
            val dosyaEstimate = dosyaEstimator.getOrComputeEstimate(bus, snapshot, timetableDb)

            b.tvBusDirection.text = "Gidiş Yönü: $destStop"

            b.tvBusDetails.text = buildString {
                if (bus.startStopName.isNotBlank() && bus.endStopName.isNotBlank() &&
                    !bus.startStopName.equals(bus.endStopName, ignoreCase = true)
                ) {
                    append("Güzergâh: ${bus.startStopName} → ${bus.endStopName}\n")
                }
                if (dosyaEstimate != null) {
                    append("${dosyaEstimate.formatDetailLine()}\n")
                }
                append("Bulunduğu Durak: ${bus.stopName.ifBlank { "Hareket halinde" }}")
                if (bus.stopId.isNotBlank()) append(" (#${bus.stopId})")
                if (remStops != null) {
                    append(if (remStops == 0) "\nSon durakta ($destStop)" else "\nSon durağa $remStops durak kaldı")
                }
                if (features.isNotEmpty()) append("\nÖzellik: ${features.joinToString(" • ")}")
                append("\nSon güncelleme: ${formatKentkartTime(bus.time)}")
            }
        }

        val isFollowing = followedPlateNorm != null && normalizeTr(bus.plate) == followedPlateNorm
        b.btnBusFollow.text = getString(if (isFollowing) R.string.stop_follow else R.string.follow_bus)
        b.btnBusFollow.isEnabled = bus.plate.isNotBlank()
        b.btnBusFollow.setOnClickListener {
            if (isFollowing) stopFollow() else startFollow(bus.plate)
            dialog.dismiss()
        }

        val targetLineForFilter = if (bus.isGarage) gDetail?.lastLine.orEmpty() else bus.line
        if (targetLineForFilter.isNotBlank()) {
            b.btnBusFilterLine.visibility = View.VISIBLE
            b.btnBusFilterLine.text = if (bus.isGarage) {
                "$targetLineForFilter Hattını Göster"
            } else {
                getString(R.string.filter_line)
            }
            b.btnBusFilterLine.setOnClickListener {
                filterSingleLine(targetLineForFilter)
                dialog.dismiss()
            }
        } else {
            b.btnBusFilterLine.visibility = View.GONE
        }

        dialog.show()
    }

    private fun isOhoPlate(plate: String): Boolean {
        val norm = normalizeTr(plate)
        return norm.startsWith("17HO") || (norm.startsWith("17H") && norm.length >= 4 && norm[3].isDigit())
    }

    private fun showStopDetailSheet(stop: BusStop) {
        val dialog = BottomSheetDialog(this)
        val b = SheetStopDetailBinding.inflate(layoutInflater)
        dialog.setContentView(b.root)

        b.tvStopName.text = stop.name
        b.tvStopId.text = "#${stop.id}"

        for (lineCode in stop.routeList()) {
            val color = snapshot.routes[normalizeTr(lineCode)]?.colorInt ?: fixRouteColor(null, lineCode)
            val chip = Chip(this).apply {
                text = lineCode
                setTextColor(badgeTextColorFor(color))
                chipBackgroundColor = ColorStateList.valueOf(color)
                setOnClickListener {
                    filterSingleLine(lineCode)
                    dialog.dismiss()
                }
            }
            b.stopRoutesGroup.addView(chip)
        }

        val approaching = findApproachingBuses(snapshot, stop)
        if (approaching.isNotEmpty()) {
            b.tvApproachingHeader.visibility = View.VISIBLE
            for (item in approaching) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundResource(R.drawable.bg_input)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        dialog.dismiss()
                        focusBus(item.bus)
                    }
                }
                val vehicle = FleetRepository.lookup(item.bus.plate)
                val plateLine = buildString {
                    append(item.bus.plate.ifBlank { "Araç" })
                    if (vehicle != null && vehicle.fullModelName.isNotBlank()) {
                        append(" • ")
                        append(vehicle.fullModelName)
                    }
                }
                val left = TextView(this).apply {
                    text = "${item.bus.line} → ${item.bus.destinationLabel}\n$plateLine"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val distTxt = if (item.distanceMeters >= 1000) {
                    String.format(Locale.US, "%.1f km", item.distanceMeters / 1000.0)
                } else {
                    "${item.distanceMeters} m"
                }
                val awayTxt = if (item.stopsAway == 0) "Durakta" else "${item.stopsAway} durak"
                val right = TextView(this).apply {
                    text = "$awayTxt ($distTxt)"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent))
                    textSize = 12.5f
                }
                row.addView(left)
                row.addView(right)
                b.approachingContainer.addView(row)
            }
        }

        dialog.show()
    }

    // =========================================================================
    // FİLTRE & YARDIMCILAR
    // =========================================================================
    private fun onLineFilterChanged() {
        updateHeaderAndChips()
        pushRoutesAndStopsToGpu()
        pushBusesToGpu()
        refreshOpenLinesSheet()
    }

    private fun toggleLine(lineCode: String) {
        val normCode = normalizeTr(lineCode)
        if (normCode in selectedLines) selectedLines.remove(normCode) else selectedLines.add(normCode)
        onLineFilterChanged()
        if (selectedLines.size == 1) fitSelectedRoutes()
    }

    private fun filterSingleLine(lineCode: String) {
        selectedLines.clear()
        selectedLines.add(normalizeTr(lineCode))
        onLineFilterChanged()
        fitSelectedRoutes()
        Toast.makeText(this, "Hat filtrelendi: $lineCode", Toast.LENGTH_SHORT).show()
    }

    private fun highlightBusTemporarily(plate: String) {
        val norm = normalizeTr(plate)
        if (norm.isEmpty()) return
        highlightedPlateNorm = norm
        highlightClearJob?.cancel()
        highlightClearJob = lifecycleScope.launch {
            delay(HIGHLIGHT_DURATION_MS)
            if (highlightedPlateNorm == norm) {
                highlightedPlateNorm = null
                pushBusesToGpu()
            }
        }
    }

    private fun startFollow(plate: String) {
        highlightClearJob?.cancel()
        followedPlateNorm = normalizeTr(plate)
        highlightedPlateNorm = followedPlateNorm
        binding.tvFollow.text = "Takip: $plate"
        binding.followBanner.visibility = View.VISIBLE
        pushBusesToGpu()
    }

    private fun stopFollow() {
        highlightClearJob?.cancel()
        followedPlateNorm = null
        highlightedPlateNorm = null
        binding.followBanner.visibility = View.GONE
        pushBusesToGpu()
    }

    private fun updateDirChipLabel() {
        val singleNormLine = if (selectedLines.size == 1) selectedLines.first() else null
        binding.chipDir.text = when (selectedDir) {
            "0" -> {
                val dest = singleNormLine?.let { resolveDirectionDestination(snapshot, it, "0") }
                if (!dest.isNullOrBlank()) "Yön: → $dest" else getString(R.string.dir_outbound)
            }
            "1" -> {
                val dest = singleNormLine?.let { resolveDirectionDestination(snapshot, it, "1") }
                if (!dest.isNullOrBlank()) "Yön: → $dest" else getString(R.string.dir_inbound)
            }
            else -> getString(R.string.dir_all)
        }
    }

    private fun fitSelectedRoutes() {
        val builder = LatLngBounds.Builder()
        var count = 0
        for (lineData in snapshot.lines.values) {
            if (normalizeTr(lineData.line) !in selectedLines) continue
            if (selectedDir != "all" && lineData.dir != selectedDir) continue
            for (pt in lineData.points) {
                builder.include(LatLng(pt.lat, pt.lng))
                count++
            }
        }
        if (count < 2) return
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngBounds(builder.build(), dp(48), dp(120), dp(48), dp(72)),
            550
        )
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
