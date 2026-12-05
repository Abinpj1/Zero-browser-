package com.abinpj1.zerobrowser

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.MediaStore
import android.os.Build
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
import java.io.IOException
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
        var fileName: String,
        var localPath: String,
        val sourceUrl: String,
        var mimeType: String,
        var status: Status,
        var progress: Int = 0, // 0..100
        var downloadedBytes: Long = 0L,
        var totalBytes: Long = -1L,
        var speedBytesPerSec: Long = 0L,
        var systemDownloadId: Long = -1L,
        val createdAt: Long = System.currentTimeMillis(),
        var contentUri: String = "",
        var partsTotal: Int = 0,
        var partsDone: Int = 0,
        var phase: String = "",
        var error: String = "",
        var adSkipped: Int = 0
    ) {
        /** What the player should open: the saved content link if there is one, otherwise the file path. */
        val playTarget: String
            get() = if (contentUri.isNotEmpty()) contentUri else localPath
    }

    private val prefs by lazy { context.getSharedPreferences("zero_prefs", Context.MODE_PRIVATE) }
    private val executor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeRecords = ConcurrentHashMap<String, DownloadRecord>()

    init {
        loadSavedRecords().forEach { rec ->
            if (rec.status == Status.DOWNLOADING && rec.systemDownloadId == -1L) {
                rec.status = Status.FAILED
                rec.error = "Interrupted (the app was closed)"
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
    private val retryMedia = ConcurrentHashMap<String, VideoSnifferManager.SniffedMedia>()

    private class Published(val path: String, val uri: String, val name: String, val size: Long)

    private fun cleanFileBase(title: String): String {
        val noTail = title.replace(Regex("\\s*\\(.*\\)\\s*$"), "")
        val cleaned = noTail
            .replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
            .replace(Regex("_+"), "_")
            .trim(' ', '_', '.')
            .take(48)
        return cleaned.ifEmpty { "Zero_Video" }
    }

    fun startVideoStreamDownload(media: VideoSnifferManager.SniffedMedia) {
        if (media.typeLabel == "DASH") {
            Toast.makeText(context, "DASH (.mpd) streams are not supported yet. Pick another entry.", Toast.LENGTH_LONG).show()
            return
        }
        if (media.isLive) {
            Toast.makeText(context, "Live stream: only what is available right now will be saved.", Toast.LENGTH_LONG).show()
        }

        val isHls = media.typeLabel == "HLS" || media.url.lowercase().contains(".m3u8")
        val ext = if (isHls) "mp4" else when (media.typeLabel) {
            "MKV" -> "mkv"
            "WEBM" -> "webm"
            else -> "mp4"
        }
        val mime = when (ext) {
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            else -> "video/mp4"
        }
        val base = cleanFileBase(media.title)
        val fileName = "${base}_${System.currentTimeMillis() % 10000}.$ext"

        val id = "vid_${System.nanoTime()}"
        val record = DownloadRecord(
            id = id,
            category = Category.VIDEO,
            title = media.title,
            fileName = fileName,
            localPath = "",
            sourceUrl = media.url,
            mimeType = mime,
            status = Status.DOWNLOADING,
            phase = "Reading playlist"
        )
        activeRecords[id] = record
        retryMedia[id] = media
        persistRecords()
        Toast.makeText(context, "Started: $fileName", Toast.LENGTH_SHORT).show()

        executor.execute { runVideoJob(record, media, isHls) }
    }

    fun retryDownload(id: String) {
        val media = retryMedia[id] ?: return
        activeRecords.remove(id)
        retryMedia.remove(id)
        persistRecords()
        startVideoStreamDownload(media)
    }

    private fun runVideoJob(record: DownloadRecord, media: VideoSnifferManager.SniffedMedia, isHls: Boolean) {
        val baseDir = context.getExternalFilesDir(null) ?: context.cacheDir
        val work = File(baseDir, "dl_tmp/${record.id}").apply { mkdirs() }
        val cancelled: () -> Boolean = {
            !activeRecords.containsKey(record.id) || record.status != Status.DOWNLOADING
        }
        val headers = StreamHeaders(media.userAgent, media.referer, media.origin, media.cookie)
        val progress = JobProgress { p -> applyProgress(record, p, isHls) }

        try {
            // file to save, the name to save it under, and its type
            val toSave = ArrayList<Triple<File, String, String>>()

            if (isHls) {
                val res = HlsDownloader.download(media.url, media.audioUrl, headers, work, progress, cancelled)
                record.adSkipped = res.adSkipped
                record.speedBytesPerSec = 0L
                record.phase = "Converting to MP4"

                val merged = File(work, "merged.mp4")
                val ok = Remux.toMp4(res.video, res.audio, merged, cancelled)
                if (cancelled()) throw DownloadCancelled()

                if (ok) {
                    toSave.add(Triple(merged, record.fileName, "video/mp4"))
                } else {
                    // Could not build one MP4: keep the joined video (and the sound, if it was separate)
                    val stem = record.fileName.substringBeforeLast('.')
                    if (res.fmp4) {
                        toSave.add(Triple(res.video, "$stem.mp4", "video/mp4"))
                    } else {
                        toSave.add(Triple(res.video, "$stem.ts", "video/mp2t"))
                    }
                    val audioFile = res.audio
                    if (audioFile != null) {
                        if (res.fmp4) {
                            toSave.add(Triple(audioFile, "${stem}_audio.m4a", "audio/mp4"))
                        } else {
                            toSave.add(Triple(audioFile, "${stem}_audio.aac", "audio/aac"))
                        }
                    }
                }
            } else {
                val out = File(work, "download.bin")
                DirectDownloader.download(media.url, headers, out, progress, cancelled)
                toSave.add(Triple(out, record.fileName, record.mimeType))
            }

            if (cancelled()) throw DownloadCancelled()
            record.phase = "Saving"
            record.speedBytesPerSec = 0L

            var first: Published? = null
            for ((file, name, mime) in toSave) {
                val pub = publishToDownloads(file, name, mime, "ZeroBrowser/Videos")
                if (first == null) first = pub
            }
            val saved = first ?: throw IOException("Could not save the file")

            record.fileName = saved.name
            record.localPath = saved.path
            record.contentUri = saved.uri
            record.mimeType = toSave.first().third
            record.downloadedBytes = saved.size
            record.totalBytes = saved.size
            record.progress = 100
            record.speedBytesPerSec = 0L
            record.phase = ""
            record.error = ""
            record.status = Status.COMPLETED
            retryMedia.remove(record.id)
            persistRecords()

            val note = if (record.adSkipped > 0) " (skipped ${record.adSkipped} ad parts)" else ""
            mainHandler.post {
                Toast.makeText(context, "Saved: ${record.fileName}$note", Toast.LENGTH_LONG).show()
            }
        } catch (_: DownloadCancelled) {
            // The person removed this download, nothing more to do.
        } catch (e: Exception) {
            if (activeRecords.containsKey(record.id)) {
                record.status = Status.FAILED
                record.speedBytesPerSec = 0L
                record.phase = ""
                record.error = friendlyError(e)
                persistRecords()
            }
        } finally {
            try {
                work.deleteRecursively()
            } catch (_: Exception) {
            }
        }
    }

    private fun friendlyError(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        return when {
            m.contains("403") ->
                "The site refused this link (403). Reload the page, play the video for a moment, then try again."
            m.contains("404") ->
                "This link no longer exists (404). Reload the page and try again."
            m.contains("timeout", ignoreCase = true) || m.contains("Unable to resolve host", ignoreCase = true) ->
                "Network problem. Check your connection and tap Retry."
            else -> m
        }
    }

    private fun applyProgress(record: DownloadRecord, p: JobProgress, isHls: Boolean) {
        val total = p.partsTotal.get()
        val done = p.partsDone.get()
        val bytes = p.bytes.get()
        record.partsTotal = total
        record.partsDone = done
        record.downloadedBytes = bytes
        record.speedBytesPerSec = p.speed
        if (p.phase.isNotEmpty()) record.phase = p.phase
        if (isHls) {
            record.progress = if (total > 0) ((done * 100) / total).coerceIn(0, 99) else 0
            record.totalBytes = if (done >= 4 && total > 0) (bytes * total) / done else -1L
        } else if (p.totalBytes > 0L) {
            record.totalBytes = p.totalBytes
            record.progress = ((bytes * 100L) / p.totalBytes).toInt().coerceIn(0, 99)
        }
    }

    /**
     * Puts a finished file into the phone's public Downloads/ZeroBrowser/Videos folder.
     * Android 10+ needs MediaStore for that. If it is not possible, the file stays in the app's own folder.
     */
    private fun publishToDownloads(src: File, displayName: String, mime: String, subFolder: String): Published {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + subFolder)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    var copied = false
                    try {
                        resolver.openOutputStream(uri)?.use { os ->
                            src.inputStream().use { it.copyTo(os, 256 * 1024) }
                        }
                        copied = true
                    } finally {
                        if (!copied) {
                            try {
                                resolver.delete(uri, null, null)
                            } catch (_: Exception) {
                            }
                        }
                    }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)

                    var finalName = displayName
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) finalName = c.getString(0) ?: displayName
                    }
                    val path = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "$subFolder/$finalName"
                    ).absolutePath
                    return Published(path, uri.toString(), finalName, src.length())
                }
            } catch (_: Exception) {
            }
        }

        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir, "ZeroBrowser")
        dir.mkdirs()
        val stem = displayName.substringBeforeLast('.')
        val extension = displayName.substringAfterLast('.', "")
        var target = File(dir, displayName)
        var n = 1
        while (target.exists()) {
            target = File(dir, "$stem($n).$extension")
            n++
        }
        if (!src.renameTo(target)) {
            src.copyTo(target, overwrite = true)
            src.delete()
        }
        return Published(target.absolutePath, "", target.name, target.length())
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
        retryMedia.remove(id)
        if (removed != null) {
            removed.status = Status.FAILED
            try {
                if (removed.contentUri.isNotEmpty()) {
                    context.contentResolver.delete(Uri.parse(removed.contentUri), null, null)
                } else if (removed.localPath.isNotEmpty()) {
                    File(removed.localPath).delete()
                }
            } catch (_: Exception) {
            }
            persistRecords()
        }
    }

    fun openFileExternally(record: DownloadRecord) {
        try {
            val uri: Uri? = when {
                record.contentUri.isNotEmpty() -> Uri.parse(record.contentUri)
                record.systemDownloadId != -1L -> {
                    val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.getUriForDownloadedFile(record.systemDownloadId)
                }
                else -> null
            }
            if (uri == null) {
                Toast.makeText(context, "Saved in Downloads/${record.fileName}", Toast.LENGTH_LONG).show()
                return
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, record.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "No app can open this. It is in Downloads/${record.fileName}", Toast.LENGTH_LONG).show()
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
                        if (rec.phase == "Converting to MP4" || rec.phase == "Saving" || rec.phase == "Reading playlist") {
                            rec.phase + "…"
                        } else {
                            val estimate = if (rec.sourceUrl.lowercase().contains("m3u8")) "~" else ""
                            val sizePart = formatBytes(rec.downloadedBytes) +
                                if (rec.totalBytes > 0L) " / $estimate${formatBytes(rec.totalBytes)}" else ""
                            val speedPart = if (rec.speedBytesPerSec > 0L) " • ${formatBytes(rec.speedBytesPerSec)}/s" else ""
                            val pctPart = if (rec.progress > 0) " (${rec.progress}%)" else ""
                            "$sizePart$speedPart$pctPart"
                        }
                    }
                    Status.COMPLETED -> {
                        val size = formatBytes(File(rec.localPath).length().coerceAtLeast(rec.downloadedBytes))
                        val adNote = if (rec.adSkipped > 0) " • ${rec.adSkipped} ad parts skipped" else ""
                        "$size • Saved$adNote"
                    }
                    Status.FAILED -> {
                        if (rec.error.isNotBlank()) "Failed: ${rec.error.take(150)}" else "Failed or cancelled"
                    }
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

                if (rec.status == Status.FAILED && retryMedia.containsKey(rec.id)) {
                    val retryBtn = TextView(context).apply {
                        text = "↻ Retry"
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        background = roundBg(Color.parseColor("#2563EB"), 24f)
                        setPadding(26, 14, 26, 14)
                        setOnClickListener {
                            retryDownload(rec.id)
                            renderList()
                        }
                    }
                    topRow.addView(retryBtn)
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

                    if (rec.partsTotal > 1 && rec.phase == "Downloading") {
                        card.addView(buildPartsMap(rec))
                    }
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

    /** Small grid of squares: green = part finished, blue = being fetched, grey = waiting. */
    private fun buildPartsMap(rec: DownloadRecord): View {
        val total = rec.partsTotal.coerceAtLeast(1)
        val cells = total.coerceAtMost(72)
        val doneCells = ((rec.partsDone.toLong() * cells) / total).toInt()
        val d = context.resources.displayMetrics.density
        val size = (7 * d).toInt()
        val gap = (3 * d).toInt()
        val perRow = 24

        val wrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14 * d).toInt() }
        }

        var row: LinearLayout? = null
        for (i in 0 until cells) {
            if (i % perRow == 0) {
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = gap }
                }
                wrap.addView(row)
            }
            val color = when {
                i < doneCells -> "#24C16B"
                i == doneCells || i == doneCells + 1 -> "#2563EB"
                else -> "#E3E6EA"
            }
            row?.addView(View(context).apply {
                background = roundBg(Color.parseColor(color), 2f * d)
                layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = gap }
            })
        }

        wrap.addView(TextView(context).apply {
            text = "${rec.partsDone} of ${rec.partsTotal} parts • joined into one video at the end"
            textSize = 11f
            setTextColor(Color.parseColor("#7A808A"))
            setPadding(0, (4 * d).toInt(), 0, 0)
        })
        return wrap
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
                    put("contentUri", r.contentUri)
                    put("error", r.error)
                    put("adSkipped", r.adSkipped)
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
                    createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                    contentUri = o.optString("contentUri", ""),
                    error = o.optString("error", ""),
                    adSkipped = o.optInt("adSkipped", 0)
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
