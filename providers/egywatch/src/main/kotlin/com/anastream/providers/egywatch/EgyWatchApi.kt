package com.anastream.providers.egywatch

import com.anastream.extensions.api.ExtensionHost
import java.net.URI
import java.util.concurrent.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val MAIN_API = "https://rn62mwg.com/egywatchapp/public/api"
internal const val FALLBACK_API = "https://gateway.egywatch.live/egywatchapp/public/api"
// This literal route suffix was supplied with the provider and is accepted by the public API.
// It is not a recovered/private credential. Firebase credentials were not supplied.
internal const val ROUTE_SUFFIX = "API_KEY_PLACEHOLDER"

internal val APP_HEADERS = mapOf(
    "User-Agent" to "EasyPlex/5.0.0 (Android)",
    "packagename" to "com.linkletter.app",
    "Accept" to "application/json",
    "x-app-id" to "Egywatch-mobile",
    "x-platform" to "android"
)

internal class EgyWatchApi(
    val host: ExtensionHost,
    private val endpoints: List<String> = listOf(MAIN_API, FALLBACK_API),
    private val now: () -> Long = System::currentTimeMillis
) {
    @Volatile var baseUrl: String = endpoints.first()
        private set
    private data class Cached(val value: Any, val expires: Long)
    private val cache = object : LinkedHashMap<String, Cached>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?) = size > 16
    }

    suspend fun json(path: String): Any {
        synchronized(cache) { cache[path]?.takeIf { it.expires > now() }?.let { return it.value } }
        var failure: Exception? = null
        for (base in (listOf(baseUrl) + endpoints).distinct()) {
            try {
                val response = host.request("$base/${path.trimStart('/')}", "GET", APP_HEADERS, null)
                check(response.statusCode in 200..299) { "EgyWatch returned HTTP ${response.statusCode}" }
                val value = JSONTokener(response.body).nextValue()
                check(value is JSONObject || value is JSONArray) { "EgyWatch returned an invalid API response" }
                if (value is JSONObject) {
                    check(!value.has("error") && !value.has("errors") && value.opt("status") != false) {
                        "EgyWatch returned an API error"
                    }
                }
                baseUrl = base
                if (response.body.length <= 256_000) synchronized(cache) {
                    cache[path] = Cached(value, now() + 60_000)
                }
                return value
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error
            }
        }
        throw IllegalStateException("EgyWatch is unavailable on both API endpoints", failure)
    }

    suspend fun objectAt(path: String): JSONObject = json(path) as? JSONObject
        ?: error("EgyWatch returned an unexpected object format")

    fun image(path: String): String = when {
        path.startsWith("https://", true) || path.startsWith("http://", true) -> path
        path.startsWith("//") -> "https:$path"
        path.isBlank() -> ""
        else -> runCatching { URI(baseUrl).resolve(path).toString() }.getOrDefault("")
    }
}

internal fun JSONObject.text(vararg names: String): String = names.asSequence()
    .map { if (isNull(it)) "" else optString(it, "").trim() }
    .firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.objects(name: String): List<JSONObject> = optJSONArray(name)?.objects().orEmpty()
internal fun numericId(value: String): String? = value.toLongOrNull()?.takeIf { it > 0 }?.toString()
