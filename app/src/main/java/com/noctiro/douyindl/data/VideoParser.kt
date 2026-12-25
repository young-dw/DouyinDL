package com.noctiro.douyindl.data

enum class MediaType {
    VIDEO,
    IMAGE_GALLERY
}

data class VideoInfo(
    val url: String = "",
    val title: String,
    val videoId: String,
    val coverUrl: String? = null,
    val userAgent: String = "",
    val source: String = "",
    val mediaType: MediaType = MediaType.VIDEO,
    val imageUrls: List<String> = emptyList()
)

interface VideoParser {
    val name: String
    fun canParse(url: String): Boolean
    suspend fun parse(url: String): VideoInfo
    suspend fun fetchFileSize(url: String, userAgent: String): Long
}
