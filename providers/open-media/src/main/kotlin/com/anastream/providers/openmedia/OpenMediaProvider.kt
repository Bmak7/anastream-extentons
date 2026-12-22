package com.anastream.providers.openmedia

import com.anastream.app.data.model.*
import com.anastream.app.data.sources.DetailedMediaSource
import com.anastream.app.domain.model.*
import com.anastream.extensions.api.ExtensionHost
import com.anastream.extensions.api.ExtensionProvider

class OpenMediaProvider : ExtensionProvider {
    override fun createSource(host: ExtensionHost): DetailedMediaSource = OpenMediaSource()
}

/** A working, independently updated source using authorized open movies. */
class OpenMediaSource : DetailedMediaSource {
    override val id = "ext.open_media"
    override val displayName = "Open Media"
    override val baseUrl = "https://peach.blender.org"

    private data class Movie(val key: String, val title: String, val description: String, val image: String, val video: String)

    private val movies = listOf(
        Movie(
            "sintel", "Sintel",
            "A young woman searches for the baby dragon she befriended. An open movie by the Blender Foundation (2010), licensed CC BY 3.0.",
            "https://storage.googleapis.com/gtv-videos-bucket/sample/images/Sintel.jpg",
            "https://storage.googleapis.com/gtv-videos-bucket/sample/Sintel.mp4"
        ),
        Movie(
            "big-buck-bunny", "Big Buck Bunny",
            "A gentle rabbit stands up to three forest bullies. An open movie by the Blender Foundation (2008), licensed CC BY 3.0.",
            "https://storage.googleapis.com/gtv-videos-bucket/sample/images/BigBuckBunny.jpg",
            "https://storage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4"
        )
    )

    private fun Movie.content() = MediaContent(
        title = title, posterUrl = image, pageUrl = "open-media://$key", category = MediaCategory.MOVIE, videoUrl = ""
    )
    private fun find(url: String) = movies.firstOrNull { url == "open-media://${it.key}" }

    override suspend fun fetchLatest(page: Int, category: MediaCategory): List<MediaContent> =
        if (page == 1 && category == MediaCategory.MOVIE) movies.map { it.content() } else emptyList()

    override suspend fun fetchPopular(page: Int) = fetchLatest(page, MediaCategory.MOVIE)
    override suspend fun fetchMainSlider() = movies.map { it.content() }
    override suspend fun fetchHomeSections() = listOf(HomeSection(
        "open-movies", "Blender Open Movies", movies.map { ContentItem(it.title, "open-media://${it.key}", it.image) }, false
    ))
    override suspend fun fetchSectionPage(sectionId: String, page: Int) = ContentPage(
        if (sectionId == "open-movies" && page == 1) movies.map { ContentItem(it.title, "open-media://${it.key}", it.image) } else emptyList(), false
    )
    override suspend fun search(page: Int, query: String, filters: ContentFilterList) =
        if (page == 1) movies.filter { it.title.contains(query.trim(), ignoreCase = true) }.map { it.content() } else emptyList()

    override suspend fun fetchMediaDetails(url: String) = find(url)?.let {
        MediaDetails(it.title, it.description, it.image, listOf("Animation", "Open Movie"), "Movie")
    }
    override suspend fun fetchSeasons(url: String) = if (find(url) != null) listOf(MediaSeason("Movie", url)) else emptyList()
    override suspend fun fetchEpisodes(url: String) = find(url)?.let { listOf(MediaEpisode(it.title, 1f, url, it.image)) }.orEmpty()
    override suspend fun fetchVideoLinks(url: String) = find(url)?.let { listOf(MediaVideo(it.video, "MP4", "720p")) }.orEmpty()
}
