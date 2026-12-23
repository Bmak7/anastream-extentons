package com.anastream.providers.yacinetv

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.IDN
import java.net.URI
import java.net.URL
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Routing published by Yacine config service. Catalog and playback services can use
 * separate hosts, backup pools, and schemes.
 */
internal class YacineRouting(
    private val configUrl: String = CONFIG_URL,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Mutex()
    private var lastAttempt: Long? = null
    private var config = Config()

    suspend fun invalidate() = lock.withLock {
        lastAttempt = null
    }

    suspend fun bases(candidates: List<String>, playback: Boolean): List<String> = lock.withLock {
        val now = clock()
        if (lastAttempt == null || now - lastAttempt!! >= config.refreshSeconds * 1000L) {
            lastAttempt = now
            fetchConfig()?.takeIf { it.revision >= config.revision }?.let { config = it }
        }
        val preferredScheme = if (playback) config.playbackScheme else config.catalogScheme
        val fallbackScheme = if (preferredScheme == "http") "https" else "http"
        val routedBases = (if (playback) {
            listOfNotNull(config.playbackHost, config.apiHost) + config.playbackBackups
        } else {
            listOfNotNull(config.catalogHost, config.apiHost) + config.catalogBackups
        }).distinct().map { host -> "$preferredScheme://$host/api" }

        // For catalog requests, prefer routing's catalog_host first (covers Remote Config 403/outages).
        // For playback requests, keep fresh Firebase/active candidates first and merge routing hosts
        // right behind them so a lagging playback_host never wipes out a live Firebase host.
        val merged = if (playback) {
            candidates.take(2) + routedBases + candidates.drop(2)
        } else {
            routedBases + candidates
        }

        merged.flatMap { base ->
            val parsed = parseHttpUri(base) ?: return@flatMap emptyList()
            val path = parsed.rawPath.orEmpty().trimEnd('/').ifBlank { "/api" }
            listOf(preferredScheme, fallbackScheme).map { scheme ->
                val port = if (parsed.port !in setOf(-1, 80, 443) && scheme.equals(parsed.scheme, ignoreCase = true)) {
                    parsed.port
                } else {
                    -1
                }
                buildBaseUrl(scheme, parsed.host, path, port)
            }
        }.distinct()
    }

    private fun fetchConfig(): Config? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(configUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 2_000
                readTimeout = 2_000
                setRequestProperty("User-Agent", YacineApi.API_USER_AGENT)
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Cache-Control", "no-cache")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val bytes = readBounded(conn.inputStream, MAX_BYTES) ?: return null
            parse(String(bytes, Charsets.UTF_8))
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray? = stream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) return null
            out.write(buf, 0, n)
        }
        out.toByteArray()
    }

    private data class Config(
        val revision: Long = 0,
        val apiHost: String? = null,
        val catalogHost: String? = null,
        val playbackHost: String? = null,
        val catalogBackups: List<String> = emptyList(),
        val playbackBackups: List<String> = emptyList(),
        val catalogScheme: String = "https",
        val playbackScheme: String = "http",
        val refreshSeconds: Int = 30
    )

    private fun validHost(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val hostPart = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            parseHttpUri(trimmed)?.host ?: return null
        } else {
            if (trimmed.contains('/') || trimmed.contains('@') || trimmed.contains(' ')) return null
            trimmed.substringBefore(':')
        }
        val ascii = runCatching { IDN.toASCII(hostPart.trim(), IDN.USE_STD3_ASCII_RULES) }.getOrNull() ?: return null
        return ascii.takeIf { it.length <= 253 && HOST.matches(it) }
    }

    private fun hostList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { idx ->
            validHost(array.optString(idx).takeIf { !array.isNull(idx) })
        }.distinct()
    }

    private fun parse(body: String): Config? = runCatching {
        val root = JSONObject(body)
        require(root.text("schema_version") == "1")
        val revision = root.text("revision")?.toLongOrNull()?.takeIf { it >= 1 } ?: return null
        val scheme = root.text("api_scheme")?.takeIf { it in SCHEMES } ?: "http"
        val catalog = root.text("catalog_scheme")?.takeIf { it in SCHEMES } ?: "https"
        val playback = root.text("playback_scheme")?.takeIf { it in SCHEMES } ?: scheme
        val apiHost = validHost(root.text("api_host"))
        val catalogHost = validHost(root.text("catalog_host"))
        val playbackHost = validHost(root.text("playback_host"))
        val recovery = root.optJSONObject("recovery")
        val catalogBackups = hostList(recovery?.optJSONArray("catalog_backups"))
        val playbackBackups = hostList(recovery?.optJSONArray("playback_backups"))
        val refresh = root.text("refresh_seconds")?.toIntOrNull()?.takeIf { it in 10..3600 } ?: 30
        Config(
            revision = revision,
            apiHost = apiHost,
            catalogHost = catalogHost,
            playbackHost = playbackHost,
            catalogBackups = catalogBackups,
            playbackBackups = playbackBackups,
            catalogScheme = catalog,
            playbackScheme = playback,
            refreshSeconds = refresh
        )
    }.getOrNull()

    companion object {
        const val CONFIG_URL = "https://ostoraapptv.com/yacine-config.json"
        private const val MAX_BYTES = 8192
        private val SCHEMES = setOf("http", "https")
        private val HOST = Regex("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+")

        internal fun parseHttpUri(raw: String): URI? = runCatching {
            val uri = URI(raw.trim())
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in SCHEMES) return null
            if (uri.host.isNullOrBlank()) return null
            if (!uri.rawUserInfo.isNullOrEmpty()) return null
            uri
        }.getOrNull()

        internal fun buildBaseUrl(scheme: String, host: String, path: String, port: Int = -1): String {
            val normalizedPath = path.trimEnd('/').ifBlank { "/api" }
            val normalizedPort = when {
                scheme == "https" && port == 443 -> -1
                scheme == "http" && port == 80 -> -1
                else -> port
            }
            return URI(scheme, null, host, normalizedPort, normalizedPath, null, null)
                .toASCIIString()
                .trimEnd('/')
        }
    }
}
