package com.abinpj1.zerobrowser

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// ---------------------------------------------------------------------------------------------
// Shared small types
// ---------------------------------------------------------------------------------------------

class StreamHeaders(
    val userAgent: String,
    val referer: String,
    val origin: String,
    val cookie: String
)

class DownloadCancelled : IOException("Cancelled")

/** Live numbers for one download job. Workers update it, the UI reads it through [onUpdate]. */
class JobProgress(private val onUpdate: (JobProgress) -> Unit) {
    val partsTotal = AtomicInteger(0)
    val partsDone = AtomicInteger(0)
    val bytes = AtomicLong(0L)

    @Volatile var totalBytes: Long = -1L
    @Volatile var speed: Long = 0L
    @Volatile var adSkipped: Int = 0
    @Volatile var phase: String = ""

    private var lastTime = System.currentTimeMillis()
    private var lastBytes = 0L

    @Synchronized
    fun tick(force: Boolean = false) {
        val now = System.currentTimeMillis()
        val dt = now - lastTime
        if (dt >= 700L || force) {
            val b = bytes.get()
            speed = if (dt > 0L) (((b - lastBytes) * 1000L) / dt).coerceAtLeast(0L) else 0L
            lastTime = now
            lastBytes = b
        }
        onUpdate(this)
    }
}

// ---------------------------------------------------------------------------------------------
// Networking helpers
// ---------------------------------------------------------------------------------------------

/** Book-keeping for one try at downloading one piece, so a watchdog can spot and cut a stuck connection. */
class Attempt {
    val startedAt = System.currentTimeMillis()
    @Volatile var lastByteAt = startedAt
    @Volatile var cancelHook: (() -> Unit)? = null
    @Volatile var stalled = false
    val bytes = AtomicLong(0L)
}

/** An answer from a server. It wraps either an OkHttp response or an old-style HttpURLConnection. */
class HttpResult(private val response: Response?, private val conn: HttpURLConnection?) : java.io.Closeable {
    val code: Int = response?.code ?: (conn?.responseCode ?: -1)
    val contentType: String = response?.header("Content-Type") ?: (conn?.contentType ?: "")
    val contentLength: Long = response?.body?.contentLength() ?: (conn?.contentLengthLong ?: -1L)

    fun header(name: String): String? = response?.header(name) ?: conn?.getHeaderField(name)

    fun stream(): InputStream {
        if (response != null) return response.body?.byteStream() ?: throw IOException("Empty response")
        val c = conn ?: throw IOException("No connection")
        return c.inputStream
    }

    override fun close() {
        try {
            response?.close()
        } catch (_: Exception) {
        }
        try {
            conn?.disconnect()
        } catch (_: Exception) {
        }
    }
}

object Net {
    private val redirectCodes = setOf(301, 302, 303, 307, 308)

    // Many phones (Jio, for example) have IPv6 that hangs on some servers, so one style tries IPv4 first.
    private val ipv4First = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            return all.sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    private val pool = ConnectionPool(24, 2, TimeUnit.MINUTES)

