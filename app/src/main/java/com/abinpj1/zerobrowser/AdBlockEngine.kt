package com.abinpj1.zerobrowser

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

class AdBlockEngine(private val context: Context) {

    class FilterList(
        val id: String,
        val name: String,
        val url: String,
        val onByDefault: Boolean
    )

    companion object {
        val FILTER_LISTS: List<FilterList> = listOf(
            FilterList(
                "oisd_small", "OISD Small",
                "https://small.oisd.nl/domainswild2", true
            ),
            FilterList(
                "hagezi_light", "HaGeZi Light",
                "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/light-onlydomains.txt", false
            ),
            FilterList(
                "hagezi_pro", "HaGeZi Pro (max blocking)",
                "https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/pro-onlydomains.txt", false
            ),
            FilterList(
                "oisd_big", "OISD Big",
                "https://big.oisd.nl/domainswild2", false
            )
        )

        private const val UPDATE_EVERY_MS = 24L * 60L * 60L * 1000L
    }

    private val prefs by lazy { context.getSharedPreferences("zero_adblock", Context.MODE_PRIVATE) }
    private val filterDir = File(context.filesDir, "filters")
    private val updateLock = Any()

    val threatsBlocked = AtomicInteger(0)
    val popupsBlocked = AtomicInteger(0)

    // First-party URL path signatures that host-only blockers miss
    private val badUrlPatterns = listOf(
        "/pagead/", "/adsid/", "/adserver", "/adservice", "/popunder", "/popads",
        "/vast?", "/vast/", "/vpaid", "/preroll", "/midroll", "/adunit",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "exoclick", "juicyads", "trafficjunky", "propellerads", "adsterra",
        "hilltopads", "clickadu", "monetag", "galaksion", "pushame",
        "/banner_ad", "/sponsor_ad", "fbevents.js", "gtag/js"
    )

