package com.anastream.providers.movies123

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

/** Opt-in live metadata and manifest header checks; never downloads video or audio media segments. */
object Movies123LiveSmoke {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        CookieHandler.setDefault(CookieManager())
        val host = object : ExtensionHost {
            override suspend fun request(
                url: String,
                method: String,
                headers: Map<String, String>,
                body: String?
            ) = withContext(Dispatchers.IO) {
                val connection = URI(url).toURL().openConnection() as HttpURLConnection
                connection.requestMethod = method
                connection.connectTimeout = 10_000
                connection.readTimeout = 12_000
                headers.forEach(connection::setRequestProperty)
                try {
                    if (body != null) {
                        connection.doOutput = true
                        connection.outputStream.use { it.write(body.toByteArray()) }
                    }
                    val status = connection.responseCode
                    val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                    val bytes = stream?.use { it.readNBytes(8 * 1024 * 1024 + 1) } ?: byteArrayOf()
                    check(bytes.size <= 8 * 1024 * 1024) { "Response exceeds host limit" }
                    ExtensionResponse(status, bytes.toString(Charsets.UTF_8), connection.url.toString())
                } finally {
                    connection.disconnect()
                }
            }
        }

        val source = Movies123Provider().createSource(host)
        val slider = source.fetchMainSlider()
        val sections = source.fetchHomeSections()
        check(slider.isNotEmpty() && sections.isNotEmpty()) { "Empty 123Movies home" }
        println("Live home: ${slider.size} slides, ${sections.size} sections")

        val movies = source.fetchLatest(1, MediaCategory.MOVIE)
        val nextMovies = source.fetchLatest(2, MediaCategory.MOVIE)
        val series = source.fetchLatest(1, MediaCategory.SERIES)
        check(movies.isNotEmpty() && nextMovies.isNotEmpty() && series.isNotEmpty()) { "Empty archive" }
        check(movies.map { it.pageUrl } != nextMovies.map { it.pageUrl }) { "Archive pagination repeated page 1" }
        println("Live archives: ${movies.size} movies, ${series.size} series; page 2 verified")

        val search = source.search(1, "Interstellar", emptyList())
        check(search.isNotEmpty()) { "Search returned empty" }
        println("Live search: ${search.size} results")

        for ((kind, target) in listOf("movie" to movies.first().pageUrl, "series" to series.first().pageUrl)) {
            val details = requireNotNull(source.fetchMediaDetails(target)) { "Missing $kind details" }
            check(details.title.isNotBlank() && details.posterUrl.isNotBlank()) { "Incomplete $kind details" }
            val seasons = source.fetchSeasons(target)
            check(seasons.isNotEmpty()) { "Missing $kind seasons" }
            val episodes = source.fetchEpisodes(seasons.first().url)
            check(episodes.isNotEmpty()) { "Missing $kind episodes" }
            println("Live $kind: ${seasons.size} season(s), ${episodes.size} episode(s)")

            if (args.contains("--resolve")) {
                val videos = source.fetchVideoLinks(episodes.first().url)
                check(videos.isNotEmpty()) { "No direct HLS stream resolved for $kind" }
                val video = videos.first()
                val manifestOk = withContext(Dispatchers.IO) {
                    val conn = URI(video.url).toURL().openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 8_000
                    conn.readTimeout = 8_000
                    video.headers.orEmpty().forEach(conn::setRequestProperty)
                    try {
                        conn.responseCode in 200..299 &&
                            conn.inputStream.use { it.readNBytes(64) }.toString(Charsets.UTF_8).trimStart().startsWith("#EXTM3U")
                    } finally {
                        conn.disconnect()
                    }
                }
                check(manifestOk) { "Resolved $kind HLS manifest was not readable" }
                println("Live $kind stream manifest verified (${video.subtitles.orEmpty().size} subtitle track(s))")
            }
        }
        println("MOVIES123_LIVE_SMOKE_OK")
    }
}
