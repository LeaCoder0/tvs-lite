package io.github.leacoder0.tvslite.cloud

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Wire models for the TVS Connect ICE API (tvsconnectapi.tvsmotor.com).
 *
 * Every @SerialName below was read from the Gson @SerializedName annotations (or, where the
 * app has none, the kept Java field names) in the decoded smali of com.tvsm.connect 8.14.2:
 *   LoginRequest / LoginResponse / Data          com.tvsm.connect.onboarding.model.*
 *   VerifyOTPRequest / VerifyOTPResponse         com.tvsm.connect.onboarding.model.*
 *   VerifyOtpIceEvData.iceUser element           com.tvsm.connect.user.response.VerifyOtpResponse
 *   GetVehicleDetailsResponse / VehicleDetailsData, element
 *                                                com.tvsm.connect.service.model.vehiclelist.VehicleData
 *   RefreshTokenRequest / RefreshTokenResponse / RefreshTokenModel  com.tvsm.connect.user.*
 *   ApacheVehicleUsageResponse / ApacheVehicleUsageModel (+ Gears/Modes entities)
 *
 * Parsing is lenient: unknown keys are ignored, every field is nullable, and numeric/ID fields
 * accept either a JSON number or a JSON string (the app itself is inconsistent, e.g.
 * VehicleTypeId is a String in VehicleData but an Object in the overview Data).
 */
internal val TvsJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = true
}

private fun JsonElement.primitiveContentOrNull(): String? = when (this) {
    is JsonNull -> null
    is JsonPrimitive -> content
    else -> null
}

/** Accepts string, number or boolean; anything else becomes null. */
object LenientStringSerializer : KSerializer<String?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LenientString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeString()
        return json.decodeJsonElement().primitiveContentOrNull()
    }

    override fun serialize(encoder: Encoder, value: String?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value)
    }
}

/** Accepts a number or a numeric string ("12.5"); blank / non-numeric becomes null. */
object LenientDoubleSerializer : KSerializer<Double?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LenientDouble", PrimitiveKind.DOUBLE)

    override fun deserialize(decoder: Decoder): Double? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeDouble()
        return json.decodeJsonElement().primitiveContentOrNull()?.trim()?.toDoubleOrNull()
    }

    override fun serialize(encoder: Encoder, value: Double?) {
        if (value == null) encoder.encodeNull() else encoder.encodeDouble(value)
    }
}

/** Accepts an integer, a whole-valued double (3.0) or a numeric string. */
object LenientLongSerializer : KSerializer<Long?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LenientLong", PrimitiveKind.LONG)

    override fun deserialize(decoder: Decoder): Long? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeLong()
        val raw = json.decodeJsonElement().primitiveContentOrNull()?.trim() ?: return null
        return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
    }

    override fun serialize(encoder: Encoder, value: Long?) {
        if (value == null) encoder.encodeNull() else encoder.encodeLong(value)
    }
}

/** Accepts true/false, "true"/"false", 1/0, "Y"/"N". */
object LenientBooleanSerializer : KSerializer<Boolean?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LenientBoolean", PrimitiveKind.BOOLEAN)

    override fun deserialize(decoder: Decoder): Boolean? {
        val json = decoder as? JsonDecoder ?: return decoder.decodeBoolean()
        return when (json.decodeJsonElement().primitiveContentOrNull()?.trim()?.lowercase()) {
            "true", "1", "y", "yes" -> true
            "false", "0", "n", "no" -> false
            else -> null
        }
    }

    override fun serialize(encoder: Encoder, value: Boolean?) {
        if (value == null) encoder.encodeNull() else encoder.encodeBoolean(value)
    }
}

typealias LStr = @Serializable(with = LenientStringSerializer::class) String?
typealias LDbl = @Serializable(with = LenientDoubleSerializer::class) Double?
typealias LLong = @Serializable(with = LenientLongSerializer::class) Long?
typealias LBool = @Serializable(with = LenientBooleanSerializer::class) Boolean?

