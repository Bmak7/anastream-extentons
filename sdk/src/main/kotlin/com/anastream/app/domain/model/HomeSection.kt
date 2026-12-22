package com.anastream.app.domain.model

data class HomeSection(
    val id: String,
    val title: String,
    val items: List<ContentItem>,
    val hasNextPage: Boolean = true
)
