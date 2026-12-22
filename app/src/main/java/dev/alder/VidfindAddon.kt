package dev.alder

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Built-in addon for the vidsrc source (as used by 59de44955ebd/vidfind). Unlike the HTTP addons, vidsrc does not
 * expose the HLS link over a plain API: the embed page loads a player that fetches `master.m3u8` only after its
 * play button is clicked. So we load the embed in an offscreen WebView, click `#bigPlay`, and capture the
 * `master.m3u8` request. The captured URL is returned as a normal HLS [Stream]; the player then plays it natively.
 *
 * This is a primary source and is placed first (above StreamIMDb) by StreamsResolver.
 */
class VidfindAddon : Addon(
    org.json.JSONObject().apply {
        put("transportUrl", "direct://vidfind")
        put(
            "manifest",
            org.json.JSONObject().apply {
                put("id", "vidfind")
                put("name", "Vidfind")
                put("types", org.json.JSONArray().put("movie").put("series"))
                put("resources", org.json.JSONArray().put("stream"))
                put("idPrefixes", org.json.JSONArray().put("tt"))
            }
        )
    }
) {
    override fun streams(type: String, videoId: String, allowTorrents: Boolean, language: String): Addon.Streams {
        val ctx = AppContextHolder.context ?: return Addon.Streams(emptyList(), 0, 0)
        val streams = Vidfind.streams(ctx, type, videoId)
        return Addon.Streams(streams, 0, 0)
    }

    override fun subtitles(type: String, videoId: String, stream: Stream?, language: String): List<Subtitle> = emptyList()
}

object Vidfind {
    private const val HOST = "vidsrc.sh"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36 Edg/152.0.0.0"
    private const val PLAY_SELECTOR = "#bigPlay"
    private const val WAIT_SECONDS = 25L

    /** Resolve the embed URL for a videoId ("tt1234567" or "tt1234567:1:2"). */
    private fun embedUrl(type: String, videoId: String): String? {
        val clean = videoId.removePrefix("vidfind:")
        val imdb = clean.removePrefix("tt").split(":".toRegex()).first().split("_".toRegex()).first()
        if (imdb.isBlank()) return null
        val tt = "tt$imdb"
        return if (type == "series") {
            val parts = clean.split(":".toRegex())
            val se = parts.getOrNull(1)?.toIntOrNull() ?: 1
            val ep = parts.getOrNull(2)?.toIntOrNull() ?: 1
            "https://$HOST/embed/tv/$tt/$se/$ep"
        } else {
            "https://$HOST/embed/$tt"
        }
    }

    fun streams(context: Context, type: String, videoId: String): List<Stream> {
        val url = embedUrl(type, videoId) ?: return emptyList()
        android.util.Log.i("AlderVidfind", "streams type=$type videoId=$videoId url=$url")
        val master = extract(context, url) ?: run {
            android.util.Log.w("AlderVidfind", "no master.m3u8 captured for $videoId")
            return emptyList()
        }
        android.util.Log.i("AlderVidfind", "captured master: $master")
        return listOf(
            Stream(
                "Vidfind · HLS",
                "Vidfind",
                master,
                mapOf("User-Agent" to USER_AGENT),
                0L,
                null,
                "VIDFIND_$videoId",
                null,
                emptySet()
            )
        )
    }

    /** Load [embed] in an offscreen WebView, click the play button, and return the captured master.m3u8 (or null). */
    @SuppressLint("SetJavaScriptEnabled")
    private fun extract(context: Context, embed: String): String? {
        val latch = CountDownLatch(1)
        val holder = arrayOfNulls<String>(1)
        val ref = arrayOfNulls<WebView>(1)
        val main = Handler(Looper.getMainLooper())
        main.post {
            val webView = WebView(context)
            ref[0] = webView
            webView.settings.javaScriptEnabled = true
            webView.settings.domStorageEnabled = true
            webView.settings.mediaPlaybackRequiresUserGesture = false
            webView.settings.useWideViewPort = true
            webView.settings.loadWithOverviewMode = true
            webView.settings.userAgentString = USER_AGENT
            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val u = request.url.toString()
                    if (u.contains("master.m3u8") && holder[0] == null) {
                        holder[0] = u
                        latch.countDown()
                    } else if (u.contains(".m3u8") || u.contains("/embed/") || u.contains("player") || u.contains("vidsrc")) {
                        android.util.Log.i("AlderVidfind", "req: ${u.take(120)}")
                    }
                    return null
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    // The player only loads the stream after its play button is clicked. The real player is a
                    // cross-origin iframe (stellarconductornexus.com) whose #bigPlay can't be clicked from the top
                    // document, so navigate the top page to that iframe URL (keeping its vs token) to make the button
                    // top-level, then click it (with retries, since the player initialises after DOMContentLoaded).
                    fun poke() {
                        view.evaluateJavascript(
                            "(function(){" +
                                "var b=document.querySelector('$PLAY_SELECTOR');if(b){b.click();}" +
                                "var f=document.querySelector('iframe');" +
                                "if(f&&f.src&&f.src.indexOf('stellar')>=0&&window.location.href.indexOf('stellar')<0){window.location.href=f.src;}" +
                                "})();", null
                        )
                    }
                    poke()
                    view.postDelayed({ poke() }, 1_500)
                    view.postDelayed({ poke() }, 3_500)
                    view.postDelayed({ poke() }, 6_000)
                }
            }
            webView.loadUrl(embed)
        }
        val captured = try {
            latch.await(WAIT_SECONDS, TimeUnit.SECONDS)
            holder[0]
        } catch (_: InterruptedException) {
            null
        }
        // WebView must be destroyed on the thread that created it (the main thread).
        main.post { runCatching { ref[0]?.destroy() } }
        return captured
    }
}