package com.anastream.app.data.sources

import com.anastream.app.data.model.MediaCategory
import com.anastream.app.data.model.MediaContent
import com.anastream.app.data.model.MediaVideo
import com.anastream.app.domain.model.ContentFilterList
import com.anastream.app.domain.model.ContentPage
import com.anastream.app.domain.model.HomeSection

interface MediaSource {
    val id: String
    val displayName: String
    val baseUrl: String

    suspend fun fetchLatest(page: Int, category: MediaCategory): List<MediaContent>
    suspend fun fetchMainSlider(): List<MediaContent> = emptyList()
    suspend fun fetchPopular(page: Int): List<MediaContent> =
        fetchLatest(page, MediaCategory.SERIES)
    suspend fun fetchHomeLatestEpisodes(): List<MediaContent> = emptyList()
    suspend fun search(page: Int, query: String, filters: ContentFilterList): List<MediaContent> =
        emptyList()

    suspend fun fetchVideoLinks(url: String): List<MediaVideo> = emptyList()

    /** Return dynamic home page sections with preview items */
    suspend fun fetchHomeSections(): List<HomeSection> = emptyList()

    /** Load page N for a specific section (for pagination in the bottom sheet) */
    suspend fun fetchSectionPage(sectionId: String, page: Int): ContentPage =
        ContentPage(items = emptyList(), hasNextPage = false)

    fun getFilterList(): ContentFilterList = emptyList()
}
