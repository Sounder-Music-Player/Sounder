package org.nov0caina.sounder.online.migration

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import timber.log.Timber as L

/**
 * Controlled, lazy, read-only on-device WebView extractor used ONLY for Spotify Tier 2:
 * - public playlists that hit the 100-track HTTP embed cap, and
 * - public Spotify user profile pages (`/user/{id}`).
 *
 * Strictly does NOT prompt for login and does NOT attempt to bypass captchas or login walls.
 * Always clears cookies/cache and destroys the WebView unconditionally in `finally`.
 */
@Singleton
class SpotifyWebViewFallback @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    data class WebViewPlaylistResult(
        val title: String?,
        val coverUrl: String?,
        val tracks: List<ImportedTrackCandidate>,
        val blockedByLoginOrChallenge: Boolean,
    )

    data class WebViewProfileResult(
        val playlists: List<ImportedPlaylistPreview>,
        val blockedByLoginOrChallenge: Boolean,
    )

    suspend fun extractPlaylist(url: String): WebViewPlaylistResult =
        withContext(Dispatchers.Main.immediate) {
            var webView: WebView? = null
            try {
                val wv = createScopedWebView().also { webView = it }
                val loaded = loadPage(wv, url, TIMEOUT_MS)
                if (!loaded) {
                    return@withContext WebViewPlaylistResult(null, null, emptyList(), blockedByLoginOrChallenge = false)
                }
                // Wait briefly for SPA hydration of public tracklist rows.
                delay(HYDRATION_DELAY_MS)
                val raw = evaluateJs(wv, EXTRACT_PLAYLIST_JS) ?: return@withContext WebViewPlaylistResult(
                    null, null, emptyList(), blockedByLoginOrChallenge = false,
                )
                parsePlaylistJsResult(raw)
            } catch (t: Throwable) {
                L.w(t, "Spotify WebView playlist extraction failed")
                WebViewPlaylistResult(null, null, emptyList(), blockedByLoginOrChallenge = false)
            } finally {
                cleanupWebView(webView)
            }
        }

    suspend fun extractProfilePlaylists(url: String): WebViewProfileResult =
        withContext(Dispatchers.Main.immediate) {
            var webView: WebView? = null
            try {
                val wv = createScopedWebView().also { webView = it }
                val loaded = loadPage(wv, url, TIMEOUT_MS)
                if (!loaded) {
                    return@withContext WebViewProfileResult(emptyList(), blockedByLoginOrChallenge = false)
                }
                delay(HYDRATION_DELAY_MS)
                val raw = evaluateJs(wv, EXTRACT_PROFILE_JS) ?: return@withContext WebViewProfileResult(
                    emptyList(), blockedByLoginOrChallenge = false,
                )
                parseProfileJsResult(raw)
            } catch (t: Throwable) {
                L.w(t, "Spotify WebView profile extraction failed")
                WebViewProfileResult(emptyList(), blockedByLoginOrChallenge = false)
            } finally {
                cleanupWebView(webView)
            }
        }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createScopedWebView(): WebView {
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = false
            settings.blockNetworkImage = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.userAgentString = ExternalLinkRouter.DESKTOP_USER_AGENT
        }
    }

    private suspend fun loadPage(webView: WebView, url: String, timeoutMs: Long): Boolean {
        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        return false
                    }

                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        if (cont.isActive) cont.resume(true)
                    }
                }
                cont.invokeOnCancellation {
                    webView.stopLoading()
                }
                webView.loadUrl(url)
            }
        }
        return result == true
    }

    private suspend fun evaluateJs(webView: WebView, script: String): String? =
        withTimeoutOrNull(5_000L) {
            suspendCancellableCoroutine { cont ->
                webView.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(unescapeJsString(value))
                }
            }
        }

    private fun cleanupWebView(webView: WebView?) {
        try {
            webView?.stopLoading()
            webView?.clearHistory()
            webView?.clearCache(true)
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            webView?.destroy()
        } catch (t: Throwable) {
            L.w(t, "Failed to clean up Spotify WebView")
        }
    }

    companion object {
        private const val TIMEOUT_MS = 15_000L
        private const val HYDRATION_DELAY_MS = 2_500L

        private val EXTRACT_PLAYLIST_JS = """
            (function() {
              try {
                var bodyText = (document.body && document.body.innerText) ? document.body.innerText.toLowerCase() : '';
                var hasChallenge = (location.href.indexOf('accounts.spotify.com') !== -1) ||
                  (document.querySelector('iframe[src*="captcha"], iframe[src*="recaptcha"], iframe[src*="turnstile"]') !== null);
                var hasLoginWall = bodyText.indexOf('log in to continue') !== -1 || bodyText.indexOf('inicia sesión para continuar') !== -1;
                var titleEl = document.querySelector('h1');
                var title = titleEl ? titleEl.textContent.trim() : null;
                var imgEl = document.querySelector('meta[property="og:image"]');
                var cover = imgEl ? imgEl.getAttribute('content') : null;
                var rows = document.querySelectorAll('[data-testid="tracklist-row"]');
                var tracks = [];
                for (var i = 0; i < rows.length; i++) {
                  var row = rows[i];
                  var trackLink = row.querySelector('a[href*="/track/"]');
                  var t = trackLink ? trackLink.textContent.trim() : '';
                  var artistLinks = row.querySelectorAll('a[href*="/artist/"]');
                  var artists = [];
                  for (var j = 0; j < artistLinks.length; j++) {
                    var an = artistLinks[j].textContent.trim();
                    if (an && artists.indexOf(an) === -1) artists.push(an);
                  }
                  var albumLink = row.querySelector('a[href*="/album/"]');
                  var album = albumLink ? albumLink.textContent.trim() : null;
                  var durMatch = (row.innerText || '').match(/\b(\d{1,2}):(\d{2})\b\s*$/m);
                  var durMs = durMatch ? ((parseInt(durMatch[1], 10) * 60 + parseInt(durMatch[2], 10)) * 1000) : null;
                  if (t && artists.length > 0) {
                    tracks.push({ title: t, artist: artists.join(', '), album: album, durationMs: durMs });
                  }
                }
                return JSON.stringify({ title: title, cover: cover, tracks: tracks, blocked: hasChallenge || hasLoginWall });
              } catch (e) {
                return JSON.stringify({ tracks: [], blocked: false });
              }
            })();
        """.trimIndent()

        private val EXTRACT_PROFILE_JS = """
            (function() {
              try {
                var hasChallenge = (location.href.indexOf('accounts.spotify.com') !== -1) ||
                  (document.querySelector('iframe[src*="captcha"], iframe[src*="recaptcha"], iframe[src*="turnstile"]') !== null);
                var links = document.querySelectorAll('a[href*="/playlist/"]');
                var seen = {};
                var playlists = [];
                for (var i = 0; i < links.length; i++) {
                  var href = links[i].getAttribute('href') || '';
                  var m = href.match(/\/playlist\/([a-zA-Z0-9]+)/);
                  if (!m) continue;
                  var id = m[1];
                  if (seen[id]) continue;
                  var text = (links[i].textContent || '').trim();
                  if (!text) continue;
                  seen[id] = true;
                  playlists.push({ id: id, title: text, url: 'https://open.spotify.com/playlist/' + id });
                }
                return JSON.stringify({ playlists: playlists, blocked: hasChallenge });
              } catch (e) {
                return JSON.stringify({ playlists: [], blocked: false });
              }
            })();
        """.trimIndent()

        internal fun unescapeJsString(raw: String?): String? {
            if (raw.isNullOrBlank() || raw == "null") return null
            return try {
                JSONObject("{\"v\":$raw}").optString("v")
            } catch (_: Exception) {
                raw.trim('"')
            }
        }

        internal fun parsePlaylistJsResult(jsonString: String): WebViewPlaylistResult {
            val root = JSONObject(jsonString)
            val title = root.optString("title").takeIf { it.isNotBlank() && it != "null" }
            val cover = root.optString("cover").takeIf { it.isNotBlank() && it != "null" }
            val blocked = root.optBoolean("blocked", false)
            val arr = root.optJSONArray("tracks") ?: JSONArray()
            val tracks = mutableListOf<ImportedTrackCandidate>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val t = obj.optString("title").trim()
                val a = obj.optString("artist").trim()
                if (t.isBlank() || a.isBlank()) continue
                val album = obj.optString("album").trim().takeIf { it.isNotBlank() && it != "null" }
                val dur = obj.optLong("durationMs", 0L).takeIf { it > 0L }
                tracks.add(ImportedTrackCandidate(tracks.size, t, a, album, dur))
            }
            return WebViewPlaylistResult(title, cover, tracks, blocked)
        }

        internal fun parseProfileJsResult(jsonString: String): WebViewProfileResult {
            val root = JSONObject(jsonString)
            val blocked = root.optBoolean("blocked", false)
            val arr = root.optJSONArray("playlists") ?: JSONArray()
            val playlists = mutableListOf<ImportedPlaylistPreview>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val title = obj.optString("title").trim()
                val url = obj.optString("url").trim()
                if (id.isBlank() || title.isBlank()) continue
                playlists.add(
                    ImportedPlaylistPreview(
                        sourceId = id,
                        title = title,
                        trackCount = null,
                        coverUrl = null,
                        sourceUrl = url.ifBlank { "https://open.spotify.com/playlist/$id" },
                        provider = MigrationProvider.SPOTIFY,
                    )
                )
            }
            return WebViewProfileResult(playlists, blocked)
        }
    }
}
