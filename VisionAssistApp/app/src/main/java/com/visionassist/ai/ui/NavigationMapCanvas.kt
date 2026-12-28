package com.visionassist.ai.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.visionassist.ai.R
import com.visionassist.ai.core.DetectedObstacle
import com.visionassist.ai.core.ProximityLevel
import com.visionassist.ai.navigation.GeoPoint
import com.visionassist.ai.navigation.WalkingRoute
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class CameraPipBorderState {
    DISABLED,
    CLEAR,
    NEAR_HAZARD,
    IMMEDIATE_HAZARD
}

internal fun resolveCameraPipBorderState(
    cameraGranted: Boolean,
    visionHealthy: Boolean,
    isVisionActive: Boolean,
    topObstacle: DetectedObstacle?
): CameraPipBorderState {
    if (!cameraGranted || !visionHealthy || !isVisionActive) {
        return CameraPipBorderState.DISABLED
    }
    return when (topObstacle?.proximityLevel) {
        ProximityLevel.IMMEDIATE -> CameraPipBorderState.IMMEDIATE_HAZARD
        ProximityLevel.NEAR -> CameraPipBorderState.NEAR_HAZARD
        else -> CameraPipBorderState.CLEAR
    }
}

internal fun extractRoutePolylinePoints(route: WalkingRoute?): List<GeoPoint> {
    if (route == null) {
        return emptyList()
    }
    if (route.overviewPolylinePoints.size >= 2) {
        return route.overviewPolylinePoints
    }
    return listOf(
        route.origin,
        GeoPoint(
            latitude = route.destination.latitude,
            longitude = route.destination.longitude
        )
    )
}

@Serializable
internal data class MapLatLngDto(
    val lat: Double,
    val lng: Double
)

@Serializable
internal data class MapDestinationDto(
    val lat: Double,
    val lng: Double,
    val label: String
)

@Serializable
internal data class MapRouteDto(
    val origin: MapLatLngDto,
    val destination: MapDestinationDto,
    val startLabel: String,
    val endLabel: String,
    val points: List<MapLatLngDto>
)

@Serializable
internal data class MapStatePayloadDto(
    val userLocation: MapLatLngDto? = null,
    val route: MapRouteDto? = null,
    val recenterToken: Int = 0,
    val topPaddingPx: Int = 0,
    val rightPaddingPx: Int = 0,
    val bottomPaddingPx: Int = 0
)

private val mapBridgeJson = Json {
    encodeDefaults = true
}

private const val DEFAULT_REGION_CODE = "JO"
private const val MAP_BASE_URL = "https://visionassist.local/"
private const val BLANK_URL = "about:blank"
private const val JS_BRIDGE_NAME = "VisionMapBridge"

private fun GeoPoint.toFiniteLatLngDtoOrNull(): MapLatLngDto? {
    return if (latitude.isFinite() && longitude.isFinite()) {
        MapLatLngDto(lat = latitude, lng = longitude)
    } else {
        null
    }
}

internal fun buildMapStateJson(
    userLocation: GeoPoint?,
    activeRoute: WalkingRoute?,
    startLabel: String,
    endLabel: String,
    recenterToken: Int,
    topPaddingPx: Int,
    rightPaddingPx: Int,
    bottomPaddingPx: Int
): String {
    val userDto = userLocation?.toFiniteLatLngDtoOrNull()
    val routeDto = activeRoute?.let { route ->
        val originDto = route.origin.toFiniteLatLngDtoOrNull()
        val destFinite = route.destination.latitude.isFinite() && route.destination.longitude.isFinite()
        if (originDto == null || !destFinite) {
            null
        } else {
            val destDto = MapDestinationDto(
                lat = route.destination.latitude,
                lng = route.destination.longitude,
                label = route.destination.resolvedName.ifBlank { endLabel }
            )
            val polylineDtos = extractRoutePolylinePoints(route)
                .mapNotNull { it.toFiniteLatLngDtoOrNull() }
                .ifEmpty {
                    listOf(
                        originDto,
                        MapLatLngDto(lat = destDto.lat, lng = destDto.lng)
                    )
                }
            MapRouteDto(
                origin = originDto,
                destination = destDto,
                startLabel = startLabel,
                endLabel = endLabel,
                points = polylineDtos
            )
        }
    }

    val payload = MapStatePayloadDto(
        userLocation = userDto,
        route = routeDto,
        recenterToken = recenterToken,
        topPaddingPx = topPaddingPx.coerceAtLeast(0),
        rightPaddingPx = rightPaddingPx.coerceAtLeast(0),
        bottomPaddingPx = bottomPaddingPx.coerceAtLeast(0)
    )
    return mapBridgeJson.encodeToString(payload)
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
}

