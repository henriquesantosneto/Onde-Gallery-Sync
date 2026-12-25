package com.onegallery.sync.data.dropbox

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

data class DropboxAuthState(
    val signedIn: Boolean = false,
    val accountLabel: String? = null,
    val lastError: String? = null,
    val busy: Boolean = false,
)

class DropboxAuthManager(
    context: Context,
    private val store: DropboxAuthStore,
) {
    private val appContext = context.applicationContext
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
    private val _state = MutableStateFlow(
        DropboxAuthState(
            signedIn = store.isSignedIn(),
            accountLabel = store.accountLabel,
        ),
    )
    val state: StateFlow<DropboxAuthState> = _state.asStateFlow()

    fun startSignIn(): Result<Unit> {
        if (!DropboxAppConfig.isConfigured()) {
            val message = "Falta a chave do app Dropbox neste APK. Veja docs/DROPBOX_INTEGRATION.md."
            _state.value = _state.value.copy(lastError = message)
            return Result.failure(IllegalStateException(message))
        }
        val verifier = randomVerifier()
        store.pendingVerifier = verifier
        val challenge = codeChallenge(verifier)
        val url = Uri.parse("https://www.dropbox.com/oauth2/authorize").buildUpon()
            .appendQueryParameter("client_id", DropboxAppConfig.appKey())
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("token_access_type", "offline")
            .appendQueryParameter("redirect_uri", DropboxAppConfig.REDIRECT_URI)
            .appendQueryParameter("scope", DropboxAppConfig.SCOPES)
            .build()
        val intent = Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { appContext.startActivity(intent) }.onFailure { failure ->
            _state.value = _state.value.copy(
                lastError = failure.message ?: "Não foi possível abrir a entrada do Dropbox.",
            )
        }
    }

    suspend fun handleRedirect(uri: Uri?): Boolean {
        if (uri == null || uri.scheme != "onegallery" || uri.host != "dropbox-auth") return false
        val error = uri.getQueryParameter("error_description") ?: uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            _state.value = _state.value.copy(busy = false, lastError = error)
            return true
        }
        val code = uri.getQueryParameter("code")
        val verifier = store.pendingVerifier
        if (code.isNullOrBlank() || verifier.isNullOrBlank()) {
            _state.value = _state.value.copy(lastError = "O Dropbox não devolveu o código de entrada.")
            return true
        }
        _state.value = _state.value.copy(busy = true, lastError = null)
        val result = withContext(Dispatchers.IO) {
            runCatching { exchangeCode(code, verifier) }
        }
        store.pendingVerifier = null
        result.onSuccess {
            _state.value = DropboxAuthState(
                signedIn = true,
                accountLabel = store.accountLabel,
            )
        }.onFailure { failure ->
            _state.value = _state.value.copy(
                busy = false,
                signedIn = store.isSignedIn(),
                lastError = failure.message ?: "Não foi possível entrar no Dropbox.",
            )
        }
        return true
    }

    suspend fun ensureAccessToken(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val current = store.accessToken
            val fresh = !current.isNullOrBlank() && store.expiresAtMs > System.currentTimeMillis() + 60_000L
            if (fresh) return@runCatching current!!
            val refresh = store.refreshToken
                ?: current?.takeIf { it.isNotBlank() }
                ?: error("Entre no Dropbox para sincronizar.")
            if (store.refreshToken.isNullOrBlank()) return@runCatching refresh
            refreshAccessToken(refresh)
        }
    }

    fun signOut() {
        store.clear()
        _state.value = DropboxAuthState()
    }

    fun rememberAccountLabel(label: String?) {
        store.accountLabel = label
        _state.value = _state.value.copy(accountLabel = label, signedIn = store.isSignedIn())
    }

    private fun exchangeCode(code: String, verifier: String) {
        val body = FormBody.Builder()
            .add("code", code)
            .add("grant_type", "authorization_code")
            .add("client_id", DropboxAppConfig.appKey())
            .add("code_verifier", verifier)
            .add("redirect_uri", DropboxAppConfig.REDIRECT_URI)
            .build()
        saveTokenResponse(postToken(body))
    }

    private fun refreshAccessToken(refreshToken: String): String {
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", DropboxAppConfig.appKey())
            .build()
        saveTokenResponse(postToken(body))
        return store.accessToken ?: error("Dropbox não renovou a sessão.")
    }

    private fun postToken(body: FormBody): JSONObject {
        val request = Request.Builder()
            .url("https://api.dropboxapi.com/oauth2/token")
            .post(body)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                com.onegallery.sync.debug.DebugCrashLog.record(
                    "Dropbox",
                    "HTTP ${response.code}",
                    text,
                )
                error(text.ifBlank { "Dropbox recusou a entrada (${response.code})." })
            }
            return JSONObject(text)
        }
    }

    private fun saveTokenResponse(json: JSONObject) {
        val access = json.optString("access_token")
        if (access.isBlank()) error("Dropbox não devolveu o token de acesso.")
        store.accessToken = access
        json.optString("refresh_token").takeIf { it.isNotBlank() }?.let { store.refreshToken = it }
        val expiresIn = json.optLong("expires_in", 14_400L)
        store.expiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
    }

    private fun randomVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun codeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
