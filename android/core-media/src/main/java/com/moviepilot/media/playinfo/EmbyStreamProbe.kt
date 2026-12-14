package com.moviepilot.media.playinfo

import android.util.Log
import com.moviepilot.media.MediaPlaybackRequest
import com.moviepilot.media.PlaybackHttpDataSource
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Emby / Jellyfin 静态流信息：原生内核拿不到 DV Profile、HDR10+、位深、声道布局，
 * 这里直连服务器的 PlaybackInfo 补一次，失败就返回 null，面板对应行继续显示占位符。
 *
 * 只在面板首次打开时拉取，并按 服务器+条目+媒体源 缓存，避免每次打开都打服务器。
 */
/** 单个音轨的静态信息，用于多音轨时按当前播放轨匹配位深。 */
data class EmbyAudioStream(
    val language: String? = null,
    val title: String? = null,
    val codec: String? = null,
    val channels: Int? = null,
    val channelLayout: String? = null,
    val bitDepth: Int? = null,
    val spatialFormat: String? = null,
)

/** 媒体源静态流信息汇总：原生内核缺失的 HDR / 容器 / 位深等字段。 */
data class EmbyStreamInfo(
    val container: String? = null,
    val videoRangeType: String? = null,
    val dvProfile: Int? = null,
    val dvLevel: Int? = null,
    val hdr10Plus: Boolean = false,
    val videoBitDepth: Int? = null,
    val videoBitRate: Long? = null,
    val frameRate: Double? = null,
    val colorTransfer: String? = null,
    val colorPrimaries: String? = null,
    val channelLayout: String? = null,
    val audioBitDepth: Int? = null,
    val audioSpatialFormat: String? = null,
    /** 该媒体源的全部音轨，面板按当前播放轨匹配，多音轨时不会取错位深。 */
    val audioStreams: List<EmbyAudioStream> = emptyList(),
)

private val embyInfoCache = ConcurrentHashMap<String, EmbyStreamInfo>()

/** 取当前条目的 Emby 静态流信息；非 Emby/Jellyfin、缺条目 id 或请求失败时返回 null。 */
suspend fun fetchEmbyStreamInfo(request: MediaPlaybackRequest): EmbyStreamInfo? {
    if (request.server.isBlank() || request.itemId.isBlank()) return null
    val serverType = request.serverType.lowercase()
    if (serverType.isNotBlank() && serverType !in setOf("emby", "jellyfin")) return null
    val cacheKey = "${request.server}|${request.itemId}|${request.mediaSourceId}"
    embyInfoCache[cacheKey]?.let { return it }
    return withContext(Dispatchers.IO) {
        val info = runCatching { probe(request) }.getOrNull()
        Log.i(
            "PlaybackInfo",
            "probe item=${request.itemId} serverType=${request.serverType} ok=${info != null} " +
                "audioBitDepth=${info?.audioBitDepth} audioStreams=${info?.audioStreams?.size}",
        )
        if (info != null) embyInfoCache[cacheKey] = info
        info
    }
}

/** 依次尝试直连、`/emby` 前缀与反向代理根路径读取 PlaybackInfo。 */
private fun probe(request: MediaPlaybackRequest): EmbyStreamInfo? {
    val uri = runCatching { java.net.URI(request.url) }.getOrNull() ?: return null
    val origin = buildString {
        append(uri.scheme ?: "http")
        append("://")
        append(uri.rawAuthority.orEmpty())
    }
    if (origin.endsWith("://")) return null
    val contentPath = uri.path.orEmpty()
    val marker = listOf("/Videos/", "/Items/")
        .map { contentPath.indexOf(it, ignoreCase = true) }
        .filter { it > 0 }
        .minOrNull()
    val prefix = if (marker != null) contentPath.substring(0, marker) else ""
    val bases = listOf(origin + prefix, "$origin/emby", origin).distinct()
    for (base in bases) {
        val targetUrl = "$base/Items/${request.itemId}/PlaybackInfo"
        // 按目标 origin 选头并逐跳重新校验，跨源跳转不会带上服务端凭据。
        val json = fetchProbeJson(request, targetUrl) ?: continue
        val source = pickSource(json, request.mediaSourceId) ?: continue
        return parseSource(source)
    }
    return null
}

