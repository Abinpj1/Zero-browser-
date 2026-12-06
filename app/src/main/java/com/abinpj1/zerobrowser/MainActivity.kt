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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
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
        var url: String = HOME_INTERNAL_URL,
        var needsLoad: Boolean = false // restored private tabs load only when you open them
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
    private var navBackCell: View? = null
    private var navForwardCell: View? = null

    // Normal tabs and private tabs live in two separate lists.
    private val normalTabList = mutableListOf<TabItem>()
    private val privateTabList = mutableListOf<TabItem>()
    private var inPrivateMode = false
    private var activeNormalIndex = 0
    private var activePrivateIndex = 0
    private var privateTabsRestored = false

    // Everything that used "tabs" before now means the tabs of the mode you are in
    private val tabs: MutableList<TabItem>
        get() = if (inPrivateMode) privateTabList else normalTabList

    private val allTabs: List<TabItem>
        get() = normalTabList + privateTabList

    private var activeIndex: Int
        get() = if (inPrivateMode) activePrivateIndex else activeNormalIndex
        set(value) {
            if (inPrivateMode) activePrivateIndex = value else activeNormalIndex = value
        }
    private var lastTouchTime = 0L
    private var lastBarToggleTime = 0L
    private var barsVisible = true
    private var barsFraction = 1f
    private var barsAnimator: android.animation.ValueAnimator? = null
    private var keyboardOpen = false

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

    private var homeBgCustomDataUrl
        get() = prefs.getString("home_bg_custom", "") ?: ""
        set(v) = prefs.edit().putString("home_bg_custom", v).apply()

    private val extraCosmeticJs = """
        (function() {
            if (document.getElementById('__zero_extra_cosmetic')) return;
            const st = document.createElement('style');
            st.id = '__zero_extra_cosmetic';
            st.textContent = 'a[href*="gotaku"], [href*="gotaku"], [class*="promo-banner"], [class*="ad-slot"] { display: none !important; }';
            (document.head || document.documentElement).appendChild(st);
        })();
    """.trimIndent()

    private val mediaSnifferHookJs = """
        (function() {
            if (window.__zeroMediaHooked) return;
            window.__zeroMediaHooked = true;
            var reported = {};

            function absUrl(u) {
                try {
                    if (!u || typeof u !== 'string') return '';
                    var a = new URL(u, location.href).href;
                    return a.indexOf('http') === 0 ? a : '';
                } catch (e) { return ''; }
            }
            function skip(l) {
                return l.indexOf('googlevideo.com') >= 0 || l.indexOf('youtube.com') >= 0;
            }
            function send(abs, kind) {
                try {
                    if (!abs || reported[abs]) return;
                    if (skip(abs.toLowerCase())) return;
                    reported[abs] = 1;
                    if (window.ZeroHome && window.ZeroHome.reportMediaTyped) {
                        window.ZeroHome.reportMediaTyped(abs, location.href, kind || '');
                    } else if (window.ZeroHome && window.ZeroHome.reportMedia) {
                        window.ZeroHome.reportMedia(abs, location.href);
                    }
                } catch (e) {}
            }
            function kindFromUrl(l) {
                if (l.indexOf('m3u8') >= 0) return 'HLS';
                if (l.indexOf('.mpd') >= 0) return 'DASH';
                if (l.indexOf('.mkv') >= 0) return 'MKV';
                if (l.indexOf('.webm') >= 0) return 'WEBM';
                return 'MP4';
            }
            function kindFromType(ct) {
                ct = (ct || '').toLowerCase();
                if (ct.indexOf('mpegurl') >= 0) return 'HLS';
                if (ct.indexOf('dash+xml') >= 0) return 'DASH';
                if (ct.indexOf('video/webm') >= 0) return 'WEBM';
                if (ct.indexOf('matroska') >= 0) return 'MKV';
                if (ct.indexOf('video/') >= 0) return 'MP4';
                return '';
            }
            function checkUrl(u) {
                var abs = absUrl(u);
                if (!abs) return;
                var l = abs.toLowerCase();
                if (l.indexOf('.m3u8') >= 0 || l.indexOf('m3u8') >= 0 || l.indexOf('.mp4') >= 0 ||
                    l.indexOf('.mpd') >= 0 || l.indexOf('/manifest') >= 0 ||
                    l.indexOf('/master') >= 0 || l.indexOf('/playlist') >= 0) {
                    send(abs, kindFromUrl(l));
                }
            }
            function checkType(u, ct) {
                var k = kindFromType(ct);
                if (!k) return;
                var abs = absUrl(u);
                if (abs) send(abs, k);
            }
            function checkVideoElement(v) {
                try {
                    var src = v.currentSrc || v.src || '';
                    if (src.indexOf('http') === 0) {
                        send(src, kindFromUrl(src.toLowerCase()));
                    }
                    var sources = v.querySelectorAll ? v.querySelectorAll('source') : [];
                    for (var i = 0; i < sources.length; i++) {
                        var ss = sources[i].src || '';
                        if (ss.indexOf('http') === 0) send(ss, kindFromUrl(ss.toLowerCase()));
                    }
                } catch (e) {}
            }

            var origFetch = window.fetch;
            if (origFetch) {
                window.fetch = function(input) {
                    var url = (typeof input === 'string') ? input : (input && input.url);
                    checkUrl(url);
                    var p = origFetch.apply(this, arguments);
                    try {
                        p.then(function(res) {
                            try {
                                var ct = res && res.headers && res.headers.get ? res.headers.get('content-type') : '';
                                checkType((res && res.url) || url, ct);
                            } catch (e) {}
                        }).catch(function() {});
                    } catch (e) {}
                    return p;
                };
            }

            var origOpen = XMLHttpRequest.prototype.open;
            XMLHttpRequest.prototype.open = function(method, url) {
                var self = this;
                try {
                    checkUrl(url);
                    this.addEventListener('readystatechange', function() {
                        if (self.readyState === 2) {
                            try {
                                checkType(self.responseURL || url, self.getResponseHeader('content-type'));
                            } catch (e) {}
                        }
                    });
                } catch (e) {}
                return origOpen.apply(this, arguments);
            };

            function scan() {
                try {
                    var vids = document.querySelectorAll('video');
                    for (var i = 0; i < vids.length; i++) checkVideoElement(vids[i]);
                } catch (e) {}
            }
            ['loadstart', 'loadedmetadata', 'play', 'playing'].forEach(function(evt) {
                document.addEventListener(evt, function(e) {
                    if (e && e.target && e.target.tagName === 'VIDEO') checkVideoElement(e.target);
                }, true);
            });
            setInterval(scan, 1500);
        })();
    """.trimIndent()

    /** Addresses like /pop?url=https://... that sites use to push you to an ad. */
    private fun isAdRedirectUrl(uri: Uri): Boolean {
        val first = (uri.path ?: "").trim('/').substringBefore('/').lowercase()
        val adLike = first == "pop" || first == "popup" || first == "popunder" ||
            first == "pop-under" || first == "adclick" || first == "ad-click"
        if (!adLike) return false
        return try {
            uri.queryParameterNames.any { name ->
                val v = uri.getQueryParameter(name) ?: ""
                v.startsWith("http://") || v.startsWith("https://")
            }
        } catch (_: Exception) {
            false
        }
    }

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
        // Private tabs come back too, but stay hidden and locked until you use your fingerprint
        restorePrivateTabs()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = currentTab()?.webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else if (inPrivateMode) {
                    // Back at the start of a private tab leaves Private, it never closes the tab
                    exitPrivateMode()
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
        // Leaving the app locks Private again: coming back needs the fingerprint
        if (inPrivateMode && !isChangingConfigurations) {
            exitPrivateMode()
        }
        persistOpenTabs()
    }

    private fun persistOpenTabs() {
        try {
            val normal = normalTabList
            if (normal.isEmpty()) {
                prefs.edit().remove("saved_tabs_json").putInt("saved_active_tab", 0).apply()
            } else {
                val arr = JSONArray()
                normal.forEach { tab ->
                    val safeUrl = if (isHomeUrl(tab.url)) HOME_INTERNAL_URL else tab.url
                    arr.put(JSONObject().apply {
                        put("url", safeUrl)
                        put("title", tab.title)
                    })
                }
                prefs.edit()
                    .putString("saved_tabs_json", arr.toString())
                    .putInt("saved_active_tab", activeNormalIndex.coerceIn(0, normal.lastIndex))
                    .apply()
            }
        } catch (_: Exception) {
        }
        persistPrivateTabs()
    }

    // ---------------- Private tabs: saved, but locked with a phone key ----------------

    private fun privateKey(): javax.crypto.SecretKey {
        val alias = "zero_private_tabs_key"
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        val existing = ks.getKey(alias, null)
        if (existing is javax.crypto.SecretKey) return existing
        val gen = javax.crypto.KeyGenerator.getInstance(
            android.security.keystore.KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        gen.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encryptPrivate(plain: String): String {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, privateKey())
        val iv = cipher.iv
        val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(iv, android.util.Base64.NO_WRAP) + ":" +
            android.util.Base64.encodeToString(enc, android.util.Base64.NO_WRAP)
    }

    private fun decryptPrivate(blob: String): String {
        val parts = blob.split(":")
        val iv = android.util.Base64.decode(parts[0], android.util.Base64.NO_WRAP)
        val enc = android.util.Base64.decode(parts[1], android.util.Base64.NO_WRAP)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            privateKey(),
            javax.crypto.spec.GCMParameterSpec(128, iv)
        )
        return String(cipher.doFinal(enc), Charsets.UTF_8)
    }

    private fun persistPrivateTabs() {
        if (!privateTabsRestored) return
        try {
            if (privateTabList.isEmpty()) {
                prefs.edit().remove("saved_private_tabs_enc").apply()
                return
            }
            val arr = JSONArray()
            privateTabList.forEach { tab ->
                val safeUrl = if (isHomeUrl(tab.url)) HOME_INTERNAL_URL else tab.url
                arr.put(JSONObject().apply {
                    put("url", safeUrl)
                    put("title", tab.title)
                })
            }
            val obj = JSONObject().apply {
                put("active", activePrivateIndex.coerceIn(0, privateTabList.lastIndex))
                put("tabs", arr)
            }
            prefs.edit().putString("saved_private_tabs_enc", encryptPrivate(obj.toString())).apply()
        } catch (_: Exception) {
        }
    }

    private fun restorePrivateTabs() {
        try {
            val blob = prefs.getString("saved_private_tabs_enc", null)
            if (!blob.isNullOrEmpty()) {
                val obj = JSONObject(decryptPrivate(blob))
                val arr = obj.getJSONArray("tabs")
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val url = o.optString("url", HOME_INTERNAL_URL).ifBlank { HOME_INTERNAL_URL }
                    createNewTab(
                        url,
                        isPrivate = true,
                        autoSwitch = false,
                        initialTitle = o.optString("title", "Home"),
                        deferLoad = true
                    )
                }
                activePrivateIndex = obj.optInt("active", 0)
                    .coerceIn(0, (privateTabList.size - 1).coerceAtLeast(0))
            }
        } catch (_: Exception) {
        }
        privateTabsRestored = true
    }

    private fun setPrivateMode(on: Boolean) {
        inPrivateMode = on
        privateTabList.forEach {
            if (on) it.webView.onResume() else it.webView.onPause()
        }
    }

    /** Opens the private area. The fingerprint is asked EVERY time. */
    private fun enterPrivateMode() {
        authenticatePrivate {
            setPrivateMode(true)
            if (privateTabList.isEmpty()) {
                createNewTab(HOME_INTERNAL_URL, isPrivate = true)
            } else {
                switchToTab(activePrivateIndex.coerceIn(0, privateTabList.lastIndex))
            }
        }
    }

    /** Back to normal tabs. Private tabs stay alive and saved, just hidden. */
    private fun exitPrivateMode() {
        setPrivateMode(false)
        if (normalTabList.isEmpty()) {
            createNewTab(HOME_INTERNAL_URL, isPrivate = false)
        } else {
            switchToTab(activeNormalIndex.coerceIn(0, normalTabList.lastIndex))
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
        val theme = HyperTheme.from(this)
        val ui = HyperUi(this, theme)

        val root = FrameLayout(this).apply {
            setBackgroundColor(theme.bg)
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.bg)
            elevation = ui.dpf(2)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8))
        }

        val pillBg = GradientDrawable().apply {
            setColor(theme.card)
            cornerRadius = ui.dpf(26)
            setStroke(ui.dp(1), theme.divider)
        }
        val pillContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = ui.dpf(2)
            setPadding(ui.dp(8), 0, ui.dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ui.dp(48), 1f)
        }

        // Search bar glows blue and grows a little when you tap it
        val argb = android.animation.ArgbEvaluator()
        fun animatePill(focused: Boolean) {
            val a = android.animation.ValueAnimator.ofFloat(if (focused) 0f else 1f, if (focused) 1f else 0f)
            a.duration = 220
            a.addUpdateListener {
                val f = it.animatedValue as Float
                pillBg.setStroke(
                    ui.dp(1) + (f * ui.dp(1)).toInt(),
                    argb.evaluate(f, theme.divider, theme.accent) as Int
                )
            }
            a.start()
            pillContainer.animate()
                .scaleX(if (focused) 1.015f else 1f)
                .scaleY(if (focused) 1.015f else 1f)
                .setDuration(200)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }

        engineBadge = TextView(this).apply {
            text = "G"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.accent)
            gravity = Gravity.CENTER
            background = roundBg((theme.accent and 0x00FFFFFF) or 0x24000000, ui.dpf(17))
            layoutParams = LinearLayout.LayoutParams(ui.dp(34), ui.dp(34))
        }

        urlBar = EditText(this).apply {
            hint = "Search Google or enter URL"
            textSize = 15f
            setTextColor(theme.text)
            setHintTextColor(theme.sub)
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(ui.dp(10), 0, ui.dp(6), 0)
            isSingleLine = true
            setSelectAllOnFocus(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnFocusChangeListener { _, hasFocus ->
                animatePill(hasFocus)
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

        val reloadQuickBtn = HyperIconView(this, HyperIconView.RELOAD, theme.text).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(38), ui.dp(38))
            setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
            hyperPress(0.85f)
            setOnClickListener {
                animate().rotationBy(360f).setDuration(450).setInterpolator(DecelerateInterpolator()).start()
                val tab = currentTab() ?: return@setOnClickListener
                if (isHomeUrl(tab.url)) {
                    loadUrlInTab(tab, HOME_INTERNAL_URL)
                } else {
                    tab.webView.reload()
                }
            }
        }

        val shieldQuickBtn = HyperIconView(this, HyperIconView.SHIELD, theme.accent).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(38), ui.dp(38))
            setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
            hyperPress(0.85f)
            setOnClickListener { openHyperSettingsDialog() }
        }

        pillContainer.addView(engineBadge)
        pillContainer.addView(urlBar)
        pillContainer.addView(reloadQuickBtn)
        pillContainer.addView(shieldQuickBtn)
        topRow.addView(pillContainer)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ui.dp(3))
            progressTintList = ColorStateList.valueOf(theme.accent)
            progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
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
            background = roundBg(Color.parseColor("#181C24"), ui.dpf(22))
            elevation = ui.dpf(6)
            setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(9))
            alpha = 0f
            translationY = 0f
            visibility = View.GONE
        }

        mediaSniffPill = TextView(this).apply {
            text = "⬇ Media (1)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBorderBg(Color.parseColor("#181C24"), theme.green, ui.dpf(22), ui.dp(1))
            elevation = ui.dpf(8)
            setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(9))
            visibility = View.GONE
            attachBounceClick { openDetectedMediaSheet() }
        }

        // BOTTOM BAR: rounded top corners, drawn icons
        val barRadius = ui.dpf(24)
        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val bg = GradientDrawable()
            bg.setColor(theme.card)
            bg.cornerRadii = floatArrayOf(barRadius, barRadius, barRadius, barRadius, 0f, 0f, 0f, 0f)
            background = bg
            elevation = ui.dpf(6)
            setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6))
        }

        fun navCell(kind: Int, onClick: () -> Unit): FrameLayout {
            val cell = FrameLayout(this)
            cell.layoutParams = LinearLayout.LayoutParams(0, ui.dp(48), 1f)
            val icon = HyperIconView(this, kind, theme.text)
            cell.addView(icon, FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.CENTER))
            cell.attachBounceClick(onClick)
            return cell
        }

        tabCountBtn = TextView(this).apply {
            text = "1"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            gravity = Gravity.CENTER
            background = roundBorderBg(Color.TRANSPARENT, theme.text, ui.dpf(8), ui.dp(2))
        }

        val tabCell = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ui.dp(48), 1f)
            addView(tabCountBtn, FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.CENTER))
            attachBounceClick { openTabSwitcherDialog() }
        }

        val backCell = navCell(HyperIconView.BACK) { currentTab()?.webView?.takeIf { it.canGoBack() }?.goBack() }
        val forwardCell = navCell(HyperIconView.FORWARD) { currentTab()?.webView?.takeIf { it.canGoForward() }?.goForward() }
        backCell.alpha = 0.3f
        forwardCell.alpha = 0.3f
        navBackCell = backCell
        navForwardCell = forwardCell
        bottomBar.addView(backCell)
        bottomBar.addView(forwardCell)
        bottomBar.addView(navCell(HyperIconView.HOME) { currentTab()?.let { loadUrlInTab(it, HOME_INTERNAL_URL) } })
        bottomBar.addView(tabCell)
        bottomBar.addView(navCell(HyperIconView.MENU) { openMainMenuSheet() })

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
                rightMargin = ui.dp(14)
                bottomMargin = ui.dp(96)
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

        // Keep the bars clear of the status bar and the gesture/navigation bar
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, wi ->
            val bars = wi.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(0, bars.top, 0, 0)
            bottomBar.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(6) + bars.bottom)

            // When the keyboard is open, hide the bottom bar so it does not sit on the page
            val imeNow = wi.isVisible(WindowInsetsCompat.Type.ime())
            if (imeNow != keyboardOpen) {
                keyboardOpen = imeNow
                bottomBar.visibility = if (imeNow) View.GONE else View.VISIBLE
                applyWebInsets()
            }
            wi
        }

        // Whenever a bar changes size, keep the web page exactly between the bars
        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyWebInsets() }
        bottomBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyWebInsets() }

        setContentView(root)
    }

    private fun addCurrentPageToHome() {
        val tab = currentTab()
        if (tab != null && !isHomeUrl(tab.url) && tab.url.startsWith("http")) {
            val list = getBookmarks().toMutableList()
            val alreadyExists = list.any { it.url.trimEnd('/').equals(tab.url.trimEnd('/'), ignoreCase = true) }
            if (!alreadyExists) {
                list.add(BookmarkItem(tab.title.take(18), tab.url))
                saveBookmarks(list)
                reloadHomeTabs()
                Toast.makeText(this, "Added to Home bookmarks", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Already bookmarked", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Open a website first", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareCurrentPage() {
        val tab = currentTab()
        if (tab == null || isHomeUrl(tab.url) || !tab.url.startsWith("http")) {
            Toast.makeText(this, "Open a website first", Toast.LENGTH_SHORT).show()
            return
        }
        val send = Intent(Intent.ACTION_SEND)
        send.type = "text/plain"
        send.putExtra(Intent.EXTRA_TEXT, tab.url)
        send.putExtra(Intent.EXTRA_SUBJECT, tab.title)
        startActivity(Intent.createChooser(send, "Share page"))
    }

    // MAIN MENU: slides up from the bottom, tiles pop in one by one
    private fun openMainMenuSheet() {
        val theme = HyperTheme.from(this)
        val ui = HyperUi(this, theme)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val r = ui.dpf(28)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable()
            bg.setColor(theme.bg)
            bg.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            background = bg
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(28))
        }

        val handleLp = LinearLayout.LayoutParams(ui.dp(40), ui.dp(4))
        handleLp.gravity = Gravity.CENTER_HORIZONTAL
        handleLp.bottomMargin = ui.dp(14)
        val handle = View(this).apply {
            background = roundBg(theme.trackOff, ui.dpf(2))
            layoutParams = handleLp
        }
        sheet.addView(handle)

        val webTab = currentTab()?.takeIf { !isHomeUrl(it.url) && it.url.startsWith("http") }
        val pageTitle = TextView(this).apply {
            text = webTab?.title ?: "Zero Browser"
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(ui.dp(6), 0, ui.dp(6), 0)
        }
        val pageHost = TextView(this).apply {
            text = webTab?.let { Uri.parse(it.url).host } ?: "Quick menu"
            textSize = 13f
            setTextColor(theme.sub)
            maxLines = 1
            setPadding(ui.dp(6), ui.dp(2), ui.dp(6), ui.dp(14))
        }
        sheet.addView(pageTitle)
        sheet.addView(pageHost)

        val tiles = mutableListOf<View>()

        fun closeThen(after: () -> Unit) {
            sheet.animate()
                .translationY(ui.dp(360).toFloat())
                .setDuration(220)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    dialog.dismiss()
                    after()
                }
                .start()
        }

        fun makeTile(emoji: String, tint: Int, label: String): Triple<LinearLayout, TextView, TextView> {
            val tile = LinearLayout(this)
            tile.orientation = LinearLayout.VERTICAL
            tile.gravity = Gravity.CENTER_HORIZONTAL
            tile.setPadding(0, ui.dp(8), 0, ui.dp(8))
            tile.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

            val badge = TextView(this)
            badge.text = emoji
            badge.textSize = 22f
            badge.gravity = Gravity.CENTER
            badge.background = roundBg((tint and 0x00FFFFFF) or 0x2E000000, ui.dpf(16))
            badge.layoutParams = LinearLayout.LayoutParams(ui.dp(52), ui.dp(52))

            val lab = TextView(this)
            lab.text = label
            lab.textSize = 12f
            lab.setTextColor(theme.text)
            lab.gravity = Gravity.CENTER
            lab.maxLines = 1
            lab.setPadding(0, ui.dp(6), 0, 0)

            tile.addView(badge)
            tile.addView(lab)
            tiles.add(tile)
            return Triple(tile, badge, lab)
        }

        val gridCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(theme.card, ui.dpf(22))
            setPadding(ui.dp(6), ui.dp(10), ui.dp(6), ui.dp(10))
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        row1.addView(makeTile("➕", theme.blue, "New tab").first.apply {
            attachBounceClick { closeThen { createNewTab(HOME_INTERNAL_URL, isPrivate = inPrivateMode) } }
        })
        row1.addView(makeTile("🕶️", theme.purple, "Private").first.apply {
            attachBounceClick {
                closeThen {
                    if (inPrivateMode) createNewTab(HOME_INTERNAL_URL, isPrivate = true) else enterPrivateMode()
                }
            }
        })
        row1.addView(makeTile("🔖", theme.orange, "Bookmark").first.apply {
            attachBounceClick { closeThen { addCurrentPageToHome() } }
        })
        row1.addView(makeTile("📤", theme.teal, "Share").first.apply {
            attachBounceClick { closeThen { shareCurrentPage() } }
        })

        row2.addView(makeTile("📥", theme.blue, "Downloads").first.apply {
            attachBounceClick { closeThen { openDownloadsScreen() } }
        })
        row2.addView(makeTile("🕘", theme.purple, "History").first.apply {
            attachBounceClick { closeThen { openHistoryDialog() } }
        })

        val abColor = if (adBlockOn) theme.green else theme.gray
        val (abTile, abBadge, abLabel) = makeTile("🛡️", abColor, if (adBlockOn) "Adblock on" else "Adblock off")
        abTile.attachBounceClick {
            adBlockOn = !adBlockOn
            val c = if (adBlockOn) theme.green else theme.gray
            abBadge.background = roundBg((c and 0x00FFFFFF) or 0x2E000000, ui.dpf(16))
            abLabel.text = if (adBlockOn) "Adblock on" else "Adblock off"
            currentTab()?.webView?.reload()
        }
        row2.addView(abTile)

        row2.addView(makeTile("⚙️", theme.gray, "Settings").first.apply {
            attachBounceClick { closeThen { openHyperSettingsDialog() } }
        })

        gridCard.addView(row1)
        gridCard.addView(row2)
        sheet.addView(gridCard)

        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.4f)
            attributes = attributes.apply { windowAnimations = 0 }
        }

        sheet.translationY = ui.dp(360).toFloat()
        dialog.show()
        sheet.animate()
            .translationY(0f)
            .setDuration(420)
            .setInterpolator(DecelerateInterpolator(2.4f))
            .start()
        tiles.forEachIndexed { i, tile ->
            tile.alpha = 0f
            tile.scaleX = 0.6f
            tile.scaleY = 0.6f
            tile.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setStartDelay(140L + i * 35L)
                .setDuration(320)
                .setInterpolator(OvershootInterpolator(1.8f))
                .start()
        }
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
            text = "Detected Streams (${items.size})"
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

        fun buildCard(media: VideoSnifferManager.SniffedMedia, isBest: Boolean): LinearLayout {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(Color.WHITE, 32f)
                setPadding(28, 22, 28, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 16 }
            }

            if (isBest && items.size > 1) {
                card.addView(TextView(this).apply {
                    text = "BEST MATCH"
                    textSize = 10f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#24C16B"))
                    setPadding(0, 0, 0, 6)
                })
            }

            card.addView(TextView(this).apply {
                text = media.title
                textSize = 14f
                maxLines = 2
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#141414"))
            })

            card.addView(TextView(this).apply {
                text = try {
                    Uri.parse(media.url).host ?: media.url.take(40)
                } catch (_: Exception) {
                    media.url.take(40)
                }
                textSize = 11f
                maxLines = 1
                setTextColor(Color.parseColor("#7A808A"))
                setPadding(0, 4, 0, 14)
            })

            if (media.variants.size >= 2) {
                val chipRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, 14)
                }
                chipRow.addView(TextView(this).apply {
                    text = "Download as"
                    textSize = 11f
                    setTextColor(Color.parseColor("#7A808A"))
                    setPadding(0, 0, 14, 0)
                })
                media.variants.take(5).forEach { v ->
                    chipRow.addView(TextView(this).apply {
                        text = v.qualityLabel.ifEmpty { "?" }
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#181C24"))
                        background = roundBg(Color.parseColor("#E6E9EE"), 20f)
                        setPadding(22, 10, 22, 10)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = 10 }
                        setOnClickListener {
                            dialog.dismiss()
                            downloadHelper.startVideoStreamDownload(v)
                        }
                    })
                }
                card.addView(chipRow)
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }

            val playBtn = TextView(this).apply {
                text = "▶ Play"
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
                        streamUrl = media.masterUrl.ifEmpty { media.url },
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
            card.addView(btnRow)
            return card
        }

        listCol.addView(buildCard(items.first(), true))

        val others = items.drop(1)
        if (others.isNotEmpty()) {
            val moreHolder = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            others.forEach { moreHolder.addView(buildCard(it, false)) }

            val moreBtn = TextView(this).apply {
                text = "Show ${others.size} other stream${if (others.size > 1) "s" else ""}  ▾"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#4B5563"))
                gravity = Gravity.CENTER
                setPadding(0, 20, 0, 20)
                setOnClickListener {
                    visibility = View.GONE
                    moreHolder.visibility = View.VISIBLE
                }
            }
            listCol.addView(moreBtn)
            listCol.addView(moreHolder)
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
                streamUrl = localVideoRecord.playTarget,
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

    // Keeps the web page between the top bar and the bottom bar,
    // so nothing on the page is ever hidden behind a bar.
    private fun applyWebInsets() {
        if (!::webContainer.isInitialized || !::topBar.isInitialized || !::bottomBar.isInitialized) return
        val top = (topBar.height * barsFraction).toInt()
        val bottom = if (keyboardOpen) 0 else (bottomBar.height * barsFraction).toInt()
        if (webContainer.paddingTop != top || webContainer.paddingBottom != bottom) {
            webContainer.setPadding(0, top, 0, bottom)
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

        // Grow or shrink the page area together with the bars
        barsAnimator?.cancel()
        barsAnimator = android.animation.ValueAnimator.ofFloat(barsFraction, if (show) 1f else 0f).apply {
            duration = 200
            interpolator = interp
            addUpdateListener {
                barsFraction = it.animatedValue as Float
                applyWebInsets()
            }
            start()
        }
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
            reportMediaTyped(mediaUrl, frameUrl, "")
        }

        @JavascriptInterface
        fun reportMediaTyped(mediaUrl: String, frameUrl: String, kind: String) {
            val tabSnapshot = allTabs.find { it.id == ownerTabId }
            videoSniffer.reportFromJs(
                tabId = ownerTabId,
                pageTitle = tabSnapshot?.title ?: "Stream",
                frameUrl = frameUrl,
                rawMediaUrl = mediaUrl,
                defaultUserAgent = defaultUa,
                kindHint = kind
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
        initialTitle: String = "Home",
        deferLoad: Boolean = false
    ) {
        val tabId = System.nanoTime()
        val wv = WebView(this).apply {
            val defaultUa = settings.userAgentString
            addJavascriptInterface(ZeroHomeBridge(tabId, defaultUa), "ZeroHome")
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    // Runs in every frame (also embedded players) before the page's own scripts
                    WebViewCompat.addDocumentStartJavaScript(this, mediaSnifferHookJs, setOf("*"))
                }
            } catch (_: Exception) {
            }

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
                // Ignore the small scroll jumps caused by the page area resizing
                if (scrollY > 16 && System.currentTimeMillis() - lastBarToggleTime < 450L) {
                    return@setOnScrollChangeListener
                }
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
                setSupportMultipleWindows(true)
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
                        progressBar.setProgress(newProgress, true)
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
                    val t = allTabs.find { it.webView == view }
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
                    if (view == null || resultMsg == null) return false
                    val hit = view.hitTestResult.type
                    val tappedLink = hit == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                        hit == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE

                    // A page script opened a window (a pop-under ad) and you did not tap a link: block it.
                    // The page you are on stays exactly as it is, so the video keeps playing.
                    if (popupBlockOn && !(isUserGesture && tappedLink)) {
                        adBlock.recordPopupBlocked()
                        return false
                    }

                    // A real link that wants a new window: open it in this tab instead
                    val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                    val temp = WebView(view.context)
                    var handled = false

                    fun openHere(target: String?) {
                        if (handled || target.isNullOrBlank() || target == "about:blank") return
                        handled = true
                        val host = Uri.parse(target).host ?: ""
                        if (popupBlockOn && adBlockOn && adBlock.isBlocked(host)) {
                            adBlock.recordPopupBlocked()
                        } else {
                            view.post { view.loadUrl(target) }
                        }
                        view.post { temp.destroy() }
                    }

                    temp.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            v: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            openHere(request?.url?.toString())
                            return true
                        }

                        override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                            openHere(url)
                        }
                    }
                    transport.webView = temp
                    resultMsg.sendToTarget()

                    // If nothing ever arrives, do not keep the helper view alive
                    view.postDelayed({
                        if (!handled) {
                            handled = true
                            temp.destroy()
                        }
                    }, 8000L)
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                    val tab = allTabs.find { it.webView == view }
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
                    val tab = allTabs.find { it.webView == view }
                    if (view == currentTab()?.webView) updateNavButtons()
                    if (!isHomeUrl(tab?.url) && !isHomeUrl(pageUrl)) {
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
                        if (isAdRedirectUrl(targetUri)) {
                            adBlock.recordPopupBlocked()
                            return true
                        }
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

                        val tabSnapshot = allTabs.find { it.id == tabId }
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
        val list = if (isPrivate) privateTabList else normalTabList
        list.add(tab)
        if (autoSwitch) {
            // A new tab opens in its own world (normal tabs or private tabs)
            if (inPrivateMode != isPrivate) setPrivateMode(isPrivate)
            switchToTab(list.lastIndex)
        }
        tabCountBtn.text = tabs.size.toString()
        if (deferLoad) {
            tab.needsLoad = true
        } else {
            loadUrlInTab(tab, url)
        }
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
        allTabs.filter { isHomeUrl(it.url) || isHomeUrl(it.webView.url) }
            .forEach { loadUrlInTab(it, HOME_INTERNAL_URL) }
    }

    private fun switchToTab(index: Int) {
        if (index !in tabs.indices) return
        val target = tabs[index]
        activeIndex = index
        if (target.needsLoad) {
            target.needsLoad = false
            loadUrlInTab(target, target.url)
        }
        setBarsVisible(true, force = true)
        resetPullIndicator()
        webContainer.removeAllViews()
        target.webView.alpha = 0f
        target.webView.translationY = 20f * resources.displayMetrics.density
        webContainer.addView(
            target.webView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        target.webView.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260)
            .setInterpolator(DecelerateInterpolator(2f))
            .start()

        window.setFlags(
            if (target.isPrivate) WindowManager.LayoutParams.FLAG_SECURE else 0,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        val display = if (isHomeUrl(target.url)) "" else target.url
        urlBar.setText(if (target.isPrivate && display.isNotEmpty()) "🕶 $display" else display)
        tabCountBtn.text = tabs.size.toString()
        updateMediaPillForCurrentTab()
        updateNavButtons()
        persistOpenTabs()
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val wasPrivate = inPrivateMode
        val removed = tabs.removeAt(index)
        videoSniffer.clearTab(removed.id)
        removed.webView.destroy()
        if (tabs.isEmpty()) {
            if (wasPrivate) {
                exitPrivateMode()
            } else {
                createNewTab(HOME_INTERNAL_URL, isPrivate = false)
            }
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
        val dark = HyperTheme.from(this).dark
        val hasWallpaper = homeBgCustomDataUrl.isNotEmpty()
        // The page now sits between the bars, so it only needs a small gap
        val topPad = 16
        val botPad = 24

        val bodyClass = (if (dark) "dark" else "light") + (if (hasWallpaper) " wp" else "")
        val bodyStyle = if (hasWallpaper) {
            "style=\"background: linear-gradient(rgba(10,12,18,0.42), rgba(10,12,18,0.62)), url('$homeBgCustomDataUrl') center/cover no-repeat fixed;\""
        } else {
            ""
        }

        fun esc(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

        val nf = java.text.NumberFormat.getIntegerInstance()
        val blocked = nf.format(adBlock.threatsBlocked.get())
        val popups = nf.format(adBlock.popupsBlocked.get())
        val rules = nf.format(adBlock.ruleCount())

        val cardsHtml = StringBuilder()
        getBookmarks().forEachIndexed { idx, bm ->
            val initial = bm.title.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "Z"
            val hue = Math.abs(bm.title.hashCode() % 360)
            val hue2 = (hue + 32) % 360
            val delayMs = minOf(idx, 12) * 40
            cardsHtml.append(
                "<div class=\"app\" style=\"--h1:$hue;--h2:$hue2;--d:${delayMs}ms\" data-url=\"${esc(bm.url)}\">" +
                    "<button class=\"x\" onclick=\"event.stopPropagation();ZeroHome.removeBookmark($idx)\">✕</button>" +
                    "<div class=\"ic\">${esc(initial)}</div>" +
                    "<div class=\"lb\">${esc(bm.title)}</div>" +
                    "</div>"
            )
        }

        return """
<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no, viewport-fit=cover">
<style>
* { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
html, body { margin: 0; }
.light {
    --text: #14161a; --sub: #6b7280; --glass: rgba(255,255,255,0.8);
    --stroke: rgba(20,22,26,0.07); --field: #f2f4f7; --sheet: #ffffff;
    --bg: linear-gradient(180deg, #e8f0ff 0%, #f5f7fc 55%, #f2f4f7 100%);
}
.dark {
    --text: #ffffff; --sub: #98a2b3; --glass: rgba(255,255,255,0.07);
    --stroke: rgba(255,255,255,0.09); --field: rgba(255,255,255,0.08); --sheet: #1c1c1e;
    --bg: radial-gradient(circle at 85% 0%, #16233f, #0b0f1a 60%, #05070c 100%);
}
.wp {
    --text: #ffffff; --sub: rgba(255,255,255,0.75); --glass: rgba(255,255,255,0.14);
    --stroke: rgba(255,255,255,0.2); --field: rgba(255,255,255,0.16);
}
.wp .glass, .wp .search, .wp .round {
    -webkit-backdrop-filter: blur(14px); backdrop-filter: blur(14px);
}
body {
    --accent: #3482ff;
    min-height: 100vh;
    padding: ${topPad}px 18px ${botPad}px;
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    color: var(--text);
    background: var(--bg);
    overflow-x: hidden;
}
@keyframes rise { from { opacity: 0; transform: translateY(22px); } to { opacity: 1; transform: none; } }
@keyframes pop { from { opacity: 0; transform: scale(0.6); } to { opacity: 1; transform: none; } }
@keyframes up { from { transform: translateY(100%); } to { transform: none; } }
@keyframes fade { from { opacity: 0; } to { opacity: 1; } }
.rise { animation: rise 0.55s cubic-bezier(0.2, 0.8, 0.2, 1) backwards; animation-delay: calc(var(--i) * 70ms); }

.top { display: flex; justify-content: flex-end; height: 40px; }
.round {
    width: 40px; height: 40px; border-radius: 50%; font-size: 18px;
    background: var(--glass); border: 1px solid var(--stroke);
    display: flex; align-items: center; justify-content: center;
    transition: transform 0.25s cubic-bezier(0.34, 1.56, 0.64, 1);
}
.round:active { transform: scale(0.85); }

.clock { text-align: center; margin: 4px 0 22px; }
#time { font-size: 64px; font-weight: 300; letter-spacing: -2px; line-height: 1; }
#date { margin-top: 8px; font-size: 14px; color: var(--sub); font-weight: 500; }

.search {
    display: flex; align-items: center; gap: 10px; color: var(--sub);
    background: var(--glass); border: 1px solid var(--stroke);
    border-radius: 30px; padding: 6px 6px 6px 18px; margin-bottom: 18px;
    transition: transform 0.3s cubic-bezier(0.34, 1.56, 0.64, 1), border-color 0.2s, box-shadow 0.2s;
}
.search:focus-within {
    transform: scale(1.02); border-color: var(--accent);
    box-shadow: 0 0 0 3px rgba(52, 130, 255, 0.2);
}
.search input {
    flex: 1; min-width: 0; background: transparent; border: 0; outline: 0;
    color: var(--text); font-size: 16px; padding: 12px 0;
}
.search input::placeholder { color: var(--sub); }
.go {
    width: 42px; height: 42px; border: 0; border-radius: 50%;
    background: var(--accent); color: #fff; font-size: 18px; font-weight: 700;
    transition: transform 0.25s cubic-bezier(0.34, 1.56, 0.64, 1);
}
.go:active { transform: scale(0.85); }

.stats {
    display: flex; background: var(--glass); border: 1px solid var(--stroke);
    border-radius: 22px; padding: 14px 6px; margin-bottom: 26px;
}
.stat { flex: 1; text-align: center; }
.stat + .stat { border-left: 1px solid var(--stroke); }
.stat b { display: block; font-size: 20px; font-weight: 700; }
.stat span { font-size: 11px; color: var(--sub); }

.sechead { display: flex; justify-content: space-between; align-items: center; margin: 0 4px 14px; min-height: 28px; }
.sec { font-size: 12px; font-weight: 700; letter-spacing: 0.08em; color: var(--sub); }
.done {
    display: none; border: 0; border-radius: 14px; padding: 6px 14px;
    background: var(--accent); color: #fff; font-weight: 700; font-size: 12px;
}

.grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 20px 8px; }
.app {
    position: relative; display: flex; flex-direction: column; align-items: center;
    -webkit-user-select: none; user-select: none; -webkit-touch-callout: none;
    animation: pop 0.45s cubic-bezier(0.34, 1.56, 0.64, 1) backwards;
    animation-delay: var(--d, 0ms);
    transition: transform 0.25s cubic-bezier(0.34, 1.56, 0.64, 1);
}
.app:active { transform: scale(0.9); }
.ic {
    width: 58px; height: 58px; border-radius: 19px;
    display: flex; align-items: center; justify-content: center;
    font-size: 22px; font-weight: 800; color: #fff;
    background: linear-gradient(135deg, hsl(var(--h1), 82%, 64%), hsl(var(--h2), 80%, 48%));
    box-shadow: 0 6px 14px hsla(var(--h1), 80%, 45%, 0.28);
}
.add .ic {
    background: var(--glass); border: 1.5px dashed var(--sub);
    color: var(--sub); box-shadow: none; font-size: 28px; font-weight: 300;
}
.lb {
    margin-top: 8px; font-size: 12px; font-weight: 600; max-width: 100%;
    white-space: nowrap; overflow: hidden; text-overflow: ellipsis; text-align: center;
}
.x {
    display: none; position: absolute; top: -6px; left: calc(50% - 36px);
    width: 22px; height: 22px; border-radius: 50%; border: 0; padding: 0;
    background: #ff3b30; color: #fff; font-size: 11px; z-index: 2;
}
.edit .x { display: block; animation: pop 0.3s cubic-bezier(0.34, 1.56, 0.64, 1) backwards; }
.edit .add { display: none; }

.foot { text-align: center; margin-top: 36px; font-size: 11px; color: var(--sub); }

.modal {
    display: none; position: fixed; inset: 0; background: rgba(0,0,0,0.5);
    align-items: flex-end; justify-content: center; animation: fade 0.2s ease;
}
.sheet {
    width: 100%; max-width: 520px; background: var(--sheet); color: var(--text);
    border-radius: 28px 28px 0 0; padding: 14px 20px 28px;
    animation: up 0.4s cubic-bezier(0.2, 0.9, 0.25, 1);
}
.grab { width: 40px; height: 4px; border-radius: 2px; background: var(--sub); opacity: 0.4; margin: 0 auto 16px; }
.sheet h3 { margin: 0 0 14px; font-size: 18px; }
.sheet input {
    width: 100%; padding: 14px; margin-bottom: 12px; border-radius: 16px; border: 1px solid var(--stroke);
    background: var(--field); color: var(--text); font-size: 16px; outline: none;
}
.btns { display: flex; gap: 10px; }
.btns button {
    flex: 1; padding: 14px; border-radius: 16px; border: 0; font-weight: 700; font-size: 15px;
    transition: transform 0.2s cubic-bezier(0.34, 1.56, 0.64, 1);
}
.btns button:active { transform: scale(0.94); }

@media (prefers-reduced-motion: reduce) {
    * { animation: none !important; transition: none !important; }
}
</style>
</head>
<body class="$bodyClass" $bodyStyle>
    <div class="top rise" style="--i:0">
        <div class="round" onclick="ZeroHome.pickWallpaper()">🖼</div>
    </div>

    <div class="clock rise" style="--i:1">
        <div id="time">--:--</div>
        <div id="date"></div>
    </div>

    <form class="search rise" style="--i:2" onsubmit="event.preventDefault(); ZeroHome.openUrl(document.getElementById('q').value);">
        <svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"><circle cx="11" cy="11" r="7"></circle><path d="M20 20l-3.5-3.5"></path></svg>
        <input id="q" type="text" placeholder="Search Google or enter URL" autocomplete="off">
        <button class="go" type="submit">→</button>
    </form>

    <div class="stats glass rise" style="--i:3">
        <div class="stat"><b>$blocked</b><span>blocked</span></div>
        <div class="stat"><b>$popups</b><span>popups stopped</span></div>
        <div class="stat"><b>$rules</b><span>rules</span></div>
    </div>

    <div class="sechead rise" style="--i:4">
        <div class="sec">QUICK SITES</div>
        <button id="done" class="done" onclick="setEdit(false)">Done</button>
    </div>

    <div id="grid" class="grid">
        $cardsHtml
        <div class="app add" onclick="openAddModal()">
            <div class="ic">+</div>
            <div class="lb">Add site</div>
        </div>
    </div>

    <div class="foot rise" style="--i:6">Hold a site to edit  •  Immersive • Ad-Free • Fast</div>

    <div id="addModal" class="modal" onclick="if(event.target===this)closeAddModal()">
        <div class="sheet">
            <div class="grab"></div>
            <h3>Add homepage shortcut</h3>
            <input id="bmTitle" type="text" placeholder="Name (e.g. Manga)">
            <input id="bmUrl" type="text" placeholder="Site URL (e.g. atsu.moe)">
            <div class="btns">
                <button style="background:var(--field);color:var(--text)" onclick="closeAddModal()">Cancel</button>
                <button id="saveBmBtn" style="background:#3482ff;color:#fff" onclick="saveNewBm()">Save</button>
            </div>
        </div>
    </div>

    <script>
        var editing = false;
        var pressTimer = null;
        var isSavingBm = false;

        function tick() {
            var d = new Date();
            document.getElementById('time').textContent =
                d.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
            document.getElementById('date').textContent =
                d.toLocaleDateString([], { weekday: 'long', day: 'numeric', month: 'long' });
        }
        tick();
        setInterval(tick, 15000);

        function setEdit(on) {
            editing = on;
            document.getElementById('grid').classList.toggle('edit', on);
            document.getElementById('done').style.display = on ? 'block' : 'none';
        }

        var apps = document.querySelectorAll('.app[data-url]');
        for (var i = 0; i < apps.length; i++) {
            (function(el) {
                el.addEventListener('touchstart', function() {
                    pressTimer = setTimeout(function() {
                        setEdit(true);
                        if (navigator.vibrate) navigator.vibrate(12);
                    }, 500);
                }, { passive: true });
                ['touchend', 'touchmove', 'touchcancel'].forEach(function(ev) {
                    el.addEventListener(ev, function() { clearTimeout(pressTimer); }, { passive: true });
                });
                el.addEventListener('click', function() {
                    if (editing) return;
                    ZeroHome.openUrl(el.getAttribute('data-url'));
                });
                el.addEventListener('contextmenu', function(e) { e.preventDefault(); });
            })(apps[i]);
        }
        document.addEventListener('click', function(e) {
            if (editing && !e.target.closest('.app') && !e.target.closest('.done')) setEdit(false);
        });

        function openAddModal() {
            isSavingBm = false;
            var btn = document.getElementById('saveBmBtn');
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
            var t = document.getElementById('bmTitle').value;
            var u = document.getElementById('bmUrl').value;
            if (!u.trim()) return;
            isSavingBm = true;
            var btn = document.getElementById('saveBmBtn');
            btn.disabled = true;
            btn.style.opacity = '0.6';
            btn.textContent = 'Saved ✓';
            closeAddModal();
            ZeroHome.addBookmark(t, u);
        }
    </script>
</body>
</html>
"""
    }

    private fun openHyperSettingsDialog() {
        val theme = HyperTheme.from(this)
        val ui = HyperUi(this, theme)
        val dialog = Dialog(
            this,
            if (theme.dark) android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen
            else android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen
        )
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(theme.bg))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(theme.bg)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(40))
        }
        val closeSettings = { ui.animateOut(scroll) { dialog.dismiss() } }

        // HEADER: back button + large title
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val backBtn = TextView(this).apply {
            text = "‹"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            gravity = Gravity.CENTER
            background = roundBg(theme.card, ui.dpf(22))
            layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(44))
            hyperPress(0.88f)
            setOnClickListener { closeSettings() }
        }
        val titleTv = TextView(this).apply {
            text = "Settings"
            textSize = 32f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            setPadding(ui.dp(4), ui.dp(18), 0, ui.dp(16))
        }
        header.addView(backBtn)
        header.addView(titleTv)
        page.addView(header)

        // HERO CARD
        val hero = HeroCard(ui)
        hero.bind(adBlock.threatsBlocked.get(), adBlock.popupsBlocked.get(), adBlock.ruleCount())
        page.addView(hero, ui.cardParams(4))

        // SHIELDS
        page.addView(ui.section("MAX ADBLOCK & SHIELDS"))
        val blockingCard = ui.card()
        blockingCard.addRow(ui.toggleRow("🛡️", theme.blue, "Max Adblock + YT Skip", "Blocks ads, trackers and YouTube ads", adBlockOn) {
            adBlockOn = it
            currentTab()?.webView?.reload()
        })
        blockingCard.addRow(ui.toggleRow("🚫", theme.red, "Aggressive popup/tab guard", "Stops redirects and popup tabs", popupBlockOn) {
            popupBlockOn = it
        })
        blockingCard.addRow(ui.toggleRow("🍪", theme.orange, "Block 3rd-party cookies", "Stops cross-site tracking", block3pCookies) { enabled ->
            block3pCookies = enabled
            allTabs.forEach { CookieManager.getInstance().setAcceptThirdPartyCookies(it.webView, !enabled) }
        })
        page.addView(blockingCard, ui.cardParams())

        // FILTER LISTS
        page.addView(ui.section("FILTER LISTS"))
        lateinit var ruleValTv: TextView
        lateinit var updatedValTv: TextView
        val descriptions = mapOf(
            "oisd_small" to "Balanced. Fewest broken sites.",
            "hagezi_light" to "Ads and trackers.",
            "hagezi_pro" to "Maximum blocking. Uses more memory.",
            "oisd_big" to "Large list. More rules, more memory."
        )
        val listsCard = ui.card()
        for (fl in AdBlockEngine.FILTER_LISTS) {
            listsCard.addRow(ui.toggleRow("📋", theme.purple, fl.name, descriptions[fl.id], adBlock.isListEnabled(fl.id)) { on ->
                adBlock.setListEnabled(fl.id, on) {
                    runOnUiThread {
                        hero.setRules(adBlock.ruleCount())
                        ruleValTv.text = adBlock.ruleCount().toString()
                    }
                }
            })
        }
        listsCard.addRow(ui.toggleRow("🔄", theme.green, "Auto-update daily", "Updates lists quietly in the background", adBlock.isAutoUpdate()) {
            adBlock.setAutoUpdate(it)
        })
        val (rRow, rTv) = ui.valueRow("🧮", theme.gray, "Filter rules", adBlock.ruleCount().toString())
        ruleValTv = rTv
        listsCard.addRow(rRow)
        val (uRow, uTv) = ui.valueRow("⬇️", theme.blue, "Update filters now", adBlock.lastUpdatedText()) {
            updatedValTv.text = "Updating..."
            adBlock.updateFiltersFromOisd { ok, count ->
                runOnUiThread {
                    ruleValTv.text = count.toString()
                    hero.setRules(count)
                    updatedValTv.text = if (ok) "Just now" else "Failed (check network)"
                }
            }
        }
        updatedValTv = uTv
        listsCard.addRow(uRow)
        page.addView(listsCard, ui.cardParams())

        // HOMEPAGE
        page.addView(ui.section("HOMEPAGE"))
        val homeCard = ui.card()
        homeCard.addRow(ui.valueRow("🔖", theme.orange, "Add current page to Home", "Bookmark") {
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
        homeCard.addRow(ui.valueRow("🖼️", theme.teal, "Homepage wallpaper", "Pick from gallery") {
            dialog.dismiss()
            pickWallpaperLauncher.launch("image/*")
        }.first)
        page.addView(homeCard, ui.cardParams())

        // DATA
        page.addView(ui.section("DATA"))
        lateinit var historyCountTv: TextView
        val dataCard = ui.card()
        val activeDl = downloadHelper.activeCount()
        val totalDl = downloadHelper.getAllRecords().size
        val dlLabel = if (activeDl > 0) "$activeDl active • $totalDl total" else "$totalDl items"
        dataCard.addRow(ui.valueRow("📥", theme.blue, "Downloads", dlLabel) {
            dialog.dismiss()
            openDownloadsScreen()
        }.first)
        val (hRow, hTv) = ui.valueRow("🕘", theme.purple, "Browsing history", "${getHistory().size} sites") {
            openHistoryDialog(dialog) {
                historyCountTv.text = "${getHistory().size} sites"
            }
        }
        historyCountTv = hTv
        dataCard.addRow(hRow)
        dataCard.addRow(ui.valueRow("🧹", theme.teal, "Clear cache", "") {
            allTabs.forEach { it.webView.clearCache(true) }
            Toast.makeText(this@MainActivity, "Cache cleared", Toast.LENGTH_SHORT).show()
        }.first)
        dataCard.addRow(ui.valueRow("🧼", theme.orange, "Clear cookies & site data", "") {
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            Toast.makeText(this@MainActivity, "Cookies & site data cleared", Toast.LENGTH_SHORT).show()
        }.first)
        dataCard.addRow(ui.dangerRow("Clear browsing data") {
            allTabs.forEach {
                it.webView.clearCache(true)
                it.webView.clearHistory()
            }
            saveHistory(emptyList())
            historyCountTv.text = "0 sites"
            CookieManager.getInstance().removeAllCookies(null)
            WebStorage.getInstance().deleteAllData()
            Toast.makeText(this@MainActivity, "All browsing data cleared", Toast.LENGTH_SHORT).show()
        })
        page.addView(dataCard, ui.cardParams())

        // ABOUT
        page.addView(ui.section("ABOUT"))
        lateinit var updateStatusTv: TextView
        val aboutCard = ui.card()
        aboutCard.addRow(ui.valueRow("ℹ️", theme.gray, "Browser", "Zero Browser v1.2.6").first)
        aboutCard.addRow(ui.valueRow("👤", theme.gray, "Developer", "GUM SEI").first)
        aboutCard.addRow(ui.valueRow("🌐", theme.blue, "GitHub", "github.com/Abinpj1") {
            dialog.dismiss()
            currentTab()?.let { loadUrlInTab(it, "https://github.com/Abinpj1") }
        }.first)
        val (updRow, updTv) = ui.valueRow("🔔", theme.green, "Check for updates", "Tap to check") {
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
        aboutCard.addRow(updRow)
        page.addView(aboutCard, ui.cardParams())

        scroll.addView(page)
        dialog.setContentView(scroll)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                closeSettings()
                true
            } else {
                false
            }
        }
        dialog.show()
        ui.animateIn(scroll, page)
    }

    private fun updateNavButtons() {
        val wv = currentTab()?.webView
        val canBack = wv?.canGoBack() == true
        val canFwd = wv?.canGoForward() == true
        navBackCell?.animate()?.alpha(if (canBack) 1f else 0.3f)?.setDuration(150)?.start()
        navForwardCell?.animate()?.alpha(if (canFwd) 1f else 0.3f)?.setDuration(150)?.start()
    }

    private fun openHistoryDialog(
        parentSettingsDialog: Dialog? = null,
        onHistoryChanged: (() -> Unit)? = null
    ) {
        val theme = HyperTheme.from(this)
        val ui = HyperUi(this, theme)
        val dialog = Dialog(
            this,
            if (theme.dark) android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen
            else android.R.style.Theme_DeviceDefault_Light_NoActionBar_Fullscreen
        )
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(theme.bg))

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.bg)
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), 0)
        }
        rootLayout.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(ui.dp(16), ui.dp(12) + insets.systemWindowInsetTop, ui.dp(16), insets.systemWindowInsetBottom)
            insets
        }
        val closeHistory = { ui.animateOut(rootLayout) { dialog.dismiss() } }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, ui.dp(14))
        }
        val backBtn = TextView(this).apply {
            text = "‹"
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            gravity = Gravity.CENTER
            background = roundBg(theme.card, ui.dpf(22))
            layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(44))
            hyperPress(0.88f)
            setOnClickListener { closeHistory() }
        }
        val titleTv = TextView(this).apply {
            text = "History"
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            setPadding(ui.dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearBtn = TextView(this).apply {
            text = "Clear"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.danger)
            gravity = Gravity.CENTER
            background = roundBg(theme.card, ui.dpf(18))
            setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(9))
            hyperPress(0.9f)
        }
        header.addView(backBtn)
        header.addView(titleTv)
        header.addView(clearBtn)
        rootLayout.addView(header)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, ui.dp(24))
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
                    setTextColor(theme.sub)
                    gravity = Gravity.CENTER
                    setPadding(0, ui.dp(80), 0, 0)
                })
                return
            }
            val card = ui.card()
            items.forEachIndexed { idx, item ->
                val host = try {
                    Uri.parse(item.url).host ?: ""
                } catch (_: Exception) {
                    ""
                }
                val shownTitle = if (item.title.isBlank()) host else item.title
                val letter = shownTitle.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "•"
                val hue = Math.abs(shownTitle.hashCode() % 360)
                val whenStr = if (item.time > 0L) " • ${timeFmt.format(Date(item.time))}" else ""
                val sub = item.url.removePrefix("https://").removePrefix("http://").take(40) + whenStr
                card.addRow(
                    ui.historyRow(
                        letter, hue, shownTitle, sub,
                        onClick = {
                            closeHistory()
                            parentSettingsDialog?.dismiss()
                            currentTab()?.let { loadUrlInTab(it, item.url) }
                        },
                        onDelete = {
                            val updated = getHistory().toMutableList()
                            if (idx in updated.indices) {
                                updated.removeAt(idx)
                                saveHistory(updated)
                                onHistoryChanged?.invoke()
                                renderHistoryList()
                            }
                        }
                    )
                )
            }
            listContainer.addView(card, ui.cardParams())
        }

        clearBtn.setOnClickListener {
            saveHistory(emptyList())
            onHistoryChanged?.invoke()
            renderHistoryList()
            Toast.makeText(this, "History cleared", Toast.LENGTH_SHORT).show()
        }

        renderHistoryList()
        dialog.setContentView(rootLayout)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                closeHistory()
                true
            } else {
                false
            }
        }
        dialog.show()
        ui.animateIn(rootLayout, rootLayout)
    }

    private fun openTabSwitcherDialog() {
        val sheetPrivate = inPrivateMode
        val theme = HyperTheme.from(this)
        val ui = HyperUi(this, theme)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val r = ui.dpf(28)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable()
            bg.setColor(theme.bg)
            bg.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            background = bg
            setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(24))
        }

        val handleLp = LinearLayout.LayoutParams(ui.dp(40), ui.dp(4))
        handleLp.gravity = Gravity.CENTER_HORIZONTAL
        handleLp.bottomMargin = ui.dp(14)
        sheet.addView(View(this).apply {
            background = roundBg(theme.trackOff, ui.dpf(2))
            layoutParams = handleLp
        })

        fun closeThen(after: () -> Unit) {
            sheet.animate()
                .translationY(ui.dp(480).toFloat())
                .setDuration(220)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .withEndAction {
                    dialog.dismiss()
                    after()
                }
                .start()
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(4), 0, 0, ui.dp(14))
        }
        val titleTv = TextView(this).apply {
            text = if (sheetPrivate) "🕶 Private tabs (${tabs.size})" else "Tabs (${tabs.size})"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val privateBtn = TextView(this).apply {
            text = if (sheetPrivate) "Normal tabs" else "🕶 Private"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(theme.text)
            background = roundBg(theme.card, ui.dpf(18))
            setPadding(ui.dp(14), ui.dp(9), ui.dp(14), ui.dp(9))
            hyperPress(0.9f)
            setOnClickListener { closeThen { if (sheetPrivate) exitPrivateMode() else enterPrivateMode() } }
        }
        val newBtn = TextView(this).apply {
            text = "+ New"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = roundBg(theme.accent, ui.dpf(18))
            setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(9))
            hyperPress(0.9f)
            setOnClickListener { closeThen { createNewTab(HOME_INTERNAL_URL, isPrivate = sheetPrivate) } }
        }
        header.addView(titleTv)
        header.addView(privateBtn)
        header.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(8), 1) })
        header.addView(newBtn)
        sheet.addView(header)

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(listBox)
        }
        sheet.addView(scroll)

        fun renderTabs(animate: Boolean) {
            listBox.removeAllViews()
            titleTv.text = if (sheetPrivate) "🕶 Private tabs (${tabs.size})" else "Tabs (${tabs.size})"
            tabs.forEachIndexed { idx, tab ->
                val isActive = idx == activeIndex
                val cardColor = if (tab.isPrivate) 0xFF1E1E1E.toInt() else theme.card
                val textColor = if (tab.isPrivate) Color.WHITE else theme.text
                val subColor = if (tab.isPrivate) 0xFF9AA0A6.toInt() else theme.sub

                val card = LinearLayout(this)
                card.orientation = LinearLayout.HORIZONTAL
                card.gravity = Gravity.CENTER_VERTICAL
                val cardBg = GradientDrawable()
                cardBg.setColor(cardColor)
                cardBg.cornerRadius = ui.dpf(20)
                if (isActive) cardBg.setStroke(ui.dp(2), theme.accent)
                card.background = cardBg
                card.setPadding(ui.dp(12), ui.dp(12), ui.dp(6), ui.dp(12))
                val cardLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                cardLp.bottomMargin = ui.dp(10)
                card.layoutParams = cardLp

                val isHome = isHomeUrl(tab.url)
                val shownTitle = if (isHome) "Home" else tab.title
                val hue = Math.abs(shownTitle.hashCode() % 360).toFloat()
                val badge = TextView(this)
                badge.text = if (isHome) "⌂" else (shownTitle.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "•")
                badge.textSize = 17f
                badge.setTypeface(null, Typeface.BOLD)
                badge.setTextColor(Color.WHITE)
                badge.gravity = Gravity.CENTER
                badge.background = roundBg(Color.HSVToColor(floatArrayOf(hue, 0.6f, 0.92f)), ui.dpf(13))
                val badgeLp = LinearLayout.LayoutParams(ui.dp(40), ui.dp(40))
                badgeLp.marginEnd = ui.dp(12)
                badge.layoutParams = badgeLp

                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                col.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                val tTitle = TextView(this)
                tTitle.text = (if (tab.isPrivate) "🕶 " else "") + shownTitle
                tTitle.textSize = 15f
                tTitle.maxLines = 1
                tTitle.ellipsize = android.text.TextUtils.TruncateAt.END
                tTitle.setTypeface(null, Typeface.BOLD)
                tTitle.setTextColor(textColor)
                val tSub = TextView(this)
                tSub.text = if (isHome) "Zero Browser" else (Uri.parse(tab.url).host ?: tab.url)
                tSub.textSize = 12f
                tSub.maxLines = 1
                tSub.ellipsize = android.text.TextUtils.TruncateAt.END
                tSub.setTextColor(subColor)
                tSub.setPadding(0, ui.dp(2), 0, 0)
                col.addView(tTitle)
                col.addView(tSub)

                val close = TextView(this)
                close.text = "✕"
                close.textSize = 16f
                close.setTextColor(subColor)
                close.gravity = Gravity.CENTER
                close.layoutParams = LinearLayout.LayoutParams(ui.dp(44), ui.dp(44))
                close.setOnClickListener {
                    card.animate()
                        .alpha(0f)
                        .scaleX(0.9f)
                        .scaleY(0.9f)
                        .translationX(ui.dp(60).toFloat())
                        .setDuration(200)
                        .withEndAction {
                            closeTab(idx)
                            if (sheetPrivate && !inPrivateMode) dialog.dismiss() else renderTabs(false)
                        }
                        .start()
                }

                card.addView(badge)
                card.addView(col)
                card.addView(close)
                card.hyperPress(0.97f)
                card.setOnClickListener { closeThen { switchToTab(idx) } }
                listBox.addView(card)

                if (animate && idx < 8) {
                    card.alpha = 0f
                    card.translationY = ui.dp(24).toFloat()
                    card.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setStartDelay(120L + idx * 45L)
                        .setDuration(360)
                        .setInterpolator(DecelerateInterpolator(2.2f))
                        .start()
                }
            }
        }
        renderTabs(true)

        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.4f)
            attributes = attributes.apply { windowAnimations = 0 }
        }

        sheet.translationY = ui.dp(480).toFloat()
        dialog.show()
        sheet.animate()
            .translationY(0f)
            .setDuration(420)
            .setInterpolator(DecelerateInterpolator(2.4f))
            .start()
    }

    /** Fingerprint only: no PIN, no pattern, no password. Asked every single time. */
    private fun authenticatePrivate(onSuccess: () -> Unit) {
        val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG
        when (BiometricManager.from(this).canAuthenticate(strong)) {
            BiometricManager.BIOMETRIC_SUCCESS -> {
                // ready, show the fingerprint prompt below
            }
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> {
                Toast.makeText(
                    this,
                    "Add a fingerprint in your phone Settings first. Private tabs open with fingerprint only.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            else -> {
                Toast.makeText(
                    this,
                    "Fingerprint unlock is not available on this phone, so Private tabs stay locked.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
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
            .setTitle("Private tabs")
            .setSubtitle("Touch the fingerprint sensor to unlock")
            .setAllowedAuthenticators(strong)
            .setNegativeButtonText("Cancel")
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
