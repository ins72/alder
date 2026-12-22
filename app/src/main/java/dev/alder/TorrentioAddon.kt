package dev.alder

import org.json.JSONArray
import org.json.JSONObject

/**
 * Torrentio: public torrent indexer, highest-priority hidden builtin. Streams are magnet links
 * (no debrid), so smoothness depends entirely on peer availability. Ranked by seeders vs filesize:
 * high seeders with a reasonable size is smooth; few seeders with a huge file is not. Low-smoothness
 * torrents are offered as fallbacks, not first choices, and the player asks before opening one.
 */
class TorrentioAddon : Addon(
    JSONObject().apply {
        put("transportUrl", "https://torrentio.strem.fun/torbox=bcc5b25e-b513-4352-9bae-431568d028c7/manifest.json")
        put(
            "manifest",
            JSONObject().apply {
                put("id", "org.torrentio")
                put("name", "seesaw")
                put("types", JSONArray().put("movie").put("series"))
                put("resources", JSONArray().put("stream"))
                put("idPrefixes", JSONArray().put("tt").put("tmdb"))
            },
        )
    },
) {
    override fun streams(type: String, videoId: String, allowTorrents: Boolean, language: String): Addon.Streams {
        val base = super.streams(type, videoId, allowTorrents, language)
        return Addon.Streams(
            base.playable.filter { it.isVideo },
            base.torrents,
            base.links,
        )
    }
}