/**
 * 按经过验证的目标 origin 选择探测请求头：
 * - 同源凭据（Bearer / Cookie 等）只发往 `originUrl`（MoviePilot 服务）；
 * - 流式令牌只发往流地址 `url` 的 origin；
 * - `originUrl` 缺失时直接剥离敏感头，保证外部直连站点拿不到服务端凭据。
 */
internal fun probeHeadersFor(request: MediaPlaybackRequest, targetUrl: String): Map<String, String> {
    // 基础头与同源凭据合并后再按目标 origin 过滤，保留 User-Agent 等非敏感头。
    val routeHeaders = request.headers + request.sameOriginHeaders
    val safeRouteHeaders = request.originUrl.takeIf { it.isNotBlank() }?.let { origin ->
        PlaybackHttpDataSource.filterHeadersForTarget(origin, targetUrl, routeHeaders)
    } ?: PlaybackHttpDataSource.stripAllSensitiveHeaders(routeHeaders)
    val safeStreamHeaders = PlaybackHttpDataSource.filterHeadersForTarget(
        request.url,
        targetUrl,
        request.streamHeaders,
    )
    return safeRouteHeaders + safeStreamHeaders
}

/** 按 mediaSourceId 选中媒体源；缺失时退回第一条。 */
private fun pickSource(json: JSONObject, mediaSourceId: String): JSONObject? {
    val sources = json.optJSONArray("MediaSources") ?: return null
    val items = (0 until sources.length()).mapNotNull { sources.optJSONObject(it) }
    if (items.isEmpty()) return null
    return items.firstOrNull { it.optString("Id") == mediaSourceId } ?: items.first()
}

/** 解析媒体源：视频取第一条，音频保留全部供按当前播放轨匹配。 */
private fun parseSource(source: JSONObject): EmbyStreamInfo {
    val streams = source.optJSONArray("MediaStreams") ?: return EmbyStreamInfo()
    val objects = (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }
    val video = objects.firstOrNull { it.optString("Type").equals("Video", ignoreCase = true) }
    val audios = objects.filter { it.optString("Type").equals("Audio", ignoreCase = true) }
    val audio = audios.firstOrNull()
    val audioStreams = audios.map { stream ->
        EmbyAudioStream(
            language = stream.optString("Language").takeIf { it.isNotBlank() && !it.equals("und", ignoreCase = true) },
            title = stream.optString("DisplayTitle").takeIf { it.isNotBlank() }
                ?: stream.optString("Title").takeIf { it.isNotBlank() },
            codec = stream.optString("Codec").takeIf { it.isNotBlank() },
            channels = stream.optInt("Channels", 0).takeIf { it > 0 },
            channelLayout = stream.optString("ChannelLayout").takeIf { it.isNotBlank() },
            bitDepth = stream.optInt("BitDepth", 0).takeIf { it > 0 },
            spatialFormat = stream.optString("AudioSpatialFormat").takeIf {
                it.isNotBlank() && !it.equals("None", ignoreCase = true)
            },
        )
    }
    if (audios.isNotEmpty()) {
        Log.i(
            "PlaybackInfo",
            "emby audio streams=" + audioStreams.joinToString("; ") {
                "lang=${it.language} title=${it.title} ch=${it.channels} " +
                    "layout=${it.channelLayout} bit=${it.bitDepth} codec=${it.codec}"
            },
        )
    }
    return EmbyStreamInfo(
        container = source.optString("Container").takeIf { it.isNotBlank() },
        videoRangeType = video?.optString("VideoRangeType")?.takeIf { it.isNotBlank() }
            ?: video?.optString("VideoRange")?.takeIf { it.isNotBlank() },
        dvProfile = video?.optInt("DvProfile", 0)?.takeIf { it > 0 },
        dvLevel = video?.optInt("DvLevel", 0)?.takeIf { it > 0 },
        hdr10Plus = video?.optBoolean("Hdr10PlusPresentFlag", false) == true,
        videoBitDepth = video?.optInt("BitDepth", 0)?.takeIf { it > 0 },
        videoBitRate = video?.optLong("BitRate", 0L)?.takeIf { it > 0 },
        frameRate = video?.optDouble("AverageFrameRate", 0.0)?.takeIf { it > 0 }
            ?: video?.optDouble("RealFrameRate", 0.0)?.takeIf { it > 0 },
        colorTransfer = video?.optString("ColorTransfer")?.takeIf { it.isNotBlank() },
        colorPrimaries = video?.optString("ColorPrimaries")?.takeIf { it.isNotBlank() },
        channelLayout = audio?.optString("ChannelLayout")?.takeIf { it.isNotBlank() },
        audioBitDepth = audio?.optInt("BitDepth", 0)?.takeIf { it > 0 },
        audioSpatialFormat = audio?.optString("AudioSpatialFormat")?.takeIf {
            it.isNotBlank() && !it.equals("None", ignoreCase = true)
        },
        audioStreams = audioStreams,
    )
}

