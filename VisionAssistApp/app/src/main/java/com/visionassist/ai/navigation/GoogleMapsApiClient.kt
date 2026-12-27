package com.visionassist.ai.navigation

import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

// -----------------------------------------------------------------------------
// Legacy DTOs & Service (preserved for backward compatibility with existing unit tests)
// -----------------------------------------------------------------------------

@Serializable
data class GeocodeResponseDto(
    val status: String = "",
    val results: List<GeocodeResultDto> = emptyList(),
    @SerialName("error_message")
    val errorMessage: String? = null
)

@Serializable
data class GeocodeResultDto(
    @SerialName("formatted_address")
    val formattedAddress: String = "",
    val geometry: GeometryDto? = null
)

@Serializable
data class GeometryDto(
    val location: LatLngDto? = null
)

@Serializable
data class LatLngDto(
    val lat: Double = 0.0,
    val lng: Double = 0.0
)

@Serializable
data class DirectionsResponseDto(
    val status: String = "",
    val routes: List<DirectionsRouteDto> = emptyList(),
    @SerialName("error_message")
    val errorMessage: String? = null
)

@Serializable
data class DirectionsRouteDto(
    @SerialName("overview_polyline")
    val overviewPolyline: EncodedPolylineDto? = null,
    val legs: List<DirectionsLegDto> = emptyList()
)

@Serializable
data class EncodedPolylineDto(
    val points: String = ""
)

@Serializable
data class DirectionsLegDto(
    val distance: TextValueDto? = null,
    val steps: List<DirectionsStepDto> = emptyList(),
    @SerialName("start_location")
    val startLocation: LatLngDto? = null,
    @SerialName("end_location")
    val endLocation: LatLngDto? = null
)

@Serializable
data class DirectionsStepDto(
    val distance: TextValueDto? = null,
    @SerialName("html_instructions")
    val htmlInstructions: String = "",
    val maneuver: String? = null,
    val polyline: EncodedPolylineDto? = null,
    @SerialName("start_location")
    val startLocation: LatLngDto? = null,
    @SerialName("end_location")
    val endLocation: LatLngDto? = null
)

@Serializable
data class TextValueDto(
    val text: String = "",
    val value: Int = 0
)

/**
 * Legacy Retrofit 2 contract retained for source compatibility.
 */
interface GoogleMapsRetrofitService {
    @GET("maps/api/geocode/json")
    suspend fun geocode(
        @Query("address") address: String,
        @Query("language") language: String,
        @Query("key") apiKey: String
    ): GeocodeResponseDto

    @GET("maps/api/directions/json")
    suspend fun directions(
        @Query("origin") origin: String,
        @Query("destination") destination: String,
        @Query("mode") mode: String = WALKING_MODE,
        @Query("language") language: String,
        @Query("key") apiKey: String
    ): DirectionsResponseDto

    companion object {
        const val WALKING_MODE: String = "walking"
    }
}

// -----------------------------------------------------------------------------
// Modern Google Maps Platform DTOs & Service
// (Places API (New) Text Search, Geocoding API v4, Routes API v2)
// -----------------------------------------------------------------------------

@Serializable
data class GoogleLatLngDto(
    val latitude: Double? = null,
    val longitude: Double? = null
) {
    fun toValidGeoPoint(): GeoPoint? {
        val lat = latitude ?: return null
        val lng = longitude ?: return null
        if (!lat.isFinite() || !lng.isFinite()) return null
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) return null
        return GeoPoint(lat, lng)
    }
}

@Serializable
data class LocalizedTextDto(
    val text: String? = null,
    val languageCode: String? = null
)

@Serializable
data class PlacesTextSearchRequestDto(
    val textQuery: String,
    val regionCode: String = GoogleMapsApiClient.DEFAULT_REGION_CODE,
    val languageCode: String = "en",
    val pageSize: Int = 1,
    val locationBias: PlacesLocationBiasDto? = null
)

@Serializable
data class PlacesLocationBiasDto(
    val circle: PlacesCircleDto
)

@Serializable
data class PlacesCircleDto(
    val center: GoogleLatLngDto,
    val radius: Double
)

@Serializable
data class PlacesTextSearchResponseDto(
    val places: List<PlaceResultDto> = emptyList()
)

