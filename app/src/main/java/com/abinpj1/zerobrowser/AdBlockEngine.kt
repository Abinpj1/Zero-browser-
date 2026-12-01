package com.abinpj1.zerobrowser

import android.content.Context
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class AdBlockEngine(private val context: Context) {

    private val prefs by lazy { context.getSharedPreferences("zero_adblock", Context.MODE_PRIVATE) }
    private val blockedHosts = ConcurrentHashMap.newKeySet<String>()

    val threatsBlocked = AtomicInteger(0)
    val popupsBlocked = AtomicInteger(0)

    // First-party URL path & query signatures that host-only blockers miss
    private val badUrlPatterns = listOf(
        "/pagead/", "/adsid/", "/adserver", "/adservice", "/popunder", "/popads",
        "/vast?", "/vast/", "/vpaid", "/preroll", "/midroll", "/adunit",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "exoclick", "juicyads", "trafficjunky", "propellerads", "adsterra",
        "hilltopads", "clickadu", "monetag", "galaksion", "pushame",
        "/banner_ad", "/sponsor_ad", "analytics.js", "fbevents.js", "gtag/js"
    )

    // Seed rules so blocking works immediately offline before OISD sync
    private val defaultHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "googletagmanager.com", "adservice.google.com",
        "connect.facebook.net", "ads.pubmatic.com", "adnxs.com", "rubiconproject.com",
        "openx.net", "criteo.com", "taboola.com", "outbrain.com", "mgid.com",
        "popads.net", "popcash.net", "propellerads.com", "adsterra.com",
        "exoclick.com", "juicyads.com", "trafficjunky.net", "hilltopads.net",
        "clickadu.com", "yandex.ru", "mc.yandex.ru", "scorecardresearch.com",
        "moatads.com", "amazon-adsystem.com", "advertising.com", "unityads.unity3d.com"
    )

    init {
        blockedHosts.addAll(defaultHosts)
        val cached = prefs.getString("oisd_hosts", null)
        if (!cached.isNullOrBlank()) {
            cached.lineSequence().forEach { line ->
                val h = line.trim()
                if (h.isNotEmpty()) blockedHosts.add(h)
            }
        }
    }

    fun isBlocked(host: String): Boolean {
        val clean = host.lowercase().removePrefix("www.")
        if (clean.isEmpty()) return false
        if (blockedHosts.contains(clean)) {
            threatsBlocked.incrementAndGet()
            return true
        }
        var dotIdx = clean.indexOf('.')
        while (dotIdx != -1) {
            val parent = clean.substring(dotIdx + 1)
            if (blockedHosts.contains(parent)) {
                threatsBlocked.incrementAndGet()
                return true
            }
            dotIdx = clean.indexOf('.', dotIdx + 1)
        }
        return false
    }

    fun isUrlBlocked(fullUrl: String, host: String): Boolean {
        if (isBlocked(host)) return true
        val lower = fullUrl.lowercase()
        for (pattern in badUrlPatterns) {
            if (lower.contains(pattern)) {
                threatsBlocked.incrementAndGet()
                return true
            }
        }
        return false
    }

    fun recordPopupBlocked() {
        popupsBlocked.incrementAndGet()
    }

    fun ruleCount(): Int = blockedHosts.size + badUrlPatterns.size

    fun lastUpdatedText(): String {
        val ts = prefs.getLong("oisd_updated_at", 0L)
        if (ts == 0L) return "Built-in rules (tap to sync OISD)"
        val mins = ((System.currentTimeMillis() - ts) / 60000L).coerceAtLeast(0)
        return if (mins < 60) "$mins min ago" else "${mins / 60} hr ago"
    }

    fun updateFiltersFromOisd(onDone: (Boolean, Int) -> Unit) {
        Thread {
            try {
                val raw = URL("https://small.oisd.nl/domainswild2").readText()
                val parsed = HashSet<String>(60000)
                parsed.addAll(defaultHosts)
                raw.lineSequence().forEach { line ->
                    val trimmed = line.trim().removePrefix("*.")
                    if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains('.')) {
                        parsed.add(trimmed.lowercase())
                    }
                }
                if (parsed.size > 1000) {
                    blockedHosts.clear()
                    blockedHosts.addAll(parsed)
                    prefs.edit()
                        .putString("oisd_hosts", parsed.joinToString("\n"))
                        .putLong("oisd_updated_at", System.currentTimeMillis())
                        .apply()
                    onDone(true, ruleCount())
                } else {
                    onDone(false, ruleCount())
                }
            } catch (_: Exception) {
                onDone(false, ruleCount())
            }
        }.start()
    }

    // Early anti-adblock defuser + popup window neuter script
    val earlyShieldJs: String = """
        (function() {
            try {
                window.canRunAds = true;
                window.isAdBlockActive = false;
                window.adblockEnabled = false;
                window.adsbygoogle = window.adsbygoogle || { loaded: true, push: function() {} };
                window.open = function() { return null; };
            } catch (e) {}
        })();
    """.trimIndent()

    // Dynamic MutationObserver cosmetic filter + YouTube ad auto-skipper
    val dynamicCosmeticAndYtJs: String = """
        (function() {
            if (window.__zeroShieldInjected) return;
            window.__zeroShieldInjected = true;

            const styleId = '__zero_cosmetic_css';
            if (!document.getElementById(styleId)) {
                const st = document.createElement('style');
                st.id = styleId;
                st.textContent = `
                    ins.adsbygoogle, [id^="div-gpt-ad"], [class*="ad-banner"], [class*="ad_banner"],
                    [class*="sponsored-"], [id*="taboola"], [id*="outbrain"], .mgbox,
                    iframe[src*="doubleclick"], iframe[src*="googlesyndication"],
                    iframe[src*="exoclick"], iframe[src*="adsterra"],
                    .ytp-ad-module, .ytp-ad-overlay-container, ytd-ad-slot-renderer,
                    ytm-promoted-sparkles-web-renderer, ytm-companion-slot-renderer {
                        display: none !important;
                        height: 0 !important;
                        min-height: 0 !important;
                        opacity: 0 !important;
                        pointer-events: none !important;
                    }
                `;
                (document.head || document.documentElement).appendChild(st);
            }

            // YouTube Ad Skipper & Fast-Forwarder
            if (location.hostname.includes('youtube.com')) {
                setInterval(() => {
                    const player = document.querySelector('.html5-video-player');
                    const video = document.querySelector('video');
                    const adShowing = player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
                    if (adShowing && video) {
                        video.muted = true;
                        if (isFinite(video.duration) && video.duration > 0) {
                            video.currentTime = video.duration;
                        }
                    }
                    const skipSelectors = [
                        '.ytp-ad-skip-button', '.ytp-ad-skip-button-modern',
                        '.ytp-skip-ad-button', 'button[id^="skip-button"]',
                        '.ytp-ad-overlay-close-button'
                    ];
                    for (const sel of skipSelectors) {
                        const btn = document.querySelector(sel);
                        if (btn) btn.click();
                    }
                }, 350);
            }
        })();
    """.trimIndent()
}
