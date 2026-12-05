package com.abinpj1.zerobrowser

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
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
        val detectedAt: Long = System.currentTimeMillis(),
        val durationSec: Int = -1,
        val audioUrl: String = "",   // separate audio playlist that belongs to this video (if any)
        val masterUrl: String = "",  // the master playlist this quality came from (if any)
        val isLive: Boolean = false,
        val variants: List<SniffedMedia> = emptyList() // other qualities of this same video
    )

    private val tabMediaMap = ConcurrentHashMap<Long, MutableList<SniffedMedia>>()
    private val seenUrlsPerTab = ConcurrentHashMap<Long, MutableSet<String>>()
    private val probeExecutor = Executors.newFixedThreadPool(6)

    private val videoExtensions = listOf(".m3u8", ".mp4", ".mpd", ".webm", ".mkv", ".mov")
    private val streamPathKeywords = listOf(
        "/manifest", "/master", "/playlist", "/chunklist", "/index.m3u8",
        "/hls/", "/dash/", "mime=video", "format=m3u8", "type=m3u8"
    )
    private val staticAssetExtensions = listOf(
        ".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2",
        ".ttf", ".otf", ".json", ".html", ".htm", ".pdf", ".zip", ".apk", ".mp3", ".aac", ".m4a", ".ogg", ".wav"
    )
    private val videoMimeHints = listOf(
        "application/vnd.apple.mpegurl",
        "application/x-mpegurl",
        "video/mp4",
        "video/webm",
        "video/x-matroska",
        "application/dash+xml"
    )
    // Hosts that only ever serve adverts
    private val adHostParts = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice.google", "imasdk",
        "adsystem", "adnxs", "adsrvr", "moatads", "scorecardresearch", "taboola", "outbrain",
        "popads", "exoclick", "juicyads", "trafficjunky", "propellerads", "adserver", "adtech",
        "pubmatic", "rubiconproject", "openx.net", "criteo", "smaato", "spotx", "springserve",
        "freewheel", "jwpltx"
    )

    // Whole-word markers inside the path / query of a link (so "uploads" or "shadow" never match)
    private val adTokenRegex = Regex("(^|[/_.=?&-])(vast|vmap|preroll|midroll|postroll|adtag|adbreak|adunit|ads)([/_.=?&-]|$)")
    private val decoyTokenRegex = Regex("(^|[/_.=?&-])(trailer|teaser|promo|sample)([/_.=?&-]|$)")

    private fun hostAndRest(lowerUrl: String): Pair<String, String> {
        val afterScheme = lowerUrl.substringAfter("://", lowerUrl)
        val host = afterScheme.substringBefore('/').substringBefore('?')
        return Pair(host, afterScheme.substring(host.length))
    }

    private fun isAdUrl(lowerUrl: String): Boolean {
        val (host, rest) = hostAndRest(lowerUrl)
        if (adHostParts.any { host.contains(it) }) return true
        return adTokenRegex.containsMatchIn(rest)
    }

    private fun isDecoyUrl(lowerUrl: String): Boolean {
        val (_, rest) = hostAndRest(lowerUrl)
        return decoyTokenRegex.containsMatchIn(rest)
    }

    private fun formatDuration(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    private fun durationTag(sec: Int, live: Boolean): String = when {
        live -> " • LIVE"
        sec > 0 -> " • ${formatDuration(sec)}"
        else -> ""
    }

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

        // Skip raw media segments & subtitles
        if (path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".vtt") || path.endsWith(".srt")) return
        if (isAdUrl(lowerUrl)) return

        val referer = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Referer", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() } ?: pageUrl

        val origin = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Origin", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() } ?: extractOrigin(referer)

        val ua = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() } ?: defaultUserAgent

        val cookie = safeGetCookie(fullUrl, pageUrl)

        // --- YouTube googlevideo.com handling ---
        if (host.contains("googlevideo.com") && path.contains("videoplayback")) {
            val mime = uri.getQueryParameter("mime")?.lowercase() ?: ""
            if (!mime.startsWith("video/")) return

            // Keep all signed params intact; only expand range=0- to get the full stream
            val fullRangeUri = uri.buildUpon().clearQuery().apply {
                for (name in uri.queryParameterNames) {
                    if (name == "range") {
                        appendQueryParameter("range", "0-999999999")
                    } else if (name != "rn" && name != "rbuf") {
                        uri.getQueryParameters(name).forEach { v -> appendQueryParameter(name, v) }
                    }
                }
            }.build().toString()

            val itag = uri.getQueryParameter("itag") ?: ""
            val quality = when (itag) {
                "137", "248", "399" -> "1080p"
                "22", "136", "247", "398" -> "720p"
                "135", "244", "397" -> "480p"
                "18", "134", "243", "396" -> "360p"
                else -> "HD"
            }
            val dedupeKey = "yt_${uri.getQueryParameter("id")}_$itag"
            val seen = seenUrlsPerTab.getOrPut(tabId) { ConcurrentHashMap.newKeySet() }
            if (!seen.add(dedupeKey)) return

            val cleanBase = cleanPageTitle(pageTitle, uri)
            val added = addOrReplaceMedia(
                tabId = tabId,
                media = SniffedMedia(
                    url = fullRangeUri,
                    title = "$cleanBase ($quality • MP4)",
                    typeLabel = "MP4",
                    qualityLabel = quality,
                    referer = "https://m.youtube.com/",
                    origin = "https://m.youtube.com",
                    cookie = cookie,
                    userAgent = ua,
                    priority = if (itag in setOf("22", "18")) 96 else 85
                )
            )
            if (added) onMediaAdded()
            return
        }

        val acceptHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }
            ?.value?.lowercase() ?: ""

        val matchedExt = videoExtensions.firstOrNull { ext ->
            path.endsWith(ext) || lowerUrl.contains("$ext?") || lowerUrl.contains("$ext&")
        } ?: (if (lowerUrl.contains("m3u8")) ".m3u8" else null)
        val matchedKeyword = streamPathKeywords.firstOrNull { lowerUrl.contains(it) }
        val matchedMime = videoMimeHints.firstOrNull { acceptHeader.contains(it) }

        // A <video> element asks for its file with "Range: bytes=0-". That catches videos
        // whose link has no ".mp4" in it (like /video/123 or /stream?id=abc).
        val rangeHeader = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }
            ?.value?.lowercase() ?: ""
        val looksLikeMediaRange = rangeHeader.startsWith("bytes=0-") &&
            staticAssetExtensions.none { path.endsWith(it) }

        if (matchedExt == null && matchedKeyword == null && matchedMime == null && !looksLikeMediaRange) return

        val seen = seenUrlsPerTab.getOrPut(tabId) { ConcurrentHashMap.newKeySet() }
        if (!seen.add(fullUrl)) return

        val typeLabel = when {
            lowerUrl.contains(".m3u8") || lowerUrl.contains("m3u8") || acceptHeader.contains("mpegurl") -> "HLS"
            lowerUrl.contains(".mpd") || lowerUrl.contains("/dash/") || acceptHeader.contains("dash+xml") -> "DASH"
            lowerUrl.contains(".mkv") -> "MKV"
            lowerUrl.contains(".webm") -> "WEBM"
            else -> "MP4"
        }

        val quality = extractQualityHint(fullUrl)
        val qTag = if (quality.isNotEmpty()) "$quality • " else ""
        val cleanBase = cleanPageTitle(pageTitle, uri)

        // Add immediately so the pill ALWAYS appears even if CDN blocks background probes
        val decoy = isDecoyUrl(lowerUrl)
        val initialPriority = when {
            decoy -> 18
            typeLabel == "HLS" || typeLabel == "DASH" -> 92
            else -> 75
        }
        val decoyTag = if (decoy) "[Promo] " else ""
        val added = addOrReplaceMedia(
            tabId = tabId,
            media = SniffedMedia(
                url = fullUrl,
                title = "$decoyTag$cleanBase ($qTag$typeLabel)",
                typeLabel = typeLabel,
                qualityLabel = quality,
                referer = referer,
                origin = origin,
                cookie = cookie,
                userAgent = ua,
                priority = initialPriority
            )
        )
        if (added) onMediaAdded()

        // Background enrichment: expand HLS qualities & demote tiny < 5MB decoy clips without deleting valid streams
        probeExecutor.execute {
            enrichStreamInBackground(tabId, cleanBase, fullUrl, typeLabel, referer, origin, cookie, ua, onMediaAdded)
        }
    }

    fun reportFromJs(
        tabId: Long,
        pageTitle: String,
        frameUrl: String,
        rawMediaUrl: String,
        defaultUserAgent: String,
        kindHint: String = "",
        onMediaAdded: () -> Unit
    ) {
        if (!rawMediaUrl.startsWith("http")) return
        val lower = rawMediaUrl.lowercase()
        if (lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.endsWith(".vtt")) return
        if (lower.contains("googlevideo.com") || lower.contains("youtube.com")) return
        if (isAdUrl(lower)) return

        val seen = seenUrlsPerTab.getOrPut(tabId) { ConcurrentHashMap.newKeySet() }
        if (!seen.add(rawMediaUrl)) return

        val uri = try { Uri.parse(rawMediaUrl) } catch (_: Exception) { return }
        val typeLabel = when {
            kindHint == "HLS" || kindHint == "DASH" || kindHint == "MKV" || kindHint == "WEBM" || kindHint == "MP4" -> kindHint
            lower.contains(".m3u8") || lower.contains("m3u8") -> "HLS"
            lower.contains(".mpd") -> "DASH"
            lower.contains(".mkv") -> "MKV"
            lower.contains(".webm") -> "WEBM"
            else -> "MP4"
        }
        val origin = extractOrigin(frameUrl)
        val cookie = safeGetCookie(rawMediaUrl, frameUrl)
        val quality = extractQualityHint(rawMediaUrl)
        val qTag = if (quality.isNotEmpty()) "$quality • " else ""
        val cleanBase = cleanPageTitle(pageTitle, uri)

        val added = addOrReplaceMedia(
            tabId = tabId,
            media = SniffedMedia(
                url = rawMediaUrl,
                title = "$cleanBase ($qTag$typeLabel)",
                typeLabel = typeLabel,
                qualityLabel = quality,
                referer = frameUrl,
                origin = origin,
                cookie = cookie,
                userAgent = defaultUserAgent,
                priority = if (typeLabel == "HLS") 94 else 78
            )
        )
        if (added) onMediaAdded()

        probeExecutor.execute {
            enrichStreamInBackground(tabId, cleanBase, rawMediaUrl, typeLabel, frameUrl, origin, cookie, defaultUserAgent, onMediaAdded)
        }
    }

    private fun enrichStreamInBackground(
        tabId: Long,
        cleanBase: String,
        urlStr: String,
        typeLabel: String,
        referer: String,
        origin: String,
        cookie: String,
        ua: String,
        onMediaAdded: () -> Unit
    ) {
        if (typeLabel == "HLS") {
            enrichHls(tabId, cleanBase, urlStr, referer, origin, cookie, ua, onMediaAdded)
            return
        }
        try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
                if (ua.isNotBlank()) setRequestProperty("User-Agent", ua)
                if (referer.isNotBlank()) setRequestProperty("Referer", referer)
                if (origin.isNotBlank()) setRequestProperty("Origin", origin)
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
                if (typeLabel != "HLS" && typeLabel != "DASH") {
                    setRequestProperty("Range", "bytes=0-1")
                }
            }
            val code = conn.responseCode
            if (code !in 200..299 && code != 206) {
                conn.disconnect()
                return
            }
            val probeType = conn.contentType?.lowercase(Locale.US) ?: ""
            if (probeType.startsWith("audio/") || probeType.startsWith("image/") || probeType.startsWith("text/html")) {
                conn.disconnect()
                removeMedia(tabId, urlStr)
                return
            }

            if (typeLabel == "HLS" || conn.contentType?.contains("mpegurl", true) == true) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                if (body.contains("#EXT-X-STREAM-INF")) {
                    val lines = body.lines()
                    val baseUrl = URL(urlStr)
                    var addedVariant = false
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
                            val prio = when {
                                quality.contains("1080") -> 99
                                quality.contains("720") -> 96
                                quality.contains("480") -> 90
                                else -> 84
                            }
                            if (addOrReplaceMedia(
                                    tabId,
                                    SniffedMedia(
                                        url = variantUrl,
                                        title = "$cleanBase ($quality • HLS)",
                                        typeLabel = "HLS",
                                        qualityLabel = quality,
                                        referer = referer,
                                        origin = origin,
                                        cookie = cookie,
                                        userAgent = ua,
                                        priority = prio
                                    )
                                )
                            ) addedVariant = true
                        }
                    }
                    if (addedVariant) onMediaAdded()
                }
            } else {
                var totalBytes = -1L
                val cr = conn.getHeaderField("Content-Range")
                if (!cr.isNullOrBlank() && cr.contains("/")) {
                    totalBytes = cr.substringAfterLast("/").trim().toLongOrNull() ?: -1L
                }
                if (totalBytes <= 0L) totalBytes = conn.contentLengthLong
                conn.disconnect()

                if (totalBytes > 0L) {
                    val isSmallDecoy = totalBytes < 5L * 1024L * 1024L || isDecoyUrl(urlStr.lowercase())
                    val sizeTag = formatSize(totalBytes)
                    val quality = extractQualityHint(urlStr)
                    val qTag = if (quality.isNotEmpty()) "$quality • " else ""
                    val prefix = if (isSmallDecoy) "[Small Clip] " else ""
                    addOrReplaceMedia(
                        tabId,
                        SniffedMedia(
                            url = urlStr,
                            title = "$prefix$cleanBase ($qTag$typeLabel • $sizeTag)",
                            typeLabel = typeLabel,
                            qualityLabel = quality,
                            sizeBytes = totalBytes,
                            referer = referer,
                            origin = origin,
                            cookie = cookie,
                            userAgent = ua,
                            priority = if (isSmallDecoy) 15 else 88
                        )
                    )
                    onMediaAdded()
                }
            }
        } catch (_: Exception) {
        }
    }

    /** Reads an HLS playlist to learn its qualities, separate audio track and total length. */
    private fun enrichHls(
        tabId: Long,
        cleanBase: String,
        urlStr: String,
        referer: String,
        origin: String,
        cookie: String,
        ua: String,
        onMediaAdded: () -> Unit
    ) {
        try {
            val h = StreamHeaders(ua, referer, origin, cookie)
            val body = Net.readText(urlStr, h)

            if (body.contains("#EXT-X-STREAM-INF")) {
                val master = HlsParse.parseMaster(body, urlStr)
                if (master.variants.isEmpty()) return
                val sorted = master.variants.sortedByDescending { it.height.toLong() * 100_000_000L + it.bandwidth }

                var dur = -1
                var live = false
                try {
                    val mediaText = Net.readText(sorted.first().url, h)
                    dur = HlsParse.durationSeconds(mediaText)
                    live = !mediaText.contains("#EXT-X-ENDLIST")
                } catch (_: Exception) {
                }
                val tail = durationTag(dur, live)

                addOrReplaceMedia(
                    tabId,
                    SniffedMedia(
                        url = urlStr,
                        title = "$cleanBase (Auto • HLS$tail)",
                        typeLabel = "HLS",
                        qualityLabel = "Auto",
                        referer = referer,
                        origin = origin,
                        cookie = cookie,
                        userAgent = ua,
                        priority = 92,
                        durationSec = dur,
                        audioUrl = HlsParse.pickAudio(master, sorted.first().audioGroup) ?: "",
                        isLive = live
                    )
                )

                if (sorted.size >= 2) {
                    for (v in sorted) {
                        val q = if (v.height > 0) "${v.height}p" else when {
                            v.bandwidth > 3_500_000L -> "1080p"
                            v.bandwidth > 1_500_000L -> "720p"
                            v.bandwidth > 700_000L -> "480p"
                            else -> "360p"
                        }
                        val prio = when {
                            q.startsWith("2160") || q.startsWith("1440") || q.startsWith("1080") -> 99
                            q.startsWith("720") -> 96
                            q.startsWith("480") -> 90
                            else -> 84
                        }
                        addOrReplaceMedia(
                            tabId,
                            SniffedMedia(
                                url = v.url,
                                title = "$cleanBase ($q • HLS$tail)",
                                typeLabel = "HLS",
                                qualityLabel = q,
                                referer = referer,
                                origin = origin,
                                cookie = cookie,
                                userAgent = ua,
                                priority = prio,
                                durationSec = dur,
                                audioUrl = HlsParse.pickAudio(master, v.audioGroup) ?: "",
                                masterUrl = urlStr,
                                isLive = live
                            )
                        )
                    }
                }
                onMediaAdded()
            } else if (body.contains("#EXTINF")) {
                val dur = HlsParse.durationSeconds(body)
                val live = !body.contains("#EXT-X-ENDLIST")
                val list = tabMediaMap[tabId] ?: return
                synchronized(list) {
                    val idx = list.indexOfFirst { it.url == urlStr }
                    if (idx >= 0) {
                        val old = list[idx]
                        val qTag = if (old.qualityLabel.isNotEmpty()) "${old.qualityLabel} • " else ""
                        list[idx] = old.copy(
                            title = "$cleanBase (${qTag}HLS${durationTag(dur, live)})",
                            durationSec = dur,
                            isLive = live
                        )
                    }
                }
                onMediaAdded()
            }
        } catch (_: Exception) {
        }
    }

    private fun removeMedia(tabId: Long, url: String) {
        val list = tabMediaMap[tabId] ?: return
        synchronized(list) {
            list.removeAll { it.url == url }
        }
    }

    private fun addOrReplaceMedia(tabId: Long, media: SniffedMedia): Boolean {
        val list = tabMediaMap.getOrPut(tabId) { mutableListOf() }
        synchronized(list) {
            val existingIdx = list.indexOfFirst { it.url == media.url }
            if (existingIdx >= 0) {
                list[existingIdx] = media
            } else {
                list.add(media)
            }
            list.sortWith(compareByDescending<SniffedMedia> { it.priority }.thenByDescending { it.detectedAt })
            if (list.size > 15) {
                list.removeAt(list.lastIndex)
            }
        }
        return true
    }

    fun getMediaForTab(tabId: Long): List<SniffedMedia> {
        val list = tabMediaMap[tabId] ?: return emptyList()
        val copy = synchronized(list) { list.toList() }
        val longest = copy.maxOfOrNull { it.durationSec } ?: -1
        val hasStrong = copy.any { it.priority >= 60 }
        val filtered = copy.filter { m ->
            val shortClip = longest >= 120 && m.durationSec in 1..59
            val weakDecoy = hasStrong && m.priority <= 20
            !shortClip && !weakDecoy
        }

        // One entry per video: a master playlist and all its qualities become a single card
        val groups = LinkedHashMap<String, MutableList<SniffedMedia>>()
        for (m in filtered) {
            val key = if (m.masterUrl.isNotEmpty()) m.masterUrl else m.url
            groups.getOrPut(key) { ArrayList() }.add(m)
        }
        val result = ArrayList<SniffedMedia>()
        for ((key, members) in groups) {
            val master = members.firstOrNull { it.url == key }
            val others = members.filter { it.url != key }.sortedByDescending { it.priority }
            val rep = master ?: others.firstOrNull() ?: members.first()
            result.add(rep.copy(variants = others.filter { it.url != rep.url }))
        }

        // Longest video first (that is the real one), then unknown length, then short clips
        return result.sortedWith(
            compareByDescending<SniffedMedia> {
                if (it.durationSec >= 120) 2 else if (it.durationSec < 0) 1 else 0
            }
                .thenByDescending { it.durationSec }
                .thenByDescending { it.priority }
        )
    }

    fun clearTab(tabId: Long) {
        tabMediaMap.remove(tabId)
        seenUrlsPerTab.remove(tabId)
    }

    private fun extractOrigin(urlStr: String): String {
        return try {
            val u = Uri.parse(urlStr)
            if (!u.scheme.isNullOrBlank() && !u.host.isNullOrBlank()) "${u.scheme}://${u.host}" else ""
        } catch (_: Exception) {
            ""
        }
    }

    // Only whole words like "720p" count, so random letters inside long links never match
    private val qualityRegex = Regex(
        "(?<![A-Za-z0-9])(2160p|1440p|1080p|720p|480p|360p)(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE
    )

    private fun extractQualityHint(urlStr: String): String {
        return qualityRegex.find(urlStr)?.value?.lowercase() ?: ""
    }

    private fun cleanPageTitle(pageTitle: String, uri: Uri): String {
        val raw = pageTitle.trim()
        return if (raw.isNotEmpty() && raw != "Home" && !raw.startsWith("http")) {
            raw.take(44)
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
        else String.format(Locale.US, "%.1f MB", mb)
    }
}