@Serializable
data class PlaceResultDto(
    val id: String? = null,
    val displayName: LocalizedTextDto? = null,
    val formattedAddress: String? = null,
    val location: GoogleLatLngDto? = null
)

@Serializable
data class GeocodeAddressQueryDto(
    val addressQuery: String
)

@Serializable
data class GeocodeDestinationsRequestDto(
    val place: String? = null,
    val addressQuery: GeocodeAddressQueryDto? = null,
    val travelModes: List<String> = listOf(ModernGoogleMapsRetrofitService.TRAVEL_MODE_WALK),
    val languageCode: String = "en",
    val regionCode: String = GoogleMapsApiClient.DEFAULT_REGION_CODE
)

@Serializable
data class GeocodeDestinationsResponseDto(
    val destinations: List<GeocodeDestinationDto> = emptyList()
)

@Serializable
data class GeocodeDestinationDto(
    val primary: GeocodePrimaryDestinationDto? = null,
    val navigationPoints: List<GeocodeNavigationPointDto> = emptyList()
)

@Serializable
data class GeocodePrimaryDestinationDto(
    val displayName: LocalizedTextDto? = null,
    val location: GoogleLatLngDto? = null
)

@Serializable
data class GeocodeNavigationPointDto(
    val location: GoogleLatLngDto? = null,
    val travelModes: List<String> = emptyList()
)

@Serializable
data class GeocodeAddressV4ResponseDto(
    val results: List<GeocodeAddressV4ResultDto> = emptyList()
)

@Serializable
data class GeocodeAddressV4ResultDto(
    val formattedAddress: String? = null,
    val location: GoogleLatLngDto? = null,
    val placeId: String? = null
)

@Serializable
data class ComputeRoutesRequestDto(
    val origin: RouteWaypointDto,
    val destination: RouteWaypointDto,
    val travelMode: String = ModernGoogleMapsRetrofitService.TRAVEL_MODE_WALK,
    val languageCode: String = "en",
    val regionCode: String = GoogleMapsApiClient.DEFAULT_REGION_CODE,
    val units: String = ModernGoogleMapsRetrofitService.UNITS_METRIC
)

@Serializable
data class RouteWaypointDto(
    val location: RouteLocationDto
)

@Serializable
data class RouteLocationDto(
    val latLng: GoogleLatLngDto? = null
)

@Serializable
data class ComputeRoutesResponseDto(
    val routes: List<RoutesV2RouteDto> = emptyList()
)

@Serializable
data class RoutesV2RouteDto(
    val distanceMeters: Int? = null,
    val polyline: RoutesV2PolylineDto? = null,
    val legs: List<RoutesV2LegDto> = emptyList()
)

@Serializable
data class RoutesV2PolylineDto(
    val encodedPolyline: String? = null
)

@Serializable
data class RoutesV2LegDto(
    val distanceMeters: Int? = null,
    val steps: List<RoutesV2StepDto> = emptyList()
)

@Serializable
data class RoutesV2StepDto(
    val distanceMeters: Int? = null,
    val startLocation: RouteLocationDto? = null,
    val endLocation: RouteLocationDto? = null,
    val polyline: RoutesV2PolylineDto? = null,
    val navigationInstruction: RoutesV2NavigationInstructionDto? = null
)

@Serializable
data class RoutesV2NavigationInstructionDto(
    val instructions: String? = null,
    val maneuver: String? = null
)

@Serializable
internal data class GoogleApiErrorEnvelopeDto(
    val error: GoogleApiErrorBodyDto? = null
)

@Serializable
internal data class GoogleApiErrorBodyDto(
    val code: Int? = null,
    val message: String? = null,
    val status: String? = null
)

/**
 * Modern Google Maps Platform Retrofit 2 contract covering:
 * - Places API (New) Text Search
 * - Geocoding API v4 (SearchDestinations + Address Geocoding fallback)
 * - Routes API v2 (computeRoutes WALK)
 */
interface ModernGoogleMapsRetrofitService {
    @POST("https://places.googleapis.com/v1/places:searchText")
    suspend fun searchText(
        @Header("X-Goog-Api-Key") apiKey: String,
        @Header("X-Goog-FieldMask") fieldMask: String = PLACES_TEXT_SEARCH_FIELD_MASK,
        @Body request: PlacesTextSearchRequestDto
    ): PlacesTextSearchResponseDto