internal fun buildMapsJsHtml(
    apiKey: String,
    languageCode: String,
    regionCode: String = DEFAULT_REGION_CODE
): String {
    val safeLang = if (languageCode.trim().lowercase(Locale.US).startsWith("ar")) "ar" else "en"
    val safeDir = if (safeLang == "ar") "rtl" else "ltr"
    val sanitizedRegion = regionCode
        .trim()
        .uppercase(Locale.US)
        .filter { it in 'A'..'Z' }
        .take(2)
        .ifEmpty { DEFAULT_REGION_CODE }
    val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
    val scriptSrc = "https://maps.googleapis.com/maps/api/js?key=$encodedKey&v=weekly&language=$safeLang&region=$sanitizedRegion&callback=initVisionMap"

    return """
<!DOCTYPE html>
<html lang="$safeLang" dir="$safeDir">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no" />
  <style>
    html, body, #map {
      width: 100vw;
      height: 100vh;
      margin: 0;
      padding: 0;
      overflow: hidden;
      background: #0E1116;
    }
    .va-user-dot-wrap {
      position: relative;
      width: 34px;
      height: 34px;
      display: flex;
      align-items: center;
      justify-content: center;
      transform: translateY(50%);
      pointer-events: none;
    }
    .va-user-dot-halo {
      position: absolute;
      width: 32px;
      height: 32px;
      border-radius: 50%;
      background: rgba(37, 99, 235, 0.28);
    }
    .va-user-dot-core {
      position: relative;
      width: 16px;
      height: 16px;
      border-radius: 50%;
      background: #2563EB;
      border: 3px solid #FFFFFF;
      box-sizing: border-box;
      box-shadow: 0 0 10px rgba(37, 99, 235, 0.85);
    }
  </style>
</head>
<body>
  <div id="map"></div>
  <script>
    (function () {
      let map = null;
      let MapClass = null;
      let PolylineClass = null;
      let AdvancedMarkerElementClass = null;
      let PinElementClass = null;
      let LatLngBoundsClass = null;
      let mapReady = false;
      let userMarker = null;
      let startMarker = null;
      let endMarker = null;
      let routePolyline = null;
      let lastRouteSignature = null;
      let hasCenteredStandby = false;
      let lastRecenterToken = 0;

      window.__pendingState = null;

      window.gm_authFailure = () => {
        if (window.VisionMapBridge) {
          window.VisionMapBridge.onMapAuthFailure();
        }
      };

      function createUserLocationDot() {
        const wrap = document.createElement("div");
        wrap.className = "va-user-dot-wrap";
        const halo = document.createElement("div");
        halo.className = "va-user-dot-halo";
        const core = document.createElement("div");
        core.className = "va-user-dot-core";
        wrap.appendChild(halo);
        wrap.appendChild(core);
        return wrap;
      }

      function clearRouteVisuals() {
        if (routePolyline) {
          routePolyline.setMap(null);
          routePolyline = null;
        }
        if (startMarker) {
          startMarker.map = null;
          startMarker = null;
        }
        if (endMarker) {
          endMarker.map = null;
          endMarker = null;
        }
        lastRouteSignature = null;
      }

      function computeBoundsPadding(state) {
        const dpr = window.devicePixelRatio || 1;
        const vw = window.innerWidth || 360;
        const vh = window.innerHeight || 640;
        const top = Math.min(
          Math.max(16, Math.round((state.topPaddingPx || 0) / dpr)),
          Math.floor(vh * 0.30)
        );
        const right = Math.min(
          Math.max(16, Math.round((state.rightPaddingPx || 0) / dpr)),
          Math.floor(vw * 0.45)
        );
        const bottom = Math.min(
          Math.max(16, Math.round((state.bottomPaddingPx || 0) / dpr)),
          Math.floor(vh * 0.40)
        );
        return { top: top, right: right, bottom: bottom, left: 32 };
      }

      function fitRouteBounds(route, state) {
        const bounds = new LatLngBoundsClass();
        const pts = (route.points && route.points.length >= 2)
          ? route.points
          : [route.origin, route.destination];
        for (let i = 0; i < pts.length; i++) {
          bounds.extend({ lat: pts[i].lat, lng: pts[i].lng });
        }
        bounds.extend({ lat: route.origin.lat, lng: route.origin.lng });
        bounds.extend({ lat: route.destination.lat, lng: route.destination.lng });
        map.fitBounds(bounds, computeBoundsPadding(state));
      }

      function applyState(state) {
        if (!mapReady || !map || !state) return;

        if (state.userLocation &&
            typeof state.userLocation.lat === "number" &&
            typeof state.userLocation.lng === "number") {
          const userLatLng = { lat: state.userLocation.lat, lng: state.userLocation.lng };
          if (!userMarker) {
            userMarker = new AdvancedMarkerElementClass({
              map: map,
              position: userLatLng,
              zIndex: 30
            });
            userMarker.append(createUserLocationDot());
          } else {
            userMarker.position = userLatLng;
            userMarker.map = map;
          }
        } else if (userMarker) {
          userMarker.map = null;
        }

        if (state.route && state.route.origin && state.route.destination) {
          const route = state.route;
          const originPos = { lat: route.origin.lat, lng: route.origin.lng };
          const destPos = { lat: route.destination.lat, lng: route.destination.lng };
          const pathPoints = (route.points && route.points.length >= 2)
            ? route.points.map(function (p) { return { lat: p.lat, lng: p.lng }; })
            : [originPos, destPos];

          if (!routePolyline) {
            routePolyline = new PolylineClass({
              path: pathPoints,
              strokeColor: "#2563EB",
              strokeOpacity: 0.95,
              strokeWeight: 6,
              geodesic: true,
              map: map
            });
          } else {
            routePolyline.setPath(pathPoints);
            routePolyline.setMap(map);
          }

          if (!startMarker) {
            const startPin = new PinElementClass({
              background: "#16A34A",
              borderColor: "#FFFFFF",
              glyphColor: "#FFFFFF"
            });
            startMarker = new AdvancedMarkerElementClass({
              map: map,
              position: originPos,
              title: route.startLabel || "",
              zIndex: 20
            });
            startMarker.append(startPin);
          } else {
            startMarker.position = originPos;
            startMarker.title = route.startLabel || "";
            startMarker.map = map;
          }

          const destTitle = route.destination.label || route.endLabel || "";
          if (!endMarker) {
            const endPin = new PinElementClass({
              background: "#DC2626",
              borderColor: "#FFFFFF",
              glyphColor: "#FFFFFF"
            });
            endMarker = new AdvancedMarkerElementClass({
              map: map,
              position: destPos,
              title: destTitle,
              zIndex: 25
            });
            endMarker.append(endPin);
          } else {
            endMarker.position = destPos;
            endMarker.title = destTitle;
            endMarker.map = map;
          }

          const routeSignature = [
            originPos.lat.toFixed(6),
            originPos.lng.toFixed(6),
            destPos.lat.toFixed(6),
            destPos.lng.toFixed(6),
            pathPoints.length
          ].join("|");

          if (routeSignature !== lastRouteSignature) {
            lastRouteSignature = routeSignature;
            fitRouteBounds(route, state);
          }
        } else {
          clearRouteVisuals();
        }

        if (!state.route && state.userLocation && !hasCenteredStandby) {
          hasCenteredStandby = true;
          map.setCenter({ lat: state.userLocation.lat, lng: state.userLocation.lng });
          map.setZoom(16);
        }

        if (typeof state.recenterToken === "number" && state.recenterToken !== lastRecenterToken) {
          lastRecenterToken = state.recenterToken;
          if (state.userLocation) {
            map.panTo({ lat: state.userLocation.lat, lng: state.userLocation.lng });
            const currentZoom = map.getZoom();
            if (typeof currentZoom !== "number" || currentZoom < 16) {
              map.setZoom(16);
            }
          } else if (state.route) {
            fitRouteBounds(state.route, state);
          }
        }
      }

      window.updateVisionMapState = function (state) {
        if (!state) return;
        if (!mapReady) {
          window.__pendingState = state;
          return;
        }
        applyState(state);
      };

      window.initVisionMap = async function () {
        try {
          const { Map, Polyline } = await google.maps.importLibrary("maps");
          const { AdvancedMarkerElement, PinElement } = await google.maps.importLibrary("marker");
          const { LatLngBounds } = await google.maps.importLibrary("core");
          MapClass = Map;
          PolylineClass = Polyline;
          AdvancedMarkerElementClass = AdvancedMarkerElement;
          PinElementClass = PinElement;
          LatLngBoundsClass = LatLngBounds;

          map = new MapClass(document.getElementById("map"), {
            center: { lat: 31.9539, lng: 35.9106 },
            zoom: 11,
            mapId: "DEMO_MAP_ID",
            internalUsageAttributionIds: ["gmp_git_agentskills_v1"],
            disableDefaultUI: true,
            gestureHandling: "greedy",
            clickableIcons: false
          });

          mapReady = true;
          if (window.VisionMapBridge) {
            window.VisionMapBridge.onMapReady();
          }
          if (window.__pendingState) {
            const pending = window.__pendingState;
            window.__pendingState = null;
            applyState(pending);
          }
        } catch (err) {
          if (window.VisionMapBridge) {
            window.VisionMapBridge.onMapLoadError();
          }
        }
      };
    })();
  </script>
  <script async defer
    src="$scriptSrc"
    onerror="if (window.VisionMapBridge) { window.VisionMapBridge.onMapLoadError(); }">
  </script>
</body>
</html>
""".trimIndent()
}

