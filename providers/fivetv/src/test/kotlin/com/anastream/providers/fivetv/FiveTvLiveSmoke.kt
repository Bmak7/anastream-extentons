package com.anastream.providers.fivetv

import com.anastream.app.data.model.MediaCategory
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionResponse
import java.net.CookieHandler
import java.net.CookieManager
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Explicit network checks; no request URLs, cookies or temporary stream parameters are logged. */
object FiveTvLiveSmoke {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        CookieHandler.setDefault(CookieManager())
        val host = object : ExtensionHost {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, body: String?) = withContext(Dispatchers.IO) {
                val connection = URI(url).toURL().openConnection() as HttpURLConnection
                connection.requestMethod = method
                connection.connectTimeout = 10_000
                connection.readTimeout = 12_000
                headers.forEach(connection::setRequestProperty)
                try {
                    if (body != null) { connection.doOutput = true; connection.outputStream.use { it.write(body.toByteArray()) } }
                    val status = connection.responseCode
                    val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                    val bytes = stream?.use { it.readNBytes(8 * 1024 * 1024 + 1) } ?: byteArrayOf()
                    check(bytes.size <= 8 * 1024 * 1024) { "Response exceeds host limit" }
                    ExtensionResponse(status, bytes.toString(Charsets.UTF_8), connection.url.toString())
                } finally { connection.disconnect() }
            }
        }
        val source = FiveTvProvider().createSource(host)
        val slider = source.fetchMainSlider()
        val sections = source.fetchHomeSections()
        check(slider.isNotEmpty() && sections.isNotEmpty()) { "Empty Five Tv home" }
        println("Live home: ${slider.size} slides, ${sections.size} sections")
        val movies = source.fetchLatest(1, MediaCategory.MOVIE)
        val series = source.fetchLatest(1, MediaCategory.SERIES)
        val nextMovies = source.fetchLatest(2, MediaCategory.MOVIE)
        check(movies.isNotEmpty() && series.isNotEmpty() && nextMovies.isNotEmpty()) { "Empty archive" }
        check(movies.map { it.pageUrl } != nextMovies.map { it.pageUrl }) { "Pagination repeated page one" }
        println("Live archives: ${movies.size} movies, ${series.size} series; next page verified")
        val search = source.search(1, "Love", emptyList())
        val nextSearch = source.search(2, "Love", emptyList())
        check(search.isNotEmpty() && nextSearch.isNotEmpty() && search.map { it.pageUrl } != nextSearch.map { it.pageUrl }) { "Search pagination failed" }
        println("Live search: ${search.size} results, pagination verified")
        val latest = source.fetchHomeLatestEpisodes()
        check(latest.isNotEmpty()) { "No recent episodes" }
        for ((kind, target) in listOf("movie" to movies.first().pageUrl, "series" to series.first().pageUrl, "episode" to latest.first().pageUrl)) {
            val details = requireNotNull(source.fetchMediaDetails(target))
            check(details.title.isNotBlank() && details.posterUrl.isNotBlank()) { "Missing details" }
            val seasons = source.fetchSeasons(target)
            check(seasons.isNotEmpty()) { "Missing seasons" }
            val episodes = source.fetchEpisodes(seasons.first().url)
            check(episodes.isNotEmpty()) { "Missing episodes" }
            println("Live $kind: ${seasons.size} seasons/groups, ${episodes.size} episodes in first group")
            if (args.contains("--resolve") && kind != "series") {
                val videos = source.fetchVideoLinks(episodes.first().url)
                check(videos.isNotEmpty()) { "No readable public streams" }
                println("Live $kind resolution: ${videos.size} streams")
                val readable = videos.any { video -> withContext(Dispatchers.IO) {
                    try {
                        val connection = URI(video.url).toURL().openConnection() as HttpURLConnection
                        connection.connectTimeout = 8_000
                        connection.readTimeout = 8_000
                        video.headers.orEmpty().forEach(connection::setRequestProperty)
                        connection.setRequestProperty("Range", "bytes=0-1023")
                        try {
                            if (connection.responseCode !in 200..299) false else {
                                val bytes = connection.inputStream.use { it.readNBytes(1024) }
                                val prefix = bytes.toString(Charsets.UTF_8).trimStart()
                                bytes.isNotEmpty() && !prefix.startsWith("<!DOCTYPE", true) && !prefix.startsWith("<html", true)
                            }
                        } finally { connection.disconnect() }
                    } catch (_: Exception) { false }
                } }
                check(readable) { "Resolved $kind media was not readable with its playback headers" }
                println("Live $kind media access: verified")
            }
        }
        println("FIVETV_LIVE_SMOKE_OK")
    }
}
