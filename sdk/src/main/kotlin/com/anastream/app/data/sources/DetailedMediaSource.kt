package com.anastream.app.data.sources

import com.anastream.app.data.model.MediaDetails
import com.anastream.app.data.model.MediaEpisode
import com.anastream.app.data.model.MediaSeason

interface DetailedMediaSource : MediaSource {
    suspend fun fetchMediaDetails(url: String): MediaDetails?
    suspend fun fetchSeasons(url: String): List<MediaSeason>
    suspend fun fetchEpisodes(url: String): List<MediaEpisode>
}
