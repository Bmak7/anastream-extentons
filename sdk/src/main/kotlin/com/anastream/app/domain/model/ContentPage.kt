package com.anastream.app.domain.model

data class ContentPage(
    val items: List<ContentItem>,
    val hasNextPage: Boolean = false
)
