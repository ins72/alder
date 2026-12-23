package dev.alder

import android.content.Context
import android.util.Log
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Subtitle translation via free web APIs (no Google Play Services required). */
object TranslationHelper {
    private val cache = mutableMapOf<String, String>()

    /** Translation service: "mymemory" or "libretranslate". */
    private var service = "mymemory"
    /** LibreTranslate server URL (used when service == "libretranslate"). */
    private var libreServer = "https://libretranslate.de"

    fun setService(s: String) { service = s }
    fun setLibreServer(url: String) { libreServer = url.trimEnd { it == '/' } }
    fun serviceName(): String = service

    private fun key(source: String, target: String, text: String) = "$service|$source->$target|${text.hashCode()}"

    /**
     * Translate [text] from [sourceLang] to [targetLang] via a free web API.
     * Blocks on a background thread. Returns [text] unchanged if translation fails.
     */
    fun translate(context: Context, text: String, sourceLang: String, targetLang: String): String {
        if (text.isBlank() || sourceLang == targetLang) return text
        val k = key(sourceLang, targetLang, text)
        cache[k]?.let { return it }

        var result = text
        try {
            when (service) {
                "libretranslate" -> result = translateLibre(text, sourceLang, targetLang)
                else -> result = translateMyMemory(text, sourceLang, targetLang)
            }
        } catch (e: Exception) {
            Log.e("TranslationHelper", "Translation request failed ($service)", e)
        }

        cache[k] = result
        return result
    }

    /** Only cache real translations: a failed call returns the original text, which must not be cached
     *  (or we'd never retry). */
    fun translateCached(context: Context, text: String, sourceLang: String, targetLang: String): String {
        if (text.isBlank() || sourceLang == targetLang) return text
        val k = key(sourceLang, targetLang, text)
        cache[k]?.let { return it }

        var result = text
        val useLibre = libreServer.isNotEmpty()
        try {
            Log.i("TranslationHelper", "translateCached: service=$service useLibre=$useLibre source=$sourceLang target=$targetLang text=$text")
            when {
                useLibre -> result = translateLibre(text, sourceLang, targetLang)
                else -> result = translateMyMemory(text, sourceLang, targetLang)
            }
        } catch (e: Exception) {
            Log.e("TranslationHelper", "Translation request failed (useLibre=$useLibre)", e)
        }

        if (result != text) cache[k] = result
        return result
    }

    private fun translateMyMemory(text: String, sourceLang: String, targetLang: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val urlStr = "https://api.mymemory.translated.net/get?q=$encoded&langpair=$sourceLang|$targetLang"
        val url = URL(urlStr)
        val conn = url.openConnection() as HttpURLConnection
        conn.apply {
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            connectTimeout = (TimeUnit.SECONDS.toMillis(15)).toInt()
            readTimeout = (TimeUnit.SECONDS.toMillis(15)).toInt()
        }
        var result: String? = null
        try {
            if (conn.responseCode == 200) {
                conn.inputStream.use { inputStream ->
                    val response = inputStream.bufferedReader().readText()
                    Log.i("TranslationHelper", "MyMemory response: $response")
                    result = unescapeJson(response)
                }
            } else {
                Log.e("TranslationHelper", "MyMemory HTTP ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
        return result ?: text
    }

    /** Parse the response JSON and return the decoded translatedText (full Unicode entity support). */
    private fun unescapeJson(response: String): String? {
        try {
            val obj = JSONObject(response)
            val data = obj.optJSONObject("responseData") ?: return null
            val translated = data.optString("translatedText", null) ?: return null
            return unescapeHtml(translated)
        } catch (e: Exception) {
            Log.e("TranslationHelper", "Bad JSON response: $response")
            return null
        }
    }

    private fun translateLibre(text: String, sourceLang: String, targetLang: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8")
        val form = "q=$encoded&source=$sourceLang&target=$targetLang&format=text"
        try {
            val response = Http.postForm("$libreServer/translate", form, timeoutMs = 15_000)
            return parseLibreResponse(response) ?: text
        } catch (e: Exception) {
            Log.e("TranslationHelper", "LibreTranslate request failed", e)
            return text
        }
    }

    /** LibreTranslate returns {"translatedText":"..."} directly (no "responseData" wrapper like MyMemory). */
    private fun parseLibreResponse(response: String): String? {
        try {
            val obj = JSONObject(response)
            val translated = obj.optString("translatedText", null) ?: return null
            return unescapeHtml(translated)
        } catch (e: Exception) {
            Log.e("TranslationHelper", "Bad LibreTranslate JSON: $response")
            return null
        }
    }

    private fun unescapeHtml(s: String): String {
        var r = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ")
        // Handle numeric entities like &#233; or &#x1F600;
        val entityRegex = Regex("&#(\\d+);|&#x([0-9a-fA-F]+);")
        r = entityRegex.replace(r) { m ->
            val cp = if (m.groupValues[1] != null) m.groupValues[1].toInt()
            else Integer.parseInt(m.groupValues[2]!!, 16)
            Character.toString(cp.toChar())
        }
        return r
    }

    fun clearCache() { cache.clear() }

    fun release() { clearCache() }
}
