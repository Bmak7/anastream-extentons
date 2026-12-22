package com.anastream.app.data.model

data class MediaDetails(
    val title: String,
    val description: String,
    val posterUrl: String,
    val genres: List<String>,
    val status: String
)

data class MediaSeason(val name: String, val url: String)

data class MediaEpisode(
    val name: String,
    val episodeNumber: Float,
    val url: String,
    val thumbnailUrl: String
)

data class MediaVideo(
    val url: String,
    val quality: String,
    val resolution: String,
    val headers: Map<String, String>? = null,
    var subtitles: List<Subtitle>? = null,
    var audioTrack: List<AudioTrack>? = null
)

data class Subtitle(val url: String, val lang: String)

data class AudioTrack(val url: String, val lang: String)

data class MediaMusic(
    val url: String,
    val quality: String,
    val resolution: String,
    val headers: Map<String, String>? = null
)
