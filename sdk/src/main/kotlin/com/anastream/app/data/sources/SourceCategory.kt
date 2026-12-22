package com.anastream.app.data.sources

/**
 * High-level content buckets a [MediaSource] can belong to.
 *
 * The [id] strings are the stable, persisted identifiers stored in preferences and onboarding —
 * do not rename them without a migration.
 */
enum class SourceCategory(val id: String, val order: Int, val internalOnly: Boolean = false) {
    MOVIES("movies", 0),
    ANIME("anime", 1),
    ASIAN("asian", 2),
    SPORTS_LIVE("sports_live", 3),
    KIDS("kids", 4),
    MUSIC("music", 5),
    GLOBAL("global", 6),
    EXPERIMENTAL("experimental", 7, internalOnly = true);

    companion object {
        fun fromId(id: String?): SourceCategory? =
            values().firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) }

        /** Categories a user can pick during onboarding (internal sandbox buckets are excluded). */
        val selectable: List<SourceCategory> = values().filter { !it.internalOnly }.sortedBy { it.order }
    }
}
