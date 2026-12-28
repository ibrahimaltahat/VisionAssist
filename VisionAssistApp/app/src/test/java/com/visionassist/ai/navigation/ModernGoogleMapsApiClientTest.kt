package com.visionassist.ai.navigation

import com.visionassist.ai.audio.DefaultAudioPriorityManager
import com.visionassist.ai.audio.HapticsPort
import com.visionassist.ai.audio.TtsPort
import com.visionassist.ai.audio.TtsQueueMode
import com.visionassist.ai.audio.TtsUtteranceListener
import com.visionassist.ai.core.AppSessionState
import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import com.visionassist.ai.fault.PermissionFaultHandler
import com.visionassist.ai.voice.DefaultVoiceController
import com.visionassist.ai.voice.SessionLifecycleCallbacks
import com.visionassist.ai.voice.SttPort
import com.visionassist.ai.voice.SttResult
import com.visionassist.ai.voice.VoskGrammarMode
import com.visionassist.ai.voice.WakeWordListener
import com.visionassist.ai.voice.WakeWordPort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class ModernGoogleMapsApiClientTest {

    private class FakeModernGoogleMapsService : ModernGoogleMapsRetrofitService {
        val searchTextCalls = mutableListOf<Triple<String, String, PlacesTextSearchRequestDto>>()
        val searchDestinationsCalls = mutableListOf<Triple<String, String, GeocodeDestinationsRequestDto>>()
        val geocodeAddressCalls = mutableListOf<AddressCall>()
        val computeRoutesCalls = mutableListOf<Triple<String, String, ComputeRoutesRequestDto>>()

        var onSearchText: suspend (PlacesTextSearchRequestDto) -> PlacesTextSearchResponseDto = {
            PlacesTextSearchResponseDto()
        }
        var onSearchDestinations: suspend (GeocodeDestinationsRequestDto) -> GeocodeDestinationsResponseDto = {
            GeocodeDestinationsResponseDto()
        }
        var onGeocodeAddress: suspend (String, String, String) -> GeocodeAddressV4ResponseDto = { _, _, _ ->
            GeocodeAddressV4ResponseDto()
        }
        var onComputeRoutes: suspend (ComputeRoutesRequestDto) -> ComputeRoutesResponseDto = {
            ComputeRoutesResponseDto()
        }

        data class AddressCall(
            val addressQuery: String,
            val regionCode: String,
            val languageCode: String,
            val apiKey: String,
            val fieldMask: String
        )

        override suspend fun searchText(
            apiKey: String,
            fieldMask: String,
            request: PlacesTextSearchRequestDto
        ): PlacesTextSearchResponseDto {
            searchTextCalls.add(Triple(apiKey, fieldMask, request))
            return onSearchText(request)
        }

        override suspend fun searchDestinations(
            apiKey: String,
            fieldMask: String,
            request: GeocodeDestinationsRequestDto
        ): GeocodeDestinationsResponseDto {
            searchDestinationsCalls.add(Triple(apiKey, fieldMask, request))
            return onSearchDestinations(request)
        }

        override suspend fun geocodeAddress(
            addressQuery: String,
            regionCode: String,
            languageCode: String,
            apiKey: String,
            fieldMask: String
        ): GeocodeAddressV4ResponseDto {
            geocodeAddressCalls.add(AddressCall(addressQuery, regionCode, languageCode, apiKey, fieldMask))
            return onGeocodeAddress(addressQuery, regionCode, languageCode)
        }

        override suspend fun computeRoutes(
            apiKey: String,
            fieldMask: String,
            request: ComputeRoutesRequestDto
        ): ComputeRoutesResponseDto {
            computeRoutesCalls.add(Triple(apiKey, fieldMask, request))
            return onComputeRoutes(request)
        }
    }

    private class RecordingTtsPort : TtsPort {
        override var isReady: Boolean = true
        private var listener: TtsUtteranceListener? = null
        val spokenTexts = mutableListOf<String>()

        override fun setListener(listener: TtsUtteranceListener?) {
            this.listener = listener
        }

        override fun initialize(locale: Locale, onReady: (Boolean) -> Unit) {
            isReady = true
            onReady(true)
        }

        override fun speak(text: String, queueMode: TtsQueueMode, utteranceId: String): Boolean {
            spokenTexts.add(text)
            listener?.onStart(utteranceId)
            listener?.onDone(utteranceId)
            return true
        }

        override fun stop() = Unit
        override fun shutdown() {
            isReady = false
        }
    }

    private class NoOpHapticsPort : HapticsPort {
        override fun triggerUrgentObstacleFallback(): Boolean = true
    }

    private class FakeNetworkMonitor(initialOnline: Boolean = true) : NetworkMonitorPort {
        private val _available = MutableStateFlow(initialOnline)
        override val isNetworkAvailable: StateFlow<Boolean> = _available
        override fun startMonitoring() = Unit
        override fun stopMonitoring() = Unit
    }

    private class FakeLocationPort(
        var currentFix: LocationFix? = null
    ) : LocationPort {
        var getCurrentLocationCalls = 0
        val requestedTimeouts = mutableListOf<Long>()

        override suspend fun getCurrentLocation(timeoutMs: Long): LocationFix? {
            getCurrentLocationCalls++
            requestedTimeouts.add(timeoutMs)
            return currentFix
        }

        override fun locationUpdates(): Flow<LocationUpdate> = emptyFlow()
    }

    private class FakeWakeWordPort : WakeWordPort {
        override var isInitialized: Boolean = true
        override var isListening: Boolean = false
        override var currentMode: VoskGrammarMode? = null

        override suspend fun initialize(): Boolean {
            isInitialized = true
            return true
        }

        override fun startListening(mode: VoskGrammarMode, listener: WakeWordListener): Boolean {
            isListening = true
            currentMode = mode
            return true
        }

        override fun stopListening() {
            isListening = false
            currentMode = null
        }

        override fun shutdown() {
            stopListening()
            isInitialized = false
        }
    }

    private class ScriptedSttPort(
        responses: List<SttResult>,
        var onBeforeListen: (Int) -> Unit = {}
    ) : SttPort {
        private val queue = ArrayDeque(responses)
        var listenCount = 0

        override fun isAvailable(): Boolean = true

        override suspend fun listenOnce(locale: Locale, timeoutMs: Long): SttResult {
            listenCount++
            onBeforeListen(listenCount)
            return if (queue.isNotEmpty()) queue.removeFirst() else SttResult.NoMatchOrTimeout
        }

        override fun cancel() = Unit
        override fun shutdown() = Unit
    }

    private class RecordingSessionCallbacks : SessionLifecycleCallbacks {
        val startedDestinations = mutableListOf<DestinationCandidate>()
        override fun onStartActiveSession(destination: DestinationCandidate) {
            startedDestinations.add(destination)
        }

        override fun onStopActiveSession() = Unit
    }

    private fun httpException(code: Int, jsonBody: String): HttpException {
        val body = jsonBody.toResponseBody("application/json; charset=UTF-8".toMediaType())
        return HttpException(Response.error<Any>(code, body))
    }

    @Test
    fun placesTextSearchParsesResultSerializesLocationBiasOnlyWhenPresentAndHonorsLocaleAndRegion() =
        runTest {
            val service = FakeModernGoogleMapsService().apply {
                onSearchText = { req ->
                    if (req.languageCode == "ar") {
                        PlacesTextSearchResponseDto(
                            places = listOf(
                                PlaceResultDto(
                                    id = "place_ar_1",
                                    displayName = LocalizedTextDto(text = "الجامعة الأردنية", languageCode = "ar"),
                                    formattedAddress = "شارع الملكة رانيا، عمان",
                                    location = GoogleLatLngDto(32.0158, 35.8695)
                                )
                            )
                        )
                    } else {
                        PlacesTextSearchResponseDto(
                            places = listOf(
                                PlaceResultDto(
                                    id = null,
                                    displayName = null,
                                    formattedAddress = "Irbid City Center, Jordan",
                                    location = GoogleLatLngDto(32.5568, 35.8469)
                                )
                            )
                        )
                    }
                }
            }

            // 1. Arabic mode with userLocation -> languageCode="ar", regionCode="JO", locationBias serialized
            val arClient = GoogleMapsApiClient(
                apiKey = "unit-test-key",
                localeConfig = VoiceLocaleConfig.AR,
                modernService = service
            )
            val userFix = GeoPoint(32.0100, 35.8700)
            val arResult = arClient.geocodeDestination("الجامعة الأردنية", userLocation = userFix)
            assertTrue(arResult is MapsApiResult.Success)
            val arCandidate = (arResult as MapsApiResult.Success).data
            assertEquals("الجامعة الأردنية", arCandidate.resolvedName)
            assertEquals(32.0158, arCandidate.latitude, 1e-6)
            assertEquals(35.8695, arCandidate.longitude, 1e-6)

            val (arKey, arMask, arReq) = service.searchTextCalls.first()
            assertEquals("unit-test-key", arKey)
            assertEquals(ModernGoogleMapsRetrofitService.PLACES_TEXT_SEARCH_FIELD_MASK, arMask)
            assertEquals("ar", arReq.languageCode)
            assertEquals("JO", arReq.regionCode)
            assertEquals(1, arReq.pageSize)
            assertNotNull(arReq.locationBias)
            assertEquals(10_000.0, arReq.locationBias!!.circle.radius, 1e-6)
            assertEquals(32.0100, arReq.locationBias!!.circle.center.latitude!!, 1e-6)
            assertEquals(35.8700, arReq.locationBias!!.circle.center.longitude!!, 1e-6)

            val arReqJson = GoogleMapsApiClient.defaultJson.encodeToString(arReq)
            assertTrue(arReqJson.contains("\"locationBias\""), "locationBias must serialize when userLocation != null")
            assertTrue(arReqJson.contains("\"radius\":10000.0"))
            assertTrue(arReqJson.contains("\"regionCode\":\"JO\""))
            assertTrue(arReqJson.contains("\"languageCode\":\"ar\""))

            // 2. English mode without userLocation -> languageCode="en-US", regionCode="JO", locationBias omitted
            val enClient = GoogleMapsApiClient(
                apiKey = "unit-test-key",
                localeConfig = VoiceLocaleConfig.EN_US,
                modernService = service
            )
            val enResult = enClient.geocodeDestination("Irbid City Center", userLocation = null)
            assertTrue(enResult is MapsApiResult.Success)
            val enCandidate = (enResult as MapsApiResult.Success).data
            assertEquals("Irbid City Center, Jordan", enCandidate.resolvedName)
            assertEquals(32.5568, enCandidate.latitude, 1e-6)
            assertEquals(35.8469, enCandidate.longitude, 1e-6)

            val (_, _, enReq) = service.searchTextCalls[1]
            assertEquals("en-US", enReq.languageCode)
            assertEquals("JO", enReq.regionCode)
            assertNull(enReq.locationBias)

            val enReqJson = GoogleMapsApiClient.defaultJson.encodeToString(enReq)
            assertFalse(enReqJson.contains("locationBias"), "locationBias must NOT serialize when userLocation == null")
            assertTrue(enReqJson.contains("\"languageCode\":\"en-US\""))
        }

    @Test
    fun searchDestinationsPrefersWalkNavigationPointThenPrimaryLocationAndFallsBackOnError() =
        runTest {
            val placesFallback = GeoPoint(32.5500, 35.8400)
            val primaryLoc = GeoPoint(32.5511, 35.8411)
            val walkNavLoc = GeoPoint(32.5522, 35.8422)

            // 1. Prefers WALK navigation point over primary.location and Places fallback
            val walkService = FakeModernGoogleMapsService().apply {
                onSearchText = {
                    PlacesTextSearchResponseDto(
                        places = listOf(
                            PlaceResultDto(
                                id = "ChIJwalk123",
                                displayName = LocalizedTextDto(text = "Yarmouk University"),
                                location = GoogleLatLngDto(placesFallback.latitude, placesFallback.longitude)
                            )
                        )
                    )
                }
                onSearchDestinations = {
                    GeocodeDestinationsResponseDto(
                        destinations = listOf(
                            GeocodeDestinationDto(
                                primary = GeocodePrimaryDestinationDto(
                                    location = GoogleLatLngDto(primaryLoc.latitude, primaryLoc.longitude)
                                ),
                                navigationPoints = listOf(
                                    GeocodeNavigationPointDto(
                                        location = GoogleLatLngDto(32.5599, 35.8499),
                                        travelModes = listOf("DRIVE")
                                    ),
                                    GeocodeNavigationPointDto(
                                        location = GoogleLatLngDto(walkNavLoc.latitude, walkNavLoc.longitude),
                                        travelModes = listOf("WALK")
                                    )
                                )
                            )
                        )
                    )
                }
            }

            val client = GoogleMapsApiClient(
                apiKey = "unit-test-key",
                localeConfig = VoiceLocaleConfig.EN_US,
                modernService = walkService
            )
            val walkRes = client.geocodeDestination("Yarmouk University")
            assertTrue(walkRes is MapsApiResult.Success)
            val walkCandidate = (walkRes as MapsApiResult.Success).data
            assertEquals(walkNavLoc.latitude, walkCandidate.latitude, 1e-6)
            assertEquals(walkNavLoc.longitude, walkCandidate.longitude, 1e-6)
            assertEquals(1, walkService.searchDestinationsCalls.size)
            val (_, destMask, destReq) = walkService.searchDestinationsCalls.first()
            assertEquals(ModernGoogleMapsRetrofitService.GEOCODE_DESTINATIONS_FIELD_MASK, destMask)
            assertEquals("places/ChIJwalk123", destReq.place)
            assertEquals(listOf("WALK"), destReq.travelModes)
            assertEquals("JO", destReq.regionCode)

            // 2. Uses primary.location when no WALK navigation point exists
            walkService.onSearchDestinations = {
                GeocodeDestinationsResponseDto(
                    destinations = listOf(
                        GeocodeDestinationDto(
                            primary = GeocodePrimaryDestinationDto(
                                location = GoogleLatLngDto(primaryLoc.latitude, primaryLoc.longitude)
                            ),
                            navigationPoints = listOf(
                                GeocodeNavigationPointDto(
                                    location = GoogleLatLngDto(32.5599, 35.8499),
                                    travelModes = listOf("DRIVE")
                                )
                            )
                        )
                    )
                )
            }
            val primaryRes = client.geocodeDestination("Yarmouk University") as MapsApiResult.Success
            assertEquals(primaryLoc.latitude, primaryRes.data.latitude, 1e-6)
            assertEquals(primaryLoc.longitude, primaryRes.data.longitude, 1e-6)

            // 3. Falls back cleanly to Places coordinates when SearchDestinations throws
            walkService.onSearchDestinations = {
                throw IOException("Transient destinations timeout")
            }
            val fallbackRes = client.geocodeDestination("Yarmouk University") as MapsApiResult.Success
            assertEquals(placesFallback.latitude, fallbackRes.data.latitude, 1e-6)
            assertEquals(placesFallback.longitude, fallbackRes.data.longitude, 1e-6)
        }

    @Test
    fun geocodeAddressV4FallbackRunsWhenPlacesReturnsEmptyAndRefinesWalkPoint() = runTest {
        val service = FakeModernGoogleMapsService().apply {
            onSearchText = { PlacesTextSearchResponseDto(places = emptyList()) }
            onGeocodeAddress = { query, region, lang ->
                assertEquals("King Abdullah II Street, Irbid", query)
                assertEquals("JO", region)
                assertEquals("en-US", lang)
                GeocodeAddressV4ResponseDto(
                    results = listOf(
                        GeocodeAddressV4ResultDto(
                            formattedAddress = "King Abdullah II St, Irbid, Jordan",
                            location = GoogleLatLngDto(32.5400, 35.8500),
                            placeId = "addr_place_1"
                        )
                    )
                )
            }
            onSearchDestinations = { req ->
                assertNull(req.place)
                assertEquals("King Abdullah II Street, Irbid", req.addressQuery?.addressQuery)
                GeocodeDestinationsResponseDto(
                    destinations = listOf(
                        GeocodeDestinationDto(
                            navigationPoints = listOf(
                                GeocodeNavigationPointDto(
                                    location = GoogleLatLngDto(32.5405, 35.8505),
                                    travelModes = listOf("WALK")
                                )
                            )
                        )
                    )
                )
            }
        }

        val client = GoogleMapsApiClient(
            apiKey = "unit-test-key",
            localeConfig = VoiceLocaleConfig.EN_US,
            modernService = service
        )
        val result = client.geocodeDestination("King Abdullah II Street, Irbid")
        assertTrue(result is MapsApiResult.Success)
        val candidate = (result as MapsApiResult.Success).data
        assertEquals("King Abdullah II St, Irbid, Jordan", candidate.resolvedName)
        assertEquals(32.5405, candidate.latitude, 1e-6)
        assertEquals(35.8505, candidate.longitude, 1e-6)
        assertEquals(1, service.geocodeAddressCalls.size)
        assertEquals(
            ModernGoogleMapsRetrofitService.GEOCODE_ADDRESS_FIELD_MASK,
            service.geocodeAddressCalls.first().fieldMask
        )
    }

    @Test
    fun routesV2ParsesOverviewAndStepPolylinesDistancesManeuverHtmlAndLocalizedBlankFallback() =
        runTest {
            val origin = GeoPoint(31.9500, 35.9100)
            val destination = DestinationCandidate("الجامعة", "الجامعة الأردنية", 31.9520, 35.9100)
            val overviewEncoded = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
            val step0Encoded = "_p~iF~ps|U_ulLnnqC"

            val sampleResponse = ComputeRoutesResponseDto(
                routes = listOf(
                    RoutesV2RouteDto(
                        distanceMeters = 90,
                        polyline = RoutesV2PolylineDto(encodedPolyline = overviewEncoded),
                        legs = listOf(
                            RoutesV2LegDto(
                                distanceMeters = 90,
                                steps = listOf(
                                    RoutesV2StepDto(
                                        distanceMeters = 30,
                                        startLocation = RouteLocationDto(GoogleLatLngDto(31.9500, 35.9100)),
                                        endLocation = RouteLocationDto(GoogleLatLngDto(31.9503, 35.9100)),
                                        polyline = RoutesV2PolylineDto(encodedPolyline = step0Encoded),
                                        navigationInstruction = RoutesV2NavigationInstructionDto(
                                            instructions = "Turn <b>left</b> onto <b>University &amp; Main</b>",
                                            maneuver = "TURN_LEFT"
                                        )
                                    ),
                                    RoutesV2StepDto(
                                        distanceMeters = 60,
                                        startLocation = RouteLocationDto(GoogleLatLngDto(31.9503, 35.9100)),
                                        endLocation = RouteLocationDto(GoogleLatLngDto(31.9520, 35.9100)),
                                        polyline = RoutesV2PolylineDto(encodedPolyline = ""),
                                        navigationInstruction = RoutesV2NavigationInstructionDto(
                                            instructions = "   ",
                                            maneuver = "STRAIGHT"
                                        )
                                    )
                                )
                            )
                        )
                    )
                )
            )

            val service = FakeModernGoogleMapsService().apply {
                onComputeRoutes = { sampleResponse }
            }

            // 1. Arabic mode
            val arClient = GoogleMapsApiClient(
                apiKey = "unit-test-key",
                localeConfig = VoiceLocaleConfig.AR,
                modernService = service
            )
            val arRouteResult = arClient.fetchWalkingRoute(origin, destination)
            assertTrue(arRouteResult is MapsApiResult.Success)
            val arRoute = (arRouteResult as MapsApiResult.Success).data
            assertEquals(3, arRoute.overviewPolylinePoints.size)
            assertEquals(2, arRoute.steps.size)
            assertEquals(90.0, arRoute.totalDistanceMeters, 1e-6)
            assertEquals(120, arRoute.totalSteps) // round(90 / 0.75)

            assertEquals("Turn left onto University & Main", arRoute.steps[0].instruction)
            assertEquals("TURN_LEFT", arRoute.steps[0].maneuver)
            assertEquals(30.0, arRoute.steps[0].distanceMeters, 1e-6)
            assertEquals(40, arRoute.steps[0].initialSteps) // round(30 / 0.75)
            assertEquals(2, arRoute.steps[0].polylinePoints.size)

            assertEquals("تابع السير للأمام", arRoute.steps[1].instruction)
            assertEquals("STRAIGHT", arRoute.steps[1].maneuver)
            assertEquals(80, arRoute.steps[1].initialSteps) // round(60 / 0.75)

            val (routeKey, routeMask, arRouteReq) = service.computeRoutesCalls.first()
            assertEquals("unit-test-key", routeKey)
            assertEquals(ModernGoogleMapsRetrofitService.ROUTES_COMPUTE_FIELD_MASK, routeMask)
            assertEquals("WALK", arRouteReq.travelMode)
            assertEquals("METRIC", arRouteReq.units)
            assertEquals("JO", arRouteReq.regionCode)
            assertEquals("ar", arRouteReq.languageCode)

            // 2. English mode blank-instruction fallback
            val enClient = GoogleMapsApiClient(
                apiKey = "unit-test-key",
                localeConfig = VoiceLocaleConfig.EN_US,
                modernService = service
            )
            val enRouteResult = enClient.fetchWalkingRoute(origin, destination) as MapsApiResult.Success
            assertEquals("Continue straight", enRouteResult.data.steps[1].instruction)
            assertEquals("en-US", service.computeRoutesCalls[1].third.languageCode)

            // 3. Empty routes -> ZeroResults
            val emptyRes = enClient.parseRoutesV2Response(origin, destination, ComputeRoutesResponseDto())
            assertEquals(MapsApiResult.ZeroResults, emptyRes)
        }

    @Test
    fun errorMappingMaps404EmptyIoExceptionAnd403WithoutLeakingApiKey() = runTest {
        val secretTestKey = "super-secret-maps-key-7788"

        // 1. HTTP 404 -> ZeroResults
        val notFoundService = FakeModernGoogleMapsService().apply {
            onSearchText = { throw httpException(404, """{"error":{"code":404,"message":"Not found"}}""") }
            onGeocodeAddress = { _, _, _ ->
                throw httpException(404, """{"error":{"code":404,"message":"Not found"}}""")
            }
            onComputeRoutes = {
                throw httpException(404, """{"error":{"code":404,"message":"Route not found"}}""")
            }
        }
        val client404 = GoogleMapsApiClient(apiKey = secretTestKey, modernService = notFoundService)
        assertEquals(MapsApiResult.ZeroResults, client404.geocodeDestination("Nowhere"))
        assertEquals(
            MapsApiResult.ZeroResults,
            client404.fetchWalkingRoute(
                GeoPoint(32.0, 35.8),
                DestinationCandidate("Nowhere", "Nowhere", 32.1, 35.9)
            )
        )

        // 2. Empty lists -> ZeroResults
        val emptyService = FakeModernGoogleMapsService()
        val emptyClient = GoogleMapsApiClient(apiKey = secretTestKey, modernService = emptyService)
        assertEquals(MapsApiResult.ZeroResults, emptyClient.geocodeDestination("Unknown Place"))

        // 3. IOException -> NetworkError (does not fall through to Address geocoding)
        val networkService = FakeModernGoogleMapsService().apply {
            onSearchText = { throw IOException("Connection reset using key $secretTestKey") }
            onComputeRoutes = { throw IOException("Socket timeout") }
        }
        val netClient = GoogleMapsApiClient(apiKey = secretTestKey, modernService = networkService)
        val geocodeNetErr = netClient.geocodeDestination("Amman")
        assertTrue(geocodeNetErr is MapsApiResult.NetworkError)
        assertFalse((geocodeNetErr as MapsApiResult.NetworkError).message.contains(secretTestKey))
        assertEquals(0, networkService.geocodeAddressCalls.size)

        val routeNetErr = netClient.fetchWalkingRoute(
            GeoPoint(32.0, 35.8),
            DestinationCandidate("Amman", "Amman", 32.1, 35.9)
        )
        assertTrue(routeNetErr is MapsApiResult.NetworkError)

        // 4. HTTP 403 -> ApiError with parsed Google message, zero key leakage, no address fallback
        val forbiddenService = FakeModernGoogleMapsService().apply {
            onSearchText = {
                throw httpException(
                    403,
                    """{"error":{"code":403,"message":"Requests from key $secretTestKey are blocked.","status":"PERMISSION_DENIED"}}"""
                )
            }
            onComputeRoutes = {
                throw httpException(
                    403,
                    """{"error":{"code":403,"message":"Forbidden for $secretTestKey","status":"PERMISSION_DENIED"}}"""
                )
            }
        }
        val forbiddenClient = GoogleMapsApiClient(apiKey = secretTestKey, modernService = forbiddenService)
        val geocodeForbidden = forbiddenClient.geocodeDestination("Irbid")
        assertTrue(geocodeForbidden is MapsApiResult.ApiError)
        val err = geocodeForbidden as MapsApiResult.ApiError
        assertEquals("HTTP_403", err.status)
        assertFalse(err.message.contains(secretTestKey), "API key must NEVER leak in ApiError.message")
        assertTrue(err.message.contains("are blocked."))
        assertEquals(0, forbiddenService.geocodeAddressCalls.size)

        val routeForbidden = forbiddenClient.fetchWalkingRoute(
            GeoPoint(32.0, 35.8),
            DestinationCandidate("Irbid", "Irbid", 32.5, 35.8)
        ) as MapsApiResult.ApiError
        assertEquals("HTTP_403", routeForbidden.status)
        assertFalse(routeForbidden.message.contains(secretTestKey))
    }

    @Test
    fun navigationEngineResolveDestinationPassesUserLocationAndSucceedsWhenGpsIsNull() = runTest {
        val receivedBiasLocations = mutableListOf<GeoPoint?>()
        val recordingMapsPort = object : MapsApiPort {
            override val hasApiKey: Boolean = true
            override suspend fun geocodeDestination(query: String): MapsApiResult<DestinationCandidate> {
                return geocodeDestination(query, null)
            }

            override suspend fun geocodeDestination(
                query: String,
                userLocation: GeoPoint?
            ): MapsApiResult<DestinationCandidate> {
                receivedBiasLocations.add(userLocation)
                return MapsApiResult.Success(
                    DestinationCandidate(query, "Resolved $query", 32.5568, 35.8469)
                )
            }

            override suspend fun fetchWalkingRoute(
                origin: GeoPoint,
                destination: DestinationCandidate
            ): MapsApiResult<WalkingRoute> = MapsApiResult.ZeroResults
        }

        val faultHandler = PermissionFaultHandler(localeConfig = VoiceLocaleConfig.EN_US).apply {
            onLocationPermissionResult(true)
        }
        val audio = DefaultAudioPriorityManager(
            ttsPort = RecordingTtsPort(),
            hapticsPort = NoOpHapticsPort(),
            faultHandler = faultHandler,
            localeConfig = VoiceLocaleConfig.EN_US
        )
        val locationPort = FakeLocationPort(
            currentFix = LocationFix(32.5555, 35.8501, accuracyMeters = 12.0f, timestampMs = 1_000L)
        )

        val engine = GoogleMapsNavigationEngine(
            mapsApiPort = recordingMapsPort,
            locationPort = locationPort,
            networkMonitor = FakeNetworkMonitor(true),
            audioPriorityManager = audio,
            faultHandler = faultHandler,
            localeConfig = VoiceLocaleConfig.EN_US
        )

        // 1. Acquires fast GPS fix (2s timeout) and passes it as locationBias
        val first = engine.resolveDestination("Irbid City Center")
        assertNotNull(first)
        assertEquals(1, locationPort.getCurrentLocationCalls)
        assertEquals(
            listOf(GoogleMapsNavigationEngine.FAST_GEOCODE_BIAS_TIMEOUT_MS),
            locationPort.requestedTimeouts
        )
        assertEquals(GeoPoint(32.5555, 35.8501), receivedBiasLocations.last())

        // 2. Subsequent resolve reuses cached _lastKnownLocation without another GPS call
        val second = engine.resolveDestination("Yarmouk University")
        assertNotNull(second)
        assertEquals(1, locationPort.getCurrentLocationCalls)
        assertEquals(GeoPoint(32.5555, 35.8501), receivedBiasLocations.last())

        // 3. When GPS returns null (e.g., indoors), destination still resolves cleanly with null bias
        engine.clearTransientState()
        locationPort.currentFix = null
        val indoor = engine.resolveDestination("Amman Citadel")
        assertNotNull(indoor)
        assertEquals("Resolved Amman Citadel", indoor!!.resolvedName)
        assertNull(receivedBiasLocations.last())
        assertEquals(2, locationPort.getCurrentLocationCalls)
    }

    @Test
    fun voiceControllerSttAlternativesFallbackWorksInEnglishArabicRespectsCapAndSkipsWhenOffline() =
        runTest {
            // 1. English STT alternative fallback: primary fails, duplicate & command skipped, alt #2 succeeds without retry
            val enQueries = mutableListOf<String>()
            val enNavEngine = object : NavigationEngine {
                override val isNavigating: StateFlow<Boolean> = MutableStateFlow(false)
                override val activeDestination: StateFlow<DestinationCandidate?> = MutableStateFlow(null)
                override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? {
                    enQueries.add(spokenQuery)
                    return if (spokenQuery.equals("Irbid city center", ignoreCase = true)) {
                        DestinationCandidate(spokenQuery, "Irbid City Center", 32.5568, 35.8469)
                    } else {
                        null
                    }
                }

                override fun startNavigation(destination: DestinationCandidate) = Unit
                override fun emitSimulatedNextCue(): String? = null
                override fun stopNavigation() = Unit
            }

            val enFaults = PermissionFaultHandler(localeConfig = VoiceLocaleConfig.EN_US).apply {
                onMicPermissionResult(true)
            }
            val enAudio = DefaultAudioPriorityManager(
                ttsPort = RecordingTtsPort(),
                hapticsPort = NoOpHapticsPort(),
                faultHandler = enFaults,
                localeConfig = VoiceLocaleConfig.EN_US
            )
            val enStt = ScriptedSttPort(
                listOf(
                    SttResult.Success(
                        transcript = "earbud city center",
                        alternatives = listOf(
                            "Earbud City Center", // duplicate ignoring case -> skipped
                            "cancel", // non-destination command -> skipped
                            "earbud center", // alt attempt #1 -> fails
                            "Irbid city center", // alt attempt #2 -> succeeds!
                            "Irbid Mall" // never tried
                        )
                    ),
                    SttResult.Success("Yes")
                )
            )
            val enCallbacks = RecordingSessionCallbacks()
            val enController = DefaultVoiceController(
                wakeWordPort = FakeWakeWordPort(),
                sttPort = enStt,
                audioPriorityManager = enAudio,
                navigationEngine = enNavEngine,
                faultHandler = enFaults,
                sessionCallbacks = enCallbacks,
                scope = this,
                localeConfig = VoiceLocaleConfig.EN_US
            )
            var enTranscriptAtConfirmation: String? = null
            enStt.onBeforeListen = { count ->
                if (count == 2) {
                    enTranscriptAtConfirmation = enController.lastTranscript.value
                }
            }

            enController.startWakeWordListening()
            advanceUntilIdle()
            enController.handleWakeWordDetected()
            advanceUntilIdle()

            assertEquals(AppSessionState.ACTIVE_SESSION, enController.sessionState.value)
            assertEquals("Irbid City Center", enController.activeDestination.value?.resolvedName)
            assertEquals("Irbid city center", enController.activeDestination.value?.spokenQuery)
            assertEquals("Irbid city center", enTranscriptAtConfirmation)
            assertEquals(0, enController.destinationRetryCount.value)
            assertEquals(
                listOf("earbud city center", "earbud center", "Irbid city center"),
                enQueries
            )
            assertEquals(2, enStt.listenCount)

            // 2. Arabic STT alternative fallback: primary "اربد ستي" fails, alt #2 "اربد سيتي سنتر" succeeds without retry
            val arQueries = mutableListOf<String>()
            val arNavEngine = object : NavigationEngine {
                override val isNavigating: StateFlow<Boolean> = MutableStateFlow(false)
                override val activeDestination: StateFlow<DestinationCandidate?> = MutableStateFlow(null)
                override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? {
                    arQueries.add(spokenQuery)
                    return if (spokenQuery == "اربد سيتي سنتر") {
                        DestinationCandidate(spokenQuery, "اربد سيتي سنتر", 32.5568, 35.8469)
                    } else {
                        null
                    }
                }

                override fun startNavigation(destination: DestinationCandidate) = Unit
                override fun emitSimulatedNextCue(): String? = null
                override fun stopNavigation() = Unit
            }

            val arFaults = PermissionFaultHandler(localeConfig = VoiceLocaleConfig.AR).apply {
                onMicPermissionResult(true)
            }
            val arAudio = DefaultAudioPriorityManager(
                ttsPort = RecordingTtsPort(),
                hapticsPort = NoOpHapticsPort(),
                faultHandler = arFaults,
                localeConfig = VoiceLocaleConfig.AR
            )
            val arStt = ScriptedSttPort(
                listOf(
                    SttResult.Success(
                        transcript = "اربد ستي",
                        alternatives = listOf(
                            "إلغاء", // Arabic Cancel command -> skipped
                            "اربد ستي سنتر قديم", // alt attempt #1 -> fails
                            "اربد سيتي سنتر" // alt attempt #2 -> succeeds!
                        )
                    ),
                    SttResult.Success("نعم")
                )
            )
            val arController = DefaultVoiceController(
                wakeWordPort = FakeWakeWordPort(),
                sttPort = arStt,
                audioPriorityManager = arAudio,
                navigationEngine = arNavEngine,
                faultHandler = arFaults,
                sessionCallbacks = RecordingSessionCallbacks(),
                scope = this,
                localeConfig = VoiceLocaleConfig.AR
            )
            var arTranscriptAtConfirmation: String? = null
            arStt.onBeforeListen = { count ->
                if (count == 2) {
                    arTranscriptAtConfirmation = arController.lastTranscript.value
                }
            }

            arController.startWakeWordListening()
            advanceUntilIdle()
            arController.handleWakeWordDetected()
            advanceUntilIdle()

            assertEquals(AppSessionState.ACTIVE_SESSION, arController.sessionState.value)
            assertEquals("اربد سيتي سنتر", arController.activeDestination.value?.resolvedName)
            assertEquals("اربد سيتي سنتر", arController.activeDestination.value?.spokenQuery)
            assertEquals("اربد سيتي سنتر", arTranscriptAtConfirmation)
            assertEquals(0, arController.destinationRetryCount.value)
            assertEquals(
                listOf("اربد ستي", "اربد ستي سنتر قديم", "اربد سيتي سنتر"),
                arQueries
            )

            // 3. Offline guard: alternatives are NOT attempted when networkHealthy is false
            val offlineQueries = mutableListOf<String>()
            val offlineNavEngine = object : NavigationEngine {
                override val isNavigating: StateFlow<Boolean> = MutableStateFlow(false)
                override val activeDestination: StateFlow<DestinationCandidate?> = MutableStateFlow(null)
                override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? {
                    offlineQueries.add(spokenQuery)
                    return null
                }

                override fun startNavigation(destination: DestinationCandidate) = Unit
                override fun emitSimulatedNextCue(): String? = null
                override fun stopNavigation() = Unit
            }

            val offlineFaults = PermissionFaultHandler(localeConfig = VoiceLocaleConfig.EN_US).apply {
                onMicPermissionResult(true)
                onNetworkAvailabilityChanged(false)
            }
            val offlineAudio = DefaultAudioPriorityManager(
                ttsPort = RecordingTtsPort(),
                hapticsPort = NoOpHapticsPort(),
                faultHandler = offlineFaults,
                localeConfig = VoiceLocaleConfig.EN_US
            )
            val offlineStt = ScriptedSttPort(
                listOf(
                    SttResult.Success(
                        transcript = "earbud city center",
                        alternatives = listOf("Irbid city center", "Yarmouk University")
                    ),
                    SttResult.Success("Cancel")
                )
            )
            val offlineController = DefaultVoiceController(
                wakeWordPort = FakeWakeWordPort(),
                sttPort = offlineStt,
                audioPriorityManager = offlineAudio,
                navigationEngine = offlineNavEngine,
                faultHandler = offlineFaults,
                sessionCallbacks = RecordingSessionCallbacks(),
                scope = this,
                localeConfig = VoiceLocaleConfig.EN_US
            )

            offlineController.startWakeWordListening()
            advanceUntilIdle()
            offlineController.handleWakeWordDetected()
            advanceUntilIdle()

            assertFalse(offlineFaults.networkHealthy.value)
            assertEquals(listOf("earbud city center"), offlineQueries)
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, offlineController.sessionState.value)

            // 4. Cap at 2 distinct alternatives when all fail, then increment destination retry count
            val cappedQueries = mutableListOf<String>()
            val cappedNavEngine = object : NavigationEngine {
                override val isNavigating: StateFlow<Boolean> = MutableStateFlow(false)
                override val activeDestination: StateFlow<DestinationCandidate?> = MutableStateFlow(null)
                override suspend fun resolveDestination(spokenQuery: String): DestinationCandidate? {
                    cappedQueries.add(spokenQuery)
                    return null
                }

                override fun startNavigation(destination: DestinationCandidate) = Unit
                override fun emitSimulatedNextCue(): String? = null
                override fun stopNavigation() = Unit
            }

            val cappedFaults = PermissionFaultHandler(localeConfig = VoiceLocaleConfig.EN_US).apply {
                onMicPermissionResult(true)
            }
            val cappedAudio = DefaultAudioPriorityManager(
                ttsPort = RecordingTtsPort(),
                hapticsPort = NoOpHapticsPort(),
                faultHandler = cappedFaults,
                localeConfig = VoiceLocaleConfig.EN_US
            )
            val cappedStt = ScriptedSttPort(
                listOf(
                    SttResult.Success(
                        transcript = "primary miss",
                        alternatives = listOf("alt one", "alt two", "alt three", "alt four")
                    ),
                    SttResult.Success("Cancel")
                )
            )
            val cappedController = DefaultVoiceController(
                wakeWordPort = FakeWakeWordPort(),
                sttPort = cappedStt,
                audioPriorityManager = cappedAudio,
                navigationEngine = cappedNavEngine,
                faultHandler = cappedFaults,
                sessionCallbacks = RecordingSessionCallbacks(),
                scope = this,
                localeConfig = VoiceLocaleConfig.EN_US
            )

            cappedController.startWakeWordListening()
            advanceUntilIdle()
            cappedController.handleWakeWordDetected()
            advanceUntilIdle()

            assertEquals(listOf("primary miss", "alt one", "alt two"), cappedQueries)
            assertEquals(AppSessionState.LISTENING_WAKE_WORD, cappedController.sessionState.value)
        }
}
