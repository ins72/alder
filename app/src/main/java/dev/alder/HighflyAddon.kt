package dev.alder

import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in, hidden live-sports source (Highfly). Always available for the `sport` type and never shown in the user's
 * add-on list (it is not part of [Stremio.addons], only [Stremio.allAddons]). Not a fallback: for live content it is
 * a primary source, and it never serves movie/series ids.
 */
class HighflyAddon : Addon(
    JSONObject().apply {
        put("transportUrl", "https://sports.highfly.dev/4230f42d-a974-4e1e-9c1e-2ec6fad3e21b.ec3cad192d21f2f8/manifest.json")
        put(
            "manifest",
            JSONObject().apply {
                put("id", "community.sports.fly")
                put("version", "1.3.0")
                put("name", "Sports Streams")
                put("types", JSONArray().put("sport"))
                put("idPrefixes", JSONArray().put("streamed").put("sf").put("recap").put("leaf"))
                put("resources", JSONArray()
                    .put(JSONObject().put("name", "catalog").put("types", JSONArray().put("sport")))
                    .put(JSONObject().put("name", "meta").put("types", JSONArray().put("sport"))
                        .put("idPrefixes", JSONArray().put("streamed").put("sf").put("recap").put("leaf")))
                    .put(JSONObject().put("name", "stream").put("types", JSONArray().put("sport"))
                        .put("idPrefixes", JSONArray().put("streamed").put("sf").put("recap").put("leaf"))))
                put("catalogs", JSONArray()
                    .put(catalog("sports_live", "Live Now"))
                    .put(catalog("sports_today", "Today"))
                    .put(catalog("sports_football", "Football")))
            },
        )
    },
) {
    companion object {
        private fun catalog(id: String, name: String): JSONObject = JSONObject().apply {
            put("type", "sport"); put("id", id); put("name", name); put("showInHome", true)
            put("extra", JSONArray()
                .put(JSONObject().put("name", "search").put("isRequired", false))
                .put(JSONObject().put("name", "skip").put("isRequired", false)))
        }
    }
}