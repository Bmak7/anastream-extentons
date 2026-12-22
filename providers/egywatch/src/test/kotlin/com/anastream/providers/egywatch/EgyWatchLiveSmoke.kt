package com.anastream.providers.egywatch

import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionResponse
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Opt-in live check. Never logs stream URLs, request headers or temporary access parameters. */
object EgyWatchLiveSmoke {
    @JvmStatic fun main(args: Array<String>) = runBlocking {
        val host = object : ExtensionHost {
            override suspend fun request(url: String, method: String, headers: Map<String, String>, body: String?) =
                withContext(Dispatchers.IO) {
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
                        check(bytes.size <= 8 * 1024 * 1024) { "Live response exceeds host limit" }
                        ExtensionResponse(status, bytes.toString(Charsets.UTF_8), connection.url.toString())
                    } finally {
                        connection.disconnect()
                    }
                }
        }
        val source = EgyWatchProvider().createSource(host)
        val sections = source.fetchHomeSections()
        val slider = source.fetchMainSlider()
        val items = (slider.map { it.pageUrl } + sections.flatMap { section -> section.items.map { it.url } }).distinct()
        check(sections.isNotEmpty() && slider.isNotEmpty()) { "Live catalog is empty" }
        println("Live home: ${sections.size} sections, ${items.size} unique items")
        val movie = items.first { it.startsWith("egywatch://movie/") }
        val details = source.fetchMediaDetails(movie)!!
        val search = source.search(1, details.title, emptyList())
        check(search.isNotEmpty()) { "Live search is empty" }
        println("Live search: ${search.size} results")
        for (kind in listOf("movie", "series", "anime", "live", "actor", "collection")) {
            val target = items.firstOrNull { it.startsWith("egywatch://$kind/") } ?: continue
            check(source.fetchMediaDetails(target) != null) { "Missing $kind details" }
            val seasons = source.fetchSeasons(target)
            check(seasons.isNotEmpty()) { "Missing $kind seasons" }
            val episodes = source.fetchEpisodes(seasons.first().url)
            check(episodes.isNotEmpty()) { "Missing $kind episodes" }
            println("Live $kind: ${seasons.size} seasons/groups, ${episodes.size} episodes/items in first group")
            if ((args.contains("--resolve") && kind in setOf("movie", "series", "anime")) || kind == "live") {
                val links = source.fetchVideoLinks(episodes.first().url)
                println("Live $kind resolution: ${links.size} streams")
                check(links.isNotEmpty()) { "No supported $kind streams resolved" }
                val readable = links.take(5).any { video -> withContext(Dispatchers.IO) {
                    try {
                        val connection = URI(video.url).toURL().openConnection() as HttpURLConnection
                        connection.connectTimeout = 8_000
                        connection.readTimeout = 8_000
                        video.headers.orEmpty().forEach(connection::setRequestProperty)
                        connection.setRequestProperty("Range", "bytes=0-1023")
                        try {
                            if (connection.responseCode !in 200..299) false else {
                                val prefix = connection.inputStream.use { it.readNBytes(1024) }.toString(Charsets.UTF_8).trimStart()
                                prefix.isNotEmpty() && !prefix.startsWith("<!DOCTYPE", true) && !prefix.startsWith("<html", true)
                            }
                        } finally { connection.disconnect() }
                    } catch (_: Exception) { false }
                } }
                check(readable) { "Resolved $kind streams were not reachable with their supplied headers" }
                println("Live $kind media access: verified")
            }
        }
        println("EGYWATCH_LIVE_SMOKE_OK")
    }
}
