package com.abinpj1.zerobrowser

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        const val HOME_INTERNAL_URL = "zero://home"
        const val HOME_BASE_URL = "https://zero.home/"
    }

    data class TabItem(
        val id: Long = System.nanoTime(),
        val webView: WebView,
        val isPrivate: Boolean = false,
        var title: String = "Home",
        var url: String = HOME_INTERNAL_URL
    )

    data class BookmarkItem(
        val title: String,
        val url: String
    )

    data class HistoryItem(
        val title: String,
        val url: String,
        val time: Long
    )

    private lateinit var adBlock: AdBlockEngine
    private lateinit var videoSniffer: VideoSnifferManager
    private lateinit var downloadHelper: DownloadManagerHelper

    private lateinit var webContainer: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var urlBar: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var tabCountBtn: TextView
    private lateinit var engineBadge: TextView
    private lateinit var refreshPill: TextView
    private lateinit var mediaSniffPill: TextView

    private val tabs = mutableListOf<TabItem>()
    private var activeIndex = 0
    private var lastTouchTime = 0L
    private var lastBarToggleTime = 0L
    private var barsVisible = true

    private var pullStartY = 0f
    private var isPullingRefresh = false
    private var pullReadyToTrigger = false

    private val prefs by lazy { getSharedPreferences("zero_prefs", MODE_PRIVATE) }

    private var adBlockOn
        get() = prefs.getBoolean("adblock", true)
        set(v) = prefs.edit().putBoolean("adblock", v).apply()

    private var popupBlockOn
        get() = prefs.getBoolean("popup_block", true)
        set(v) = prefs.edit().putBoolean("popup_block", v).apply()

    private var block3pCookies
        get() = prefs.getBoolean("block_3p_cookies", true)
        set(v) = prefs.edit().putBoolean("block_3p_cookies", v).apply()

    private var lockPrivateTabs
        get() = prefs.getBoolean("lock_private", false)
        set(v) = prefs.edit().putBoolean("lock_private", v).apply()

    private var homeBgCustomDataUrl
        get() = prefs.getString("home_bg_custom", "") ?: ""
        set(v) = prefs.edit().putString("home_bg_custom", v).apply()

    private var isPrivateUnlocked = false

    private val extraCosmeticJs = """
        (function() {
            if (document.getElementById('__zero_extra_cosmetic')) return;
            const st = document.createElement('style');
            st.id = '__zero_extra_cosmetic';
            st.textContent = 'a[href*="gotaku"], [href*="gotaku"], [class*="promo-banner"], [class*="ad-slot"] { display: none !important; }';
            (document.head || document.documentElement).appendChild(st);
        })();
    """.trimIndent()

    // Passive JS hook for fetch / XHR / <video> elements + YouTube player response extraction
    private val mediaSnifferHookJs = """
        (function() {
            if (!window.__zeroMediaHooked) {
                window.__zeroMediaHooked = true;
                const checkAndReport = (u) => {
                    try {
                        if (!u || typeof u !== 'string') return;
                        const abs = new URL(u, location.href).href;
                        if (!abs.startsWith('http')) return;
                        const l = abs.toLowerCase();
                        if (l.includes('googlevideo.com') || l.includes('youtube.com')) return;
                        if (l.includes('.m3u8') || l.includes('.mp4') || l.includes('.mpd') ||
                            l.includes('/manifest') || l.includes('/master') || l.includes('/playlist')) {
                            if (window.ZeroHome && window.ZeroHome.reportMedia) {
                                window.ZeroHome.reportMedia(abs, location.href);
                            }
                        }
                    } catch (e) {}
                };
                const origFetch = window.fetch;
                if (origFetch) {
                    window.fetch = function(input, init) {
                        checkAndReport(typeof input === 'string' ? input : (input && input.url));
                        return origFetch.apply(this, arguments);
                    };
                }
                const origOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                    checkAndReport(url);
                    return origOpen.apply(this, arguments);
                };
                setInterval(() => {
                    document.querySelectorAll('video, source').forEach(el => {
                        if (el.currentSrc) checkAndReport(el.currentSrc);
                        if (el.src) checkAndReport(el.src);
                    });
                }, 2000);
            }
            if (location.hostname.includes('youtube.com')) {
                try {
                    const pr = window.ytInitialPlayerResponse;
                    const vid = pr && pr.videoDetails && pr.videoDetails.videoId;
                    if (vid && window.__zeroLastYtId !== vid && window.ZeroHome && window.ZeroHome.reportYouTubeJson) {
                        window.__zeroLastYtId = vid;
                        window.ZeroHome.reportYouTubeJson(JSON.stringify(pr), location.href);
                    }
                } catch (e) {}
            }
        })();
    """.trimIndent()

    private fun isHomeUrl(u: String?): Boolean {
        if (u.isNullOrBlank()) return false
        val clean = u.trimEnd('/')
        return clean == HOME_INTERNAL_URL || clean == HOME_BASE_URL.trimEnd('/')
    }

    private val pickWallpaperLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes != null && bytes.size < 4_500_000) {
                    val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                    val mime = contentResolver.getType(uri) ?: "image/jpeg"
                    homeBgCustomDataUrl = "data:$mime;base64,$b64"
                    reloadHomeTabs()
                    Toast.makeText(this, "Homepage wallpaper updated", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Pick an image under 4 MB", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {
                Toast.makeText(this, "Could not load image", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        adBlock = AdBlockEngine(this)
        videoSniffer = VideoSnifferManager()
        downloadHelper = DownloadManagerHelper(this)
        buildMainUi()

        val incomingUrl = intent?.dataString
        if (!incomingUrl.isNullOrBlank()) {
            restoreSavedTabs(switchToRestored = false)
            createNewTab(incomingUrl, isPrivate = false)
        } else if (!restoreSavedTabs(switchToRestored = true)) {
            createNewTab(HOME_INTERNAL_URL, isPrivate = false)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = currentTab()?.webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else if (tabs.size > 1) {
                    closeTab(activeIndex)
                } else {
                    finish()
                }
            }
        })
    }

    override fun onPause() {
        super.onPause()
        persistOpenTabs()
    }

    override fun onStop() {
        super.onStop()
        persistOpenTabs()
    }

    private fun persistOpenTabs() {
        try {
            val normalTabs = tabs.filter { !it.isPrivate }
            if (normalTabs.isEmpty()) {
                prefs.edit().remove("saved_tabs_json").putInt("saved_active_tab", 0).apply()
                return
            }
            val arr = JSONArray()
            var savedActive = 0
            val current = currentTab()
            normalTabs.forEachIndexed { idx, tab ->
                if (tab == current) savedActive = idx
                val safeUrl = if (isHomeUrl(tab.url)) HOME_INTERNAL_URL else tab.url
                arr.put(JSONObject().apply {
                    put("url", safeUrl)
                    put("title", tab.title)
                })
            }
            prefs.edit()
                .putString("saved_tabs_json", arr.toString())
                .putInt("saved_active_tab", savedActive)
                .apply()
        } catch (_: Exception) {
        }
    }

    private fun restoreSavedTabs(switchToRestored: Boolean): Boolean {
        val raw = prefs.getString("saved_tabs_json", null) ?: return false
        return try {
            val arr = JSONArray(raw)
            if (arr.length() == 0) return false
            val targetIdx = prefs.getInt("saved_active_tab", 0).coerceIn(0, arr.length() - 1)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val url = obj.optString("url", HOME_INTERNAL_URL).ifBlank { HOME_INTERNAL_URL }
                val title = obj.optString("title", "Home")
                createNewTab(url, isPrivate = false, autoSwitch = false, initialTitle = title)
            }
            if (switchToRestored && tabs.isNotEmpty()) {
                switchToTab(targetIdx.coerceIn(0, tabs.lastIndex))
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildMainUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F2F4F7"))
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2F4F7"))
            elevation = 8f
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 18, 24, 18)
        }

        val pillContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundBg(Color.WHITE, 50f)
            elevation = 4f
            setPadding(24, 8, 20, 8)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        engineBadge = TextView(this).apply {
            text = "G"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            background = roundBg(Color.parseColor("#EAECEF"), 30f)
            setPadding(22, 10, 22, 10)
        }

        urlBar = EditText(this).apply {
            hint = "Search Google or enter URL"
            textSize = 15f
            setTextColor(Color.parseColor("#111111"))
            setHintTextColor(Color.parseColor("#8E9299"))
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(24, 16, 12, 16)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_GO
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnFocusChangeListener { _, hasFocus ->
                pillContainer.animate()
                    .scaleX(if (hasFocus) 1.02f else 1f)
                    .scaleY(if (hasFocus) 1.02f else 1f)
                    .setDuration(160)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
                if (hasFocus && isHomeUrl(text.toString())) {
                    setText("")
                }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) {
                    loadInput(text.toString())
                    hideKeyboard()
                    true
                } else false
            }
        }

        val reloadQuickBtn = TextView(this).apply {
            text = "↻"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#333333"))
            setPadding(12, 8, 12, 8)
            attachBounceClick {
                val tab = currentTab() ?: return@attachBounceClick
                if (isHomeUrl(tab.url)) {
                    loadUrlInTab(tab, HOME_INTERNAL_URL)
                } else {
                    tab.webView.reload()
                }
            }
        }

        val shieldQuickBtn = TextView(this).apply {
            text = "🛡"
            textSize = 16f
            setPadding(10, 8, 8, 8)
            attachBounceClick { openHyperSettingsDialog() }
        }

        pillContainer.addView(engineBadge)
        pillContainer.addView(urlBar)
        pillContainer.addView(reloadQuickBtn)
        pillContainer.addView(shieldQuickBtn)
        topRow.addView(pillContainer)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 6)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#24C16B"))
            max = 100
        }

        topBar.addView(topRow)
        topBar.addView(progressBar)

        webContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        refreshPill = TextView(this).apply {
            text = "↓ Pull to refresh"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBg(Color.parseColor("#181C24"), 44f)
            elevation = 14f
            setPadding(34, 18, 34, 18)
            alpha = 0f
            translationY = 0f
            visibility = View.GONE
        }

        mediaSniffPill = TextView(this).apply {
            text = "⬇ Media (1)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBorderBg(Color.parseColor("#181C24"), Color.parseColor("#24C16B"), 44f, 4)
            elevation = 16f
            setPadding(32, 18, 32, 18)
            visibility = View.GONE
            attachBounceClick { openDetectedMediaSheet() }
        }

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.WHITE)
            elevation = 12f
            setPadding(16, 14, 16, 14)
        }

        fun navIcon(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1A1A1A"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(0, 12, 0, 12)
            attachBounceClick(onClick)
        }

        tabCountBtn = TextView(this).apply {
            text = "1"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            background = roundBorderBg(Color.TRANSPARENT, Color.parseColor("#111111"), 16f, 4)
            layoutParams = LinearLayout.LayoutParams(72, 72)
            attachBounceClick { openTabSwitcherDialog() }
        }

        val tabWrapper = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(tabCountBtn, FrameLayout.LayoutParams(72, 72, Gravity.CENTER))
        }

        bottomBar.addView(navIcon("‹") { currentTab()?.webView?.takeIf { it.canGoBack() }?.goBack() })
        bottomBar.addView(navIcon("›") { currentTab()?.webView?.takeIf { it.canGoForward() }?.goForward() })
        bottomBar.addView(navIcon("⌂") { currentTab()?.let { loadUrlInTab(it, HOME_INTERNAL_URL) } })
        bottomBar.addView(tabWrapper)
        bottomBar.addView(navIcon("☰") { openHyperSettingsDialog() })

        root.addView(webContainer)
        root.addView(
            refreshPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        )
        root.addView(
            mediaSniffPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = 32
                bottomMargin = 165
            }
        )
        root.addView(
            topBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )
        root.addView(
            bottomBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        setContentView(root)
    }

    private fun updateMediaPillForCurrentTab() {
        val tab = currentTab() ?: return
        val mediaList = videoSniffer.getMediaForTab(tab.id)
        if (mediaList.isEmpty() || isHomeUrl(tab.url)) {
            mediaSniffPill.visibility = View.GONE
        } else {
            mediaSniffPill.text = "⬇ Media (${mediaList.size})"
            if (mediaSniffPill.visibility != View.VISIBLE) {
                mediaSniffPill.alpha = 0f
                mediaSniffPill.scaleX = 0.85f
                mediaSniffPill.scaleY = 0.85f
                mediaSniffPill.visibility = View.VISIBLE
                mediaSniffPill.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(200)
                    .setInterpolator(OvershootInterpolator(2.0f))
                    .start()
            }
        }
    }

    private fun openDetectedMediaSheet() {
        val tab = currentTab() ?: return
        val items = videoSniffer.getMediaForTab(tab.id)
        if (items.isEmpty()) return

        val dialog = Dialog(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.parseColor("#F2F4F7"), 44f)
            setPadding(36, 36, 36, 36)
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 20)
        }
        val heading = TextView(this).apply {
            text = "Verified Videos (${items.size})"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val downloadsShortcut = TextView(this).apply {
            text = "Downloads ›"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#24C16B"))
            setPadding(16, 8, 8, 8)
            setOnClickListener {
                dialog.dismiss()
                openDownloadsScreen()
            }
        }
        headerRow.addView(heading)
        headerRow.addView(downloadsShortcut)
        container.addView(headerRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.55f).toInt()
            )
        }
        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        items.forEach { media ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(Color.WHITE, 32f)
                setPadding(28, 22, 28, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }

            val titleTv = TextView(this).apply {
                text = media.title
                textSize = 14f
                maxLines = 2
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#141414"))
            }

            val urlPreview = TextView(this).apply {
                text = media.url.take(56)
                textSize = 11f
                maxLines = 1
                setTextColor(Color.parseColor("#7A808A"))
                setPadding(0, 4, 0, 14)
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            val playBtn = TextView(this).apply {
                text = "▶ Play (2×)"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = roundBg(Color.parseColor("#181C24"), 24f)
                setPadding(28, 14, 28, 14)
                setOnClickListener {
                    dialog.dismiss()
                    BuiltInVideoPlayerDialog(
                        activity = this@MainActivity,
                        title = media.title,
                        streamUrl = media.url,
                        referer = media.referer,
                        origin = media.origin,
                        cookie = media.cookie,
                        userAgent = media.userAgent,
                        isLocalFile = false,
                        onDownloadRequested = { downloadHelper.startVideoStreamDownload(media) }
                    ).show()
                }
            }

            val dlBtn = TextView(this).apply {
                text = "⬇ Download"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                background = roundBg(Color.parseColor("#24C16B"), 24f)
                setPadding(28, 14, 28, 14)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = 14 }
                setOnClickListener {
                    dialog.dismiss()
                    downloadHelper.startVideoStreamDownload(media)
                }
            }

            btnRow.addView(playBtn)
            btnRow.addView(dlBtn)
            card.addView(titleTv)
            card.addView(urlPreview)
            card.addView(btnRow)
            listCol.addView(card)
        }

        scroll.addView(listCol)
        container.addView(scroll)

        dialog.setContentView(container)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    private fun openDownloadsScreen() {
        downloadHelper.openDownloadsDialog { localVideoRecord ->
            BuiltInVideoPlayerDialog(
                activity = this,
                title = localVideoRecord.title,
                streamUrl = localVideoRecord.localPath,
                isLocalFile = true
            ).show()
        }
    }

    private fun View.attachBounceClick(action: () -> Unit) {
        setOnClickListener {
            animate().scaleX(0.84f).scaleY(0.84f).setDuration(75).withEndAction {
                animate().scaleX(1f).scaleY(1f).setDuration(150)
                    .setInterpolator(OvershootInterpolator(2.2f)).start()
                action()
            }.start()
        }
    }

    private fun setBarsVisible(show: Boolean, force: Boolean = false) {
        if (barsVisible == show) return
        val now = System.currentTimeMillis()
        if (!force && now - lastBarToggleTime < 260L) return
        lastBarToggleTime = now
        barsVisible = show

        val topTarget = if (show) 0f else -topBar.height.toFloat()
        val bottomTarget = if (show) 0f else bottomBar.height.toFloat()
        val interp = DecelerateInterpolator()

        topBar.animate()
            .translationY(topTarget)
            .setDuration(200)
            .setInterpolator(interp)
            .start()

        bottomBar.animate()
            .translationY(bottomTarget)
            .setDuration(200)
            .setInterpolator(interp)
            .start()
    }

    private fun resetPullIndicator() {
        isPullingRefresh = false
        pullReadyToTrigger = false
        refreshPill.animate()
            .translationY(topBar.height.toFloat() - 30f)
            .alpha(0f)
            .setDuration(180)
            .withEndAction { refreshPill.visibility = View.GONE }
            .start()
    }

    private fun injectSafeAreaPadding(view: WebView?) {
        val density = resources.displayMetrics.density
        val topDp = ((topBar.height / density).toInt()).coerceAtLeast(56)
        val botDp = ((bottomBar.height / density).toInt()).coerceAtLeast(52)
        val js = """
            (function() {
                if (document.getElementById('__zero_safe_pad')) return;
                const st = document.createElement('style');
                st.id = '__zero_safe_pad';
                st.textContent = 'html { scroll-padding-top: ${topDp}px; } body { padding-top: ${topDp}px !important; padding-bottom: ${botDp}px !important; }';
                (document.head || document.documentElement).appendChild(st);
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    inner class ZeroHomeBridge(
        private val ownerTabId: Long,
        private val defaultUa: String
    ) {
        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread { loadInput(url) }
        }

        @JavascriptInterface
        fun reportMedia(mediaUrl: String, frameUrl: String) {
            val tabSnapshot = tabs.find { it.id == ownerTabId }
            videoSniffer.reportFromJs(
                tabId = ownerTabId,
                pageTitle = tabSnapshot?.title ?: "Stream",
                frameUrl = frameUrl,
                rawMediaUrl = mediaUrl,
                defaultUserAgent = defaultUa
            ) {
                runOnUiThread {
                    if (currentTab()?.id == ownerTabId) {
                        updateMediaPillForCurrentTab()
                    }
                }
            }
        }

        @JavascriptInterface
        fun reportYouTubeJson(jsonRaw: String, pageUrl: String) {
            val tabSnapshot = tabs.find { it.id == ownerTabId }
            videoSniffer.reportYouTubePlayerJson(
                tabId = ownerTabId,
                pageTitle = tabSnapshot?.title ?: "YouTube Video",
                pageUrl = pageUrl,
                playerJsonRaw = jsonRaw,
                defaultUserAgent = defaultUa
            ) {
                runOnUiThread {
                    if (currentTab()?.id == ownerTabId) {
                        updateMediaPillForCurrentTab()
                    }
                }
            }
        }

        @JavascriptInterface
        fun addBookmark(title: String, url: String) {
            runOnUiThread {
                val normalized = normalizeUrl(url)
                if (isHomeUrl(normalized)) return@runOnUiThread
                val cleanTitle = title.trim().ifEmpty {
                    Uri.parse(normalized).host?.removePrefix("www.") ?: "Site"
                }
                val list = getBookmarks().toMutableList()
                val alreadyExists = list.any { it.url.trimEnd('/').equals(normalized.trimEnd('/'), ignoreCase = true) }
                if (!alreadyExists) {
                    list.add(BookmarkItem(cleanTitle, normalized))
                    saveBookmarks(list)
                }
                reloadHomeTabs()
            }
        }

        @JavascriptInterface
        fun removeBookmark(index: Int) {
            runOnUiThread {
                val list = getBookmarks().toMutableList()
                if (index in list.indices) {
                    list.removeAt(index)
                    saveBookmarks(list)
                    reloadHomeTabs()
                }
            }
        }

        @JavascriptInterface
        fun pickWallpaper() {
            runOnUiThread { pickWallpaperLauncher.launch("image/*") }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createNewTab(
        url: String,
        isPrivate: Boolean,
        autoSwitch: Boolean = true,
        initialTitle: String = "Home"
    ) {
        val tabId = System.nanoTime()
        val wv = WebView(this).apply {
            val defaultUa = settings.userAgentString
            addJavascriptInterface(ZeroHomeBridge(tabId, defaultUa), "ZeroHome")

            setDownloadListener { dlUrl, userAgent, contentDisposition, mimeType, _ ->
                val cookie = try {
                    CookieManager.getInstance().getCookie(dlUrl)
                } catch (_: Exception) {
                    null
                }
                downloadHelper.enqueueBrowserFileDownload(
                    url = dlUrl,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimeType = mimeType,
                    cookie = cookie
                )
            }

            setOnTouchListener { _, event ->
                val tabUrl = currentTab()?.url ?: ""
                val canPull = !isHomeUrl(tabUrl) && tabUrl.startsWith("http") && scrollY == 0

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        pullStartY = event.rawY
                        isPullingRefresh = canPull
                        pullReadyToTrigger = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (scrollY > 0 && isPullingRefresh) {
                            resetPullIndicator()
                        } else if (isPullingRefresh && scrollY == 0) {
                            val deltaY = event.rawY - pullStartY
                            if (deltaY > 36f) {
                                val pullDistance = ((deltaY - 36f) * 0.45f).coerceAtMost(130f)
                                if (refreshPill.visibility != View.VISIBLE) {
                                    refreshPill.visibility = View.VISIBLE
                                }
                                refreshPill.translationY = topBar.height.toFloat() + pullDistance - 24f
                                refreshPill.alpha = (pullDistance / 75f).coerceIn(0f, 1f)

                                val ready = deltaY > 210f
                                if (ready != pullReadyToTrigger) {
                                    pullReadyToTrigger = ready
                                    refreshPill.text = if (ready) "↻ Release to refresh" else "↓ Pull to refresh"
                                    refreshPill.background = roundBg(
                                        if (ready) Color.parseColor("#24C16B") else Color.parseColor("#181C24"),
                                        44f
                                    )
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            lastTouchTime = System.currentTimeMillis()
                            if (isPullingRefresh && pullReadyToTrigger && scrollY == 0) {
                                reload()
                            }
                        }
                        if (isPullingRefresh || refreshPill.visibility == View.VISIBLE) {
                            resetPullIndicator()
                        }
                    }
                }
                false
            }

            setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                val dy = scrollY - oldScrollY
                if (scrollY <= 16) {
                    setBarsVisible(true, force = true)
                } else if (dy > 32 && !urlBar.hasFocus()) {
                    setBarsVisible(false)
                } else if (dy < -32) {
                    setBarsVisible(true)
                }
            }

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = !isPrivate
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                setSupportMultipleWindows(false)
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                if (isPrivate) cacheMode = WebSettings.LOAD_NO_CACHE
            }

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, !block3pCookies)

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    if (currentTab()?.webView == view) {
                        progressBar.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
                        progressBar.progress = newProgress
                    }
                    if (newProgress in 20..100 && !isHomeUrl(currentTab()?.url)) {
                        view?.evaluateJavascript(mediaSnifferHookJs, null)
                        if (adBlockOn) {
                            view?.evaluateJavascript(adBlock.earlyShieldJs, null)
                            view?.evaluateJavascript(extraCosmeticJs, null)
                        }
                    }
                }

                override fun onReceivedTitle(view: WebView?, title: String?) {
                    val t = tabs.find { it.webView == view }
                    if (t != null && !isHomeUrl(t.url) && !title.isNullOrBlank()) {
                        t.title = title
                        if (!t.isPrivate && t.url.startsWith("http")) {
                            recordHistory(title, t.url)
                        }
                        persistOpenTabs()
                    }
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    if (popupBlockOn) {
                        adBlock.recordPopupBlocked()
                        return false
                    }
                    return super.onCreateWindow(view, isDialog, isUserGesture, resultMsg)
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                    val tab = tabs.find { it.webView == view }
                    val actualUrl = if (pageUrl == "about:blank" || isHomeUrl(pageUrl) || (tab != null && isHomeUrl(tab.url) && pageUrl == HOME_BASE_URL)) {
                        HOME_INTERNAL_URL
                    } else {
                        pageUrl ?: ""
                    }
                    if (tab != null && tab.url != actualUrl) {
                        videoSniffer.clearTab(tab.id)
                    }
                    tab?.url = actualUrl
                    persistOpenTabs()

                    if (!isHomeUrl(actualUrl)) {
                        view?.evaluateJavascript(mediaSnifferHookJs, null)
                        if (adBlockOn) {
                            view?.evaluateJavascript(adBlock.earlyShieldJs, null)
                            view?.evaluateJavascript(extraCosmeticJs, null)
                        }
                    }

                    if (currentTab()?.webView == view) {
                        setBarsVisible(true, force = true)
                        updateMediaPillForCurrentTab()
                        if (!urlBar.hasFocus()) {
                            val display = if (isHomeUrl(actualUrl)) "" else actualUrl
                            urlBar.setText(if (isPrivate && display.isNotEmpty()) "🕶 $display" else display)
                        }
                    }
                }

                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                    val tab = tabs.find { it.webView == view }
                    if (!isHomeUrl(tab?.url) && !isHomeUrl(pageUrl)) {
                        injectSafeAreaPadding(view)
                        view?.evaluateJavascript(mediaSnifferHookJs, null)
                        if (adBlockOn) {
                            view?.evaluateJavascript(adBlock.earlyShieldJs, null)
                            view?.evaluateJavascript(adBlock.dynamicCosmeticAndYtJs, null)
                            view?.evaluateJavascript(extraCosmeticJs, null)
                        }
                        if (tab != null && !tab.isPrivate && tab.url.startsWith("http")) {
                            recordHistory(tab.title, tab.url)
                        }
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val targetUri = request?.url ?: return false
                    val scheme = targetUri.scheme?.lowercase() ?: return false

                    if (scheme != "http" && scheme != "https") {
                        if (popupBlockOn && System.currentTimeMillis() - lastTouchTime > 1200) {
                            adBlock.recordPopupBlocked()
                            return true
                        }
                        return try {
                            startActivity(Intent(Intent.ACTION_VIEW, targetUri))
                            true
                        } catch (_: Exception) {
                            true
                        }
                    }

                    if (popupBlockOn) {
                        val newHost = targetUri.host ?: ""
                        if (adBlockOn && adBlock.isBlocked(newHost)) {
                            adBlock.recordPopupBlocked()
                            return true
                        }
                        if (!request.hasGesture() && System.currentTimeMillis() - lastTouchTime > 1200) {
                            val currentHost = Uri.parse(view?.url ?: "").host ?: ""
                            if (currentHost.isNotEmpty() && newHost != currentHost) {
                                adBlock.recordPopupBlocked()
                                return true
                            }
                        }
                    }
                    return false
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (request != null) {
                        val fullUrl = request.url?.toString() ?: return null
                        val host = request.url?.host ?: return null

                        if (adBlockOn && adBlock.isUrlBlocked(fullUrl, host)) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }

                        val tabSnapshot = tabs.find { it.id == tabId }
                        videoSniffer.inspectRequest(
                            tabId = tabId,
                            pageTitle = tabSnapshot?.title ?: "Stream",
                            pageUrl = tabSnapshot?.url ?: "",
                            defaultUserAgent = defaultUa,
                            request = request
                        ) {
                            runOnUiThread {
                                if (currentTab()?.id == tabId) {
                                    updateMediaPillForCurrentTab()
                                }
                            }
                        }
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
        }

        val tab = TabItem(id = tabId, webView = wv, isPrivate = isPrivate, title = initialTitle, url = url)
        tabs.add(tab)
        tabCountBtn.text = tabs.size.toString()
        if (autoSwitch) {
            switchToTab(tabs.lastIndex)
        }
        loadUrlInTab(tab, url)
        persistOpenTabs()
    }

    private fun loadUrlInTab(tab: TabItem, targetUrl: String) {
        videoSniffer.clearTab(tab.id)
        if (currentTab() == tab) {
            mediaSniffPill.visibility = View.GONE
        }
        if (isHomeUrl(targetUrl)) {
            tab.url = HOME_INTERNAL_URL
            tab.title = "Home"
            if (currentTab() == tab) urlBar.setText("")
            tab.webView.loadDataWithBaseURL(
                HOME_BASE_URL,
                buildHomeHtml(),
                "text/html",
                "UTF-8",
                HOME_INTERNAL_URL
            )
        } else {
            tab.url = targetUrl
            tab.webView.loadUrl(targetUrl)
        }
        persistOpenTabs()
    }

    private fun reloadHomeTabs() {
        tabs.filter { isHomeUrl(it.url) || isHomeUrl(it.webView.url) }
            .forEach { loadUrlInTab(it, HOME_INTERNAL_URL) }
    }

    private fun switchToTab(index: Int) {
        if (index !in tabs.indices) return
        val target = tabs[index]
        if (target.isPrivate && lockPrivateTabs && !isPrivateUnlocked) {
            authenticatePrivate {
                isPrivateUnlocked = true
                switchToTab(index)
            }
            return
        }
        activeIndex = index
        setBarsVisible(true, force = true)
        resetPullIndicator()
        webContainer.removeAllViews()
        target.webView.alpha = 0f
        webContainer.addView(
            target.webView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        target.webView.animate()
            .alpha(1f)
            .setDuration(150)
            .setInterpolator(DecelerateInterpolator())
            .start()

        window.setFlags(
            if (target.isPrivate) WindowManager.LayoutParams.FLAG_SECURE else 0,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        val display = if (isHomeUrl(target.url)) "" else target.url
        urlBar.setText(if (target.isPrivate && display.isNotEmpty()) "🕶 $display" else display)
        tabCountBtn.text = tabs.size.toString()
        updateMediaPillForCurrentTab()
        persistOpenTabs()
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val removed = tabs.removeAt(index)
        videoSniffer.clearTab(removed.id)
        removed.webView.destroy()
        if (tabs.isEmpty()) {
            createNewTab(HOME_INTERNAL_URL, isPrivate = false)
        } else {
            switchToTab((index - 1).coerceAtLeast(0))
        }
        persistOpenTabs()
    }

    private fun currentTab(): TabItem? = tabs.getOrNull(activeIndex)

    private fun normalizeUrl(raw: String): String {
        val clean = raw.removePrefix("🕶 ").trim()
        return when {
            clean.isEmpty() -> HOME_INTERNAL_URL
            isHomeUrl(clean) -> HOME_INTERNAL_URL
            clean.startsWith("http://") || clean.startsWith("https://") -> clean
            clean.contains(".") && !clean.contains(" ") -> "https://$clean"
            else -> "https://www.google.com/search?q=${Uri.encode(clean)}"
        }
    }

    private fun loadInput(raw: String) {
        val tab = currentTab() ?: return
        loadUrlInTab(tab, normalizeUrl(raw))
    }

    private fun getBookmarks(): List<BookmarkItem> {
        val raw = prefs.getString("bookmarks_json", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                BookmarkItem(obj.getString("title"), obj.getString("url"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveBookmarks(list: List<BookmarkItem>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().apply {
                put("title", it.title)
                put("url", it.url)
            })
        }
        prefs.edit().putString("bookmarks_json", arr.toString()).apply()
    }

    private fun getHistory(): List<HistoryItem> {
        val raw = prefs.getString("history_json", "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { idx ->
                val obj = arr.getJSONObject(idx)
                HistoryItem(
                    obj.optString("title", "Page"),
                    obj.optString("url", ""),
                    obj.optLong("time", 0L)
                )
            }.filter { it.url.startsWith("http") }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveHistory(list: List<HistoryItem>) {
        val arr = JSONArray()
        list.take(200).forEach {
            arr.put(JSONObject().apply {
                put("title", it.title)
                put("url", it.url)
                put("time", it.time)
            })
        }
        prefs.edit().putString("history_json", arr.toString()).apply()
    }

    private fun recordHistory(rawTitle: String, rawUrl: String) {
        if (!rawUrl.startsWith("http") || isHomeUrl(rawUrl)) return
        val cleanTitle = rawTitle.trim().ifEmpty {
            Uri.parse(rawUrl).host?.removePrefix("www.") ?: rawUrl
        }
        val list = getHistory().toMutableList()
        if (list.isNotEmpty() && list[0].url == rawUrl) {
            list[0] = HistoryItem(cleanTitle, rawUrl, System.currentTimeMillis())
        } else {
            list.removeAll { it.url == rawUrl }
            list.add(0, HistoryItem(cleanTitle, rawUrl, System.currentTimeMillis()))
        }
        saveHistory(list)
    }

    private fun buildHomeHtml(): String {
        val bgCss = if (homeBgCustomDataUrl.isNotEmpty()) {
            "background: linear-gradient(rgba(10,12,18,0.42), rgba(10,12,18,0.62)), url('$homeBgCustomDataUrl') center/cover no-repeat fixed;"
        } else {
            "background: radial-gradient(circle at top right, #1e293b, #0f172a 65%, #090d16 100%);"
        }

        val cardsHtml = StringBuilder()
        getBookmarks().forEachIndexed { idx, bm ->
            val safeTitle = bm.title.replace("<", "&lt;").replace(">", "&gt;")
            val safeUrl = bm.url.replace("'", "\\'")
            val initial = safeTitle.firstOrNull()?.uppercaseChar() ?: 'Z'
            val delayMs = (idx * 35).coerceAtMost(280)
            cardsHtml.append(
                """
                <div class="card" style="animation-delay:${delayMs}ms" onclick="ZeroHome.openUrl('$safeUrl')">
                    <button class="del" onclick="event.stopPropagation(); ZeroHome.removeBookmark($idx)">✕</button>
                    <div class="icon">$initial</div>
                    <div class="label">$safeTitle</div>
                </div>
                """.trimIndent()
            )
        }

        return """
        <!DOCTYPE html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no">
        <style>
            * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
            body {
                margin: 0; padding: 84px 20px 84px;
                min-height: 100vh;
                font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                color: #ffffff;
                $bgCss
                animation: pageEnter 0.3s cubic-bezier(0.22, 1, 0.36, 1);
            }
            @keyframes pageEnter {
                from { opacity: 0; transform: translateY(10px); }
                to { opacity: 1; transform: translateY(0); }
            }
            @keyframes popCard {
                from { opacity: 0; transform: scale(0.9); }
                to { opacity: 1; transform: scale(1); }
            }
            .top-actions {
                display: flex; justify-content: flex-end; gap: 10px; margin-bottom: 24px;
            }
            .chip {
                background: rgba(255,255,255,0.14); backdrop-filter: blur(12px);
                border: 1px solid rgba(255,255,255,0.18); color: #fff;
                padding: 8px 14px; border-radius: 20px; font-size: 12px; font-weight: 600;
                transition: transform 0.14s ease;
            }
            .chip:active { transform: scale(0.92); }
            .brand {
                text-align: center; margin: 14px 0 26px;
            }
            .brand h1 {
                margin: 0; font-size: 30px; font-weight: 800; letter-spacing: 1px;
            }
            .brand p {
                margin: 5px 0 0; font-size: 12px; color: rgba(255,255,255,0.68);
            }
            .search-box {
                display: flex; align-items: center;
                background: rgba(255,255,255,0.15); backdrop-filter: blur(16px);
                border: 1px solid rgba(255,255,255,0.22);
                border-radius: 28px; padding: 6px 14px; margin-bottom: 30px;
                transition: transform 0.16s ease, border-color 0.16s ease;
            }
            .search-box:focus-within {
                transform: scale(1.015);
                border-color: rgba(255,255,255,0.45);
            }
            .search-box input {
                flex: 1; background: transparent; border: none; outline: none;
                color: #fff; font-size: 15px; padding: 10px 8px;
            }
            .search-box input::placeholder { color: rgba(255,255,255,0.65); }
            .search-box button {
                background: #24C16B; border: none; color: #fff; font-weight: 700;
                padding: 9px 16px; border-radius: 20px; font-size: 13px;
            }
            .grid {
                display: grid; grid-template-columns: repeat(4, 1fr); gap: 14px;
            }
            .card {
                position: relative;
                background: rgba(255,255,255,0.12); backdrop-filter: blur(12px);
                border: 1px solid rgba(255,255,255,0.16);
                border-radius: 20px; padding: 14px 6px 12px;
                display: flex; flex-direction: column; align-items: center;
                animation: popCard 0.28s cubic-bezier(0.22, 1, 0.36, 1) both;
                transition: transform 0.14s ease;
            }
            .card:active { transform: scale(0.91); }
            .icon {
                width: 44px; height: 44px; border-radius: 15px;
                background: rgba(255,255,255,0.2);
                display: flex; align-items: center; justify-content: center;
                font-size: 19px; font-weight: 800; margin-bottom: 8px;
            }
            .label {
                font-size: 11px; font-weight: 600; text-align: center;
                white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 100%;
            }
            .del {
                position: absolute; top: 4px; right: 5px;
                background: transparent; border: none; color: rgba(255,255,255,0.55);
                font-size: 10px; padding: 2px 4px;
            }
            .modal {
                display: none; position: fixed; inset: 0; background: rgba(0,0,0,0.65);
                align-items: center; justify-content: center; padding: 24px;
                animation: pageEnter 0.18s ease;
            }
            .modal-card {
                background: #181c24; border-radius: 24px; padding: 22px; width: 100%; max-width: 340px;
                border: 1px solid rgba(255,255,255,0.15);
            }
            .modal-card h3 { margin: 0 0 14px; font-size: 17px; }
            .modal-card input {
                width: 100%; padding: 12px; margin-bottom: 12px; border-radius: 14px;
                border: 1px solid rgba(255,255,255,0.18); background: rgba(255,255,255,0.08);
                color: #fff; font-size: 14px; outline: none;
            }
            .modal-actions { display: flex; gap: 10px; justify-content: flex-end; }
            .modal-actions button {
                padding: 10px 16px; border-radius: 14px; border: none; font-weight: 700;
                transition: transform 0.12s ease, opacity 0.12s ease;
            }
            .modal-actions button:active { transform: scale(0.92); }
        </style>
        </head>
        <body>
            <div class="top-actions">
                <div class="chip" onclick="ZeroHome.pickWallpaper()">🖼 Wallpaper</div>
            </div>

            <div class="brand">
                <h1>ZERO</h1>
                <p>Immersive • Ad-Free • Fast</p>
            </div>

            <form class="search-box" onsubmit="event.preventDefault(); ZeroHome.openUrl(document.getElementById('q').value);">
                <input id="q" type="text" placeholder="Search Google or enter URL..." autocomplete="off">
                <button type="submit">Go</button>
            </form>

            <div class="grid">
                $cardsHtml
                <div class="card" onclick="openAddModal()">
                    <div class="icon">+</div>
                    <div class="label">Add Site</div>
                </div>
            </div>

            <div id="addModal" class="modal" onclick="if(event.target===this)closeAddModal()">
                <div class="modal-card">
                    <h3>Add Homepage Shortcut</h3>
                    <input id="bmTitle" type="text" placeholder="Name (e.g. Manga)">
                    <input id="bmUrl" type="text" placeholder="Site URL (e.g. atsu.moe)">
                    <div class="modal-actions">
                        <button style="background:#2c323f;color:#fff" onclick="closeAddModal()">Cancel</button>
                        <button id="saveBmBtn" style="background:#24C16B;color:#fff" onclick="saveNewBm()">Save</button>
                    </div>
                </div>
            </div>

            <script>
                let isSavingBm = false;
                function openAddModal() {
                    isSavingBm = false;
                    const btn = document.getElementById('saveBmBtn');
                    btn.disabled = false;
                    btn.style.opacity = '1';
                    btn.textContent = 'Save';
                    document.getElementById('bmTitle').value = '';
                    document.getElementById('bmUrl').value = '';
                    document.getElementById('addModal').style.display = 'flex';
                }
                function closeAddModal() {
                    document.getElementById('addModal').style.display = 'none';
                }
                function saveNewBm() {
                    if (isSavingBm) return;
                    const t = document.getElementById('bmTitle').value;
                    const u = document.getElementById('bmUrl').value;
                    if (!u.trim()) return;
                    isSavingBm = true;
                    const btn = document.getElementById('saveBmBtn');
                    btn.disabled = true;
                    btn.style.opacity = '0.6';
                    btn.textContent = 'Saved ✓';
                    closeAddModal();
                    ZeroHome.addBookmark(t, u);
                }
            </script>
        </body>
        </html>
        """.trimIndent()
    }

    private fun openHyperSettingsDialog() {
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen)
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F2F4F7"))
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 36, 40, 60)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 32)
        }
        val backBtn = TextView(this).apply {
            text = "‹"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            background = roundBg(Color.WHITE, 45f)
            layoutParams = LinearLayout.LayoutParams(96, 96)
            attachBounceClick { dialog.dismiss() }
        }
        val titleTv = TextView(this).apply {
            text = "Privacy & Settings"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val spacer = View(this).apply { layoutParams = LinearLayout.LayoutParams(96, 96) }
        header.addView(backBtn)
        header.addView(titleTv)
        header.addView(spacer)
        page.addView(header)

        fun sectionHeader(label: String) {
            page.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#7A808A"))
                letterSpacing = 0.08f
                setPadding(24, 28, 0, 14)
            })
        }

        fun hyperCard(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.WHITE, 44f)
            setPadding(36, 12, 36, 12)
        }

        fun toggleRow(title: String, initial: Boolean, onToggle: (Boolean) -> Unit): LinearLayout {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 26, 0, 26)
            }
            val tv = TextView(this).apply {
                text = title
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#141414"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = Switch(this).apply {
                isChecked = initial
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                trackTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(Color.parseColor("#24C16B"), Color.parseColor("#D5D9E0"))
                )
                setOnCheckedChangeListener { _, checked -> onToggle(checked) }
            }
            row.addView(tv)
            row.addView(sw)
            return row
        }

        fun valueRow(title: String, value: String, onClick: (() -> Unit)? = null): Pair<LinearLayout, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 26, 0, 26)
                if (onClick != null) setOnClickListener { onClick() }
            }
            val tv = TextView(this).apply {
                text = title
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#141414"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTv = TextView(this).apply {
                text = value
                textSize = 15f
                setTextColor(Color.parseColor("#6E737D"))
            }
            row.addView(tv)
            row.addView(valTv)
            return Pair(row, valTv)
        }

        // HOMEPAGE CARD
        sectionHeader("HOMEPAGE")
        val homeCard = hyperCard().apply {
            addView(valueRow("Add current page to Home", "Bookmark") {
                val tab = currentTab()
                if (tab != null && !isHomeUrl(tab.url) && tab.url.startsWith("http")) {
                    val list = getBookmarks().toMutableList()
                    val alreadyExists = list.any { it.url.trimEnd('/').equals(tab.url.trimEnd('/'), ignoreCase = true) }
                    if (!alreadyExists) {
                        list.add(BookmarkItem(tab.title.take(18), tab.url))
                        saveBookmarks(list)
                        reloadHomeTabs()
                        Toast.makeText(this@MainActivity, "Added to Home bookmarks", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@MainActivity, "Already bookmarked", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Open a website first", Toast.LENGTH_SHORT).show()
                }
            }.first)
            addView(valueRow("Homepage wallpaper", "Pick from gallery") {
                dialog.dismiss()
                pickWallpaperLauncher.launch("image/*")
            }.first)
        }
        page.addView(homeCard)

        // BLOCKING CARD
        sectionHeader("MAX ADBLOCK & SHIELDS")
        val blockingCard = hyperCard().apply {
            addView(toggleRow("Max Adblock + YT Skip", adBlockOn) {
                adBlockOn = it
                currentTab()?.webView?.reload()
            })
            addView(toggleRow("Aggressive popup/tab guard", popupBlockOn) { popupBlockOn = it })
            addView(toggleRow("Block 3rd-party cookies", block3pCookies) { enabled ->
                block3pCookies = enabled
                tabs.forEach { CookieManager.getInstance().setAcceptThirdPartyCookies(it.webView, !enabled) }
            })
        }
        page.addView(blockingCard)

        // SECURITY CARD
        sectionHeader("SECURITY")
        val secCard = hyperCard().apply {
            addView(toggleRow("Lock private tabs", lockPrivateTabs) { lockPrivateTabs = it })
        }
        page.addView(secCard)

        // FILTERS CARD
        sectionHeader("FILTERS")
        lateinit var ruleValTv: TextView
        lateinit var updatedValTv: TextView
        val filtersCard = hyperCard().apply {
            addView(valueRow("Threats & ads blocked", adBlock.threatsBlocked.get().toString()).first)
            addView(valueRow("Popups & redirects stopped", adBlock.popupsBlocked.get().toString()).first)
            val (rRow, rTv) = valueRow("Filter rules", adBlock.ruleCount().toString())
            ruleValTv = rTv
            addView(rRow)

            val (uRow, uTv) = valueRow("Sync OISD filter list", adBlock.lastUpdatedText()) {
                updatedValTv.text = "Syncing..."
                adBlock.updateFiltersFromOisd { ok, count ->
                    runOnUiThread {
                        ruleValTv.text = count.toString()
                        updatedValTv.text = if (ok) "0 minutes ago" else "Failed (check network)"
                    }
                }
            }
            updatedValTv = uTv
            addView(uRow)
        }
        page.addView(filtersCard)

        // DATA CARD
        sectionHeader("DATA")
        lateinit var historyCountTv: TextView
        val dataCard = hyperCard().apply {
            val activeDl = downloadHelper.activeCount()
            val totalDl = downloadHelper.getAllRecords().size
            val dlLabel = if (activeDl > 0) "$activeDl active • $totalDl total ›" else "$totalDl items ›"
            addView(valueRow("Downloads", dlLabel) {
                dialog.dismiss()
                openDownloadsScreen()
            }.first)

            val (hRow, hTv) = valueRow("Browsing history", "${getHistory().size} sites ›") {
                openHistoryDialog(dialog) {
                    historyCountTv.text = "${getHistory().size} sites ›"
                }
            }
            historyCountTv = hTv
            addView(hRow)

            addView(valueRow("Clear cache", "") {
                tabs.forEach { it.webView.clearCache(true) }
                Toast.makeText(this@MainActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
            }.first)
            addView(valueRow("Clear cookies & site data", "") {
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
                Toast.makeText(this@MainActivity, "Cookies & site data cleared", Toast.LENGTH_SHORT).show()
            }.first)
            val clearAll = TextView(this@MainActivity).apply {
                text = "Clear browsing data"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E53935"))
                setPadding(0, 26, 0, 26)
                setOnClickListener {
                    tabs.forEach {
                        it.webView.clearCache(true)
                        it.webView.clearHistory()
                    }
                    saveHistory(emptyList())
                    historyCountTv.text = "0 sites ›"
                    CookieManager.getInstance().removeAllCookies(null)
                    WebStorage.getInstance().deleteAllData()
                    Toast.makeText(this@MainActivity, "All browsing data cleared", Toast.LENGTH_SHORT).show()
                }
            }
            addView(clearAll)
        }
        page.addView(dataCard)

        // ABOUT & UPDATES CARD
        sectionHeader("ABOUT")
        lateinit var updateStatusTv: TextView
        val aboutCard = hyperCard().apply {
            addView(valueRow("Browser", "Zero Browser v1.2.6").first)
            addView(valueRow("Developer", "GUM SEI").first)
            addView(valueRow("GitHub", "github.com/Abinpj1") {
                dialog.dismiss()
                currentTab()?.let { loadUrlInTab(it, "https://github.com/Abinpj1") }
            }.first)
            val (updRow, updTv) = valueRow("Check for updates", "Tap to check") {
                updateStatusTv.text = "Checking..."
                checkGithubUpdates { msg, releaseUrl ->
                    runOnUiThread {
                        updateStatusTv.text = msg
                        if (releaseUrl != null) {
                            dialog.dismiss()
                            currentTab()?.let { loadUrlInTab(it, releaseUrl) }
                        }
                    }
                }
            }
            updateStatusTv = updTv
            addView(updRow)
        }
        page.addView(aboutCard)

        scroll.addView(page)
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun openHistoryDialog(
        parentSettingsDialog: Dialog? = null,
        onHistoryChanged: (() -> Unit)? = null
    ) {
        val dialog = Dialog(this, android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen)
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F2F4F7"))
            setPadding(40, 36, 40, 36)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 28)
        }
        val backBtn = TextView(this).apply {
            text = "‹"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            background = roundBg(Color.WHITE, 45f)
            layoutParams = LinearLayout.LayoutParams(96, 96)
            attachBounceClick { dialog.dismiss() }
        }
        val titleTv = TextView(this).apply {
            text = "History"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = TextView(this).apply {
            text = "Clear"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E53935"))
            gravity = Gravity.CENTER
            background = roundBg(Color.WHITE, 36f)
            setPadding(24, 14, 24, 14)
        }
        header.addView(backBtn)
        header.addView(titleTv)
        header.addView(clearBtn)
        rootLayout.addView(header)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)
        rootLayout.addView(scroll)

        val timeFmt = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())

        fun renderHistoryList() {
            listContainer.removeAllViews()
            val items = getHistory()
            if (items.isEmpty()) {
                listContainer.addView(TextView(this).apply {
                    text = "No browsing history yet"
                    textSize = 15f
                    setTextColor(Color.parseColor("#7A808A"))
                    gravity = Gravity.CENTER
                    setPadding(0, 140, 0, 0)
                })
                return
            }
            items.forEachIndexed { idx, item ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundBg(Color.WHITE, 32f)
                    setPadding(32, 22, 20, 22)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 16 }
                    setOnClickListener {
                        dialog.dismiss()
                        parentSettingsDialog?.dismiss()
                        currentTab()?.let { loadUrlInTab(it, item.url) }
                    }
                }
                val textCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val hTitle = TextView(this).apply {
                    text = item.title
                    textSize = 15f
                    maxLines = 1
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#141414"))
                }
                val hSub = TextView(this).apply {
                    val whenStr = if (item.time > 0L) " • ${timeFmt.format(Date(item.time))}" else ""
                    text = item.url.removePrefix("https://").removePrefix("http://").take(42) + whenStr
                    textSize = 12f
                    maxLines = 1
                    setTextColor(Color.parseColor("#7A808A"))
                    setPadding(0, 4, 0, 0)
                }
                textCol.addView(hTitle)
                textCol.addView(hSub)

                val delBtn = TextView(this).apply {
                    text = "✕"
                    textSize = 15f
                    setTextColor(Color.parseColor("#8E9299"))
                    setPadding(24, 12, 12, 12)
                    setOnClickListener {
                        val updated = getHistory().toMutableList()
                        if (idx in updated.indices) {
                            updated.removeAt(idx)
                            saveHistory(updated)
                            onHistoryChanged?.invoke()
                            renderHistoryList()
                        }
                    }
                }
                card.addView(textCol)
                card.addView(delBtn)
                listContainer.addView(card)
            }
        }

        clearBtn.attachBounceClick {
            saveHistory(emptyList())
            onHistoryChanged?.invoke()
            renderHistoryList()
            Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
        }

        renderHistoryList()
        dialog.setContentView(rootLayout)
        dialog.show()
    }

    private fun openTabSwitcherDialog() {
        val dialog = Dialog(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(Color.parseColor("#F2F4F7"), 44f)
            setPadding(36, 36, 36, 36)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 24)
        }
        val title = TextView(this).apply {
            text = "Tabs (${tabs.size})"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val newTabBtn = TextView(this).apply {
            text = "+ New"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBg(Color.parseColor("#111111"), 32f)
            setPadding(28, 14, 28, 14)
            attachBounceClick {
                dialog.dismiss()
                createNewTab(HOME_INTERNAL_URL, isPrivate = false)
            }
        }
        val privateBtn = TextView(this).apply {
            text = "🕶 Private"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111111"))
            background = roundBg(Color.WHITE, 32f)
            setPadding(28, 14, 28, 14)
            attachBounceClick {
                dialog.dismiss()
                createNewTab(HOME_INTERNAL_URL, isPrivate = true)
            }
        }
        topRow.addView(title)
        topRow.addView(privateBtn)
        topRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(16, 1) })
        topRow.addView(newTabBtn)
        container.addView(topRow)

        tabs.forEachIndexed { idx, tab ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg(if (tab.isPrivate) Color.parseColor("#1E1E1E") else Color.WHITE, 32f)
                setPadding(32, 24, 24, 24)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
                setOnClickListener {
                    dialog.dismiss()
                    switchToTab(idx)
                }
            }
            val label = TextView(this).apply {
                text = (if (tab.isPrivate) "🕶 " else "") + tab.title
                textSize = 15f
                maxLines = 1
                setTypeface(null, if (idx == activeIndex) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (tab.isPrivate) Color.WHITE else Color.parseColor("#111111"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val close = TextView(this).apply {
                text = "✕"
                textSize = 16f
                setTextColor(Color.GRAY)
                setPadding(24, 8, 12, 8)
                setOnClickListener {
                    dialog.dismiss()
                    closeTab(idx)
                }
            }
            card.addView(label)
            card.addView(close)
            container.addView(card)
        }

        dialog.setContentView(container)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    private fun authenticatePrivate(onSuccess: () -> Unit) {
        val bm = BiometricManager.from(this)
        if (bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            != BiometricManager.BIOMETRIC_SUCCESS
        ) {
            onSuccess()
            return
        }
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Private Tabs")
            .setSubtitle("Verify phone lock to access private tabs")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
            .build()
        prompt.authenticate(info)
    }

    private fun checkGithubUpdates(onResult: (String, String?) -> Unit) {
        Thread {
            try {
                val jsonText = URL("https://api.github.com/repos/Abinpj1/Zero-browser-/releases/latest").readText()
                val obj = JSONObject(jsonText)
                val tag = obj.optString("tag_name", "v1.2.6")
                val htmlUrl = obj.optString("html_url", "https://github.com/Abinpj1/Zero-browser-/releases")
                if (tag != "v1.2.6" && tag != "1.2.6") {
                    onResult("New: $tag (Opening...)", htmlUrl)
                } else {
                    onResult("Up to date (v1.2.6)", null)
                }
            } catch (_: Exception) {
                onResult("No releases published yet", null)
            }
        }.start()
    }

    private fun roundBg(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun roundBorderBg(fill: Int, stroke: Int, radius: Float, width: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius
        setStroke(width, stroke)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(urlBar.windowToken, 0)
        urlBar.clearFocus()
    }
}
