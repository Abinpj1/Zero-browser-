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
import android.view.KeyEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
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
        val theme = HyperTheme.from(context)
        val ui = HyperUi(context, theme)
        val dialog = Dialog(
            context,
            if (theme.dark) android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen
            else android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen
        )
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(theme.bg))

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.bg)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), 0)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(ui.dp(16), ui.dp(12) + insets.systemWindowInsetTop, ui.dp(16), insets.systemWindowInsetBottom)
            insets
        }
        val closeDownloads = { ui.animateOut(root) { dialog.dismiss() } }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, ui.dp(14))
        }
        val backBtn = TextView(context).apply {
            text = "‹"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            gravity = Gravity.CENTER
            background = roundBg(theme.card, ui.dpf(22))
            layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(44))
            hyperPress(0.88f)
            setOnClickListener { closeDownloads() }
        }
        val titleTv = TextView(context).apply {
            text = "Downloads"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            setPadding(ui.dp(14), 0, 0, 0)
        }
        header.addView(backBtn)
        header.addView(titleTv)
        root.addView(header)

        // Segmented switcher with a sliding blue indicator
        var selectedTab = Category.VIDEO
        val segmentLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        segmentLp.bottomMargin = ui.dp(14)
        val segment = FrameLayout(context).apply {
            background = roundBg(theme.card, ui.dpf(22))
            setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4))
            layoutParams = segmentLp
        }
        val indicator = View(context).apply {
            background = roundBg(theme.accent, ui.dpf(18))
        }
        segment.addView(indicator, FrameLayout.LayoutParams(0, ui.dp(40)))

        fun makeLabel(label: String): TextView {
            val tv = TextView(context)
            tv.text = label
            tv.textSize = 13.5f
            tv.setTypeface(null, Typeface.BOLD)
            tv.gravity = Gravity.CENTER
            tv.layoutParams = LinearLayout.LayoutParams(0, ui.dp(40), 1f)
            return tv
        }
        val videoTabBtn = makeLabel("🎬 Videos & Streams")
        val fileTabBtn = makeLabel("📦 Files & APKs")
        val labels = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        labels.addView(videoTabBtn)
        labels.addView(fileTabBtn)
        segment.addView(labels)
        root.addView(segment)

        var segHalf = 0
        segment.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val half = (right - left - segment.paddingLeft - segment.paddingRight) / 2
            if (half > 0 && half != segHalf) {
                segHalf = half
                indicator.layoutParams = FrameLayout.LayoutParams(half, ui.dp(40))
                indicator.translationX = if (selectedTab == Category.VIDEO) 0f else half.toFloat()
            }
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, ui.dp(24))
        }
        scroll.addView(listContainer)
        root.addView(scroll)

        val runningAnimators = mutableListOf<ValueAnimator>()
        val refs = HashMap<String, Pair<TextView, View>>()
        var lastSignature = ""

        fun stopAllAnimators() {
            runningAnimators.forEach { it.cancel() }
            runningAnimators.clear()
        }

        fun updateTabStyles(animate: Boolean) {
            val isVid = selectedTab == Category.VIDEO
            videoTabBtn.setTextColor(if (isVid) Color.WHITE else theme.sub)
            fileTabBtn.setTextColor(if (!isVid) Color.WHITE else theme.sub)
            val target = if (isVid) 0f else segHalf.toFloat()
            if (animate && segHalf > 0) {
                indicator.animate()
                    .translationX(target)
                    .setDuration(280)
                    .setInterpolator(OvershootInterpolator(0.9f))
                    .start()
            } else {
                indicator.translationX = target
            }
        }

        fun currentItems(): List<DownloadRecord> =
            if (selectedTab == Category.VIDEO) getVideoRecords() else getFileRecords()

        fun signatureOf(items: List<DownloadRecord>): String =
            items.joinToString("|") { it.id + ":" + it.status.name }

        fun statusTextOf(rec: DownloadRecord): String = when (rec.status) {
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

        fun renderList(animate: Boolean) {
            stopAllAnimators()
            refs.clear()
            listContainer.removeAllViews()
            val items = currentItems()
            lastSignature = signatureOf(items)

            if (items.isEmpty()) {
                val empty = TextView(context)
                empty.text = if (selectedTab == Category.VIDEO) {
                    "No video downloads yet.\nTap the floating ⬇ Media pill while watching a video."
                } else {
                    "No files or APKs downloaded yet."
                }
                empty.textSize = 14f
                empty.setTextColor(theme.sub)
                empty.gravity = Gravity.CENTER
                empty.setPadding(ui.dp(24), ui.dp(80), ui.dp(24), 0)
                listContainer.addView(empty)
                return
            }

            items.forEachIndexed { idx, rec ->
                val isVideo = rec.category == Category.VIDEO
                val tint = if (isVideo) theme.green else theme.blue

                val card = LinearLayout(context)
                card.orientation = LinearLayout.VERTICAL
                card.background = roundBg(theme.card, ui.dpf(20))
                card.setPadding(ui.dp(14), ui.dp(14), ui.dp(8), ui.dp(14))
                val cardLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                cardLp.bottomMargin = ui.dp(10)
                card.layoutParams = cardLp

                val topRow = LinearLayout(context)
                topRow.orientation = LinearLayout.HORIZONTAL
                topRow.gravity = Gravity.CENTER_VERTICAL

                val badgeTv = TextView(context)
                badgeTv.text = if (isVideo) "🎬" else "📦"
                badgeTv.textSize = 18f
                badgeTv.gravity = Gravity.CENTER
                badgeTv.background = roundBg((tint and 0x00FFFFFF) or 0x2E000000, ui.dpf(13))
                val badgeLp = LinearLayout.LayoutParams(ui.dp(42), ui.dp(42))
                badgeLp.marginEnd = ui.dp(12)
                badgeTv.layoutParams = badgeLp

                val infoCol = LinearLayout(context)
                infoCol.orientation = LinearLayout.VERTICAL
                infoCol.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

                val nameTv = TextView(context)
                nameTv.text = rec.fileName
                nameTv.textSize = 15f
                nameTv.maxLines = 1
                nameTv.ellipsize = android.text.TextUtils.TruncateAt.END
                nameTv.setTypeface(null, Typeface.BOLD)
                nameTv.setTextColor(theme.text)

                val subTv = TextView(context)
                subTv.text = statusTextOf(rec)
                subTv.textSize = 12f
                subTv.maxLines = 1
                subTv.setTypeface(null, if (rec.status == Status.DOWNLOADING) Typeface.BOLD else Typeface.NORMAL)
                subTv.setTextColor(
                    when (rec.status) {
                        Status.DOWNLOADING -> tint
                        Status.COMPLETED -> theme.sub
                        Status.FAILED -> theme.danger
                    }
                )
                subTv.setPadding(0, ui.dp(3), 0, 0)

                infoCol.addView(nameTv)
                infoCol.addView(subTv)
                topRow.addView(badgeTv)
                topRow.addView(infoCol)

                if (rec.status == Status.COMPLETED) {
                    val isApk = rec.fileName.endsWith(".apk", ignoreCase = true)
                    val actionBtn = TextView(context)
                    actionBtn.text = when {
                        isVideo -> "▶ Play"
                        isApk -> "Install"
                        else -> "Open"
                    }
                    actionBtn.textSize = 13f
                    actionBtn.setTypeface(null, Typeface.BOLD)
                    actionBtn.setTextColor(Color.WHITE)
                    actionBtn.background = roundBg(tint, ui.dpf(16))
                    actionBtn.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
                    actionBtn.hyperPress(0.9f)
                    actionBtn.setOnClickListener {
                        if (isVideo) {
                            dialog.dismiss()
                            onPlayLocalVideo(rec)
                        } else {
                            openFileExternally(rec)
                        }
                    }
                    topRow.addView(actionBtn)
                }

                val delBtn = TextView(context)
                delBtn.text = "✕"
                delBtn.textSize = 15f
                delBtn.setTextColor(theme.sub)
                delBtn.gravity = Gravity.CENTER
                delBtn.layoutParams = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40))
                delBtn.setOnClickListener {
                    card.animate()
                        .alpha(0f)
                        .translationX(ui.dp(80).toFloat())
                        .setDuration(180)
                        .withEndAction {
                            deleteRecord(rec.id)
                            renderList(false)
                        }
                        .start()
                }
                topRow.addView(delBtn)
                card.addView(topRow)

                if (rec.status == Status.DOWNLOADING) {
                    val track = FrameLayout(context)
                    track.background = roundBg(theme.divider, ui.dpf(3))
                    val trackLp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        ui.dp(6)
                    )
                    trackLp.topMargin = ui.dp(12)
                    trackLp.rightMargin = ui.dp(6)
                    track.layoutParams = trackLp

                    val fill = View(context)
                    fill.background = roundBg(tint, ui.dpf(3))
                    fill.layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    fill.pivotX = 0f
                    fill.scaleX = rec.progress.coerceIn(3, 100) / 100f
                    track.addView(fill)
                    card.addView(track)

                    val pulse = ObjectAnimator.ofFloat(fill, "alpha", 0.55f, 1.0f)
                    pulse.duration = 700L
                    pulse.repeatMode = ValueAnimator.REVERSE
                    pulse.repeatCount = ValueAnimator.INFINITE
                    pulse.start()
                    runningAnimators.add(pulse)

                    refs[rec.id] = Pair(subTv, fill)
                }

                listContainer.addView(card)

                if (animate && idx < 8) {
                    card.alpha = 0f
                    card.translationY = ui.dp(24).toFloat()
                    card.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setStartDelay(idx * 45L)
                        .setDuration(340)
                        .setInterpolator(DecelerateInterpolator(2.2f))
                        .start()
                }
            }
        }

        // Live refresh: only updates the numbers and bars, so the list never jumps
        val refresher = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (activeCount() > 0) {
                    val items = currentItems()
                    if (signatureOf(items) != lastSignature) {
                        renderList(false)
                    } else {
                        for (rec in items) {
                            val pair = refs[rec.id] ?: continue
                            pair.first.text = statusTextOf(rec)
                            pair.second.animate()
                                .scaleX(rec.progress.coerceIn(3, 100) / 100f)
                                .setDuration(900)
                                .setInterpolator(DecelerateInterpolator())
                                .start()
                        }
                    }
                }
                mainHandler.postDelayed(this, 1000L)
            }
        }

        videoTabBtn.setOnClickListener {
            if (selectedTab != Category.VIDEO) {
                selectedTab = Category.VIDEO
                updateTabStyles(true)
                renderList(true)
            }
        }
        fileTabBtn.setOnClickListener {
            if (selectedTab != Category.FILE) {
                selectedTab = Category.FILE
                updateTabStyles(true)
                renderList(true)
            }
        }

        dialog.setOnDismissListener {
            stopAllAnimators()
            mainHandler.removeCallbacks(refresher)
        }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                closeDownloads()
                true
            } else {
                false
            }
        }

        updateTabStyles(false)
        renderList(false)
        mainHandler.postDelayed(refresher, 1000L)
        dialog.setContentView(root)
        dialog.show()
        ui.animateIn(root, root)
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
