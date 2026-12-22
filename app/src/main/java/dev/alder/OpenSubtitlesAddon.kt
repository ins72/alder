package dev.alder

import org.json.JSONArray
import org.json.JSONObject

private const val TMDB_KEY = "844dba0bfd8f3a4f3799f6130ef9e335"

class OpenSubtitlesAddon : Addon(
    JSONObject().apply {
        put("transportUrl", "https://opensubtitles-v3.strem.io/manifest.json")
        put(
            "manifest",
            JSONObject().apply {
                put("id", "org.opensubtitles")
                put("name", "OpenSubtitles")
                put("types", JSONArray().put("movie").put("series"))
                put("resources", JSONArray().put("subtitles"))
            }
        )
    },
) {
    /** OpenSubtitles V3 needs IMDb IDs (tt prefix). If videoId is a TMDB numeric id, look up the IMDb id via TMDb.
     *  Never appends subtitleExtras to the URL — OpenSubtitles V3 only accepts /subtitles/{type}/{id}.json */
    override fun subtitles(type: String, videoId: String, stream: Stream?, language: String): List<Subtitle> {
        val tryIds = if (videoId.startsWith("tt")) listOf(videoId) else imdbIdsFor(videoId) + listOf(videoId)
        android.util.Log.i("OpenSubtitles", "subtitles type=$type videoId=$videoId tryIds=$tryIds")
        for (id in tryIds) {
            try {
                val request = "https://opensubtitles-v3.strem.io/subtitles/$type/$id.json" + if (language.isNotEmpty()) "?language=$language" else ""
                android.util.Log.i("OpenSubtitles", "GET $request")
                val subs = JSONObject(Http.get(request, false, timeoutMs = 8_000)).optJSONArray("subtitles").objects().mapNotNull { s ->
                    Subtitle(s.text("url") ?: return@mapNotNull null, s.text("lang") ?: "und", descriptor.optString("name", "OpenSubtitles"))
                }
                android.util.Log.i("OpenSubtitles", "got ${subs.size} subs for $id")
                if (subs.isNotEmpty()) return subs
            } catch (e: Throwable) {
                android.util.Log.w("OpenSubtitles", "failed for $id: ${e.message}")
            }
        }
        android.util.Log.i("OpenSubtitles", "no subs found for videoId=$videoId")
        return emptyList()
    }

    /** Convert a TMDB numeric id (optionally with :season:episode suffix) to its IMDb tt id via TMDb. */
    private fun imdbIdsFor(videoId: String): List<String> {
        val baseId = videoId.substringBefore(':')
        if (!baseId.all { it.isDigit() }) return emptyList()
        val isSeries = videoId.contains(":")
        val mediaType = if (isSeries) "tv" else "movie"
        return runCatching {
            val json = JSONObject(Http.get("https://api.themoviedb.org/3/$mediaType/$baseId?api_key=$TMDB_KEY&append_to_response=external_ids", false, timeoutMs = 5_000))
            val imdbId = json.optJSONObject("external_ids")?.text("imdb_id") ?: return@runCatching emptyList()
            if (!imdbId.startsWith("tt")) return@runCatching emptyList()
            val suffix = if (isSeries) videoId.substring(videoId.indexOf(':')) else ""
            listOf("$imdbId$suffix")
        }.getOrDefault(emptyList())
    }
}