    private fun baseBuilder(): OkHttpClient.Builder =
        OkHttpClient.Builder()
            .connectionPool(pool)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)

    // Style 0: plain parallel sockets, like Aurex
    private val clientH1: OkHttpClient by lazy {
        baseBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()
    }

    // Style 1: lets the server pick HTTP/2
    private val clientH2: OkHttpClient by lazy { baseBuilder().build() }

    // Style 3: HTTP/1.1 with IPv4 first
    private val clientH1V4: OkHttpClient by lazy {
        baseBuilder().protocols(listOf(Protocol.HTTP_1_1)).dns(ipv4First).build()
    }

    // The order in which connection styles are tried. Style 2 is the old HttpURLConnection.
    private val styleOrder = listOf(0, 2, 1, 3)

    // Which style worked last for each website
    private val stickyStyle = ConcurrentHashMap<String, Int>()

    private fun clean(v: String): String = v.filter { it.code in 32..126 }

    private fun hostOf(url: String): String {
        return try {
            URL(url).host.lowercase(Locale.US)
        } catch (_: Exception) {
            ""
        }
    }

    private fun openOk(
        client: OkHttpClient,
        url: String,
        h: StreamHeaders,
        rangeStart: Long,
        rangeLen: Long,
        attempt: Attempt?
    ): HttpResult {
        val rb = Request.Builder().url(url)
        if (h.userAgent.isNotBlank()) rb.header("User-Agent", clean(h.userAgent))
        if (h.referer.isNotBlank()) rb.header("Referer", clean(h.referer))
        if (h.origin.isNotBlank()) rb.header("Origin", clean(h.origin))
        if (h.cookie.isNotBlank()) rb.header("Cookie", clean(h.cookie))
        rb.header("Accept", "*/*")
        if (rangeStart >= 0L) {
            val end = if (rangeLen > 0L) (rangeStart + rangeLen - 1L).toString() else ""
            rb.header("Range", "bytes=$rangeStart-$end")
        }
        val call: Call = client.newCall(rb.build())
        if (attempt != null) attempt.cancelHook = { call.cancel() }
        return HttpResult(call.execute(), null)
    }

    private fun openLegacy(
        url: String,
        h: StreamHeaders,
        rangeStart: Long,
        rangeLen: Long,
        attempt: Attempt?
    ): HttpResult {
        var current = url
        for (hop in 0..6) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 12000
            c.instanceFollowRedirects = false
            if (h.userAgent.isNotBlank()) c.setRequestProperty("User-Agent", clean(h.userAgent))
            if (h.referer.isNotBlank()) c.setRequestProperty("Referer", clean(h.referer))
            if (h.origin.isNotBlank()) c.setRequestProperty("Origin", clean(h.origin))
            if (h.cookie.isNotBlank()) c.setRequestProperty("Cookie", clean(h.cookie))
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (rangeStart >= 0L) {
                val end = if (rangeLen > 0L) (rangeStart + rangeLen - 1L).toString() else ""
                c.setRequestProperty("Range", "bytes=$rangeStart-$end")
            }
            if (attempt != null) {
                attempt.cancelHook = {
                    try {
                        c.disconnect()
                    } catch (_: Exception) {
                    }
                }
            }
            val code = c.responseCode
            if (code in redirectCodes) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("Bad redirect")
                current = URL(URL(current), loc).toString()
                continue
            }
            return HttpResult(null, c)
        }
        throw IOException("Too many redirects")
    }

    private fun openWith(
        style: Int,
        url: String,
        h: StreamHeaders,
        rangeStart: Long,
        rangeLen: Long,
        attempt: Attempt?
    ): HttpResult {
        return when (style) {
            0 -> openOk(clientH1, url, h, rangeStart, rangeLen, attempt)
            1 -> openOk(clientH2, url, h, rangeStart, rangeLen, attempt)
            2 -> openLegacy(url, h, rangeStart, rangeLen, attempt)
            else -> openOk(clientH1V4, url, h, rangeStart, rangeLen, attempt)
        }
    }

    /**
     * Opens a link. If the site answers 403 (refused), the next connection style is tried,
     * and the style that works is remembered for that website.
     */
    fun open(
        url: String,
        h: StreamHeaders,
        rangeStart: Long = -1L,
        rangeLen: Long = -1L,
        attempt: Attempt? = null
    ): HttpResult {
        val host = hostOf(url)
        val preferred = stickyStyle[host]
        val order = if (preferred == null) styleOrder else listOf(preferred) + styleOrder.filter { it != preferred }

        var blocked: HttpResult? = null
        var lastError: IOException? = null
        for (style in order) {
            try {
                val r = openWith(style, url, h, rangeStart, rangeLen, attempt)
                if (r.code == 403) {
                    if (blocked == null) blocked = r else r.close()
                    continue
                }
                blocked?.close()
                stickyStyle[host] = style
                return r
            } catch (e: IOException) {
                lastError = e
                // A timeout or a cut connection is not about the style, so do not try the others
                if (attempt?.stalled == true || e is java.net.SocketTimeoutException) break
            }
        }
        if (blocked != null) return blocked
        throw lastError ?: IOException("Could not connect")
    }

    fun readText(url: String, h: StreamHeaders): String {
        var last = "unknown"
        for (i in 1..3) {
            try {
                val text = open(url, h).use { r ->
                    if (r.code !in 200..299) throw IOException("HTTP ${r.code}")
                    r.stream().bufferedReader().use { it.readText() }
                }
                return text
            } catch (e: Exception) {
                last = e.message ?: e.javaClass.simpleName
                if (last.contains("HTTP 403") || last.contains("HTTP 404")) break
                Thread.sleep(300L * i)
            }
        }
        throw IOException("Could not load the playlist: $last")
    }

    fun readBytes(url: String, h: StreamHeaders, rangeStart: Long, rangeLen: Long): ByteArray {
        val bytes = open(url, h, rangeStart, rangeLen).use { r ->
            if (r.code !in 200..299) throw IOException("HTTP ${r.code}")
            val all = r.stream().use { it.readBytes() }
            if (rangeStart >= 0L && r.code == 200 && rangeLen > 0L) {
                // The server ignored the range and sent the whole file, so cut the piece out.
                val from = rangeStart.toInt().coerceAtMost(all.size)
                val to = (rangeStart + rangeLen).toInt().coerceAtMost(all.size)
                all.copyOfRange(from, to)
            } else {
                all
            }
        }
        return bytes
    }

    fun resolve(base: String, ref: String): String {
        return try {
            URL(URL(base), ref).toString()
        } catch (_: Exception) {
            ref
        }
    }

    fun <T> waitFor(f: Future<T>, progress: JobProgress, cancelled: () -> Boolean): T {
        while (true) {
            if (cancelled()) throw DownloadCancelled()
            try {
                return f.get(500, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                progress.tick()
            } catch (e: ExecutionException) {
                val c = e.cause
                if (c is DownloadCancelled) throw c
                throw IOException(c?.message ?: "Part failed")
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Playlist parsing
// ---------------------------------------------------------------------------------------------

class Variant(val url: String, val bandwidth: Long, val height: Int, val audioGroup: String)
class AudioRendition(val groupId: String, val url: String, val isDefault: Boolean)
class MasterInfo(val variants: List<Variant>, val audios: List<AudioRendition>)

class KeyInfo(val method: String, val uri: String, val iv: ByteArray?)
class MapInfo(val url: String, val rangeStart: Long, val rangeLen: Long)

class Segment(
    val url: String,
    val duration: Double,
    val seq: Long,
    val key: KeyInfo?,
    val map: MapInfo?,
    val rangeStart: Long,
    val rangeLen: Long,
    val group: Int,
    var isAd: Boolean
)

class MediaPlaylist(val segments: List<Segment>, val isVod: Boolean)

object HlsParse {

    private val attrRegex = Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)")

    fun parseAttrs(s: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (m in attrRegex.findAll(s)) {
            out[m.groupValues[1]] = m.groupValues[2].trim().removeSurrounding("\"")
        }
        return out
    }

    fun parseMaster(text: String, baseUrl: String): MasterInfo {
        val variants = ArrayList<Variant>()
        val audios = ArrayList<AudioRendition>()
        val lines = text.lines()
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                val attrs = parseAttrs(line.substringAfter(':'))
                var next = ""
                var j = i + 1
                while (j < lines.size) {
                    val cand = lines[j].trim()
                    if (cand.isNotEmpty() && !cand.startsWith("#")) {
                        next = cand
                        break
                    }
                    j++
                }
                if (next.isEmpty()) continue
                val bw = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0L
                val height = attrs["RESOLUTION"]?.substringAfter('x', "")?.toIntOrNull() ?: 0
                variants.add(Variant(Net.resolve(baseUrl, next), bw, height, attrs["AUDIO"] ?: ""))
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                val attrs = parseAttrs(line.substringAfter(':'))
                if (attrs["TYPE"].equals("AUDIO", ignoreCase = true)) {
                    val uri = attrs["URI"]
                    if (!uri.isNullOrBlank()) {
                        audios.add(
                            AudioRendition(
                                attrs["GROUP-ID"] ?: "",
                                Net.resolve(baseUrl, uri),
                                attrs["DEFAULT"].equals("YES", ignoreCase = true)
                            )
                        )
                    }
                }
            }
        }
        return MasterInfo(variants, audios)
    }

    /** The separate audio playlist that belongs to a video variant, or null if the audio is inside the video. */
    fun pickAudio(master: MasterInfo, group: String): String? {
        if (group.isBlank()) return null
        val inGroup = master.audios.filter { it.groupId == group }
        if (inGroup.isEmpty()) return null
        return (inGroup.firstOrNull { it.isDefault } ?: inGroup.first()).url
    }

    private fun parseIv(s: String?): ByteArray? {
        if (s.isNullOrBlank()) return null
        var hex = s.trim()
        if (hex.startsWith("0x") || hex.startsWith("0X")) hex = hex.substring(2)
        if (hex.length % 2 == 1) hex = "0$hex"
        if (hex.isEmpty() || hex.length > 32) return null
        return try {
            val raw = ByteArray(hex.length / 2) { idx ->
                hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
            val iv = ByteArray(16)
            System.arraycopy(raw, 0, iv, 16 - raw.size, raw.size)
            iv
        } catch (_: Exception) {
            null
        }
    }

    fun parseMedia(text: String, playlistUrl: String): MediaPlaylist {
        var seq = 0L
        var key: KeyInfo? = null
        var map: MapInfo? = null
        var pendingDur = 0.0
        var pendingStart = -1L
        var pendingLen = -1L
        var lastRangeEnd = 0L
        var group = 0
        var cueOut = false
        var vod = false
        val segs = ArrayList<Segment>()

        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    seq = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                }
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = parseAttrs(line.substringAfter(':'))
                    val method = (attrs["METHOD"] ?: "NONE").uppercase(Locale.US)
                    val uri = attrs["URI"]
                    key = if (method == "NONE" || uri.isNullOrBlank()) {
                        null
                    } else {
                        KeyInfo(method, Net.resolve(playlistUrl, uri), parseIv(attrs["IV"]))
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = parseAttrs(line.substringAfter(':'))
                    val uri = attrs["URI"]
                    if (!uri.isNullOrBlank()) {
                        var rs = -1L
                        var rl = -1L
                        val br = attrs["BYTERANGE"]
                        if (!br.isNullOrBlank()) {
                            rl = br.substringBefore('@').toLongOrNull() ?: -1L
                            rs = br.substringAfter('@', "0").toLongOrNull() ?: 0L
                        }
                        map = MapInfo(Net.resolve(playlistUrl, uri), rs, rl)
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    pendingDur = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = line.substringAfter(':').trim()
                    val len = spec.substringBefore('@').toLongOrNull() ?: -1L
                    val off = if (spec.contains('@')) {
                        spec.substringAfter('@').toLongOrNull() ?: -1L
                    } else {
                        lastRangeEnd
                    }
                    if (len > 0L && off >= 0L) {
                        pendingStart = off
                        pendingLen = len
                        lastRangeEnd = off + len
                    }
                }
                line.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> {
                    // not a break in the stream, ignore
                }
                line.startsWith("#EXT-X-DISCONTINUITY") -> {
                    group++
                }
                line.startsWith("#EXT-X-CUE-OUT") -> {
                    cueOut = true
                }
                line.startsWith("#EXT-X-CUE-IN") -> {
                    cueOut = false
                }
                line.startsWith("#EXT-X-ENDLIST") -> {
                    vod = true
                }
                line.startsWith("#") -> {
                    // other tags are not needed
                }
                else -> {
                    segs.add(
                        Segment(
                            url = Net.resolve(playlistUrl, line),
                            duration = pendingDur,
                            seq = seq,
                            key = key,
                            map = map,
                            rangeStart = pendingStart,
                            rangeLen = pendingLen,
                            group = group,
                            isAd = cueOut
                        )
                    )
                    seq++
                    pendingDur = 0.0
                    pendingStart = -1L
                    pendingLen = -1L
                }
            }
        }
        return MediaPlaylist(segs, vod)
    }

    /** Total length of a media playlist in seconds (0 if it has no timing). */
    fun durationSeconds(text: String): Int {
        var total = 0.0
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF:")) {
                total += line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
            }
        }
        return total.toInt()
    }

    private fun hostOf(url: String): String {
        return try {
            URL(url).host.lowercase(Locale.US)
        } catch (_: Exception) {
            ""
        }
    }

    private fun dirOf(url: String): String {
        val noQuery = url.substringBefore('?').substringBefore('#')
        return noQuery.substringBeforeLast('/', "")
    }

    /**
     * Marks the parts that are adverts and returns how many parts were marked.
     * - Parts between ad-break markers (CUE-OUT / CUE-IN) are adverts.
     * - A short block that sits between stream breaks and comes from another server than
     *   the main video is an advert.
     * If this would remove more than half of the video, nothing is removed (it was probably wrong).
     */
    fun markAds(segs: List<Segment>): Int {
        if (segs.isEmpty()) return 0
        val total = segs.sumOf { it.duration }
        if (total <= 0.0) {
            val cueCount = segs.count { it.isAd }
            if (cueCount * 2 > segs.size) {
                segs.forEach { it.isAd = false }
                return 0
            }
            return cueCount
        }

        val groups = segs.groupBy { it.group }
        if (groups.size >= 2) {
            var domKey = -1
            var domDur = -1.0
            for ((k, list) in groups) {
                val d = list.sumOf { it.duration }
                if (d > domDur) {
                    domDur = d
                    domKey = k
                }
            }
            if (domDur / total >= 0.6) {
                val domList = groups[domKey] ?: emptyList()
                if (domList.isNotEmpty()) {
                    val domHost = hostOf(domList.first().url)
                    val domDir = dirOf(domList.first().url)
                    val keys = groups.keys.sorted()
                    for ((k, list) in groups) {
                        if (k == domKey || list.isEmpty()) continue
                        val d = list.sumOf { it.duration }
                        val host = hostOf(list.first().url)
                        val dir = dirOf(list.first().url)
                        val atEdge = k == keys.first() || k == keys.last()
                        val isAdBlock = (host != domHost && d <= 240.0) ||
                            (dir != domDir && d <= 60.0 && atEdge)
                        if (isAdBlock) list.forEach { it.isAd = true }
                    }
                }
            }
        }

        val adDur = segs.filter { it.isAd }.sumOf { it.duration }
        if (adDur / total > 0.5) {
            segs.forEach { it.isAd = false }
            return 0
        }
        return segs.count { it.isAd }
    }
}