/** Common envelope of every response: { Result, Message, StatusCode, ErrorMessages, Data }. */
@Serializable
data class ApiEnvelope<T>(
    @SerialName("Result") val result: LStr = null,
    @SerialName("Message") val message: LStr = null,
    @SerialName("StatusCode") val statusCode: LLong = null,
    /** Declared as java.lang.Object in the app; may be a string, array or object. */
    @SerialName("ErrorMessages") val errorMessages: JsonElement? = null,
    @SerialName("Data") val data: T? = null,
)

/** Flattens the free-form ErrorMessages value into readable strings. */
fun JsonElement?.flattenMessages(): List<String> = when (this) {
    null, is JsonNull -> emptyList()
    is JsonPrimitive -> listOfNotNull(content.takeIf { it.isNotBlank() })
    is JsonArray -> flatMap { it.flattenMessages() }
    is JsonObject -> values.flatMap { it.flattenMessages() }
}

/** Body of POST userlogin/authenticate. */
@Serializable
data class LoginRequest(
    @SerialName("MobileNumber") val mobileNumber: String,
    /** The app's "Get OTP" button sends false (UnifiedLoginFragment.loginAPI(..., false)). */
    @SerialName("IsSuppressOTP") val isSuppressOtp: Boolean = false,
    /** Hard-coded to 6 in UnifiedLoginFragment.loginAPI. */
    @SerialName("otpLength") val otpLength: Int = 6,
)

@Serializable
data class LoginData(
    @SerialName("MobileNumber") val mobileNumber: LStr = null,
    @SerialName("ICEUserId") val iceUserId: LStr = null,
    @SerialName("EVUserId") val evUserId: LStr = null,
)

/** Body of POST v4/userlogin/verifyloginotp. */
@Serializable
data class VerifyOtpRequest(
    @SerialName("Mobilenumber") val mobileNumber: String,
    @SerialName("Otp") val otp: String,
    /** Literal "Android" in UnifiedOTPFragment$verifyOtpAPINew$1. */
    @SerialName("deviceType") val deviceType: String = "Android",
    /**
     * The official app sends its FCM token here. We have no Firebase (by design), and the
     * report shows no evidence the server requires it, so it is sent empty.
     */
    @SerialName("androidToken") val androidToken: String = "",
    /** Literal "" in the app. */
    @SerialName("iosToken") val iosToken: String = "",
    /**
     * The app sends a freshly generated RSA public key (Base64 X.509, NO_WRAP) and keeps the
     * private half as PRIVATE_SECRET_KEY. The report could not establish its purpose or that
     * the server requires it, so it is left empty.
     */
    @SerialName("PublicKey") val publicKey: String = "",
)

@Serializable
data class VerifyOtpData(
    @SerialName("iceUser") val iceUser: List<IceUser>? = null,
    /** EV accounts are out of scope; kept opaque. */
    @SerialName("evUser") val evUser: List<JsonElement>? = null,
)

/** Element of iceUser: com.tvsm.connect.user.response.VerifyOtpResponse. */
@Serializable
data class IceUser(
    @SerialName("UserId") val userId: LStr = null,
    @SerialName("Token") val token: LStr = null,
    @SerialName("AccessToken") val accessToken: LStr = null,
    @SerialName("RefreshToken") val refreshToken: LStr = null,
    @SerialName("FullName") val fullName: LStr = null,
    @SerialName("MobileNumber") val mobileNumber: LStr = null,
    @SerialName("Email") val email: LStr = null,
    @SerialName("Addedvehiclecount") val addedVehicleCount: LLong = null,
    @SerialName("PublicKey") val publicKey: LStr = null,
) {
    override fun toString(): String = "IceUser(userId=$userId, tokens=<redacted>)"
}

/** Body of POST RegisterUser/RefreshJWTToken. */
@Serializable
data class RefreshTokenRequest(
    /** Literal "refreshToken" in TokenAuthenticator.authenticate. */
    @SerialName("requestType") val requestType: String = "refreshToken",
)

@Serializable
data class RefreshTokenModel(
    @SerialName("AccessToken") val accessToken: LStr = null,
    @SerialName("RefreshToken") val refreshToken: LStr = null,
) {
    override fun toString(): String = "RefreshTokenModel(<redacted>)"
}

/** Data of GET v3/vehicle/vehiclelist: { iceData: [VehicleData], evData, nonTvsevData }. */
@Serializable
data class VehicleListData(
    @SerialName("iceData") val iceData: List<Vehicle>? = null,
    @SerialName("evData") val evData: List<JsonElement>? = null,
    @SerialName("nonTvsevData") val nonTvsEvData: List<JsonElement>? = null,
)