    // Seed rules so blocking works immediately, even offline and before lists load
    private val defaultHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "google-analytics.com", "googletagmanager.com", "adservice.google.com",
        "connect.facebook.net", "ads.pubmatic.com", "adnxs.com", "rubiconproject.com",
        "openx.net", "criteo.com", "taboola.com", "outbrain.com", "mgid.com",
        "popads.net", "popcash.net", "propellerads.com", "adsterra.com",
        "exoclick.com", "juicyads.com", "trafficjunky.net", "hilltopads.net",
        "clickadu.com", "mc.yandex.ru", "scorecardresearch.com",
        "moatads.com", "amazon-adsystem.com", "advertising.com", "unityads.unity3d.com"
    )

    // Hosts that must never be blocked, even if a list contains them (keeps big sites working)
    private val neverBlock = setOf(
        "youtube.com", "m.youtube.com", "google.com", "gstatic.com",
        "github.com", "raw.githubusercontent.com", "githubusercontent.com"
    )

    @Volatile
    private var blockedHosts: Set<String> = HashSet(defaultHosts)

    init {
        val t = Thread {
            try {
                migrateOldCache()
                reloadFromDisk()
                if (isAutoUpdate() && isStale()) {
                    updateEnabledLists()
                }
            } catch (_: Exception) {
            }
        }
        t.isDaemon = true
        t.priority = Thread.MIN_PRIORITY
        t.start()
    }

    // ---------- Blocking checks ----------

    fun isBlocked(host: String): Boolean {
        val clean = host.lowercase().removePrefix("www.")
        if (clean.isEmpty()) return false
        val hosts = blockedHosts
        var candidate = clean
        var hit = false
        while (true) {
            if (hosts.contains(candidate)) {
                hit = true
                break
            }
            val dot = candidate.indexOf('.')
            if (dot == -1) break
            candidate = candidate.substring(dot + 1)
            if (candidate.indexOf('.') == -1) break
        }
        if (!hit) return false
        if (neverBlock.contains(clean)) return false
        threatsBlocked.incrementAndGet()
        return true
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

    // ---------- Settings helpers (used by the new settings screen) ----------

    fun isListEnabled(id: String): Boolean {
        val def = FILTER_LISTS.firstOrNull { it.id == id }?.onByDefault ?: false
        return prefs.getBoolean("list_on_$id", def)
    }

    fun setListEnabled(id: String, enabled: Boolean, onDone: () -> Unit = {}) {
        prefs.edit().putBoolean("list_on_$id", enabled).apply()
        val t = Thread {
            try {
                val list = FILTER_LISTS.firstOrNull { it.id == id }
                if (enabled && list != null && !File(filterDir, "$id.txt").exists()) {
                    synchronized(updateLock) { downloadList(list) }
                }
                reloadFromDisk()
            } catch (_: Exception) {
            }
            onDone()
        }
        t.isDaemon = true
        t.start()
    }

    fun isAutoUpdate(): Boolean = prefs.getBoolean("auto_update", true)

    fun setAutoUpdate(on: Boolean) {
        prefs.edit().putBoolean("auto_update", on).apply()
    }

    fun lastUpdatedText(): String {
        val ts = updatedAt()
        if (ts == 0L) return "Built-in rules (tap to sync)"
        val mins = ((System.currentTimeMillis() - ts) / 60000L).coerceAtLeast(0)
        return when {
            mins < 60 -> "$mins min ago"
            mins < 60 * 24 -> "${mins / 60} hr ago"
            else -> "${mins / (60 * 24)} d ago"
        }
    }

    // Kept with the old name so the current settings screen keeps working.
    // It now updates every enabled filter list.
    fun updateFiltersFromOisd(onDone: (Boolean, Int) -> Unit) {
        val t = Thread {
            val ok = try {
                updateEnabledLists()
            } catch (_: Exception) {
                false
            }
            onDone(ok, ruleCount())
        }
        t.isDaemon = true
        t.start()
    }

    // ---------- Filter list files ----------

    private fun updatedAt(): Long =
        prefs.getLong("lists_updated_at", prefs.getLong("oisd_updated_at", 0L))

    private fun isStale(): Boolean {
        val ts = updatedAt()
        return ts == 0L || System.currentTimeMillis() - ts > UPDATE_EVERY_MS
    }

    // Old versions saved the whole list as one giant string in SharedPreferences.
    // Move it into a file once, then remove it.
    private fun migrateOldCache() {
        val old = prefs.getString("oisd_hosts", null) ?: return
        try {
            filterDir.mkdirs()
            val target = File(filterDir, "oisd_small.txt")
            if (!target.exists() && old.isNotBlank()) {
                target.writeText(old)
            }
        } catch (_: Exception) {
        }
        prefs.edit().remove("oisd_hosts").apply()
    }

    private fun reloadFromDisk() {
        val set = HashSet<String>(131072)
        set.addAll(defaultHosts)
        for (list in FILTER_LISTS) {
            if (!isListEnabled(list.id)) continue
            val f = File(filterDir, "${list.id}.txt")
            if (!f.exists()) continue
            try {
                f.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.isNotEmpty()) set.add(line)
                    }
                }
            } catch (_: Exception) {
            }
        }
        blockedHosts = set
    }

    private fun updateEnabledLists(): Boolean {
        return synchronized(updateLock) {
            var okAny = false
            for (list in FILTER_LISTS) {
                if (!isListEnabled(list.id)) continue
                if (downloadList(list)) okAny = true
            }
            if (okAny) {
                reloadFromDisk()
                prefs.edit().putLong("lists_updated_at", System.currentTimeMillis()).apply()
            }
            okAny
        }
    }

    private fun downloadList(list: FilterList): Boolean {
        var conn: HttpURLConnection? = null
        try {
            filterDir.mkdirs()
            val c = URL(list.url).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = 10000
            c.readTimeout = 25000
            c.setRequestProperty("User-Agent", "ZeroBrowser")
            if (c.responseCode != 200) return false

            val tmp = File(filterDir, "${list.id}.tmp")
            var count = 0
            tmp.bufferedWriter().use { out ->
                c.inputStream.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        val d = parseDomain(raw) ?: continue
                        out.write(d)
                        out.newLine()
                        count++
                    }
                }
            }
            if (count < 1000) {
                tmp.delete()
                return false
            }
            val target = File(filterDir, "${list.id}.txt")
            target.delete()
            return tmp.renameTo(target)
        } catch (_: Exception) {
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseDomain(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty() || s[0] == '#' || s[0] == '!') return null
        val hash = s.indexOf('#')
        if (hash > 0) s = s.substring(0, hash).trim()
        val cut = maxOf(s.lastIndexOf(' '), s.lastIndexOf('\t'))
        if (cut != -1) s = s.substring(cut + 1)
        s = s.removePrefix("*.").lowercase()
        if (s.indexOf('.') <= 0) return null
        if (s.contains('/') || s.contains(':') || s.contains('*')) return null
        if (s.all { it.isDigit() || it == '.' }) return null
        return s
    }

    // ---------- Scripts injected into pages ----------

    // Early anti-adblock defuser + popup guard.
    // window.open now only works within 0.7 seconds of a real tap, so login popups still work.
    val earlyShieldJs: String = """
        (function() {
            try {
                if (window.__zeroEarly) return;
                window.__zeroEarly = true;
                window.canRunAds = true;
                window.isAdBlockActive = false;
                window.adblockEnabled = false;
                window.adsbygoogle = window.adsbygoogle || { loaded: true, push: function() {} };

                var lastTouch = 0;
                var mark = function() { lastTouch = Date.now(); };
                document.addEventListener('touchstart', mark, true);
                document.addEventListener('click', mark, true);
                var realOpen = window.open;
                window.open = function() {
                    if (Date.now() - lastTouch < 700) {
                        return realOpen.apply(window, arguments);
                    }
                    return null;
                };
            } catch (e) {}
        })();
    """.trimIndent()

    // Cosmetic hiding (pure CSS, very light) + YouTube ad skipper
    val dynamicCosmeticAndYtJs: String = """
        (function() {
            if (window.__zeroShieldInjected) return;
            window.__zeroShieldInjected = true;

            var styleId = '__zero_cosmetic_css';
            if (!document.getElementById(styleId)) {
                var rules = [
                    'ins.adsbygoogle', '.adsbygoogle', '[id^="div-gpt-ad"]', '[data-ad-slot]',
                    '[data-google-query-id]', 'iframe[id^="google_ads_iframe"]', '[id*="google_ads"]',
                    '[class*="ad-banner"]', '[class*="ad_banner"]', '[class*="sponsored-"]',
                    '[aria-label="Advertisement"]', '.ad-container', '.ad-slot', '.popup-ad',
                    '[id*="taboola"]', '[id*="outbrain"]', '.mgbox',
                    'iframe[src*="doubleclick"]', 'iframe[src*="googlesyndication"]',
                    'iframe[src*="exoclick"]', 'iframe[src*="adsterra"]',
                    '.ytp-ad-module', '.ytp-ad-overlay-container', '.ytp-ad-image-overlay',
                    'ytd-ad-slot-renderer', 'ytd-display-ad-renderer', 'ytd-promoted-video-renderer',
                    'ytd-in-feed-ad-layout-renderer', 'ytd-banner-promo-renderer', '#masthead-ad',
                    'ytm-promoted-sparkles-web-renderer', 'ytm-companion-slot-renderer',
                    'ytm-promoted-video-renderer', 'ytm-ad-slot-renderer'
                ];
                var st = document.createElement('style');
                st.id = styleId;
                st.textContent = rules.join(',') +
                    '{display:none !important;height:0 !important;min-height:0 !important;' +
                    'opacity:0 !important;pointer-events:none !important;}';
                (document.head || document.documentElement).appendChild(st);
            }

            if (location.hostname.indexOf('youtube.com') !== -1) {
                var savedMuted = null;
                var savedRate = 1;
                var skipSelectors = [
                    '.ytp-ad-skip-button', '.ytp-ad-skip-button-modern',
                    '.ytp-skip-ad-button', 'button[id^="skip-button"]',
                    '.ytp-ad-overlay-close-button'
                ];
                var tick = function() {
                    if (document.hidden) return;
                    var player = document.querySelector('.html5-video-player');
                    var video = document.querySelector('video.html5-main-video') || document.querySelector('video');
                    var adShowing = player && (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting'));
                    if (adShowing && video) {
                        if (savedMuted === null) {
                            savedMuted = video.muted;
                            savedRate = video.playbackRate || 1;
                        }
                        video.muted = true;
                        video.playbackRate = 16;
                        if (isFinite(video.duration) && video.duration > 0) {
                            video.currentTime = video.duration;
                        }
                    } else if (savedMuted !== null && video) {
                        video.muted = savedMuted;
                        video.playbackRate = savedRate;
                        savedMuted = null;
                    }
                    for (var i = 0; i < skipSelectors.length; i++) {
                        var btn = document.querySelector(skipSelectors[i]);
                        if (btn) btn.click();
                    }
                };
                setInterval(tick, 400);
            }
        })();
    """.trimIndent()
}
