package io.github.leacoder0.tvslite.cloud

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class TvsApiTest {

    private class MemoryTokenStore(var current: AuthTokens?) : TokenStore {
        var refreshedCount = 0
        var expired = false
        override fun tokens(): AuthTokens? = current
        override fun onTokensRefreshed(accessToken: String, refreshToken: String) {
            refreshedCount++
            current = current?.copy(accessToken = accessToken, refreshToken = refreshToken)
        }
        override fun onSessionExpired() {
            expired = true
            current = null
        }
    }

    private val device = DeviceInfo(
        deviceUuid = "11111111-2222-3333-4444-555555555555",
        manufacturer = "Google",
        model = "Pixel",
        osVersion = "34",
        resolution = "1080x2400",
        locale = "en_IN",
    )

    private val signedIn = AuthTokens(
        userId = "123456", token = "sess-tok", accessToken = "acc-old",
        refreshToken = "ref-old", iceUserId = "123456", evUserId = "0",
    )

    private lateinit var server: MockWebServer
    private lateinit var store: MemoryTokenStore
    private lateinit var api: TvsApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = MemoryTokenStore(null)
        api = TvsApi(baseUrl = server.url("/api/").toString(), device = device, tokenStore = store)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun take(): RecordedRequest = server.takeRequest(5, TimeUnit.SECONDS)!!

    private fun RecordedRequest.jsonBody(): JsonObject =
        Json.parseToJsonElement(body.readUtf8()).jsonObject

    /** EVUserId arrives as a number and is coerced to a string. */
    @Test
    fun requestOtp_sendsAppRequest_andReturnsUserIds() = runBlocking {
        server.enqueue(json("""
            {"Result":"Success","Message":"OTP sent","StatusCode":200,"ErrorMessages":null,
             "Data":{"MobileNumber":"9876543210","ICEUserId":"123456","EVUserId":0}}
        """))

        val challenge = api.requestOtp("9876543210").getOrThrow()

        val r = take()
        assertEquals("POST", r.method)
        assertEquals("/api/userlogin/authenticate", r.path)
        assertEquals(device.deviceUuid, r.getHeader("deviceId"))
        assertTrue(r.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = r.jsonBody()
        assertEquals(setOf("MobileNumber", "IsSuppressOTP", "otpLength"), body.keys)
        assertEquals("9876543210", body["MobileNumber"]!!.jsonPrimitive.content)
        assertFalse(body["IsSuppressOTP"]!!.jsonPrimitive.boolean)
        assertEquals(6, body["otpLength"]!!.jsonPrimitive.int)
        assertNull("login must not carry auth headers", r.getHeader("token"))

        assertEquals("123456", challenge.iceUserId)
        assertEquals("0", challenge.evUserId)
    }

    @Test
    fun requestOtp_surfacesServerMessage_onBusinessFailure() = runBlocking {
        server.enqueue(json("""
            {"Result":"Failure","Message":"Mobile number not registered","StatusCode":404,
             "ErrorMessages":["User not found"],"Data":null}
        """))

        val e = api.requestOtp("9876543210").exceptionOrNull() as TvsApiException

        assertEquals("Mobile number not registered", e.message)
        assertEquals(404L, e.statusCode)
        assertEquals(200, e.httpCode)
        assertEquals(listOf("User not found"), e.errorMessages)
    }

    @Test
    fun requestOtp_surfacesServerMessage_onHttpError() = runBlocking {
        server.enqueue(json("""{"Message":"Too many attempts","StatusCode":429}""", code = 429))

        val e = api.requestOtp("9876543210").exceptionOrNull() as TvsApiException

        assertEquals("Too many attempts", e.message)
        assertEquals(429, e.httpCode)
    }

    @Test
    fun verifyOtp_sendsAppHeadersAndBody_andPicksIceUser() = runBlocking {
        server.enqueue(json("""
            {"Result":"Success","Message":"","StatusCode":200,"ErrorMessages":[],
             "Data":{
               "iceUser":[{"UserId":123456,"Token":"sess-tok","AccessToken":"acc-1",
                           "RefreshToken":"ref-1","FullName":"Test Rider","MobileNumber":"9876543210",
                           "Addedvehiclecount":1,"IsPrivacyPolicyAccepted":true}],
               "evUser":[{"UserId":999,"AccessToken":"ev-acc","RefreshToken":"ev-ref"}]}}
        """))

        val user = api.verifyOtp("9876543210", "424242", iceUserId = "123456", evUserId = "0")
            .getOrThrow()

        val r = take()
        assertEquals("POST", r.method)
        assertEquals("/api/v4/userlogin/verifyloginotp", r.path)
        assertEquals("2", r.getHeader("version"))
        assertEquals("123456", r.getHeader("ICEUserId"))
        assertEquals("0", r.getHeader("EVUserId"))
        assertEquals(device.deviceUuid, r.getHeader("deviceId"))
        val ua = Json.parseToJsonElement(r.getHeader("TVS-User-Agent")!!).jsonObject
        assertEquals(
            listOf("appName", "appVersionCode", "appVersionName", "appUserId", "deviceManufacturer",
                "deviceModel", "deviceUUID", "os", "osVersion", "deviceResolution", "locale",
                "lastModified"),
            ua.keys.toList(),
        )
        assertEquals("TvsConnect", ua["appName"]!!.jsonPrimitive.content)
        assertEquals("8.14.2", ua["appVersionName"]!!.jsonPrimitive.content)
        assertEquals("338", ua["appVersionCode"]!!.jsonPrimitive.content)
        assertEquals("android", ua["os"]!!.jsonPrimitive.content)
        assertEquals("Google", ua["deviceManufacturer"]!!.jsonPrimitive.content)
        assertEquals(device.deviceUuid, ua["deviceUUID"]!!.jsonPrimitive.content)

        val body = r.jsonBody()
        assertEquals(
            setOf("Mobilenumber", "Otp", "deviceType", "androidToken", "iosToken", "PublicKey"),
            body.keys,
        )
        assertEquals("9876543210", body["Mobilenumber"]!!.jsonPrimitive.content)
        assertEquals("424242", body["Otp"]!!.jsonPrimitive.content)
        assertEquals("Android", body["deviceType"]!!.jsonPrimitive.content)

        assertEquals("123456", user.tokens.userId)
        assertEquals("sess-tok", user.tokens.token)
        assertEquals("acc-1", user.tokens.accessToken)
        assertEquals("ref-1", user.tokens.refreshToken)
        assertEquals("Test Rider", user.fullName)
        assertFalse("tokens must not leak via toString", user.tokens.toString().contains("acc-1"))
    }

    /** With no ids from requestOtp, the ICEUserId header falls back to the app default "0". */
    @Test
    fun verifyOtp_wrongOtp_returnsServerMessage() = runBlocking {
        server.enqueue(json("""
            {"Result":"Failure","Message":"Invalid OTP","StatusCode":400,"ErrorMessages":null,"Data":null}
        """))

        val e = api.verifyOtp("9876543210", "000000").exceptionOrNull() as TvsApiException

        assertEquals("Invalid OTP", e.message)
        assertEquals("0", take().getHeader("ICEUserId"))
    }

    @Test
    fun verifyOtp_noIceUser_fails() = runBlocking {
        server.enqueue(json("""{"StatusCode":200,"Data":{"iceUser":[],"evUser":[{"UserId":1}]}}"""))

        val e = api.verifyOtp("9876543210", "424242").exceptionOrNull()

        assertTrue(e is TvsApiException)
    }

    /**
     * Also checks lenient parsing: odometerReading as a numeric string is coerced, the second
     * vehicle's numeric VehicleTypeId is coerced to a string and its "" odometerReading is null.
     */
    @Test
    fun vehicles_sendsAuthHeaders_andParsesIceData() = runBlocking {
        store.current = signedIn
        server.enqueue(json(VEHICLE_LIST_FIXTURE))

        val list = api.vehicles("9876543210").getOrThrow()

        val r = take()
        assertEquals("GET", r.method)
        assertEquals("/api/v3/Vehicle/vehiclelistdetails?mobileNo=9876543210", r.path)
        assertEquals("123456", r.getHeader("userid"))
        assertEquals("acc-old", r.getHeader("AccessToken"))
        assertEquals("ref-old", r.getHeader("RefreshToken"))
        assertEquals("123456", r.getHeader("ICEUserId"))
        assertEquals("0", r.getHeader("EVUserId"))

        assertEquals(2, list.size)
        val rtr = list[0]
        assertEquals("778899", rtr.userVehicleId)
        assertEquals("AA:BB:CC:DD:EE:FF", rtr.macId)
        assertEquals("27", rtr.vehicleTypeId)
        assertEquals("APACHE RTR 160 4V", rtr.modelName)
        assertEquals("TESTVIN0000000001", rtr.vin)
        assertEquals("XX00XX0000", rtr.regNo)
        assertEquals("2026-01-01T00:00:00", rtr.lastServiceDate)
        assertEquals("2026-07-01T00:00:00", rtr.nextServiceDate)
        assertEquals(12345.6, rtr.odometerReading!!, 1e-9)
        assertEquals(42.0, rtr.lastFuelStatus!!, 1e-9)
        assertEquals(118L, rtr.totalRides)
        assertEquals(true, rtr.isSelected)
        assertEquals("My RTR", rtr.displayName)

        val other = list[1]
        assertEquals("27", other.vehicleTypeId)
        assertNull(other.macId)
        assertNull(other.odometerReading)
    }

    /** The zero-usage gear is dropped and gears come back sorted. */
    @Test
    fun overview_sendsApacheUsageRequest_andParsesStats() = runBlocking {
        store.current = signedIn
        server.enqueue(json(OVERVIEW_FIXTURE))
        val bike = Vehicle(userVehicleId = "778899", vehicleTypeId = "27")

        val o = api.overview(bike).getOrThrow()!!

        val r = take()
        assertEquals("GET", r.method)
        assertEquals("/api/vehicle/overview?userVehicleId=778899&VehicleTypeId=27", r.path)
        assertEquals("123456", r.getHeader("userid"))
        assertEquals("sess-tok", r.getHeader("token"))
        assertNull("ApacheDataSource declares no accessToken header", r.getHeader("accessToken"))
        val ua = Json.parseToJsonElement(r.getHeader("TVS-User-Agent")!!).jsonObject
        assertEquals("123456", ua["appUserId"]!!.jsonPrimitive.content)

        assertEquals(12345.6, o.odometerReading!!, 1e-9)
        assertEquals(42.0, o.lastFuelStatus!!, 1e-9)
        assertEquals(118L, o.totalRides)
        assertEquals(9876.5, o.totalTravelledDistance!!, 1e-9)
        assertEquals(30_000_000L, o.rideTimeMs)
        assertEquals(131.0, o.topSpeed!!, 1e-9)
        assertEquals(4.8, o.best0to60!!, 1e-9)
        assertEquals(12.6, o.batteryVoltage!!, 1e-9)
        assertEquals("27", o.vehicleTypeId)
        assertEquals(listOf("Urban", "Rain (night)"), o.modes.map { it.name })
        assertEquals(listOf(1L, 2L), o.gears.map { it.gearNumber })
    }

    @Test
    fun overview_nullData_failsWithServerMessage() = runBlocking {
        store.current = signedIn
        server.enqueue(json("""{"Result":"Success","Message":"No data","StatusCode":200,"Data":null}"""))

        val e = api.overview(Vehicle(userVehicleId = "1", vehicleTypeId = "27")).exceptionOrNull() as TvsApiException
        assertEquals("No stats returned · status 200 · No data", e.message)
        assertEquals("No data", e.serverMessage)
    }

    @Test
    fun unauthorized_refreshesTokens_andRetriesOnce() = runBlocking {
        store.current = signedIn
        server.enqueue(json("""{"Message":"Unauthorized"}""", code = 401))
        server.enqueue(json("""
            {"Result":"Success","Message":"","StatusCode":200,
             "Data":{"AccessToken":"acc-new","RefreshToken":"ref-new"}}
        """))
        server.enqueue(json(VEHICLE_LIST_FIXTURE))

        val list = api.vehicles("9876543210").getOrThrow()
        assertEquals(2, list.size)

        val first = take()
        assertEquals("acc-old", first.getHeader("AccessToken"))

        val refresh = take()
        assertEquals("POST", refresh.method)
        assertEquals("/api/RegisterUser/RefreshJWTToken", refresh.path)
        assertEquals("acc-old", refresh.getHeader("accessToken"))
        assertEquals("ref-old", refresh.getHeader("refreshToken"))
        assertEquals("sess-tok", refresh.getHeader("Token"))
        assertEquals("refreshToken", refresh.jsonBody()["requestType"]!!.jsonPrimitive.content)

        val retry = take()
        assertEquals("/api/v3/Vehicle/vehiclelistdetails?mobileNo=9876543210", retry.path)
        assertEquals("acc-new", retry.getHeader("AccessToken"))
        assertEquals("ref-new", retry.getHeader("RefreshToken"))
        assertEquals(1, retry.headers.values("AccessToken").size)

        assertEquals(1, store.refreshedCount)
        assertEquals("acc-new", store.current!!.accessToken)
        assertEquals("ref-new", store.current!!.refreshToken)
        assertFalse(store.expired)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun unauthorized_afterRetry_doesNotLoop() = runBlocking {
        store.current = signedIn
        server.enqueue(json("""{"Message":"Unauthorized"}""", code = 401))
        server.enqueue(json("""{"StatusCode":200,"Data":{"AccessToken":"a2","RefreshToken":"r2"}}"""))
        server.enqueue(json("""{"Message":"Still unauthorized"}""", code = 401))

        val e = api.vehicles("9876543210").exceptionOrNull() as TvsApiException

        assertEquals(401, e.httpCode)
        assertEquals("Still unauthorized", e.message)
        assertEquals(3, server.requestCount)
        assertFalse(store.expired)
    }

    @Test
    fun refreshFailure_signsOut() = runBlocking {
        store.current = signedIn
        server.enqueue(json("""{"Message":"Unauthorized"}""", code = 401))
        server.enqueue(json("""{"Message":"Refresh token expired","StatusCode":401}""", code = 401))

        val e = api.vehicles("9876543210").exceptionOrNull()

        assertTrue("expected SessionExpiredException, got $e", e is SessionExpiredException)
        assertTrue(store.expired)
        assertNull(store.current)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun refreshWithoutTokensInBody_signsOut() = runBlocking {
        store.current = signedIn
        server.enqueue(json("{}", code = 401))
        server.enqueue(json("""{"Result":"Failure","StatusCode":200,"Data":null}"""))

        val e = api.vehicles("9876543210").exceptionOrNull()

        assertTrue(e is SessionExpiredException)
        assertTrue(store.expired)
    }

    @Test
    fun dataCalls_withoutSession_failFast() = runBlocking {
        val e = api.vehicles("9876543210").exceptionOrNull()
        assertTrue(e is NotSignedInException)
        assertEquals(0, server.requestCount)
    }

    companion object {
        /** Built from the VehicleData @SerializedName fields listed in cloud-api.md section 3a. */
        val VEHICLE_LIST_FIXTURE = """
            {"Result":"Success","Message":"","StatusCode":200,"ErrorMessages":null,
             "Data":{
               "iceData":[
                 {"UserVehicleId":778899,"UserId":123456,"FRAME_NO":"TESTVIN0000000001",
                  "ENGINE_NO":"TESTENGINE01","REG_NO":"XX00XX0000","ModelId":"507",
                  "dmpModelId":"U449","VehicleTypeId":"27","VehicleModelName":"APACHE RTR 160 4V",
                  "VehicleMakeName":"TVS","VehicleType":"Motorcycle","SERIES":"Apache",
                  "BRAND_DESC":"APACHE","NickName":"My RTR","VehicleName":"RTR",
                  "macId":"AA:BB:CC:DD:EE:FF","IOT":"Y","IsSelected":true,
                  "SALE_DATE":"2023-01-01T00:00:00","LAST_SERVICE_DATE":"2026-01-01T00:00:00",
                  "NEXT_SERVICE_DATE":"2026-07-01T00:00:00","warranty":"2028-01-01",
                  "odometerReading":"12345.6","lastFuelStatus":42,"distanceToEmpty":"180",
                  "averageMileage":"45.2","topSpeed":131.0,"totalDistanceTravelled":9876.5,
                  "totalRides":118,"IsRideTaken":true,"ImageUrl":"https://example.invalid/rtr.png",
                  "AllImageUrl":["a","b"],"SomeFutureField":{"x":1}},
                 {"UserVehicleId":"778900","VehicleTypeId":27,"VehicleModelName":"APACHE RTR 160 4V",
                  "macId":null,"odometerReading":""}
               ],
               "evData":[],"nonTvsevData":null}}
        """.trimIndent()

        /** Built from ApacheVehicleUsageResponse / ApacheVehicleUsageModel field names. */
        val OVERVIEW_FIXTURE = """
            {"Result":"Success","Message":"","StatusCode":200,
             "Data":{
               "userId":"123456","userVehicleId":"778899","vehicleTypeId":27,"type":1,
               "lastUpdatedDate":"2026-01-01T12:00:00","odometerReading":12345.6,"lastFuelStatus":42,
               "cruisingRange":180.0,"batteryVoltage":12.6,"totalRides":118,"totalTours":3,
               "totalTravelledDistance":9876.5,"rideTime":30000000,"totalTime":36000000,
               "topSpeed":131.0,"averageSpeed":38.2,"vehicleTopSpeed":131,"vehicleAverageSpeed":38.2,
               "vehicleBest0To60":4.8,"vehicleBest0To100":0,"maxAcceleration":0.6,
               "maxDeceleration":0.9,"altitude":0,"temperature":31,"frontTyrePressure":0,
               "rearTyrePressure":0,"frontTyreMacId":null,"speedoSWVersion":1.2,"rideCumulativeId":9,
               "Modes":[
                 {"modeTypeId":0,"totalDistanceCovered":8000.0,"totalDuration":25000000,"mileage":45.1},
                 {"modeTypeId":10,"totalDistanceCovered":"120.5","totalDuration":600000},
                 {"modeTypeId":2,"totalDistanceCovered":0,"totalDuration":0}],
               "Gears":[
                 {"gearNumber":2,"totalDistanceCovered":900.0,"totalDuration":4000000,"topSpeed":45},
                 {"gearNumber":1,"totalDistanceCovered":300.0,"totalDuration":2000000,"topSpeed":25},
                 {"gearNumber":6,"totalDistanceCovered":0,"totalDuration":0}]
             }}
        """.trimIndent()
    }
}