    @POST("https://geocode.googleapis.com/v4/geocode/destinations")
    suspend fun searchDestinations(
        @Header("X-Goog-Api-Key") apiKey: String,
        @Header("X-Goog-FieldMask") fieldMask: String = GEOCODE_DESTINATIONS_FIELD_MASK,
        @Body request: GeocodeDestinationsRequestDto
    ): GeocodeDestinationsResponseDto

    @GET("https://geocode.googleapis.com/v4/geocode/address/{addressQuery}")
    suspend fun geocodeAddress(
        @Path("addressQuery", encoded = false) addressQuery: String,
        @Query("regionCode") regionCode: String,
        @Query("languageCode") languageCode: String,
        @Header("X-Goog-Api-Key") apiKey: String,
        @Header("X-Goog-FieldMask") fieldMask: String = GEOCODE_ADDRESS_FIELD_MASK
    ): GeocodeAddressV4ResponseDto

    @POST("https://routes.googleapis.com/directions/v2:computeRoutes")
    suspend fun computeRoutes(
        @Header("X-Goog-Api-Key") apiKey: String,
        @Header("X-Goog-FieldMask") fieldMask: String = ROUTES_COMPUTE_FIELD_MASK,
        @Body request: ComputeRoutesRequestDto
    ): ComputeRoutesResponseDto

    companion object {
        const val PLACES_TEXT_SEARCH_FIELD_MASK: String =
            "places.id,places.displayName,places.formattedAddress,places.location"

        const val GEOCODE_DESTINATIONS_FIELD_MASK: String =
            "destinations.primary.displayName,destinations.primary.location,destinations.navigationPoints.location,destinations.navigationPoints.travelModes"

        const val GEOCODE_ADDRESS_FIELD_MASK: String =
            "results.formattedAddress,results.location,results.placeId"

        const val ROUTES_COMPUTE_FIELD_MASK: String =
            "routes.distanceMeters,routes.polyline.encodedPolyline,routes.legs.distanceMeters,routes.legs.steps.distanceMeters,routes.legs.steps.startLocation,routes.legs.steps.endLocation,routes.legs.steps.polyline.encodedPolyline,routes.legs.steps.navigationInstruction.instructions,routes.legs.steps.navigationInstruction.maneuver"

        const val TRAVEL_MODE_WALK: String = "WALK"
        const val UNITS_METRIC: String = "METRIC"
    }
}

/**
 * Production Google Maps Platform API Client backed by Retrofit 2 + OkHttp (10s timeouts)
 * + kotlinx.serialization. Stateless: zero caching to disk (NFR-05).
 */