// ---------------------------------------------------------------------------------------------
// HLS downloader: fetch all parts in parallel, join them in order, skip adverts, decrypt AES-128
// ---------------------------------------------------------------------------------------------

class PreparedTrack(val segments: List<Segment>, val adSkipped: Int, val fmp4: Boolean)
class HlsResult(val video: File, val audio: File?, val fmp4: Boolean, val adSkipped: Int)

object HlsDownloader {
    private const val WORKERS = 8

    /** A gate that lets only N connections run at once, and can be made narrower while running. */
    private class Gate(n: Int) : Semaphore(n, true) {
        fun shrink(k: Int) {
            reducePermits(k)
        }
    }

    /** Shared state of one track: running tries, the connection gate, and the stuck-connection watchdog. */
    private class TrackState(workers: Int) {
        val limit = AtomicInteger(workers)
        val gate = Gate(workers)
        val running = ConcurrentHashMap<Int, Attempt>()
        private val lastShrinkAt = AtomicLong(0L)

        /** The server is choking on too many connections: use fewer (never fewer than 2). */
        fun onStall() {
            val now = System.currentTimeMillis()
            val last = lastShrinkAt.get()
            if (now - last < 3000L) return
            val cur = limit.get()
            if (cur <= 2) return
            if (!lastShrinkAt.compareAndSet(last, now)) return
            val dec = (cur / 3).coerceAtLeast(1).coerceAtMost(cur - 2)
            limit.addAndGet(-dec)
            gate.shrink(dec)
        }

