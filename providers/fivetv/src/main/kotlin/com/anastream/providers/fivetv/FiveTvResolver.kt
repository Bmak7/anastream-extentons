package com.anastream.providers.fivetv

import com.anastream.app.data.model.MediaVideo
import com.anastream.extensions.api.ExtensionHost
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONObject
import org.json.JSONTokener

internal class FiveTvResolver(private val host: ExtensionHost) {
    private data class Server(val url: String, val name: String, val id: String = "")
    private data class Outcome(val videos: List<MediaVideo>, val failure: Exception? = null)
    private val permits = Semaphore(4)

    suspend fun resolve(document: Document): List<MediaVideo> {
        val servers = document.select(".ftv-watch-tab[data-server-url], .server--name[data-url]")
            .filterNot { element ->
                element.attr("data-server-vip").lowercase() in setOf("1", "true") ||
                    element.hasClass("ftv-watch-tab--vip") || element.hasClass("is-locked") ||
                    element.attr("data-drm").lowercase() in setOf("1", "true")
            }.mapNotNull { element ->
                val value = element.attr("data-server-url").ifBlank { element.attr("data-url") }
                val url = FiveTvSource.url(value, document.baseUri()) ?: return@mapNotNull null
                val name = listOf(element.selectFirst(".watch-server-name")?.text().orEmpty(),
                    element.selectFirst(".watch-quality")?.text().orEmpty()).filter(String::isNotBlank).joinToString(" ")
                    .ifBlank { element.text().trim().ifBlank { "Five Tv" } }
                Server(url, name, element.attr("data-server-id"))
            }.distinctBy { it.url }.take(20)
        val embedded = if (servers.isEmpty()) document.select("#watch iframe[src], .ftv-player-frame iframe[src]")
            .mapNotNull { FiveTvSource.url(it.attr("src"), document.baseUri())?.let { url -> Server(url, "Five Tv") } }
            .distinctBy { it.url }.take(3) else emptyList()
        val publicPage = document.clone()
        publicPage.select("[data-server-vip='1'], [data-server-vip='true'], .ftv-watch-tab--vip, .is-locked, [data-drm='1'], [data-drm='true']").remove()
        val direct = media(publicPage.select("#watch video, #watch source, .ftv-player-frame video").outerHtml(), document.baseUri(), "Five Tv")
        if (direct.isNotEmpty()) return direct
        val outcomes = coroutineScope {
            (servers + embedded).map { server -> async {
                permits.withPermit {
                    try {
                        Outcome(withTimeoutOrNull(20_000) {
                            val target = accessUrl(server, document)
                            follow(target, server.name, document.baseUri(), emptySet(), 0)
                        }.orEmpty())
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { Outcome(emptyList(), failure) }
                }
            } }.awaitAll()
        }
        val videos = outcomes.flatMap { it.videos }.distinctBy { it.url to it.headers }
        if (videos.isNotEmpty()) return videos
        // Preserve host exceptions, including the app's browser-verification signal, for native UI.
        outcomes.firstOrNull { it.failure != null }?.failure?.let { throw it }
        error("Five Tv has no readable public playback server for this item")
    }

    /** Follow the same public access-URL request as Five TV's player, before opening its iframe. */
    private suspend fun accessUrl(server: Server, document: Document): String {
        val uri = URI(server.url)
        if (uri.host.lowercase() !in setOf("71stream.one", "ult4vid.one", "ultra4vid.cam") || !uri.path.startsWith("/embed/")) return server.url
        val config = document.select("script").firstNotNullOfOrNull { script ->
            val text = script.data()
            val marker = Regex("(?:window\\.)?FTV_SERVER_FRONTEND\\s*=").find(text) ?: return@firstNotNullOfOrNull null
            runCatching { JSONTokener(text.substring(marker.range.last + 1)).nextValue() as? JSONObject }.getOrNull()
        } ?: error("Five Tv public player configuration is missing")
        val objectId = config.optLong("objectId", 0)
        val serverId = server.id.toLongOrNull()?.takeIf { it > 0 } ?: error("Five Tv server ID is missing")
        check(objectId > 0) { "Five Tv media ID is missing" }
        val endpoint = FiveTvSource.siteUrl(config.optString("ajaxUrl", "/wp-admin/admin-ajax.php"))
        val fields = linkedMapOf("action" to "ftv_71_access_url", "object_id" to objectId.toString(),
            "server_id" to serverId.toString(), "server_type" to "watch")
        val body = fields.entries.joinToString("&") { (key, value) -> "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}" }
        val response = host.request(endpoint, "POST", mapOf(
            "User-Agent" to USER_AGENT, "Referer" to document.baseUri(), "Origin" to SITE,
            "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"
        ), body)
        check(response.statusCode in 200..299) { "Five Tv access API returned HTTP ${response.statusCode}" }
        val result = JSONObject(response.body)
        check(result.optBoolean("success", false)) { "Five Tv did not authorize this public playback server" }
        // The site issues the complete temporary URL. Preserve its query parameters unchanged.
        return FiveTvSource.url(result.optJSONObject("data")?.optString("url").orEmpty(), document.baseUri())
            ?: error("Five Tv access API returned no playback URL")
    }

    private suspend fun follow(url: String, name: String, referer: String, visited: Set<String>, depth: Int): List<MediaVideo> {
        if (url in visited || depth > 2) return emptyList()
        if (isMediaUrl(url)) return listOf(video(url, name, referer))
        val response = host.request(url, "GET", mapOf("User-Agent" to USER_AGENT, "Referer" to referer), null)
        check(response.statusCode in 200..299) { "Five Tv playback host returned HTTP ${response.statusCode}" }
        if (isMediaUrl(response.url)) return listOf(video(response.url, name, url))
        val doc = Jsoup.parse(response.body, response.url)
        check(doc.selectFirst("#challenge-running, #cf-challenge-running, form#challenge-form") == null) {
            "Five Tv playback host requires browser verification"
        }
        if (doc.selectFirst("[data-drm='1'], [data-drm='true']") != null) return emptyList()
        media(response.body, response.url, name).takeIf { it.isNotEmpty() }?.let { return it }
        doc.select("script").forEach { script ->
            unpack(script.data())?.let { text -> media(text, response.url, name).takeIf { it.isNotEmpty() }?.let { return it } }
        }
        val frames = doc.select("#player iframe[src], #video iframe[src], .player iframe[src], iframe[src]")
            .mapNotNull { FiveTvSource.url(it.attr("src"), response.url) }.distinct().take(3)
        for (frame in frames) {
            try {
                follow(frame, name, response.url, visited + url, depth + 1).takeIf { it.isNotEmpty() }?.let { return it }
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
        }
        return emptyList()
    }

    internal fun media(html: String, context: String, name: String): List<MediaVideo> {
        val doc = Jsoup.parse(html, context)
        doc.select("[data-server-vip='1'], [data-server-vip='true'], .ftv-watch-tab--vip, .is-locked, [data-drm='1'], [data-drm='true']").remove()
        val values = mutableListOf<String>()
        doc.select("[data-page]").forEach { element ->
            val props = runCatching { JSONObject(element.attr("data-page")).optJSONObject("props") }.getOrNull()
            if (props != null && !props.optBoolean("isVip", false) && props.optBoolean("has_source", true)) {
                val candidate = props.optString("url", "")
                val mime = props.optString("mime", "")
                if (mime.startsWith("video/") || mime in setOf("application/vnd.apple.mpegurl", "application/x-mpegURL", "application/dash+xml")) values += candidate
            } else if (props != null) {
                element.remove()
            }
            element.removeAttr("data-page")
        }
        doc.select("video[data-link], video[src], video source[src], source[src]").forEach { element ->
            if (element.closest("[data-drm='1'], [data-drm='true']") == null) {
                values += element.attr("data-link").ifBlank { element.attr("src") }
            }
        }
        val plain = doc.outerHtml().replace("\\/", "/").replace("\\u0026", "&", true).replace("&amp;", "&")
        Regex("""["']?(?:file|src)["']?\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(plain).forEach { values += it.groupValues[1] }
        return values.mapNotNull { FiveTvSource.url(it, context) }.filter(::isMediaUrl).distinct().map { video(it, name, context) }
    }

    private fun video(url: String, name: String, referer: String): MediaVideo {
        val resolution = Regex("(2160|1440|1080|720|576|480|360|240)(?:p)?", RegexOption.IGNORE_CASE)
            .find(name)?.groupValues?.get(1)?.let { "${it}p" } ?: "Auto"
        return MediaVideo(url, name, resolution, mapOf("Referer" to referer, "User-Agent" to USER_AGENT))
    }

    companion object {
        private fun isMediaUrl(url: String) = runCatching {
            Regex("\\.(?:m3u8|mpd|mp4|mkv|m4v|webm)$", RegexOption.IGNORE_CASE).containsMatchIn(URI(url).path.orEmpty())
        }.getOrDefault(false)

        /** Decode a standard dictionary-packed JavaScript string; never evaluate JavaScript. */
        internal fun unpack(script: String): String? {
            if (script.length > 600_000 || !script.contains("eval")) return null
            val pattern = Regex("""\}\s*\(\s*(['"])((?:\\.|(?!\1).)*)\1\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(['"])((?:\\.|(?!\5).)*)\5\.split\(\s*['"]\|['"]\s*\)""", RegexOption.DOT_MATCHES_ALL)
            val match = pattern.find(script) ?: return null
            val radix = match.groupValues[3].toIntOrNull()?.takeIf { it in 2..62 } ?: return null
            val count = match.groupValues[4].toIntOrNull()?.takeIf { it in 0..4096 } ?: return null
            val dictionary = match.groupValues[6].split('|')
            val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            fun token(value: Int): String {
                if (value == 0) return "0"
                var number = value
                val result = StringBuilder()
                while (number > 0) { result.append(alphabet[number % radix]); number /= radix }
                return result.reverse().toString()
            }
            val replacements = (0 until count).associate { index -> token(index) to dictionary.getOrNull(index).orEmpty() }
            val payload = match.groupValues[2].replace("\\'", "'").replace("\\\"", "\"").replace("\\\\", "\\")
            return Regex("\\b[0-9A-Za-z]+\\b").replace(payload) { replacements[it.value]?.takeIf(String::isNotEmpty) ?: it.value }
        }
    }
}
