package com.anastream.providers.yacinetv

import kotlinx.coroutines.runBlocking

/** Explicit live-service probe; never runs as part of offline CI tests. */
object YacineTvLiveSmoke {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val api = YacineApi()
        val source = YacineTvSource(api)
        val sections = source.fetchHomeSections()
        val totalItems = sections.sumOf { it.items.size }
        println("YacineTV live sections=${sections.size}, totalItems=$totalItems, activeBase=${api.activeBaseUrl}")
        require(sections.isNotEmpty() && totalItems > 0) { "No live YacineTV sections returned" }
        val candidates = sections
            .flatMap { it.items }
            .filter { it.url.startsWith("yacinetv://channel/") }
            .let { list -> list.filter { it.title.contains("beIN", ignoreCase = true) } + list }
            .distinctBy { it.url }
            .take(6)
        for (item in candidates) {
            val streams = source.fetchVideoLinks(item.url)
            println("  ${item.title} -> ${streams.size} stream(s), playbackBase=${api.activePlaybackBaseUrl}")
            streams.firstOrNull()?.let { s ->
                println("    url=${s.url.take(100)} headersKeys=${s.headers?.keys}")
                return@runBlocking
            }
        }
        error("No playable YacineTV streams resolved from live catalog")
    }
}
