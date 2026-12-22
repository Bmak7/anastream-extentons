package com.anastream.app.data.model

/**
 * Pure platform-independent media listing item shared across Android, Windows, and backend services.
 * Persistence annotations (such as Room `@Entity`) live in platform-specific storage modules.
 */
data class MediaContent(
    val id: Long = 0,
    val title: String,
    val posterUrl: String,
    val pageUrl: String,
    val category: MediaCategory,
    val videoUrl: String
)