@Serializable
data class Vehicle(
    @SerialName("UserVehicleId") val userVehicleId: LStr = null,
    @SerialName("UserId") val userId: LStr = null,
    /** Chassis number / VIN. */
    @SerialName("FRAME_NO") val vin: LStr = null,
    @SerialName("ENGINE_NO") val engineNo: LStr = null,
    @SerialName("REG_NO") val regNo: LStr = null,
    @SerialName("ModelId") val modelId: LStr = null,
    @SerialName("dmpModelId") val dmpModelId: LStr = null,
    /** 27 = Apache RTR 160 4V SmartXonnect (KEYS.APACHE_160_VEHICLE_TYPE_ID). */
    @SerialName("VehicleTypeId") val vehicleTypeId: LStr = null,
    @SerialName("VehicleModelName") val modelName: LStr = null,
    @SerialName("VehicleMakeName") val makeName: LStr = null,
    @SerialName("VehicleType") val vehicleType: LStr = null,
    @SerialName("SERIES") val series: LStr = null,
    @SerialName("BRAND_DESC") val brandDesc: LStr = null,
    @SerialName("NickName") val nickName: LStr = null,
    @SerialName("VehicleName") val vehicleName: LStr = null,
    /** The bike's BLE MAC address. */
    @SerialName("macId") val macId: LStr = null,
    @SerialName("IOT") val iot: LStr = null,
    @SerialName("IsSelected") val isSelected: LBool = null,
    @SerialName("SALE_DATE") val saleDate: LStr = null,
    @SerialName("LAST_SERVICE_DATE") val lastServiceDate: LStr = null,
    @SerialName("NEXT_SERVICE_DATE") val nextServiceDate: LStr = null,
    @SerialName("warranty") val warranty: LStr = null,
    @SerialName("odometerReading") val odometerReading: LDbl = null,
    @SerialName("lastFuelStatus") val lastFuelStatus: LDbl = null,
    @SerialName("distanceToEmpty") val distanceToEmpty: LDbl = null,
    @SerialName("averageMileage") val averageMileage: LDbl = null,
    @SerialName("topSpeed") val topSpeed: LDbl = null,
    @SerialName("totalDistanceTravelled") val totalDistanceTravelled: LDbl = null,
    @SerialName("totalRides") val totalRides: LLong = null,
    @SerialName("IsRideTaken") val isRideTaken: LBool = null,
    @SerialName("ImageUrl") val imageUrl: LStr = null,
) {
    /** Best human label: nickname, then model name. */
    val displayName: String
        get() = listOf(nickName, vehicleName, modelName).firstOrNull { !it.isNullOrBlank() }
            ?: "Vehicle"
}

/**
 * Data of GET vehicle/overview?userVehicleId=&VehicleTypeId=, the unified Apache dashboard:
 * ApacheVehicleInfoViewModel -> VehicleUsageUseCase -> ApacheDataSource.getVehicleUsageData ->
 * ApacheVehicleUsageResponse{Data: ApacheVehicleUsageModel}. The model has no @SerializedName
 * (except Gears/Modes), so Gson uses the field names verbatim.
 */