        /** Cuts any connection that sends nothing for 8 s, or crawls under 40 KB/s after 20 s. */
        fun watchdog() {
            val now = System.currentTimeMillis()
            for (att in running.values) {
                if (att.stalled) continue
                val idle = now - att.lastByteAt
                val age = now - att.startedAt
                val avg = if (age > 0L) att.bytes.get() * 1000L / age else 0L
                if (idle > 8000L || (age > 20000L && avg < 40_000L)) {
                    att.stalled = true
                    att.cancelHook?.invoke()
                }
            }
        }

        fun cancelAll() {
            for (att in running.values) {
                att.cancelHook?.invoke()
            }
        }
    }

    private class LimitedInputStream(private val src: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0L) return -1
            val b = src.read()
            if (b >= 0) left--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0L) return -1
            val n = src.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n.toLong()
            return n
        }

        override fun close() {
            src.close()
        }
    }

    fun download(
        mediaUrl: String,
        audioHint: String,
        h: StreamHeaders,
        workDir: File,
        progress: JobProgress,
        cancelled: () -> Boolean
    ): HlsResult {
        var videoUrl = mediaUrl
        var audioUrl: String? = audioHint.takeIf { it.isNotBlank() }

        var text = Net.readText(videoUrl, h)
        if (text.contains("#EXT-X-STREAM-INF")) {
            val master = HlsParse.parseMaster(text, videoUrl)
            val best = master.variants.maxByOrNull { it.height.toLong() * 100_000_000L + it.bandwidth }
                ?: throw IOException("No video found in the playlist")
            videoUrl = best.url
            if (audioUrl == null) audioUrl = HlsParse.pickAudio(master, best.audioGroup)
            text = Net.readText(videoUrl, h)
        }

        val videoPrep = prepare(text, videoUrl)
        var audioPrep: PreparedTrack? = null
        val aUrl = audioUrl
        if (aUrl != null) {
            audioPrep = prepare(Net.readText(aUrl, h), aUrl)
        }

        progress.partsTotal.set(videoPrep.segments.size + (audioPrep?.segments?.size ?: 0))
        progress.adSkipped = videoPrep.adSkipped
        progress.phase = "Downloading"
        progress.tick(true)

        val videoFile = File(workDir, if (videoPrep.fmp4) "video.mp4" else "video.ts")
        runTrack(videoPrep, h, videoFile, workDir, "v", progress, cancelled)

        var audioFile: File? = null
        if (audioPrep != null) {
            audioFile = File(workDir, if (audioPrep.fmp4) "audio.mp4" else "audio.aac")
            runTrack(audioPrep, h, audioFile, workDir, "a", progress, cancelled)
        }
        return HlsResult(videoFile, audioFile, videoPrep.fmp4, videoPrep.adSkipped)
    }

    private fun prepare(text: String, url: String): PreparedTrack {
        if (!text.contains("#EXTINF")) throw IOException("This playlist has no video parts")
        val pl = HlsParse.parseMedia(text, url)
        if (pl.segments.isEmpty()) throw IOException("This playlist has no video parts")
        for (s in pl.segments) {
            val k = s.key
            if (k != null && k.method != "AES-128") {
                throw IOException("This stream uses an unsupported lock (${k.method})")
            }
        }
        val skipped = HlsParse.markAds(pl.segments)
        val kept = pl.segments.filter { !it.isAd }
        if (kept.isEmpty()) throw IOException("No video parts left after removing adverts")
        return PreparedTrack(kept, skipped, kept.any { it.map != null })
    }

    private fun runTrack(
        t: PreparedTrack,
        h: StreamHeaders,
        out: File,
        workDir: File,
        tag: String,
        progress: JobProgress,
        cancelled: () -> Boolean
    ) {
        val keys = ConcurrentHashMap<String, ByteArray>()
        val n = t.segments.size
        val workers = minOf(WORKERS, n).coerceAtLeast(1)
        val state = TrackState(workers)
        val pool = Executors.newFixedThreadPool(workers)
        val futures = arrayOfNulls<Future<File>>(n)
        val window = WORKERS * 3

        fun submit(i: Int) {
            val seg = t.segments[i]
            val tmp = File(workDir, "p_${tag}_$i")
            futures[i] = pool.submit(Callable<File> {
                fetchSegment(i, seg, h, keys, tmp, state, progress, cancelled)
            })
        }

        try {
            for (i in 0 until minOf(window, n)) submit(i)
            var lastMapKey = ""
            FileOutputStream(out).use { os ->
                for (i in 0 until n) {
                    val seg = t.segments[i]
                    val pending = futures[i] ?: throw IOException("Internal error")
                    val part = awaitSegment(pending, state, progress, cancelled)
                    futures[i] = null

                    val m = seg.map
                    if (m != null) {
                        val mk = "${m.url}|${m.rangeStart}|${m.rangeLen}"
                        if (mk != lastMapKey) {
                            os.write(fetchBytesWithRetry(m.url, h, m.rangeStart, m.rangeLen, cancelled))
                            lastMapKey = mk
                        }
                    }
                    part.inputStream().use { it.copyTo(os, 256 * 1024) }
                    part.delete()
                    if (i + window < n) submit(i + window)
                }
            }
        } finally {
            state.cancelAll()
            pool.shutdownNow()
        }
    }

    /** Waits for the next part, and every half second checks for stuck connections. */
    private fun awaitSegment(
        f: Future<File>,
        state: TrackState,
        progress: JobProgress,
        cancelled: () -> Boolean
    ): File {
        while (true) {
            if (cancelled()) throw DownloadCancelled()
            try {
                return f.get(500, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                state.watchdog()
                progress.tick()
            } catch (e: ExecutionException) {
                val c = e.cause
                if (c is DownloadCancelled) throw c
                throw IOException(c?.message ?: "Part failed")
            }
        }
    }

    private fun fetchBytesWithRetry(
        url: String,
        h: StreamHeaders,
        rs: Long,
        rl: Long,
        cancelled: () -> Boolean
    ): ByteArray {
        var lastErr = "unknown"
        for (attempt in 1..5) {
            if (cancelled()) throw DownloadCancelled()
            try {
                return Net.readBytes(url, h, rs, rl)
            } catch (e: DownloadCancelled) {
                throw e
            } catch (e: Exception) {
                lastErr = e.message ?: e.javaClass.simpleName
                Thread.sleep(400L * attempt)
            }
        }
        throw IOException("Could not load the start of the video: $lastErr")
    }

    private fun fetchSegment(
        index: Int,
        seg: Segment,
        h: StreamHeaders,
        keys: ConcurrentHashMap<String, ByteArray>,
        tmp: File,
        state: TrackState,
        progress: JobProgress,
        cancelled: () -> Boolean
    ): File {
        var lastErr = "unknown"
        for (attempt in 1..8) {
            if (cancelled()) throw DownloadCancelled()
            var pause = 0L
            state.gate.acquire()
            val att = Attempt()
            state.running[index] = att
            val counter = AtomicLong(0L)
            try {
                downloadSegmentOnce(seg, h, keys, tmp, progress, counter, att, cancelled)
                progress.partsDone.incrementAndGet()
                progress.tick()
                return tmp
            } catch (e: DownloadCancelled) {
                throw e
            } catch (e: Exception) {
                progress.bytes.addAndGet(-counter.get())
                val msg = e.message ?: e.javaClass.simpleName
                lastErr = if (att.stalled) "connection stalled" else msg
                if (att.stalled) {
                    state.onStall()
                    pause = 150L
                } else if (msg.contains("429") || msg.contains("503")) {
                    state.onStall()
                    pause = 1500L
                } else {
                    pause = 400L * attempt
                }
            } finally {
                state.running.remove(index)
                state.gate.release()
            }
            Thread.sleep(pause)
        }
        throw IOException("A video part failed after several tries: $lastErr")
    }

    private fun downloadSegmentOnce(
        seg: Segment,
        h: StreamHeaders,
        keys: ConcurrentHashMap<String, ByteArray>,
        tmp: File,
        progress: JobProgress,
        counter: AtomicLong,
        att: Attempt,
        cancelled: () -> Boolean
    ) {
        Net.open(seg.url, h, seg.rangeStart, seg.rangeLen, att).use { r ->
            val code = r.code
            if (code !in 200..299) throw IOException("HTTP $code")
            val ct = r.contentType.lowercase(Locale.US)
            if (ct.startsWith("text/")) throw IOException("The server sent a web page instead of video")

            var input: InputStream = r.stream()
            if (seg.rangeStart >= 0L) {
                if (code == 200) skipFully(input, seg.rangeStart)
                if (seg.rangeLen > 0L) input = LimitedInputStream(input, seg.rangeLen)
            }

            val key = seg.key
            if (key != null) {
                val keyBytes = getKey(key.uri, h, keys)
                val iv = key.iv ?: ivFromSequence(seg.seq)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
                input = CipherInputStream(input, cipher)
            }

            input.use { src ->
                FileOutputStream(tmp).use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw DownloadCancelled()
                        val n = src.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                        att.lastByteAt = System.currentTimeMillis()
                        att.bytes.addAndGet(n.toLong())
                        counter.addAndGet(n.toLong())
                        progress.bytes.addAndGet(n.toLong())
                    }
                }
            }
            if (tmp.length() == 0L) throw IOException("Empty part")
            if (key == null && tmp.length() < 65536L) {
                val head = tmp.inputStream().use { ins ->
                    val b = ByteArray(64)
                    val got = ins.read(b)
                    if (got > 0) String(b, 0, got, Charsets.ISO_8859_1).trimStart().lowercase(Locale.US) else ""
                }
                if (head.startsWith("<!doctype") || head.startsWith("<html") || head.startsWith("{\"error")) {
                    throw IOException("The server sent an error page instead of video")
                }
            }
        }
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        val buf = ByteArray(32 * 1024)
        while (left > 0L) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) throw IOException("The server did not honour the range")
            left -= r.toLong()
        }
    }

    private fun getKey(uri: String, h: StreamHeaders, keys: ConcurrentHashMap<String, ByteArray>): ByteArray {
        val cached = keys[uri]
        if (cached != null) return cached
        val kb = Net.readBytes(uri, h, -1L, -1L)
        if (kb.size != 16) throw IOException("Bad decryption key")
        keys[uri] = kb
        return kb
    }

    private fun ivFromSequence(seq: Long): ByteArray {
        val iv = ByteArray(16)
        var s = seq
        for (i in 15 downTo 8) {
            iv[i] = (s and 0xFFL).toByte()
            s = s shr 8
        }
        return iv
    }
}

