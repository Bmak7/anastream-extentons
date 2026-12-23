package com.anastream.providers.yacinetv

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Yacine TV API client using HttpURLConnection directly so response headers (`T` XOR key and
 * Firebase `ETag`) are preserved without host OkHttp Cloudflare/WebView-cookie interceptors.
 *
 * Ports AnaShot catalog-7 (yacine v6): dual Firebase Remote Config discovery (catalog + playback
 * apps), rev-9 YacineRouting with alternate-scheme fallback, force-resync on domain rotation, and
 * Base64 + repeating-XOR (`BASE_KEY + t`) payload decryption.
 */
internal class YacineApi(
    routingConfigUrl: String = YacineRouting.CONFIG_URL,
    private val installationsUrl: String = INSTALLATIONS_URL,
    private val remoteConfigUrl: String = REMOTE_CONFIG_URL,
    private val defaultBase: String = DEFAULT_BASE,
    private val fallbackBase: String = FALLBACK_BASE,
    private val playbackDefaultBase: String = PLAYBACK_DEFAULT_BASE,
    private val playbackFallbackBase: String = PLAYBACK_FALLBACK_BASE,
    private val legacyFallbackBase: String = LEGACY_FALLBACK_BASE
) {
    @Volatile
    var activeBaseUrl: String = defaultBase
        private set

    @Volatile
    var activePlaybackBaseUrl: String = playbackDefaultBase
        private set

    private val routing = YacineRouting(routingConfigUrl)
    private val catalogConfig = RemoteConfigState(CATALOG_APP.copy(defaultBase = defaultBase))
    private val playbackConfig = RemoteConfigState(PLAYBACK_APP.copy(defaultBase = playbackDefaultBase))
    private val requests = Semaphore(6)

    private data class Installation(val fid: String, val token: String, val expiresAt: Long)

    private data class RemoteConfigApp(
        val appId: String,
        val packageName: String,
        val certificate: String,
        val appVersion: String,
        val appBuild: String,
        val defaultBase: String,
        val defaultScheme: String
    )

    private class RemoteConfigState(val app: RemoteConfigApp) {
        val lock = Mutex()
        @Volatile var configuredBase: String = app.defaultBase
        var syncedAt = 0L
        var lastSyncSucceeded = false
        var etag: String? = null
        var installation: Installation? = null
    }

    private data class RawResponse(val code: Int, val body: String, val headers: Map<String, String>)

    suspend fun get(path: String): JSONObject? = withContext(Dispatchers.IO) {
        val isPlayback = PLAYBACK_PATH.matches(path.trim('/'))
        val firstBases = buildCandidates(isPlayback, forceRefresh = false)
        fetchFirst(path, firstBases, isPlayback)?.let { return@withContext it }

        // YacineTV rotates playback/catalog domains every few minutes; if every cached host
        // fails (NXDOMAIN/403/timeout), immediately force-refresh routing & Remote Config once.
        routing.invalidate()
        val freshBases = buildCandidates(isPlayback, forceRefresh = true)
            .filterNot { it in firstBases }
        if (freshBases.isEmpty()) return@withContext null
        fetchFirst(path, freshBases, isPlayback)
    }

    private suspend fun buildCandidates(isPlayback: Boolean, forceRefresh: Boolean): List<String> = if (isPlayback) {
        val discovered = syncConfig(playbackConfig, force = forceRefresh)
        routing.bases(
            listOf(
                discovered,
                activePlaybackBaseUrl,
                playbackDefaultBase,
                playbackFallbackBase,
                catalogConfig.configuredBase,
                activeBaseUrl,
                defaultBase,
                fallbackBase,
                legacyFallbackBase
            ),
            playback = true
        )
    } else {
        val discovered = syncConfig(catalogConfig, force = forceRefresh)
        routing.bases(
            listOf(discovered, activeBaseUrl, defaultBase, fallbackBase, legacyFallbackBase),
            playback = false
        )
    }

    private suspend fun fetchFirst(path: String, bases: List<String>, isPlayback: Boolean): JSONObject? =
        requests.withPermit {
            for (base in bases) {
                kotlin.coroutines.coroutineContext.ensureActive()
                val url = base.trimEnd('/') + "/" + path.trimStart('/')
                try {
                    val response = httpRequest(
                        url = url,
                        method = "GET",
                        headers = mapOf(
                            "User-Agent" to API_USER_AGENT,
                            "Accept" to "application/json"
                        ),
                        body = null,
                        connectTimeoutMs = 5_000,
                        readTimeoutMs = 10_000
                    ) ?: continue
                    if (response.code !in 200..299) continue
                    val json = decodeResponse(response.body, response.headers["t"].orEmpty()) ?: continue
                    if (json.optJSONArray("data") == null && json.optJSONArray("links") == null) continue
                    if (isPlayback) activePlaybackBaseUrl = base else activeBaseUrl = base
                    return@withPermit json
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    // Try next scheme/mirror candidate
                }
            }
            null
        }

    internal fun decodeResponse(body: String, timestamp: String): JSONObject? {
        fun parse(value: String): JSONObject? = runCatching { JSONObject(value) }.getOrNull()
        val text = body.trim()
        if (text.startsWith("{")) return parse(text)
        val bytes = runCatching { Base64Compat.decode(text) }.getOrNull() ?: return null
        val key = (BASE_KEY + timestamp).toByteArray(Charsets.UTF_8)
        if (key.isEmpty()) return null
        val decoded = ByteArray(bytes.size) { index ->
            (bytes[index].toInt() xor key[index % key.size].toInt()).toByte()
        }
        return parse(String(decoded, Charsets.UTF_8))
    }

    private suspend fun syncConfig(state: RemoteConfigState, force: Boolean = false): String = state.lock.withLock {
        val successTtl = if (state === playbackConfig) PLAYBACK_CONFIG_TTL_MS else CATALOG_CONFIG_TTL_MS
        val ttl = if (state.lastSyncSucceeded) successTtl else FAILURE_TTL_MS
        if (!force && state.syncedAt > 0L && System.currentTimeMillis() - state.syncedAt < ttl) {
            return@withLock state.configuredBase
        }
        if (force) state.etag = null
        state.syncedAt = System.currentTimeMillis()
        state.lastSyncSucceeded = false
        val app = state.app
        repeat(2) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val session = state.installation?.takeIf { it.expiresAt > System.currentTimeMillis() }
                ?: registerInstallation(app)?.also { state.installation = it }
                ?: return@withLock state.configuredBase
            val payload = JSONObject().apply {
                put("appVersion", app.appVersion)
                put(
                    "firstOpenTime",
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .format(Date())
                )
                put("timeZone", "Asia/Baghdad")
                put("appInstanceIdToken", session.token)
                put("languageCode", "ar-IQ")
                put("appBuild", app.appBuild)
                put("appInstanceId", session.fid)
                put("countryCode", "IQ")
                put("analyticsUserProperties", JSONObject())
                put("appId", app.appId)
                put("platformVersion", "36")
                put("sdkVersion", "22.0.0")
                put("packageName", app.packageName)
            }
            val headers = linkedMapOf(
                "Content-Type" to "application/json",
                "X-Android-Package" to app.packageName,
                "X-Android-Cert" to app.certificate,
                "X-Goog-Api-Key" to API_KEY,
                "User-Agent" to FIREBASE_USER_AGENT,
                "X-Goog-Firebase-Installations-Auth" to session.token,
                "X-Firebase-RC-Fetch-Type" to "BASE/1"
            )
            state.etag?.let { headers["If-None-Match"] = it }
            val response = try {
                httpRequest(
                    url = remoteConfigUrl,
                    method = "POST",
                    headers = headers,
                    body = payload.toString(),
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 10_000
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                return@withLock state.configuredBase
            } ?: return@withLock state.configuredBase

            if (response.code == 401 || response.code == 403) {
                state.installation = null
                return@repeat
            }
            if (response.code == 304) {
                state.lastSyncSucceeded = true
                return@withLock state.configuredBase
            }
            if (response.code !in 200..299) return@withLock state.configuredBase
            val json = runCatching { JSONObject(response.body) }.getOrNull()
                ?: return@withLock state.configuredBase
            response.headers["etag"]?.let { state.etag = it }
            if (json.text("state") == "UPDATE") {
                val entries = json.optJSONObject("entries")
                entries?.text("defaults")?.let { normalizeBase(it, app.defaultScheme) }
                    ?.let { state.configuredBase = it }
            }
            state.lastSyncSucceeded = true
            return@withLock state.configuredBase
        }
        state.configuredBase
    }

    private fun registerInstallation(app: RemoteConfigApp): Installation? {
        val bytes = ByteArray(17).also { SecureRandom().nextBytes(it) }
        bytes[0] = ((bytes[0].toInt() and 0x0f) or 0x70).toByte()
        val fid = Base64Compat.encode(bytes, urlSafeNoPad = true).take(22)
        val payload = JSONObject().apply {
            put("fid", fid)
            put("appId", app.appId)
            put("authVersion", "FIS_v2")
            put("sdkVersion", "a:18.0.0")
        }
        val headers = mapOf(
            "Content-Type" to "application/json",
            "X-Android-Package" to app.packageName,
            "X-Android-Cert" to app.certificate,
            "X-Goog-Api-Key" to API_KEY,
            "User-Agent" to FIREBASE_USER_AGENT,
            "x-firebase-client" to "H4sIAAAAAAAA_6tWykhNLCpJSk0sKVayio7VUSpLLSrOzM9TslIyUqoFAFyivEQfAAAA"
        )
        return try {
            val response = httpRequest(
                url = installationsUrl,
                method = "POST",
                headers = headers,
                body = payload.toString(),
                connectTimeoutMs = 5_000,
                readTimeoutMs = 10_000
            ) ?: return null
            if (response.code !in 200..299) return null
            val root = runCatching { JSONObject(response.body) }.getOrNull() ?: return null
            val auth = root.optJSONObject("authToken") ?: return null
            val token = auth.text("token") ?: return null
            val lifetime = auth.text("expiresIn")?.removeSuffix("s")?.toLongOrNull() ?: 3600L
            Installation(
                fid = root.text("fid") ?: fid,
                token = token,
                expiresAt = System.currentTimeMillis() + (lifetime - 60).coerceIn(0, 604_800) * 1000
            )
        } catch (_: IOException) {
            null
        }
    }

    private fun httpRequest(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): RawResponse? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = true
                useCaches = false
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val text = stream?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_API_BYTES) return null
                    out.write(buf, 0, n)
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }.orEmpty()
            val responseHeaders = linkedMapOf<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && !v.isNullOrEmpty()) {
                    responseHeaders[k.lowercase(Locale.ROOT)] = v.last()
                }
            }
            RawResponse(code = code, body = text, headers = responseHeaders)
        } finally {
            conn?.disconnect()
        }
    }

    private fun normalizeBase(value: String, defaultScheme: String = "https"): String? {
        val raw = value.trim()
        if (raw.isBlank()) return null
        val candidate = if (raw.startsWith("https://") || raw.startsWith("http://")) raw else "$defaultScheme://$raw"
        val parsed = YacineRouting.parseHttpUri(candidate) ?: return null
        val scheme = parsed.scheme.lowercase(Locale.ROOT)
        val path = parsed.rawPath.orEmpty().trimEnd('/').ifBlank { "/api" }
        return YacineRouting.buildBaseUrl(scheme, parsed.host, path, parsed.port)
    }

    companion object {
        const val DEFAULT_BASE = "https://def112.ycnapi.com/api"
        private const val FALLBACK_BASE = "https://deft.yacinelive.com/api"
        private const val LEGACY_FALLBACK_BASE = "https://def90.ycnapi.com/api"
        const val PLAYBACK_DEFAULT_BASE = "http://de626417.ycnapi.com/api"
        private const val PLAYBACK_FALLBACK_BASE = "http://newp.ycnapi.com/api"
        private val PLAYBACK_PATH = Regex("^(?:channel|event)/[^/]+$")
        private const val BASE_KEY = "c!xZj+N9&G@Ev@vw"
        const val API_USER_AGENT = "okhttp/4.12.0"
        private const val FIREBASE_USER_AGENT = "Dalvik/2.1.0 (Linux; U; Android 16; RMX5061 Build/BP2A.250605.015)"
        private const val MAX_API_BYTES = 4 * 1024 * 1024
        private const val CATALOG_CONFIG_TTL_MS = 5 * 60_000L
        private const val PLAYBACK_CONFIG_TTL_MS = 3 * 60_000L
        private const val FAILURE_TTL_MS = 15_000L
        private const val PROJECT_ID = "ycntv-7a08e"
        private const val PROJECT_NUMBER = "692330584196"
        private const val API_KEY = "AIzaSyDRKL14PPiXzk7qNUNLgV2IsjasxNpWLeU"
        private const val INSTALLATIONS_URL =
            "https://firebaseinstallations.googleapis.com/v1/projects/$PROJECT_ID/installations"
        private const val REMOTE_CONFIG_URL =
            "https://firebaseremoteconfig.googleapis.com/v1/projects/$PROJECT_NUMBER/namespaces/firebase:fetch"
        private val CATALOG_APP = RemoteConfigApp(
            appId = "1:692330584196:android:68ea9f0c920aa17904cad1",
            packageName = "ver3.ycntivi.off",
            certificate = "E404353443FB03A54702D53E2C7563D791D92559",
            appVersion = "3.4",
            appBuild = "12",
            defaultBase = DEFAULT_BASE,
            defaultScheme = "https"
        )
        private val PLAYBACK_APP = RemoteConfigApp(
            appId = "1:692330584196:android:df021404468b881f04cad1",
            packageName = "com.ytv.pronew",
            certificate = "5088D66753061B1B1D7698E91EDADB4DE2C378D7",
            appVersion = "1.0",
            appBuild = "1",
            defaultBase = PLAYBACK_DEFAULT_BASE,
            defaultScheme = "http"
        )
    }
}
