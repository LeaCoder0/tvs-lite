package io.github.leacoder0.tvslite.cloud

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.Route
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Credentials issued by verifyloginotp. */
data class AuthTokens(
    val userId: String,
    /** Sent as the `token` header (VerifyOtpResponse.Token). */
    val token: String,
    val accessToken: String,
    val refreshToken: String,
    val iceUserId: String,
    val evUserId: String,
) {
    override fun toString(): String = "AuthTokens(userId=$userId, <redacted>)"
}

/** Where the client reads and writes credentials. Called from OkHttp threads. */
interface TokenStore {
    fun tokens(): AuthTokens?
    fun onTokensRefreshed(accessToken: String, refreshToken: String)
    /** The refresh token was rejected: the user must sign in again. */
    fun onSessionExpired()
}

/** Static device facts that go into the TVS-User-Agent header. */
data class DeviceInfo(
    /** Stable random per-install UUID; also sent as the `deviceId` header. */
    val deviceUuid: String,
    val manufacturer: String,
    val model: String,
    /** Build.VERSION.SDK_INT as a string, exactly like the app. */
    val osVersion: String,
    /** "<widthPx>x<heightPx>". */
    val resolution: String,
    /** e.g. "en_IN". */
    val locale: String,
)

object TvsUserAgent {
    const val APP_NAME = "TvsConnect"
    const val APP_VERSION_NAME = "8.14.2"
    const val APP_VERSION_CODE = "338"

    /**
     * Same keys and order as com.tvsm.connect.common.util.TVSUserAgent.getTVSUserAgent().
     * The official app puts ANDROID_ID in deviceUUID; we send our own per-install UUID.
     */
    fun build(device: DeviceInfo, appUserId: String?): String = buildJsonObject {
        put("appName", APP_NAME)
        put("appVersionCode", APP_VERSION_CODE)
        put("appVersionName", APP_VERSION_NAME)
        put("appUserId", appUserId.orEmpty())
        put("deviceManufacturer", device.manufacturer)
        put("deviceModel", device.model)
        put("deviceUUID", device.deviceUuid)
        put("os", "android")
        put("osVersion", device.osVersion)
        put("deviceResolution", device.resolution)
        put("locale", device.locale)
        put("lastModified", "")
    }.toString()
}

/** A failed API call, carrying whatever the server said. */
open class TvsApiException(
    message: String,
    val httpCode: Int? = null,
    val statusCode: Long? = null,
    val serverMessage: String? = null,
    val errorMessages: List<String> = emptyList(),
    cause: Throwable? = null,
) : Exception(message, cause)

class SessionExpiredException :
    TvsApiException("Your session has expired. Please sign in again.", httpCode = 401)

class NotSignedInException : TvsApiException("Not signed in.")

/** Result of requestOtp: ids the server wants echoed back on verify. */
data class OtpChallenge(
    val mobile: String,
    val iceUserId: String?,
    val evUserId: String?,
)

data class SignedInUser(
    val tokens: AuthTokens,
    val mobile: String,
    val fullName: String?,
)

/**
 * Minimal client for the TVS Connect ICE account API, built from static
 * analysis of the official app 8.14.2 (Retrofit annotations of OnBoardingAPIService, ICEApiService,
 * RefreshTokenService; header interceptors in NetworkModule and RestClient; TokenAuthenticator).
 *
 * Tokens are never logged: AuthTokens/IceUser/RefreshTokenModel redact themselves in toString,
 * and this class installs no logging interceptor.
 */
