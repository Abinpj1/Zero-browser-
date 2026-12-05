package com.abinpj1.zerobrowser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.widget.*
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@OptIn(UnstableApi::class)
class BuiltInVideoPlayerDialog(
    private val activity: Activity,
    private val title: String,
    private val streamUrl: String,
    private val referer: String = "",
    private val origin: String = "",
    private val cookie: String = "",
    private val userAgent: String = "",
    private val isLocalFile: Boolean = false,
    private val onDownloadRequested: (() -> Unit)? = null
) {

    private var player: ExoPlayer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hudVisible = true
    private var isScreenLocked = false
    private var isLongPressSpeedActive = false
    private var baseSpeed = 1.0f
    private var backgroundAudioOn = false
    private var aspectMode = 0 // 0 = Fit, 1 = Fill (Crop), 2 = Stretch
    private var videoWidth = 16
    private var videoHeight = 9

    private class QualityOption(val height: Int, val group: TrackGroup, val index: Int)

    private var qualityOptions: List<QualityOption> = emptyList()
    private var selectedQualityHeight = 0 // 0 = Auto

    private fun speedLabel(s: Float): String =
        if (s % 1f == 0f) "${s.toInt()}×" else "$s×"

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        val originalOrientation = activity.requestedOrientation
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }

        val surfaceView = SurfaceView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        root.addView(surfaceView)

        fun applyAspectRatio() {
            val screenW = root.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
            val screenH = root.height.takeIf { it > 0 } ?: activity.resources.displayMetrics.heightPixels
            val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
            when (aspectMode) {
                0 -> { // Fit
                    val videoRatio = videoWidth.toFloat() / videoHeight.coerceAtLeast(1)
                    val screenRatio = screenW.toFloat() / screenH.coerceAtLeast(1)
                    if (videoRatio > screenRatio) {
                        lp.width = screenW
                        lp.height = (screenW / videoRatio).toInt()
                    } else {
                        lp.height = screenH
                        lp.width = (screenH * videoRatio).toInt()
                    }
                }
                1 -> { // Fill / Zoom
                    val videoRatio = videoWidth.toFloat() / videoHeight.coerceAtLeast(1)
                    val screenRatio = screenW.toFloat() / screenH.coerceAtLeast(1)
                    if (videoRatio > screenRatio) {
                        lp.height = screenH
                        lp.width = (screenH * videoRatio).toInt()
                    } else {
                        lp.width = screenW
                        lp.height = (screenW / videoRatio).toInt()
                    }
                }
                2 -> { // Stretch
                    lp.width = FrameLayout.LayoutParams.MATCH_PARENT
                    lp.height = FrameLayout.LayoutParams.MATCH_PARENT
                }
            }
            surfaceView.layoutParams = lp
        }

        val gesturePill = TextView(activity).apply {
            text = "2.0× Speed ⏩"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = glassPillBg(Color.parseColor("#CC181C24"), Color.parseColor("#24C16B"), 40f, 3)
            setPadding(34, 16, 34, 16)
            visibility = View.GONE
        }

        val topHud = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#CC0A0C12"), Color.TRANSPARENT)
            )
            setPadding(28, 28, 28, 36)
        }

        val backBtn = TextView(activity).apply {
            text = "‹"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = glassPillBg(Color.parseColor("#66181C24"), Color.parseColor("#33FFFFFF"), 40f, 2)
            layoutParams = LinearLayout.LayoutParams(88, 88)
            setOnClickListener {
                backgroundAudioOn = false
                dialog.dismiss()
            }
        }

        val titleTv = TextView(activity).apply {
            text = title
            textSize = 15f
            maxLines = 1
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(24, 0, 16, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val speedPill = TextView(activity).apply {
            text = "1×"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#24C16B"))
            background = glassPillBg(Color.parseColor("#88181C24"), Color.parseColor("#24C16B"), 32f, 2)
            setPadding(24, 12, 24, 12)
        }

        topHud.addView(backBtn)
        topHud.addView(titleTv)
        topHud.addView(speedPill)

        val centerCluster = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        fun centerCircleBtn(label: String, sizePx: Int, textSp: Float, onClick: () -> Unit) = TextView(activity).apply {
            text = label
            textSize = textSp
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = glassPillBg(Color.parseColor("#77181C24"), Color.parseColor("#33FFFFFF"), sizePx / 2f, 2)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                leftMargin = 28
                rightMargin = 28
            }
            setOnClickListener { onClick() }
        }

        val rewBtn = centerCircleBtn("«10", 110, 15f) {
            player?.let { it.seekTo((it.currentPosition - 10_000L).coerceAtLeast(0L)) }
        }
        val playPauseBtn = centerCircleBtn("❚❚", 142, 22f) {
            player?.let {
                if (it.isPlaying) it.pause() else it.play()
            }
        }
        val fwdBtn = centerCircleBtn("10»", 110, 15f) {
            player?.let {
                val target = it.currentPosition + 10_000L
                it.seekTo(if (it.duration > 0) target.coerceAtMost(it.duration) else target)
            }
        }
        centerCluster.addView(rewBtn)
        centerCluster.addView(playPauseBtn)
        centerCluster.addView(fwdBtn)

        val lockBtn = TextView(activity).apply {
            text = "🔓"
            textSize = 18f
            gravity = Gravity.CENTER
            background = glassPillBg(Color.parseColor("#88181C24"), Color.parseColor("#44FFFFFF"), 44f, 2)
            layoutParams = FrameLayout.LayoutParams(92, 92, Gravity.END or Gravity.CENTER_VERTICAL).apply {
                rightMargin = 28
            }
        }

        val bottomHud = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#DD0A0C12"), Color.TRANSPARENT)
            )
            setPadding(28, 36, 28, 28)
        }

        val seekBar = SeekBar(activity).apply {
            max = 1000
            progressDrawable.setTint(Color.parseColor("#24C16B"))
            thumb.setTint(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }

        val bottomActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val timeTv = TextView(activity).apply {
            text = "00:00 / 00:00"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        fun miniToolBtn(label: String, onClick: () -> Unit) = TextView(activity).apply {
            text = label
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = glassPillBg(Color.parseColor("#66181C24"), Color.parseColor("#33FFFFFF"), 24f, 2)
            setPadding(22, 12, 22, 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 14 }
            setOnClickListener { onClick() }
        }

        lateinit var aspectBtn: TextView
        aspectBtn = miniToolBtn("Fit") {
            aspectMode = (aspectMode + 1) % 3
            val labels = listOf("Fit", "Fill", "Stretch")
            aspectBtn.text = labels[aspectMode]
            applyAspectRatio()
        }

        lateinit var bgAudioBtn: TextView
        bgAudioBtn = miniToolBtn("🎧") {
            backgroundAudioOn = !backgroundAudioOn
            bgAudioBtn.background = glassPillBg(
                if (backgroundAudioOn) Color.parseColor("#24C16B") else Color.parseColor("#66181C24"),
                Color.parseColor("#33FFFFFF"),
                24f,
                2
            )
            Toast.makeText(
                activity,
                if (backgroundAudioOn) "Background audio ON" else "Background audio OFF",
                Toast.LENGTH_SHORT
            ).show()
        }

        val rotateBtn = miniToolBtn("🔄") {
            val isLandscape = activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
            activity.requestedOrientation = if (isLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            root.postDelayed({ applyAspectRatio() }, 250L)
        }

        lateinit var qualityBtn: TextView
        qualityBtn = miniToolBtn("Auto") {
            val exoPlayer = player
            if (exoPlayer != null && qualityOptions.isNotEmpty()) {
                val menu = PopupMenu(activity, qualityBtn)
                menu.menu.add(0, 0, 0, if (selectedQualityHeight == 0) "Auto  ✓" else "Auto")
                qualityOptions.forEachIndexed { i, q ->
                    val label = "${q.height}p" + if (selectedQualityHeight == q.height) "  ✓" else ""
                    menu.menu.add(0, i + 1, i + 1, label)
                }
                menu.setOnMenuItemClickListener { item ->
                    val params = exoPlayer.trackSelectionParameters.buildUpon()
                    if (item.itemId == 0) {
                        selectedQualityHeight = 0
                        params.clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                        qualityBtn.text = "Auto"
                    } else {
                        val q = qualityOptions[item.itemId - 1]
                        selectedQualityHeight = q.height
                        params.setOverrideForType(TrackSelectionOverride(q.group, q.index))
                        qualityBtn.text = "${q.height}p"
                    }
                    exoPlayer.trackSelectionParameters = params.build()
                    true
                }
                menu.show()
            }
        }.apply { visibility = View.GONE }

        bottomActionRow.addView(timeTv)
        bottomActionRow.addView(aspectBtn)
        bottomActionRow.addView(bgAudioBtn)
        bottomActionRow.addView(rotateBtn)
        bottomActionRow.addView(qualityBtn)

        if (!isLocalFile && onDownloadRequested != null) {
            val dlBtn = miniToolBtn("⬇") {
                onDownloadRequested.invoke()
            }.apply {
                background = glassPillBg(Color.parseColor("#24C16B"), Color.parseColor("#24C16B"), 24f, 2)
            }
            bottomActionRow.addView(dlBtn)
        }

        bottomHud.addView(seekBar)
        bottomHud.addView(bottomActionRow)

        fun setHudVisibility(visible: Boolean) {
            hudVisible = visible
            val targetAlpha = if (visible && !isScreenLocked) 1f else 0f
            val vis = if (visible && !isScreenLocked) View.VISIBLE else View.GONE
            listOf(topHud, centerCluster, bottomHud).forEach { v ->
                if (vis == View.VISIBLE) v.visibility = View.VISIBLE
                v.animate().alpha(targetAlpha).setDuration(180).setInterpolator(DecelerateInterpolator())
                    .withEndAction { if (vis == View.GONE) v.visibility = View.GONE }
                    .start()
            }
        }

        lockBtn.setOnClickListener {
            isScreenLocked = !isScreenLocked
            lockBtn.text = if (isScreenLocked) "🔒" else "🔓"
            lockBtn.background = glassPillBg(
                if (isScreenLocked) Color.parseColor("#24C16B") else Color.parseColor("#88181C24"),
                Color.parseColor("#44FFFFFF"),
                44f,
                2
            )
            setHudVisibility(!isScreenLocked)
        }

        speedPill.setOnClickListener {
            val speeds = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f)
            val menu = PopupMenu(activity, speedPill)
            speeds.forEachIndexed { i, sp ->
                menu.menu.add(0, i, i, speedLabel(sp) + if (sp == baseSpeed) "  ✓" else "")
            }
            menu.setOnMenuItemClickListener { item ->
                baseSpeed = speeds[item.itemId]
                speedPill.text = speedLabel(baseSpeed)
                player?.playbackParameters = PlaybackParameters(baseSpeed)
                true
            }
            menu.show()
        }

        var downX = 0f
        var downY = 0f
        var startVolume = 0
        var startBrightness = 0.5f
        var verticalGestureMode = 0
        var horizontalSeeking = false
        var seekStartPos = 0L
        var seekTargetPos = 0L
        var scaleAccum = 1f

        val scaleDetector = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaleAccum = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                scaleAccum *= detector.scaleFactor
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (scaleAccum > 1.1f) {
                    aspectMode = 1
                } else if (scaleAccum < 0.9f) {
                    aspectMode = 0
                } else {
                    return
                }
                val labels = listOf("Fit", "Fill", "Stretch")
                aspectBtn.text = labels[aspectMode]
                applyAspectRatio()
            }
        })

        val gestureDetector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (isScreenLocked) {
                    lockBtn.visibility = View.VISIBLE
                    return true
                }
                setHudVisibility(!hudVisible)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (isScreenLocked) return true
                val p = player ?: return true
                val isLeft = e.x < root.width / 2f
                if (isLeft) {
                    p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L))
                    showGestureToast(gesturePill, "« Rewind 10s")
                } else {
                    val target = p.currentPosition + 10_000L
                    p.seekTo(if (p.duration > 0) target.coerceAtMost(p.duration) else target)
                    showGestureToast(gesturePill, "Forward 10s »")
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (isScreenLocked) return
                isLongPressSpeedActive = true
                player?.playbackParameters = PlaybackParameters(2.0f)
                gesturePill.text = "2.0× Speed ⏩"
                gesturePill.visibility = View.VISIBLE
            }
        })

        val audioManager = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        root.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            scaleDetector.onTouchEvent(event)
            if (isScreenLocked) return@setOnTouchListener true
            if (scaleDetector.isInProgress) return@setOnTouchListener true

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    verticalGestureMode = 0
                    horizontalSeeking = false
                    startVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    startBrightness = dialog.window?.attributes?.screenBrightness?.takeIf { it >= 0f } ?: 0.5f
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isLongPressSpeedActive) {
                        val dx = event.x - downX
                        val dy = downY - event.y
                        if (!horizontalSeeking && verticalGestureMode == 0 && abs(dx) > 42f && abs(dx) > abs(dy) * 1.4f) {
                            val p = player
                            if (p != null && p.duration > 0L) {
                                horizontalSeeking = true
                                seekStartPos = p.currentPosition
                            }
                        }
                        if (horizontalSeeking) {
                            val p = player
                            if (p != null) {
                                val dur = p.duration.coerceAtLeast(1L)
                                seekTargetPos = (seekStartPos + (dx / root.width.coerceAtLeast(1)) * 90_000f)
                                    .toLong().coerceIn(0L, dur)
                                val diffSec = (seekTargetPos - seekStartPos) / 1000L
                                val sign = if (diffSec >= 0L) "+" else "-"
                                gesturePill.text = "${formatTime(seekTargetPos)}  ($sign${abs(diffSec)}s)"
                                gesturePill.visibility = View.VISIBLE
                            }
                        }
                        if (!horizontalSeeking && verticalGestureMode == 0 && abs(dy) > 42f && abs(dy) > abs(dx) * 1.4f) {
                            verticalGestureMode = if (downX < root.width / 2f) 1 else 2
                        }
                        if (verticalGestureMode == 1) {
                            val delta = dy / (root.height * 0.65f)
                            val newBright = (startBrightness + delta).coerceIn(0.05f, 1.0f)
                            val lp = dialog.window?.attributes
                            if (lp != null) {
                                lp.screenBrightness = newBright
                                dialog.window?.attributes = lp
                            }
                            gesturePill.text = "☀ Brightness ${(newBright * 100).toInt()}%"
                            gesturePill.visibility = View.VISIBLE
                        } else if (verticalGestureMode == 2) {
                            val deltaSteps = ((dy / (root.height * 0.65f)) * maxVol).toInt()
                            val newVol = (startVolume + deltaSteps).coerceIn(0, maxVol)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
                            gesturePill.text = "🔊 Volume ${((newVol * 100f) / maxVol).toInt()}%"
                            gesturePill.visibility = View.VISIBLE
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (horizontalSeeking) {
                        horizontalSeeking = false
                        if (event.actionMasked == MotionEvent.ACTION_UP) player?.seekTo(seekTargetPos)
                        mainHandler.postDelayed({ gesturePill.visibility = View.GONE }, 500L)
                    }
                    if (isLongPressSpeedActive) {
                        isLongPressSpeedActive = false
                        player?.playbackParameters = PlaybackParameters(baseSpeed)
                        gesturePill.visibility = View.GONE
                    } else if (verticalGestureMode != 0) {
                        verticalGestureMode = 0
                        mainHandler.postDelayed({ gesturePill.visibility = View.GONE }, 500L)
                    }
                }
            }
            true
        }

        val spinner = ProgressBar(activity).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
            visibility = View.GONE
        }
        root.addView(spinner, FrameLayout.LayoutParams(120, 120, Gravity.CENTER))

        val errorTv = TextView(activity).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(48, 32, 48, 32)
            background = glassPillBg(Color.parseColor("#CC181C24"), Color.parseColor("#E53935"), 36f, 3)
            visibility = View.GONE
        }
        root.addView(
            errorTv,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        // --- Build ExoPlayer with Referer, Origin, Cookie & User-Agent ---
        val okClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val headers = mutableMapOf<String, String>()
        if (referer.isNotBlank()) headers["Referer"] = referer
        if (origin.isNotBlank()) headers["Origin"] = origin
        if (cookie.isNotBlank()) headers["Cookie"] = cookie

        val httpFactory = OkHttpDataSource.Factory(okClient)
            .setDefaultRequestProperties(headers)
            .apply {
                if (userAgent.isNotBlank()) setUserAgent(userAgent)
            }

        val dataSourceFactory = DefaultDataSource.Factory(activity, httpFactory)
        val exo = ExoPlayer.Builder(activity)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        player = exo
        exo.setAudioAttributes(AudioAttributes.DEFAULT, true)
        exo.setHandleAudioBecomingNoisy(true)
        exo.setVideoSurfaceView(surfaceView)

        val uri = when {
            streamUrl.startsWith("content://") -> Uri.parse(streamUrl)
            isLocalFile -> Uri.fromFile(File(streamUrl))
            else -> Uri.parse(streamUrl)
        }
        exo.setMediaItem(MediaItem.fromUri(uri))
        exo.prepare()
        exo.playWhenReady = true

        errorTv.setOnClickListener {
            errorTv.visibility = View.GONE
            exo.prepare()
            exo.play()
        }

        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPauseBtn.text = if (isPlaying) "❚❚" else "▶"
            }

            override fun onPlaybackStateChanged(state: Int) {
                val buffering = state == Player.STATE_BUFFERING
                spinner.visibility = if (buffering) View.VISIBLE else View.GONE
                playPauseBtn.visibility = if (buffering) View.INVISIBLE else View.VISIBLE
                if (state == Player.STATE_READY) errorTv.visibility = View.GONE
            }

            override fun onPlayerError(error: PlaybackException) {
                spinner.visibility = View.GONE
                playPauseBtn.visibility = View.VISIBLE
                errorTv.text = "Can't play this video\n(${error.errorCodeName})\n\nTap to try again"
                errorTv.visibility = View.VISIBLE
            }

            override fun onTracksChanged(tracks: Tracks) {
                val best = HashMap<Int, QualityOption>()
                val bitrates = HashMap<Int, Int>()
                for (g in tracks.groups) {
                    if (g.type != C.TRACK_TYPE_VIDEO) continue
                    for (i in 0 until g.length) {
                        if (!g.isTrackSupported(i)) continue
                        val f = g.getTrackFormat(i)
                        if (f.height <= 0) continue
                        val old = bitrates[f.height]
                        if (old == null || f.bitrate > old) {
                            bitrates[f.height] = f.bitrate
                            best[f.height] = QualityOption(f.height, g.mediaTrackGroup, i)
                        }
                    }
                }
                qualityOptions = best.values.sortedByDescending { it.height }
                qualityBtn.visibility = if (qualityOptions.size >= 2) View.VISIBLE else View.GONE
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    applyAspectRatio()
                }
            }
        })

        var isScrubbing = false
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = exo.duration.coerceAtLeast(1L)
                    val pos = (dur * progress) / 1000L
                    timeTv.text = "${formatTime(pos)} / ${formatTime(dur)}"
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { isScrubbing = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                isScrubbing = false
                val dur = exo.duration.coerceAtLeast(1L)
                exo.seekTo((dur * (sb?.progress ?: 0)) / 1000L)
            }
        })

        val progressLoop = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val dur = exo.duration
                val pos = exo.currentPosition
                if (!isScrubbing && dur > 0L) {
                    seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                    timeTv.text = "${formatTime(pos)} / ${formatTime(dur)}"
                }
                mainHandler.postDelayed(this, 400L)
            }
        }
        mainHandler.post(progressLoop)

        root.addView(
            topHud,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )
        root.addView(
            gesturePill,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = 110
            }
        )
        root.addView(
            centerCluster,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        root.addView(lockBtn)
        root.addView(
            bottomHud,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )

        dialog.setOnDismissListener {
            mainHandler.removeCallbacks(progressLoop)
            if (!backgroundAudioOn) {
                exo.stop()
                exo.release()
                player = null
            }
            activity.requestedOrientation = originalOrientation
        }

        dialog.setContentView(root)
        dialog.show()
    }

    private fun showGestureToast(pill: TextView, text: String) {
        pill.text = text
        pill.visibility = View.VISIBLE
        mainHandler.removeCallbacksAndMessages(pill)
        mainHandler.postDelayed({
            if (!isLongPressSpeedActive) pill.visibility = View.GONE
        }, 750L)
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun glassPillBg(fill: Int, stroke: Int, radius: Float, width: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius
        setStroke(width, stroke)
    }
}
