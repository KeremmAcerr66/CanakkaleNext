package com.canakkale.next

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.canakkale.next.data.BusHeadingTracker
import com.canakkale.next.data.DisplayBusState
import com.canakkale.next.data.DosyaEstimator
import com.canakkale.next.data.FavoriteRoutesStore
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
import com.canakkale.next.model.RouteMeta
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
import com.canakkale.next.model.haversineMeters
import com.canakkale.next.model.matchesRouteCodeQuery
import com.canakkale.next.model.normalizeTr
import com.canakkale.next.model.remainingStopsToTerminus
import com.canakkale.next.model.resolveDirectionDestination
import com.canakkale.next.model.routeSearchAliases
import com.canakkale.next.ui.LineListAdapter
import com.canakkale.next.ui.MarkerFactory
import com.canakkale.next.ui.RouteStopAdapter
import com.canakkale.next.ui.SearchAdapter
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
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
import kotlin.math.hypot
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
        private const val RETRY_DELAY_FAST_MS = 2200L
        private const val RETRY_DELAY_SLOW_MS = 4500L
        private const val HIGHLIGHT_DURATION_MS = 3000L

        // MapLibre kaynak ve katman kimlikleri
        private const val SRC_ROUTES = "routes-source"
        private const val SRC_STOPS = "stops-source"
        private const val SRC_BUSES = "buses-source"
        private const val SRC_GARAGE_BUSES = "garage-buses-source"
        private const val SRC_HIGHLIGHT_BUS = "highlight-bus-source"

        private const val LYR_ROUTES_SOLID = "routes-solid-layer"
        private const val LYR_ROUTES_DASHED = "routes-dashed-layer"
        private const val LYR_STOPS_HALO = "stops-halo-layer"
        private const val LYR_STOPS = "stops-layer"
        private const val LYR_STOPS_CORE = "stops-core-layer"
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
    private var bootstrapDone = false
    private var hasCompletedInitialSync = false
    private var wasPaused = false
    private var pausedAtMs = 0L
    private var lastSuccessfulSyncAtMs = 0L
    private var consecutiveFailures = 0
    @Volatile
    private var networkLostSinceLastSync = false
    private var mapHttpClient: OkHttpClient? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private var openLinesAdapter: LineListAdapter? = null
    private lateinit var routeStopAdapter: RouteStopAdapter
    private lateinit var routeDetailBehavior: BottomSheetBehavior<LinearLayout>
    private var activeRouteDetailNorm: String? = null
    private var activeRouteDetailDir: String = "0"

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            runOnUiThread {
                val shouldRecover = consecutiveFailures > 0 || networkLostSinceLastSync
                networkLostSinceLastSync = false
                if (!bootstrapDone || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@runOnUiThread
                if (shouldRecover) {
                    evictMapTilesPool()
                    binding.tvStatus.text = "Bağlantı geldi — güncelleniyor..."
                    startPolling(
                        immediate = true,
                        forceFullGeoOnFirst = !hasCompletedInitialSync,
                        resetSocketsOnFirst = true
                    )
                }
            }
        }

        override fun onLost(network: Network) {
            networkLostSinceLastSync = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // MapLibre.getInstance(this) MUTLAKA HttpRequestUtil.setOkHttpClient ve setContentView'dan ÖNCE çağrılmalıdır
        MapLibre.getInstance(this)

        // OpenFreeMap kullanım politikasına uygun User-Agent ve paralel istek sınırı (max 4)
        val tileDispatcher = Dispatcher().apply { maxRequestsPerHost = 4 }
        val builtMapClient = OkHttpClient.Builder()
            .dispatcher(tileDispatcher)
            .connectionPool(ConnectionPool(6, 30, TimeUnit.SECONDS))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", "CanakkaleNext/1.1 (Android)")
                    .build()
                chain.proceed(req)
            }
            .build()
        mapHttpClient = builtMapClient
        HttpRequestUtil.setOkHttpClient(builtMapClient)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.mapView.onCreate(savedInstanceState)

        repository = KentkartRepository(applicationContext)
        dosyaEstimator = DosyaEstimator(applicationContext)
        markerFactory = MarkerFactory(this)
        FavoriteRoutesStore.ensureLoaded(applicationContext)
        connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        setupMap()
        setupSearch()
        setupControls()
        setupDrawer()
        setupRouteDetailSheet()

        // Önce gömülü GTFS, filo ve sefer saatleri verisini anında yükle, ardından canlı veriyi başlat
        lifecycleScope.launch {
            FleetRepository.load(applicationContext)
            timetableDb = TimetableRepository.load(applicationContext)
            snapshot = repository.loadBundledGtfs()
            bootstrapDone = true
            rebuildBusIndex()
            updateHeaderAndChips()
            pushRoutesAndStopsToGpu()
            binding.tvStatus.text = "Canlı veriler çekiliyor..."
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                startPolling(
                    immediate = true,
                    forceFullGeoOnFirst = true,
                    resetSocketsOnFirst = false
                )
            }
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
            val garageUpdated = GarageRepository.syncRemoteIfNeeded(applicationContext, timetableDb, dosyaEstimator)
            if (garageUpdated) {
                refreshDisplayBusesFromSnapshot()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
        if (!networkCallbackRegistered) {
            runCatching {
                connectivityManager?.registerDefaultNetworkCallback(networkCallback)
                networkCallbackRegistered = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        binding.navigationView.setCheckedItem(R.id.nav_map)
        if (bootstrapDone) {
            val returningFromBg = wasPaused
            val awayMs = if (returningFromBg) SystemClock.elapsedRealtime() - pausedAtMs else 0L
            wasPaused = false

            if (returningFromBg && awayMs >= 3_000L) {
                evictMapTilesPool()
            }
            val staleMs = if (lastSuccessfulSyncAtMs > 0L) {
                SystemClock.elapsedRealtime() - lastSuccessfulSyncAtMs
            } else {
                Long.MAX_VALUE
            }
            if (returningFromBg && (awayMs >= 5_000L || staleMs >= 12_000L || consecutiveFailures > 0 || !hasCompletedInitialSync)) {
                binding.tvStatus.text = if (!hasCompletedInitialSync) {
                    "Canlı veriler çekiliyor..."
                } else {
                    "Güncelleniyor..."
                }
            }

            // Arka plandan dönünce 6.5 sn beklemeden, ölü TCP soketlerini temizleyip anında yenile!
            startPolling(
                immediate = true,
                forceFullGeoOnFirst = !hasCompletedInitialSync,
                resetSocketsOnFirst = returningFromBg || consecutiveFailures > 0
            )
        } else {
            wasPaused = false
        }
    }

    override fun onPause() {
        super.onPause()
        wasPaused = true
        pausedAtMs = SystemClock.elapsedRealtime()
        pollingJob?.cancel()
        binding.mapView.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (networkCallbackRegistered) {
            runCatching {
                connectivityManager?.unregisterNetworkCallback(networkCallback)
            }
            networkCallbackRegistered = false
        }
        binding.mapView.onStop()
    }

    private fun evictMapTilesPool() {
        val mc = mapHttpClient ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { mc.connectionPool.evictAll() }
        }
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

        // 3. Duraklar Katmanı (Modern 3 katmanlı durak halkası: yumuşak dış hale + beyaz gövde + hat rengi halka & merkez nokta)
        val stopVis = if (showStops) Property.VISIBLE else Property.NONE
        style.addLayer(
            CircleLayer(LYR_STOPS_HALO, SRC_STOPS)
                .withProperties(
                    PropertyFactory.visibility(stopVis),
                    PropertyFactory.circleColor(Expression.get("color")),
                    PropertyFactory.circleOpacity(0.20f),
                    PropertyFactory.circleRadius(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(10.5, 4.4f),
                            Expression.stop(13.5, 7.6f),
                            Expression.stop(16.5, 11.2f)
                        )
                    )
                )
        )
        style.addLayer(
            CircleLayer(LYR_STOPS, SRC_STOPS)
                .withProperties(
                    PropertyFactory.visibility(stopVis),
                    PropertyFactory.circleColor("#FFFFFF"),
                    PropertyFactory.circleStrokeColor(Expression.get("color")),
                    PropertyFactory.circleStrokeWidth(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(10.5, 1.5f),
                            Expression.stop(13.5, 2.2f),
                            Expression.stop(16.5, 2.7f)
                        )
                    ),
                    PropertyFactory.circleRadius(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(10.5, 3.0f),
                            Expression.stop(13.5, 5.2f),
                            Expression.stop(16.5, 7.6f)
                        )
                    )
                )
        )
        style.addLayer(
            CircleLayer(LYR_STOPS_CORE, SRC_STOPS)
                .withProperties(
                    PropertyFactory.visibility(stopVis),
                    PropertyFactory.circleColor(Expression.get("color")),
                    PropertyFactory.circleRadius(
                        Expression.interpolate(
                            Expression.linear(),
                            Expression.zoom(),
                            Expression.stop(10.5, 1.2f),
                            Expression.stop(13.5, 2.2f),
                            Expression.stop(16.5, 3.1f)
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
        val density = resources.displayMetrics.density
        val zoom = map.cameraPosition.zoom
        val iconScale = when {
            zoom <= 11.0 -> 0.82f
            zoom >= 15.0 -> 1.0f
            else -> 0.82f + ((zoom - 11.0) / 4.0).toFloat() * 0.18f
        }
        // Tıklama yarıçapı yalnızca aracın kendi renkli yuvarlağı kadar (mavi halka alanı hariç!)
        val busCircleHitRadiusPx = 15.0f * density * iconScale
        val queryPad = (20.0f * density).coerceAtLeast(busCircleHitRadiusPx + 4f * density)
        val busQueryBox = RectF(
            screenPt.x - queryPad,
            screenPt.y - queryPad,
            screenPt.x + queryPad,
            screenPt.y + queryPad
        )

        // 1. Öncelik: Yalnızca renkli araç yuvarlağının içine denk gelen otobüsler (parmağa en yakın merkez seçilir)
        val busHits = map.queryRenderedFeatures(busQueryBox, LYR_BUSES, LYR_GARAGE_BUSES, LYR_HL_BUS)
        if (busHits.isNotEmpty()) {
            val seenKeys = HashSet<String>(busHits.size)
            val hlNorm = highlightedPlateNorm
            var bestBus: LiveBus? = null
            var bestScore = Float.POSITIVE_INFINITY

            for (feat in busHits) {
                val key = feat.getStringProperty("busKey") ?: continue
                if (!seenKeys.add(key)) continue
                val bus = busByStableKey[key] ?: continue
                val busPt = map.projection.toScreenLocation(displayLatLngFor(bus))
                val distPx = hypot(screenPt.x - busPt.x, screenPt.y - busPt.y)
                if (distPx > busCircleHitRadiusPx) continue

                // Seçili (mavi halkalı) aracın hemen yanındaki başka bir araca dokunulduğunda
                // çakışan sınırda yanındaki aracın kolayca seçilmesi için seçili araca minik (2 dp) öncelik farkı ver
                val isCurrentlyHighlighted = hlNorm != null && normalizeTr(bus.plate) == hlNorm
                val score = distPx + if (isCurrentlyHighlighted) 2.0f * density else 0f
                if (score < bestScore) {
                    bestScore = score
                    bestBus = bus
                }
            }

            if (bestBus != null) {
                if (bestBus.plate.isNotBlank()) {
                    highlightBusTemporarily(bestBus.plate)
                    pushBusesToGpu()
                }
                showBusDetailSheet(bestBus)
                return true
            }
        }

        // 2. Öncelik: Küme (cluster — aktif veya garaj) -> dokununca yaklaşıp araçları ayır
        val clusterPad = dp(16).toFloat()
        val clusterBox = RectF(
            screenPt.x - clusterPad,
            screenPt.y - clusterPad,
            screenPt.x + clusterPad,
            screenPt.y + clusterPad
        )
        val clusterHits = map.queryRenderedFeatures(clusterBox, LYR_CLUSTERS, LYR_GARAGE_CLUSTERS)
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

        // 3. Öncelik: Duraklar (geniş 24dp dokunma alanı + parmağa en yakın durağı seçer)
        if (showStops) {
            val stopHitRadiusPx = 24.0f * density
            val stopBox = RectF(
                screenPt.x - stopHitRadiusPx,
                screenPt.y - stopHitRadiusPx,
                screenPt.x + stopHitRadiusPx,
                screenPt.y + stopHitRadiusPx
            )
            val stopHits = map.queryRenderedFeatures(stopBox, LYR_STOPS, LYR_STOPS_HALO)
            if (stopHits.isNotEmpty()) {
                val seenStopIds = HashSet<String>(stopHits.size)
                var bestStop: BusStop? = null
                var bestDistPx = Float.POSITIVE_INFINITY
                for (feat in stopHits) {
                    val stopId = feat.getStringProperty("stopId") ?: continue
                    if (!seenStopIds.add(stopId)) continue
                    val stop = snapshot.stops[stopId] ?: continue
                    val stopPt = map.projection.toScreenLocation(LatLng(stop.lat, stop.lng))
                    val distPx = hypot(screenPt.x - stopPt.x, screenPt.y - stopPt.y)
                    if (distPx <= stopHitRadiusPx && distPx < bestDistPx) {
                        bestDistPx = distPx
                        bestStop = stop
                    }
                }
                if (bestStop != null) {
                    showStopDetailSheet(bestStop)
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

    private fun displayLatLngFor(bus: LiveBus, snap: TransitSnapshot = snapshot): LatLng {
        if (bus.isGarage ||
            GarageRepository.isPhysicallyInGarage(bus.plate) ||
            GarageRepository.isInsideGarageZone(bus.plate, bus, snap)
        ) {
            return LatLng(bus.lat, bus.lng)
        }
        val snapped = headingTracker.getDisplayPosition(bus)
        return if (snapped != null && snapped.lat.isFinite() && snapped.lng.isFinite()) {
            LatLng(snapped.lat, snapped.lng)
        } else {
            LatLng(bus.lat, bus.lng)
        }
    }

    private fun pushBusesToGpu() {
        val style = mapStyle ?: return
        if (!layersReady) return

        ensureRouteIcons(style)

        val snapForRender = snapshot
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
                var followedPos: LatLng? = null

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

                    val dispPos = displayLatLngFor(bus, snapForRender)
                    if (isFollowed) followedPos = dispPos

                    val f = Feature.fromGeometry(Point.fromLngLat(dispPos.longitude, dispPos.latitude))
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
                    followedPos = followedPos
                )
            }

            if (mapStyle !== style) return@launch
            style.getSourceAs<GeoJsonSource>(SRC_BUSES)?.setGeoJson(renderData.normal)
            style.getSourceAs<GeoJsonSource>(SRC_GARAGE_BUSES)?.setGeoJson(renderData.garage)
            style.getSourceAs<GeoJsonSource>(SRC_HIGHLIGHT_BUS)?.setGeoJson(renderData.highlighted)

            val followedPos = renderData.followedPos
            if (followedPos != null) {
                mapLibreMap?.animateCamera(
                    CameraUpdateFactory.newLatLng(followedPos),
                    500
                )
            }
        }
    }

    private data class QuadrupleRender(
        val normal: FeatureCollection,
        val garage: FeatureCollection,
        val highlighted: FeatureCollection,
        val followedPos: LatLng?
    )

    // =========================================================================
    // VERİ SENKRONİZASYONU
    // =========================================================================
    private fun startPolling(
        immediate: Boolean = false,
        forceFullGeoOnFirst: Boolean = false,
        resetSocketsOnFirst: Boolean = false
    ) {
        val prevJob = pollingJob
        prevJob?.cancel()
        pollingJob = lifecycleScope.launch {
            prevJob?.cancelAndJoin()
            var firstCycle = immediate
            var firstFullGeo = forceFullGeoOnFirst
            var firstResetSockets = resetSocketsOnFirst
            while (isActive) {
                if (firstCycle) {
                    firstCycle = false
                    val fullGeo = firstFullGeo
                    val resetSock = firstResetSockets
                    firstFullGeo = false
                    firstResetSockets = false
                    val ok = triggerSync(
                        forceFullGeo = fullGeo,
                        forceAllRoutes = true,
                        resetSockets = resetSock
                    )
                    if (!ok) {
                        val retryMs = if (consecutiveFailures <= 3) RETRY_DELAY_FAST_MS else RETRY_DELAY_SLOW_MS
                        delay(retryMs)
                        firstCycle = true
                        firstFullGeo = !hasCompletedInitialSync
                        firstResetSockets = true
                        continue
                    }
                }
                delay(POLL_INTERVAL_MS)
                val ok = triggerSync(
                    forceFullGeo = !hasCompletedInitialSync,
                    forceAllRoutes = consecutiveFailures > 0,
                    resetSockets = consecutiveFailures > 0
                )
                if (!ok) {
                    val retryMs = if (consecutiveFailures <= 3) RETRY_DELAY_FAST_MS else RETRY_DELAY_SLOW_MS
                    delay(retryMs)
                    firstCycle = true
                    firstFullGeo = !hasCompletedInitialSync
                    firstResetSockets = true
                }
            }
        }
    }

    private suspend fun triggerSync(
        forceFullGeo: Boolean,
        forceAllRoutes: Boolean,
        resetSockets: Boolean = false
    ): Boolean {
        if (isSyncing) return true
        isSyncing = true
        binding.btnRefresh.alpha = 0.45f
        try {
            val result = repository.syncLive(
                forceFullGeo = forceFullGeo,
                forceAllRoutes = forceAllRoutes,
                resetSockets = resetSockets,
                onProgress = { done, total, partial ->
                    headingTracker.update(partial)
                    dosyaEstimator.update(partial, timetableDb, recordObservations = false)
                    runOnUiThread {
                        if (!isSyncing) return@runOnUiThread
                        snapshot = partial
                        displayBusState = DisplayBusState(partial.allBuses, partial.allBuses.size, 0)
                        rebuildBusIndex()
                        binding.tvStatus.text = "Yükleniyor ($done/$total hat)..."
                        pushBusesToGpu()
                    }
                }
            )
            if (!result.hasAnySuccess) {
                consecutiveFailures++
                withContext(Dispatchers.IO) { repository.evictIdleConnections() }
                val hasVisibleBuses = displayBusState.activeCount > 0 || displayBusState.garageCount > 0
                binding.tvStatus.text = if (consecutiveFailures == 1 && hasVisibleBuses) {
                    "Bağlantı yenileniyor..."
                } else {
                    "Bağlantı hatası — yeniden deneniyor"
                }
                return false
            }

            consecutiveFailures = 0
            networkLostSinceLastSync = false
            hasCompletedInitialSync = true
            lastSuccessfulSyncAtMs = SystemClock.elapsedRealtime()

            val newSnap = result.snapshot
            snapshot = newSnap
            val mergedDisplay = withContext(Dispatchers.Default) {
                GarageRepository.ensurePreloaded(applicationContext)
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
                val remoteGarageChanged = GarageRepository.syncRemoteIfNeeded(applicationContext, timetableDb, dosyaEstimator)
                if (remoteGarageChanged) {
                    withContext(Dispatchers.Main) {
                        refreshDisplayBusesFromSnapshot()
                    }
                }
            }
            rebuildBusIndex()
            updateHeaderAndChips()
            if (result.geoChanged) {
                pushRoutesAndStopsToGpu()
            }
            pushBusesToGpu()
            refreshOpenLinesSheet()
            if (activeRouteDetailNorm != null) {
                renderRouteDetailSheet(scrollToTop = false)
            }
            updateStatusText()
            return true
        } catch (ce: CancellationException) {
            // Arka plana alınma veya yeni yenileme iptali: kesinlikle bağlantı hatası değildir!
            throw ce
        } catch (_: Exception) {
            consecutiveFailures++
            withContext(Dispatchers.IO) { repository.evictIdleConnections() }
            val hasVisibleBuses = displayBusState.activeCount > 0 || displayBusState.garageCount > 0
            binding.tvStatus.text = if (consecutiveFailures == 1 && hasVisibleBuses) {
                "Bağlantı yenileniyor..."
            } else {
                "Bağlantı hatası — yeniden deneniyor"
            }
            return false
        } finally {
            isSyncing = false
            binding.btnRefresh.alpha = 1f
        }
    }

    private fun refreshDisplayBusesFromSnapshot() {
        val snap = snapshot
        lifecycleScope.launch {
            val merged = withContext(Dispatchers.Default) {
                dosyaEstimator.update(snap, timetableDb, recordObservations = false)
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
            if (bootstrapDone) {
                binding.tvStatus.text = "Güncelleniyor..."
                evictMapTilesPool()
                startPolling(
                    immediate = true,
                    forceFullGeoOnFirst = !hasCompletedInitialSync,
                    resetSocketsOnFirst = true
                )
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
            setStopLayersVisibility(showStops)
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
                    activeRouteDetailNorm != null -> {
                        closeRouteDetail(clearFilter = true)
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
        if (selectedLines.isEmpty() || activeRouteDetailNorm != null) {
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
                    matchesRouteCodeQuery(bus.line, q) ||
                    (bus.isGarage && q.length >= 2 && "GARAJ".contains(q)) ||
                    (vehicle != null && normalizeTr(vehicle.searchText).contains(q)) ||
                    (gDetail != null && (
                        gDetail.workedLines.any { matchesRouteCodeQuery(it, q) } ||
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
        val matchedRoutes = snapshot.routes.values
            .filter { matchesRouteCodeQuery(it.line, q) || normalizeTr(it.longName).contains(q) }
            .sortedWith(
                compareBy<RouteMeta> { r ->
                    val aliases = routeSearchAliases(r.line)
                    when {
                        aliases.any { it == q } -> 0
                        aliases.any { it.startsWith(q) } -> 1
                        else -> 2
                    }
                }.thenBy { it.line.lowercase(TR_LOCALE) }
            )
        val hasExactRouteQuery = matchedRoutes.any { r -> routeSearchAliases(r.line).any { it == q } } &&
            buses.none { normalizeTr(it.bus.plate).startsWith(q) }
        val lines = matchedRoutes
            .take(6)
            .map { r -> SearchResultItem.LineItem(r, busCounts[normalizeTr(r.line)] ?: 0) }

        val stops = snapshot.stops.values
            .filter { normalizeTr(it.name).contains(q) || normalizeTr(it.id) == q }
            .take(5)
            .map { SearchResultItem.StopItem(it) }

        currentSearchResults = if (hasExactRouteQuery) {
            lines + buses + stops
        } else {
            buses + lines + stops
        }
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
        if (activeRouteDetailNorm != null && activeRouteDetailNorm != normLine) {
            closeRouteDetail(clearFilter = true)
            filterChanged = true
        }
        if (selectedLines.isNotEmpty() && normLine !in selectedLines) {
            selectedLines.clear()
            filterChanged = true
        }
        if (selectedDir != "all" && selectedDir != bus.dir) {
            if (activeRouteDetailNorm == normLine) {
                activeRouteDetailDir = bus.dir
                selectedDir = bus.dir
                renderRouteDetailSheet(scrollToTop = false)
            } else {
                selectedDir = "all"
            }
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

        if (activeRouteDetailNorm != null) {
            routeDetailBehavior.state = BottomSheetBehavior.STATE_COLLAPSED
        }
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(displayLatLngFor(bus), 16.0),
            550
        )
        showBusDetailSheet(bus)
    }

    private fun focusStop(stop: BusStop) {
        if (!showStops) {
            showStops = true
            binding.chipStops.isChecked = true
            setStopLayersVisibility(true)
        }
        if (activeRouteDetailNorm != null) {
            routeDetailBehavior.state = BottomSheetBehavior.STATE_COLLAPSED
        }
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngZoom(LatLng(stop.lat, stop.lng), 16.8),
            500
        )
        showStopDetailSheet(stop)
    }

    // =========================================================================
    // HAT DETAY PANELİ (HARİTA + YÖN DEĞİŞTİR + FAVORİ + SEFER SAATLERİ + DURAKLAR)
    // =========================================================================
    private fun setupRouteDetailSheet() {
        routeDetailBehavior = BottomSheetBehavior.from(binding.routeDetailSheet)
        routeStopAdapter = RouteStopAdapter { stop ->
            focusStop(stop)
        }
        binding.rvRouteDetailStops.layoutManager = LinearLayoutManager(this)
        binding.rvRouteDetailStops.adapter = routeStopAdapter

        routeDetailBehavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState != BottomSheetBehavior.STATE_DRAGGING) {
                    syncRouteDetailListHeight()
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {
                syncRouteDetailListHeight()
            }
        })
        binding.routeDetailSheet.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (binding.routeDetailSheet.visibility == View.VISIBLE) {
                syncRouteDetailListHeight()
            }
        }

        binding.btnRouteDetailSwapDir.setOnClickListener {
            swapRouteDetailDirection()
        }
        binding.btnRouteDetailTimetable.setOnClickListener {
            openTimetableForActiveRoute()
        }
        binding.btnRouteDetailFav.setOnClickListener {
            toggleFavoriteForActiveRoute()
        }
        binding.btnRouteDetailClose.setOnClickListener {
            closeRouteDetail(clearFilter = true)
        }
    }

    /**
     * Durak listesinin (RecyclerView) yüksekliğini, ekrandaki gerçek başlangıç Y konumundan
     * görünür pencere alt sınırına (gezinme çubuğu üstüne) kadar olan tam piksel yüksekliğine eşitler.
     * Böylece panel ister yarı açık ister tam açık olsun son durak asla ekranın altına taşmaz.
     */
    private fun syncRouteDetailListHeight() {
        binding.rvRouteDetailStops.post {
            if (binding.routeDetailSheet.visibility != View.VISIBLE) return@post
            val visibleFrame = Rect()
            binding.root.getWindowVisibleDisplayFrame(visibleFrame)
            val rvLoc = IntArray(2)
            binding.rvRouteDetailStops.getLocationInWindow(rvLoc)
            val rvTopInWindow = rvLoc[1]
            val targetHeight = (visibleFrame.bottom - rvTopInWindow).coerceAtLeast(dp(80))
            val lp = binding.rvRouteDetailStops.layoutParams
            if (lp != null && lp.height != targetHeight) {
                lp.height = targetHeight
                binding.rvRouteDetailStops.layoutParams = lp
            }
        }
    }

    private fun openRouteDetail(lineCode: String, preferredDir: String? = null) {
        val norm = normalizeTr(lineCode)
        if (norm.isEmpty()) return

        val availDirs = snapshot.lines.values
            .filter { normalizeTr(it.line) == norm && (it.stops.isNotEmpty() || it.points.isNotEmpty()) }
            .map { it.dir }
            .distinct()
            .sorted()

        val chosenDir = when {
            preferredDir != null && preferredDir in availDirs -> preferredDir
            "0" in availDirs -> "0"
            availDirs.isNotEmpty() -> availDirs.first()
            else -> "0"
        }

        activeRouteDetailNorm = norm
        activeRouteDetailDir = chosenDir
        selectedLines.clear()
        selectedLines.add(norm)
        selectedDir = chosenDir

        if (!showStops) {
            showStops = true
            binding.chipStops.isChecked = true
            setStopLayersVisibility(true)
        }

        binding.filterChipsScroll.visibility = View.GONE
        binding.selectedLinesScroll.visibility = View.GONE
        binding.tvStatus.visibility = View.GONE
        binding.bottomRightControls.visibility = View.GONE
        binding.routeDetailSheet.visibility = View.VISIBLE
        binding.routeDetailSheet.post {
            if (activeRouteDetailNorm != null) {
                routeDetailBehavior.state = BottomSheetBehavior.STATE_HALF_EXPANDED
                syncRouteDetailListHeight()
            }
        }

        renderRouteDetailSheet(scrollToTop = true)
        updateHeaderAndChips()
        pushRoutesAndStopsToGpu()
        pushBusesToGpu()
        refreshOpenLinesSheet()
        fitSelectedRoutes()
    }

    private fun closeRouteDetail(clearFilter: Boolean = true) {
        if (activeRouteDetailNorm == null && binding.routeDetailSheet.visibility != View.VISIBLE) return
        activeRouteDetailNorm = null
        binding.routeDetailSheet.visibility = View.GONE
        binding.filterChipsScroll.visibility = View.VISIBLE
        binding.tvStatus.visibility = View.VISIBLE
        binding.bottomRightControls.visibility = View.VISIBLE

        if (clearFilter) {
            selectedLines.clear()
            selectedDir = "all"
        }
        onLineFilterChanged()
    }

    private fun swapRouteDetailDirection() {
        val norm = activeRouteDetailNorm ?: return
        val availDirs = snapshot.lines.values
            .filter { normalizeTr(it.line) == norm && (it.stops.isNotEmpty() || it.points.isNotEmpty()) }
            .map { it.dir }
            .distinct()
            .sorted()

        if (availDirs.size < 2) {
            Toast.makeText(this, "Bu hat tek yönlüdür", Toast.LENGTH_SHORT).show()
            return
        }
        val currIdx = availDirs.indexOf(activeRouteDetailDir)
        val nextDir = availDirs[(currIdx + 1) % availDirs.size]
        activeRouteDetailDir = nextDir
        selectedDir = nextDir

        renderRouteDetailSheet(scrollToTop = true)
        updateDirChipLabel()
        pushRoutesAndStopsToGpu()
        pushBusesToGpu()
        fitSelectedRoutes()
    }

    private fun toggleFavoriteForActiveRoute() {
        val norm = activeRouteDetailNorm ?: return
        val displayCode = snapshot.routes[norm]?.line ?: norm
        val isNowFav = FavoriteRoutesStore.toggle(this, displayCode)
        binding.btnRouteDetailFav.setImageResource(
            if (isNowFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )
        refreshOpenLinesSheet()
        Toast.makeText(
            this,
            if (isNowFav) "$displayCode favorilere eklendi" else "$displayCode favorilerden çıkarıldı",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openTimetableForActiveRoute() {
        val norm = activeRouteDetailNorm ?: return
        val displayCode = snapshot.routes[norm]?.line ?: norm
        val intent = Intent(this, TimetableActivity::class.java).apply {
            putExtra(TimetableActivity.EXTRA_ROUTE_CODE, displayCode)
        }
        startActivity(intent)
    }

    private fun renderRouteDetailSheet(scrollToTop: Boolean) {
        val norm = activeRouteDetailNorm ?: return
        val meta = snapshot.routes[norm]
        val matchingDirs = snapshot.lines.values
            .filter { normalizeTr(it.line) == norm && (it.stops.isNotEmpty() || it.points.isNotEmpty()) }
            .sortedBy { it.dir }
        val lineData = matchingDirs.firstOrNull { it.dir == activeRouteDetailDir } ?: matchingDirs.firstOrNull()

        val displayCode = meta?.line ?: lineData?.line ?: norm
        val colorInt = meta?.colorInt ?: lineData?.colorInt ?: fixRouteColor(null, displayCode)

        binding.tvRouteDetailBadge.text = displayCode
        binding.tvRouteDetailBadge.setTextColor(badgeTextColorFor(colorInt))
        (binding.tvRouteDetailBadge.background.mutate() as? GradientDrawable)?.setColor(colorInt)

        val hasTwoDirs = matchingDirs.map { it.dir }.distinct().size >= 2
        binding.btnRouteDetailSwapDir.isEnabled = hasTwoDirs
        binding.btnRouteDetailSwapDir.alpha = if (hasTwoDirs) 1f else 0.35f

        val isFav = FavoriteRoutesStore.isFavorite(this, displayCode)
        binding.btnRouteDetailFav.setImageResource(
            if (isFav) R.drawable.ic_star_filled else R.drawable.ic_star_outline
        )

        val longName = meta?.longName?.ifBlank { lineData?.longName.orEmpty() }
            ?: lineData?.longName.orEmpty()
        binding.tvRouteDetailName.text = longName.ifBlank { "$displayCode Otobüs Hattı" }

        val stops = lineData?.stops.orEmpty()
        val dirLabel = when (norm) {
            "C14" -> if (activeRouteDetailDir == "1") "NUSRAT YURDU → ELBİ KYK" else "ELBİ KYK → NUSRAT YURDU"
            "C13" -> if (activeRouteDetailDir == "1") "NUSRAT YURDU → ÇOMÜ DARDANOS" else "ÇOMÜ DARDANOS → NUSRAT YURDU"
            else -> {
                val firstStop = stops.firstOrNull()?.name.orEmpty()
                val lastStop = stops.lastOrNull()?.name.orEmpty()
                when {
                    firstStop.isNotBlank() && lastStop.isNotBlank() -> "$firstStop → $lastStop"
                    else -> resolveDirectionDestination(snapshot, norm, activeRouteDetailDir)?.let { "→ $it" }
                        ?: if (activeRouteDetailDir == "1") "Dönüş Yönü" else "Gidiş Yönü"
                }
            }
        }
        val activeBuses = lineData?.buses.orEmpty().filter { bus ->
            !bus.isGarage && !GarageRepository.isPhysicallyInGarage(bus.plate)
        }
        val busesByStopIdx = HashMap<Int, MutableList<String>>()
        if (stops.isNotEmpty() && activeBuses.isNotEmpty()) {
            for (bus in activeBuses) {
                val byId = if (bus.stopId.isNotBlank()) stops.indexOfFirst { it.id == bus.stopId } else -1
                var bestIdx = -1
                var bestDist = Int.MAX_VALUE
                for (i in stops.indices) {
                    val d = haversineMeters(bus.lat, bus.lng, stops[i].lat, stops[i].lng)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                val resolvedIdx = when {
                    byId >= 0 -> {
                        val sidDist = haversineMeters(bus.lat, bus.lng, stops[byId].lat, stops[byId].lng)
                        if (sidDist > 400 && bestIdx >= 0 && bestDist + 220 < sidDist) bestIdx else byId
                    }
                    bestIdx >= 0 && bestDist <= 1200 -> bestIdx
                    else -> -1
                }
                if (resolvedIdx in stops.indices) {
                    val plateLabel = bus.plate.trim().ifEmpty { "Otobüs" }
                    busesByStopIdx.getOrPut(resolvedIdx) { ArrayList() }.add(plateLabel)
                }
            }
        }

        val activeOnDir = activeBuses.size
        val dirMetaParts = buildList {
            add(dirLabel)
            if (stops.isNotEmpty()) add("${stops.size} durak")
            if (activeOnDir > 0) add("$activeOnDir aktif araç")
        }
        binding.tvRouteDetailDirection.text = dirMetaParts.joinToString(" • ")

        routeStopAdapter.submit(stops, colorInt, busesByStopIdx)
        if (stops.isEmpty()) {
            binding.tvRouteDetailEmpty.visibility = View.VISIBLE
            binding.rvRouteDetailStops.visibility = View.GONE
        } else {
            binding.tvRouteDetailEmpty.visibility = View.GONE
            binding.rvRouteDetailStops.visibility = View.VISIBLE
            if (scrollToTop) {
                binding.rvRouteDetailStops.scrollToPosition(0)
            }
        }
    }

    // =========================================================================
    // ALT SAYFALAR (HATLAR, OTOBÜS DETAYI, DURAK DETAYI)
    // =========================================================================
    private fun showLinesSheet() {
        val dialog = BottomSheetDialog(this)
        val sb = SheetLinesBinding.inflate(layoutInflater)
        dialog.setContentView(sb.root)

        val adapter = LineListAdapter(
            onSelectLine = { lineCode ->
                dialog.dismiss()
                openRouteDetail(lineCode)
            },
            onToggleFavorite = { lineCode ->
                FavoriteRoutesStore.toggle(this, lineCode)
                refreshOpenLinesSheet()
                if (activeRouteDetailNorm == normalizeTr(lineCode)) {
                    renderRouteDetailSheet(scrollToTop = false)
                }
            }
        )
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
            closeRouteDetail(clearFilter = true)
            selectedLines.clear()
            selectedDir = "all"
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
        val favs = FavoriteRoutesStore.all(this)
        val q = normalizeTr(lineFilterQuery)

        val rows = snapshot.routes.values
            .map { r ->
                val normCode = normalizeTr(r.line)
                LineListRow(
                    route = r,
                    activeBusCount = counts[normCode] ?: 0,
                    isSelected = normCode in selectedLines,
                    isFavorite = normCode in favs
                )
            }
            .filter { !activeOnlyInSheet || it.activeBusCount > 0 }
            .filter {
                q.isEmpty() ||
                    matchesRouteCodeQuery(it.route.line, q) ||
                    normalizeTr(it.route.longName).contains(q)
            }
            .sortedWith(
                compareBy<LineListRow> { row ->
                    if (q.isEmpty()) 0
                    else {
                        val aliases = routeSearchAliases(row.route.line)
                        when {
                            aliases.any { it == q } -> 0
                            aliases.any { it.startsWith(q) } -> 1
                            else -> 2
                        }
                    }
                }
                    .thenByDescending { it.isFavorite }
                    .thenByDescending { it.activeBusCount }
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
            val workedToday = gDetail?.workedToday != false
            val restingDays = gDetail?.restingDays ?: 0
            val shortPrevDate = gDetail?.lastWorkedDate.orEmpty()
                .takeIf { it.isNotBlank() }
                ?.let { GarageRepository.formatShortDateTr(it) }
                .orEmpty()
            b.tvBusDirection.text = when {
                workedToday -> "Garajda"
                restingDays == 1 -> "Garajda • Dün geceden beri"
                restingDays > 1 -> "Garajda • $restingDays gündür seferde değil"
                else -> "Garajda"
            }
            b.tvBusDetails.text = buildString {
                val linesList = gDetail?.workedLines.orEmpty().ifEmpty {
                    listOfNotNull(gDetail?.lastLine?.takeIf { it.isNotBlank() })
                }
                if (linesList.isNotEmpty()) {
                    val label = if (workedToday) {
                        if (linesList.size > 1) "Bugün Çalıştığı Hatlar" else "Bugün Çalıştığı Hat"
                    } else {
                        val dateTag = when {
                            restingDays == 1 -> "Dün"
                            shortPrevDate.isNotBlank() -> shortPrevDate
                            else -> "Önceki Gün"
                        }
                        if (linesList.size > 1) "Son Çalıştığı Hatlar ($dateTag)" else "Son Çalıştığı Hat ($dateTag)"
                    }
                    append("$label: ${linesList.joinToString(", ")}\n")
                }
                val dosyaTxt = gDetail?.dosyaLabel.orEmpty()
                if (dosyaTxt.isNotEmpty()) {
                    val dosyaTitle = if (workedToday) "Çalıştığı Dosya" else "Son Dosya"
                    append("$dosyaTitle: $dosyaTxt\n")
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
                    val timeVal = if (!workedToday && shortPrevDate.isNotBlank()) {
                        "$shortPrevDate • $enteredAt"
                    } else {
                        enteredAt
                    }
                    append("\n$timeTitle: $timeVal")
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
                dialog.dismiss()
                val prefDir = if (bus.isGarage) null else bus.dir
                openRouteDetail(targetLineForFilter, preferredDir = prefDir)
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

    private fun setStopLayersVisibility(visible: Boolean) {
        val v = PropertyFactory.visibility(if (visible) Property.VISIBLE else Property.NONE)
        val style = mapStyle ?: return
        style.getLayer(LYR_STOPS_HALO)?.setProperties(v)
        style.getLayer(LYR_STOPS)?.setProperties(v)
        style.getLayer(LYR_STOPS_CORE)?.setProperties(v)
    }

    private fun showStopDetailSheet(stop: BusStop) {
        val dialog = BottomSheetDialog(this)
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        val b = SheetStopDetailBinding.inflate(layoutInflater)
        dialog.setContentView(b.root)

        b.tvStopName.text = stop.name
        b.tvStopId.text = "#${stop.id}"

        val selectableAttr = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableAttr, true)

        val surfaceSubtle = ContextCompat.getColor(this, R.color.surface_subtle)
        val borderCol = ContextCompat.getColor(this, R.color.border)
        val accentCol = ContextCompat.getColor(this, R.color.accent)
        val primaryText = ContextCompat.getColor(this, R.color.text_primary)
        val mutedText = ContextCompat.getColor(this, R.color.text_muted)
        val greenCol = ContextCompat.getColor(this, R.color.green)

        val uniqueRoutes = stop.routeList()
            .distinctBy { normalizeTr(it) }
            .sortedWith(
                compareBy<String>(
                    { it.takeWhile { c -> !c.isDigit() }.uppercase(TR_LOCALE) },
                    { it.filter { c -> c.isDigit() }.toIntOrNull() ?: Int.MAX_VALUE },
                    { normalizeTr(it) }
                )
            )

        val allApproaching = findApproachingBuses(snapshot, stop, limit = 40)
        val selectedFilterLines = LinkedHashSet<String>() // Durak içi çoklu hat filtresi

        var activeBottomSheet: FrameLayout? = null
        var activeCoordinator: View? = null
        var activeBehavior: BottomSheetBehavior<FrameLayout>? = null
        var sheetContentHeight = 0
        var sheetPeekHeight = 0
        var effectiveNavBottom = 0
        var isExpandedScrollMode = false

        fun syncApproachingScrollHeight(expanded: Boolean = isExpandedScrollMode) {
            b.root.post {
                if (b.approachingScrollView.visibility != View.VISIBLE) return@post
                if (sheetContentHeight <= 0 || sheetPeekHeight <= 0) return@post
                val scrollTop = b.approachingScrollView.top.takeIf { it > 0 } ?: dp(104)
                val targetContainerH = if (expanded) sheetContentHeight else sheetPeekHeight
                val targetScrollH = (targetContainerH - effectiveNavBottom - scrollTop)
                    .coerceAtLeast(dp(96))
                val lp = b.approachingScrollView.layoutParams
                if (lp != null && lp.height != targetScrollH) {
                    lp.height = targetScrollH
                    b.approachingScrollView.layoutParams = lp
                }
            }
        }

        fun applySheetMetrics() {
            val bottomSheet = activeBottomSheet ?: return
            val behavior = activeBehavior ?: return
            val actInsets = ViewCompat.getRootWindowInsets(window.decorView)
            val dlgInsets = ViewCompat.getRootWindowInsets(bottomSheet)
            val statusBarTop = maxOf(
                actInsets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0,
                dlgInsets?.getInsets(WindowInsetsCompat.Type.statusBars())?.top ?: 0
            )
            val navBarBottom = maxOf(
                actInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0,
                dlgInsets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
            )
            // Klavyeden etkilenmeyen tam ekran ölçümü + Android 10-14 / Android 15 (edge-to-edge) uyumu
            val decorH = window.decorView.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
            val decorLoc = IntArray(2)
            window.decorView.getLocationOnScreen(decorLoc)
            val statusBottomOnScreen = decorLoc[1] + statusBarTop
            val navTopOnScreen = decorLoc[1] + decorH - navBarBottom

            val coord = activeCoordinator
            val coordH = coord?.height?.takeIf { it > 0 } ?: decorH
            val topOverlap: Int
            val bottomOverlap: Int
            if (coord != null && coord.height > 0) {
                val coordLoc = IntArray(2)
                coord.getLocationOnScreen(coordLoc)
                val coordTop = coordLoc[1]
                val coordBottom = coordTop + coordH
                topOverlap = (statusBottomOnScreen - coordTop).coerceIn(0, statusBarTop)
                bottomOverlap = (coordBottom - navTopOnScreen).coerceIn(0, navBarBottom)
            } else {
                topOverlap = statusBarTop
                bottomOverlap = navBarBottom
            }

            val contentH = (coordH - topOverlap).coerceAtLeast(dp(360))
            val usableH = (coordH - topOverlap - bottomOverlap).coerceAtLeast(dp(300))
            val peekH = (usableH * 0.50f).toInt() + bottomOverlap
            val extraBottomPad = (bottomOverlap - bottomSheet.paddingBottom).coerceAtLeast(0)

            sheetContentHeight = contentH
            sheetPeekHeight = peekH
            effectiveNavBottom = maxOf(bottomOverlap, bottomSheet.paddingBottom)

            if (b.root.paddingBottom != extraBottomPad) {
                b.root.setPadding(b.root.paddingLeft, b.root.paddingTop, b.root.paddingRight, extraBottomPad)
            }
            if (bottomSheet.layoutParams.height != contentH) {
                bottomSheet.layoutParams = bottomSheet.layoutParams.apply { height = contentH }
            }
            behavior.maxHeight = contentH
            behavior.peekHeight = peekH
            syncApproachingScrollHeight(isExpandedScrollMode)
        }

        fun renderApproachingList() {
            b.approachingContainer.removeAllViews()
            val shown = if (selectedFilterLines.isEmpty()) {
                allApproaching
            } else {
                allApproaching.filter { normalizeTr(it.bus.line) in selectedFilterLines }
            }

            if (shown.isNotEmpty()) {
                b.tvApproachingCount.text = "${shown.size} araç"
                b.tvApproachingCount.visibility = View.VISIBLE
                b.tvApproachingEmpty.visibility = View.GONE
                b.approachingScrollView.visibility = View.VISIBLE

                for ((idx, item) in shown.withIndex()) {
                    val routeColor = snapshot.routes[normalizeTr(item.bus.line)]?.colorInt
                        ?: fixRouteColor(null, item.bus.line)

                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setBackgroundResource(R.drawable.bg_input)
                        setPadding(dp(10), dp(7), dp(12), dp(7))
                        if (selectableAttr.resourceId != 0) {
                            foreground = ContextCompat.getDrawable(this@MainActivity, selectableAttr.resourceId)
                            clipToOutline = true
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx < shown.lastIndex) bottomMargin = dp(6)
                        }
                        setOnClickListener {
                            dialog.dismiss()
                            focusBus(item.bus)
                        }
                    }

                    val badge = TextView(this).apply {
                        text = item.bus.line
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        minWidth = dp(40)
                        setTextColor(badgeTextColorFor(routeColor))
                        setPadding(dp(7), dp(3), dp(7), dp(3))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(7).toFloat()
                            setColor(routeColor)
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

                    val middle = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(10)
                        }
                    }
                    val tvDest = TextView(this).apply {
                        text = item.bus.destinationLabel
                        setTextColor(primaryText)
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    val tvMeta = TextView(this).apply {
                        text = plateLine
                        setTextColor(mutedText)
                        textSize = 11f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    middle.addView(tvDest)
                    middle.addView(tvMeta)

                    val distTxt = if (item.distanceMeters >= 1000) {
                        String.format(Locale.US, "%.1f km", item.distanceMeters / 1000.0)
                    } else {
                        "${item.distanceMeters} m"
                    }
                    val isAtStop = item.stopsAway == 0
                    val rightCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.END
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginStart = dp(8)
                        }
                    }
                    val tvAway = TextView(this).apply {
                        text = if (isAtStop) "Durakta" else "${item.stopsAway} durak"
                        setTextColor(if (isAtStop) greenCol else accentCol)
                        textSize = 12f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                    }
                    val tvDist = TextView(this).apply {
                        text = distTxt
                        setTextColor(mutedText)
                        textSize = 10.5f
                        maxLines = 1
                    }
                    rightCol.addView(tvAway)
                    rightCol.addView(tvDist)

                    row.addView(badge)
                    row.addView(middle)
                    row.addView(rightCol)
                    b.approachingContainer.addView(row)
                }
            } else {
                b.tvApproachingCount.visibility = View.GONE
                b.tvApproachingEmpty.text = if (selectedFilterLines.isNotEmpty()) {
                    "Seçili hatlardan yaklaşan aktif araç yok."
                } else {
                    "Şu an bu durağa yaklaşan aktif araç yok."
                }
                b.tvApproachingEmpty.visibility = View.VISIBLE
                b.approachingScrollView.visibility = View.GONE
            }

            b.approachingScrollView.scrollTo(0, 0)
            syncApproachingScrollHeight(isExpandedScrollMode)
        }

        // Duraktan geçen hat kapsülleri (çoklu seçim -> yalnızca yaklaşan araçları filtreler, hat sayfasına gitmez)
        class RoutePillViews(
            val normCode: String,
            val color: Int,
            val container: LinearLayout,
            val dot: View,
            val label: TextView
        )
        val pillViews = ArrayList<RoutePillViews>(uniqueRoutes.size)

        fun updateRoutePillsUi() {
            for (pv in pillViews) {
                val selected = pv.normCode in selectedFilterLines
                pv.container.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(13).toFloat()
                    if (selected) {
                        setColor(pv.color)
                        setStroke(dp(1), pv.color)
                    } else {
                        setColor(surfaceSubtle)
                        setStroke(dp(1), borderCol)
                    }
                }
                val txtColor = if (selected) badgeTextColorFor(pv.color) else primaryText
                pv.label.setTextColor(txtColor)
                pv.dot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (selected) txtColor else pv.color)
                }
            }
            if (selectedFilterLines.isEmpty()) {
                b.tvStopRoutesHint.visibility = View.GONE
                b.tvStopRoutesHint.setOnClickListener(null)
            } else {
                b.tvStopRoutesHint.text = "× Temizle (${selectedFilterLines.size})"
                b.tvStopRoutesHint.setTextColor(accentCol)
                b.tvStopRoutesHint.typeface = Typeface.DEFAULT_BOLD
                b.tvStopRoutesHint.visibility = View.VISIBLE
                b.tvStopRoutesHint.setOnClickListener {
                    selectedFilterLines.clear()
                    updateRoutePillsUi()
                    renderApproachingList()
                }
            }
        }

        if (uniqueRoutes.isEmpty()) {
            b.stopRoutesSection.visibility = View.GONE
        } else {
            b.stopRoutesSection.visibility = View.VISIBLE
            for ((idx, lineCode) in uniqueRoutes.withIndex()) {
                val normCode = normalizeTr(lineCode)
                val color = snapshot.routes[normCode]?.colorInt ?: fixRouteColor(null, lineCode)

                val pill = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(26)
                    setPadding(dp(8), dp(2), dp(9), dp(2))
                    if (selectableAttr.resourceId != 0) {
                        foreground = ContextCompat.getDrawable(this@MainActivity, selectableAttr.resourceId)
                        clipToOutline = true
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        dp(26)
                    ).apply {
                        if (idx < uniqueRoutes.lastIndex) marginEnd = dp(5)
                    }
                    setOnClickListener {
                        if (normCode in selectedFilterLines) {
                            selectedFilterLines.remove(normCode)
                        } else {
                            selectedFilterLines.add(normCode)
                        }
                        updateRoutePillsUi()
                        renderApproachingList()
                    }
                }

                val dot = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                        marginEnd = dp(5)
                    }
                }

                val label = TextView(this).apply {
                    text = lineCode
                    textSize = 11.5f
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 1
                }

                pill.addView(dot)
                pill.addView(label)
                b.stopRoutesRow.addView(pill)
                pillViews.add(RoutePillViews(normCode, color, pill, dot, label))
            }
            updateRoutePillsUi()
        }

        renderApproachingList()

        dialog.setOnShowListener {
            val bottomSheet = dialog.findViewById<FrameLayout>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            val coordinator = dialog.findViewById<View>(
                com.google.android.material.R.id.coordinator
            )
            bottomSheet.setBackgroundColor(Color.TRANSPARENT)

            val behavior = BottomSheetBehavior.from(bottomSheet)
            activeBottomSheet = bottomSheet
            activeCoordinator = coordinator
            activeBehavior = behavior

            behavior.isFitToContents = true
            behavior.isHideable = true
            behavior.skipCollapsed = false

            applySheetMetrics()
            behavior.state = BottomSheetBehavior.STATE_COLLAPSED

            ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
                applySheetMetrics()
                insets
            }
            coordinator?.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if ((bottom - top) != (oldBottom - oldTop)) {
                    applySheetMetrics()
                }
            }

            behavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
                override fun onStateChanged(sheet: View, newState: Int) {
                    when (newState) {
                        BottomSheetBehavior.STATE_EXPANDED -> {
                            isExpandedScrollMode = true
                            syncApproachingScrollHeight(true)
                        }
                        BottomSheetBehavior.STATE_COLLAPSED -> {
                            isExpandedScrollMode = false
                            syncApproachingScrollHeight(false)
                        }
                    }
                }

                override fun onSlide(sheet: View, slideOffset: Float) {
                    if (slideOffset > 0.01f && !isExpandedScrollMode) {
                        isExpandedScrollMode = true
                        syncApproachingScrollHeight(true)
                    }
                }
            })

            b.root.post {
                applySheetMetrics()
                if (behavior.state != BottomSheetBehavior.STATE_EXPANDED &&
                    behavior.state != BottomSheetBehavior.STATE_DRAGGING &&
                    behavior.state != BottomSheetBehavior.STATE_SETTLING &&
                    behavior.state != BottomSheetBehavior.STATE_HIDDEN
                ) {
                    behavior.state = BottomSheetBehavior.STATE_COLLAPSED
                }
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
        openRouteDetail(lineCode)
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
        val bottomPad = if (activeRouteDetailNorm != null) {
            (resources.displayMetrics.heightPixels * 0.48f).toInt() + dp(24)
        } else {
            dp(72)
        }
        val topPad = if (activeRouteDetailNorm != null) dp(84) else dp(120)
        mapLibreMap?.animateCamera(
            CameraUpdateFactory.newLatLngBounds(builder.build(), dp(40), topPad, dp(40), bottomPad),
            550
        )
    }

    private fun hideKeyboard() {
        binding.etSearch.clearFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
