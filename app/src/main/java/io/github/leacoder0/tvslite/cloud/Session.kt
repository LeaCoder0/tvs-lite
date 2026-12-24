package io.github.leacoder0.tvslite.cloud

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import java.util.Locale
import java.util.UUID

private val Context.sessionStore: DataStore<Preferences> by preferencesDataStore("tvs_session")

/** Public view of the signed-in account. Tokens are deliberately not exposed here. */
data class SessionState(
    val userId: String,
    val mobile: String,
    val fullName: String?,
)

data class OverviewState(
    val data: VehicleOverview? = null,
    /** userVehicleId the data belongs to. */
    val vehicleId: String? = null,
    /** Epoch millis of the last successful fetch. */
    val updatedAt: Long? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

/**
 * The single owner of the cloud session: tokens, profile, vehicle list and cached overview,
 * persisted in DataStore (app-private storage). Never logs tokens.
 */
object CloudRepository {
    private object K {
        val deviceId = stringPreferencesKey("device_id")
        val userId = stringPreferencesKey("user_id")
        val token = stringPreferencesKey("token")
        val accessToken = stringPreferencesKey("access_token")
        val refreshToken = stringPreferencesKey("refresh_token")
        val iceUserId = stringPreferencesKey("ice_user_id")
        val evUserId = stringPreferencesKey("ev_user_id")
        val mobile = stringPreferencesKey("mobile")
        val fullName = stringPreferencesKey("full_name")
        val selectedVehicleId = stringPreferencesKey("selected_vehicle_id")
        val vehiclesJson = stringPreferencesKey("vehicles_json")
        val overviewJson = stringPreferencesKey("overview_usage_json")
        /** Pre-vehicle/overview cache (GetVehicleCumulativeData shape); only ever removed. */
        val legacyOverviewJson = stringPreferencesKey("overview_json")
        val overviewVehicleId = stringPreferencesKey("overview_vehicle_id")
        val overviewAt = longPreferencesKey("overview_at")
        val sessionKeys = listOf(
            userId, token, accessToken, refreshToken, iceUserId, evUserId, mobile, fullName,
            selectedVehicleId, vehiclesJson, overviewJson, legacyOverviewJson, overviewVehicleId,
            overviewAt,
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loaded = CompletableDeferred<Unit>()
    private val refreshMutex = Mutex()
    private lateinit var store: DataStore<Preferences>
    private lateinit var api: TvsApi

    /** In-memory copy read synchronously by the OkHttp authenticator. */
    @Volatile private var tokens: AuthTokens? = null
    @Volatile private var pendingChallenge: OtpChallenge? = null

    private val _session = MutableStateFlow<SessionState?>(null)
    val session: StateFlow<SessionState?> = _session.asStateFlow()

    private val _vehicles = MutableStateFlow<List<Vehicle>>(emptyList())
    val vehicles: StateFlow<List<Vehicle>> = _vehicles.asStateFlow()

    private val selectedVehicleId = MutableStateFlow<String?>(null)

    /** Selected vehicle, else the server-flagged one, else the first. */
    val primaryVehicle: StateFlow<Vehicle?> =
        combine(_vehicles, selectedVehicleId, ::pickPrimary)
            .stateIn(scope, SharingStarted.Eagerly, null)

    private fun pickPrimary(list: List<Vehicle>, selected: String?): Vehicle? =
        list.firstOrNull { selected != null && it.userVehicleId == selected }
            ?: list.firstOrNull { it.isSelected == true }
            ?: list.firstOrNull()

    private val _overview = MutableStateFlow(OverviewState())
    val overview: StateFlow<OverviewState> = _overview.asStateFlow()

    private val tokenStore = object : TokenStore {
        override fun tokens(): AuthTokens? = tokens

        override fun onTokensRefreshed(accessToken: String, refreshToken: String) {
            val t = tokens ?: return
            tokens = t.copy(accessToken = accessToken, refreshToken = refreshToken)
            scope.launch {
                store.edit {
                    it[K.accessToken] = accessToken
                    it[K.refreshToken] = refreshToken
                }
            }
        }

        override fun onSessionExpired() {
            tokens = null
            scope.launch { signOut() }
        }
    }

    /** Idempotent; call from Application/Activity onCreate. */
    @Synchronized
    fun init(context: Context, baseUrl: String = TvsApi.DEFAULT_BASE_URL) {
        if (::store.isInitialized) return
        val app = context.applicationContext
        store = app.sessionStore
        scope.launch {
            try {
                var prefs = store.data.first()
                val deviceId = prefs[K.deviceId] ?: UUID.randomUUID().toString().also { id ->
                    prefs = store.edit { it[K.deviceId] = id }
                }
                api = TvsApi(baseUrl = baseUrl, device = deviceInfo(app, deviceId), tokenStore = tokenStore)
                restore(prefs)
            } finally {
                loaded.complete(Unit)
            }
        }
    }

    /** The locale is trimmed to the leading "ll_CC" part of Locale.toString(), as the app does. */
    private fun deviceInfo(context: Context, deviceId: String): DeviceInfo {
        val dm = context.resources.displayMetrics
        val locale = context.resources.configuration.locales.get(0) ?: Locale.getDefault()
        return DeviceInfo(
            deviceUuid = deviceId,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            osVersion = Build.VERSION.SDK_INT.toString(),
            resolution = "${dm.widthPixels}x${dm.heightPixels}",
            locale = Regex("^[a-zA-Z]{2,3}_[a-zA-Z]{2}").find(locale.toString())?.value
                ?: locale.toString(),
        )
    }

    private fun restore(p: Preferences) {
        val userId = p[K.userId]
        val access = p[K.accessToken]
        val refresh = p[K.refreshToken]
        if (userId == null || access == null || refresh == null) return
        tokens = AuthTokens(
            userId = userId,
            token = p[K.token].orEmpty(),
            accessToken = access,
            refreshToken = refresh,
            iceUserId = p[K.iceUserId] ?: userId,
            evUserId = p[K.evUserId] ?: "0",
        )
        _session.value = SessionState(userId, p[K.mobile].orEmpty(), p[K.fullName])
        selectedVehicleId.value = p[K.selectedVehicleId]
        p[K.vehiclesJson]?.let { json ->
            runCatching { TvsJson.decodeFromString(ListSerializer(Vehicle.serializer()), json) }
                .onSuccess { _vehicles.value = it }
        }
        p[K.overviewJson]?.let { json ->
            runCatching { TvsJson.decodeFromString(VehicleOverview.serializer(), json) }
                .onSuccess {
                    _overview.value = OverviewState(
                        data = it, vehicleId = p[K.overviewVehicleId], updatedAt = p[K.overviewAt],
                    )
                }
        }
    }

    /** Suspends until the persisted session has been restored; [session] is authoritative after it. */
    suspend fun awaitRestored() = loaded.await()

    private suspend fun ready(): TvsApi {
        loaded.await()
        check(::api.isInitialized) { "CloudRepository.init(context) was not called" }
        return api
    }


    /** Step 1: ask TVS to SMS an OTP to [mobile] (10 digits). */
    suspend fun requestOtp(mobile: String): Result<Unit> =
        ready().requestOtp(mobile).map { pendingChallenge = it }

    /** Step 2: verify the OTP, persist the session, then load vehicles and stats. */
    suspend fun verifyOtp(mobile: String, otp: String): Result<Unit> {
        val challenge = pendingChallenge?.takeIf { it.mobile == mobile }
        return ready().verifyOtp(mobile, otp, challenge?.iceUserId, challenge?.evUserId)
            .map { user ->
                pendingChallenge = null
                tokens = user.tokens
                store.edit {
                    K.sessionKeys.forEach { k -> it.remove(k) }
                    it[K.userId] = user.tokens.userId
                    it[K.token] = user.tokens.token
                    it[K.accessToken] = user.tokens.accessToken
                    it[K.refreshToken] = user.tokens.refreshToken
                    it[K.iceUserId] = user.tokens.iceUserId
                    it[K.evUserId] = user.tokens.evUserId
                    it[K.mobile] = user.mobile
                    user.fullName?.let { n -> it[K.fullName] = n }
                }
                _vehicles.value = emptyList()
                selectedVehicleId.value = null
                _overview.value = OverviewState()
                _session.value = SessionState(user.tokens.userId, user.mobile, user.fullName)
                scope.launch { refresh() }
                Unit
            }
    }


    fun selectVehicle(userVehicleId: String) {
        selectedVehicleId.value = userVehicleId
        scope.launch {
            store.edit { it[K.selectedVehicleId] = userVehicleId }
            refreshOverview()
        }
    }

    /** Reload the vehicle list, then the overview of the primary vehicle. */
    suspend fun refresh(): Result<Unit> = refreshMutex.withLock {
        val api = ready()
        val s = _session.value ?: return Result.failure(NotSignedInException())
        _overview.update { it.copy(loading = true, error = null) }
        val list = api.vehicles(s.mobile).getOrElse { e ->
            _overview.update { it.copy(loading = false, error = e.message) }
            return Result.failure(e)
        }
        if (_session.value == null) return Result.failure(SessionExpiredException())
        _vehicles.value = list
        store.edit {
            it[K.vehiclesJson] = TvsJson.encodeToString(ListSerializer(Vehicle.serializer()), list)
        }
        loadOverview(api)
    }

    private suspend fun refreshOverview(): Result<Unit> = refreshMutex.withLock {
        _overview.update { it.copy(loading = true, error = null) }
        loadOverview(ready())
    }

    /** On failure, stale overview data is kept only if it belongs to the same vehicle. */
    private suspend fun loadOverview(api: TvsApi): Result<Unit> {
        val vehicle = pickPrimary(_vehicles.value, selectedVehicleId.value) ?: run {
            _overview.value = OverviewState()
            return Result.success(Unit)
        }
        val id = vehicle.userVehicleId
        return api.overview(vehicle).fold(
            onSuccess = { data ->
                if (_session.value == null) return Result.failure(SessionExpiredException())
                val now = System.currentTimeMillis()
                _overview.value = OverviewState(data = data, vehicleId = id, updatedAt = now)
                store.edit {
                    if (data != null) {
                        it[K.overviewJson] = TvsJson.encodeToString(VehicleOverview.serializer(), data)
                    } else {
                        it.remove(K.overviewJson)
                    }
                    if (id != null) it[K.overviewVehicleId] = id else it.remove(K.overviewVehicleId)
                    it[K.overviewAt] = now
                }
                Result.success(Unit)
            },
            onFailure = { e ->
                _overview.update {
                    if (it.vehicleId == id) it.copy(loading = false, error = e.message)
                    else OverviewState(vehicleId = id, error = e.message)
                }
                Result.failure(e)
            },
        )
    }

    /** Forget the account and all cached data (keeps the per-install device id). */
    suspend fun signOut() {
        loaded.await()
        tokens = null
        pendingChallenge = null
        _session.value = null
        _vehicles.value = emptyList()
        selectedVehicleId.value = null
        _overview.value = OverviewState()
        store.edit { prefs -> K.sessionKeys.forEach { prefs.remove(it) } }
    }
}
