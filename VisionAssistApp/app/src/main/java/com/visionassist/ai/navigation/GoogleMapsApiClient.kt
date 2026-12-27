package com.visionassist.ai.navigation

import com.visionassist.ai.core.DestinationCandidate
import com.visionassist.ai.core.VoiceLocaleConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.http.GET
import retrofit2.http.Query
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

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
 * Retrofit 2 contract for Google Geocoding API and Google Maps Directions API (walking mode)
 * strictly per TECH_SPEC Item 7, FR-04, FR-07, UC-02, and UC-05.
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

/**
 * Production Google Maps API Client backed by Retrofit 2 + OkHttp (6s connect/read timeouts)
 * + kotlinx.serialization (ignoreUnknownKeys = true). Stateless: zero caching to disk (NFR-05).
 */
class GoogleMapsApiClient(
    private val apiKey: String,
    private val localeConfig: VoiceLocaleConfig = VoiceLocaleConfig.EN_US,
    private val service: GoogleMapsRetrofitService = createDefaultService()
) : MapsApiPort {

    override val hasApiKey: Boolean
        get() = apiKey.isNotBlank()

    override suspend fun geocodeDestination(query: String): MapsApiResult<DestinationCandidate> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return MapsApiResult.ZeroResults
        }
        if (!hasApiKey) {
            return MapsApiResult.ApiKeyMissing(
                "MAPS_API_KEY is not configured in local.properties."
            )
        }

        return try {
            val response = service.geocode(
                address = trimmed,
                language = localeConfig.languageTag,
                apiKey = apiKey
            )
            parseGeocodeResponse(trimmed, response)
        } catch (e: IOException) {
            MapsApiResult.NetworkError(
                e.message ?: "Network error while geocoding destination."
            )
        } catch (e: HttpException) {
            MapsApiResult.ApiError(
                status = "HTTP_${e.code()}",
                message = e.message() ?: "HTTP error during Geocoding API request."
            )
        } catch (e: Exception) {
            MapsApiResult.ApiError(
                status = "PARSE_OR_CLIENT_ERROR",
                message = e.message ?: e::class.java.simpleName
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

        val originParam = formatLatLng(origin.latitude, origin.longitude)
        val destinationParam = formatLatLng(destination.latitude, destination.longitude)

        return try {
            val response = service.directions(
                origin = originParam,
                destination = destinationParam,
                mode = GoogleMapsRetrofitService.WALKING_MODE,
                language = localeConfig.languageTag,
                apiKey = apiKey
            )
            parseDirectionsResponse(origin, destination, response)
        } catch (e: IOException) {
            MapsApiResult.NetworkError(
                e.message ?: "Network error while requesting walking directions."
            )
        } catch (e: HttpException) {
            MapsApiResult.ApiError(
                status = "HTTP_${e.code()}",
                message = e.message() ?: "HTTP error during Directions API request."
            )
        } catch (e: Exception) {
            MapsApiResult.ApiError(
                status = "PARSE_OR_CLIENT_ERROR",
                message = e.message ?: e::class.java.simpleName
            )
        }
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

    companion object {
        const val BASE_URL: String = "https://maps.googleapis.com/"
        const val TIMEOUT_SECONDS: Long = 6L

        val defaultJson: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        private fun formatLatLng(lat: Double, lng: Double): String {
            return String.format(Locale.US, "%.6f,%.6f", lat, lng)
        }

        fun createDefaultService(baseUrl: String = BASE_URL): GoogleMapsRetrofitService {
            val okHttpClient = OkHttpClient.Builder()
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

            val contentType = "application/json; charset=UTF8".toMediaType()
            return Retrofit.Builder()
                .baseUrl(baseUrl)
                .client(okHttpClient)
                .addConverterFactory(defaultJson.asConverterFactory(contentType))
                .build()
                .create(GoogleMapsRetrofitService::class.java)
        }
    }
}
