package com.anastream.providers.egywatch

import com.anastream.app.data.model.MediaVideo
import com.anastream.extensions.api.ExtensionResponse
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal class EgyWatchResolver(private val api: EgyWatchApi) {
    private val permits = Semaphore(4)
    private data class Rule(val value: JSONObject, val pattern: Regex?)

    suspend fun resolve(videos: List<JSONObject>): List<MediaVideo> {
        val supported = videos.filterNot(::isProtected).filter { validUrl(it.text("link")) != null }
        if (supported.isEmpty()) return emptyList()
        val rules = try {
            (api.json("hosts/config") as? JSONArray)?.objects().orEmpty()
                .filterNot { it.text("enabled").lowercase() in setOf("false", "0") }
                .map { Rule(it, compilePattern(it.text("regex_pattern"))) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { emptyList() }
        return coroutineScope {
            supported.map { video -> async {
                permits.withPermit {
                    try {
                        withTimeoutOrNull(20_000) { resolveOne(video, rules) }.orEmpty()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) { emptyList() }
                }
            } }.awaitAll().flatten().distinctBy { it.url to it.headers }
        }
    }

    private fun isProtected(video: JSONObject): Boolean =
        video.text("drm").lowercase() in setOf("1", "true") ||
            video.text("drmlicenceuri", "drm_license_url").let { it.isNotBlank() && it != "0" }

    private suspend fun resolveOne(video: JSONObject, rules: List<Rule>): List<MediaVideo> {
        val link = requireNotNull(validUrl(video.text("link")))
        val rule = rules.firstOrNull { rule ->
            rule.pattern?.containsMatchIn(link) == true || rule.value.optJSONArray("domains")?.let { domains ->
                val host = URI(link).host.orEmpty()
                (0 until domains.length()).any { index ->
                    val domain = domains.optString(index).trim().lowercase()
                    domain.isNotBlank() && (host.equals(domain, true) || host.endsWith(".$domain", true))
                }
            } == true
        }
        val headers = cleanHeaders(video, rule?.value)
        val name = video.text("server").ifBlank { "EgyWatch" }
        if (isDirect(link) || URI(link).host.equals("cdnlink.developer-pro.workers.dev", true)) {
            return listOf(stream(link, name, headers))
        }
        var cachedPage: ExtensionResponse? = null
        suspend fun page(): ExtensionResponse {
            cachedPage?.let { return it }
            return request(link, headers).also { cachedPage = it }
        }
        if (rule != null) {
            val postUrl = rule.value.text("enableded").split('|').getOrNull(1)?.let(::validUrl)
            if (postUrl != null) {
                val html = page().body
                val body = "content=${encode(html)}&url=${encode(link)}"
                try {
                    val response = api.host.request(postUrl, "POST", mapOf(
                        "Content-Type" to "application/x-www-form-urlencoded",
                        "User-Agent" to "okhttp/5.0.0-alpha.6"
                    ), body)
                    if (response.statusCode in 200..299) {
                        extract(response.body, response.url, name, headers).takeIf { it.isNotEmpty() }?.let { return it }
                    }
                } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            }
            val prefix = rule.value.text("urlsite")
            if (validUrl(prefix) != null && prefix.endsWith('=')) {
                try {
                    val response = request(prefix + encode(link), mapOf("User-Agent" to "okhttp/5.0.0-alpha.6"))
                    extract(response.body, response.url, name, headers).takeIf { it.isNotEmpty() }?.let { return it }
                } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            }
            compilePattern(rule.value.text("site"))?.find(page().body)?.groupValues?.getOrNull(1)?.let { candidate ->
                playableUrl(candidate, page().url)?.let { return listOf(stream(it, name, headers)) }
            }
        }
        val response = page()
        val playbackHeaders = if (headers.keys.none { it.equals("referer", true) }) headers + ("referer" to response.url) else headers
        extract(response.body, response.url, name, playbackHeaders).takeIf { it.isNotEmpty() }?.let { return it }
        // Plain iframe/source traversal only. No script execution, token deciphering or DRM handling.
        return resolveFrames(response.body, response.url, name, playbackHeaders, setOf(link), 0)
    }

    private suspend fun resolveFrames(html: String, page: String, name: String, headers: Map<String, String>, visited: Set<String>, depth: Int): List<MediaVideo> {
        if (depth >= 2) return emptyList()
        val frames = Regex("""<iframe\b[^>]*\bsrc\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).mapNotNull { match -> validUrl(URI(page).resolve(unescape(match.groupValues[1])).toString()) }
            .filterNot { it in visited }.distinct().take(3).toList()
        for (frame in frames) {
            try {
                val response = request(frame, headers + ("referer" to page))
                val found = extract(response.body, response.url, name, headers + ("referer" to response.url))
                if (found.isNotEmpty()) return found
                val nested = resolveFrames(response.body, response.url, name, headers, visited + frame, depth + 1)
                if (nested.isNotEmpty()) return nested
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
        }
        return emptyList()
    }

    private suspend fun request(url: String, headers: Map<String, String>): ExtensionResponse =
        api.host.request(url, "GET", headers, null).also {
            check(it.statusCode in 200..299) { "EgyWatch host returned HTTP ${it.statusCode}" }
        }

    internal fun extract(body: String, page: String, name: String, headers: Map<String, String>): List<MediaVideo> {
        val result = mutableListOf<MediaVideo>()
        fun add(candidate: String, quality: String = "") {
            playableUrl(candidate, page)?.let { result += stream(it, if (quality.isBlank()) name else "$name ($quality)", headers, quality) }
        }
        fun json(value: Any?, depth: Int = 0) {
            if (depth > 4) return
            when (value) {
                is JSONObject -> {
                    if (isProtected(value)) return
                    val quality = value.text("label", "quality")
                    listOf("file", "src", "url").forEach { key -> value.text(key).takeIf { it.isNotBlank() }?.let { add(it, quality) } }
                    val urls = value.optJSONArray("filtered_content")
                    val qualities = value.optJSONArray("Quality")
                    if (urls != null) for (index in 0 until urls.length()) add(urls.optString(index), qualities?.optString(index).orEmpty())
                    listOf("sources", "data", "links").forEach { key -> json(value.opt(key), depth + 1) }
                }
                is JSONArray -> for (index in 0 until value.length()) json(value.opt(index), depth + 1)
            }
        }
        val clean = unescape(body)
        try {
            val value = JSONTokener(clean).nextValue()
            if (value is JSONObject || value is JSONArray) {
                json(value)
                // Do not re-extract rejected DRM entries using the unstructured text fallback.
                return result.distinctBy { it.url }
            }
        } catch (_: Exception) { }
        Regex("""(?:file|src)\s*:\s*["']([^"']+)["']\s*,\s*label\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean).forEach { add(it.groupValues[1], it.groupValues[2]) }
        Regex("""(?:file|src|url)\s*[:=]\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean).forEach { add(it.groupValues[1]) }
        Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4|mkv|webm|m4v)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(clean).forEach { add(it.value) }
        return result.distinctBy { it.url }
    }

    private fun playableUrl(candidate: String, page: String): String? {
        val value = unescape(candidate).trim()
        if (value.startsWith("javascript:", true) || value.startsWith("data:", true)) return null
        val resolved = runCatching { URI(page).resolve(value).toString() }.getOrNull() ?: return null
        return validUrl(resolved)?.takeIf(::isDirect)
    }

    private fun stream(url: String, name: String, headers: Map<String, String>, quality: String = ""): MediaVideo {
        val resolution = Regex("(?<![0-9])(2160|1440|1080|720|576|480|360|240)(?:p)?(?![0-9])", RegexOption.IGNORE_CASE)
            .find(quality.ifBlank { name })?.groupValues?.get(1)?.let { "${it}p" } ?: "Auto"
        return MediaVideo(url, name, resolution, headers)
    }

    private fun cleanHeaders(video: JSONObject, rule: JSONObject?): Map<String, String> {
        val result = linkedMapOf("user-agent" to (rule?.text("useragent").orEmpty().ifBlank { BROWSER_UA }))
        video.text("header").split('|').forEach { part ->
            val value = part.trim()
            when {
                validUrl(value) != null -> result["referer"] = value
                value.contains(':') -> {
                    val key = value.substringBefore(':').trim().lowercase()
                    val content = value.substringAfter(':').trim()
                    if (key.matches(Regex("[a-z0-9!#$%&'*+.^_`~-]+")) && content.isNotEmpty() && !content.contains('\r') && !content.contains('\n')) result[key] = content
                }
            }
        }
        video.text("useragent").takeIf { it.isNotBlank() }?.let { result["user-agent"] = it }
        if ("referer" !in result) rule?.text("referer")?.let(::validUrl)?.let { result["referer"] = it }
        return result
    }

    companion object {
        private const val BROWSER_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
        private fun validUrl(value: String): String? = runCatching {
            URI(value).takeIf { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() && it.rawUserInfo == null }?.toString()
        }.getOrNull()
        private fun isDirect(value: String): Boolean = runCatching {
            Regex("\\.(?:m3u8|mpd|mp4|mkv|webm|m4v)$", RegexOption.IGNORE_CASE).containsMatchIn(URI(value).path.orEmpty())
        }.getOrDefault(false)
        private fun unescape(value: String) = value.replace("\\/", "/").replace("\\u0026", "&", true)
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
        private fun compilePattern(value: String): Regex? = runCatching {
            var pattern = value
            repeat(3) { pattern = pattern.replace("\\/", "/").replace("\\\\", "\\") }
            Regex(pattern.replace("googlefasV", "googlefas[A-Za-z]"), RegexOption.IGNORE_CASE).takeIf { value.isNotBlank() }
        }.getOrNull()
    }
}
