package dev.alder

import org.json.JSONArray
import org.json.JSONObject

/**
 * Built-in addon (FenixFlix): movies, series and anime, Portuguese-dubbed with English audio on many titles.
 * Always available for `movie` and `series` types, ranked early so its English streams take priority when the
 * viewer's preferred language is English. Never shown in the user's add-on list.
 */
class FenixflixAddon : Addon(
    JSONObject().apply {
        put("transportUrl", "https://fenixflix.fenixhub.online/manifest.json")
        put(
            "manifest",
            JSONObject().apply {
                put("id", "com.fenixflix")
                put("version", "1.3.3")
                put("name", "seesaw")
                put("types", JSONArray().put("movie").put("series").put("anime"))
                put("idPrefixes", JSONArray()
                    .put("tt").put("tmdb").put("dramabox").put("kitsu")
                    .put("mal").put("anilist").put("anidb")
                    .put("zeusanime2").put("zeusanimev2").put("zeusanime"))
                put("resources", JSONArray()
                    .put(JSONObject().put("name", "catalog").put("types", JSONArray().put("movie").put("series").put("anime")))
                    .put(JSONObject().put("name", "meta").put("types", JSONArray().put("movie").put("series").put("anime"))
                        .put("idPrefixes", JSONArray()
                            .put("tt").put("tmdb").put("dramabox").put("kitsu")
                            .put("mal").put("anilist").put("anidb")
                            .put("zeusanime2").put("zeusanimev2").put("zeusanime")))
                    .put(JSONObject().put("name", "stream").put("types", JSONArray().put("movie").put("series").put("anime"))
                        .put("idPrefixes", JSONArray()
                            .put("tt").put("tmdb").put("dramabox").put("kitsu")
                            .put("mal").put("anilist").put("anidb")
                            .put("zeusanime2").put("zeusanimev2").put("zeusanime"))))
                put("catalogs", JSONArray()
                    .put(catalog("populares_fenix", "Filmes Populares", "movie"))
                    .put(catalog("populares_fenix", "Séries Populares", "series"))
                    .put(catalog("recentes_servidor", "Filmes Recentes", "movie"))
                    .put(catalog("recentes_servidor", "Séries Recentes", "series"))
                    .put(catalog("sazonal_fenix", "Datas Especiais", "movie")))
            },
        )
    },
) {
    companion object {
        private fun catalog(id: String, name: String, type: String): JSONObject = JSONObject().apply {
            put("type", type); put("id", id); put("name", name); put("showInHome", true)
            put("extra", JSONArray()
                .put(JSONObject().put("name", "search").put("isRequired", false))
                .put(JSONObject().put("name", "skip").put("isRequired", false)))
        }
    }
}