// ---------------------------------------------------------------------------------------------
// Plain file downloader: many connections at once when the server allows it
// ---------------------------------------------------------------------------------------------

object DirectDownloader {

    /** Size of the file if the server supports ranges, otherwise -1. */
    private fun probeSize(url: String, h: StreamHeaders): Long {
        return try {
            Net.open(url, h, 0L, 1L).use { r ->
                if (r.code == 206) {
                    (r.header("Content-Range") ?: "").substringAfterLast('/').trim().toLongOrNull() ?: -1L
                } else {
                    -1L
                }
            }
        } catch (_: Exception) {
            -1L
        }
    }

    fun download(url: String, h: StreamHeaders, out: File, progress: JobProgress, cancelled: () -> Boolean) {
        // Signed YouTube links carry their own range, so they must be fetched in one piece.
        val canSplit = !url.contains("googlevideo.com")
        val total = if (canSplit) probeSize(url, h) else -1L
        if (total >= 8L * 1024L * 1024L) {
            parallel(url, h, out, total, progress, cancelled)
        } else {
            single(url, h, out, progress, cancelled)
        }
    }

    private fun single(url: String, h: StreamHeaders, out: File, progress: JobProgress, cancelled: () -> Boolean) {
        Net.open(url, h).use { r ->
            if (r.code !in 200..299) throw IOException("HTTP ${r.code}")
            val ct = r.contentType.lowercase(Locale.US)
            if (ct.startsWith("text/")) throw IOException("The server sent a web page instead of video")
            progress.totalBytes = r.contentLength
            progress.phase = "Downloading"
            r.stream().use { input ->
                FileOutputStream(out).use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw DownloadCancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                        progress.bytes.addAndGet(n.toLong())
                        progress.tick()
                    }
                }
            }
        }
    }

    private fun parallel(
        url: String,
        h: StreamHeaders,
        out: File,
        total: Long,
        progress: JobProgress,
        cancelled: () -> Boolean
    ) {
        val parts = (total / (4L * 1024L * 1024L)).toInt().coerceIn(4, 32)
        val partSize = (total + parts - 1) / parts
        progress.totalBytes = total
        progress.partsTotal.set(parts)
        progress.phase = "Downloading"
        progress.tick(true)

        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(total)
            val channel = raf.channel
            val pool = Executors.newFixedThreadPool(minOf(6, parts))
            try {
                val futures = ArrayList<Future<Boolean>>()
                for (p in 0 until parts) {
                    val start = p.toLong() * partSize
                    val end = minOf(total - 1L, start + partSize - 1L)
                    futures.add(pool.submit(Callable<Boolean> {
                        fetchPart(url, h, channel, start, end, progress, cancelled)
                        true
                    }))
                }
                for (f in futures) Net.waitFor(f, progress, cancelled)
            } finally {
                pool.shutdownNow()
            }
        }
    }

    private fun fetchPart(
        url: String,
        h: StreamHeaders,
        channel: FileChannel,
        start: Long,
        end: Long,
        progress: JobProgress,
        cancelled: () -> Boolean
    ) {
        var pos = start
        var attempt = 0
        var lastErr = "unknown"
        while (pos <= end) {
            if (cancelled()) throw DownloadCancelled()
            if (attempt >= 6) throw IOException("A download part failed: $lastErr")
            try {
                Net.open(url, h, pos, end - pos + 1L).use { r ->
                    if (r.code != 206) {
                        throw IOException("The server stopped allowing ranges (HTTP ${r.code})")
                    }
                    r.stream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (pos <= end) {
                            if (cancelled()) throw DownloadCancelled()
                            val n = input.read(buf)
                            if (n < 0) break
                            val take = minOf(n.toLong(), end - pos + 1L).toInt()
                            val bb = ByteBuffer.wrap(buf, 0, take)
                            var writePos = pos
                            while (bb.hasRemaining()) {
                                writePos += channel.write(bb, writePos).toLong()
                            }
                            pos += take.toLong()
                            progress.bytes.addAndGet(take.toLong())
                        }
                    }
                }
                if (pos <= end) {
                    attempt++
                    lastErr = "connection closed early"
                    Thread.sleep(400L * attempt)
                }
            } catch (e: DownloadCancelled) {
                throw e
            } catch (e: Exception) {
                attempt++
                lastErr = e.message ?: "network error"
                Thread.sleep(400L * attempt)
            }
        }
        progress.partsDone.incrementAndGet()
        progress.tick()
    }
}

