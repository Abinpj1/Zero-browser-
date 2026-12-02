package com.abinpj1.zerobrowser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import java.util.concurrent.ConcurrentHashMap

class VideoSnifferManager {

    data class SniffedMedia(
        val url: String,
        val title: String,
        val typeLabel: String, // "HLS", "MP4", "DASH", "MKV", "WEBM"
        val referer: String,
        val cookie: String,
        val userAgent: String,
        val detectedAt: Long = System.currentTimeMillis()
    )

    private val tabMediaMap = ConcurrentHashMap<Long, MutableList<SniffedMedia>>()

    private val videoExtensions = listOf(".m3u8", ".mp4", ".mpd", ".webm", ".mkv", ".mov")
    private val videoMimeHints = listOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "video/mp4",
        "video/webm",
        "video/x-matroska",
        "application/dash+xml"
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

        val lowerUrl = fullUrl.lowercase()
        val path = uri.path?.lowercase() ?: ""
        val acceptHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase() ?: ""

        // Skip tiny HLS .ts/.m4s segments and ad trackers
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".vtt") || path.endsWith(".srt")) {
            return false
        }

        val matchedExt = videoExtensions.firstOrNull { ext ->
            path.endsWith(ext) || lowerUrl.contains("$ext?") || lowerUrl.contains("$ext&")
        }
        val matchedMime = videoMimeHints.firstOrNull { acceptHeader.contains(it) }

        if (matchedExt == null && matchedMime == null) return false

        val typeLabel = when {
            lowerUrl.contains(".m3u8") || acceptHeader.contains("mpegurl") -> "HLS"
            lowerUrl.contains(".mpd") || acceptHeader.contains("dash+xml") -> "DASH"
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

        val cookie = try {
            CookieManager.getInstance().getCookie(fullUrl)
                ?: CookieManager.getInstance().getCookie(pageUrl)
                ?: ""
        } catch (_: Exception) {
            ""
        }

        val cleanTitle = buildTitle(pageTitle, uri, typeLabel)
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }

        synchronized(list) {
            if (list.any { it.url == fullUrl }) return false
            list.add(
                0,
                SniffedMedia(
                    url = fullUrl,
                    title = cleanTitle,
                    typeLabel = typeLabel,
                    referer = referer,
                    cookie = cookie,
                    userAgent = ua
                )
            )
            if (list.size > 15) {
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