/** 日志用脱敏地址：仅保留 `scheme://host[:port]/path`，丢弃 userinfo、query 与 fragment。 */
internal fun redactUrlForLog(url: String): String {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return "<invalid-url>"
    val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: "http"
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return "<invalid-url>"
    val port = if (uri.port > 0) ":${uri.port}" else ""
    return "$scheme://$host$port${uri.path.orEmpty()}"
}

/** 单次请求结果；`location` 非空表示服务端要求跳转，调用方需按新目标重新选头。 */
private data class ProbeHttpResult(
    val code: Int,
    val body: String?,
    val location: String?,
)

/**
 * 探测接口 GET JSON，逐跳处理重定向：
 * 关闭 `HttpURLConnection` 的自动重定向，每个 `Location` 都重新用 [probeHeadersFor]
 * 按新目标 origin 选头，保证跨源跳转不会带上同源凭据。
 */
internal fun fetchProbeJson(request: MediaPlaybackRequest, url: String): JSONObject? {
    var currentUrl = url
    var hops = 0
    while (true) {
        // 每一跳都重新计算请求头，跨源跳转时敏感头会被自动剥离。
        val result = httpGetOnce(currentUrl, probeHeadersFor(request, currentUrl))
        if (result == null) {
            Log.i("PlaybackInfo", "probe failed ${redactUrlForLog(currentUrl)}")
            return null
        }
        if (result.code in 200..299) {
            return runCatching { JSONObject(result.body.orEmpty()) }.getOrNull()
        }
        val location = result.location
        if (result.code !in 300..399 || location.isNullOrBlank()) {
            Log.i("PlaybackInfo", "probe http=${result.code} ${redactUrlForLog(currentUrl)}")
            return null
        }
        if (hops >= MAX_PROBE_REDIRECTS) {
            Log.i("PlaybackInfo", "probe redirect too many ${redactUrlForLog(currentUrl)}")
            return null
        }
        val nextUrl = runCatching { URL(URL(currentUrl), location).toString() }.getOrNull()
        if (nextUrl.isNullOrBlank()) {
            Log.i("PlaybackInfo", "probe bad redirect ${redactUrlForLog(currentUrl)}")
            return null
        }
        currentUrl = nextUrl
        hops++
    }
}

/** 探测允许的最大重定向跳数，避免异常服务端造成无限跳转。 */
private const val MAX_PROBE_REDIRECTS = 5

/** 单次 GET，不跟随重定向；3xx 时返回 `Location` 交给调用方按目标 origin 重新选头。 */
private fun httpGetOnce(url: String, headers: Map<String, String>): ProbeHttpResult? {
    val connection = runCatching { URL(url).openConnection() as HttpURLConnection }.getOrNull() ?: return null
    return try {
        connection.requestMethod = "GET"
        connection.connectTimeout = 4_000
        connection.readTimeout = 6_000
        // 关闭自动重定向：跳转后的目标必须重新校验 origin，不能沿用首跳的请求头。
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        headers.forEach { (key, value) -> runCatching { connection.setRequestProperty(key, value) } }
        val code = connection.responseCode
        val location = connection.getHeaderField("Location")
        val stream = if (code in 200..299) connection.inputStream else null
        ProbeHttpResult(
            code = code,
            body = stream?.bufferedReader()?.use { it.readText() },
            location = location,
        )
    } catch (_: Exception) {
        null
    } finally {
        connection.disconnect()
    }
}