// ---------------------------------------------------------------------------------------------
// Remux: put the joined parts (and a separate audio track) into one normal, seekable MP4
// without re-encoding.
// ---------------------------------------------------------------------------------------------

object Remux {

    fun toMp4(video: File, audio: File?, out: File, cancelled: () -> Boolean): Boolean {
        var vEx: MediaExtractor? = null
        var aEx: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var started = false
        var ok = false
        try {
            val ve = MediaExtractor()
            vEx = ve
            ve.setDataSource(video.absolutePath)

            var videoIdx = -1
            var inlineAudioIdx = -1
            for (i in 0 until ve.trackCount) {
                val mime = ve.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoIdx < 0) {
                    videoIdx = i
                } else if (mime.startsWith("audio/") && inlineAudioIdx < 0 && audio == null) {
                    inlineAudioIdx = i
                }
            }
            if (videoIdx < 0) return false

            var audioIdx = -1
            var ae: MediaExtractor? = null
            if (audio != null) {
                ae = MediaExtractor()
                aEx = ae
                ae.setDataSource(audio.absolutePath)
                for (i in 0 until ae.trackCount) {
                    val mime = ae.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("audio/")) {
                        audioIdx = i
                        break
                    }
                }
                if (audioIdx < 0) return false
            }

            val mx = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx

            val videoFormat = ve.getTrackFormat(videoIdx)
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                mx.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }
            val outVideo = mx.addTrack(videoFormat)
            val outInlineAudio = if (inlineAudioIdx >= 0) mx.addTrack(ve.getTrackFormat(inlineAudioIdx)) else -1
            val outAudio = if (ae != null) mx.addTrack(ae.getTrackFormat(audioIdx)) else -1

            ve.selectTrack(videoIdx)
            if (inlineAudioIdx >= 0) ve.selectTrack(inlineAudioIdx)
            ae?.selectTrack(audioIdx)

            mx.start()
            started = true

            val buf = ByteBuffer.allocate(12 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var base = -1L
            val firstV = ve.sampleTime
            val firstA = if (ae != null) ae.sampleTime else -1L
            base = when {
                firstV >= 0L && firstA >= 0L -> minOf(firstV, firstA)
                firstV >= 0L -> firstV
                else -> firstA
            }
            if (base < 0L) base = 0L

            var written = 0L
            while (true) {
                if (cancelled()) return false
                val tv = ve.sampleTime
                val ta = if (ae != null) ae.sampleTime else -1L
                if (tv < 0L && ta < 0L) break

                val useVideoSide = tv >= 0L && (ta < 0L || tv <= ta)
                val ex: MediaExtractor = if (useVideoSide) ve else (ae ?: break)
                val outIndex = if (useVideoSide) {
                    if (ex.sampleTrackIndex == videoIdx) outVideo else outInlineAudio
                } else {
                    outAudio
                }
                val time = if (useVideoSide) tv else ta

                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val isSync = (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                info.set(
                    0,
                    size,
                    (time - base).coerceAtLeast(0L),
                    if (isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                )
                if (outIndex >= 0) {
                    mx.writeSampleData(outIndex, buf, info)
                    written++
                }
                ex.advance()
            }

            mx.stop()
            started = false
            ok = written > 0L
        } catch (_: Exception) {
            ok = false
        } finally {
            try {
                if (started) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                vEx?.release()
            } catch (_: Exception) {
            }
            try {
                aEx?.release()
            } catch (_: Exception) {
            }
        }
        if (!ok) out.delete()
        return ok
    }
}
