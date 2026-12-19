package com.nuvio.tv.core.bnkhub.account

import com.nuvio.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

class BnkhubAuthException(val code: String, override val message: String) : Exception(message)

sealed interface BnkhubSignUpResult {
    data class SignedIn(val session: BnkhubSession) : BnkhubSignUpResult
    data object EmailConfirmationRequired : BnkhubSignUpResult
}

/**
 * Direct Supabase Auth REST client for BNKHUB accounts.
 * Uses the repository's existing SUPABASE_URL and SUPABASE_ANON_KEY BuildConfig fields.
 */
@Singleton
class BnkhubAccountManager @Inject constructor(
    private val store: BnkhubAccountStore,
    private val httpClient: OkHttpClient
) {
    private val _session = MutableStateFlow(store.load())
    val session: StateFlow<BnkhubSession?> = _session.asStateFlow()

    private val refreshMutex = Mutex()
    private val jsonMediaType = "application/json".toMediaType()

    val supabaseUrl: String get() = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
    val anonKey: String get() = BuildConfig.SUPABASE_ANON_KEY.trim()
    val isConfigured: Boolean get() = supabaseUrl.isNotBlank() && anonKey.isNotBlank()
    val isSignedIn: Boolean get() = _session.value != null

    suspend fun signIn(email: String, password: String): Result<BnkhubSession> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureConfigured()
                val cleanEmail = email.trim()
                if (cleanEmail.isBlank() || password.isBlank()) {
                    throw BnkhubAuthException("invalid_input", "Please enter both email and password.")
                }
                val body = JSONObject()
                    .put("email", cleanEmail)
                    .put("password", password)
                    .toString()
                    .toRequestBody(jsonMediaType)
                val req = Request.Builder()
                    .url("$supabaseUrl/auth/v1/token?grant_type=password")
                    .header("apikey", anonKey)
                    .header("Content-Type", "application/json")
                    .post(body)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw parseError(raw, "Invalid email or password.")
                    }
                    val parsed = parseSession(JSONObject(raw), fallbackEmail = cleanEmail)
                    val enriched = fetchProfileInternal(parsed)
                    store.save(enriched)
                    _session.value = enriched
                    enriched
                }
            }
        }

    suspend fun signUp(email: String, password: String, username: String): Result<BnkhubSignUpResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureConfigured()
                val cleanEmail = email.trim()
                val cleanUsername = username.trim()
                if (cleanEmail.isBlank() || !cleanEmail.contains("@")) {
                    throw BnkhubAuthException("invalid_email", "Please enter a valid email address.")
                }
                if (password.length < 6) {
                    throw BnkhubAuthException("weak_password", "Password must be at least 6 characters.")
                }
                val payload = JSONObject()
                    .put("email", cleanEmail)
                    .put("password", password)
                if (cleanUsername.isNotBlank()) {
                    payload.put("data", JSONObject().put("username", cleanUsername))
                }
                val req = Request.Builder()
                    .url("$supabaseUrl/auth/v1/signup")
                    .header("apikey", anonKey)
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body.string()
                    if (!resp.isSuccessful) {
                        throw parseError(raw, "Could not create account.")
                    }
                    val obj = JSONObject(raw)
                    val accessToken = obj.optString("access_token")
                    if (accessToken.isBlank()) {
                        BnkhubSignUpResult.EmailConfirmationRequired
                    } else {
                        val parsed = parseSession(obj, fallbackEmail = cleanEmail, fallbackUsername = cleanUsername.ifBlank { null })
                        val enriched = fetchProfileInternal(parsed)
                        store.save(enriched)
                        _session.value = enriched
                        BnkhubSignUpResult.SignedIn(enriched)
                    }
                }
            }
        }

    suspend fun validAccessToken(forceRefresh: Boolean = false): String? {
        if (!isConfigured) return null
        val current = _session.value ?: return null
        val now = System.currentTimeMillis()
        if (!forceRefresh && current.accessToken.isNotBlank() && current.expiresAtMs - now > EXPIRY_LEEWAY_MS) {
            return current.accessToken
        }
        return refreshMutex.withLock {
            val latest = _session.value ?: return@withLock null
            if (!forceRefresh && latest.accessToken.isNotBlank() && latest.expiresAtMs - System.currentTimeMillis() > EXPIRY_LEEWAY_MS) {
                return@withLock latest.accessToken
            }
            refreshInternal(latest)?.accessToken
        }
    }

    suspend fun refreshProfile() {
        val current = _session.value ?: return
        withContext(Dispatchers.IO) {
            val token = validAccessToken() ?: return@withContext
            val updated = fetchProfileInternal(current.copy(accessToken = token))
            if (updated != _session.value) {
                store.save(updated)
                _session.value = updated
            }
        }
    }

    suspend fun signOut() {
        val current = _session.value
        _session.value = null
        store.clear()
        if (current != null && isConfigured && current.accessToken.isNotBlank()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder()
                        .url("$supabaseUrl/auth/v1/logout")
                        .header("apikey", anonKey)
                        .header("Authorization", "Bearer ${current.accessToken}")
                        .post("{}".toRequestBody(jsonMediaType))
                        .build()
                    httpClient.newCall(req).execute().close()
                }
            }
        }
    }

    private suspend fun refreshInternal(current: BnkhubSession): BnkhubSession? =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = JSONObject()
                    .put("refresh_token", current.refreshToken)
                    .toString()
                    .toRequestBody(jsonMediaType)
                val req = Request.Builder()
                    .url("$supabaseUrl/auth/v1/token?grant_type=refresh_token")
                    .header("apikey", anonKey)
                    .header("Content-Type", "application/json")
                    .post(body)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    val raw = resp.body.string()
                    if (!resp.isSuccessful) {
                        if (resp.code == 400 || resp.code == 401) {
                            _session.value = null
                            store.clear()
                        }
                        return@withContext null
                    }
                    val updated = parseSession(
                        JSONObject(raw),
                        fallbackEmail = current.email,
                        fallbackUsername = current.username,
                        fallbackAvatar = current.avatarUrl
                    )
                    store.save(updated)
                    _session.value = updated
                    updated
                }
            }.getOrNull()
        }

    private fun fetchProfileInternal(session: BnkhubSession): BnkhubSession {
        return runCatching {
            val req = Request.Builder()
                .url("$supabaseUrl/rest/v1/profiles?user_id=eq.${session.userId}&select=username,avatar_url&limit=1")
                .header("apikey", anonKey)
                .header("Authorization", "Bearer ${session.accessToken}")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching session
                val arr = JSONArray(resp.body.string())
                if (arr.length() == 0) return@runCatching session
                val row = arr.getJSONObject(0)
                val username = row.optString("username").takeIf { it.isNotBlank() && it != "null" }
                val avatar = row.optString("avatar_url").takeIf { it.isNotBlank() && it != "null" }
                session.copy(
                    username = username ?: session.username,
                    avatarUrl = avatar ?: session.avatarUrl
                )
            }
        }.getOrDefault(session)
    }

    private fun parseSession(
        obj: JSONObject,
        fallbackEmail: String,
        fallbackUsername: String? = null,
        fallbackAvatar: String? = null
    ): BnkhubSession {
        val accessToken = obj.optString("access_token")
        val refreshToken = obj.optString("refresh_token")
        val expiresInSec = obj.optLong("expires_in", 3600L)
        val user = obj.optJSONObject("user")
        val userId = user?.optString("id").orEmpty()
        if (accessToken.isBlank() || refreshToken.isBlank() || userId.isBlank()) {
            throw BnkhubAuthException("bad_response", "Invalid authentication response.")
        }
        val email = user?.optString("email")?.takeIf { it.isNotBlank() } ?: fallbackEmail
        val meta = user?.optJSONObject("user_metadata")
        val metaName = meta?.optString("username")?.takeIf { it.isNotBlank() && it != "null" }
            ?: meta?.optString("full_name")?.takeIf { it.isNotBlank() && it != "null" }
        val metaAvatar = meta?.optString("avatar_url")?.takeIf { it.isNotBlank() && it != "null" }
        return BnkhubSession(
            email = email,
            userId = userId,
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAtMs = System.currentTimeMillis() + expiresInSec * 1000L,
            username = fallbackUsername ?: metaName ?: email.substringBefore("@"),
            avatarUrl = fallbackAvatar ?: metaAvatar
        )
    }

    private fun parseError(raw: String, fallback: String): BnkhubAuthException {
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        val code = obj?.optString("error_code")?.takeIf { it.isNotBlank() }
            ?: obj?.optString("error")?.takeIf { it.isNotBlank() }
            ?: "auth_error"
        val msg = obj?.optString("msg")?.takeIf { it.isNotBlank() }
            ?: obj?.optString("error_description")?.takeIf { it.isNotBlank() }
            ?: obj?.optString("message")?.takeIf { it.isNotBlank() }
            ?: fallback
        return BnkhubAuthException(code, msg)
    }

    private fun ensureConfigured() {
        if (!isConfigured) {
            throw BnkhubAuthException("not_configured", "Supabase is not configured in this build.")
        }
    }

    private companion object {
        const val EXPIRY_LEEWAY_MS = 60_000L
    }
}
