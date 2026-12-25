package com.noctiro.douyindl.data

import com.noctiro.douyindl.R
import com.noctiro.douyindl.util.HttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request

class DouyinParser : VideoParser {

    override val name = "抖音"

    private val json = Json { ignoreUnknownKeys = true }

    override fun canParse(url: String): Boolean {
        return url.contains("douyin.com") || url.contains("iesdouyin.com")
    }

    override suspend fun parse(url: String): VideoInfo = withContext(Dispatchers.IO) {
        val ua = randomUserAgent()

        val finalUrl = resolveRedirects(url, ua)
        val itemId = extractItemId(finalUrl)
        val isNoteLike = finalUrl.contains("/note/") || finalUrl.contains("/slides/")

        val candidateUrls = if (isNoteLike) {
            listOf(
                "https://www.iesdouyin.com/share/note/$itemId",
                "https://www.iesdouyin.com/share/video/$itemId"
            )
        } else {
            listOf(
                "https://www.iesdouyin.com/share/video/$itemId",
                "https://www.iesdouyin.com/share/note/$itemId"
            )
        }

        var data: JsonObject? = null
        var lastException: Exception? = null
        for (iesdUrl in candidateUrls) {
            try {
                data = fetchItemData(iesdUrl, ua)
                if (data != null) break
            } catch (e: Exception) {
                lastException = e
            }
        }
        val itemData = data ?: throw (lastException ?: ResException(R.string.error_item_list_empty))

        val imageUrls = extractImageUrls(itemData)

        val coverUrl = (itemData["video"] as? JsonObject)
            ?.get("cover")?.let { it as? JsonObject }
            ?.get("url_list")?.let { it as? JsonArray }
            ?.firstOrNull()?.jsonPrimitive?.content
            ?: imageUrls.firstOrNull()

        val desc = itemData["desc"]?.jsonPrimitive?.content?.trim()?.ifEmpty { null }
            ?: "douyin_$itemId"

        val safeTitle = desc
            .replace(Regex("""[\\/:*?"<>|#\n\r]"""), "_")
            .replace(Regex("""\.{2,}"""), ".")
            .trim(' ', '.')
            .take(80)
            .ifEmpty { "douyin_$itemId" }

        if (imageUrls.isNotEmpty()) {
            return@withContext VideoInfo(
                url = imageUrls.first(),
                title = safeTitle,
                videoId = itemId,
                coverUrl = coverUrl,
                userAgent = ua,
                source = name,
                mediaType = MediaType.IMAGE_GALLERY,
                imageUrls = imageUrls
            )
        }

        val videoUrl = (itemData["video"] as? JsonObject)
            ?.get("play_addr")?.let { it as? JsonObject }
            ?.get("url_list")?.let { it as? JsonArray }
            ?.firstOrNull()?.jsonPrimitive?.content
            ?.replace("playwm", "play")
            ?: throw ResException(R.string.error_get_video_url)

        VideoInfo(
            url = videoUrl,
            title = safeTitle,
            videoId = itemId,
            coverUrl = coverUrl,
            userAgent = ua,
            source = name,
            mediaType = MediaType.VIDEO,
            imageUrls = emptyList()
        )
    }

    private fun extractItemId(finalUrl: String): String {
        val modalIdMatch = Regex("""[?&]modal_id=(\d+)""").find(finalUrl)
        if (modalIdMatch != null) {
            return modalIdMatch.groupValues[1]
        }
        val pathPart = finalUrl.split("?")[0].trimEnd('/')
        val segments = pathPart.split("/")
        val lastSegment = segments.lastOrNull().orEmpty()
        if (lastSegment.all { it.isDigit() } && lastSegment.isNotEmpty()) {
            return lastSegment
        }
        return segments.lastOrNull { it.all { ch -> ch.isDigit() } && it.isNotEmpty() }
            ?: lastSegment
    }

