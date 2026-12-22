package com.anastream.extensions.api

import com.anastream.app.data.sources.DetailedMediaSource

const val EXTENSION_API_VERSION = 1

/** Public ABI v1. Providers have a public no-argument constructor and no Hilt dependency. */
interface ExtensionProvider {
    fun createSource(host: ExtensionHost): DetailedMediaSource
}

/** Uses the application's HTTP stack; providers never need to bundle OkHttp. */
interface ExtensionHost {
    suspend fun request(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: String?
    ): ExtensionResponse
}

data class ExtensionResponse(
    val statusCode: Int,
    val body: String,
    val url: String
)
