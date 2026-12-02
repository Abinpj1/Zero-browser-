package com.abinpj1.zerobrowser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import java.util.concurrent.ConcurrentHashMap

class VideoSnifferManager {

    data class SniffedMedia(
        val url: String,
        val title: String,
        val typeLabel: String, // "HLS", "MP4", "DASH", "YT-MP4", "MKV", "WEBM"
        val referer: String,
        val cookie: String,
        val userAgent: String,
        val priority: Int = 50,
        val detectedAt: Long = System.currentTimeMillis()
    )

    private val tabMediaMap = ConcurrentHashMap<Long, MutableList<SniffedMedia>>()

    private val videoExtensions = listOf(".m3u8", ".mp4", ".mpd", ".webm", ".mkv", ".mov")
    private val streamPathKeywords = listOf(
        "/manifest", "/master", "/playlist", "/chunklist", "/index.m3u8",
        "/hls/", "/dash/", "mime=video", "format=m3u8", "type=m3u8"
    )
    private val videoMimeHints = listOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "video/mp4",
        "video/webm",
        "video/x-matroska",
        "application/dash+xml"
    )
    private val teaserHints = listOf(
        "teaser", "preview", "trailer", "promo", "intro", "preroll", "640x366", "426x240", "256x144"
    )

    fun inspectRequest(
        tabId: Long,
        pageTitle: String,
        pageUrl: String,
        defaultUserAgent: String,
        request: WebResourceRequest
    ): Boolean {
        val uri = request.url ?: return false
        val fullUrl = uri.toString()
        if (!fullUrl.startsWith("http")) return false

        val host = uri.host?.lowercase() ?: ""
        val lowerUrl = fullUrl.lowercase()
        val path = uri.path?.lowercase() ?: ""

        // Skip tiny HLS/DASH media chunks and subtitles
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".vtt") || path.endsWith(".srt")) {
            return false
        }

        // --- Special handling for YouTube googlevideo.com streams ---
        if (host.contains("googlevideo.com") && path.contains("videoplayback")) {
            val mime = uri.getQueryParameter("mime")?.lowercase() ?: ""
            if (!mime.startsWith("video/")) return false

            // Strip byte-range & playback-specific params so ExoPlayer/Downloader fetches the full video
            val cleanUriBuilder = uri.buildUpon().clearQuery()
            for (paramName in uri.queryParameterNames) {
                if (paramName !in setOf("range", "rn", "rbuf", "ump", "srfvp")) {
                    uri.getQueryParameters(paramName).forEach { v ->
                        cleanUriBuilder.appendQueryParameter(paramName, v)
                    }
                }
            }
            val cleanYtUrl = cleanUriBuilder.build().toString()
            val itag = uri.getQueryParameter("itag") ?: ""
            val quality = when (itag) {
                "18" -> "360p"
                "22" -> "720p"
                "137", "248", "399" -> "1080p"
                "136", "247", "398" -> "720p"
                "135", "244", "397" -> "480p"
                else -> "Stream"
            }
            val referer = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                ?.value ?: "https://m.youtube.com/"
            val ua = request.requestHeaders?.entries
                ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                ?.value ?: defaultUserAgent

            return addOrUpdateMedia(
                tabId = tabId,
                url = cleanYtUrl,
                title = "${pageTitle.ifBlank { "YouTube Video" }} ($quality • MP4)",
                typeLabel = if (itag in setOf("18", "22")) "MP4" else "YT-VIDEO",
                referer = referer,
                cookie = safeGetCookie(cleanYtUrl, pageUrl),
                userAgent = ua,
                priority = if (itag in setOf("22", "18")) 95 else 75
            )
        }

        val acceptHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase() ?: ""

        val matchedExt = videoExtensions.firstOrNull { ext ->
            path.endsWith(ext) || lowerUrl.contains("$ext?") || lowerUrl.contains("$ext&")
        }
        val matchedKeyword = streamPathKeywords.firstOrNull { lowerUrl.contains(it) }
        val matchedMime = videoMimeHints.firstOrNull { acceptHeader.contains(it) }

        if (matchedExt == null && matchedKeyword == null && matchedMime == null) return false

        val typeLabel = when {
            lowerUrl.contains(".m3u8") || lowerUrl.contains("m3u8") || acceptHeader.contains("mpegurl") -> "HLS"
            lowerUrl.contains(".mpd") || lowerUrl.contains("/dash/") || acceptHeader.contains("dash+xml") -> "DASH"
            lowerUrl.contains(".mkv") -> "MKV"
            lowerUrl.contains(".webm") -> "WEBM"
            else -> "MP4"
        }

        val referer = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value
            ?: pageUrl

        val ua = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?: defaultUserAgent

        val isTeaser = teaserHints.any { lowerUrl.contains(it) }
        val priority = when {
            isTeaser -> 10
            typeLabel == "HLS" || typeLabel == "DASH" -> 90
            else -> 65
        }

        val baseTitle = buildTitle(pageTitle, uri, typeLabel)
        val finalTitle = if (isTeaser) "[Preview Clip] $baseTitle" else baseTitle

        return addOrUpdateMedia(
            tabId = tabId,
            url = fullUrl,
            title = finalTitle,
            typeLabel = typeLabel,
            referer = referer,
            cookie = safeGetCookie(fullUrl, pageUrl),
            userAgent = ua,
            priority = priority
        )
    }

    // Called from JS hook inside iframes/pages when fetch/XHR/video.src loads a stream
    fun reportFromJs(
        tabId: Long,
        pageTitle: String,
        frameUrl: String,
        rawMediaUrl: String,
        defaultUserAgent: String
    ): Boolean {
        if (!rawMediaUrl.startsWith("http")) return false
        val lower = rawMediaUrl.lowercase()
        if (lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.endsWith(".vtt")) return false

        val uri = try { Uri.parse(rawMediaUrl) } catch (_: Exception) { return false }
        val typeLabel = when {
            lower.contains(".m3u8") || lower.contains("m3u8") -> "HLS"
            lower.contains(".mpd") -> "DASH"
            lower.contains(".mkv") -> "MKV"
            lower.contains(".webm") -> "WEBM"
            else -> "MP4"
        }
        val isTeaser = teaserHints.any { lower.contains(it) }
        val priority = if (isTeaser) 10 else if (typeLabel == "HLS") 92 else 70
        val title = buildTitle(pageTitle, uri, typeLabel)

        return addOrUpdateMedia(
            tabId = tabId,
            url = rawMediaUrl,
            title = if (isTeaser) "[Preview Clip] $title" else title,
            typeLabel = typeLabel,
            referer = frameUrl,
            cookie = safeGetCookie(rawMediaUrl, frameUrl),
            userAgent = defaultUserAgent,
            priority = priority
        )
    }

    private fun addOrUpdateMedia(
        tabId: Long,
        url: String,
        title: String,
        typeLabel: String,
        referer: String,
        cookie: String,
        userAgent: String,
        priority: Int
    ): Boolean {
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            if (list.any { it.url == url }) return false
            list.add(
                SniffedMedia(
                    url = url,
                    title = title,
                    typeLabel = typeLabel,
                    referer = referer,
                    cookie = cookie,
                    userAgent = userAgent,
                    priority = priority
                )
            )
            // Keep highest-priority full streams at the top and preview/teaser clips at the bottom
            list.sortWith(compareByDescending<SniffedMedia> { it.priority }.thenByDescending { it.detectedAt })
            if (list.size > 20) {
                list.removeAt(list.lastIndex)
            }
        }
        return true
    }

    fun getMediaForTab(tabId: Long): List<SniffedMedia> {
        val list = tabMediaMap[tabId] ?: return emptyList()
        synchronized(list) {
            return list.toList()
        }
    }

    fun clearTab(tabId: Long) {
        tabMediaMap.remove(tabId)
    }

    private fun safeGetCookie(url1: String, url2: String): String {
        return try {
            CookieManager.getInstance().getCookie(url1)
                ?: CookieManager.getInstance().getCookie(url2)
                ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildTitle(pageTitle: String, uri: Uri, typeLabel: String): String {
        val lastSeg = uri.lastPathSegment?.substringBefore("?")?.trim().orEmpty()
        val baseTitle = pageTitle.trim().takeIf { it.isNotEmpty() && it != "Home" }
            ?: lastSeg.takeIf { it.isNotEmpty() }
            ?: (uri.host?.removePrefix("www.") ?: "Stream")
        val qualityHint = Regex("(2160p|4k|1440p|1080p|720p|480p|360p)", RegexOption.IGNORE_CASE)
            .find(uri.toString())?.value?.uppercase()
        return if (qualityHint != null && !baseTitle.contains(qualityHint, ignoreCase = true)) {
            "$baseTitle ($qualityHint • $typeLabel)"
        } else {
            "$baseTitle ($typeLabel)"
        }
    }
}
