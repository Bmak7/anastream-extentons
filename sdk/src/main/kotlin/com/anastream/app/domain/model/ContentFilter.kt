package com.anastream.app.domain.model

data class ContentFilter(
    val key: String,
    val value: String
)

typealias ContentFilterList = List<ContentFilter>