class TvsApi(
    baseUrl: String = DEFAULT_BASE_URL,
    private val device: DeviceInfo,
    private val tokenStore: TokenStore,
    baseClient: OkHttpClient = OkHttpClient(),
) {
    private val base: HttpUrl = baseUrl.toHttpUrl()

    /** Used for login and for the refresh call itself: no authenticator, so no recursion. */
    private val plainClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .authenticator(Authenticator.NONE)
        .build()

    private val authClient: OkHttpClient = plainClient.newBuilder()
        .authenticator(RefreshAuthenticator())
        .build()

    /** POST userlogin/authenticate: the server sends an SMS OTP. */
    suspend fun requestOtp(mobile: String): Result<OtpChallenge> = runCatchingApi {
        val body = TvsJson.encodeToString(LoginRequest.serializer(), LoginRequest(mobile))
        val request = Request.Builder()
            .url(url("userlogin/authenticate"))
            .header("deviceId", device.deviceUuid)
            .post(body.toRequestBody(JSON))
            .build()
        val env = execute(plainClient, request, LoginData.serializer())
        OtpChallenge(mobile, env.data?.iceUserId, env.data?.evUserId)
    }

    /**
     * POST v4/userlogin/verifyloginotp. Picks the first iceUser entry (the ICE / Apache account).
     * [iceUserId]/[evUserId] come from [requestOtp]; the app defaults both to "0".
     */
    suspend fun verifyOtp(
        mobile: String,
        otp: String,
        iceUserId: String? = null,
        evUserId: String? = null,
    ): Result<SignedInUser> = runCatchingApi {
        val ice = iceUserId?.takeIf { it.isNotBlank() } ?: "0"
        val ev = evUserId?.takeIf { it.isNotBlank() } ?: "0"
        val body = TvsJson.encodeToString(
            VerifyOtpRequest.serializer(), VerifyOtpRequest(mobileNumber = mobile, otp = otp),
        )
        val request = Request.Builder()
            .url(url("v4/userlogin/verifyloginotp"))
            .header("version", VERIFY_OTP_VERSION)
            .header("ICEUserId", ice)
            .header("EVUserId", ev)
            .header("TVS-User-Agent", TvsUserAgent.build(device, null))
            .header("deviceId", device.deviceUuid)
            .post(body.toRequestBody(JSON))
            .build()
        val env = execute(plainClient, request, VerifyOtpData.serializer())
        val user = env.data?.iceUser?.firstOrNull()
            ?: throw TvsApiException(
                env.message?.takeIf { it.isNotBlank() }
                    ?: "No TVS Connect (ICE) account was returned for this number.",
                statusCode = env.statusCode, serverMessage = env.message,
                errorMessages = env.errorMessages.flattenMessages(),
            )
        val userId = user.userId
        val accessToken = user.accessToken
        val refreshToken = user.refreshToken
        if (userId.isNullOrBlank() || accessToken.isNullOrBlank() || refreshToken.isNullOrBlank()) {
            throw TvsApiException(
                "The server did not return login tokens.",
                statusCode = env.statusCode, serverMessage = env.message,
            )
        }
        SignedInUser(
            tokens = AuthTokens(
                userId = userId,
                token = user.token.orEmpty(),
                accessToken = accessToken,
                refreshToken = refreshToken,
                iceUserId = if (ice == "0") userId else ice,
                evUserId = ev,
            ),
            mobile = user.mobileNumber?.takeIf { it.isNotBlank() } ?: mobile,
            fullName = user.fullName?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * GET v3/Vehicle/vehiclelistdetails?mobileNo=..., returning the ICE vehicles.
     * The unified dashboard (VehicleGarageActivity.callVehicleListAPI) builds this URL from
     * URLUtils.VEHICLE_DETAILS_API and calls the same OnBoardingAPIService.getVehicleList(@Url):
     * same query/headers, response GetVehicleDetailsResponse. The older v3/vehicle/vehiclelist
     * is gone server-side ("No HTTP resource was found").
     */
    suspend fun vehicles(mobile: String): Result<List<Vehicle>> = runCatchingApi {
        val t = requireTokens()
        val request = Request.Builder()
            .url(url(VEHICLE_LIST_PATH).newBuilder()
                .addQueryParameter("mobileNo", mobile).build())
            .header("userid", t.userId)
            .header("AccessToken", t.accessToken)
            .header("RefreshToken", t.refreshToken)
            .header("ICEUserId", t.iceUserId)
            .header("EVUserId", t.evUserId)
            .get()
            .build()
        execute(authClient, request, VehicleListData.serializer()).data?.iceData.orEmpty()
    }

    /**
     * GET vehicle/overview?userVehicleId=&VehicleTypeId= (unified Apache dashboard:
     * ApacheDataSource.getVehicleUsageData, served by the ICE Retrofit whose interceptor adds
     * TVS-User-Agent, userid and token). An empty Data is not "no stats": it fails with the server's reason (status, message,
     * ErrorMessages) instead of hiding the card.
     */
    suspend fun overview(vehicle: Vehicle): Result<VehicleOverview?> = runCatchingApi {
        val t = requireTokens()
        val request = Request.Builder()
            .url(url(OVERVIEW_PATH).newBuilder()
                .addQueryParameter("userVehicleId", vehicle.userVehicleId.orEmpty())
                .addQueryParameter("VehicleTypeId", vehicle.vehicleTypeId.orEmpty())
                .build())
            .header("TVS-User-Agent", TvsUserAgent.build(device, t.userId))
            .header("userid", t.userId)
            .header("token", t.token)
            .get()
            .build()
        val envelope = execute(authClient, request, VehicleOverview.serializer())
        envelope.data ?: throw TvsApiException(
            message = listOfNotNull(
                "No stats returned",
                envelope.statusCode?.let { "status $it" },
                envelope.message?.takeIf { it.isNotBlank() },
            ).joinToString(" · ") + (envelope.errorMessages.flattenMessages().takeIf { it.isNotEmpty() }
                ?.joinToString("; ", prefix = " — ") ?: ""),
            statusCode = envelope.statusCode,
            serverMessage = envelope.message,
            errorMessages = envelope.errorMessages.flattenMessages(),
        )
    }

    /**
     * Token refresh, mirroring com.tvsm.connect.webservice.TokenAuthenticator. Ignores calls
     * without an accessToken header and responses already retried once. If another call
     * refreshed while this one waited, it just retries with the new token. A network error
     * during refresh is transient and keeps the session.
     */
    private inner class RefreshAuthenticator : Authenticator {
        override fun authenticate(route: Route?, response: Response): Request? {
            val request = response.request
            val sentAccess = request.header("accessToken") ?: return null
            if (response.priorResponse != null) return null
            synchronized(refreshLock) {
                val current = tokenStore.tokens() ?: return null
                if (current.accessToken != sentAccess) return request.withTokens(current)
                return when (val outcome = refresh(current)) {
                    is RefreshOutcome.Ok -> {
                        tokenStore.onTokensRefreshed(outcome.accessToken, outcome.refreshToken)
                        request.withTokens(
                            current.copy(
                                accessToken = outcome.accessToken,
                                refreshToken = outcome.refreshToken,
                            ),
                        )
                    }
                    RefreshOutcome.Rejected -> {
                        tokenStore.onSessionExpired()
                        null
                    }
                    RefreshOutcome.NetworkError -> null
                }
            }
        }
    }

    private sealed interface RefreshOutcome {
        data class Ok(val accessToken: String, val refreshToken: String) : RefreshOutcome {
            override fun toString() = "Ok(<redacted>)"
        }
        data object Rejected : RefreshOutcome
        data object NetworkError : RefreshOutcome
    }

    private val refreshLock = Any()

    /**
     * POST RegisterUser/RefreshJWTToken, synchronously (we are on an OkHttp thread).
     * accessToken/refreshToken headers are declared on RefreshTokenService.refreshToken; the
     * rest are added by RestClient's interceptor for this URL. Like the app, only HTTP 200 with
     * a body carrying both tokens is accepted.
     */
    private fun refresh(t: AuthTokens): RefreshOutcome {
        val body = TvsJson.encodeToString(RefreshTokenRequest.serializer(), RefreshTokenRequest())
        val request = Request.Builder()
            .url(url("RegisterUser/RefreshJWTToken"))
            .header("accessToken", t.accessToken)
            .header("refreshToken", t.refreshToken)
            .header("Token", t.token)
            .header("UserId", t.iceUserId)
            .header("ICEUserId", t.iceUserId)
            .header("EVUserId", t.evUserId)
            .header("Accept", "*/*")
            .post(body.toRequestBody(JSON))
            .build()
        return try {
            plainClient.newCall(request).execute().use { resp ->
                if (resp.code != 200) return RefreshOutcome.Rejected
                val text = resp.body?.string().orEmpty()
                val env = runCatching {
                    TvsJson.decodeFromString(
                        ApiEnvelope.serializer(RefreshTokenModel.serializer()), text,
                    )
                }.getOrNull() ?: return RefreshOutcome.Rejected
                val access = env.data?.accessToken
                val refresh = env.data?.refreshToken
                if (access.isNullOrBlank() || refresh.isNullOrBlank()) RefreshOutcome.Rejected
                else RefreshOutcome.Ok(access, refresh)
            }
        } catch (e: IOException) {
            RefreshOutcome.NetworkError
        }
    }

    /** Replace token headers, keeping whichever header-name casing the request used. */
    private fun Request.withTokens(t: AuthTokens): Request {
        val b = newBuilder()
        headers.names().forEach { name ->
            when (name.lowercase()) {
                "accesstoken" -> b.header(name, t.accessToken)
                "refreshtoken" -> b.header(name, t.refreshToken)
            }
        }
        return b.build()
    }

    private fun url(path: String): HttpUrl =
        base.resolve(path) ?: throw IllegalArgumentException("Bad path $path")

    private fun requireTokens(): AuthTokens = tokenStore.tokens() ?: throw NotSignedInException()

    private suspend fun <T> execute(
        client: OkHttpClient,
        request: Request,
        dataSerializer: KSerializer<T>,
    ): ApiEnvelope<T> {
        val response = client.newCall(request).await()
        val (code, text) = response.use { it.code to (it.body?.string().orEmpty()) }
        val env = runCatching {
            TvsJson.decodeFromString(ApiEnvelope.serializer(dataSerializer), text)
        }.getOrNull()

        val serverMessage = env?.message?.takeIf { it.isNotBlank() }
        val errors = env?.errorMessages.flattenMessages()
        val status = env?.statusCode

        if (code !in 200..299) {
            if (code == 401 && tokenStore.tokens() == null && request.header("accessToken") != null) {
                throw SessionExpiredException()
            }
            throw TvsApiException(
                serverMessage ?: errors.firstOrNull() ?: "Server error (HTTP $code)",
                httpCode = code, statusCode = status, serverMessage = serverMessage,
                errorMessages = errors,
            )
        }
        if (env == null) {
            throw TvsApiException("Unexpected response from server (HTTP $code)", httpCode = code)
        }
        if (status != null && status !in 200L..299L) {
            throw TvsApiException(
                serverMessage ?: errors.firstOrNull() ?: "Request failed (StatusCode $status)",
                httpCode = code, statusCode = status, serverMessage = serverMessage,
                errorMessages = errors,
            )
        }
        return env
    }

    private suspend inline fun <T> runCatchingApi(crossinline block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: TvsApiException) {
            Result.failure(e)
        } catch (e: IOException) {
            Result.failure(TvsApiException("Network error: ${e.message ?: "no connection"}", cause = e))
        }

    companion object {
        const val DEFAULT_BASE_URL = "https://tvsconnectapi.tvsmotor.com/api/"
        const val VEHICLE_LIST_PATH = "v3/Vehicle/vehiclelistdetails"
        const val OVERVIEW_PATH = "vehicle/overview"

        /** UnifiedOTPFragment passes the int 2 as the `version` header. */
        const val VERIFY_OTP_VERSION = "2"

        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, _, _ -> response.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