private class VisionMapJsBridge(
    private val mainHandler: Handler,
    private val onReady: () -> Unit,
    private val onAuthFailure: () -> Unit,
    private val onLoadError: () -> Unit
) {
    @JavascriptInterface
    fun onMapReady() {
        mainHandler.post(onReady)
    }

    @JavascriptInterface
    fun onMapAuthFailure() {
        mainHandler.post(onAuthFailure)
    }

    @JavascriptInterface
    fun onMapLoadError() {
        mainHandler.post(onLoadError)
    }
}

@Composable
internal fun NavigationMapCanvas(
    apiKey: String,
    languageCode: String,
    networkHealthy: Boolean,
    activeRoute: WalkingRoute?,
    userLocation: GeoPoint?,
    recenterSignal: Int,
    topPaddingPx: Int,
    rightPaddingPx: Int,
    bottomPaddingPx: Int,
    modifier: Modifier = Modifier
) {
    val trimmedApiKey = apiKey.trim()
    var mapLoadedOnce by remember(trimmedApiKey, languageCode) { mutableStateOf(false) }
    var mapAuthFailed by remember(trimmedApiKey, languageCode) { mutableStateOf(false) }
    var mapLoadFailed by remember(trimmedApiKey, languageCode) { mutableStateOf(false) }

    LaunchedEffect(networkHealthy) {
        if (networkHealthy && mapLoadFailed && !mapAuthFailed) {
            mapLoadFailed = false
        }
    }

    val showFallback = trimmedApiKey.isEmpty() ||
        (!networkHealthy && !mapLoadedOnce) ||
        mapAuthFailed ||
        mapLoadFailed

    if (showFallback) {
        val density = LocalDensity.current
        val topPadDp = with(density) { topPaddingPx.coerceAtLeast(0).toDp() }
        val bottomPadDp = with(density) { bottomPaddingPx.coerceAtLeast(0).toDp() }
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(Color(0xFF0E1116))
                .padding(
                    top = topPadDp,
                    bottom = bottomPadDp,
                    start = 24.dp,
                    end = 24.dp
                ),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.status_map_unavailable),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFFBBF24),
                    textAlign = TextAlign.Center
                )
                if (trimmedApiKey.isEmpty()) {
                    Text(
                        text = stringResource(R.string.status_maps_key_missing),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFCBD5E1),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
        return
    }

    GoogleMapsJsWebView(
        apiKey = trimmedApiKey,
        languageCode = languageCode,
        activeRoute = activeRoute,
        userLocation = userLocation,
        recenterSignal = recenterSignal,
        topPaddingPx = topPaddingPx,
        rightPaddingPx = rightPaddingPx,
        bottomPaddingPx = bottomPaddingPx,
        onMapReady = {
            mapLoadedOnce = true
            mapLoadFailed = false
        },
        onMapAuthFailure = {
            mapAuthFailed = true
        },
        onMapLoadError = {
            if (!mapLoadedOnce) {
                mapLoadFailed = true
            }
        },
        modifier = modifier
    )
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun GoogleMapsJsWebView(
    apiKey: String,
    languageCode: String,
    activeRoute: WalkingRoute?,
    userLocation: GeoPoint?,
    recenterSignal: Int,
    topPaddingPx: Int,
    rightPaddingPx: Int,
    bottomPaddingPx: Int,
    onMapReady: () -> Unit,
    onMapAuthFailure: () -> Unit,
    onMapLoadError: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val startLabel = stringResource(R.string.map_marker_start)
    val endLabel = stringResource(R.string.map_marker_destination)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val disposed = remember(context, apiKey, languageCode) { AtomicBoolean(false) }

    var webViewReady by remember(context, apiKey, languageCode) { mutableStateOf(false) }
    var mapJsReady by remember(context, apiKey, languageCode) { mutableStateOf(false) }

    val webView = remember(context, apiKey, languageCode) {
        val html = buildMapsJsHtml(
            apiKey = apiKey,
            languageCode = languageCode,
            regionCode = DEFAULT_REGION_CODE
        )
        runCatching {
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(android.graphics.Color.parseColor("#0E1116"))
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = false
                    @Suppress("DEPRECATION")
                    databaseEnabled = false
                    allowFileAccess = false
                    allowContentAccess = false
                    cacheMode = WebSettings.LOAD_NO_CACHE
                    builtInZoomControls = false
                    displayZoomControls = false
                }
                addJavascriptInterface(
                    VisionMapJsBridge(
                        mainHandler = mainHandler,
                        onReady = {
                            if (!disposed.get()) {
                                mapJsReady = true
                                webViewReady = true
                                onMapReady()
                            }
                        },
                        onAuthFailure = {
                            if (!disposed.get()) {
                                onMapAuthFailure()
                            }
                        },
                        onLoadError = {
                            if (!disposed.get()) {
                                onMapLoadError()
                            }
                        }
                    ),
                    JS_BRIDGE_NAME
                )
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean = true

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!disposed.get() && url != null && url != BLANK_URL) {
                            webViewReady = true
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (!disposed.get() && request?.isForMainFrame == true) {
                            onMapLoadError()
                        }
                    }
                }
                loadDataWithBaseURL(
                    MAP_BASE_URL,
                    html,
                    "text/html",
                    "UTF-8",
                    null
                )
            }
        }.getOrNull()
    }

    if (webView == null) {
        LaunchedEffect(Unit) {
            onMapLoadError()
        }
        Box(modifier = modifier.fillMaxSize().background(Color(0xFF0E1116)))
        return
    }

    DisposableEffect(webView) {
        onDispose {
            disposed.set(true)
            runCatching {
                webView.removeJavascriptInterface(JS_BRIDGE_NAME)
                webView.stopLoading()
                webView.loadUrl(BLANK_URL)
                webView.removeAllViews()
                webView.destroy()
            }
        }
    }

    LaunchedEffect(
        webView,
        webViewReady,
        mapJsReady,
        activeRoute,
        userLocation,
        recenterSignal,
        topPaddingPx,
        rightPaddingPx,
        bottomPaddingPx,
        startLabel,
        endLabel
    ) {
        if (!webViewReady || disposed.get()) return@LaunchedEffect
        val stateJson = buildMapStateJson(
            userLocation = userLocation,
            activeRoute = activeRoute,
            startLabel = startLabel,
            endLabel = endLabel,
            recenterToken = recenterSignal,
            topPaddingPx = topPaddingPx,
            rightPaddingPx = rightPaddingPx,
            bottomPaddingPx = bottomPaddingPx
        )
        runCatching {
            webView.evaluateJavascript("window.updateVisionMapState($stateJson);", null)
        }
    }

    AndroidView(
        factory = { webView },
        modifier = modifier.fillMaxSize()
    )
}