@Serializable
data class VehicleOverview(
    @SerialName("userId") val userId: LStr = null,
    @SerialName("userVehicleId") val userVehicleId: LStr = null,
    @SerialName("vehicleTypeId") val vehicleTypeId: LStr = null,
    @SerialName("lastUpdatedDate") val lastUpdatedDate: LStr = null,
    @SerialName("odometerReading") val odometerReading: LDbl = null,
    /** Unit (percent vs bars) not confirmed. */
    @SerialName("lastFuelStatus") val lastFuelStatus: LDbl = null,
    @SerialName("cruisingRange") val cruisingRange: LDbl = null,
    @SerialName("batteryVoltage") val batteryVoltage: LDbl = null,
    @SerialName("totalRides") val totalRides: LLong = null,
    @SerialName("totalTours") val totalTours: LLong = null,
    @SerialName("totalTravelledDistance") val totalTravelledDistance: LDbl = null,
    /** Milliseconds: the app renders it with DateUtils.getHoursFromMillis. */
    @SerialName("rideTime") val rideTimeMs: LLong = null,
    /** Assumed milliseconds, like rideTime. */
    @SerialName("totalTime") val totalTimeMs: LLong = null,
    @SerialName("topSpeed") val topSpeed: LDbl = null,
    @SerialName("averageSpeed") val averageSpeed: LDbl = null,
    @SerialName("vehicleTopSpeed") val vehicleTopSpeed: LDbl = null,
    @SerialName("vehicleAverageSpeed") val vehicleAverageSpeed: LDbl = null,
    @SerialName("vehicleBest0To60") val best0to60: LDbl = null,
    @SerialName("vehicleBest0To100") val best0to100: LDbl = null,
    @SerialName("maxAcceleration") val maxAcceleration: LDbl = null,
    @SerialName("maxDeceleration") val maxDeceleration: LDbl = null,
    @SerialName("altitude") val altitude: LDbl = null,
    @SerialName("temperature") val temperature: LDbl = null,
    @SerialName("frontTyrePressure") val frontTyrePressure: LDbl = null,
    @SerialName("rearTyrePressure") val rearTyrePressure: LDbl = null,
    @SerialName("speedoSWVersion") val speedoSwVersion: LDbl = null,
    @SerialName("Modes") val modesRaw: List<RideModeUsage>? = null,
    @SerialName("Gears") val gearsRaw: List<GearUsage>? = null,
) {
    /** Per-ride-mode breakdown, only modes that carry data. */
    val modes: List<ModeStats>
        get() = modesRaw.orEmpty().map {
            ModeStats(
                name = apacheModeName(it.modeTypeId),
                distance = it.totalDistanceCovered,
                durationMs = it.totalDuration,
                mileage = it.mileage,
            )
        }.filter { it.hasData }

    val gears: List<GearUsage>
        get() = gearsRaw.orEmpty()
            .filter { (it.totalDistanceCovered ?: 0.0) > 0 || (it.totalDuration ?: 0) > 0 }
            .sortedBy { it.gearNumber ?: Long.MAX_VALUE }
}

/** Element of Modes: com.tvsm.iqubeindia.db.core.bluetooth.entity.ApacheRideModesDataModel. */
@Serializable
data class RideModeUsage(
    @SerialName("modeTypeId") val modeTypeId: LLong = null,
    @SerialName("totalDistanceCovered") val totalDistanceCovered: LDbl = null,
    @SerialName("totalDuration") val totalDuration: LLong = null,
    @SerialName("mileage") val mileage: LDbl = null,
    @SerialName("cruisingRange") val cruisingRange: LDbl = null,
)

/** Element of Gears: com.tvsm.iqubeindia.db.core.bluetooth.entity.ApacheGearDataModel. */
@Serializable
data class GearUsage(
    @SerialName("gearNumber") val gearNumber: LLong = null,
    @SerialName("totalDistanceCovered") val totalDistanceCovered: LDbl = null,
    @SerialName("totalDuration") val totalDuration: LLong = null,
    @SerialName("topSpeed") val topSpeed: LDbl = null,
    @SerialName("averageSpeed") val averageSpeed: LDbl = null,
    @SerialName("averageRPM") val averageRpm: LDbl = null,
)

data class ModeStats(
    val name: String,
    val distance: Double?,
    val durationMs: Long?,
    val mileage: Double?,
) {
    val hasData: Boolean
        get() = listOf(distance, durationMs?.toDouble(), mileage).any { it != null && it != 0.0 }
}

/**
 * Names from KEYS$APACHE_RIDE_MODES (URBAN 0, RAIN 1, TOUR 2, RALLY 3; +9 = night variant).
 * Whether the RTR 160 4V reports these same ids is not confirmed; unknown ids show as "Mode N".
 */
fun apacheModeName(id: Long?): String {
    if (id == null) return "Unknown mode"
    val base = when (id % 9) { 0L -> "Urban"; 1L -> "Rain"; 2L -> "Tour"; 3L -> "Rally"; else -> null }
    return when {
        id in 0..3 && base != null -> base
        id in 9..12 && base != null -> "$base (night)"
        else -> "Mode $id"
    }
}