class GoogleMapsApiClient(
    private val apiKey: String,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val modernService: ModernGoogleMapsRetrofitService = createDefaultModernService(),
    private val regionCode: String = DEFAULT_REGION_CODE,
    private val locationBiasRadiusMeters: Double = DEFAULT_LOCATION_BIAS_RADIUS_METERS
) : MapsApiPort {

    override val hasApiKey: Boolean
        get() = apiKey.isNotBlank()

    private val effectiveLanguageCode: String
        get() = localeConfig.languageTag.ifBlank { "en" }

    override suspend fun geocodeDestination(query: String): MapsApiResult<DestinationCandidate> {
        return geocodeDestination(query = query, userLocation = null)
    }

    override suspend fun geocodeDestination(
        query: String,
        userLocation: GeoPoint?
    ): MapsApiResult<DestinationCandidate> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return MapsApiResult.ZeroResults
        }
        if (!hasApiKey) {
            return MapsApiResult.ApiKeyMissing(
                "MAPS_API_KEY is not configured in local.properties."
            )
        }

        val languageCode = effectiveLanguageCode
        val locationBias = userLocation
            ?.takeIf { it.latitude.isFinite() && it.longitude.isFinite() }
            ?.let { loc ->
                PlacesLocationBiasDto(
                    circle = PlacesCircleDto(
                        center = GoogleLatLngDto(
                            latitude = loc.latitude,
                            longitude = loc.longitude
                        ),
                        radius = locationBiasRadiusMeters
                    )
                )
            }

        var stepAFailure: MapsApiResult.ApiError? = null

        // Step A — Primary Search: Places API (New) Text Search
        try {
            val response = modernService.searchText(
                apiKey = apiKey,
                fieldMask = ModernGoogleMapsRetrofitService.PLACES_TEXT_SEARCH_FIELD_MASK,
                request = PlacesTextSearchRequestDto(
                    textQuery = trimmed,
                    regionCode = regionCode,
                    languageCode = languageCode,
                    pageSize = 1,
                    locationBias = locationBias
                )
            )
            val firstPlace = response.places.firstOrNull()
            val fallbackLocation = firstPlace?.location?.toValidGeoPoint()
            if (firstPlace != null && fallbackLocation != null) {
                val placeId = firstPlace.id?.takeIf { it.isNotBlank() }
                val displayName = firstPlace.displayName?.text?.trim()?.ifEmpty { null }
                    ?: firstPlace.formattedAddress?.trim()?.ifEmpty { null }
                    ?: trimmed

                val finalLocation = if (placeId != null) {
                    val placeResource = if (placeId.startsWith("places/")) {
                        placeId
                    } else {
                        "places/$placeId"
                    }
                    val destinationDetails = try {
                        modernService.searchDestinations(
                            apiKey = apiKey,
                            fieldMask = ModernGoogleMapsRetrofitService.GEOCODE_DESTINATIONS_FIELD_MASK,
                            request = GeocodeDestinationsRequestDto(
                                place = placeResource,
                                travelModes = listOf(ModernGoogleMapsRetrofitService.TRAVEL_MODE_WALK),
                                languageCode = languageCode,
                                regionCode = regionCode
                            )
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                    chooseWalkingLocation(destinationDetails, fallbackLocation)
                } else {
                    fallbackLocation
                }

                return MapsApiResult.Success(
                    DestinationCandidate(
                        spokenQuery = trimmed,
                        resolvedName = displayName,
                        latitude = finalLocation.latitude,
                        longitude = finalLocation.longitude
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return MapsApiResult.NetworkError(
                sanitizeMessage(e.message) ?: "Network error while searching destination."
            )
        } catch (e: HttpException) {
            if (e.code() == 401 || e.code() == 403) {
                return MapsApiResult.ApiError(
                    status = "HTTP_${e.code()}",
                    message = extractSanitizedGoogleErrorMessage(
                        e,
                        fallback = "HTTP error during Places API request."
                    )
                )
            }
            if (e.code() != 404) {
                stepAFailure = MapsApiResult.ApiError(
                    status = "HTTP_${e.code()}",
                    message = extractSanitizedGoogleErrorMessage(
                        e,
                        fallback = "HTTP error during Places API request."
                    )
                )
            }
        } catch (e: Exception) {
            stepAFailure = MapsApiResult.ApiError(
                status = "PARSE_OR_CLIENT_ERROR",
                message = sanitizeMessage(e.message) ?: e::class.java.simpleName
            )
        }

        // Step B — Geocoding API v4 Address Fallback
        return try {
            val addressResponse = modernService.geocodeAddress(
                addressQuery = trimmed,
                regionCode = regionCode,
                languageCode = languageCode,
                apiKey = apiKey,
                fieldMask = ModernGoogleMapsRetrofitService.GEOCODE_ADDRESS_FIELD_MASK
            )
            val firstResult = addressResponse.results.firstOrNull()
            val fallbackLocation = firstResult?.location?.toValidGeoPoint()
            if (firstResult != null && fallbackLocation != null) {
                val displayName = firstResult.formattedAddress?.trim()?.ifEmpty { null } ?: trimmed
                val destinationDetails = try {
                    modernService.searchDestinations(
                        apiKey = apiKey,
                        fieldMask = ModernGoogleMapsRetrofitService.GEOCODE_DESTINATIONS_FIELD_MASK,
                        request = GeocodeDestinationsRequestDto(
                            addressQuery = GeocodeAddressQueryDto(addressQuery = trimmed),
                            travelModes = listOf(ModernGoogleMapsRetrofitService.TRAVEL_MODE_WALK),
                            languageCode = languageCode,
                            regionCode = regionCode
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                val finalLocation = chooseWalkingLocation(destinationDetails, fallbackLocation)
                MapsApiResult.Success(
                    DestinationCandidate(
                        spokenQuery = trimmed,
                        resolvedName = displayName,
                        latitude = finalLocation.latitude,
                        longitude = finalLocation.longitude
                    )
                )
            } else {
                stepAFailure ?: MapsApiResult.ZeroResults
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            MapsApiResult.NetworkError(
                sanitizeMessage(e.message) ?: "Network error while geocoding destination."
            )
        } catch (e: HttpException) {
            if (e.code() == 404) {
                stepAFailure ?: MapsApiResult.ZeroResults
            } else {
                MapsApiResult.ApiError(
                    status = "HTTP_${e.code()}",
                    message = extractSanitizedGoogleErrorMessage(
                        e,
                        fallback = "HTTP error during Geocoding API request."
                    )
                )
            }
        } catch (e: Exception) {
            MapsApiResult.ApiError(
                status = "PARSE_OR_CLIENT_ERROR",
                message = sanitizeMessage(e.message) ?: e::class.java.simpleName
            )
        }
    }

    override suspend fun fetchWalkingRoute(
        origin: GeoPoint,
        destination: DestinationCandidate
    ): MapsApiResult<WalkingRoute> {
        if (!hasApiKey) {
            return MapsApiResult.ApiKeyMissing(
                "MAPS_API_KEY is not configured in local.properties."
            )
        }

        val request = ComputeRoutesRequestDto(
            origin = RouteWaypointDto(
                location = RouteLocationDto(
                    latLng = GoogleLatLngDto(
                        latitude = origin.latitude,
                        longitude = origin.longitude
                    )
                )
            ),
            destination = RouteWaypointDto(
                location = RouteLocationDto(
                    latLng = GoogleLatLngDto(
                        latitude = destination.latitude,
                        longitude = destination.longitude
                    )
                )
            ),
            travelMode = ModernGoogleMapsRetrofitService.TRAVEL_MODE_WALK,
            languageCode = effectiveLanguageCode,
            regionCode = regionCode,
            units = ModernGoogleMapsRetrofitService.UNITS_METRIC
        )

        return try {
            val response = modernService.computeRoutes(
                apiKey = apiKey,
                fieldMask = ModernGoogleMapsRetrofitService.ROUTES_COMPUTE_FIELD_MASK,
                request = request
            )
            parseRoutesV2Response(origin, destination, response)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            MapsApiResult.NetworkError(
                sanitizeMessage(e.message) ?: "Network error while requesting walking directions."
            )
        } catch (e: HttpException) {
            if (e.code() == 404) {
                MapsApiResult.ZeroResults
            } else {
                MapsApiResult.ApiError(
                    status = "HTTP_${e.code()}",
                    message = extractSanitizedGoogleErrorMessage(
                        e,
                        fallback = "HTTP error during Routes API request."
                    )
                )
            }
        } catch (e: Exception) {
            MapsApiResult.ApiError(
                status = "PARSE_OR_CLIENT_ERROR",
                message = sanitizeMessage(e.message) ?: e::class.java.simpleName
            )
        }
    }

    internal fun chooseWalkingLocation(
        destinationDetails: GeocodeDestinationsResponseDto?,
        fallbackLocation: GeoPoint
    ): GeoPoint {
        val primaryDestination = destinationDetails?.destinations?.firstOrNull()
            ?: return fallbackLocation

        val walkNavigationPoint = primaryDestination.navigationPoints
            .firstOrNull { navPoint ->
                navPoint.travelModes.any {
                    it.equals(ModernGoogleMapsRetrofitService.TRAVEL_MODE_WALK, ignoreCase = true)
                } && navPoint.location?.toValidGeoPoint() != null
            }
            ?.location
            ?.toValidGeoPoint()

        if (walkNavigationPoint != null) {
            return walkNavigationPoint
        }

        return primaryDestination.primary?.location?.toValidGeoPoint() ?: fallbackLocation
    }

    internal fun parseRoutesV2Response(
        origin: GeoPoint,
        destination: DestinationCandidate,
        response: ComputeRoutesResponseDto
    ): MapsApiResult<WalkingRoute> {
        val primaryRoute = response.routes.firstOrNull() ?: return MapsApiResult.ZeroResults
        val primaryLeg = primaryRoute.legs.firstOrNull() ?: return MapsApiResult.ZeroResults
        if (primaryLeg.steps.isEmpty()) {
            return MapsApiResult.ZeroResults
        }

        val destinationPoint = GeoPoint(destination.latitude, destination.longitude)
        val parsedSteps = primaryLeg.steps.mapIndexed { idx, stepDto ->
            val startLoc = stepDto.startLocation?.latLng?.toValidGeoPoint() ?: origin
            val endLoc = stepDto.endLocation?.latLng?.toValidGeoPoint() ?: destinationPoint
            val distMeters = stepDto.distanceMeters?.toDouble()
                ?.takeIf { it.isFinite() && it > 0.0 }
                ?: RouteGeometry.haversineMeters(startLoc, endLoc)
            val cleanInstruction = HtmlInstructionSanitizer.stripHtml(
                stepDto.navigationInstruction?.instructions.orEmpty()
            ).ifBlank { localeConfig.defaultContinueStraightInstruction }
            val stepPolyline = stepDto.polyline?.encodedPolyline
                ?.takeIf { it.isNotBlank() }
                ?.let { RouteGeometry.decodePolyline(it) }
                .orEmpty()

            RouteStep(
                index = idx,
                instruction = cleanInstruction,
                maneuver = stepDto.navigationInstruction?.maneuver?.takeIf { it.isNotBlank() },
                distanceMeters = distMeters,
                initialSteps = RouteGeometry.metersToSteps(distMeters),
                startLocation = startLoc,
                endLocation = endLoc,
                polylinePoints = stepPolyline
            )
        }

        val overviewPoints = primaryRoute.polyline?.encodedPolyline
            ?.takeIf { it.isNotBlank() }
            ?.let { RouteGeometry.decodePolyline(it) }
            ?.takeIf { it.size >= 2 }
            ?: parsedSteps.flatMap { step ->
                step.polylinePoints.ifEmpty { listOf(step.startLocation, step.endLocation) }
            }

        val totalDistanceMeters = primaryRoute.distanceMeters?.toDouble()
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: primaryLeg.distanceMeters?.toDouble()
                ?.takeIf { it.isFinite() && it > 0.0 }
            ?: parsedSteps.sumOf { it.distanceMeters }

        return MapsApiResult.Success(
            WalkingRoute(
                destination = destination,
                origin = origin,
                overviewPolylinePoints = overviewPoints,
                steps = parsedSteps,
                totalDistanceMeters = totalDistanceMeters,
                totalSteps = RouteGeometry.metersToSteps(totalDistanceMeters)
            )
        )
    }

    internal fun parseGeocodeResponse(
        spokenQuery: String,
        response: GeocodeResponseDto
    ): MapsApiResult<DestinationCandidate> {
        return when (response.status.uppercase(Locale.US)) {
            "OK" -> {
                val first = response.results.firstOrNull() ?: return MapsApiResult.ZeroResults
                val location = first.geometry?.location ?: return MapsApiResult.ZeroResults
                val displayName = first.formattedAddress.trim().ifEmpty { spokenQuery }
                MapsApiResult.Success(
                    DestinationCandidate(
                        spokenQuery = spokenQuery,
                        resolvedName = displayName,
                        latitude = location.lat,
                        longitude = location.lng
                    )
                )
            }

            "ZERO_RESULTS", "NOT_FOUND" -> MapsApiResult.ZeroResults
            else -> MapsApiResult.ApiError(
                status = response.status.ifBlank { "UNKNOWN_ERROR" },
                message = response.errorMessage ?: "Geocoding API returned status ${response.status}"
            )
        }
    }

    internal fun parseDirectionsResponse(
        origin: GeoPoint,
        destination: DestinationCandidate,
        response: DirectionsResponseDto
    ): MapsApiResult<WalkingRoute> {
        return when (response.status.uppercase(Locale.US)) {
            "OK" -> {
                val primaryRoute = response.routes.firstOrNull() ?: return MapsApiResult.ZeroResults
                val primaryLeg = primaryRoute.legs.firstOrNull() ?: return MapsApiResult.ZeroResults
                if (primaryLeg.steps.isEmpty()) {
                    return MapsApiResult.ZeroResults
                }

                val parsedSteps = primaryLeg.steps.mapIndexed { idx, stepDto ->
                    val startLoc = stepDto.startLocation?.let { GeoPoint(it.lat, it.lng) } ?: origin
                    val endLoc = stepDto.endLocation?.let { GeoPoint(it.lat, it.lng) }
                        ?: GeoPoint(destination.latitude, destination.longitude)
                    val distMeters = (stepDto.distance?.value?.toDouble() ?: 0.0)
                        .takeIf { it > 0.0 }
                        ?: RouteGeometry.haversineMeters(startLoc, endLoc)
                    val cleanInstruction = HtmlInstructionSanitizer.stripHtml(stepDto.htmlInstructions)
                        .ifBlank { localeConfig.defaultContinueStraightInstruction }
                    val stepPolyline = stepDto.polyline?.points
                        ?.takeIf { it.isNotBlank() }
                        ?.let { RouteGeometry.decodePolyline(it) }
                        .orEmpty()

                    RouteStep(
                        index = idx,
                        instruction = cleanInstruction,
                        maneuver = stepDto.maneuver,
                        distanceMeters = distMeters,
                        initialSteps = RouteGeometry.metersToSteps(distMeters),
                        startLocation = startLoc,
                        endLocation = endLoc,
                        polylinePoints = stepPolyline
                    )
                }

                val overviewPoints = primaryRoute.overviewPolyline?.points
                    ?.takeIf { it.isNotBlank() }
                    ?.let { RouteGeometry.decodePolyline(it) }
                    ?.takeIf { it.size >= 2 }
                    ?: parsedSteps.flatMap { step ->
                        step.polylinePoints.ifEmpty { listOf(step.startLocation, step.endLocation) }
                    }

                val totalMeters = primaryLeg.distance?.value?.toDouble()
                    ?.takeIf { it > 0.0 }
                    ?: parsedSteps.sumOf { it.distanceMeters }

                MapsApiResult.Success(
                    WalkingRoute(
                        destination = destination,
                        origin = origin,
                        overviewPolylinePoints = overviewPoints,
                        steps = parsedSteps,
                        totalDistanceMeters = totalMeters,
                        totalSteps = RouteGeometry.metersToSteps(totalMeters)
                    )
                )
            }

            "ZERO_RESULTS", "NOT_FOUND" -> MapsApiResult.ZeroResults
            else -> MapsApiResult.ApiError(
                status = response.status.ifBlank { "UNKNOWN_ERROR" },
                message = response.errorMessage ?: "Directions API returned status ${response.status}"
            )
        }
    }

    private fun extractSanitizedGoogleErrorMessage(
        exception: HttpException,
        fallback: String
    ): String {
        val rawBody = try {
            exception.response()?.errorBody()?.string()
        } catch (_: Exception) {
            null
        }
        val parsedGoogleMessage = if (!rawBody.isNullOrBlank()) {
            try {
                defaultJson.decodeFromString<GoogleApiErrorEnvelopeDto>(rawBody)
                    .error
                    ?.message
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val candidate = parsedGoogleMessage
            ?: exception.message()
            ?: fallback
        return sanitizeMessage(candidate) ?: fallback
    }

    private fun sanitizeMessage(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        var sanitized = if (apiKey.length >= 4) {
            trimmed.replace(apiKey, REDACTED_TOKEN)
        } else {
            trimmed
        }
        sanitized = API_KEY_PATTERN.replace(sanitized, REDACTED_TOKEN)
        return sanitized
    }

    companion object {
        const val BASE_URL: String = "https://maps.googleapis.com/"
        const val TIMEOUT_SECONDS: Long = 10L
        const val DEFAULT_REGION_CODE: String = "JO"
        const val DEFAULT_LOCATION_BIAS_RADIUS_METERS: Double = 10_000.0

        private const val REDACTED_TOKEN: String = "[REDACTED]"
        private val API_KEY_PATTERN: Regex = Regex("AIza[0-9A-Za-z_\\-]{10,}")

        @OptIn(ExperimentalSerializationApi::class)
        val defaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            encodeDefaults = true
            explicitNulls = false
        }

        private fun createDefaultOkHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        }

        fun createDefaultModernService(baseUrl: String = BASE_URL): ModernGoogleMapsRetrofitService {
            val contentType = "application/json; charset=UTF-8".toMediaType()
            return Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(createDefaultOkHttpClient())
                .addConverterFactory(defaultJson.asConverterFactory(contentType))
                .build()
                .create(ModernGoogleMapsRetrofitService::class.java)
        }

        fun createDefaultService(baseUrl: String = BASE_URL): GoogleMapsRetrofitService {
            val contentType = "application/json; charset=UTF-8".toMediaType()
            return Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(createDefaultOkHttpClient())
                .addConverterFactory(defaultJson.asConverterFactory(contentType))
                .build()
                .create(GoogleMapsRetrofitService::class.java)
        }
    }
}
