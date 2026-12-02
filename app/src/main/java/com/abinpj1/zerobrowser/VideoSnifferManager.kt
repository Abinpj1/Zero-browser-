package com.abinpj1.zerobrowser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class VideoSnifferManager {

    data class SniffedMedia(
        val url: String,
        val title: String,
        val typeLabel: String, // "HLS", "MP4", "DASH", "MKV", "WEBM"
        val qualityLabel: String = "",
        val sizeBytes: Long = -1L,
        val referer: String,
        val origin: String,
        val cookie: String,
        val userAgent: String,
        val priority: Int = 50,
        val detectedAt: Long = System.currentTimeMillis()
    )

    companion object {
        // Reject standalone video files smaller than 25 MB (drops ads, teasers & decoys)
        private const val MIN_DIRECT_VIDEO_BYTES = 25L * 1024L * 1024L
        // Reject HLS streams shorter than 60 seconds (drops pre-roll video ads)
        private const val MIN_HLS_DURATION_SECONDS = 60.0
    }

    private val tabMediaMap = ConcurrentHashMap<Long, MutableList<SniffedMedia>>()
    private val inspectedUrlsPerTab = ConcurrentHashMap<Long, MutableSet<String>>()
    private val probeExecutor = Executors.newFixedThreadPool(4)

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
    private val adUrlBlacklist = listOf(
        "doubleclick", "googlesyndication", "adsystem", "adserver", "preroll",
        "vast", "vmap", "teaser", "promo", "trailer", "640x366", "426x240", "256x144"
    )

    fun inspectRequest(
        tabId: Long,
        pageTitle: String,
        pageUrl: String,
        defaultUserAgent: String,
        request: WebResourceRequest,
        onMediaAdded: () -> Unit
    ) {
        val uri = request.url ?: return
        val fullUrl = uri.toString()
        if (!fullUrl.startsWith("http")) return

        val host = uri.host?.lowercase() ?: ""
        val lowerUrl = fullUrl.lowercase()
        val path = uri.path?.lowercase() ?: ""

        // 1. Always ignore tiny media segments, subtitles, and raw YouTube DASH chunks
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".vtt") || path.endsWith(".srt")) return
        if (host.contains("googlevideo.com") || host.contains("youtube.com") || host.contains("youtu.be")) return
        if (adUrlBlacklist.any { lowerUrl.contains(it) }) return

        val acceptHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase() ?: ""

        val matchedExt = videoExtensions.firstOrNull { ext ->
            path.endsWith(ext) || lowerUrl.contains("$ext?") || lowerUrl.contains("$ext&")
        }
        val matchedKeyword = streamPathKeywords.firstOrNull { lowerUrl.contains(it) }
        val matchedMime = videoMimeHints.firstOrNull { acceptHeader.contains(it) }

        if (matchedExt == null && matchedKeyword == null && matchedMime == null) return

        val seenSet = inspectedUrlsPerTab.getOrPut(tabId) { ConcurrentHashMap.newKeySet() }
        if (!seenSet.add(fullUrl)) return

        val referer = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: pageUrl

        val origin = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Origin", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: extractOrigin(referer)

        val ua = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: defaultUserAgent

        val cookie = safeGetCookie(fullUrl, pageUrl)
        val isLikelyPlaylist = lowerUrl.contains(".m3u8") || lowerUrl.contains("m3u8") ||
            acceptHeader.contains("mpegurl") || lowerUrl.contains(".mpd") || acceptHeader.contains("dash+xml")

        probeExecutor.execute {
            if (isLikelyPlaylist || lowerUrl.contains("/manifest") || lowerUrl.contains("/master") || lowerUrl.contains("/playlist")) {
                probeAndAddPlaylist(tabId, pageTitle, fullUrl, referer, origin, cookie, ua, onMediaAdded)
            } else {
                probeAndAddDirectFile(tabId, pageTitle, fullUrl, referer, origin, cookie, ua, onMediaAdded)
            }
        }
    }

    // Called by JS hook inside pages & player iframes for fetch/XHR/video.src URLs
    fun reportFromJs(
        tabId: Long,
        pageTitle: String,
        frameUrl: String,
        rawMediaUrl: String,
        defaultUserAgent: String,
        onMediaAdded: () -> Unit
    ) {
        if (!rawMediaUrl.startsWith("http")) return
        val lower = rawMediaUrl.lowercase()
        if (lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.endsWith(".vtt")) return
        if (lower.contains("googlevideo.com") || lower.contains("youtube.com")) return
        if (adUrlBlacklist.any { lower.contains(it) }) return

        val seenSet = inspectedUrlsPerTab.getOrPut(tabId) { ConcurrentHashMap.newKeySet() }
        if (!seenSet.add(rawMediaUrl)) return

        val origin = extractOrigin(frameUrl)
        val cookie = safeGetCookie(rawMediaUrl, frameUrl)

        probeExecutor.execute {
            if (lower.contains(".m3u8") || lower.contains("m3u8") || lower.contains(".mpd") ||
                lower.contains("/manifest") || lower.contains("/master") || lower.contains("/playlist")) {
                probeAndAddPlaylist(tabId, pageTitle, rawMediaUrl, frameUrl, origin, cookie, defaultUserAgent, onMediaAdded)
            } else {
                probeAndAddDirectFile(tabId, pageTitle, rawMediaUrl, frameUrl, origin, cookie, defaultUserAgent, onMediaAdded)
            }
        }
    }

    // Parses YouTube's ytInitialPlayerResponse JSON for real playable progressive formats
    fun reportYouTubePlayerJson(
        tabId: Long,
        pageTitle: String,
        pageUrl: String,
        playerJsonRaw: String,
        defaultUserAgent: String,
        onMediaAdded: () -> Unit
    ) {
        if (playerJsonRaw.isBlank() || playerJsonRaw == "null") return
        try {
            val root = JSONObject(playerJsonRaw)
            val videoDetails = root.optJSONObject("videoDetails")
            if (videoDetails?.optBoolean("isLiveContent", false) == true) return
            val title = videoDetails?.optString("title")?.takeIf { it.isNotBlank() } ?: pageTitle

            val streamingData = root.optJSONObject("streamingData") ?: return
            val formats = streamingData.optJSONArray("formats") ?: return
            val cookie = safeGetCookie("https://www.youtube.com", pageUrl)
            var addedAny = false

            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val streamUrl = f.optString("url", "")
                if (!streamUrl.startsWith("http")) continue
                val mime = f.optString("mimeType", "")
                if (!mime.startsWith("video/")) continue

                val qualityLabel = f.optString("qualityLabel", "").ifBlank {
                    val h = f.optInt("height", 0)
                    if (h > 0) "${h}p" else "MP4"
                }
                val contentLen = f.optString("contentLength", "-1").toLongOrNull() ?: -1L
                val sizeTag = if (contentLen > 0) " • ${formatSize(contentLen)}" else ""
                val priority = when {
                    qualityLabel.contains("1080") -> 100
                    qualityLabel.contains("720") -> 95
                    qualityLabel.contains("480") -> 85
                    else -> 75
                }

                val added = addCleanMedia(
                    tabId = tabId,
                    media = SniffedMedia(
                        url = streamUrl,
                        title = "$title ($qualityLabel$sizeTag)",
                        typeLabel = "MP4",
                        qualityLabel = qualityLabel,
                        sizeBytes = contentLen,
                        referer = "https://m.youtube.com/",
                        origin = "https://m.youtube.com",
                        cookie = cookie,
                        userAgent = defaultUserAgent,
                        priority = priority
                    )
                )
                if (added) addedAny = true
            }
            if (addedAny) onMediaAdded()
        } catch (_: Exception) {
        }
    }

    private fun probeAndAddDirectFile(
        tabId: Long,
        pageTitle: String,
        urlStr: String,
        referer: String,
        origin: String,
        cookie: String,
        ua: String,
        onMediaAdded: () -> Unit
    ) {
        try {
            val conn = openConnection(urlStr, referer, origin, cookie, ua)
            conn.requestMethod = "GET"
            conn.setRequestProperty("Range", "bytes=0-1")
            val code = conn.responseCode
            if (code !in 200..299 && code != 206) {
                conn.disconnect()
                return
            }

            val contentType = conn.contentType?.lowercase() ?: ""
            // If server actually returned an HLS playlist under an extensionless URL, handle as HLS
            if (contentType.contains("mpegurl") || contentType.contains("x-mpegurl")) {
                conn.disconnect()
                probeAndAddPlaylist(tabId, pageTitle, urlStr, referer, origin, cookie, ua, onMediaAdded)
                return
            }

            var totalBytes = -1L
            val contentRange = conn.getHeaderField("Content-Range") // e.g., "bytes 0-1/154829104"
            if (!contentRange.isNullOrBlank() && contentRange.contains("/")) {
                totalBytes = contentRange.substringAfterLast("/").trim().toLongOrNull() ?: -1L
            }
            if (totalBytes <= 0L) {
                totalBytes = conn.contentLengthLong
            }
            conn.disconnect()

            // Filter out small ad/teaser clips (< 25 MB)
            if (totalBytes in 1 until MIN_DIRECT_VIDEO_BYTES) return

            val uri = Uri.parse(urlStr)
            val extLabel = when {
                urlStr.contains(".mkv", true) -> "MKV"
                urlStr.contains(".webm", true) -> "WEBM"
                else -> "MP4"
            }
            val quality = extractQualityHint(urlStr)
            val sizeTag = if (totalBytes > 0) " • ${formatSize(totalBytes)}" else ""
            val qTag = if (quality.isNotEmpty()) "$quality • " else ""
            val cleanBase = cleanPageTitle(pageTitle, uri)

            val added = addCleanMedia(
                tabId = tabId,
                media = SniffedMedia(
                    url = urlStr,
                    title = "$cleanBase ($qTag$extLabel$sizeTag)",
                    typeLabel = extLabel,
                    qualityLabel = quality,
                    sizeBytes = totalBytes,
                    referer = referer,
                    origin = origin,
                    cookie = cookie,
                    userAgent = ua,
                    priority = if (totalBytes >= 80L * 1024L * 1024L) 90 else 75
                )
            )
            if (added) onMediaAdded()
        } catch (_: Exception) {
        }
    }

    private fun probeAndAddPlaylist(
        tabId: Long,
        pageTitle: String,
        urlStr: String,
        referer: String,
        origin: String,
        cookie: String,
        ua: String,
        onMediaAdded: () -> Unit
    ) {
        try {
            val conn = openConnection(urlStr, referer, origin, cookie, ua)
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            if (!body.contains("#EXTM3U") && !body.contains("<MPD")) return

            val uri = Uri.parse(urlStr)
            val cleanBase = cleanPageTitle(pageTitle, uri)

            // Case A: Master HLS Playlist with multiple quality variants (#EXT-X-STREAM-INF)
            if (body.contains("#EXT-X-STREAM-INF")) {
                val lines = body.lines()
                val baseUrl = URL(urlStr)
                var addedAnyVariant = false

                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-STREAM-INF")) {
                        val nextLine = lines.getOrNull(i + 1)?.trim().orEmpty()
                        if (nextLine.isEmpty() || nextLine.startsWith("#")) continue

                        val variantUrl = URL(baseUrl, nextLine).toString()
                        val resMatch = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
                        val bwMatch = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        val quality = when {
                            resMatch != null -> "${resMatch}p"
                            bwMatch > 3_500_000L -> "1080p"
                            bwMatch > 1_500_000L -> "720p"
                            bwMatch > 700_000L -> "480p"
                            else -> "360p"
                        }
                        val priority = when {
                            quality.contains("1080") -> 98
                            quality.contains("720") -> 94
                            quality.contains("480") -> 86
                            else -> 78
                        }

                        // Verify variant playlist duration >= 60s so ad master playlists are skipped
                        val durationSec = fetchHlsDurationSeconds(variantUrl, referer, origin, cookie, ua)
                        if (durationSec in 0.1..MIN_HLS_DURATION_SECONDS) continue

                        val added = addCleanMedia(
                            tabId = tabId,
                            media = SniffedMedia(
                                url = variantUrl,
                                title = "$cleanBase ($quality • HLS)",
                                typeLabel = "HLS",
                                qualityLabel = quality,
                                referer = referer,
                                origin = origin,
                                cookie = cookie,
                                userAgent = ua,
                                priority = priority
                            )
                        )
                        if (added) addedAnyVariant = true
                    }
                }
                if (addedAnyVariant) onMediaAdded()
                return
            }

            // Case B: Single Media HLS Playlist (#EXTINF) -> Check duration >= 60s
            val durationSec = parseHlsDurationFromText(body)
            if (durationSec in 0.1..MIN_HLS_DURATION_SECONDS) return

            val quality = extractQualityHint(urlStr)
            val qTag = if (quality.isNotEmpty()) "$quality • " else ""
            val type = if (body.contains("<MPD")) "DASH" else "HLS"

            val added = addCleanMedia(
                tabId = tabId,
                media = SniffedMedia(
                    url = urlStr,
                    title = "$cleanBase ($qTag$type)",
                    typeLabel = type,
                    qualityLabel = quality,
                    referer = referer,
                    origin = origin,
                    cookie = cookie,
                    userAgent = ua,
                    priority = 88
                )
            )
            if (added) onMediaAdded()
        } catch (_: Exception) {
        }
    }

    private fun fetchHlsDurationSeconds(
        playlistUrl: String,
        referer: String,
        origin: String,
        cookie: String,
        ua: String
    ): Double {
        return try {
            val conn = openConnection(playlistUrl, referer, origin, cookie, ua)
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            parseHlsDurationFromText(text)
        } catch (_: Exception) {
            -1.0
        }
    }

    private fun parseHlsDurationFromText(m3u8Text: String): Double {
        var total = 0.0
        Regex("#EXTINF:([0-9.]+)").findAll(m3u8Text).forEach { m ->
            total += m.groupValues[1].toDoubleOrNull() ?: 0.0
        }
        return total
    }

    private fun openConnection(
        urlStr: String,
        referer: String,
        origin: String,
        cookie: String,
        ua: String
    ): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 12000
        conn.instanceFollowRedirects = true
        if (ua.isNotBlank()) conn.setRequestProperty("User-Agent", ua)
        if (referer.isNotBlank()) conn.setRequestProperty("Referer", referer)
        if (origin.isNotBlank()) conn.setRequestProperty("Origin", origin)
        if (cookie.isNotBlank()) conn.setRequestProperty("Cookie", cookie)
        return conn
    }

    private fun addCleanMedia(tabId: Long, media: SniffedMedia): Boolean {
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            if (list.any { it.url == media.url || (it.title == media.title && it.qualityLabel == media.qualityLabel) }) {
                return false
            }
            list.add(media)
            list.sortWith(compareByDescending<SniffedMedia> { it.priority }.thenByDescending { it.detectedAt })
            if (list.size > 12) {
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
        inspectedUrlsPerTab.remove(tabId)
    }

    private fun extractOrigin(urlStr: String): String {
        return try {
            val u = Uri.parse(urlStr)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractQualityHint(urlStr: String): String {
        return Regex("(2160p|4k|1440p|1080p|720p|480p|360p)", RegexOption.IGNORE_CASE)
            .find(urlStr)?.value?.lowercase()?.replace("4k", "2160p") ?: ""
    }

    private fun cleanPageTitle(pageTitle: String, uri: Uri): String {
        val raw = pageTitle.trim()
        return if (raw.isNotEmpty() && raw != "Home" && !raw.startsWith("http")) {
            raw.take(46)
        } else {
            uri.host?.removePrefix("www.") ?: "Video"
        }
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

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format(Locale.US, "%.2f GB", mb / 1024.0)
        else String.format(Locale.US, "%.0f MB", mb)
    }
}
