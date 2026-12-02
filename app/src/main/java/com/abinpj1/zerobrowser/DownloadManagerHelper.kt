package com.abinpj1.zerobrowser

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.*
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class DownloadManagerHelper(private val context: Context) {

    enum class Category { VIDEO, FILE }
    enum class Status { DOWNLOADING, COMPLETED, FAILED }

    data class DownloadRecord(
        val id: String,
        val category: Category,
        val title: String,
        val fileName: String,
        val localPath: String,
        val sourceUrl: String,
        val mimeType: String,
        var status: Status,
        var progress: Int = 0, // 0..100
        var downloadedBytes: Long = 0L,
        var totalBytes: Long = -1L,
        var speedBytesPerSec: Long = 0L,
        var systemDownloadId: Long = -1L,
        val createdAt: Long = System.currentTimeMillis()
    )

    private val prefs by lazy { context.getSharedPreferences("zero_prefs", Context.MODE_PRIVATE) }
    private val executor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeRecords = ConcurrentHashMap<String, DownloadRecord>()

    init {
        loadSavedRecords().forEach { rec ->
            if (rec.status == Status.DOWNLOADING && rec.systemDownloadId == -1L) {
                rec.status = Status.FAILED
            }
            activeRecords[rec.id] = rec
        }
        persistRecords()
    }

    fun getAllRecords(): List<DownloadRecord> {
        syncSystemDownloads()
        return activeRecords.values.sortedByDescending { it.createdAt }
    }

    fun getVideoRecords(): List<DownloadRecord> =
        getAllRecords().filter { it.category == Category.VIDEO }

    fun getFileRecords(): List<DownloadRecord> =
        getAllRecords().filter { it.category == Category.FILE }

    fun activeCount(): Int =
        getAllRecords().count { it.status == Status.DOWNLOADING }

    // --- 1. Browser File / APK Download (WebView DownloadListener) ---
    fun enqueueBrowserFileDownload(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String?,
        cookie: String?
    ) {
        val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            .ifBlank { "download_${System.currentTimeMillis()}" }
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() }
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(guessedName.substringAfterLast('.', ""))
            ?: "application/octet-stream"

        val isVideoFile = resolvedMime.startsWith("video/") ||
            guessedName.endsWith(".mp4", true) ||
            guessedName.endsWith(".mkv", true) ||
            guessedName.endsWith(".webm", true)

        val category = if (isVideoFile) Category.VIDEO else Category.FILE
        val subFolder = if (category == Category.VIDEO) "ZeroBrowser/Videos" else "ZeroBrowser/Files"

        try {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(guessedName)
                setDescription("Zero Browser Download")
                setMimeType(resolvedMime)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "$subFolder/$guessedName")
                if (!cookie.isNullOrBlank()) addRequestHeader("Cookie", cookie)
                if (userAgent.isNotBlank()) addRequestHeader("User-Agent", userAgent)
            }
            val sysId = dm.enqueue(req)
            val destFile = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "$subFolder/$guessedName"
            )
            val id = "sys_$sysId"
            activeRecords[id] = DownloadRecord(
                id = id,
                category = category,
                title = guessedName,
                fileName = guessedName,
                localPath = destFile.absolutePath,
                sourceUrl = url,
                mimeType = resolvedMime,
                status = Status.DOWNLOADING,
                systemDownloadId = sysId
            )
            persistRecords()
            Toast.makeText(context, "Downloading $guessedName...", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(context, "Download failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // --- 2. Sniffed Video & HLS (.m3u8) Stream Downloader ---
    fun startVideoStreamDownload(media: VideoSnifferManager.SniffedMedia) {
        val safeBase = media.title
            .replace(Regex("[^a-zA-Z0-9._ -]"), "_")
            .trim()
            .take(48)
            .ifEmpty { "Zero_Video_${System.currentTimeMillis()}" }

        val isHls = media.typeLabel == "HLS" || media.url.lowercase().contains(".m3u8")
        val ext = if (isHls) "ts" else when (media.typeLabel) {
            "MKV" -> "mkv"
            "WEBM" -> "webm"
            else -> "mp4"
        }
        val fileName = "${safeBase}_${System.currentTimeMillis() % 10000}.$ext"
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "ZeroBrowser/Videos"
        ).apply { mkdirs() }
        val outFile = File(outDir, fileName)

        val id = "vid_${System.nanoTime()}"
        val record = DownloadRecord(
            id = id,
            category = Category.VIDEO,
            title = media.title,
            fileName = fileName,
            localPath = outFile.absolutePath,
            sourceUrl = media.url,
            mimeType = if (isHls) "video/mp2t" else "video/mp4",
            status = Status.DOWNLOADING
        )
        activeRecords[id] = record
        persistRecords()
        Toast.makeText(context, "Started video download: $fileName", Toast.LENGTH_SHORT).show()

        executor.execute {
            try {
                if (isHls) {
                    downloadHlsStream(record, media, outFile)
                } else {
                    downloadDirectStream(record, media, outFile)
                }
                record.status = Status.COMPLETED
                record.progress = 100
                record.speedBytesPerSec = 0L
                persistRecords()
                mainHandler.post {
                    Toast.makeText(context, "Saved: ${record.fileName}", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {
                record.status = Status.FAILED
                record.speedBytesPerSec = 0L
                persistRecords()
            }
        }
    }

    private fun openConnection(urlStr: String, media: VideoSnifferManager.SniffedMedia): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 20000
        conn.instanceFollowRedirects = true
        if (media.userAgent.isNotBlank()) conn.setRequestProperty("User-Agent", media.userAgent)
        if (media.referer.isNotBlank()) conn.setRequestProperty("Referer", media.referer)
        if (media.cookie.isNotBlank()) conn.setRequestProperty("Cookie", media.cookie)
        return conn
    }

    private fun downloadDirectStream(
        record: DownloadRecord,
        media: VideoSnifferManager.SniffedMedia,
        outFile: File
    ) {
        val conn = openConnection(media.url, media)
        val total = conn.contentLengthLong
        record.totalBytes = total

        var downloaded = 0L
        var lastTickTime = System.currentTimeMillis()
        var bytesSinceTick = 0L

        conn.inputStream.use { input ->
            FileOutputStream(outFile).use { output ->
                val buf = ByteArray(32 * 1024)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    if (record.status == Status.FAILED) return
                    output.write(buf, 0, read)
                    downloaded += read
                    bytesSinceTick += read
                    record.downloadedBytes = downloaded

                    val now = System.currentTimeMillis()
                    if (now - lastTickTime >= 600L) {
                        record.speedBytesPerSec = (bytesSinceTick * 1000L) / (now - lastTickTime).coerceAtLeast(1L)
                        bytesSinceTick = 0L
                        lastTickTime = now
                        if (total > 0L) {
                            record.progress = ((downloaded * 100L) / total).toInt().coerceIn(1, 99)
                        }
                    }
                }
            }
        }
    }

    private fun downloadHlsStream(
        record: DownloadRecord,
        media: VideoSnifferManager.SniffedMedia,
        outFile: File
    ) {
        var playlistUrl = media.url
        var playlistText = openConnection(playlistUrl, media).inputStream.bufferedReader().readText()

        // If master playlist, pick the highest bandwidth variant
        if (playlistText.contains("#EXT-X-STREAM-INF")) {
            val lines = playlistText.lines()
            var bestBandwidth = -1L
            var bestUri: String? = null
            for (i in lines.indices) {
                val line = lines[i].trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val nextLine = lines.getOrNull(i + 1)?.trim().orEmpty()
                    if (nextLine.isNotEmpty() && !nextLine.startsWith("#") && bw >= bestBandwidth) {
                        bestBandwidth = bw
                        bestUri = nextLine
                    }
                }
            }
            if (bestUri != null) {
                playlistUrl = URL(URL(playlistUrl), bestUri).toString()
                playlistText = openConnection(playlistUrl, media).inputStream.bufferedReader().readText()
            }
        }

        val baseUrl = URL(playlistUrl)
        val segments = playlistText.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { URL(baseUrl, it).toString() }

        if (segments.isEmpty()) throw IllegalStateException("No HLS segments found")

        var downloaded = 0L
        var lastTickTime = System.currentTimeMillis()
        var bytesSinceTick = 0L

        FileOutputStream(outFile).use { output ->
            val buf = ByteArray(32 * 1024)
            segments.forEachIndexed { idx, segUrl ->
                if (record.status == Status.FAILED) return
                val segConn = openConnection(segUrl, media)
                segConn.inputStream.use { input ->
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        downloaded += read
                        bytesSinceTick += read
                        record.downloadedBytes = downloaded

                        val now = System.currentTimeMillis()
                        if (now - lastTickTime >= 600L) {
                            record.speedBytesPerSec = (bytesSinceTick * 1000L) / (now - lastTickTime).coerceAtLeast(1L)
                            bytesSinceTick = 0L
                            lastTickTime = now
                        }
                    }
                }
                record.progress = (((idx + 1) * 100) / segments.size).coerceIn(1, 99)
            }
        }
    }

    private fun syncSystemDownloads() {
        val sysRecords = activeRecords.values.filter { it.systemDownloadId != -1L && it.status == Status.DOWNLOADING }
        if (sysRecords.isEmpty()) return

        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        var changed = false
        sysRecords.forEach { rec ->
            val query = DownloadManager.Query().setFilterById(rec.systemDownloadId)
            var cursor: Cursor? = null
            try {
                cursor = dm.query(query)
                if (cursor != null && cursor.moveToFirst()) {
                    val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    val soFarIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)

                    val dmStatus = if (statusIdx >= 0) cursor.getInt(statusIdx) else DownloadManager.STATUS_RUNNING
                    val soFar = if (soFarIdx >= 0) cursor.getLong(soFarIdx) else 0L
                    val total = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L

                    val delta = (soFar - rec.downloadedBytes).coerceAtLeast(0L)
                    rec.speedBytesPerSec = delta
                    rec.downloadedBytes = soFar
                    rec.totalBytes = total
                    if (total > 0L) {
                        rec.progress = ((soFar * 100L) / total).toInt().coerceIn(0, 100)
                    }
                    when (dmStatus) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            rec.status = Status.COMPLETED
                            rec.progress = 100
                            rec.speedBytesPerSec = 0L
                            changed = true
                        }
                        DownloadManager.STATUS_FAILED -> {
                            rec.status = Status.FAILED
                            rec.speedBytesPerSec = 0L
                            changed = true
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                cursor?.close()
            }
        }
        if (changed) persistRecords()
    }

    fun deleteRecord(id: String) {
        val removed = activeRecords.remove(id)
        if (removed != null) {
            removed.status = Status.FAILED
            try {
                File(removed.localPath).delete()
            } catch (_: Exception) {
            }
            persistRecords()
        }
    }

    fun openFileExternally(record: DownloadRecord) {
        try {
            val file = File(record.localPath)
            if (!file.exists()) {
                Toast.makeText(context, "File moved or deleted", Toast.LENGTH_SHORT).show()
                return
            }
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, record.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "Saved in Downloads/${record.fileName}", Toast.LENGTH_LONG).show()
        }
    }

    // --- Unified Dual-Section Downloads Dialog with Custom Animations ---
    fun openDownloadsDialog(onPlayLocalVideo: (DownloadRecord) -> Unit) {
        val dialog = Dialog(context, android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2F4F7"))
            setPadding(40, 36, 40, 36)
        }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 24)
        }
        val backBtn = TextView(context).apply {
            text = "‹"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            background = roundBg(Color.WHITE, 45f)
            layoutParams = LinearLayout.LayoutParams(96, 96)
            setOnClickListener { dialog.dismiss() }
        }
        val titleTv = TextView(context).apply {
            text = "Downloads"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val spacer = View(context).apply { layoutParams = LinearLayout.LayoutParams(96, 96) }
        header.addView(backBtn)
        header.addView(titleTv)
        header.addView(spacer)
        root.addView(header)

        // Dual Segmented Switcher Pill
        var selectedTab = Category.VIDEO
        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg(Color.WHITE, 36f)
            setPadding(10, 10, 10, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 24 }
        }

        val videoTabBtn = TextView(context).apply {
            text = "🎬 Videos & Streams"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 22, 0, 22)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val fileTabBtn = TextView(context).apply {
            text = "📦 Files & APKs"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 22, 0, 22)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tabBar.addView(videoTabBtn)
        tabBar.addView(fileTabBtn)
        root.addView(tabBar)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        val runningAnimators = mutableListOf<ValueAnimator>()

        fun stopAllAnimators() {
            runningAnimators.forEach { it.cancel() }
            runningAnimators.clear()
        }

        fun updateTabStyles() {
            val isVid = selectedTab == Category.VIDEO
            videoTabBtn.background = if (isVid) roundBg(Color.parseColor("#24C16B"), 28f) else null
            videoTabBtn.setTextColor(if (isVid) Color.WHITE else Color.parseColor("#5C626D"))

            fileTabBtn.background = if (!isVid) roundBg(Color.parseColor("#181C24"), 28f) else null
            fileTabBtn.setTextColor(if (!isVid) Color.WHITE else Color.parseColor("#5C626D"))
        }

        fun renderList() {
            stopAllAnimators()
            listContainer.removeAllViews()
            val items = if (selectedTab == Category.VIDEO) getVideoRecords() else getFileRecords()

            if (items.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = if (selectedTab == Category.VIDEO) {
                        "No video downloads yet.\nTap the floating ⬇ Media pill while watching a video."
                    } else {
                        "No files or APKs downloaded yet."
                    }
                    textSize = 14f
                    setTextColor(Color.parseColor("#7A808A"))
                    gravity = Gravity.CENTER
                    setPadding(24, 140, 24, 0)
                })
                return
            }

            items.forEach { rec ->
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundBg(Color.WHITE, 34f)
                    setPadding(32, 26, 28, 26)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 18 }
                }

                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                // Distinct Animated Leading Badge per Category
                val badgeTv = TextView(context).apply {
                    text = if (rec.category == Category.VIDEO) "⬇" else "📦"
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = roundBg(
                        if (rec.category == Category.VIDEO) Color.parseColor("#24C16B")
                        else Color.parseColor("#181C24"),
                        26f
                    )
                    layoutParams = LinearLayout.LayoutParams(82, 82).apply { rightMargin = 22 }
                }

                if (rec.status == Status.DOWNLOADING) {
                    if (rec.category == Category.VIDEO) {
                        // Video Animation 1: Vertical bouncing stream arrow + emerald pulse
                        val bounce = ObjectAnimator.ofFloat(badgeTv, "translationY", -6f, 6f).apply {
                            duration = 550L
                            repeatMode = ValueAnimator.REVERSE
                            repeatCount = ValueAnimator.INFINITE
                            interpolator = AccelerateDecelerateInterpolator()
                            start()
                        }
                        runningAnimators.add(bounce)
                    } else {
                        // File/APK Animation 1: Smooth rotating package pulse
                        val spin = ObjectAnimator.ofFloat(badgeTv, "rotation", -12f, 12f).apply {
                            duration = 480L
                            repeatMode = ValueAnimator.REVERSE
                            repeatCount = ValueAnimator.INFINITE
                            interpolator = AccelerateDecelerateInterpolator()
                            start()
                        }
                        runningAnimators.add(spin)
                    }
                }

                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val nameTv = TextView(context).apply {
                    text = rec.fileName
                    textSize = 15f
                    maxLines = 1
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#141414"))
                }

                val statusText = when (rec.status) {
                    Status.DOWNLOADING -> {
                        val sizePart = formatBytes(rec.downloadedBytes) +
                            if (rec.totalBytes > 0L) " / ${formatBytes(rec.totalBytes)}" else ""
                        val speedPart = if (rec.speedBytesPerSec > 0L) " • ${formatBytes(rec.speedBytesPerSec)}/s" else ""
                        val pctPart = if (rec.progress > 0) " (${rec.progress}%)" else ""
                        "$sizePart$speedPart$pctPart"
                    }
                    Status.COMPLETED -> "${formatBytes(File(rec.localPath).length().coerceAtLeast(rec.downloadedBytes))} • Saved"
                    Status.FAILED -> "Failed or cancelled"
                }

                val subTv = TextView(context).apply {
                    text = statusText
                    textSize = 12f
                    setTypeface(null, if (rec.status == Status.DOWNLOADING) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        when (rec.status) {
                            Status.DOWNLOADING -> Color.parseColor("#24C16B")
                            Status.COMPLETED -> Color.parseColor("#6E737D")
                            Status.FAILED -> Color.parseColor("#E53935")
                        }
                    )
                    setPadding(0, 6, 0, 0)
                }

                infoCol.addView(nameTv)
                infoCol.addView(subTv)
                topRow.addView(badgeTv)
                topRow.addView(infoCol)

                // Action Pill
                if (rec.status == Status.COMPLETED) {
                    val isApk = rec.fileName.endsWith(".apk", ignoreCase = true)
                    val actionBtn = TextView(context).apply {
                        text = when {
                            rec.category == Category.VIDEO -> "▶ Play"
                            isApk -> "Install"
                            else -> "Open"
                        }
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        background = roundBg(
                            if (rec.category == Category.VIDEO) Color.parseColor("#24C16B")
                            else Color.parseColor("#181C24"),
                            24f
                        )
                        setPadding(26, 14, 26, 14)
                        setOnClickListener {
                            if (rec.category == Category.VIDEO) {
                                dialog.dismiss()
                                onPlayLocalVideo(rec)
                            } else {
                                openFileExternally(rec)
                            }
                        }
                    }
                    topRow.addView(actionBtn)
                }

                val delBtn = TextView(context).apply {
                    text = "✕"
                    textSize = 15f
                    setTextColor(Color.parseColor("#8E9299"))
                    setPadding(20, 12, 6, 12)
                    setOnClickListener {
                        deleteRecord(rec.id)
                        renderList()
                    }
                }
                topRow.addView(delBtn)
                card.addView(topRow)

                // Distinct Animated Progress Bar while Downloading
                if (rec.status == Status.DOWNLOADING) {
                    val track = FrameLayout(context).apply {
                        background = roundBg(Color.parseColor("#EAECEF"), 12f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            14
                        ).apply { topMargin = 18 }
                    }

                    val fillBar = View(context).apply {
                        background = roundBg(
                            if (rec.category == Category.VIDEO) Color.parseColor("#24C16B")
                            else Color.parseColor("#2563EB"),
                            12f
                        )
                        val pct = rec.progress.coerceIn(12, 100) / 100f
                        layoutParams = FrameLayout.LayoutParams(
                            (context.resources.displayMetrics.widthPixels * 0.72f * pct).toInt(),
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    track.addView(fillBar)

                    if (rec.category == Category.VIDEO) {
                        // Video Animation 2: Pulsing emerald wave glow across the progress bar
                        val shimmer = ObjectAnimator.ofFloat(fillBar, "alpha", 0.55f, 1.0f).apply {
                            duration = 650L
                            repeatMode = ValueAnimator.REVERSE
                            repeatCount = ValueAnimator.INFINITE
                            start()
                        }
                        runningAnimators.add(shimmer)
                    } else {
                        // File/APK Animation 2: Sliding scanner pulse across the track
                        val slide = ObjectAnimator.ofFloat(fillBar, "translationX", 0f, 36f).apply {
                            duration = 700L
                            repeatMode = ValueAnimator.REVERSE
                            repeatCount = ValueAnimator.INFINITE
                            interpolator = LinearInterpolator()
                            start()
                        }
                        runningAnimators.add(slide)
                    }
                    card.addView(track)
                }

                listContainer.addView(card)
            }
        }

        // Live refresh loop while dialog is open
        val refresher = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (activeCount() > 0) {
                    renderList()
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }

        videoTabBtn.setOnClickListener {
            selectedTab = Category.VIDEO
            updateTabStyles()
            renderList()
        }
        fileTabBtn.setOnClickListener {
            selectedTab = Category.FILE
            updateTabStyles()
            renderList()
        }

        dialog.setOnDismissListener {
            stopAllAnimators()
            mainHandler.removeCallbacks(refresher)
        }

        updateTabStyles()
        renderList()
        mainHandler.postDelayed(refresher, 1000L)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }

    private fun persistRecords() {
        try {
            val arr = JSONArray()
            activeRecords.values.sortedByDescending { it.createdAt }.take(100).forEach { r ->
                arr.put(JSONObject().apply {
                    put("id", r.id)
                    put("category", r.category.name)
                    put("title", r.title)
                    put("fileName", r.fileName)
                    put("localPath", r.localPath)
                    put("sourceUrl", r.sourceUrl)
                    put("mimeType", r.mimeType)
                    put("status", r.status.name)
                    put("progress", r.progress)
                    put("downloadedBytes", r.downloadedBytes)
                    put("totalBytes", r.totalBytes)
                    put("systemDownloadId", r.systemDownloadId)
                    put("createdAt", r.createdAt)
                })
            }
            prefs.edit().putString("downloads_json", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun loadSavedRecords(): List<DownloadRecord> {
        val raw = prefs.getString("downloads_json", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DownloadRecord(
                    id = o.getString("id"),
                    category = Category.valueOf(o.optString("category", Category.FILE.name)),
                    title = o.optString("title", "Download"),
                    fileName = o.optString("fileName", "file"),
                    localPath = o.optString("localPath", ""),
                    sourceUrl = o.optString("sourceUrl", ""),
                    mimeType = o.optString("mimeType", "*/*"),
                    status = Status.valueOf(o.optString("status", Status.COMPLETED.name)),
                    progress = o.optInt("progress", 0),
                    downloadedBytes = o.optLong("downloadedBytes", 0L),
                    totalBytes = o.optLong("totalBytes", -1L),
                    systemDownloadId = o.optLong("systemDownloadId", -1L),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun roundBg(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }
}