    private fun fetchItemData(iesdUrl: String, ua: String): JsonObject {
        val pageRequest = Request.Builder()
            .url(iesdUrl)
            .header("User-Agent", ua)
            .build()

        val html = HttpClient.instance.newCall(pageRequest).execute().use { response ->
            response.body?.string() ?: throw ResException(R.string.error_fetch_page)
        }

        val pattern = Regex("""window\._ROUTER_DATA\s*=\s*(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
        val matchResult = pattern.find(html) ?: throw ResException(R.string.error_parse_html)
        val jsonStr = matchResult.groupValues[1].trim()

        val jsonData = json.parseToJsonElement(jsonStr).jsonObject
        val loaderData = jsonData["loaderData"]?.jsonObject ?: throw ResException(R.string.error_parse_loader_data)

        val videoPageKey = "video_(id)/page"
        val notePageKey = "note_(id)/page"

        val videoInfoRes = when {
            loaderData.containsKey(videoPageKey) ->
                (loaderData[videoPageKey] as? JsonObject)?.get("videoInfoRes") as? JsonObject
            loaderData.containsKey(notePageKey) ->
                (loaderData[notePageKey] as? JsonObject)?.get("videoInfoRes") as? JsonObject
            else -> loaderData.values
                .mapNotNull { it as? JsonObject }
                .firstNotNullOfOrNull { it["videoInfoRes"] as? JsonObject }
                ?: throw ResException(R.string.error_parse_video_info)
        } ?: throw ResException(R.string.error_video_info_empty)

        val itemList = videoInfoRes["item_list"] as? JsonArray
            ?: throw ResException(R.string.error_item_list_empty)
        if (itemList.isEmpty()) throw ResException(R.string.error_item_list_empty)
        return itemList[0].jsonObject
    }

    private fun extractImageUrls(data: JsonObject): List<String> {
        val imagesArray = data["images"] as? JsonArray ?: return emptyList()
        if (imagesArray.isEmpty()) return emptyList()

        return imagesArray.mapNotNull { element ->
            val imgObj = element as? JsonObject ?: return@mapNotNull null
            val downloadList = (imgObj["download_url_list"] as? JsonArray)
                ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?.filter { it.isNotBlank() }
                .orEmpty()
            val urlList = (imgObj["url_list"] as? JsonArray)
                ?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?.filter { it.isNotBlank() }
                .orEmpty()

            val candidates = if (downloadList.isNotEmpty()) downloadList else urlList
            candidates.firstOrNull { !it.contains(".webp", ignoreCase = true) }
                ?: candidates.firstOrNull()
        }
    }

    private fun resolveRedirects(url: String, userAgent: String, maxHops: Int = 5): String {
        var current = url
        repeat(maxHops) {
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", userAgent)
                .build()
            val response = HttpClient.noRedirectInstance.newCall(request).execute()
            val location = response.use { it.header("Location") }
            if (location == null) return current
            current = location
        }
        return current
    }

    override suspend fun fetchFileSize(url: String, userAgent: String): Long {
        return HttpClient.fetchContentLength(url, userAgent)
    }
}

fun randomUserAgent(): String {
    val osVersions = listOf("15_0", "15_4", "16_0", "16_3", "16_6", "17_0", "17_1", "17_2", "17_3", "17_4", "17_5", "18_0")
    val safariVersions = listOf("604.1", "605.1.15")
    val chromeVersions = listOf("120.0.6099.119", "121.0.6167.178", "122.0.6261.89", "122.0.6261.105", "123.0.6312.58", "124.0.6367.54")
    val edgeVersions = listOf("121.0.2277.107", "122.0.2365.56", "122.0.2365.92", "123.0.2420.65")
    val firefoxVersions = listOf("121.0", "122.0", "123.0", "124.0")

    val os = "iPhone; CPU iPhone OS ${osVersions.random()} like Mac OS X"
    val webkit = "AppleWebKit/605.1.15 (KHTML, like Gecko)"

    return when ((0..3).random()) {
        0 -> "Mozilla/5.0 ($os) $webkit Version/${osVersions.random().replace('_', '.')} Mobile/15E148 Safari/${safariVersions.random()}"
        1 -> "Mozilla/5.0 ($os) $webkit CriOS/${chromeVersions.random()} Mobile/15E148 Safari/${safariVersions.random()}"
        2 -> "Mozilla/5.0 ($os) $webkit EdgiOS/${edgeVersions.random()} Version/17.0 Mobile/15E148 Safari/${safariVersions.random()}"
        else -> "Mozilla/5.0 ($os) $webkit FxiOS/${firefoxVersions.random()} Mobile/15E148 Safari/605.1.15"
    }
}
